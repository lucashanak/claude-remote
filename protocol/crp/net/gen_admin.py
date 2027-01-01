#!/usr/bin/env python3
"""Shared vectors of `crd net ...`, the management of crd's network entry over SSH: input, answers, and what the
commands do to the files, step by step. The text of admin.json is the contract; this file is its reference model.

Usage: python3 -I gen_admin.py          writes admin.json
       python3 -I gen_admin.py --check  fails when admin.json differs

Keys and pins are those of vectors.json (test keys only). Standard library only.
"""
import json
import pathlib
import re
import sys
import unicodedata

HERE = pathlib.Path(__file__).resolve().parent
PINS = {k["name"]: k["pin"] for k in json.loads((HERE / "vectors.json").read_text(encoding="utf-8"))["keys"]}
S1, D1, D2 = PINS["server-1"], PINS["device-1"], PINS["device-2"]
P3 = "3" * 64
NOW = 1798329600
ON, OFF, CRD_OFF, KEY, DEVICES = "crd-net.on", "crd-net.off", "crd.off", "crd/net/server.key", "crd/net/devices"
KEY1 = "@server-1"  # stands for the PEM file of that key of vectors.json
DIR = "@dir"  # an empty directory in the place of the file
MAX_INPUT, MAX_NAME, MAX_DEVICES = 4096, 128, 32

# Format characters and line separators (Unicode categories Cf, Zl, Zp): refused in a new name, shown as U+FFFD.
HIDDEN = [(0xAD, 0xAD), (0x600, 0x605), (0x61C, 0x61C), (0x6DD, 0x6DD), (0x70F, 0x70F), (0x890, 0x891), (0x8E2, 0x8E2),
          (0x180E, 0x180E), (0x200B, 0x200F), (0x2028, 0x202E), (0x2060, 0x2064), (0x2066, 0x206F), (0xFEFF, 0xFEFF),
          (0xFFF9, 0xFFFB), (0x110BD, 0x110BD), (0x110CD, 0x110CD), (0x13430, 0x1343F), (0x1BCA0, 0x1BCA3),
          (0x1D173, 0x1D17A), (0xE0001, 0xE0001), (0xE0020, 0xE007F)]

# Characters of the categories L and S that show nothing. A name needs one of L, N, P or S that is not among them.
BLANK = [(0x115F, 0x1160), (0x2800, 0x2800), (0x3164, 0x3164), (0xFFA0, 0xFFA0), (0x1D159, 0x1D159)]

ACTIONS = {
    "done": "The state asked for is in force and on the disk.",
    "show": "Nothing was changed. Tell the user; the same command would be refused again.",
    "ask": "Nothing was changed. The user has to decide or enter something; then send a changed command.",
    "retry": "Nothing was changed. Send the same command again, at most twice, within the same action of the user.",
    "unknown": "The command may or may not have taken effect. Go on as after_unknown says; never report success or failure.",
}

RESULTS = {
    "paired": ("done", "The key is on the list under this dev. Also the answer to a repeated pair or replace, and to a new name."),
    "replaced": ("done", "The key took the place of the old key of this dev; the old device is cut off within 1 s."),
    "on": ("done", "crd-net.on holds the address and the crd-net.off the user confirmed is gone. The entry still needs a device; see list."),
    "off": ("done", "The entry closes within 1 s, and no `on` with an older CRD_NET_SWITCH can open it again. Key and devices "
                    "stay, the address too, unless the disk was full (see rules)."),
    "listed": ("done", "The state of the files."),
    "revoked": ("done", "The device is off the list; its connections end within 1 s. Its SSH login is not touched."),
    "gone": ("done", "Neither this dev nor this pin was on the list. Also the answer to a repeated revoke."),
    "reset": ("done", "Devices and the server key are deleted and the entry is off as after `off`. Every pairing is void."),
    "refused": (None, "Nothing was changed; the reason follows and decides the action."),
    "unknown": ("unknown", "Something was changed or may have been, and not all is done or certain. The reason may be shown as a detail, no more."),
}

REASONS = {
    "usage": ("show", "Unknown command or wrong number of arguments."),
    "no-home": ("show", "HOME is not the home of this user."),
    "incomplete": ("retry", "The input did not reach the line `end` within 10 s."),
    "bad-input": ("show", "The input is not of this contract (another version, a wrong pin or dev, over 4096 bytes), or the "
                          "arguments are not: <dev> and <pin> of revoke, <switch> of on."),
    "bad-name": ("ask", "The name is empty, over 128 bytes, starts or ends with white space, is not UTF-8, holds a control "
                        "character or one of the table `hidden`, or has no visible character (table `blank`)."),
    "bad-addr": ("ask", "Not <IPv4>:<port> of a private network or loopback."),
    "not-set-up": ("ask", "No server key or no valid address: the entry was not switched on yet. Offer `on`."),
    "key-lost": ("ask", "server.key is missing but devices exists. A new key is never made silently. Offer `reset`."),
    "bad-key": ("show", "server.key cannot be used (content, owner, rights, link, FIFO). It is never overwritten; `reset` deletes it."),
    "bad-list": ("show", "devices cannot be used (content, owner, rights, link, FIFO). It is never overwritten; `reset` deletes it."),
    "bad-dir": ("show", "crd or crd/net is a link or no directory, belongs to somebody else, or others may write to it. The entry "
                        "is closed; to be put right by hand on the server."),
    "bad-file": ("show", "A directory stands in the place of one of the files. No command deletes it; to be removed by hand on "
                         "the server."),
    "dev-taken": ("ask", "This dev has another key, shown in CRD_NET_DEVICE. Replacing it cuts that device off: ask, then "
                         "send `replace <the pin shown>`; or pair under a new dev."),
    "key-taken": ("ask", "This key is listed under another dev, shown in CRD_NET_DEVICE. Revoke that line first, or use its dev."),
    "changed": ("ask", "The state is not the one the user decided on. For `on`: crd-net.off is not the one named in the command, somebody "
                       "switched off or on meanwhile. For revoke: the line is another. For pair: the list or the server key was written since the "
                       "command began, or the dev to be replaced is gone. CRD_NET_DEVICE, when present, is the line as it is now. "
                       "Read the list again and ask again."),
    "full": ("ask", "32 devices, or the file would pass 64 KiB. Revoke one first."),
    "busy": ("retry", "Another command held the lock for 5 s, or this one was held up for settle_s."),
    "io": ("show", "Reading or writing failed (a full disk, rights). After revoke the device may still have access, after off the entry may still be open."),
}

