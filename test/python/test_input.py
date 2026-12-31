"""Run with DAO_DOCKER_TEST=1 and the pinned image installed."""
import json
import os
from pathlib import Path
import subprocess
import unittest
import uuid


@unittest.skipUnless(os.getenv('DAO_DOCKER_TEST'), 'Docker integration')
class InputTest(unittest.TestCase):
    def setUp(self):
        self.request = dict(name='dao-py-'+str(uuid.uuid4()), cpuCores=1, storageMb=16,
                            files={}, path=None, active=False)

    def call(self, code, **kw):
        script = Path(__file__).resolve().parents[2] / 'resources/box.py'
        data = json.dumps(dict(self.request, code=code, **kw))
        r = json.loads(subprocess.check_output(['/usr/bin/python3','-I',script],
                                              input=data.encode(),timeout=25))
        self.request.update(active=r.get('active'), packages=r.get('packages'))
        return r

    def tearDown(self):
        self.call('',stop=True)

    def test_dialogue(self):
        r = self.call("import os\nprint(os.getpid())\nx=input('♥? ')\nprint(os.getpid())\ny=input()\nprint(x+':'+y)")
        self.assertEqual('ok',r['status'],r)
        key = r['value']['daoInput']
        self.assertEqual('♥? ',r['value']['prompt'])
        reply = '# dao:stdin '+json.dumps(dict(id=key,line='h'))
        second = self.call(reply)
        self.assertEqual(r['output'],second['output'])
        self.assertEqual('error',self.call(reply)['status'])
        last = self.call('# dao:stdin '+json.dumps(dict(id=second['value']['daoInput'],line='')))
        self.assertEqual(['h:'],last['output'])
        self.assertEqual(42,self.call('6*7')['value'])

    def test_tk_sibling_does_not_break_console_input(self):
        self.request['files'] = {'main.py': 'import tkinter as tk\nroot = tk.Tk()',
                                 'blackjack.py': "bill = input('Bill? ')\nprint('got ' + bill)"}
        first = self.call(self.request['files']['blackjack.py'], path='blackjack.py')
        self.assertEqual('ok', first['status'], first)
        self.assertEqual('Bill? ', first['value']['prompt'])
        done = self.call('# dao:stdin ' + json.dumps(dict(id=first['value']['daoInput'], line='100')))
        self.assertEqual(['got 100'], done['output'])

    def test_restart(self):
        self.assertIn('daoInput', self.call('input()')['value'])
        self.assertEqual(7,self.call('7')['value'])
