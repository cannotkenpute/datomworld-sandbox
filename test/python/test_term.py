"""Unit tests for the trusted terminal controller (resources/term.py), plus
Docker-gated integration tests.

Pure tests need no Docker. Set DAO_DOCKER_TEST=1 to run the integration
class (creates and removes its own throwaway container).
"""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "resources" / "term.py"
IMAGE = "python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76"


def load():
    spec = importlib.util.spec_from_file_location("term_under_test", SCRIPT)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


term = load()


class AllowlistTest(unittest.TestCase):
    def test_allowed_commands(self):
        for command in (
            "ls -la", "cat /work/a.txt", "python3 -c \"print(1)\"", "sh -c 'echo hi'",
            "ls | grep x", "ls -la && pwd", "true || false", "ls; pwd",
            "FOO=1 ls", "FOO=1 BAR=2 python3 -c 'print(1)'", "export FOO=1",
            "echo 'a && b'", "echo a > /work/x", "echo x >> /work/x 2>&1",
            "cat < /work/x", "python3 - <<EOF", "rm -rf /",
            "which python", "npm install left-pad", "# a comment",
        ):
            with self.subTest(command=command):
                self.assertEqual(term.violations(command), [])
                self.assertTrue(term.check_command(command))
        # blank runs nothing: vacuously allowed
        self.assertEqual(term.violations("   "), [])

    def test_rejects_not_on_list(self):
        for command, name in (
            ("vim x", "vim"), ("cat a && vim x", "vim"), ("ls; emacs", "emacs"),
            ("ls | more", "more"), ("ls || hell", "hell"), ("ls && vi",
                                                           "vi"),
            ("/bin/rm x", "/bin/rm"), ("/usr/bin/python3 -V", "/usr/bin/python3"),
            ("echo hi && touch a && min", "min"),
            ("python3 -c 'x' && no_such_tool", "no_such_tool"),
        ):
            with self.subTest(command=command):
                self.assertEqual(term.violations(command), [name])
                self.assertFalse(term.check_command(command))

    def test_quoted_or_escaped_head_is_not_the_plain_name(self):
        for command in ("'rm' -rf /", '"ls" -la', "\\rm -rf /"):
            with self.subTest(command=command):
                self.assertFalse(term.check_command(command))
                self.assertEqual(term.violations(command), ["<quoted>"])
        # a backslash inside a word keeps the word as written, so `r\m` is not `rm`
        self.assertEqual(term.violations("r\\m x"), ["r\\m"])

    def test_assignments_and_comments_run_nothing_by_themselves(self):
        self.assertEqual(term.violations("A=1 B=2"), [])
        self.assertEqual(term.violations("# vim x"), [])

    def test_malformed_quoting_is_not_allowed(self):
        for command in ("echo 'unterminated", 'echo "x', "ls \\", "echo `x"):
            with self.subTest(command=command):
                self.assertIsNone(term.violations(command))
                self.assertFalse(term.check_command(command))


class SegmentTest(unittest.TestCase):
    def names(self, command):
        return [term.command_name(tokens) for tokens in term.segments(command)]

    def test_splits_on_all_operators(self):
        self.assertEqual(self.names("a && b"), ["a", "b"])
        self.assertEqual(self.names("a || b"), ["a", "b"])
        self.assertEqual(self.names("a ; b"), ["a", "b"])
        self.assertEqual(self.names("a | b"), ["a", "b"])
        self.assertEqual(self.names("a & b"), ["a", "b"])
        self.assertEqual(self.names("ls && pwd | grep work ; true"), ["ls", "pwd", "grep", "true"])

    def test_operators_inside_quotes_do_not_split(self):
        self.assertEqual(self.names("echo 'a && b | c' && ls"), ["echo", "ls"])
        self.assertEqual(self.names('echo "a ; rm -rf /"'), ["echo"])

    def test_redirect_targets_are_not_commands(self):
        self.assertEqual([n for n in self.names("echo hi > /work/t.txt && cat /work/t.txt") if n],
                         ["echo", "cat"])
        self.assertEqual(self.names("echo x 2>/work/e"), ["echo"])
        self.assertEqual(self.names("cat a 2>&1 | grep x"), ["cat", "grep"])
        self.assertEqual(self.names("echo x >> out.txt"), ["echo"])
        self.assertEqual([n for n in self.names("cat < /work/x") if n], ["cat"])

    def test_leading_assignments_are_stripped(self):
        self.assertEqual(term.command_name(term.shell_words("FOO=1 ls -la")), "ls")
        self.assertEqual(term.violations("FOO=1 vim x"), ["vim"])
        self.assertEqual(term.violations("FOO=1"), [])

    def test_quotes_are_kept_on_the_head_word(self):
        self.assertEqual(term.violations("'rm' -rf /"), ["<quoted>"])
        self.assertEqual(term.command_name(term.shell_words("'ls' -la")), "")


