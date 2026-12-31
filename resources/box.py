"""Trusted Docker controller, invoked via python3 -I. Never execute guest code here."""
import ast
import json
import os
from pathlib import Path
import re
import secrets
import subprocess as sp
import sys
import threading
import socket
import select
import struct
import time

IMAGE = 'python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76'
ROOT = Path(__file__).resolve().parent
BASE = ['docker', 'run', '--rm', '--pull=never', '--read-only', '--cap-drop=ALL',
        '--security-opt=no-new-privileges', '--pids-limit=64', '--log-driver=none',
        '--memory=768m', '--memory-swap=768m', '--shm-size=1m']


def run(args, data=b'', timeout=12):
    result = sp.run(args, input=data, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors='replace')[-2000:] or 'Docker command failed')
    return result.stdout


def remove(name):
    sp.run(['docker','rm','-f',name], capture_output=True, timeout=10)


def install(name, packages):
    # Networked installer has no workspace, credentials or host mounts. Only
    # wheels, never sdists, entry points or setup scripts. Stream into tmpfs.
    dest = ['docker','exec','-i','-u','65533:65533',name]
    run(dest + ['python','-I','-c',"import shutil,os; shutil.rmtree('/deps/site',ignore_errors=True); os.mkdir('/deps/site')"])
    if not packages:
        return
    installer = name + '-pip'
    cmd = BASE + ['--name',installer,'--cpus=1','--user=65533:65533','--tmpfs=/tmp:size=512m',IMAGE,
                  'sh','-ec', 'python -I -m pip install --isolated --disable-pip-version-check --no-cache-dir --only-binary=:all: --retries 1 --timeout 12 -q --target /tmp/site -- "$@" >&2 && tar -C /tmp/site -cf - .', 'pip', *packages]
    try:
        with sp.Popen(cmd, stdout=sp.PIPE, stderr=sp.PIPE) as src:
            with sp.Popen(dest + ['tar','--no-same-owner','-C','/deps/site','-xf','-'],stdin=src.stdout,stderr=sp.PIPE) as sink:
                src.stdout.close()
                try:
                    errors = []
                    def drain():
                        while chunk := src.stderr.read(4096):
                            errors[:] = [(b''.join(errors) + chunk)[-2048:]]
                    reader = threading.Thread(target=drain,daemon=True)
                    reader.start()
                    src.wait(timeout=80)
                    reader.join(2)
                    err = sink.communicate(timeout=12)[1]
                    if src.returncode or sink.returncode:
                        raise RuntimeError('Wheel install failed: ' + (b''.join(errors) + err).decode(errors='replace')[-2200:])
                finally:
                    for proc in (src,sink):
                        if proc.poll() is None:
                            proc.kill()
    finally:
        remove(installer)


def terminate_jobs(name):
    # Guest UID only; PID 1 and the package owner have different UIDs.
    run(['docker','exec','-u','65534:65534',name,'python','-I','-c',
         'import os,signal\ntry: os.kill(-1,signal.SIGKILL)\nexcept ProcessLookupError: pass'])


PREFIX = '# dao:stdin '


def receive(sock, limit):
    data = bytearray()
    while not data.endswith(b'\n'):
        part = sock.recv(8192)
        if not part or len(data) + len(part) > limit:
            raise ValueError('Invalid or expired input session')
        data.extend(part)
    return json.loads(data)


def send(sock, obj):
    sock.sendall(json.dumps(obj).encode() + b'\n')


def contact(name, message):
    # Linux abstract Unix sockets are private to the host network namespace.
    with socket.socket(socket.AF_UNIX) as sock:
        sock.settimeout(35)
        try:
            sock.connect('\0' + name)
        except ConnectionRefusedError:
            return None
        send(sock, message)
        return receive(sock, 1024 * 1024)


def exchange(proc, data, marker, budget):
    # One wall-clock budget per turn, independent of the player's think time.
    deadline = time.monotonic() + 10
    proc.stdin.write(json.dumps(data).encode()+b'\n')
    proc.stdin.flush()
    out = bytearray()
    prompt = (marker+'?').encode()
    while True:
        remaining = deadline-time.monotonic()
        if remaining <= 0 or not select.select([proc.stdout],[],[],remaining)[0]:
            raise TimeoutError('Python timed out; runtime reset')
        chunk = os.read(proc.stdout.fileno(),8192)
        if not chunk:
            proc.wait(timeout=2)
            text = out.decode(errors='replace')
            if proc.returncode:
                return dict(status='error',error=text[-4096:] or 'Python exited abnormally',output=[])
            text, sep, value = text.partition(marker)
            return dict(status='ok',output=text.splitlines(),value=json.loads(value) if sep else None)
        out.extend(chunk)
        if len(out)>budget:
            raise RuntimeError('Output exceeded 64 KiB; runtime reset')
        if prompt in out and out.endswith(b'\n'):
            text, _, encoded = out.partition(prompt)
            return dict(status='ok',output=text.decode(errors='replace').splitlines(),
                        value=dict(daoInput=secrets.token_hex(16),prompt=json.loads(encoded)),
                        used=len(out))