COMMANDS = {
    "pair": {"argv": ["net", "pair"], "stdin": True, "results": ["paired", "replaced"],
             "refusals": ["incomplete", "bad-input", "bad-name", "not-set-up", "key-lost", "bad-key", "bad-list", "bad-dir",
                          "bad-file", "dev-taken", "key-taken", "changed", "full", "busy", "io"],
             "unknowns": ["io"], "after_unknown": "repeat"},
    "on": {"argv": ["net", "on", "<IPv4>:<port>", "<switch>"], "stdin": False, "results": ["on"],
           "refusals": ["bad-addr", "bad-input", "key-lost", "bad-key", "bad-list", "bad-dir", "bad-file", "changed", "busy", "io"],
           "unknowns": ["io", "busy", "changed"], "after_unknown": "list"},
    "off": {"argv": ["net", "off"], "stdin": False, "results": ["off"], "refusals": ["io"], "unknowns": ["io", "busy"],
            "after_unknown": "repeat"},
    "list": {"argv": ["net", "list"], "stdin": False, "results": ["listed"], "refusals": [], "unknowns": [],
             "after_unknown": "repeat"},
    "revoke": {"argv": ["net", "revoke", "<dev>", "<pin>"], "stdin": False, "results": ["revoked", "gone"],
               "refusals": ["bad-input", "changed", "bad-list", "bad-dir", "bad-file", "busy", "io"], "unknowns": ["io"],
               "after_unknown": "repeat"},
    "reset": {"argv": ["net", "reset"], "stdin": False, "results": ["reset"], "refusals": ["io"],
              "unknowns": ["io", "busy", "bad-dir", "bad-file"], "after_unknown": "list"},
}

RULES = [
    "Every command goes over SSH, never through crd. Run it by the full path ~/.claude-remote/crd/bin/crd.",
    "Input of pair, each line ended by LF: `crd-pair 1`, <pin>, <dev>, <name>, optionally `replace <old pin>`, `end`. "
    "Lines are told apart by position only. Nothing after the line `end` is read, so stdin may stay open.",
    "Answer, on stdout: `CRD_NET_BEGIN` before any work, `CRD_NET <result> [<reason>]`, then CRD_NET_ lines, then `CRD_END`. "
    "Lines before `CRD_NET ` are noise of the login shell. Skip lines you do not know. Nothing on stderr matters.",
    "The server always writes CRD_NET_BEGIN, but a client does not require it: noise without a line end may stick to it.",
    "The outcome is unknown, whatever else arrived: without the line CRD_END; without exactly one line `CRD_NET `; with a "
    "result or reason not listed here, a refusal without its reason, or a word too many; with a required line that is missing, "
    "doubled or malformed.",
    "One exception, `unsupported`: exit code 2, 126 or 127, no CRD_NET_BEGIN anywhere in the output, and no line that starts "
    "with `CRD_NET ` (with the space). Then this crd has no `net` or is not there. Read list before the next command that writes.",
    "Beside the refusals listed with a command, each one can also answer usage and no-home. `unknowns` are the reasons that can "
    "follow `CRD_NET unknown`.",
    "Required lines, each exactly once: CRD_NET_PIN and CRD_NET_ADDR with paired, replaced and on; CRD_NET_PIN, CRD_NET_ADDR, "
    "CRD_NET_SWITCH, CRD_NET_ENTRY and CRD_NET_FILES with listed; CRD_NET_DEVICE with dev-taken and key-taken. With changed CRD_NET_DEVICE comes "
    "at most once: the device may be gone.",
    "CRD_NET_PIN <pin> and CRD_NET_ADDR <address>; `-` only in listed.",
    "CRD_NET_DEVICE <pin> <dev> <unix time> <name to the end of the line> comes with listed (one per device), dev-taken, "
    "key-taken and changed. Hidden characters of a name are shown as U+FFFD.",
    "CRD_NET_SWITCH <16 lower-case hex digits>, `-` or `?`: which crd-net.off lies there. `-` = none; hex = the content that an off or "
    "reset wrote, new and random every time; `?` = one that cannot be read or holds anything else (made by hand, by an older crd, "
    "on a full disk).",
    "`on` names in <switch> the crd-net.off the user saw when they decided. Send it only after a list in the same action of the "
    "user, with the value of its CRD_NET_SWITCH; without that line never send `on`. The server compares under the lock, "
    "at the beginning and again right before it deletes the switch: any other one = `changed`, and it is not deleted. So no `on` "
    "confirmed before the last off or reset wrote its switch opens the entry, wherever it was held up. An `on` that was done and is "
    "sent again with the hex it deleted is `changed` too.",
    "What counts is the moment the switch is written, not the answer of `off`: an `on` that names the new switch, read while that "
    "`off` still waited for the lock, is the later decision, and when it comes after the answer it opens the entry. When it comes "
    "before the answer, `off` finds its switch gone and writes another.",
    "One `?` cannot be told from another: `on` with `?` deletes whatever switch is `?` at that time.",
    "CRD_NET_ENTRY ready, or CRD_NET_ENTRY closed <why>: what the files say, not whether crd runs or the port answers. "
    "<why> is the first of: crd-net.off, switch-error, crd-net.on, bad-dir, server.key, devices, no-devices, crd.off.",
    "CRD_NET_FILES on=ok|missing|bad off=absent|present|error crd-off=absent|present|error dir=ok|bad key=ok|missing|bad "
    "devices=ok|missing|bad. Every key exactly once with one of its values; skip keys you do not know. With dir=bad, key and "
    "devices are bad too. With dir=bad or devices=bad no device is shown and the list is not empty but unknown.",
    "after_unknown `repeat`: send the very same command again at once, within the same action of the user; it leads to the "
    "same state. Later, or when that fails too, read list first. `list`: wait settle_s, read list, show it, let the user "
    "decide; never send `on` or `reset` again by yourself.",
    "A command whose answer was lost may still take effect for settle_s after its input was complete (after its start, when it "
    "has none). Later it begins no change any more, but for off and reset, which may close the entry later. This is a deadline the "
    "command checks before each change, no guarantee: a process stopped, or a machine suspended, between the check and the change "
    "makes that one change when it goes on.",
    "pair remembers at its start which files `devices` and `server.key` are, or that they are missing. When either is another one at "
    "its turn, it goes on only if the device is already listed with this pin (`paired`); else `changed`. So a pair that was held up "
    "never brings back a device that a revoke or a reset took off, also when `on` made a new key since, and of two pairs at once "
    "one may have to ask again.",
    "`off` and `reset` write a new crd-net.off at once, without waiting for anybody. Then they wait for the lock and make sure it "
    "is still there, else they write again. `off` answers `off` only when it had the lock, or when there is no crd/net at all. "
    "`unknown busy` (the lock was not free) and `unknown io` (it cannot be had: rights, bad-dir): the switch was written, but an "
    "`on` that is just running may still delete it.",
    "Never delete crd/net/lock while a command runs; no command does. The next one would make a new lock and work beside the one "
    "that holds the old: an answered off, reset or revoke may be undone then. A command that only waited for the deleted lock "
    "notices and takes the new one.",
    "When no new switch can be written (full disk, no inodes): a crd-net.off that lies there stays and is emptied; where there is none, an "
    "empty one is made; where not even that is possible, crd-net.on is renamed to crd-net.off, and the address is lost: `on` needs it "
    "again. CRD_NET_SWITCH is `?` then. With nothing to rename off answers `unknown io`: the entry is closed, but an `on` "
    "confirmed earlier could still open it.",
    "Without free inodes revoke answers io, for it writes a new list. `off` still closes the entry for all devices.",
    "A crd/net/lock that cannot be opened (rights 000) stops pair, on, revoke and reset with io until somebody puts it right on "
    "the server. off writes the switch and answers `unknown io`.",
    "bad-dir is about crd and crd/net only. The rights of ~/.claude-remote itself are not checked: who may write there can delete "
    "crd-net.off. When the rights of crd and crd/net are put right, the entry opens again by itself, without `on`, unless a switch "
    "lies there.",
    "Exit code: 0 done, 1 refused, 2 usage, 3 unknown. Only for people; the client reads stdout.",
    "Only `on` ever opens the entry. pair, revoke and list never touch crd-net.on, crd-net.off or crd.off; no command "
    "touches crd.off.",
    "The tests of crd check commands, results, reasons, limits, pair_input and flows. settle_s as a waiting time and answers[].read "
    "are for the tests of the client.",
]