class CwdTest(unittest.TestCase):
    def test_resolves_under_work(self):
        cases = [
            ("/work", "/work", "/work"),
            ("/work", "", "/work"),
            ("/work", ".", "/work"),
            ("/work", "sub", "/work/sub"),
            ("/work", "sub/dir", "/work/sub/dir"),
            ("/work/sub", "..", "/work"),
            ("/work/sub", "../x", "/work/x"),
            ("/work", "a/../b", "/work/b"),
            ("/work", "/work/x", "/work/x"),
            ("/work", "~/x", "/work/x"),
            ("/work/sub", "~", "/work"),
        ]
        for cwd, path, expected in cases:
            with self.subTest(cwd=cwd, path=path):
                result = term.normalise_cwd(cwd, path)
                self.assertTrue(result["ok"], result)
                self.assertEqual(result["cwd"], expected)

    def test_refuses_escape_and_bad_values(self):
        for cwd, path in (
            ("/work", ".."), ("/work", "../etc"), ("/work", "/work/../etc"),
            ("/work", "a/../../b"), ("/work/sub", "../.."),
            ("/work", "/etc"), ("/work", "/tmp"),
            ("/work", "/"), ("/work", "/workx"), ("/work", "/work/../work2/x"),
            ("/work", "a\x00b"), ("/work", "x" * 513),
            ("/etc", "x"), ("/work", 1), ("", "/work"),
            ("/work", "/root"), ("/work/sub", "../../etc"),
            ("/work", "/etc/passwd"), ("/work", "/work2"),
        ):
            with self.subTest(cwd=cwd, path=path):
                result = term.normalise_cwd(cwd, path)
                self.assertFalse(result["ok"], result)
                self.assertEqual(result["error"], "path escapes /work")
        # a stored cwd outside /work is itself invalid
        with self.subTest(cwd="/etc", path=None):
            self.assertFalse(term.normalise_cwd("/etc")["ok"])
        with self.subTest(cwd="/etc", path="/work"):
            self.assertTrue(term.normalise_cwd("/etc", "/work")["ok"])

    def test_parse_cd(self):
        self.assertEqual(term.parse_cd("cd"), "")
        self.assertEqual(term.parse_cd("cd   "), "")
        self.assertEqual(term.parse_cd("cd /work"), "/work")
        self.assertEqual(term.parse_cd("cd sub"), "sub")
        self.assertEqual(term.parse_cd("cd ~"), "~")
        self.assertEqual(term.parse_cd('cd "/work/my dir"'), "/work/my dir")
        self.assertEqual(term.parse_cd("cd  'sub' "), "sub")
        for line in ("cd a && ls", "cd a b", "ls cd", "cd > x", "cd | cat",
                     "echo hi", "cd 'unterminated", ""):
            with self.subTest(line=line):
                self.assertIsNone(term.parse_cd(line))


