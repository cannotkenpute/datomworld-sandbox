"""Isolated virtual display. Runs inside the networkless guest, never on the host."""
import base64
import io
import json
import os
import subprocess as sp
import sys
import threading
import time
from PIL import Image
from Xlib import display, X, XK
from Xlib.ext import xtest

WIDTH, HEIGHT = 900, 570
os.environ.update(DISPLAY=':77', XDG_CACHE_HOME='/tmp/cache', XDG_CONFIG_HOME='/tmp/config')


def launch(*argv):
    return sp.Popen(argv,stdin=sp.DEVNULL,stdout=sp.DEVNULL,stderr=sp.DEVNULL)


def start():
    xvfb=launch('Xvfb',':77','-screen','0',f'{WIDTH}x{HEIGHT}x24','-ac','-nolisten','tcp','-nolock','-noreset')
    for _ in range(100):
        if xvfb.poll() is not None:
            raise RuntimeError('Private X display failed to start')
        try:
            d=display.Display(':77')
            break
        except Exception:
            time.sleep(.025)
    else:
        raise RuntimeError('Private X display was not ready')
    d.screen().root.change_attributes(background_pixel=0x303641)
    d.screen().root.clear_area()
    d.sync()
    wm=launch('openbox','--sm-disable')
    for _ in range(50):
        if d.screen().root.get_full_property(d.intern_atom('_NET_SUPPORTING_WM_CHECK'),X.AnyPropertyType):
            break
        time.sleep(.02)
    return d,xvfb,wm


KEYS={'Enter':'Return','Backspace':'BackSpace','Control':'Control_L','Shift':'Shift_L',
      'Meta':'Super_L','Alt':'Alt_L','ArrowLeft':'Left','ArrowRight':'Right',
      'ArrowDown':'Down','ArrowUp':'Up','PageUp':'Prior','PageDown':'Next'}


DEBUG=[]
def inject(d,events):
    for e in events[:128]:
        kind=e[0]
        if kind=='key':
            key=e[1]
            sym=ord(key) if len(key)==1 else XK.string_to_keysym(KEYS.get(key,key))
            if not sym:
                continue
            code=d.keysym_to_keycode(sym)
            DEBUG.append(str((sym,code,d.get_input_focus().focus)))
            if code:
                xtest.fake_input(d,X.KeyPress if e[2] else X.KeyRelease,code)
        elif kind in ('move','down','up'):
            x=max(0,min(WIDTH-1,int(e[1])))
            y=max(0,min(HEIGHT-1,int(e[2])))
            xtest.fake_input(d,X.MotionNotify,x=x,y=y)
            if kind!='move' and e[3] in (1,2,3,4,5):
                xtest.fake_input(d,X.ButtonPress if kind=='down' else X.ButtonRelease,e[3])
    d.sync()
    if events:
        time.sleep(.018)


def frame(d):
    raw=d.screen().root.get_image(0,0,WIDTH,HEIGHT,X.ZPixmap,0xffffffff)
    im=Image.frombytes('RGB',(WIDTH,HEIGHT),raw.data,'raw','BGRX')
    buf=io.BytesIO()
    im.save(buf,'JPEG',quality=84,subsampling=0)
    if buf.tell()>320000:
        buf=io.BytesIO()
        im.save(buf,'JPEG',quality=55)
    return base64.b64encode(buf.getvalue()).decode('ascii')


def main():
    request=json.loads(sys.stdin.readline())
    d,xvfb,wm=start()
    proc=sp.Popen(['/usr/local/bin/python','-I','-u','-c',request.pop('runner')],
                  stdin=sp.PIPE,stdout=sp.PIPE,stderr=sp.STDOUT)
    proc.stdin.write(json.dumps(request).encode()+b'\n')
    proc.stdin.close()
    output=bytearray()
    def drain():
        total=0
        while chunk:=proc.stdout.read1(4096):
            total+=len(chunk)
            if total>65536:
                output.extend(b'Output exceeded 64 KiB')
                proc.kill()
                return
            output.extend(chunk)
    reader=threading.Thread(target=drain,daemon=True)
    reader.start()
    prev=None
    time.sleep(.18)
    while True:
        done=proc.poll() is not None
        if done:
            reader.join(.2)
        data=bytes(output)
        del output[:len(data)]
        snap=None if done else frame(d)
        print(json.dumps(dict(done=done,failed=bool(proc.returncode),
            output=DEBUG+data.decode('utf8','replace').splitlines(),frame=snap if snap!=prev else None)),flush=True)
        if done:
            break
        prev=snap
        line=sys.stdin.readline()
        if not line:
            break
        inject(d,json.loads(line))
    for child in (proc,wm,xvfb):
        if child.poll() is None:
            child.terminate()


if __name__=='__main__':
    main()