def hidden(c):
    return any(a <= ord(c) <= b for a, b in HIDDEN)


def visible(c):
    return unicodedata.category(c)[0] in "LNPS" and not any(a <= ord(c) <= b for a, b in BLANK)


def printable(s):
    return not any(ord(c) < 0x20 or 0x7F <= ord(c) <= 0x9F for c in s)


def shown(s):
    return "".join("\ufffd" if hidden(c) else c for c in s)


def parse_input(b):
    """-> dict or the reason of the refusal."""
    lines, rest = [], b[:MAX_INPUT]
    while True:
        i = rest.find(b"\n")
        if i < 0:
            return "bad-input" if len(b) > MAX_INPUT else "incomplete"
        lines.append(rest[:i])
        rest = rest[i + 1:]
        if len(lines) == 6 or len(lines) == 5 and not lines[4].startswith(b"replace "):
            break
    if lines[0] != b"crd-pair 1" or lines[-1] != b"end":
        return "bad-input"
    old = lines[4][8:] if len(lines) == 6 else b""
    if not re.fullmatch(rb"[0-9a-f]{64}", lines[1]) or not re.fullmatch(rb"[A-Za-z0-9._-]{1,64}", lines[2]) or \
            len(lines) == 6 and not re.fullmatch(rb"[0-9a-f]{64}", old):
        return "bad-input"
    try:
        name = lines[3].decode("utf-8")
    except UnicodeDecodeError:
        return "bad-name"
    if not name or len(lines[3]) > MAX_NAME or name != name.strip() or not printable(name) or any(map(hidden, name)) or \
            not any(map(visible, name)):
        return "bad-name"
    return {"pin": lines[1].decode(), "dev": lines[2].decode(), "name": name, "replace": old.decode()}


def parse_devices(text):
    """-> [(pin, dev, added, name)] or None; the rules are those of vectors.json."""
    out = []
    if "\r" in text:
        return None
    for line in text.split("\n"):
        if not line or line[0] == "#":
            continue
        m = re.fullmatch(r"([0-9a-f]{64}) ([A-Za-z0-9._-]{1,64}) ([0-9]+) ([^ ].*)", line, re.S)
        if not m or not printable(m[4]) or int(m[3]) >= 1 << 63 or any(m[1] == d[0] or m[2] == d[1] for d in out):
            return None
        out.append((m[1], m[2], int(m[3]), m[4]))
    return out if len(out) <= MAX_DEVICES else None


def addr_of(text):
    m = re.fullmatch(r"crd-net 1 ((\d+)\.(\d+)\.(\d+)\.(\d+):(\d+))\n?", text or "")
    if not m or any(x != str(int(x)) for x in m.groups()[1:]):
        return None
    a, b, c, d, port = map(int, m.groups()[1:])
    ok = a == 127 or a == 10 or a == 172 and 16 <= b < 32 or a == 192 and b == 168 or a == 100 and 64 <= b < 128
    return m[1] if ok and max(a, b, c, d) < 256 and 0 < port < 65536 else None


def device_line(d):
    return f"CRD_NET_DEVICE {d[0]} {d[1]} {d[2]} {shown(d[3])}"


def switch_of(files):
    if OFF not in files:
        return "-"
    return files[OFF][:-1] if re.fullmatch(r"[0-9a-f]{16}\n", files[OFF]) else "?"


