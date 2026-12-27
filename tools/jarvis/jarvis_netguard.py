"""No test of tools/jarvis reaches a real server: importing this module guards the whole process and what it starts.

`cr-digest briefing --summary` asks the model server on the LAN, which swaps the loaded model for one short question.
Every suite imports this module (through jarvis_fixtures or by itself; test_netguard checks it), so it holds for one
test, one file and `unittest discover` (install.sh, CI) alike:
- JARVIS_LLM_URL is a dead local address in os.environ, in Fx.env and in the environment of every subprocess;
- an attempt to reach anything but loopback is refused and FAILS the running test, also when the code swallows the error,
  from a thread, from a mutant or from a Python subprocess (netguard/sitecustomize.py).
Known limit: `python3 -I` and programs that are no Python get only the dead address, their attempts are not seen.
"""
import atexit
import functools
import importlib.util
import inspect
import os
import subprocess
import sys
import tempfile
import unittest

DEAD_LLM = "http://127.0.0.1:9/v1"
SITE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "netguard")

os.environ["JARVIS_LLM_URL"] = DEAD_LLM
if not getattr(sys.modules.get("sitecustomize"), "LOG", None):  # else a guarded process started this one
    fd, os.environ["JARVIS_NET_LOG"] = tempfile.mkstemp(prefix="jarvis-net-")
    os.close(fd)
    atexit.register(lambda path, pid: os.getpid() == pid and os.unlink(path), os.environ["JARVIS_NET_LOG"], os.getpid())
    spec = importlib.util.spec_from_file_location("jarvis_nethook", os.path.join(SITE, "sitecustomize.py"))
    spec.loader.exec_module(importlib.util.module_from_spec(spec))
LOG = os.environ["JARVIS_NET_LOG"]


def guarded(environ):
    """`environ` for a subprocess of a test; an address or a log the test has chosen itself stays."""
    path = environ.get("PYTHONPATH")
    env = {"JARVIS_LLM_URL": DEAD_LLM, "JARVIS_NET_LOG": LOG, **environ}
    if SITE not in (path or "").split(os.pathsep):
        env["PYTHONPATH"] = SITE + (os.pathsep + path if path else "")
    return env


_popen, _run = subprocess.Popen.__init__, unittest.TestCase.run
_signature = inspect.signature(_popen)
_depth, _seen = 0, os.path.getsize(LOG)


@functools.wraps(_popen)
def popen(*args, **kw):
    call = _signature.bind(*args, **kw)
    env = call.arguments.get("env")
    call.arguments["env"] = guarded(os.environ if env is None else env)
    return _popen(*call.args, **call.kwargs)


@functools.wraps(_run)
def run(self, result=None):
    """A test inside another one (a mutant's) fails both: the outer one looks from its own start."""
    global _depth, _seen
    result = self.defaultTestResult() if result is None else result
    start = os.path.getsize(LOG) if _depth else _seen  # what came between two tests (setUpClass) goes to the next one
    _depth += 1
    try:
        return _run(self, result)
    finally:
        _depth -= 1
        with open(LOG, "rb") as f:
            f.seek(start)
            tried = f.read()
        if not _depth:
            _seen = start + len(tried)
        if tried:
            said = "reached for the network:\n" + tried.decode("utf-8", "replace")
            result.addFailure(self, (AssertionError, AssertionError(said), None))


subprocess.Popen.__init__, unittest.TestCase.run = popen, run
