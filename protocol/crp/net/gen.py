#!/usr/bin/env python3
"""Shared vectors of crd's network carrier (TLS 1.3 with pinned keys): keys, pins, device lists, the on-switch.

Usage: python3 -I gen.py          writes vectors.json
       python3 -I gen.py --check  fails when vectors.json differs

The keys are test keys: the private scalar is SHA-256 of "crp-net-test/<name>". They must never be used anywhere else.
Standard library only.
"""
import base64
import hashlib
import json
import pathlib
import sys

P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
     0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)
SPKI_PREFIX = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")
PKCS8_PREFIX = bytes.fromhex("308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420")


def add(a, b):
    if a is None:
        return b
    if b is None:
        return a
    if a[0] == b[0]:
        if (a[1] + b[1]) % P == 0:
            return None
        m = (3 * a[0] * a[0] - 3) * pow(2 * a[1], -1, P) % P
    else:
        m = (b[1] - a[1]) * pow(b[0] - a[0], -1, P) % P
    x = (m * m - a[0] - b[0]) % P
    return x, (m * (a[0] - x) - a[1]) % P


def mul(k, pt):
    r = None
    while k:
        if k & 1:
            r = add(r, pt)
        pt = add(pt, pt)
        k >>= 1
    return r


def key(name):
    seed = "crp-net-test/" + name
    d = int.from_bytes(hashlib.sha256(seed.encode()).digest(), "big")
    assert 0 < d < N
    x, y = mul(d, G)
    point = x.to_bytes(32, "big") + y.to_bytes(32, "big")
    spki = SPKI_PREFIX + point
    assert len(spki) == 91
    pkcs8 = PKCS8_PREFIX + d.to_bytes(32, "big") + bytes.fromhex("a14403420004") + point
    assert len(pkcs8) == 138
    return {"name": name, "seed": seed, "pkcs8_b64": base64.b64encode(pkcs8).decode(),
            "spki_hex": spki.hex(), "pin": hashlib.sha256(spki).hexdigest()}