def model(files, argv, stdin=b"", nonce=""):
    """Runs one command: -> (stdout, exit code); changes files. nonce is what an off or reset writes."""
    def answer(code, *lines):
        return "\n".join(("CRD_NET_BEGIN",) + lines + ("CRD_END",)) + "\n", code

    def switch_off():
        if files.get(OFF) != DIR:
            files[OFF] = nonce + "\n"

    def refused(why, *more):
        return answer(1, "CRD_NET refused " + why, *more)

    def edit(text, drop, line=""):
        kept = "".join(x + "\n" for x in text.split("\n")[:-1 if text.endswith("\n") or not text else None]
                       if x.split(" ")[1:2] != [drop] or x.startswith("#"))
        return kept + line

    cmd, args = argv[1] if len(argv) > 1 else "", argv[2:]
    if len(args) != {"pair": 0, "on": 2, "off": 0, "list": 0, "revoke": 2, "reset": 0}.get(cmd, -1):
        return answer(2, "CRD_NET refused usage")
    text = files.get(DEVICES)
    devs = parse_devices(text or "")
    here = ["CRD_NET_PIN " + S1, "CRD_NET_ADDR " + str(addr_of(files.get(ON)))]
    if cmd == "off":
        switch_off()
        return answer(0, "CRD_NET off")
    if cmd == "reset":
        switch_off()
        if DIR in (files.get(DEVICES), files.get(KEY)):
            return answer(3, "CRD_NET unknown bad-file")
        files.pop(DEVICES, None)
        files.pop(KEY, None)
        return answer(0, "CRD_NET reset")
    if cmd == "on":
        if addr_of(f"crd-net 1 {args[0]}\n") is None:
            return refused("bad-addr")
        if not re.fullmatch(r"[0-9a-f]{16}|-|\?", args[1]):
            return refused("bad-input")
        if args[1] != switch_of(files):
            return refused("changed")
        if DIR in map(files.get, (OFF, ON, KEY, DEVICES)):
            return refused("bad-file")
        if KEY not in files and DEVICES in files:
            return refused("key-lost")
        if files.get(KEY, KEY1) != KEY1:
            return refused("bad-key")
        if devs is None:
            return refused("bad-list")
        files[KEY] = KEY1
        files[ON] = f"crd-net 1 {args[0]}\n"
        files.pop(OFF, None)
        return answer(0, "CRD_NET on", here[0], "CRD_NET_ADDR " + args[0])
    if cmd == "revoke":
        if not re.fullmatch(r"[A-Za-z0-9._-]{1,64}", args[0]) or not re.fullmatch(r"[0-9a-f]{64}", args[1]):
            return refused("bad-input")
        if text is None:
            return answer(0, "CRD_NET gone")
        if text == DIR:
            return refused("bad-file")
        if devs is None:
            return refused("bad-list")
        for d in devs:
            if d[1] == args[0] and d[0] != args[1] or d[1] != args[0] and d[0] == args[1]:
                return refused("changed", device_line(d))
        if all(d[1] != args[0] for d in devs):
            return answer(0, "CRD_NET gone")
        files[DEVICES] = edit(text, args[0])
        return answer(0, "CRD_NET revoked")
    if cmd == "pair":
        want = parse_input(stdin)
        if isinstance(want, str):
            return refused(want)
        if DIR in (files.get(KEY), files.get(DEVICES)):
            return refused("bad-file")
        if KEY not in files:
            return refused("key-lost" if DEVICES in files else "not-set-up")
        if files[KEY] != KEY1:
            return refused("bad-key")
        if addr_of(files.get(ON)) is None:
            return refused("not-set-up")
        if devs is None:
            return refused("bad-list")
        word, added = "paired", NOW
        for d in devs:
            if d[0] == want["pin"] and d[1] != want["dev"]:
                return refused("key-taken", device_line(d))
        mine = [d for d in devs if d[1] == want["dev"]]
        if mine and mine[0][0] == want["pin"]:
            added = mine[0][2]
        elif mine and mine[0][0] != want["replace"]:
            return refused("dev-taken", device_line(mine[0]))
        elif mine:
            word = "replaced"
        elif want["replace"]:
            return refused("changed")
        new = edit(text or "", want["dev"], f"{want['pin']} {want['dev']} {added} {want['name']}\n")
        if parse_devices(new) is None:
            return refused("full")
        files[DEVICES] = new
        return answer(0, "CRD_NET " + word, *here)
    # list
    state = {"on": "missing" if ON not in files else "ok" if addr_of(files[ON]) else "bad",
             "off": "present" if OFF in files else "absent", "crd-off": "present" if CRD_OFF in files else "absent",
             "dir": "ok", "key": "missing" if KEY not in files else "ok" if files[KEY] == KEY1 else "bad",
             "devices": "missing" if text is None else "bad" if devs is None else "ok"}
    why = ("crd-net.off" if OFF in files else "crd-net.on" if state["on"] != "ok" else "server.key" if state["key"] != "ok"
           else "devices" if state["devices"] != "ok" else "no-devices" if not devs else "crd.off" if CRD_OFF in files else "")
    return answer(0, "CRD_NET listed", "CRD_NET_PIN " + (S1 if state["key"] == "ok" else "-"),
                  "CRD_NET_ADDR " + (addr_of(files.get(ON)) or "-"), "CRD_NET_SWITCH " + switch_of(files),
                  "CRD_NET_ENTRY " + ("closed " + why if why else "ready"),
                  "CRD_NET_FILES " + " ".join(f"{k}={v}" for k, v in state.items()), *map(device_line, devs or []))


FILES = {"on": ("ok", "missing", "bad"), "off": ("absent", "present", "error"), "crd-off": ("absent", "present", "error"),
         "dir": ("ok", "bad"), "key": ("ok", "missing", "bad"), "devices": ("ok", "missing", "bad")}


