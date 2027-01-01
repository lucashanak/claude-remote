#!/usr/bin/env bash
# The repo is public: fails when a tracked file (its text or its name) holds what looks like somebody's own address.
# Generic on purpose: it knows only the shapes, never a real value. A PUBLIC HOST NAME cannot be recognised this way (nothing
# tells somebody's domain from any other one): the owner's are in the repository secret OWN_NAMES (one per line, any case, found
# also inside a word), which reaches the check as the variable of that name. Without it (a fork, a run at home) only the shapes
# are checked, and the last line says so. Never write a real one here. Test: test-no-private-addresses.sh.
#   RFC1918 / CGNAT IPv4, private IPv6 (fc00::/7)  other than the invented ones and range bounds below
#   e-mail addresses (also with %40)               other than under example.*, .example/.invalid/.test/.xx and protocol names
#   /home/<name>, /Users/<name>, -home-<name>-     other than the placeholder names below
#   JPEG files                                     with an EXIF block
# Invent with 192.0.2.x, 10.0.0.x of the list, someone@example.com, /home/user. A line that must hold such a value carries
# the marker "no-private-ok". On CI (CI or GITHUB_ACTIONS set) only the place and the kind are printed, never the value.
# usage: no-private-addresses.sh [REPO_DIR]
set -uo pipefail
ROOT="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
git -C "$ROOT" rev-parse --git-dir >/dev/null || exit 2
# Python: the regex engine of git grep takes minutes on the long lines of the golden files.
exec python3 -I - "$ROOT" <<'PY'
import ipaddress, os, re, subprocess, sys

root = sys.argv[1]
# the invented addresses the tree uses, and the bounds of the ranges themselves
IPS = set("10.0.0.0 10.0.0.1 10.0.0.2 10.0.0.5 10.0.0.9 10.0.0.42 10.255.255.1 10.255.255.255 "
          "172.16.0.0 172.31.255.255 192.168.0.0 192.168.255.255 "
          "100.64.0.0 100.64.0.1 100.64.0.7 100.101.102.103 100.127.255.254 100.127.255.255".split())
HOMES = set("user userx use xuser u uzivo l dev x ubuntu someone secret other old".split())
IP = re.compile(r"(?<![0-9.])[0-9]{1,3}(?:\.[0-9]{1,3}){3}(?!\.?[0-9])")
IP6 = re.compile(r"(?<![0-9A-Za-z:])[fF][cCdD][0-9a-fA-F]{2}:[0-9a-fA-F:]*")
MAIL = re.compile(r"(?<![A-Za-z0-9._%+-])([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+\.[A-Za-z]{2,})")
HOME = re.compile(r"/(?:home|Users)/([A-Za-z0-9._-]+)|(?<![A-Za-z0-9])-home-([A-Za-z0-9._]+)-")
EXIF = re.compile(rb"\xff\xe1[\s\S]{2}Exif\x00\x00")
OWN = [w for w in (l.strip().lower() for l in os.environ.get("OWN_NAMES", "").splitlines()) if len(w) >= 4]
CI = bool(os.environ.get("CI") or os.environ.get("GITHUB_ACTIONS"))


def private(ip):
    a, b = (int(x) for x in ip.split(".")[:2])
    return a == 10 or (a, b) == (192, 168) or a == 172 and 16 <= b <= 31 or a == 100 and 64 <= b <= 127


def private6(text):
    try:
        ip = ipaddress.IPv6Address(text[:-1] if text.endswith(":") and not text.endswith("::") else text)
    except ValueError:
        return False
    # range bounds, Tailscale's published prefix and two invented hosts in it
    return str(ip) not in ("fc00::", "fd00::", "fd7a:115c:a1e0::", "fd7a:115c:a1e0::1", "fd7a:115c:a1e0::2")


def own_mail(who, dom, name):
    dom = dom.lower()
    return not (re.search(r"(^|\.)example\.(com|org|net|cz)(\.json)?$|\.(example|invalid|test|xx)(\.json)?$", dom)
                or dom in ("openssh.com", "libssh.org")  # names of SSH algorithms
                or f"{who}@{dom}" in ("git@github.com", "noreply@anthropic.com")
                or who == "this" and name.endswith((".kt", ".kts"))  # this@Label
                or re.match(r"[0-9]+x\.png$|[0-9]+\.service$", dom))  # icon@2x.png, user@0.service


def look(line, name):
    """[(kind, value)] of one line or file name."""
    hits = [("private address", m) for m in IP.findall(line) if private(m) and m not in IPS]
    hits += [("private address", m) for m in IP6.findall(line) if private6(m)]
    mail = line.replace("%40", "@")
    if "@" in mail:
        hits += [("e-mail address", m[0]) for m in MAIL.finditer(mail) if own_mail(m[1], m[2], name)]
    for m in HOME.finditer(line):
        who = (m[1] or m[2]).rstrip(".")
        if who and who not in HOMES:
            hits.append(("home directory", m[0]))
    low = line.lower()
    for w in OWN:
        at = low.find(w)
        if at >= 0:
            hits.append(("own name", line[at:at + len(w)]))
    return hits


found = []


def report(kind, place, value):
    found.append(f"{kind}: {place}" if CI else f"{kind}: {place}: {value}")


for raw_name in subprocess.check_output(["git", "-C", root, "ls-files", "-z"]).split(b"\0"):
    if not raw_name:
        continue
    name = raw_name.decode("utf-8", "replace")
    shown = name
    for kind, value in look(name, name):
        shown = shown.replace("%40", "@").replace(value, "***") if CI else shown
        report(kind, "name of " + shown, value)
    path = os.path.join(os.fsencode(root), raw_name)
    if os.path.islink(path):
        raw = os.readlink(path)
    elif os.path.isfile(path):
        with open(path, "rb") as f:
            raw = f.read()
    else:
        continue
    if raw[:2] == b"\xff\xd8" and EXIF.search(raw):
        report("EXIF block", shown, "APP1 Exif")
    if b"\0" in raw[:8000]:
        continue  # binary, as git decides it
    for n, line in enumerate(raw.decode("utf-8", "replace").split("\n"), 1):
        if "no-private-ok" not in line:
            for kind, value in look(line, name):
                report(kind, f"{shown}:{n}", value)
if found:
    print("\n".join(found))
    print(f"no-private-addresses: {len(found)} finding(s); see the head of no-private-addresses.sh", file=sys.stderr)
    sys.exit(1)
print(f"no-private-addresses: ok ({len(OWN)} own names)" if OWN else "no-private-addresses: ok (shapes only, no OWN_NAMES)")
PY
