#!/usr/bin/env python3
"""E2E probe: cookie-key persistence — sealed-at-rest + key-read path.

Usage: python3 test/cookie_key_e2e.py [base-url]
       (default http://127.0.0.1:8193)

Stdlib only. Proves, against a running server:
  1. GET /api/health is ok.
  2. A session can be created; PUT of a file with an X-Sandbox-Key header
     (base64 of 32 random bytes) returns 200.
  3. GET of the same file with the SAME key returns the exact source.
  4. The vault on disk ($DAO_SANDBOX_VAULT_DIR or ~/.dao-sandbox-vault/<id>/)
     holds the file sealed: the plaintext never appears in any vault file, and
     at least one vault file is a JSON A256GCM envelope.
  5. GET of the file with a DIFFERENT key does not leak the plaintext
     (error or empty source).
  6. The session is deleted.

Prints 'cookie-e2e: PASS' on success; exits nonzero on the first failure.
"""
import base64
import json
import os
import secrets
import sys
import urllib.error
import urllib.parse
import urllib.request

BASE = (sys.argv[1] if len(sys.argv) > 1 else 'http://127.0.0.1:8193').rstrip('/')
P = 'cookie-e2e:'
SOURCE = 'print(6*7)\n'
PLAINTEXT_MARKER = 'print(6*7)'
KEY_HEADER = 'X-Sandbox-Key'


def fail(msg):
    print(f'{P} FAIL {msg}')
    sys.exit(1)


def call(method, path, body=None, token=None, key=None, timeout=60):
    """One JSON request. Returns (status, body-text, parsed-or-None).

    Non-2xx is returned rather than raised so tests can assert on it.
    """
    data = json.dumps(body).encode() if body is not None else None
    headers = {'Content-Type': 'application/json', 'Accept': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    if key:
        headers[KEY_HEADER] = key
    req = urllib.request.Request(BASE + path, data, headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:
            text = res.read().decode('utf-8', 'replace')
            status = res.status
    except urllib.error.HTTPError as e:
        text = e.read().decode('utf-8', 'replace')
        status = e.code
    try:
        parsed = json.loads(text)
    except Exception:
        parsed = None
    return status, text, parsed


def fresh_key():
    """A valid cookie key: base64 of 32 random bytes."""
    return base64.b64encode(secrets.token_bytes(32)).decode('ascii')


def vault_root():
    env = os.environ.get('DAO_SANDBOX_VAULT_DIR')
    if env:
        return env
    return os.path.join(os.path.expanduser('~'), '.dao-sandbox-vault')


def walk_files(root):
    """Every regular file under root, recursively; empty list when absent."""
    out = []
    if not os.path.isdir(root):
        return out
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            out.append(os.path.join(dirpath, name))
    return out


def assert_no_plaintext(paths, where):
    """The plaintext marker must not appear in any of the given files."""
    for path in paths:
        try:
            with open(path, 'rb') as fh:
                blob = fh.read()
        except OSError as exc:
            fail(f'cannot read {path} ({where}): {exc}')
        if PLAINTEXT_MARKER.encode() in blob:
            fail(f'plaintext {PLAINTEXT_MARKER!r} found at rest in {path} ({where})')


def has_a256gcm_envelope(paths):
    """True iff some file parses as a JSON A256GCM vault envelope."""
    for path in paths:
        try:
            with open(path, 'r', encoding='utf-8', errors='replace') as fh:
                doc = json.load(fh)
        except Exception:
            continue
        if isinstance(doc, dict) and doc.get('alg') == 'A256GCM':
            return path
    return None


def main():
    # ---- 1) health ---------------------------------------------------------
    status, text, body = call('GET', '/api/health')
    if status != 200:
        fail(f'GET /api/health -> HTTP {status}: {text[:400]}')
    if not isinstance(body, dict) or body.get('ok') is not True:
        fail(f'GET /api/health not ok: {text[:400]}')
    print(f'{P} health ok')

    # ---- 2) create session -------------------------------------------------
    status, text, body = call('POST', '/api/sessions', {'name': 'cookie-e2e'})
    if status != 200:
        fail(f'POST /api/sessions -> HTTP {status}: {text[:400]}')
    if not isinstance(body, dict):
        fail(f'POST /api/sessions non-JSON: {text[:400]}')
    sid = body.get('id') or (body.get('session') or {}).get('id')
    token = body.get('token') or (body.get('session') or {}).get('token')
    if not sid:
        fail(f'POST /api/sessions no id: {text[:400]}')
    if not token:
        fail(f'POST /api/sessions no token: {text[:400]}')
    print(f'{P} session id={sid}')

    fpath = '/api/sessions/%s/files/%s' % (
        urllib.parse.quote(str(sid), safe=''),
        urllib.parse.quote('main.py', safe=''),
    )
    key_a = fresh_key()
    key_b = fresh_key()
    while key_b == key_a:
        key_b = fresh_key()

    try:
        # ---- 3) PUT with key A -> 200 ok ----------------------------------
        status, text, body = call('PUT', fpath, {'source': SOURCE}, token=token, key=key_a)
        if status != 200:
            fail(f'PUT {fpath} with key A -> HTTP {status}: {text[:400]}')
        if not isinstance(body, dict) or body.get('status') != 'ok':
            fail(f'PUT {fpath} with key A not ok: {text[:400]}')
        print(f'{P} put with key A ok')

        # ---- 4) GET with key A -> exact source ----------------------------
        status, text, body = call('GET', fpath, token=token, key=key_a)
        if status != 200:
            fail(f'GET {fpath} with key A -> HTTP {status}: {text[:400]}')
        if not isinstance(body, dict):
            fail(f'GET {fpath} with key A non-JSON: {text[:400]}')
        if body.get('source') != SOURCE:
            fail(f'GET {fpath} with key A source mismatch: {body.get("source")!r}')
        print(f'{P} get with key A returns sealed plaintext')

        # ---- 5) sealed at rest in the vault --------------------------------
        sess_vault = os.path.join(vault_root(), str(sid))
        vault_files = walk_files(sess_vault)
        if not vault_files:
            fail(f'vault has no files under {sess_vault} — file was not sealed at rest')
        assert_no_plaintext(vault_files, 'vault dir')
        envelope_path = has_a256gcm_envelope(vault_files)
        if not envelope_path:
            fail(f'no A256GCM JSON envelope found among {len(vault_files)} vault file(s)')
        print(f'{P} sealed at rest: {len(vault_files)} vault file(s), '
              f'envelope={os.path.basename(envelope_path)}')

        # ---- 6) GET with a DIFFERENT key must not leak plaintext ----------
        status, text, body = call('GET', fpath, token=token, key=key_b)
        if PLAINTEXT_MARKER in text:
            fail(f'GET with key B leaked plaintext (HTTP {status}): {text[:400]}')
        if status == 200 and isinstance(body, dict) and body.get('source'):
            # An empty source is acceptable (undecryptable); a non-empty one is
            # only acceptable if it is NOT the original plaintext.
            if body.get('source') == SOURCE:
                fail(f'GET with key B returned original source: {text[:400]}')
        print(f'{P} key B read leaks nothing (HTTP {status})')

    finally:
        # ---- 7) cleanup ----------------------------------------------------
        status, text, _ = call('DELETE', '/api/sessions/%s' % urllib.parse.quote(str(sid), safe=''),
                               token=token)
        if status != 200:
            print(f'{P} WARN delete session -> HTTP {status}: {text[:200]}')

    print('cookie-e2e: PASS')


if __name__ == '__main__':
    main()
