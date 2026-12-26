"""Headless Pygame runner. Runs only inside the networkless guest container.

Captures stdout/stderr, evaluates the last expression, and returns a screenshot
of the final pygame display surface as a base64 PNG in `frame`. Programs must
terminate on their own (a bounded frame loop, not `while True`); the supervisor
enforces a wall-clock budget.
"""
import ast
import base64
import contextlib
import io
import json
import os
import sys
import traceback
from pathlib import Path

os.environ['SDL_VIDEODRIVER'] = 'dummy'
os.environ['SDL_AUDIODRIVER'] = 'dummy'
os.environ['PYGAME_HIDE_SUPPORT_PROMPT'] = '1'

request = json.loads(sys.stdin.readline())

import pygame  # noqa: E402  (import after SDL env vars are set)

_surface = [None]
_real_set_mode = pygame.display.set_mode


def _patched_set_mode(size=(640, 480), *args, **kwargs):
    _surface[0] = _real_set_mode(size, *args, **kwargs)
    return _surface[0]


pygame.display.set_mode = _patched_set_mode

# Write the workspace files.
for name, source in request.get('files', {}).items():
    path = Path(name)
    if not path.parts or path.is_absolute() or '..' in path.parts:
        continue
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(source, encoding='utf8')

# A ".env" file becomes real environment variables.
if '.env' in request.get('files', {}):
    for line in request['files']['.env'].splitlines():
        line = line.strip()
        if not line or line.startswith('#') or '=' not in line:
            continue
        key, value = line.split('=', 1)
        os.environ[key.strip()] = value.strip()

filename = request.get('path') or '<console>'
sys.path[:0] = [str(Path(filename).absolute().parent), '/work', '/deps/site']
sys.dont_write_bytecode = True
scope = {'__name__': '__main__', '__file__': filename}

buf = io.StringIO()
status = 'ok'
error = None
value = None
try:
    with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
        tree = ast.parse(request.get('code', ''), filename)
        last = tree.body.pop() if tree.body and isinstance(tree.body[-1], ast.Expr) else None
        exec(compile(tree, filename, 'exec'), scope)
        if last:
            value = eval(compile(ast.Expression(last.value), filename, 'eval'), scope)
except SystemExit:
    pass
except Exception:
    status = 'error'
    error = traceback.format_exc()[-2000:]

frame = None
try:
    surf = _surface[0] or pygame.display.get_surface()
    if surf is not None:
        raw = io.BytesIO()
        pygame.image.save(surf, raw, 'PNG')
        frame = base64.b64encode(raw.getvalue()).decode('ascii')
except Exception:
    pass
finally:
    try:
        pygame.quit()
    except Exception:
        pass

result = {'status': status, 'output': buf.getvalue().splitlines(), 'frame': frame}
if status == 'error':
    result['error'] = error
elif value is not None:
    try:
        result['value'] = (json.dumps(value, allow_nan=False)
                           if type(value) in (int, float, bool, str)
                           else json.dumps(repr(value)))
    except (ValueError, OverflowError):
        result['value'] = json.dumps(str(value))

print(json.dumps(result), flush=True)