def supervise(name,payload,listener,client):
    cmd = ['docker','exec','-i','-u','65534:65534','-w','/work',name,'python','-I','-u','-c',(ROOT/'guest.py').read_text()]
    marker = payload['marker'] = 'DAO_RESULT_' + secrets.token_hex(16)
    budget = 65536
    proc = None
    try:
        proc = sp.Popen(cmd,stdin=sp.PIPE,stdout=sp.PIPE,stderr=sp.STDOUT)
        while True:
            result = exchange(proc,payload,marker,budget)
            if 'used' not in result:
                listener.close()
                terminate_jobs(name)
                send(client,result)
                return
            budget -= result.pop('used')
            run(['docker','pause',name])
            send(client,result)
            client.close()
            deadline = time.monotonic()+300
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError('Input expired')
                listener.settimeout(remaining)
                client,_ = listener.accept()
                client.settimeout(3)
                uid = struct.unpack('3i',client.getsockopt(socket.SOL_SOCKET,socket.SO_PEERCRED,12))[1]
                if uid != os.getuid():
                    client.close()
                    continue
                reply = receive(client,32768)
                if reply.get('restart') or reply.get('id') == result['value']['daoInput']:
                    break
                send(client,dict(status='error',error='Stale input prompt'))
                client.close()
            run(['docker','unpause',name])
            payload = reply.get('line')
            if reply.get('restart') or payload is None:
                listener.close()
                terminate_jobs(name)
                proc.wait(timeout=3)
                send(client,dict(status='ok',output=['Program stopped.']))
                return
    except Exception as exc:
        listener.close()
        if client.fileno() == -1 and isinstance(exc,TimeoutError):
            # An abandoned prompt should not discard the workspace.
            run(['docker','unpause',name])
            terminate_jobs(name)
        else:
            remove(name)
            if client.fileno() != -1:
                send(client,dict(status='error',error=str(exc),reset=True))
    finally:
        if proc and proc.poll() is None:
            proc.kill()
            proc.wait()


GUI_PREFIX = '# dao:gui '
GUI_IMAGE = 'dao-python-tk:3.12'
PGAME_IMAGE = 'dao-python-pygame:3.12'


def uses_tk(payload):
    """Select the GUI for Tk imports reachable from this run, not sibling files.

    Parse source as data only. Follow local imports conservatively so a helper
    module can launch Tk; an unrelated editor tab must not change input mode.
    """
    files = payload.get('files') or {}
    pending = [payload['code']]
    seen = set()
    while pending:
        source = pending.pop()
        try:
            tree = ast.parse(source)
        except (SyntaxError, ValueError):
            continue  # The regular resolver/runner reports the syntax error.
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                modules = [alias.name for alias in node.names]
            elif isinstance(node, ast.ImportFrom):
                modules = [node.module or ''] + [alias.name for alias in node.names]
            else:
                continue
            if any(module == 'tkinter' or module.startswith('tkinter.') for module in modules):
                return True
            for module in modules:
                parts = module.split('.')
                for index in range(1, len(parts) + 1):
                    base = '/'.join(parts[:index])
                    for path in (base + '.py', base + '/__init__.py'):
                        if path in files and path not in seen:
                            seen.add(path)
                            pending.append(files[path])
    return False


def uses_pygame(payload):
    sources = [payload['code']] + [v for k,v in payload['files'].items() if k.endswith('.py')]
    return any(re.search(r'(?m)^\s*(?:from\s+pygame\b|import\s+pygame\b)', src)
               for src in sources)


def gui_message(proc, request):
    proc.stdin.write(json.dumps(request).encode()+b'\n')
    proc.stdin.flush()
    buf = bytearray()
    deadline = time.monotonic()+10
    while not buf.endswith(b'\n'):
        left = deadline-time.monotonic()
        if left<=0 or not select.select([proc.stdout],[],[],left)[0]:
            raise TimeoutError('Tk display not responding')
        chunk=os.read(proc.stdout.fileno(),65536)
        if not chunk:
            raise RuntimeError(buf.decode(errors='replace')[-1024:] or 'Tk display exited')
        buf.extend(chunk)
        if len(buf)>850000:
            raise RuntimeError('Tk frame too large')
    try:
        return json.loads(buf)
    except ValueError:
        raise RuntimeError(buf.decode(errors='replace')[-1024:]) from None


