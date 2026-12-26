"""Trusted terminal controller, invoked via python3 -I.

One JSON request on stdin, one JSON object on stdout, exit 0 for handled
errors (docs/TERMINAL.md §2A). Every guest command runs through `docker exec`
in the session's sandbox container; nothing here executes guest code on the
host and nothing is written to the host filesystem.
"""
import json
import os
from pathlib import Path
import re
import signal
import subprocess as sp
import sys
import threading
import time

ROOT = Path(__file__).resolve().parent
IMAGE = 'python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76'
# Same creation flags as box.py, reused verbatim for the installer container.
BASE = ['docker', 'run', '--rm', '--pull=never', '--read-only', '--cap-drop=ALL',
        '--security-opt=no-new-privileges', '--pids-limit=64', '--log-driver=none',
        '--memory=768m', '--memory-swap=768m', '--shm-size=1m']
NAME_RE = re.compile(r'dao-py-[a-f0-9-]{36}')
PACKAGE_RE = re.compile(r'[A-Za-z0-9][A-Za-z0-9_.+!<>=~,\[\]* -]{0,255}')
ASSIGNMENT_RE = re.compile(r'[A-Za-z_][A-Za-z0-9_]*=.*', re.S)
PYTHON_PATH = '/deps/site'
WORK = '/work'
CAP = 65536                       # per-stream character cap
MARKER = '\n…[truncated]'
DEFAULT_TIMEOUT = 15
MAX_PACKAGES = 20
MAX_COMMAND = 4000
MAX_CWD = 512

ALLOWED = frozenset('''
    ls cat cp mv rm mkdir rmdir touch echo head tail wc grep sed awk sort uniq cut tr
    find pwd cd env date which python python3 pip pip3 sh bash true false test printf tee
    xargs chmod chown ln readlink realpath stat file diff tar gzip gunzip unzip curl wget
    git node npm make uname whoami id export
'''.split())
QUOTES = '\'`"'
# Split the line into simple commands. `&&`/`||` before `&`; `2>` etc. handled
# by the fd prefix below.
SEPARATOR_OPS = ('&&', '||', '>>', '<<', ';', '|', '&', '(', ')')
OPERATORS = ('&&', '||', ';', '|', '&', '(', ')', '<', '>')
# `2>` or `2>&1`: a numeric fd followed by a redirection is not a command.
_FD_REDIRECT = re.compile(r'\d+[<>]')


class LexError(Exception):
    """The command line cannot be tokenised (unclosed quote, trailing `\\`)."""


def _quote_end(line, start):
    """Index just past the closing quote that opens at `start`."""
    quote = line[start]
    j, n = start + 1, len(line)
    while j < n:
        if quote != '\'' and line[j] == '\\':
            j += 2
            continue
        if line[j] == quote:
            return j + 1
        j += 1
    raise LexError('unterminated quote')


def shell_words(line):
    """Tokenise one command line, keeping each word's source spelling.

    Quotes and backslashes are kept on purpose: the allowlist compares the
    raw head, so `/bin/rm`, `"rm"` and `\\rm` are not `rm`. Raises LexError on
    malformed quoting instead of guessing. Operators come back as their own
    tokens; a numeric fd prefix (`2>file`) is split off the redirection.
    """
    tokens, i, n = [], 0, len(line)
    while i < n:
        c = line[i]
        if c in ' \t\r\n':
            i += 1
            continue
        if c == '\\':
            if i + 1 >= n:
                raise LexError('trailing backslash')
            tokens.append(line[i:i + 2])
            i += 2
            continue
        if c in ';&|()<>':
            for op in SEPARATOR_OPS + ('<', '>'):
                if line.startswith(op, i):
                    tokens.append(op)
                    i += len(op)
                    break
            else:
                i += 1
            continue
        start = i
        while i < n and line[i] not in ' \t\r\n;&|()<>':
            ch = line[i]
            if ch in QUOTES:
                i = _quote_end(line, i)
            elif ch == '\\':
                if i + 1 >= n:
                    raise LexError('trailing backslash')
                i += 2
            else:
                i += 1
        word = line[start:i]
        # `2>file`, `2>&1`, `2>>log`: the fd prefix is part of the
        # redirection, never a command name.
        if word.isdigit() and i < n and line[i] in '<>':
            j = i + 1
            if line.startswith((line[i] + '>', line[i] + '&'), i):
                j = i + 2
            tokens.append(line[start:j])
            i = j
            continue
        tokens.append(word)
    return tokens


