"""An unrelated graphics file must not change how another program runs."""
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('dao_box', Path(__file__).resolve().parents[2] / 'resources' / 'box.py')
box = importlib.util.module_from_spec(spec)
spec.loader.exec_module(box)


class GraphicsRoutingTest(unittest.TestCase):
    def test_only_reachable_files_enable_tk(self):
        files = {'main.py': 'import tkinter as tk\nroot = tk.Tk()',
                 'blackjack.py': 'n = input("Total? ")\nprint(n)'}
        self.assertFalse(box.uses_tk({'code': files['blackjack.py'], 'path': 'blackjack.py', 'files': files}))
        self.assertTrue(box.uses_tk({'code': files['main.py'], 'path': 'main.py', 'files': files}))
        files['launcher.py'] = 'import helper'
        files['helper.py'] = 'from tkinter import Tk'
        self.assertTrue(box.uses_tk({'code': files['launcher.py'], 'path': 'launcher.py', 'files': files}))