def build():
    keys = [key(n) for n in ("server-1", "server-2", "device-1", "device-2")]
    p1, p2 = keys[2]["pin"], keys[3]["pin"]
    ok1, ok2 = f"{p1} phone-1 1798329600 My phone\n", f"{p2} mac.1 1798329601 Mac\n"
    d1 = {"pin": p1, "dev": "phone-1", "added": 1798329600, "name": "My phone"}
    d2 = {"pin": p2, "dev": "mac.1", "added": 1798329601, "name": "Mac"}
    many = [f"{i:064x} d{i} 1 n\n" for i in range(1, 34)]

    def bad(name, text):
        return {"name": name, "text": text, "valid": False}

    devices = [
        {"name": "two", "text": ok1 + ok2, "valid": True, "devices": [d1, d2]},
        {"name": "comments and empty lines", "text": "# devices\n\n" + ok1, "valid": True, "devices": [d1]},
        {"name": "no newline at the end", "text": ok1[:-1], "valid": True, "devices": [d1]},
        {"name": "diacritics in the name", "text": f"{p1} phone-1 1798329600 Můj telefon\n", "valid": True,
         "devices": [dict(d1, name="Můj telefon")]},
        # U+00A0 is the first character after the C1 controls; U+FFFD written as itself is valid UTF-8, not a decoding error.
        {"name": "U+00A0 and U+FFFD in the name", "text": f"{p1} phone-1 1798329600 a\u00a0b\ufffd\n", "valid": True,
         "devices": [dict(d1, name="a\u00a0b\ufffd")]},
        {"name": "empty list is valid and lets nobody in", "text": "", "valid": True, "devices": []},
        bad("the same pin twice", ok1 + f"{p1} other 1 x\n"),
        bad("the same dev twice", ok1 + f"{p2} phone-1 1 x\n"),
        bad("upper-case pin", ok1.replace(p1, p1.upper())),
        bad("short pin", f"{p1[:-1]} phone-1 1 x\n"),
        bad("dev with a slash", f"{p1} a/b 1 x\n"),
        bad("dev of 65 characters", f"{p1} {'a' * 65} 1 x\n"),
        bad("time is not a number", f"{p1} phone-1 now x\n"),
        bad("negative time", f"{p1} phone-1 -1 x\n"),
        bad("missing name", f"{p1} phone-1 1\n"),
        bad("two spaces between fields", f"{p1}  phone-1 1 x\n"),
        bad("CR at the end of a line", ok1[:-1] + "\r\n"),
        bad("one broken line after a good one", ok1 + "garbage\n"),
        {"name": "32 devices", "text": "".join(many[:32]), "valid": True,
         "devices": [{"pin": f"{i:064x}", "dev": f"d{i}", "added": 1, "name": "n"} for i in range(1, 33)]},
        bad("33 devices", "".join(many)),
        bad("empty name after the space", f"{p1} phone-1 1 \n"),
    ]
    devices += [bad(f"U+{c:04X} in the name", f"{p1} phone-1 1 a{chr(c)}b\n") for c in (0x00, 0x09, 0x1B, 0x1F, 0x7F, 0x80, 0x85, 0x9F)]
    # Not UTF-8, so JSON cannot carry them as text: the bytes of the whole file. One broken name invalidates the whole list.
    devices_hex = [{"name": n, "hex": (ok2.encode() + f"{p1} phone-1 1 a".encode() + b + b"b\n").hex(), "valid": False}
                   for n, b in (("a lone 0xFF", b"\xff"), ("a cut sequence", b"\xc3"), ("an overlong slash", b"\xc0\xaf"),
                                ("a surrogate", b"\xed\xa0\x80"))]
    on = [{"text": f"crd-net 1 {a}\n", "valid": True, "addr": a} for a in
          ("127.0.0.1:8443", "10.0.0.42:1024", "172.16.0.0:8443", "172.31.255.255:8443", "192.168.255.255:65535",
           "100.64.0.1:8443", "100.127.255.254:8443")]
    on.append({"text": "crd-net 1 127.0.0.1:8443", "valid": True, "addr": "127.0.0.1:8443"})
    on += [{"text": t, "valid": False} for t in (
        "", "\n", "crd-net 1\n", "crd-net 2 127.0.0.1:8443\n", "crd-net 1 0.0.0.0:8443\n", "crd-net 1 [::1]:8443\n",
        "crd-net 1 8.8.8.8:8443\n", "crd-net 1 172.32.0.1:8443\n", "crd-net 1 100.128.0.1:8443\n",
        "crd-net 1 169.254.1.1:8443\n", "crd-net 1 localhost:8443\n", "crd-net 1 127.0.0.1\n", "crd-net 1 127.0.0.1:0\n",
        "crd-net 1 127.0.0.1:65536\n", "crd-net 1 127.0.0.1:08443\n", "crd-net 1 127.0.0.01:8443\n",
        "crd-net 1 127.0.0.1:8443 \n", "crd-net 1 127.0.0.1:8443\r\n", "crd-net 1 127.0.0.1:8443\ncrd-net 1 10.0.0.1:8443\n")]
    return {"about": "Shared vectors of crd's network carrier. Test keys only. Generated by gen.py; do not edit.",
            "alpn": "crp/1", "sni": "crd.invalid", "keys": keys, "devices": devices,
            "devices_hex": devices_hex, "on": on}


def main():
    out = pathlib.Path(__file__).resolve().parent / "vectors.json"
    text = json.dumps(build(), indent=1, ensure_ascii=False) + "\n"
    if sys.argv[1:] == ["--check"]:
        if not out.exists() or out.read_text(encoding="utf-8") != text:
            sys.exit("vectors.json differs from gen.py")
        print("ok")
        return
    out.write_text(text, encoding="utf-8")


main()