def _segments(tokens):
    """Group tokens into simple commands; redirection targets are data, not
    commands, so they are skipped."""
    out, buf, skip = [], [], False
    for token in tokens:
        if token in OPERATORS:
            out.append(buf)
            buf = []
            skip = token in ('<', '>')
            continue
        if _FD_REDIRECT.fullmatch(token):
            skip = True                    # `2>`, `2>&1`: its target is data
            continue
        if skip:
            skip = False
            continue
        buf.append(token)
    out.append(buf)
    return out


def segments(command):
    """Simple commands of a command line as token lists; raises LexError."""
    return _segments(shell_words(command))


def command_name(tokens):
    """The command name of one simple command, leading VAR=value words skipped.

    None when the segment runs nothing (blank, comment, only assignments);
    '' when the head is quoted or backslash-escaped (never allowlisted).
    """
    if not tokens:
        return None
    if tokens[0].startswith('#'):
        return None
    index = 0
    while index < len(tokens) and ASSIGNMENT_RE.fullmatch(tokens[index]):
        index += 1
    if index >= len(tokens):
        return None
    name = tokens[index]
    if name[:1] in QUOTES or name[:1] == '\\':
        return ''
    return name


def violations(command):
    """Every segment whose command name is not on the allowlist (in order).
    Returns None when the line cannot be tokenised."""
    try:
        parts = segments(command)
    except LexError:
        return None
    bad = []
    for tokens in parts:
        name = command_name(tokens)
        if name is None:
            continue
        if name == '':
            bad.append('<quoted>')
        elif name not in ALLOWED:
            bad.append(name)
    return bad


def check_command(command):
    """True if every segment's command name is on the allowlist."""
    return violations(command) == []


def parse_cd(command):
    """The `cd` target when the whole line is exactly `cd` or `cd <path>`.

    '' for a bare `cd` (means /work); None when the line does anything more
    (`cd a && ls`, `cd a b`, redirections, ...). Quotes around the path are
    stripped; the caller still resolves and verifies it.
    """
    try:
        words = shell_words(command)
    except LexError:
        return None
    if any(w in OPERATORS for w in words):
        return None
    if not words or words[0] != 'cd' or len(words) > 2:
        return None
    if len(words) == 1:
        return ''
    target = words[1]
    if len(target) >= 2 and target[0] == target[-1] and target[0] in QUOTES:
        target = target[1:-1]
    return target


def normalise_cwd(cwd, path=None):
    """Resolve `path` against `cwd`, keeping the result under /work.

    `path=None` (or '') means `cwd` itself, so `normalise_cwd('/work/a')`
    validates a stored cwd. `~` is /work; `..` stops at /work (pop past it is
    refused). Absolute paths outside /work, a `cwd` outside /work, NUL bytes
    and paths over 512 chars are refused. Returns {'ok': True, 'cwd': s} or
    {'ok': False, 'error': s}.
    """
    resolved = _resolve_parts(cwd, cwd if path is None else path)
    if resolved is None:
        return {'ok': False, 'error': 'path escapes /work'}
    return {'ok': True, 'cwd': resolved}


def _resolve_parts(cwd, path):
    if not isinstance(path, str) or isinstance(path, bool) or len(path) > MAX_CWD or '\x00' in path:
        return None
    if not isinstance(cwd, str) or not cwd or len(cwd) > MAX_CWD or '\x00' in cwd or not cwd.startswith('/'):
        return None
    if path == '' or path == '~':
        path = WORK
    elif path.startswith('~/'):
        path = WORK + path[1:]
    whole = path if path.startswith('/') else cwd.rstrip('/') + '/' + path
    # Walk the segments; `..` pops, and a pop with nothing left to pop would
    # leave the tree -> refused. So `/work/../etc` and `../../etc` are refused
    # rather than silently clamped. `cd ..` from /work is handled before this
    # (parse_cd's bare `..` target), keeping the doc's "/work -> /work".
    parts = []
    for part in whole.split('/'):
        if part in ('', '.'):
            continue
        if part == '..':
            if not parts:
                return None
            parts.pop()
            continue
        parts.append(part)
    if parts[:1] != ['work']:
        return None
    return '/' + '/'.join(parts)