def read_answer(stdout, code):
    """How a client reads an answer. `devices` is missing when the list is not known."""
    lines = stdout.split("\n")
    unknown = {"result": "unknown", "action": "unknown"}
    heads = [i for i, x in enumerate(lines) if x.startswith("CRD_NET ")]
    if not heads and code in (2, 126, 127) and "CRD_NET_BEGIN" not in stdout:
        return {"result": "unsupported", "action": "show"}
    if len(heads) != 1 or "CRD_END" not in lines[heads[0]:]:
        return unknown
    body = lines[heads[0]:]
    body = body[:body.index("CRD_END")]
    word, *more = body[0].split(" ")[1:]
    if word not in RESULTS or word == "unknown" or len(more) != (word == "refused") or more and more[0] not in REASONS:
        return unknown
    got = {k: [x[len(k) + 1:] for x in body[1:] if x.startswith(k + " ") or x == k]
           for k in ("CRD_NET_PIN", "CRD_NET_ADDR", "CRD_NET_SWITCH", "CRD_NET_ENTRY", "CRD_NET_FILES", "CRD_NET_DEVICE")}
    out = {"result": word, "action": RESULTS[word][0]}
    if word == "refused":
        out.update(reason=more[0], action=REASONS[more[0]][0])
    if word in ("paired", "replaced", "on", "listed"):
        for k, name, good in (("CRD_NET_PIN", "pin", lambda v: re.fullmatch("[0-9a-f]{64}", v)),
                              ("CRD_NET_ADDR", "addr", lambda v: addr_of("crd-net 1 " + v))):
            if len(got[k]) != 1:
                return unknown
            if got[k][0] == "-" and word == "listed":
                continue
            if not good(got[k][0]):
                return unknown
            out[name] = got[k][0]
    known = word == "refused" and more[0] in ("dev-taken", "key-taken", "changed")
    if known and len(got["CRD_NET_DEVICE"]) > 1 or known and more[0] != "changed" and not got["CRD_NET_DEVICE"]:
        return unknown
    if word == "listed":
        if len(got["CRD_NET_SWITCH"]) != 1 or not re.fullmatch(r"[0-9a-f]{16}|-|\?", got["CRD_NET_SWITCH"][0]):
            return unknown
        out["switch"] = got["CRD_NET_SWITCH"][0]
        if len(got["CRD_NET_ENTRY"]) != 1 or not re.fullmatch("ready|closed [a-z.-]+", got["CRD_NET_ENTRY"][0]):
            return unknown
        out["entry"] = got["CRD_NET_ENTRY"][0]
        if len(got["CRD_NET_FILES"]) != 1:
            return unknown
        parts = [p.split("=") for p in got["CRD_NET_FILES"][0].split(" ")]
        if any(len(p) != 2 for p in parts):
            return unknown
        parts = [p for p in parts if p[0] in FILES]
        out["files"] = dict(parts)
        if len(parts) != len(FILES) or set(out["files"]) != set(FILES) or any(v not in FILES[k] for k, v in parts):
            return unknown
        known = "bad" not in (out["files"]["dir"], out["files"]["devices"])
    if known:
        devs = []
        for x in got["CRD_NET_DEVICE"]:
            if len(parse_devices(x) or ()) != 1:
                return unknown
            p = x.split(" ", 3)
            devs.append({"pin": p[0], "dev": p[1], "added": int(p[2]), "name": p[3]})
        if len({d["pin"] for d in devs}) != len(devs) or len({d["dev"] for d in devs}) != len(devs):
            return unknown
        if devs or word == "listed":
            out["devices"] = devs
    return out


def pair(pin, dev, name, old=""):
    return f"crd-pair 1\n{pin}\n{dev}\n{name}\n" + (f"replace {old}\n" if old else "") + "end\n"


def nonce(n):
    return f"0ff{n:013x}"


def flow(name, files, *steps):
    """An argument "@" is the CRD_NET_SWITCH of a list right before the step."""
    files, before, out = dict(files), dict(files), []
    for n, (argv, stdin, word) in enumerate(steps, 1):
        argv = [switch_of(files) if a == "@" else a for a in argv]
        stdout, code = model(files, ["net"] + argv, stdin.encode(), nonce(n))
        assert stdout.split("\n")[1] == "CRD_NET " + word, (name, argv, stdout, word)
        step = {"argv": ["net"] + argv, "stdout": stdout, "exit": code, "read": read_answer(stdout, code), "files": dict(files)}
        if stdin:
            step["stdin"] = stdin
        out.append(step)
    return {"name": name, "files": before, "steps": out}