def supervise_gui(name,payload,listener,client):
    # The browser gets pixels only. X11, the window manager and all Python
    # processes are in the guest. No published display port or desktop mounts.
    cmd=['docker','exec','-i','-u','65534:65534','-w','/work',name,
         '/usr/bin/python3','-I','-u','-c',(ROOT/'tk/display.py').read_text()]
    proc=None
    key=secrets.token_hex(16)
    deadline=time.monotonic()+600
    try:
        proc=sp.Popen(cmd,stdin=sp.PIPE,stdout=sp.PIPE,stderr=sp.STDOUT)
        payload.update(runner=(ROOT/'guest.py').read_text(),gui=True)
        request=payload
        while True:
            data=gui_message(proc,request)
            lines=data['output']
            if data['done']:
                if data['failed']:
                    result=dict(status='error',error='\n'.join(lines) or 'Tk program stopped')
                else:
                    result=dict(status='ok',output=lines)
                break
            send(client,dict(status='ok',output=lines,value=dict(daoGui=key,frame=data['frame'])))
            client.close()
            while True:
                listener.settimeout(max(.01,min(60,deadline-time.monotonic())))
                client,_=listener.accept()
                client.settimeout(3)
                if struct.unpack('3i',client.getsockopt(socket.SOL_SOCKET,socket.SO_PEERCRED,12))[1]!=os.getuid():
                    client.close()
                    continue
                reply=receive(client,32768)
                if reply.get('restart') or reply.get('gui')==key:
                    break
                send(client,dict(status='error',error='Stale Tk window'))
                client.close()
            if reply.get('restart') or reply.get('close') or time.monotonic()>=deadline:
                result=dict(status='ok',output=['Tk window stopped.'])
                break
            request=reply.get('events',[])
    except Exception as exc:
        result=dict(status='error',error='Tk display: '+str(exc))
    finally:
        listener.close()
        try:
            terminate_jobs(name)
        except Exception:
            remove(name)
            result=dict(status='error',reset=True,error='Tk runtime reset')
        if proc and proc.poll() is None:
            proc.kill()
            proc.wait()
        if client.fileno()!=-1:
            send(client,result)


def run_pygame(name, payload, listener, client):
    """One-shot headless Pygame run: SDL dummy driver, a final screenshot of the
    display surface is returned as a base64 PNG in the result's `frame`."""
    try:
        payload = dict(payload, gui=False, pg=True)
        cmd = ['docker','exec','-i','-u','65534:65534','-w','/work',name,
               'python','-I','-u','-c',(ROOT/'pygame/display.py').read_text()]
        proc = sp.Popen(cmd, stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.STDOUT)
        proc.stdin.write(json.dumps(payload).encode()+b'\n')
        proc.stdin.flush()
        proc.stdin.close()
        out = proc.stdout.read(1048576)
        proc.wait(timeout=30)
        lines = out.decode(errors='replace').strip().splitlines()
        result = None
        for line in reversed(lines):
            line = line.strip()
            if line.startswith('{'):
                try:
                    parsed = json.loads(line)
                    if isinstance(parsed, dict) and 'status' in parsed:
                        result = parsed
                        break
                except ValueError:
                    pass
        if result is None:
            result = dict(status='error', error=(out.decode(errors='replace')[-2000:] or 'pygame runtime error'))
    except Exception as exc:
        result = dict(status='error', error='pygame: '+str(exc))
    finally:
        listener.close()
        try:
            terminate_jobs(name)
        except Exception:
            remove(name)
        if client.fileno()!=-1:
            send(client, result)


def execute(name, payload):
    # The short HTTP request ends at each prompt. A separate controller holds
    # the same Docker exec pipes, so no replay of RNG, file writes or imports.
    with socket.socket(socket.AF_UNIX) as listener:
        listener.bind('\0'+name)
        listener.listen(2)
        local, remote = socket.socketpair()
        if not os.fork():
            try:
                local.close()
                os.setsid()
                with open(os.devnull,'r+b') as null:
                    for fd in (0,1,2):
                        os.dup2(null.fileno(),fd)
                fn = (supervise_gui if uses_tk(payload)
                      else (run_pygame if uses_pygame(payload) else supervise))
                fn(name,payload,listener,remote)
            finally:
                os._exit(0)
        remote.close()
        with local:
            local.settimeout(35)
            return receive(local,1024*1024)


def response(result, packages):
    if result.pop('reset',False):
        return result
    return dict(result,active=True,packages=packages)