def validate_packages(packages):
    """(list, None) or (None, error message)."""
    if not isinstance(packages, list) or not packages:
        return None, 'packages must be a non-empty list'
    if len(packages) > MAX_PACKAGES:
        return None, 'too many packages (max %d)' % MAX_PACKAGES
    for item in packages:
        if not isinstance(item, str) or PACKAGE_RE.fullmatch(item) is None:
            return None, 'invalid package specification: %s' % (item,)
    return list(packages), None


def tail(value, limit):
    """Last `limit` chars (pip's own recent output)."""
    s = value.decode(errors='replace') if isinstance(value, bytes) else str(value)
    return s[-limit:]


def valid_name(name):
    return isinstance(name, str) and NAME_RE.fullmatch(name) is not None


# --- Docker side -------------------------------------------------------------
# Docker takes the guest command as one argv word (`sh -c <command>`), so the
# command line is never re-split by a host shell and no host file is touched.

def _exec_args(name, cwd=None):
    args = ['docker', 'exec', '-i', '-e', 'PYTHONPATH=' + PYTHON_PATH]
    if cwd is not None:
        args += ['-w', cwd]
    return args + ['-u', '65534:65534', name]


def _run(args, data=b'', timeout=12):
    result = sp.run(args, input=data, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors='replace')[-2000:] or 'Docker command failed')
    return result.stdout


def _remove(name):
    try:
        sp.run(['docker', 'rm', '-f', name], capture_output=True, timeout=10)
    except Exception:
        pass


def _kill_group(proc):
    # start_new_session makes the child a group leader: killing the group
    # takes the docker CLI and anything it spawned with it.
    for killer in (lambda: os.killpg(proc.pid, signal.SIGKILL), proc.kill):
        try:
            killer()
            break
        except Exception:
            continue
    try:
        proc.wait(timeout=3)
    except Exception:
        pass


def terminate_jobs(name):
    # Guest UID only; PID 1 and the package owner have different UIDs.
    try:
        _run(['docker', 'exec', '-u', '65534:65534', name, 'python', '-I', '-c',
              'import os,signal\ntry: os.kill(-1,signal.SIGKILL)\nexcept ProcessLookupError: pass'])
    except Exception:
        pass


def _drain(stream, sink, limit):
    """Read a pipe to EOF; keep at most `limit` bytes and flag the excess."""
    while True:
        try:
            chunk = stream.read(4096)
        except Exception:
            break
        if not chunk:
            break
        room = limit - len(sink['buf'])
        if room > 0:
            sink['buf'].extend(chunk[:room])
            if len(chunk) > room:
                sink['cut'] = True
        else:
            sink['cut'] = True
    try:
        stream.close()
    except Exception:
        pass


def capped(sink):
    """The kept output as text, with the truncation marker when bytes were cut."""
    s = bytes(sink['buf']).decode(errors='replace')
    if sink['cut']:
        s = s[:CAP] + MARKER
    return s


def exec_guest(name, command, cwd, timeout):
    """Run one shell line in the guest; never raises."""
    started = time.monotonic()
    proc = None
    out = {'buf': bytearray(), 'cut': False}
    err = {'buf': bytearray(), 'cut': False}
    try:
        proc = sp.Popen(_exec_args(name, cwd) + ['sh', '-c', command],
                        stdin=sp.DEVNULL, stdout=sp.PIPE, stderr=sp.PIPE,
                        start_new_session=True)
        readers = [threading.Thread(target=_drain, args=(proc.stdout, out, CAP), daemon=True),
                   threading.Thread(target=_drain, args=(proc.stderr, err, CAP), daemon=True)]
        for reader in readers:
            reader.start()
        timed_out = False
        try:
            proc.wait(timeout=timeout)
        except sp.TimeoutExpired:
            timed_out = True
            _kill_group(proc)
            terminate_jobs(name)
        for reader in readers:
            reader.join(2)
        code = proc.returncode
        if code is not None and code < 0:
            code = 128 + (-code)               # killed by signal: shell-style 137
        return dict(status='ok', stdout=capped(out), stderr=capped(err),
                    exitCode=code if code is not None else 137,
                    cwd=cwd, timedOut=timed_out,
                    ms=int((time.monotonic() - started) * 1000))
    except Exception as exc:
        if proc and proc.poll() is None:
            _kill_group(proc)
        return dict(status='error', error=str(exc), stdout='', stderr='',
                    exitCode=1, cwd=cwd, timedOut=False,
                    ms=int((time.monotonic() - started) * 1000))


