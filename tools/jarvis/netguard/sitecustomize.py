"""The tests' network guard inside one process (jarvis_netguard.py turns it on): no address but loopback.

Python imports a module of this name at start, so every Python a test starts gets it through PYTHONPATH. An attempt is
refused with an OSError, as if the address were unreachable, and written to $JARVIS_NET_LOG: code that swallows the
error still fails the test.
"""
import os
import sys

LOG = os.environ.get("JARVIS_NET_LOG")
TO = {"socket.connect": 1, "socket.sendto": 1, "socket.sendmsg": 1, "socket.getaddrinfo": 0, "socket.gethostbyname": 0,
      "socket.gethostbyaddr": 0}  # audit event -> which argument is the address


def is_local(host):
    """A name counts as outside: to look it up is a question to a DNS server."""
    host = host.decode("ascii", "replace") if isinstance(host, (bytes, bytearray)) else host
    if not isinstance(host, str) or host in ("", "localhost"):
        return True
    import ipaddress
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return False
    return (getattr(ip, "ipv4_mapped", None) or ip).is_loopback


def hook(event, args):
    if event not in TO:
        return
    to = args[TO[event]]
    if event in ("socket.connect", "socket.sendto", "socket.sendmsg"):
        to = to[0] if isinstance(to, tuple) else None  # a unix socket has a path here
    if not is_local(to):
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(f"{event} {to} (pid {os.getpid()}, {os.path.basename(sys.argv[0]) if getattr(sys, 'argv', None) else '?'})\n")
        raise OSError(f"tests stay on loopback: {event} {to}")


if LOG:
    sys.addaudithook(hook)