def main(req):
    name = req['name']
    assert re.fullmatch('dao-py-[a-f0-9-]{36}',name)
    code = req.get('code','')
    if not req.get('path') and code.startswith(GUI_PREFIX):
        try:
            msg=json.loads(code[len(GUI_PREFIX):])
            events=msg.get('events',[])
            if not isinstance(events,list) or len(json.dumps(events))>24000:
                raise ValueError('Invalid Tk events')
            result=contact(name,dict(gui=str(msg['id'])[:32],events=events,close=bool(msg.get('close'))))
            if result is None:
                raise ValueError('Tk window expired; run again')
        except (KeyError,TypeError,ValueError,AttributeError) as exc:
            result=dict(status='error',error=str(exc))
        return response(result,req.get('packages'))
    if not req.get('path') and code.startswith(PREFIX):
        try:
            reply = json.loads(code[len(PREFIX):])
            line = reply['line']
            if line is not None and (not isinstance(line,str) or len(line)>2000):
                raise ValueError('Maximum answer length: 2000 characters')
            result = contact(name,dict(id=str(reply['id'])[:32],line=line))
            if result is None:
                raise ValueError('Prompt expired. Run the program again.')
        except (KeyError,TypeError,ValueError) as exc:
            result = dict(status='error',error=str(exc))
        return response(result,req.get('packages'))
    if req.get('active') or req.get('stop'):
        contact(name,dict(restart=True))
    if req.get('stop'):
        remove(name)
        return {}
    cpus, mb = req['cpuCores'], req['storageMb']
    if not 1<=cpus<=4 or not 16<=mb<=256:
        raise ValueError('Invalid resource limits')
    try:
        payload = {k:req[k] for k in ('files','code','path')}
        if not req['active']:
            need_tk = uses_tk(payload)
            need_pg = (not need_tk) and uses_pygame(payload)
            image = IMAGE
            if need_tk:
                if sp.run(['docker','image','inspect',GUI_IMAGE],capture_output=True,timeout=5).returncode!=0:
                    raise ValueError('Build the Tk image first: docker build -t dao-python-tk:3.12 resources/tk')
                image = GUI_IMAGE
            elif need_pg:
                if sp.run(['docker','image','inspect',PGAME_IMAGE],capture_output=True,timeout=5).returncode!=0:
                    raise ValueError('Build the Pygame image first: docker build -t dao-python-pygame:3.12 resources/pygame')
                image = PGAME_IMAGE
            run(BASE + ['-d','--init','--tmpfs=/tmp:size=8m,mode=1777','--name',name,'--network=none','--user=65532:65532',
                '--cpus='+str(cpus),'--cpuset-cpus='+','.join(map(str,sorted(os.sched_getaffinity(0))[:cpus])),
                '--tmpfs=/work:uid=65534,mode=0700,size=%dm'%mb,
                '--tmpfs=/deps:uid=65533,mode=0755,size=384m,exec',
                '-w','/','-e','HOME=/work','-e','TMPDIR=/work','-e','OPENBLAS_NUM_THREADS='+str(cpus),
                image,'sleep','86400'])
        elif uses_tk(payload) or uses_pygame(payload):
            image=run(['docker','inspect','--format','{{.Config.Image}}',name]).decode().strip()
            need = GUI_IMAGE if uses_tk(payload) else PGAME_IMAGE
            if image != need:
                return dict(status='error',error='This session predates graphics support. Copy the script into a New session.',
                            active=True,packages=req.get('packages'))
        args = ['docker','exec','-i','-u','65534:65534',name,'python','-I','-c',(ROOT/'resolve.py').read_text()]
        try:
            packages = json.loads(run(args,json.dumps(payload).encode()))
        except RuntimeError as exc:
            return dict(status='error',error=str(exc),active=True,packages=req.get('packages'))
        if not isinstance(packages,list) or len(packages)>100 or not all(isinstance(x,str) and re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9_.+!<>=~,\[\]* -]{0,255}',x) for x in packages):
            raise ValueError('Invalid package list')
        if packages != req.get('packages'):
            try:
                install(name,packages)
            except RuntimeError as exc:
                return dict(status='error',error=str(exc),active=True,packages=None)
        return response(execute(name,payload),packages)
    except Exception:
        remove(name)
        raise


if __name__ == '__main__':
    try:
        print(json.dumps(main(json.load(sys.stdin))))
    except sp.TimeoutExpired:
        print(json.dumps(dict(status='error',error='Docker operation timed out; runtime reset')))
    except Exception as exc:
        print(json.dumps(dict(status='error',error=str(exc))))