def run_install(name, packages):
    """box.py:install's dance, verbatim flags, into the guest's /deps/site.

    Returns (ok, message, pip_output).
    """
    dest = ['docker', 'exec', '-i', '-u', '65533:65533', name]
    _run(dest + ['python', '-I', '-c',
                 "import shutil,os; shutil.rmtree('/deps/site',ignore_errors=True); os.mkdir('/deps/site')"])
    installer = name + '-pip'
    cmd = BASE + ['--name', installer, '--cpus=1', '--user=65533:65533', '--tmpfs=/tmp:size=512m', IMAGE,
                  'sh', '-ec',
                  'python -I -m pip install --isolated --disable-pip-version-check --no-cache-dir '
                  '--only-binary=:all: --retries 1 --timeout 12 -q --target /tmp/site -- "$@" >&2 '
                  '&& tar -C /tmp/site -cf - .', 'pip', *packages]
    output = bytearray()
    try:
        with sp.Popen(cmd, stdout=sp.PIPE, stderr=sp.PIPE) as src:
            with sp.Popen(dest + ['tar', '--no-same-owner', '-C', '/deps/site', '-xf', '-'],
                          stdin=src.stdout, stderr=sp.PIPE) as sink:
                src.stdout.close()

                def drain():
                    while chunk := src.stderr.read(4096):
                        output.extend(chunk)
                        del output[:-4096]

                reader = threading.Thread(target=drain, daemon=True)
                reader.start()
                sink_err = b''
                try:
                    src.wait(timeout=78)
                    reader.join(2)
                    sink_err = sink.communicate(timeout=12)[1]
                finally:
                    for proc in (src, sink):
                        if proc.poll() is None:
                            proc.kill()
                pip_out = output.decode(errors='replace')
                if src.returncode or sink.returncode:
                    return False, pip_out + sink_err.decode(errors='replace'), pip_out
                return True, pip_out, pip_out
    finally:
        _remove(installer)


def installed_names(packages, output):
    """Names pip printed in `Successfully installed a-1.0 b-2.0`, else as given."""
    printed = {}
    for line in output.splitlines():
        if line.startswith('Successfully installed '):
            for item in line.split()[2:]:
                if '-' in item:
                    printed[item.rsplit('-', 1)[0].lower().replace('_', '-')] = item
    names = []
    for wanted in packages:
        key = re.split(r'[<>=!~;\[ ]', wanted, 1)[0].lower().replace('_', '-')
        names.append(printed.get(key, wanted))
    return names


def error_reply(base, message, exit_code=1, cwd=WORK):
    return dict(base, status='error', error=message, exitCode=exit_code,
                stdout='', stderr='', cwd=cwd, timedOut=False)


def _dir_state(name, path, timeout):
    """True if `path` is a directory in the container, False if not,
    'timeout' on timeout, (False, message) when docker itself failed."""
    try:
        rc = sp.run(_exec_args(name) + ['test', '-d', path],
                    capture_output=True, timeout=timeout)
    except sp.TimeoutExpired:
        return 'timeout'
    except Exception as exc:
        return (False, str(exc))
    return rc.returncode == 0


