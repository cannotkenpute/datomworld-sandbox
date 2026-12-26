import json
from pathlib import Path
import subprocess
import sys
import unittest


SCRIPT = Path(__file__).resolve().parents[2] / "resources" / "resolve.py"


class ResolverTest(unittest.TestCase):
    def test_bad_input_has_a_diagnostic_not_a_traceback(self):
        for raw in ("{", "[]", "{}", '{"files": [], "code": ""}',
                    '{"files": {"x.py": 1}, "code": ""}',
                    '{"files": {}, "code": null}', '{"files": {}, "code": "import ("}'):
            with self.subTest(raw=raw):
                result = self.invoke(raw)
                self.assertNotEqual(result.returncode, 0)
                self.assertTrue(result.stderr)
                self.assertNotIn("Traceback", result.stderr)
                self.assertEqual(result.stdout, "")

    def test_local_modules_and_packages_shadow_mappings(self):
        files = {"requests.py": "import colorama", "PIL/__init__.py": "",
                 "numpy/helper.py": "", "draft.py": "def incomplete("}
        self.assertEqual(self.resolve("import requests, PIL, numpy", files), ["colorama"])

    def test_only_mapped_absolute_imports(self):
        code = """
import os, requests.sessions as s, numpy as np, fictional_package
from PIL.Image import open
from . import matplotlib
from .bs4 import x
# import scipy
text = 'import flask'
def main():
    import pandas, requests
raise RuntimeError('never execute')
"""
        files = {"helper.py": "import yaml, colorama", "data.txt": "import scipy"}
        self.assertCountEqual(self.resolve(code, files),
                              ["requests", "numpy", "Pillow", "pandas", "PyYAML", "colorama"])

    def test_version_forms(self):
        lines = ["example~=1.2rc1,!=1.3.*", "demo==1!2.0.post1+cpu.2", "lib==3.*"]
        self.assertEqual(self.resolve("", {"requirements.txt": "\n".join(lines)}), lines)

    def test_invalid_requirement_rejects_whole_manifest(self):
        for bad in ("--index-url example", "-r file", "./local", "pkg @ https://host",
                    "https://host", "pkg.whl", "pkg.tar.gz", "a[b]", "a; marker",
                    "a #ok\n--pre", "a b", "a==", "a===1", "a>=latest", "a>=1.*",
                    "a~=1", "a==1,other", "a==1;whoami", "pkg-", "a==1\\"):
            with self.subTest(bad=bad):
                result = self.invoke(json.dumps({"files": {"requirements.txt": "ok\n" + bad},
                                                 "code": ""}))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("requirements.txt", result.stderr)
                self.assertEqual(result.stdout, "")

    def invoke(self, raw):
        self.assertTrue(SCRIPT.is_file(), "missing resolver")
        return subprocess.run(
            [sys.executable, "-I", "-c", SCRIPT.read_text(encoding="utf-8")],
            input=raw, text=True, capture_output=True, timeout=5,
        )

    def resolve(self, code, files):
        result = self.invoke(json.dumps({"code": code, "files": files}))
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout)

    def test_manifest_overrides_imports(self):
        manifest = "# packages\nDemo_pkg.x-2 >= 1.0, < 2 # comment\r\n\ncolorama==0.4.6"
        self.assertEqual(self.resolve("import pandas", {"requirements.txt": manifest}),
                         ["Demo_pkg.x-2>=1.0,<2", "colorama==0.4.6"])
        self.assertEqual(self.resolve("import pandas", {"requirements.txt": ""}), [])
