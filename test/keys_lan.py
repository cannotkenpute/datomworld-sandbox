#!/usr/bin/env python3
"""Manual end-to-end smoke of the cookie-key (X-Sandbox-Key) flow.

Usage: python3 test/keys_lan.py [base-url]
       (default http://127.0.0.1:8193)

Stdlib only. This is an integration-safety probe: it drives the REAL HTTP API
exactly as a browser would (a fresh key per "browser", sent as the
X-Sandbox-Key request header), and proves the key is honoured across two
independent clients of the same session:

  1. GET /api/health is ok.
  2. POST /api/sessions creates a session (id + bearer token).
  3. PUT /api/sessions/<id>/files/main.py with key A -> 200.
  4. GET  /api/sessions/<id>/files/main.py with key A -> the exact source.
  5. GET  with a DIFFERENT key (key B) -> the response must NOT contain the
     plaintext (error or empty/opaque source; both are acceptable).
  6. PUT  a second file with key B in the SAME session, then GET main.py with
     key A again -> still readable (one browser's key must not seal or
     overwrite another browser's file).
  7. GET /api/master and GET /api/providers still answer 200 (no regressions
     in the endpoints that share the router / auth path).

Prints 'keys-lan: PASS' on success; exits nonzero on the first failure.
Purely additive: creates one session and deletes it in a finally block.
"""
import base64
import json
import secrets
import sys
import urllib.error
import urllib.parse
import urllib.request

BASE = (sys.argv[1] if len(sys.argv) > 1 else 'http://127.0.0.1:8193').rstrip('/')
P = 'keys-lan:'
KEY_HEADER = 'X-Sandbox-Key'

SOURCE_A = 'print(6 * 7)\n'
MARKER_A = 'print(6 * 7)'
SOURCE_B = 'def hello():\n    return "second browser"\nprint(hello())\n'
MARKER_B = 'second browser'


def fail(msg):
    print(f'{P} FAIL {msg}')
    sys.exit(1)


def call(method, path, body=None, token=None, key=None, timeout=60):
    """One JSON request. Returns (status, body-text, parsed-or-None).

    Non-2xx is returned rather than raised so the test can assert on it.
    """
    data = json.dumps(body).encode('utf-8') if body is not None else None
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
    except urllib.error.URLError as e:
        fail(f'{method} {path} -> unreachable ({e.reason}); is the server running at {BASE}?')
    try:
        parsed = json.loads(text)
    except Exception:
        parsed = None
    return status, text, parsed


def fresh_key():
    """A valid cookie key: standard base64 of 32 random bytes."""
    return base64.b64encode(secrets.token_bytes(32)).decode('ascii')


def session_file(sid, name):
    return '/api/sessions/%s/files/%s' % (
        urllib.parse.quote(str(sid), safe=''),
        urllib.parse.quote(name, safe=''),
    )


def must_ok(res, what):
    status, text, body = res
    if status != 200:
        fail(f'{what} -> HTTP {status}: {text[:400]}')
    if not isinstance(body, dict) or body.get('status') != 'ok':
        fail(f'{what} not ok: {text[:400]}')
    return body


def main():
    # ---- 1) health ------------------------------------------------------
    status, text, body = call('GET', '/api/health')
    if status != 200:
        fail(f'GET /api/health -> HTTP {status}: {text[:400]}')
    if not isinstance(body, dict) or body.get('ok') is not True:
        fail(f'GET /api/health not ok: {text[:400]}')
    print(f'{P} health ok')

    # ---- 2) create session ---------------------------------------------
    status, text, body = call('POST', '/api/sessions', {'name': 'keys-lan'})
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

    key_a = fresh_key()   # browser 1
    key_b = fresh_key()   # browser 2 (a different cookie key)
    while key_b == key_a:
        key_b = fresh_key()

    main_py = session_file(sid, 'main.py')
    other_py = session_file(sid, 'other.py')

    try:
        # ---- 3) PUT the first file with key A ---------------------------
        must_ok(call('PUT', main_py, {'source': SOURCE_A}, token=token, key=key_a),
                'PUT main.py with key A')
        print(f'{P} put main.py with key A ok')

        # ---- 4) GET it back with the SAME key ---------------------------
        status, text, body = call('GET', main_py, token=token, key=key_a)
        if status != 200:
            fail(f'GET main.py with key A -> HTTP {status}: {text[:400]}')
        if not isinstance(body, dict) or body.get('source') != SOURCE_A:
            fail(f'GET main.py with key A source mismatch: '
                 f'{body.get("source") if isinstance(body, dict) else text[:400]!r}')
        print(f'{P} get main.py with key A returns the source')

        # ---- 5) GET with a WRONG key must not leak plaintext ------------
        status, text, body = call('GET', main_py, token=token, key=key_b)
        if MARKER_A in text:
            fail(f'GET main.py with key B leaked plaintext (HTTP {status}): {text[:400]}')
        if isinstance(body, dict) and body.get('source') == SOURCE_A:
            fail(f'GET main.py with key B returned the original source: {text[:400]}')
        print(f'{P} get main.py with the wrong key leaks nothing (HTTP {status})')

        # ---- 6) a second browser writes its own file in the SAME session -
        must_ok(call('PUT', other_py, {'source': SOURCE_B}, token=token, key=key_b),
                'PUT other.py with key B')
        # ... and the first browser's file is STILL readable with the first key.
        status, text, body = call('GET', main_py, token=token, key=key_a)
        if status != 200:
            fail(f'GET main.py with key A after key-B write -> HTTP {status}: {text[:400]}')
        if not isinstance(body, dict) or body.get('source') != SOURCE_A:
            fail(f'key-B write disturbed key-A file: '
                 f'{body.get("source") if isinstance(body, dict) else text[:400]!r}')
        print(f'{P} key-B write leaves key-A file readable')

        # The second browser can read back its own file with its own key.
        status, text, body = call('GET', other_py, token=token, key=key_b)
        if status != 200 or not isinstance(body, dict) or body.get('source') != SOURCE_B:
            fail(f'GET other.py with key B -> HTTP {status}: {text[:400]}')
        print(f'{P} key-B file readable with key B')

        # ---- 7) /api/master and /api/providers still answer 200 ---------
        for path in ('/api/master', '/api/providers'):
            status, text, _body = call('GET', path)
            if status != 200:
                fail(f'GET {path} -> HTTP {status}: {text[:400]}')
            print(f'{P} {path} -> 200')

    finally:
        # ---- cleanup: never leave the smoke session behind --------------
        call('DELETE', '/api/sessions/%s' % urllib.parse.quote(str(sid), safe=''),
             token=token)

    print('keys-lan: PASS')


if __name__ == '__main__':
    main()
