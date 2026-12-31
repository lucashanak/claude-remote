#!/usr/bin/env bash
# The repo is public: fails when a tracked text file holds what looks like somebody's own address. Generic on purpose:
# it knows only the shapes, never a real value. Test: test-no-private-addresses.sh.
#   RFC1918 / CGNAT IPv4 literals      other than the invented ones and range bounds below
#   e-mail addresses                   other than under example.*, .example/.invalid/.test/.xx and a few protocol names
#   /home/<name>                       other than the placeholder names below
# Invent with 192.0.2.x, 10.0.0.x of the list, someone@example.com, /home/user.
# usage: no-private-addresses.sh [REPO_DIR]
set -uo pipefail
ROOT="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
git -C "$ROOT" rev-parse --git-dir >/dev/null || exit 2
# Python: the regex engine of git grep takes minutes on the long lines of the golden files.
exec python3 -I - "$ROOT" <<'PY'
import os, re, subprocess, sys

root = sys.argv[1]
# the invented addresses the tree uses, and the bounds of the ranges themselves
IPS = set("10.0.0.0 10.0.0.1 10.0.0.2 10.0.0.5 10.0.0.9 10.0.0.42 10.255.255.1 10.255.255.255 "
          "172.16.0.0 172.31.255.255 192.168.0.0 192.168.255.255 "
          "100.64.0.0 100.64.0.1 100.64.0.7 100.101.102.103 100.127.255.254 100.127.255.255".split())
HOMES = set("user userx use xuser u uzivo l dev x ubuntu someone secret other old".split())
IP = re.compile(r"(?<![0-9.])[0-9]{1,3}(?:\.[0-9]{1,3}){3}(?!\.?[0-9])")
MAIL = re.compile(r"(?<![A-Za-z0-9._%+-])([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+\.[A-Za-z]{2,})")
HOME = re.compile(r"/home/([A-Za-z0-9._-]+)")


def private(ip):
    a, b = (int(x) for x in ip.split(".")[:2])
    return a == 10 or (a, b) == (192, 168) or a == 172 and 16 <= b <= 31 or a == 100 and 64 <= b <= 127


def own_mail(who, dom):
    dom = dom.lower()
    return not (re.search(r"(^|\.)example\.(com|org|net|cz)(\.json)?$|\.(example|invalid|test|xx)(\.json)?$", dom)
                or dom in ("openssh.com", "libssh.org")  # names of SSH algorithms
                or f"{who}@{dom}" in ("git@github.com", "noreply@anthropic.com")
                or who == "this" or re.match(r"[0-9]+x\.png$|[0-9]+\.service$", dom))  # this@Label, icon@2x.png, user@0.service


found = []
for name in subprocess.check_output(["git", "-C", root, "ls-files", "-z"]).split(b"\0"):
    path = os.path.join(os.fsencode(root), name)
    if not name or os.path.islink(path) or not os.path.isfile(path):
        continue
    with open(path, "rb") as f:
        raw = f.read()
    if b"\0" in raw:
        continue  # binary
    for n, line in enumerate(raw.decode("utf-8", "replace").split("\n"), 1):
        at = f"{os.fsdecode(name)}:{n}"
        found += [f"private address: {at}: {m}" for m in IP.findall(line) if private(m) and m not in IPS]
        if "@" in line:
            found += [f"e-mail address: {at}: {m[1]}@{m[2]}" for m in MAIL.finditer(line) if own_mail(m[1], m[2])]
        found += [f"home directory: {at}: /home/{m}" for m in HOME.findall(line) if m.rstrip(".") and m.rstrip(".") not in HOMES]
if found:
    print("\n".join(found))
    print(f"no-private-addresses: {len(found)} finding(s); see the head of no-private-addresses.sh", file=sys.stderr)
    sys.exit(1)
print("no-private-addresses: ok")
PY
