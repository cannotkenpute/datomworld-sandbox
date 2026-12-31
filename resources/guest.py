"""Runs only in the offline container. Editor files override generated files."""
import ast
import json
import os
from pathlib import Path
import sys

import builtins
import io

channel = sys.stdin
request = json.loads(channel.readline())
sys.stdin = io.StringIO('')


def read_input(prompt='', /):
    if request.get('gui'):
        raise EOFError('Use a Tk Entry or simpledialog for input in GUI programs')
    print(request['marker'] + '?' + json.dumps(str(prompt)), flush=True)
    answer = channel.readline()
    if not answer:
        raise EOFError('Input cancelled')
    return json.loads(answer)


builtins.input = read_input
for name, source in request['files'].items():
    path = Path(name)
    if not path.parts or path.is_absolute() or '..' in path.parts:
        raise ValueError('Invalid workspace path')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(source, encoding='utf8')

# A ".env" file in the workspace becomes real environment variables.
if '.env' in request['files']:
    for line in request['files']['.env'].splitlines():
        line = line.strip()
        if not line or line.startswith('#') or '=' not in line:
            continue
        key, value = line.split('=', 1)
        os.environ[key.strip()] = value.strip()

filename = request.get('path') or '<console>'
sys.argv = [filename]
sys.path[:0] = [str(Path(filename).absolute().parent), '/work', '/deps/site']
sys.dont_write_bytecode = True
scope = {'__name__': '__main__', '__file__': filename}
# Preserve the original REPL's plain function definitions across runs and
# snapshot restores, without replaying top-level statements or decorators.
if not request.get('path'):
    for name, source in request['files'].items():
        if not name.endswith('.py'):
            continue
        try:
            nodes = ast.parse(source, name).body
        except SyntaxError:
            continue
        for node in nodes:
            if (isinstance(node, ast.FunctionDef) and not node.decorator_list
                    and not node.args.defaults and not any(node.args.kw_defaults)
                    and not node.returns and not getattr(node, 'type_params', ())
                    and not any(a.annotation for a in ast.walk(node.args) if isinstance(a,ast.arg))):
                exec(compile(ast.Module(body=[node], type_ignores=[]), name, 'exec'), scope)
tree = ast.parse(request['code'], filename)
last = tree.body.pop() if tree.body and isinstance(tree.body[-1], ast.Expr) else None
exec(compile(tree, filename, 'exec'), scope)
if last:
    value = eval(compile(ast.Expression(last.value), filename, 'eval'), scope)
    if value is not None and not request.get('gui'):
        try:
            text = json.dumps(value, allow_nan=False) if type(value) in (int, float, bool, str) else json.dumps(repr(value))
        except (ValueError, OverflowError):
            text = json.dumps(str(value))
        print(request['marker'] + text)
