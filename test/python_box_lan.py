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
    assert mode == 'python.box', mode
    source = 'def square(x): return x * x\nprint(square(6))\n'
    call('PUT','/files/main.py', source=source)
    result = call('POST','/run', path='main.py')
    print(mode, result)
    assert result['output'] == ['36'] and result['status'] == 'ok'
    assert call('POST','/eval', code='6 * 7')['value'] == 42
    for code in ['x = 42', "import tkinter as tk\n\n# Create the main window\nroot = tk.Tk()\n\n# Create a label widget\nlabel = tk.Label(root, text=\"Pong\")\n\n# Pack the label widget to the window\nlabel.pack()\n\n# Start the main event loop\nroot.mainloop()\n\n# Create the main window\nroot = tk.Tk()\n"]:
        result = call('POST','/eval', code=code)
        print(result['error'])
        assert result['status'] == 'error' and 'python3:core' in result['error']
    assert call('POST','/eval', path='main.php', code='1+2')['status'] == 'error'
finally:
    call('DELETE')