def do_exec(req, base):
    name = req.get('name')
    cwd = req.get('cwd') if isinstance(req.get('cwd'), str) and req.get('cwd') else WORK
    resolved = normalise_cwd(cwd)
    cwd = resolved['cwd'] if resolved['ok'] else WORK
    body = dict(base, cwd=cwd)
    if not valid_name(name):
        return error_reply(body, 'invalid session name: %s' % (name,), 1, cwd)
    command = req.get('command')
    if not isinstance(command, str) or not command.strip() or len(command) > MAX_COMMAND \
            or '\x00' in command:
        return error_reply(body, 'invalid command', 1, cwd)
    if not resolved['ok']:
        return error_reply(body, 'cwd: ' + resolved['error'], 1, cwd)
    target = parse_cd(command)
    if target is None:
        bad = violations(command)
        if bad is None:
            return error_reply(body, 'unterminated quote', 2, cwd)
        if bad:
            return error_reply(body, 'command not allowed: %s' % bad[0], 126, cwd)
    try:
        timeout = float(req.get('timeout', DEFAULT_TIMEOUT))
    except (TypeError, ValueError):
        timeout = DEFAULT_TIMEOUT
    if timeout != timeout:
        timeout = DEFAULT_TIMEOUT
    timeout = max(1.0, min(60.0, timeout))
    if target is not None:
        moved = normalise_cwd(cwd, WORK if target == '' else target)
        if not moved['ok'] and target == '..' and cwd == WORK:
            moved = {'ok': True, 'cwd': WORK}      # `cd ..` at /work stays home
        if not moved['ok']:
            return error_reply(body, 'cd: no such directory: %s' % target, 1, cwd)
        new = moved['cwd']
        state = _dir_state(name, new, timeout)
        if state == 'timeout':
            return dict(error_reply(body, 'cd: timed out', 1, cwd), timedOut=True)
        if isinstance(state, tuple):
            return error_reply(body, 'cd: ' + state[1], 1, cwd)
        if not state:
            return error_reply(body, 'cd: no such directory: %s' % new, 1, cwd)
        return dict(base, status='ok', stdout='', stderr='', exitCode=0, cwd=new,
                    timedOut=False)
    # The shell needs its working directory to exist; check before docker exec
    # so a stale/missing cwd is a clean error, not a runtime chdir message.
    state = _dir_state(name, cwd, timeout)
    if state == 'timeout':
        return dict(error_reply(body, 'cwd check timed out', 1, cwd), timedOut=True)
    if isinstance(state, tuple):
        return error_reply(body, 'cwd: ' + state[1], 1, cwd)
    if not state:
        return error_reply(body, 'cwd: no such directory: %s' % cwd, 1, cwd)
    return dict(body, **exec_guest(name, command, cwd, timeout))


def do_install(req, base):
    name = req.get('name')
    if not valid_name(name):
        return dict(base, status='error', error='invalid session name: %s' % (name,),
                    exitCode=1, packages=[], installed=[])
    packages, error = validate_packages(req.get('packages'))
    if error:
        return dict(base, status='error', error=error, exitCode=1, packages=[], installed=[])
    try:
        ok, message, pip_out = run_install(name, packages)
    except Exception as exc:
        return dict(base, status='error', error=tail(str(exc), 2048), exitCode=1,
                    packages=[], installed=[])
    if not ok:
        return dict(base, status='error', error=tail(message, 2048), exitCode=1,
                    packages=[], installed=[])
    return dict(base, status='ok', packages=packages,
                installed=installed_names(packages, pip_out),
                stdout=tail(pip_out, 4096), exitCode=0)


def main(req):
    op = req.get('op')
    if op == 'exec':
        return do_exec(req, dict(status='ok', stdout='', stderr='', exitCode=0,
                                 cwd=WORK, timedOut=False, ms=0))
    if op == 'install':
        return do_install(req, dict(status='ok', packages=[], installed=[], stdout='', exitCode=0))
    if op == 'stop':
        if not valid_name(req.get('name')):
            return dict(status='error', error='invalid session name: %s' % (req.get('name'),))
        _remove(req['name'])
        return dict(status='ok')
    return dict(status='error', error='unknown op: %s' % (op,))


if __name__ == '__main__':
    try:
        request = json.load(sys.stdin)
        if not isinstance(request, dict):
            raise ValueError('request must be a JSON object')
        print(json.dumps(main(request)))
    except sp.TimeoutExpired:
        print(json.dumps(dict(status='error', error='Docker operation timed out')))
    except Exception as exc:
        print(json.dumps(dict(status='error', error=str(exc))))
