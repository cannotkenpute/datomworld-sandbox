import base64
import json
import os
from pathlib import Path
import subprocess
import unittest
import uuid


@unittest.skipUnless(os.getenv('DAO_DOCKER_TEST'), 'Docker integration')
class WindowTest(unittest.TestCase):
    def setUp(self):
        self.request = dict(name='dao-py-'+str(uuid.uuid4()), cpuCores=1, storageMb=32,
                            files={}, path=None, active=False)

    def call(self, code, **kw):
        script = Path(__file__).resolve().parents[2]/'resources/box.py'
        data = json.dumps(dict(self.request,code=code,**kw))
        r = json.loads(subprocess.check_output(['/usr/bin/python3','-I',script],input=data.encode(),timeout=30))
        self.request.update(active=r.get('active'),packages=r.get('packages'))
        return r

    def tearDown(self):
        self.call('',stop=True)

    def test_window(self):
        r = self.call("""import tkinter as tk
root = tk.Tk()
root.title('Native Tk')
root.geometry('400x300+0+0')
e = tk.Entry(root)
e.place(x=10,y=10,width=230,height=40)
root.update()
e.focus_force()
root.bind_all('<KeyPress>',lambda ev: print('KEY',ev.keysym,ev.char,flush=True))
root.bind_all('<FocusIn>',lambda ev: print('FOCUS',ev.widget,flush=True))
def click():
    print('hello',e.get(),flush=True)
    root.destroy()
tk.Button(root,text='Submit',command=click).place(x=10,y=60,width=230,height=50)
root.mainloop()
""")
        self.assertEqual('ok',r['status'],r.get('error'))
        key = r['value']['daoGui']
        self.assertTrue(base64.b64decode(r['value']['frame']).startswith(b'\xff\xd8'))
        def poll(events):
            return self.call('# dao:gui '+json.dumps(dict(id=key,events=events)))
        self.assertEqual('error',self.call('# dao:gui {"id":"wrong"}')['status'])
        out=list(r['output'])
        for _ in range(15):
            if 'FOCUS .!entry' in out: break
            out.extend(poll([]).get('output',[]))
        for events in [[['down',35,38,1],['up',35,38,1]], [['key','a',True],['key','a',False]], [['down',40,99,1],['up',40,99,1]],[],[],[]]:
            result=poll(events)
            out.extend(result.get('output',[]))
            if not result.get('value'): break
        self.assertIn('hello a',out)
        self.assertEqual(42,self.call('6*7')['value'])