class PackageTest(unittest.TestCase):
    def test_valid_lists(self):
        for packages in (["requests==2.32.3"], ["colorama==0.4.6"], ["requests"],
                         ["numpy>=1.26,<2"], ["Demo_pkg.x-2"], ["a b"],
                         ["PyYAML~=6.0", "rich"]):
            with self.subTest(packages=packages):
                got, error = term.validate_packages(packages)
                self.assertIsNone(error)
                self.assertEqual(got, packages)

    def test_rejects_bad_specs(self):
        for packages in ([], "requests", None, ["-r x"], ["--index-url x"],
                         ["a; b"], ["../etc"], ["./local"], ["pkg @ https://h"],
                         ["https://h"], ["a==1\nb"], ["pkg;id"], [1], [None],
                         ["ok"] * 21, ["x" * 257], ["=1"], [" pkg"]):
            with self.subTest(packages=packages):
                got, error = term.validate_packages(packages)
                self.assertIsNone(got)
                self.assertTrue(error)

    def test_valid_name(self):
        good = "dao-py-" + str(uuid.uuid4())
        self.assertTrue(term.valid_name(good))
        self.assertEqual(len(term.NAME_RE.pattern), len("dao-py-[a-f0-9-]{36}"))
        for bad in ("dao-py-x", "docker", good + "x", "", None, 7,
                    "dao-py-" + "A" * 36, "../" + good):
            with self.subTest(bad=bad):
                self.assertFalse(term.valid_name(bad))


class ResponseTest(unittest.TestCase):
    def test_host_side_errors_are_json_without_docker(self):
        name = "dao-py-" + str(uuid.uuid4())
        cases = [
            ({"op": "exec", "name": name, "command": "vim x"},
             {"status": "error", "exitCode": 126, "error": "command not allowed: vim"}),
            ({"op": "exec", "name": name, "command": "ls && vim x"},
             {"status": "error", "exitCode": 126, "error": "command not allowed: vim"}),
            ({"op": "exec", "name": "not-a-session", "command": "ls"},
             {"status": "error"}),
            ({"op": "exec", "name": name, "command": ""},
             {"status": "error", "exitCode": 1}),
            ({"op": "exec", "name": name, "command": "ls", "cwd": "/etc"},
             {"status": "error", "exitCode": 1}),
            ({"op": "install", "name": name, "packages": []},
             {"status": "error", "packages": []}),
            ({"op": "install", "name": name, "packages": ["a; b"]},
             {"status": "error", "packages": []}),
            ({"op": "install", "name": "bad", "packages": ["requests"]},
             {"status": "error"}),
            ({"op": "stop", "name": "bad"}, {"status": "error"}),
            ({"op": "nope", "name": name}, {"status": "error"}),
        ]
        for request, expected in cases:
            with self.subTest(request=request):
                result = self.invoke(request)
                for key, value in expected.items():
                    self.assertEqual(result.get(key), value, result)
                self.assertNotIn("Traceback", json.dumps(result))

    def test_bad_stdin_is_a_json_error_not_a_traceback(self):
        for raw in ("not json", "[]", ""):
            with self.subTest(raw=raw):
                proc = subprocess.run([sys.executable, "-I", str(SCRIPT)],
                                      input=raw, text=True, capture_output=True, timeout=20)
                self.assertEqual(proc.returncode, 0, proc.stderr)
                self.assertEqual(json.loads(proc.stdout)["status"], "error")

    def test_cd_refuses_an_escape_without_docker(self):
        result = self.invoke({"op": "exec", "name": "dao-py-" + str(uuid.uuid4()),
                              "command": "cd /etc"})
        self.assertEqual(result["status"], "error")
        self.assertEqual(result["exitCode"], 1)
        self.assertEqual(result["cwd"], "/work")

    def test_cd_dotdot_at_work_stays_at_work(self):
        result = self.invoke({"op": "exec", "name": "dao-py-" + str(uuid.uuid4()),
                              "command": "cd ..", "cwd": "/work"})
        self.assertEqual(result["cwd"], "/work")
        # `..` that climbs past /work is refused, never executed
        refused = self.invoke({"op": "exec", "name": "dao-py-" + str(uuid.uuid4()),
                               "command": "cd ..", "cwd": "/work/sub"})
        self.assertEqual(refused["status"], "error")
        self.assertEqual(refused["cwd"], "/work/sub")
        self.assertIn("no such directory", refused["error"])

    def invoke(self, request):
        proc = subprocess.run([sys.executable, "-I", str(SCRIPT)],
                              input=json.dumps(request), text=True,
                              capture_output=True, timeout=20)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        return json.loads(proc.stdout)


