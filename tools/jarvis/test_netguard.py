"""jarvis_netguard: no suite of this directory reaches a real server, and a test that tries fails."""
import ast
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

import jarvis_netguard as N
from jarvis_fixtures import Fx

HERE = os.path.dirname(os.path.abspath(__file__))
OUTSIDE = "192.0.2.1"  # TEST-NET-1: nobody has it, should the guard ever fail


class NetGuardTest(unittest.TestCase):
    def setUp(self):
        td = tempfile.TemporaryDirectory(prefix="jarvis-guard-")
        self.addCleanup(td.cleanup)
        self.root = td.name

    def suite(self, body, **env):
        """(did it pass, its output) of a suite with this one test, run on its own with its own log."""
        with open(os.path.join(self.root, "test_x.py"), "w", encoding="utf-8") as f:
            f.write("import os, socket, subprocess, sys, threading, unittest\nfrom unittest import mock\n"
                    "import jarvis_fixtures\nimport cr_digest\n\n\nclass X(unittest.TestCase):\n    def test_x(self):\n"
                    + textwrap.indent(textwrap.dedent(body), " " * 8))
        log = os.path.join(self.root, "log")
        open(log, "w").close()
        r = subprocess.run([sys.executable, "-m", "unittest", "test_x"], cwd=self.root, capture_output=True, text=True, timeout=60,
                           env=dict(os.environ, PYTHONPATH=os.pathsep.join((N.SITE, HERE)), JARVIS_NET_LOG=log, **env))
        self.assertIn("Ran 1 test", r.stderr)
        return r.returncode == 0, r.stderr

    def fails(self, body, to=OUTSIDE):
        ok, err = self.suite(body)
        self.assertFalse(ok, body)
        self.assertIn("reached for the network", err)
        self.assertIn(to, err)
        self.assertIn("FAILED (failures=1)", err)  # by the guard alone, every check of the body held

    def test_an_attempt_fails_the_test_though_the_code_swallows_the_error(self):
        self.fails(f"""
            with socket.socket() as s, self.assertRaisesRegex(OSError, "tests stay on loopback"):
                s.connect(("{OUTSIDE}", 8080))
            """)
        self.fails(f"""
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self.addCleanup(s.close)
            with self.assertRaisesRegex(OSError, "tests stay on loopback"):
                s.sendto(b"x", ("{OUTSIDE}", 53))
            """)
        self.fails("""
            with self.assertRaisesRegex(OSError, "tests stay on loopback"):
                socket.getaddrinfo("models.invalid", 80)
            """, "models.invalid")

    def test_the_briefing_without_the_test_address_fails_the_test(self):
        # what reached the real server until F8: the model asked with an environment that names no address
        self.fails(f"""
            env = jarvis_fixtures.Fx().env()
            del env.environ["JARVIS_LLM_URL"]
            os.makedirs(env.state_dir, exist_ok=True)
            with open(os.path.join(env.state_dir, "config.json"), "w") as f:
                f.write('{{"llmUrl": "http://{OUTSIDE}:8080/v1"}}')
            self.assertIsNone(cr_digest.llm_summary(env, "x"))
            """)

    def test_an_attempt_of_a_test_inside_another_one_fails_the_outer_one(self):
        self.fails(f"""
            class Inner(unittest.TestCase):
                def runTest(self):
                    socket.create_connection(("{OUTSIDE}", 8080), 1)
            res = unittest.TestResult()
            Inner().run(res)
            self.assertEqual((len(res.errors), len(res.failures)), (1, 1))
            clean = unittest.TestResult()
            unittest.FunctionTestCase(lambda: None).run(clean)
            self.assertTrue(clean.wasSuccessful())
            """)

    def test_an_attempt_of_a_subprocess_fails_the_test(self):
        code = f"import socket; socket.socket().connect(('{OUTSIDE}', 8080))"
        for env in ("None", "{}", '{"PYTHONPATH": "/nowhere"}'):
            self.fails(f"""
                r = subprocess.run([sys.executable, "-c", {code!r}], env={env}, capture_output=True)
                self.assertIn(b"tests stay on loopback", r.stderr)
                """)
        # one more process between them
        self.fails(f"""
            subprocess.run(["sh", "-c", '"$0" -c "$1"', sys.executable, {code!r}], env={{"PATH": os.environ["PATH"]}},
                           capture_output=True)
            """)

    def test_loopback_and_a_unix_socket_are_free(self):
        ok, err = self.suite("""
            for host in ("127.0.0.1", "localhost"):
                with socket.create_server(("127.0.0.1", 0)) as srv:
                    socket.create_connection((host, srv.getsockname()[1]), 5).close()
            a = socket.socket(socket.AF_UNIX)
            self.addCleanup(a.close)
            with self.assertRaises(FileNotFoundError):
                a.connect("/nowhere/sock")
            """)
        self.assertTrue(ok, err)

    def test_the_model_address_is_dead_everywhere(self):
        fx = Fx()
        self.addCleanup(fx.close)
        self.assertEqual((os.environ["JARVIS_LLM_URL"], fx.env().environ["JARVIS_LLM_URL"]), (N.DEAD_LLM, N.DEAD_LLM))
        show = [sys.executable, "-I", "-c", "import os; print(os.environ['JARVIS_LLM_URL'])"]
        for env in (None, {}):
            self.assertEqual(subprocess.run(show, env=env, capture_output=True, text=True).stdout.strip(), N.DEAD_LLM)
        path = subprocess.run([sys.executable, "-c", "import sys; print(sys.path)"], env={"PYTHONPATH": "/nowhere"}, capture_output=True, text=True)
        self.assertIn("'/nowhere'", path.stdout)  # the test's own path stays behind the guard's
        own = {"JARVIS_LLM_URL": "http://127.0.0.1:1/v1"}
        self.assertEqual(subprocess.run(show, env=own, capture_output=True, text=True).stdout.strip(), own["JARVIS_LLM_URL"])
        # an address in the environment of who runs the suite does not count
        ok, err = self.suite(f'self.assertEqual(os.environ["JARVIS_LLM_URL"], "{N.DEAD_LLM}")', JARVIS_LLM_URL="http://192.0.2.1/v1")
        self.assertTrue(ok, err)

    def test_what_is_local(self):
        site = sys.modules.get("sitecustomize")
        hook = site if hasattr(site, "is_local") else None
        if hook is None:
            import importlib.util
            spec = importlib.util.spec_from_file_location("hook", os.path.join(N.SITE, "sitecustomize.py"))
            hook = importlib.util.module_from_spec(spec)
            with mock.patch.object(sys, "addaudithook", lambda h: None):
                spec.loader.exec_module(hook)
        for host in (None, "", "localhost", "127.0.0.1", "127.9.9.9", "::1", "::ffff:127.0.0.1", b"127.0.0.1"):
            self.assertTrue(hook.is_local(host), host)
        for host in ("192.0.2.1", "10.0.0.1", "::ffff:192.0.2.1", "2001:db8::1", "example.invalid", b"192.0.2.1"):
            self.assertFalse(hook.is_local(host), host)

    def test_every_suite_is_guarded(self):
        suites = sorted(f for f in os.listdir(HERE) if f.startswith("test_") and f.endswith(".py"))
        self.assertGreater(len(suites), 15)
        for f in suites:
            with open(os.path.join(HERE, f), encoding="utf-8") as fh:
                tree = ast.parse(fh.read())
            names = {a.name for n in tree.body if isinstance(n, ast.Import) for a in n.names}
            names |= {n.module for n in tree.body if isinstance(n, ast.ImportFrom)}
            self.assertTrue(names & {"jarvis_fixtures", "jarvis_netguard"}, f)


if __name__ == "__main__":
    unittest.main()