def build():
    phone, mac = pair(D1, "phone-1", "My phone"), pair(D2, "mac.1", "Mac")
    l1, l2 = f"{D1} phone-1 {NOW} My phone\n", f"{D2} mac.1 {NOW} Mac\n"
    addr = "127.0.0.1:8443"
    up = {ON: f"crd-net 1 {addr}\n", KEY: KEY1}
    two = dict(up, **{DEVICES: l1 + l2})
    full = dict(up, **{DEVICES: "".join(f"{i:064x} d{i} 1 n\n" for i in range(1, 33))})
    broken = dict(up, **{DEVICES: l1 + "garbage\n"})
    flows = [
        flow("from nothing to a paired device and back", {},
             (["list"], "", "listed"), (["pair"], phone, "refused not-set-up"), (["on", addr, "@"], "", "on"), (["list"], "", "listed"),
             (["pair"], phone, "paired"), (["list"], "", "listed"), (["revoke", "phone-1", D1], "", "revoked"),
             (["list"], "", "listed"), (["off"], "", "off"), (["list"], "", "listed")),
        flow("repeating a command changes nothing more", up,
             (["pair"], phone, "paired"), (["pair"], phone, "paired"), (["on", addr, "@"], "", "on"),
             (["revoke", "phone-1", D1], "", "revoked"), (["revoke", "phone-1", D1], "", "gone"),
             (["off"], "", "off"), (["off"], "", "off"), (["reset"], "", "reset"), (["reset"], "", "reset")),
        flow("the same key again keeps its time and takes the new name", dict(up, **{DEVICES: f"{D1} phone-1 5 Old\n"}),
             (["pair"], phone, "paired")),
        flow("another key under the same dev needs replace with the pin the user saw", two,
             (["pair"], pair(P3, "phone-1", "New phone"), "refused dev-taken"),
             (["pair"], pair(P3, "phone-1", "New phone", D2), "refused dev-taken"),
             (["pair"], pair(P3, "phone-1", "New phone", D1), "replaced"),
             (["pair"], pair(P3, "phone-1", "New phone", D1), "paired"),
             (["pair"], pair(D1, "phone-1", "My phone", D1), "refused dev-taken")),
        flow("replace of a dev that is gone", up, (["pair"], pair(P3, "phone-1", "New phone", D1), "refused changed")),
        flow("the same key under another dev", two,
             (["pair"], pair(D1, "phone-2", "My phone"), "refused key-taken"),
             (["pair"], pair(D1, "mac.1", "My phone", D2), "refused key-taken")),
        flow("revoke of a device replaced meanwhile", two,
             (["revoke", "phone-1", P3], "", "refused changed"), (["revoke", "old-name", D1], "", "refused changed"),
             (["revoke", "nobody", P3], "", "gone")),
        flow("arguments of revoke that are no dev and pin", two, *[(["revoke", d, p], "", "refused bad-input") for d, p in (
            ("", ""), ("phone-1", ""), ("phone-1", D1 + " "), ("phone-1", D1.upper()), ("phone-1", D1[:-1]), ("a/b", D1),
            (D1, "phone-1"), ("phone-1\n", D1))]),
        flow("a directory in the place of the list", dict(up, **{DEVICES: DIR}),
             (["pair"], phone, "refused bad-file"), (["on", addr, "@"], "", "refused bad-file"),
             (["revoke", "phone-1", D1], "", "refused bad-file"), (["list"], "", "listed"), (["reset"], "", "unknown bad-file")),
        flow("a directory in the place of the key", dict(two, **{KEY: DIR}),
             (["pair"], phone, "refused bad-file"), (["on", addr, "@"], "", "refused bad-file"), (["reset"], "", "unknown bad-file")),
        flow("a directory in the place of the switch is off for good", dict(two, **{OFF: DIR}),
             (["on", addr, "-"], "", "refused changed"), (["on", addr, "@"], "", "refused bad-file"), (["off"], "", "off"), (["list"], "", "listed")),
        flow("a directory in the place of the address", dict(two, **{ON: DIR}),
             (["on", addr, "@"], "", "refused bad-file"), (["pair"], phone, "refused not-set-up"), (["off"], "", "off")),
        flow("32 devices", full, (["pair"], phone, "refused full"), (["pair"], pair(D1, "d7", "x", f"{7:064x}"), "replaced")),
        flow("a broken list is never written", broken,
             (["pair"], mac, "refused bad-list"), (["revoke", "phone-1", D1], "", "refused bad-list"),
             (["on", addr, "@"], "", "refused bad-list"), (["list"], "", "listed"), (["reset"], "", "reset")),
        flow("the server key is lost", {ON: up[ON], DEVICES: l1},
             (["pair"], mac, "refused key-lost"), (["on", addr, "@"], "", "refused key-lost"), (["list"], "", "listed"),
             (["revoke", "phone-1", D1], "", "revoked"), (["on", addr, "@"], "", "refused key-lost"), (["reset"], "", "reset"),
             (["pair"], mac, "refused not-set-up"), (["on", addr, "@"], "", "on"), (["pair"], mac, "paired")),
        flow("a broken server key", dict(two, **{KEY: "garbage\n"}),
             (["pair"], mac, "refused bad-key"), (["on", addr, "@"], "", "refused bad-key"), (["list"], "", "listed")),
        flow("pairing never opens what is off", dict(up, **{OFF: ""}),
             (["pair"], phone, "paired"), (["list"], "", "listed"), (["on", "10.0.0.42:8443", "@"], "", "on"), (["list"], "", "listed")),
        flow("without an address nothing is paired", {KEY: KEY1, DEVICES: l1},
             (["pair"], mac, "refused not-set-up"), (["on", addr, "@"], "", "on"), (["pair"], mac, "paired")),
        flow("a broken address is as none until on", dict(two, **{ON: "crd-net 1 0.0.0.0:8443\n"}),
             (["pair"], phone, "refused not-set-up"), (["list"], "", "listed"), (["on", addr, "@"], "", "on")),
        flow("crd.off is not ours", dict(two, **{CRD_OFF: ""}), (["on", addr, "@"], "", "on"), (["list"], "", "listed")),
        flow("addresses that are refused", {}, *[(["on", a, "-"], "", "refused bad-addr") for a in (
            "0.0.0.0:8443", "8.8.8.8:8443", "[::1]:8443", "localhost:8443", "127.0.0.1", "127.0.0.1:0", "127.0.0.1:08443", "")]),
        flow("a confirmation older than the last off opens nothing", two,
             (["list"], "", "listed"), (["on", addr, nonce(1)], "", "refused changed"), (["on", addr, "?"], "", "refused changed"),
             (["off"], "", "off"), (["list"], "", "listed"), (["on", addr, "-"], "", "refused changed"),
             (["on", addr, "?"], "", "refused changed"), (["off"], "", "off"), (["on", addr, nonce(4)], "", "refused changed"),
             (["on", addr, nonce(8)], "", "on"), (["on", addr, nonce(8)], "", "refused changed"), (["list"], "", "listed"),
             (["reset"], "", "reset"), (["on", addr, "-"], "", "refused changed"), (["on", addr, nonce(13)], "", "on"),
             (["list"], "", "listed")),
        *[flow(f"a switch that is none of off: {n}", dict(two, **{OFF: x}),
               (["list"], "", "listed"), (["on", addr, "-"], "", "refused changed"), (["on", addr, nonce(1)], "", "refused changed"),
               (["on", addr, "?"], "", "on"), (["list"], "", "listed")) for n, x in (
            ("empty", ""), ("no end of the line", nonce(1)), ("two lines", nonce(1) + "\n\n"), ("upper case", nonce(1).upper() + "\n"),
            ("too long", nonce(1) + "0\n"), ("text", "off\n"))],
        flow("a switch in the command that is none", two, *[(["on", addr, x], "", "refused bad-input") for x in (
            "", "--", "??", "-\n", " -", nonce(1)[:-1], nonce(1) + "0", nonce(1).upper(), nonce(1) + "\n", "present")],
             (["on", "8.8.8.8:8443", "x"], "", "refused bad-addr")),
        flow("names that look like lines of the answer", up, *[(["pair"], pair(f"{i:064x}", f"d{i}", x), "paired") for i, x in enumerate((
            "CRD_END", "CRD_NET off", "CRD_NET_SWITCH -", "CRD_NET_BEGIN"), 1)], (["list"], "", "listed"),
             (["pair"], pair(P3, "d1", "x"), "refused dev-taken")),
        flow("wrong use", {}, *[(a, "", "refused usage") for a in (
            [], ["open"], ["on"], ["on", addr], ["on", addr, "-", "-"], ["off", "now"], ["revoke", "phone-1"], ["pair", "x"], ["reset", "x"], ["--help"])]),
        flow("comments stay, hidden characters are not shown", dict(up, **{DEVICES: f"# mine\n\n{D2} mac.1 1 a\u202eb"}),
             (["list"], "", "listed"), (["pair"], phone, "paired"), (["revoke", "mac.1", D2], "", "revoked")),
    ]
    good = phone.encode()
    inputs = [("good", good), ("good with replace", pair(D1, "phone-1", "My phone", D2).encode()),
              ("nothing after end is read", good + b"\xff garbage"), ("a name that looks like a line of the protocol", pair(D1, "p", "end").encode()),
              ("a name that looks like replace", pair(D1, "p", "replace " + D2).encode()),
              ("diacritics and an emoji", pair(D1, "p", "Můj telefon \U0001F4F1").encode()),
              ("128 bytes of name", pair(D1, "p", "x" * 128).encode()),
              ("empty", b""), ("only the first line", b"crd-pair 1\n"), ("cut in the name", good[:-10]), ("no end", good[:-4]),
              ("end without LF", good[:-1]), ("no name", f"crd-pair 1\n{D1}\np\nend\n".encode()),
              ("cut after replace", pair(D1, "p", "x", D2).encode()[:-4]),
              ("another version", good.replace(b"pair 1", b"pair 2")), ("no header", good[11:] + b"x\n"),
              ("CR LF", good.replace(b"\n", b"\r\n")), ("upper-case pin", good.replace(D1.encode(), D1.upper().encode())),
              ("short pin", good.replace(D1.encode(), D1[:-1].encode())), ("dev with a slash", good.replace(b"phone-1", b"a/b")),
              ("empty dev", good.replace(b"phone-1", b"")), ("dev of 65 characters", good.replace(b"phone-1", b"a" * 65)),
              ("an unknown fifth line", good.replace(b"end\n", b"force\nend\n")), ("replace without a pin", good.replace(b"end\n", b"replace \nend\n")),
              ("replace twice", good.replace(b"end\n", (f"replace {D2}\n" * 2 + "end\n").encode())),
              ("over 4096 bytes", good.replace(b"My phone", b"x" * 4096)),
              ("empty name", pair(D1, "p", "").encode()), ("129 bytes of name", pair(D1, "p", "x" * 129).encode()),
              ("name starts with a space", pair(D1, "p", " x").encode()), ("name ends with a no-break space", pair(D1, "p", "x\u00a0").encode()),
              ("name is not UTF-8", good.replace(b"My phone", b"a\xffb")), ("a surrogate in the name", good.replace(b"My phone", b"\xed\xa0\x80"))]
    inputs += [(f"U+{c:04X} in the name", pair(D1, "p", f"a{chr(c)}b").encode())
               for c in (0, 9, 0xD, 0x1B, 0x7F, 0x85, 0x9F, 0xAD, 0x200B, 0x200D, 0x200E, 0x2028, 0x2029, 0x202E, 0x2066, 0xFEFF, 0xE0041)]
    inputs += [(f"nothing but U+{c:04X}", pair(D1, "p", chr(c)).encode())
               for c in (0x034F, 0x115F, 0x2800, 0x3164, 0xFE0F, 0xFFA0, 0xFFFE, 0xE0100)]
    inputs += [("blank characters beside a visible one", pair(D1, "p", "\u3164x\ufe0f").encode()),
               ("an emoji alone", pair(D1, "p", "\U0001F4F1").encode()),
               ("an emoji joined by U+200D", pair(D1, "p", "\U0001F468\u200d\U0001F4BB").encode())]
    pair_input = []
    for n, b in inputs:
        got = parse_input(b)
        v = {"name": n, "hex": b.hex()}
        v.update({"refused": got} if isinstance(got, str) else {"pair": {k: x for k, x in got.items() if x}})
        pair_input.append(v)

    ok = f"CRD_NET_BEGIN\nCRD_NET paired\nCRD_NET_PIN {S1}\nCRD_NET_ADDR {addr}\nCRD_END\n"
    answers = [("good", ok, 0), ("noise of the login shell before", "Welcome!\nCRD_NETWORK is up\n" + ok, 0),
               ("CRD_END without LF", ok[:-1], 0), ("text after CRD_END", ok + "logout\n", 0), ("exit code unknown", ok, None),
               ("a line of a later version", ok.replace("CRD_END", "CRD_NET_FUTURE x\nCRD_END"), 0),
               ("nothing", "", None), ("cut in the address", ok[:-15], None), ("cut in CRD_END", ok[:-3], 0),
               ("a refusal that was cut", "CRD_NET refused busy\n", None),
               ("without CRD_NET_BEGIN", ok[14:], 0), ("noise that sticks to CRD_NET_BEGIN", "prompt> " + ok, 0),
               ("noise that sticks to the result", ok.replace("CRD_NET paired", "xCRD_NET paired"), 0),
               ("two answers", ok + ok, 0), ("a result of a later version", "CRD_NET shared\nCRD_END\n", 0),
               ("a reason of a later version", "CRD_NET refused tired\nCRD_END\n", 1), ("a refusal without a reason", "CRD_NET refused\nCRD_END\n", 1),
               ("a write failed half-way", "CRD_NET_BEGIN\nCRD_NET unknown io\nCRD_END\n", 3),
               ("unknown with another reason", "CRD_NET_BEGIN\nCRD_NET unknown busy\nCRD_END\n", 3),
               ("a word too many", "CRD_NET off junk\nCRD_END\n", 0), ("no result at all", "CRD_NET \nCRD_END\n", 0),
               ("crd died after its beginning", "CRD_NET_BEGIN\n", 2), ("the same behind noise", "prompt> CRD_NET_BEGIN\n", 2),
               ("the beginning was cut", "CRD_NET_BEG", 255),
               ("crd without net, a shell that speaks of a network", "CRD_NETWORK is up\n", 2),
               ("crd without net", "", 2), ("no crd", "noise\n", 127), ("the connection broke, exit code 255", "", 255)]
    pin_line, addr_line = f"CRD_NET_PIN {S1}\n", f"CRD_NET_ADDR {addr}\n"
    answers += [(f"paired with {n}", ok.replace(a, b), 0) for n, a, b in (
        ("no pin", pin_line, ""), ("no address", addr_line, ""), ("two pins", pin_line, pin_line * 2), ("two addresses", addr_line, addr_line * 2),
        ("a short pin", S1, S1[:-1]), ("the pin -", S1, "-"), ("the address -", addr, "-"), ("a pin line without a value", " " + S1, ""),
        ("an address that is none", addr, "127.0.0.1"))]
    dev1, dev2 = device_line((D1, "phone-1", NOW, "My phone")) + "\n", device_line((D2, "mac.1", NOW, "Mac")) + "\n"
    listed = model(dict(two), ["net", "list"])[0]
    answers += [(f"listed, {n}", listed.replace(a, b), 0) for n, a, b in (
        ("good", "", ""), ("no entry", "CRD_NET_ENTRY ready\n", ""), ("two entries", "CRD_NET_ENTRY ready\n", "CRD_NET_ENTRY ready\n" * 2),
        ("an entry that is none", "ENTRY ready", "ENTRY open"), ("closed without a reason", "ENTRY ready", "ENTRY closed"),
        ("a reason of a later version", "ENTRY ready", "ENTRY closed too-late"),
        ("no switch", "CRD_NET_SWITCH -\n", ""), ("two switches", "CRD_NET_SWITCH -\n", "CRD_NET_SWITCH -\n" * 2),
        ("a switch without a value", "CRD_NET_SWITCH -", "CRD_NET_SWITCH"), ("a switch that is empty", "CRD_NET_SWITCH -", "CRD_NET_SWITCH "),
        ("a switch of hex", "CRD_NET_SWITCH -", "CRD_NET_SWITCH " + nonce(1)), ("a switch ?", "CRD_NET_SWITCH -", "CRD_NET_SWITCH ?"),
        ("a short switch", "CRD_NET_SWITCH -", "CRD_NET_SWITCH " + nonce(1)[:-1]),
        ("a switch in upper case", "CRD_NET_SWITCH -", "CRD_NET_SWITCH " + nonce(1).upper()),
        ("a switch and a word", "CRD_NET_SWITCH -", "CRD_NET_SWITCH - x"),
        ("a device named CRD_END", " My phone", " CRD_END"), ("a device named as a result", " My phone", " CRD_NET off"),
        ("no files", "CRD_NET_FILES", "CRD_NET_X"), ("a key of the files is missing", " dir=ok", ""),
        ("a key of the files twice", " dir=ok", " dir=ok dir=ok"), ("a key of the files twice, unlike", " dir=ok", " dir=ok dir=bad"),
        ("a key of a later version", " dir=ok", " dir=ok lock=ok"), ("a value that is none", " dir=ok", " dir=fine"),
        ("no value", " dir=ok", " dir"), ("the directory is bad", "dir=ok key=ok devices=ok\n" + dev1 + dev2, "dir=bad key=bad devices=bad\n"),
        ("the list is bad", "devices=ok\n" + dev1 + dev2, "devices=bad\n"), ("no device", dev1 + dev2, ""),
        ("a device without a name", " My phone", ""), ("a device with a short pin", D1, D1[:-1]), ("the same device twice", dev1, dev1 * 2),
        ("no pin", pin_line, ""), ("no address", addr_line, ""), ("neither key nor address", pin_line + addr_line, "CRD_NET_PIN -\nCRD_NET_ADDR -\n"))]
    for why in ("dev-taken", "key-taken", "changed"):
        answers += [(f"{why} with {n}", f"CRD_NET refused {why}\n{x}CRD_END\n", 1) for n, x in (
            ("the device", dev1), ("no device", ""), ("two devices", dev1 + dev2), ("a device that is none", "CRD_NET_DEVICE x\n"))]
    answers += [(f"refused {r}", f"CRD_NET_BEGIN\nCRD_NET refused {r}\nCRD_END\n", 2 if r == "usage" else 1)
                for r in REASONS if r not in ("dev-taken", "key-taken", "changed")]
    for c in COMMANDS.values():
        assert set(c["refusals"]) | set(c["unknowns"]) <= set(REASONS) and set(c["results"]) <= set(RESULTS)
    return {
        "about": "Contract of `crd net ...` (pairing and the switch of crd's network entry). Generated by gen_admin.py; do not "
                 "edit. Files are relative to ~/.claude-remote; @server-1 stands for the PEM file of that key of vectors.json, "
                 "also where a new key is made; the switch that off or reset writes is random, here it is 0ff and the number of the step "
                 "(from 1) in 13 hex digits; @dir for an empty directory; the clock stands at `now`.",
        "now": NOW, "rules": RULES,
        "limits": {"input_bytes": MAX_INPUT, "input_wait_s": 10, "lock_wait_s": 5, "settle_s": 6, "name_bytes": MAX_NAME, "devices": MAX_DEVICES},
        "hidden": [[f"{a:04X}", f"{b:04X}"] for a, b in HIDDEN],
        "blank": [[f"{a:04X}", f"{b:04X}"] for a, b in BLANK],
        "commands": COMMANDS, "actions": ACTIONS,
        "results": {k: {"action": a, "meaning": m} if a else {"meaning": m} for k, (a, m) in RESULTS.items()},
        "reasons": {k: {"action": a, "meaning": m} for k, (a, m) in REASONS.items()},
        "pair_input": pair_input,
        "answers": [{"name": n, "stdout": s, "exit": c, "read": read_answer(s, c)} for n, s, c in answers],
        "flows": flows,
    }


def main():
    out = HERE / "admin.json"
    text = json.dumps(build(), indent=1, ensure_ascii=False) + "\n"
    if sys.argv[1:] == ["--check"]:
        if not out.exists() or out.read_text(encoding="utf-8") != text:
            sys.exit("admin.json differs from gen_admin.py")
        print("ok")
        return
    out.write_text(text, encoding="utf-8")


main()