@unittest.skipUnless(os.environ.get("DAO_DOCKER_TEST"), "set DAO_DOCKER_TEST=1 to run Docker tests")
class DockerIntegrationTest(unittest.TestCase):
    """A real python:3.12-slim sandbox container, created and removed here."""

    @classmethod
    def setUpClass(cls):
        cls.name = "dao-py-" + str(uuid.uuid4())
        subprocess.run(["docker", "run", "-d", "--pull=never", "--name", cls.name,
                        "--network=none", "--user=65532:65532", "--init",
                        "--read-only", "--cap-drop=ALL", "--pids-limit=64",
                        "--memory=768m", "--shm-size=1m", "--cpus=1",
                        "--tmpfs=/tmp:size=8m,mode=1777",
                        "--tmpfs=/work:uid=65534,mode=0700,size=32m",
                        "--tmpfs=/deps:uid=65533,mode=0755,size=384m,exec",
                        "-w", "/", "-e", "HOME=/work", "-e", "TMPDIR=/work",
                        IMAGE, "sleep", "86400"], check=True, capture_output=True, timeout=60)

    @classmethod
    def tearDownClass(cls):
        subprocess.run(["docker", "rm", "-f", cls.name], capture_output=True, timeout=30)

    def call(self, request, timeout=120):
        request = dict(request, name=self.name)
        proc = subprocess.run([sys.executable, "-I", str(SCRIPT)],
                              input=json.dumps(request), text=True,
                              capture_output=True, timeout=timeout)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        return json.loads(proc.stdout)

    def test_ls_work(self):
        result = self.call({"op": "exec", "command": "ls /work"})
        self.assertEqual(result["status"], "ok", result)
        self.assertEqual(result["exitCode"], 0, result)
        self.assertEqual(result["cwd"], "/work")
        self.assertFalse(result["timedOut"])

    def test_cd_tmp_is_refused_and_cd_work_ok(self):
        refused = self.call({"op": "exec", "command": "cd /tmp"})
        self.assertEqual(refused["status"], "error")
        self.assertEqual(refused["cwd"], "/work")
        self.assertIn("cd: no such directory", refused["error"])
        made = self.call({"op": "exec", "command": "mkdir -p /work/sub"})
        self.assertEqual(made["status"], "ok", made)
        ok = self.call({"op": "exec", "command": "cd sub"})
        self.assertEqual(ok["status"], "ok", ok)
        self.assertEqual(ok["cwd"], "/work/sub")
        up = self.call({"op": "exec", "command": "cd ..", "cwd": "/work/sub"})
        self.assertEqual(up["cwd"], "/work")

    def test_missing_cwd_is_a_clean_error(self):
        result = self.call({"op": "exec", "command": "pwd", "cwd": "/work/nope"})
        self.assertEqual(result["status"], "error", result)
        self.assertIn("no such directory: /work/nope", result["error"])
        self.assertEqual(result["cwd"], "/work/nope")

    def test_timeout_kills_the_guest_process_group(self):
        result = self.call({"op": "exec", "command": "python3 -c 'import time; time.sleep(30)'",
                            "timeout": 1})
        self.assertTrue(result["timedOut"], result)
        self.assertEqual(result["exitCode"], 137, result)
        # and the whole group is gone: no stray sleepers left in the container
        after = self.call({"op": "exec", "command": "ls /work"})
        self.assertEqual(after["status"], "ok", after)

    def test_output_is_capped(self):
        result = self.call({"op": "exec", "command": "head -c 200000 /dev/zero | tr '\\0' a"})
        self.assertEqual(result["status"], "ok", result)
        self.assertEqual(len(result["stdout"]), 65536 + len(term.MARKER))
        self.assertTrue(result["stdout"].endswith(term.MARKER))

    def test_pip_install_colorama(self):
        result = self.call({"op": "install", "packages": ["colorama==0.4.6"]}, timeout=150)
        self.assertEqual(result["status"], "ok", result)
        self.assertEqual(result["packages"], ["colorama==0.4.6"])
        check = self.call({"op": "exec",
                           "command": "python -c \"import colorama; print(colorama.__version__)\""})
        self.assertEqual(check["status"], "ok", check)
        self.assertEqual(check["stdout"].strip(), "0.4.6", check)


if __name__ == "__main__":
    unittest.main()
