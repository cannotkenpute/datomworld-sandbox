"""End-to-end test against a running DaoSandbox origin."""
import json, sys, urllib.request

root = sys.argv[1] + '/api/sessions'
token = None

def call(method, endpoint='', **body):
    data = json.dumps(body).encode() if body else None
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    with urllib.request.urlopen(urllib.request.Request(root + endpoint, data, headers, method=method), timeout=45) as res:
        return json.load(res)

session = call('POST', name='Yin frontend smoke')
token = session['token']
root += '/' + session['id']
try:
    mode = call('GET')['session']['sandbox']['mode']
    assert mode == 'yin.vm', mode
    for path, code in [('main.clj', '(defn twice [x] (* x 2)) (println (twice 21))'),
                       ('main.php', '<?php $x = 7; print($x * 6);'),
                       ('main.py', 'def twice(x): return x * 2\nx = 20\nx += 1\nprint(twice(x))')]:
        call('PUT', '/files/' + path, source=code)
        for op, args in [('run', dict(path=path)), ('eval', dict(code=code, path=path))]:
            result = call('POST', '/' + op, **args)
            print(path, op, result)
            assert result['status'] == 'ok' and result['output'] == ['42'], result
    for path, code in [('example.xyz', 'print(42)'), ('bad.py', 'import os'), ('bad.clj', '#=(+ 1 2)')]:
        result = call('POST', '/eval', code=code, path=path)
        assert result['status'] == 'error', result
        print(path, result['error'][:100])
finally:
    call('DELETE')