#!/usr/bin/env python3
"""Golden vectors for CRP/1 (claude-remote protocol), spec: B0-spec.md revision 2 (docs/crd.md links it).

Since B1a this directory (protocol/crp/golden/ in the repo) is the source of truth. The only change against
revision 2 is the `modelInput` key: the inputs of the reference models (ring operations, transcript contents,
the reference negotiation parameters) recorded next to `expect`, so the Go and Kotlin tests replay them instead
of re-typing build_vectors(). Frames, streams and expect are byte-for-byte unchanged, except the login junk of
vector 01, which names the documentation address 192.0.2.1 (RFC 5737) instead of a LAN address (B1a review A-F18).
Batch B6 added vectors 46-50 (feature `in.once`, the input crd really delivers); 15, 16 and 33-37 describe the durable
`in`, which no daemon offers. Batch B7 added 51-64 (feature `term.pty`; 12-14 and 42 describe an older `term`) and 65-69
(feature `rpc.cmd`: the small commands of the app over `rpc exec`, among them four writes).

Run:  python3 -I gen.py            (writes NN-*.json + index.json next to this file and marks.go, then re-verifies them)
      python3 -I gen.py --check    (only verifies the files on disk; exit 1 on any mismatch)

Everything a vector claims is COMPUTED here: frame bytes by the reference encoder, the decoded form by
the reference decoder (round trip asserted, per connection and direction), and every "expect" block by the
small reference models below (version negotiation, connection table / supersede, resume ring, ack guard,
transcript watch, input dedup + pacing, rpc exec deny-scan, window-size owner). The Go daemon and the
Kotlin client MUST both pass every vector (spec section 10).
No randomness: ids, epochs and nonces are fixed strings.

Pure stdlib, no network, writes only into this directory and the table crd/internal/tmuxgate/marks.go (`marks_go`).
"""
import hashlib
import json
import os
import re
import struct
import sys
import unicodedata

HERE = os.path.dirname(os.path.abspath(__file__))
MARKS_GO = os.path.normpath(os.path.join(HERE, "../../../crd/internal/tmuxgate/marks.go"))

# --------------------------------------------------------------------------------------------------
# Framing (spec section 3)
# --------------------------------------------------------------------------------------------------
MAGIC = bytes([0x89, 0x43, 0x52, 0x50, 0x0D, 0x0A, 0x1A, 0x0A])  # "\x89CRP\r\n\x1a\n"
JUNK_LIMIT = 65536            # bytes a client skips before the magic (login-shell noise)
DEFAULT_MAX_FRAME = 1 << 20   # value of the length field, i.e. bytes after it
MIN_MAX_FRAME = 65536         # a HELLO below this is refused (every limit below is sized to fit it)
HARD_MAX_FRAME = 16 << 20
PRE_NEGOTIATION_MAX = 65536   # first frame of each direction (HELLO / WELCOME / BYE)
PIECE = 49152                 # max blob bytes of one TX / TOUT / RPCPART / RPCRES frame (fits MIN_MAX_FRAME)
FLAG_BLOB = 0x01

TYPES = {
    0x01: "HELLO", 0x02: "WELCOME", 0x03: "BYE", 0x04: "PING", 0x05: "PONG", 0x06: "ERR", 0x07: "STATE",
    0x10: "SUB", 0x11: "UNSUB", 0x12: "ACK",
    0x20: "EV", 0x21: "SNAP", 0x22: "TX",
    0x30: "TOUT", 0x31: "TSTATE", 0x32: "TSIZE",
    0x40: "IN", 0x41: "INACK", 0x42: "INSKIP", 0x43: "TIN", 0x44: "TINACK",
    0x50: "RPC", 0x51: "RPCRES", 0x52: "RPCPART",
}
CODE = {v: k for k, v in TYPES.items()}
C2S, S2C, BOTH = {"c2s"}, {"s2c"}, {"c2s", "s2c"}
DIRS = {
    "HELLO": C2S, "WELCOME": S2C, "BYE": BOTH, "PING": BOTH, "PONG": BOTH, "ERR": S2C, "STATE": C2S,
    "SUB": C2S, "UNSUB": C2S, "ACK": C2S, "EV": S2C, "SNAP": S2C, "TX": S2C,
    "TOUT": S2C, "TSTATE": S2C, "TSIZE": C2S, "IN": C2S, "INACK": S2C, "INSKIP": C2S, "TIN": C2S, "TINACK": S2C,
    "RPC": C2S, "RPCRES": S2C, "RPCPART": S2C,
}
BLOB_TYPES = {"EV", "TX", "TOUT", "IN", "TIN", "RPC", "RPCRES", "RPCPART"}
FIRST_FRAME = {"c2s": {"HELLO"}, "s2c": {"WELCOME", "BYE"}}

REQUIRED = {
    "HELLO": ["proto", "dev", "link", "att", "ie", "app", "feats", "maxFrame"],
    "WELCOME": ["proto", "conn", "srv", "feats", "maxFrame", "now", "host", "streams", "inGen"],
    "BYE": ["code"],
    "PING": ["t"], "PONG": ["t"],
    "ERR": ["code", "re"],
    "STATE": ["fg"],
    "SUB": ["st"], "UNSUB": ["st"], "ACK": ["acks"],
    "EV": ["st", "ep", "seq"],
    "SNAP": ["st", "ep", "seq", "from", "reason"],
    "TX": ["wid", "u", "f", "o", "enc"],
    "TOUT": ["sid"],  # and tseq (term), or gen and o (term.pty)
    "TSTATE": ["sid", "state"],
    "TSIZE": ["sid", "cols", "rows"],
    "IN": ["sid", "iseq", "exp"],
    "INACK": ["sid", "iseq", "st"],
    "INSKIP": ["sid", "to"],
    "TIN": ["sid", "gen", "n", "k", "exp"],
    "TINACK": ["sid", "gen", "from", "n", "st"],
    "RPC": ["id", "m", "tag", "cmd", "ms"],
    "RPCRES": ["id", "ok"],
    "RPCPART": ["id", "part"],
}
# Top-level header keys with a fixed JSON type wherever they appear (nested objects are not checked here).
INT_FIELDS = {"hi", "at", "seq", "iseq", "tseq", "f", "o", "t", "maxFrame", "cols", "rows", "part", "att", "id", "ms", "to",
              "from", "now", "pingMs", "retryMs", "min", "max", "exp", "gen", "n"}
STR_FIELDS = {"st", "ep", "sid", "dev", "link", "ie", "code", "re", "tag", "cmd", "m", "wid", "u", "enc", "reason",
              "state", "app", "srv", "conn", "inGen", "owner", "via", "orig", "rule", "msg", "k", "marker", "see", "saw", "sum"}
# `resume` has no type here: in HELLO it is an object.
BOOL_FIELDS = {"fg", "ok", "last", "more", "reset", "redraw", "active", "painted", "quiet", "renew"}
NONNEG_INT = INT_FIELDS - {"t"}


class ProtoError(Exception):
    def __init__(self, code, msg):
        super().__init__(f"{code}: {msg}")
        self.code = code


def canon(header):
    """Canonical header JSON: sorted keys (code point), no whitespace, UTF-8 not \\u-escaped (U+2028, <, >, & raw);
    only '"', '\\' and C0 controls are escaped (\\b \\t \\n \\f \\r short forms, others \\u00xx lowercase)."""
    return json.dumps(header, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def encode(type_name, header, blob=None):
    h = canon(header) if header else b""
    if len(h) > 0xFFFF:
        raise ProtoError("E_FRAME", "header over 65535 bytes")
    flags = FLAG_BLOB if blob is not None else 0
    body = struct.pack(">BBH", CODE[type_name], flags, len(h)) + h + (blob or b"")
    return struct.pack(">I", len(body)) + body


def validate(name, header, has_blob):
    for k in REQUIRED[name]:
        if k not in header:
            raise ProtoError("E_PROTO", f"{name} without '{k}'")
    for k, v in header.items():
        if k in INT_FIELDS and (not isinstance(v, int) or isinstance(v, bool) or (k in NONNEG_INT and v < 0)
                                or abs(v) > (1 << 53)):
            raise ProtoError("E_PROTO", f"{name}.{k} is not a valid integer")
        if k in STR_FIELDS and not isinstance(v, str):
            raise ProtoError("E_PROTO", f"{name}.{k} is not a string")
        if k in BOOL_FIELDS and not isinstance(v, bool):
            raise ProtoError("E_PROTO", f"{name}.{k} is not a boolean")
    if has_blob and name not in BLOB_TYPES:
        raise ProtoError("E_PROTO", f"{name} carries a blob")
    if name in ("TX", "TOUT", "IN", "TIN") and not has_blob:
        raise ProtoError("E_PROTO", f"{name} without blob")
    if name == "TOUT" and "tseq" not in header and not ("gen" in header and "o" in header):
        raise ProtoError("E_PROTO", "TOUT needs tseq, or gen and o")
    if name == "EV":
        st = header.get("st")
        if st == "ev" and not has_blob:
            raise ProtoError("E_PROTO", "EV(ev) without blob")
        if st == "sess" and ("ops" not in header or has_blob):
            raise ProtoError("E_PROTO", "EV(sess) needs ops in the header and no blob")
        if st not in ("ev", "sess"):
            raise ProtoError("E_PROTO", f"EV of unknown stream {st!r}")


def decode_one(buf, pos, max_frame, direction):
    """Decode one frame at buf[pos:]. Returns (frame_dict, new_pos) or (None, pos) when incomplete."""
    if len(buf) - pos < 4:
        return None, pos
    (ln,) = struct.unpack_from(">I", buf, pos)
    if ln < 4:
        raise ProtoError("E_FRAME", f"length {ln} < 4")
    if ln > max_frame:
        raise ProtoError("E_FRAME", f"length {ln} > maxFrame {max_frame}")
    if len(buf) - pos - 4 < ln:
        return None, pos
    t, flags, hlen = struct.unpack_from(">BBH", buf, pos + 4)
    if flags & ~FLAG_BLOB:
        raise ProtoError("E_PROTO", f"reserved flag bits 0x{flags:02x}")
    if 4 + hlen > ln:
        raise ProtoError("E_FRAME", "header longer than frame")
    hraw = bytes(buf[pos + 8: pos + 8 + hlen])
    blob = bytes(buf[pos + 8 + hlen: pos + 4 + ln])
    has_blob = bool(flags & FLAG_BLOB)
    if not has_blob and blob:
        raise ProtoError("E_PROTO", "bytes after header without the blob flag")
    if t not in TYPES:
        if t >= 0x80:  # extension range: skip silently
            return {"type": t, "typeName": None, "ignored": True}, pos + 4 + ln
        raise ProtoError("E_PROTO", f"unknown core type 0x{t:02x}")
    name = TYPES[t]
    if direction not in DIRS[name]:
        raise ProtoError("E_PROTO", f"{name} in direction {direction}")
    try:
        header = json.loads(hraw.decode("utf-8")) if hlen else {}
    except (UnicodeDecodeError, ValueError) as e:
        raise ProtoError("E_PROTO", f"header is not UTF-8 JSON ({e.__class__.__name__})")
    if not isinstance(header, dict):
        raise ProtoError("E_PROTO", "header is not a JSON object")
    validate(name, header, has_blob)
    fr = {"type": t, "typeName": name, "flags": flags, "header": header}
    if has_blob:
        fr["blobHex"] = blob.hex()
    return fr, pos + 4 + ln


def decode_stream(buf, direction, max_frame=DEFAULT_MAX_FRAME, excerpt=False, skip_junk=False):
    """Decode ONE direction of ONE connection. Returns {"junkSkipped": n, "frames": [...]} or raises ProtoError.
    excerpt=False: the first frame is the handshake frame of that direction (<= 64 KiB, HELLO resp. WELCOME/BYE).
    excerpt=True: the bytes start after a handshake that negotiated `max_frame` (used by mid-connection vectors)."""
    pos = 0
    junk = 0
    if skip_junk:
        idx = buf.find(MAGIC, 0, JUNK_LIMIT + len(MAGIC))
        if idx < 0:
            raise ProtoError("E_NO_DAEMON", f"no CRP magic in the first {JUNK_LIMIT} bytes")
        junk = idx
        pos = idx + len(MAGIC)
    else:
        if buf[: len(MAGIC)] != MAGIC:
            raise ProtoError("E_PROTO", "stream does not start with the CRP magic")
        pos = len(MAGIC)
    frames = []
    first = not excerpt
    while pos < len(buf):
        limit = PRE_NEGOTIATION_MAX if first else max_frame
        fr, npos = decode_one(buf, pos, limit, direction)
        if fr is None:
            raise ProtoError("E_FRAME", "truncated frame at end of buffer")
        if first and fr.get("typeName") not in FIRST_FRAME[direction]:
            raise ProtoError("E_PROTO", f"first frame {fr.get('typeName')} is not a handshake frame of {direction}")
        frames.append(fr)
        pos = npos
        first = False
    return {"junkSkipped": junk, "frames": frames}


# --------------------------------------------------------------------------------------------------
# Reference models (spec sections 2, 4, 5, 6)
# --------------------------------------------------------------------------------------------------
SERVER_PROTO = (1, 1)  # (min, max) this daemon speaks
SERVER_FEATS = ["ev", "sess", "tx", "term", "in", "rpc.exec", "gzip"]


def negotiate(hello, server_proto=SERVER_PROTO, server_feats=SERVER_FEATS, server_max_frame=DEFAULT_MAX_FRAME):
    common = [p for p in hello["proto"] if server_proto[0] <= p <= server_proto[1]]
    if not common:
        return {"result": "BYE", "code": "E_VERSION", "min": server_proto[0], "max": server_proto[1]}
    if int(hello["maxFrame"]) < MIN_MAX_FRAME:
        return {"result": "BYE", "code": "E_PROTO", "msg": f"maxFrame below {MIN_MAX_FRAME}"}
    feats = [f for f in server_feats if f in hello["feats"]]  # server order, intersection
    return {"result": "WELCOME", "proto": max(common), "feats": feats,
            "maxFrame": min(int(hello["maxFrame"]), server_max_frame, HARD_MAX_FRAME)}


class ConnTable:
    """Daemon side, spec 2.5: one connection per (dev, link); a higher `att` supersedes, a lower/equal one is STALE."""

    def __init__(self):
        self.by_key = {}

    def hello(self, conn, dev, link, att):
        key = (dev, link)
        cur = self.by_key.get(key)
        if cur is None:
            self.by_key[key] = (conn, att)
            return {"accept": conn}
        if att > cur[1]:
            self.by_key[key] = (conn, att)
            return {"accept": conn, "superseded": cur[0]}
        return {"reject": conn, "code": "STALE", "current": cur[0]}


EV_SOURCES = ["events", "notify", "legacy", "forget"]  # seeding order at daemon start (spec 4.4)


class Ring:
    """Per-host durable stream (ev or sess). `last` is the stream counter, independent of retention.
    items: the CONTIGUOUS resume ring (trimmed from the front by count here; bytes/age too in the daemon).
    store: newest `per_src` items of every source, never trimmed by age (the SNAP backlog = Stage A's tail -n 25)."""

    def __init__(self, ep, capacity, per_src=25):
        self.ep, self.capacity, self.per_src = ep, capacity, per_src
        self.items, self.last, self.store = [], 0, {}
        self.ops, self.recording = [], True

    def append(self, src, payload):
        if self.recording:
            self.ops.append({"op": "append", "src": src, "line": payload})
        self.last += 1
        it = (self.last, src, payload)
        self.items.append(it)
        del self.items[: max(0, len(self.items) - self.capacity)]
        lst = self.store.setdefault(src, [])
        lst.append(it)
        del lst[: max(0, len(lst) - self.per_src)]
        return self.last

    def trim_before(self, seq):
        """Retention by age/bytes in the daemon: drop ring items with seq < `seq` (the store keeps its 25 per source)."""
        self.ops.append({"op": "trimBefore", "seq": seq})
        self.items = [it for it in self.items if it[0] >= seq]

    def seed(self, files):
        """Daemon start: the last `per_src` lines of every source file, sources in EV_SOURCES order, then follow from EOF."""
        self.ops.append({"op": "seed", "files": {k: list(v) for k, v in files.items()}})
        self.recording = False
        for src in EV_SOURCES:
            for line in files.get(src, [])[-self.per_src:]:
                self.append(src, line)
        self.recording = True

    @property
    def first(self):
        return self.items[0][0] if self.items else self.last + 1

    def backlog(self):
        return sorted((it for lst in self.store.values() for it in lst), key=lambda it: it[0])

    def snap_header(self, st, reason):
        back = self.backlog()
        return {"st": st, "ep": self.ep, "seq": self.last, "from": back[0][0] if back else self.last + 1, "reason": reason}

    def resume(self, client):
        """client = {"ep":..,"seq":..} or None. Returns ("replay", items) or ("snapshot", reason, backlog)."""
        self.ops.append({"op": "resume", "client": client})
        if client is None:
            return ("snapshot", "new", self.backlog())
        if client["ep"] != self.ep:
            return ("snapshot", "epoch", self.backlog())
        if client["seq"] > self.last:
            return ("snapshot", "ahead", self.backlog())
        if client["seq"] + 1 < self.first:
            return ("snapshot", "overflow", self.backlog())
        return ("replay", [it for it in self.items if it[0] > client["seq"]])

    def next_for(self, sent):
        """What a connection that has sent up to `sent` gets next (spec 4.3 'mid-connection overflow')."""
        self.ops.append({"op": "nextFor", "sent": sent})
        nxt = sent + 1
        if nxt > self.last:
            return ("idle",)
        if nxt < self.first:
            return ("snapshot", "overflow", self.backlog())
        return ("item", next(it for it in self.items if it[0] == nxt))


class AckGuard:
    """Daemon side ACK rules (spec 4.2): ceiling = max(resume position, highest seq sent, S of the last SNAP)."""

    def __init__(self, ep, resume_seq=0):
        self.ep, self.ceiling, self.acked = ep, resume_seq, 0

    def sent(self, seq):
        self.ceiling = max(self.ceiling, seq)

    def ack(self, ep, seq):
        if ep != self.ep:
            return "ignored:ep"
        if seq > self.ceiling:
            return "E_PROTO"
        if seq < self.acked:
            return "ignored:old"
        self.acked = seq
        return "ok"


class ClientStream:
    """Client side state machine of one durable stream (spec 4.2): NORMAL, BACKLOG (after a SNAP), close-and-resume on a gap."""

    def __init__(self, ep=None, pos=0):
        self.ep, self.pos, self.mode, self.snap_s = ep, pos, "normal", None

    def on_snap(self, ep, s, frm):
        self.ep, self.snap_s = ep, s
        if frm > s:  # empty backlog
            self.pos, self.mode = s, "normal"
        else:
            self.mode = "backlog"
        return "snapshot"

    def on_item(self, ep, seq):
        if ep != self.ep:
            return "close-resume:ep"
        if self.mode == "backlog":
            if seq == self.snap_s:
                self.pos, self.mode = seq, "normal"
            return "process"
        if seq <= self.pos:
            return "drop:dup"
        if seq != self.pos + 1:
            return "close-resume:gap"
        self.pos = seq
        return "process"


TAIL = 200000  # streamd v4 backlog bytes for off == 0


class TxWatch:
    """One transcript watch with streamd v4 semantics (~/.claude-remote/streamd.py:80-117) plus CRP's `reset`,
    which is held as pending until the next emitted chunk (an adjusted read can come back empty)."""

    def __init__(self, off):
        self.off, self.pending_reset = off, False

    def poll(self, content):
        sz = len(content)
        off = self.off
        if off < 0:
            self.off = sz
            return None
        adjusted = False
        if sz < off or (off == 0 and sz > TAIL):
            off = max(0, sz - TAIL)
            adjusted = True
        if sz <= off:
            return None
        data = content[off:sz]
        nl = data.rfind(b"\n")
        if nl < 0:
            return None  # streamd leaves its offset unchanged: the next poll adjusts again
        chunk, new_off, start = data[: nl + 1], off + nl + 1, off
        if adjusted and off > 0:
            first = chunk.find(b"\n")
            chunk, start = chunk[first + 1:], off + first + 1
        self.off = new_off
        if adjusted:
            self.pending_reset = True
        if not chunk:
            return None
        reset, self.pending_reset = self.pending_reset, False
        return {"f": start, "o": new_off, "reset": reset, "chunk": chunk}


def tx_pieces(wid, uuid, res, enc="none"):
    """Split one delta into TX frames of <= PIECE bytes; every piece but the last carries more:true (spec 4.6)."""
    out, chunk, f = [], res["chunk"], res["f"]
    for i in range(0, len(chunk), PIECE):
        piece = chunk[i:i + PIECE]
        h = {"wid": wid, "u": uuid, "f": f + i, "o": f + i + len(piece), "enc": enc}
        if i == 0 and res["reset"]:
            h["reset"] = True
        if i + PIECE < len(chunk):
            h["more"] = True
        out.append((h, piece))
    return out


TRANSIENT_IN = {"E_TMUX_SOCKET", "E_SHUTDOWN", "E_OFF", "E_BUSY"}  # do not consume the iseq; resend later


def in_hash(payload):
    return hashlib.sha256(payload).hexdigest()[:16]


class InDedup:
    """At-most-once input per key (dev, ie, sid) (spec 5.4). Every FINAL answer consumes the iseq and is remembered
    with the payload hash; transient refusals, E_IN_GAP and E_IN_CONFLICT consume nothing."""

    def __init__(self, gen="g-1"):
        self.gen, self.hi, self.res, self.unk = gen, {}, {}, {}

    def offer(self, key, iseq, payload, outcome="applied"):
        """`outcome` = what delivery would produce now: 'applied' | 'refused:E_X'."""
        hi = self.hi.get(key, 0)
        h = in_hash(payload)
        if iseq <= hi:
            rec = self.res.get(key, {}).get(iseq)
            if rec is None:
                return {"st": "dup", "orig": "old"}
            if rec[1] is not None and rec[1] != h:
                return {"st": "refused", "code": "E_IN_CONFLICT"}
            if iseq in self.unk.get(key, set()):
                return {"st": "unknown"}
            return {"st": "dup", "orig": rec[0]}
        if iseq != hi + 1:
            return {"st": "refused", "code": "E_IN_GAP", "hi": hi}
        if outcome.startswith("refused:") and outcome.split(":")[1] in TRANSIENT_IN:
            return {"st": "refused", "code": outcome.split(":")[1]}
        self.hi[key] = iseq
        self.res.setdefault(key, {})[iseq] = (outcome, h)
        if outcome == "applied":
            return {"st": "applied"}
        return {"st": "refused", "code": outcome.split(":")[1]}

    def skip(self, key, to):
        hi = self.hi.get(key, 0)
        for i in range(hi + 1, to + 1):
            self.res.setdefault(key, {})[i] = ("skipped", None)
        self.hi[key] = max(hi, to)
        return {"st": "skipped", "hi": self.hi[key]}

    def crash_after_intent(self, key, iseq, payload):
        """Daemon persisted the intent for iseq, then died before tmux confirmed it."""
        self.hi[key] = iseq
        self.res.setdefault(key, {})[iseq] = ("unknown", in_hash(payload))
        self.unk.setdefault(key, set()).add(iseq)


def client_on_welcome(stored_gen, welcome_gen, local_acked_hi, in_hi):
    """Client rule (spec 5.4): rotate `ie` when the daemon's input state is not the one it talked to."""
    if stored_gen is not None and stored_gen != welcome_gen:
        return {"action": "rotate-ie", "why": "inGen"}
    for sid, hi in local_acked_hi.items():
        if sid in in_hi and in_hi[sid]["iseq"] < hi:
            return {"action": "rotate-ie", "why": "inHi-below-acked", "sid": sid}
    nxt = {sid: max(local_acked_hi.get(sid, 0), in_hi.get(sid, {}).get("iseq", 0)) + 1
           for sid in sorted(set(local_acked_hi) | set(in_hi))}
    return {"action": "keep", "nextIseq": nxt}


PASTE_OVER = 400  # bytes; S0.4 canonical script: longer text goes through load-buffer + paste-buffer -p
GAP_BEFORE_ENTER_MS = 60
GAP_AFTER_ESCAPE_MS = 300
CSI_KEYS = {b"\x1b[A": "Up", b"\x1b[B": "Down", b"\x1b[C": "Right", b"\x1b[D": "Left"}
SINGLE_KEYS = {b"\r": "Enter", b"\t": "Tab", b"\x03": "C-c", b"\x7f": "BSpace"}


def pacing_plan(name, data, buf_name="crp-in-1"):
    """Parked-input delivery plan (spec 5.4) derived from S0.4 (davka-A/s0-hook-spike.md section 8).
    A text run goes through load-buffer + paste-buffer -p when it is > 400 B, contains a newline, or ends with ';'
    (a send-keys argv ending in ';' is a tmux command separator)."""
    try:
        data.decode("utf-8")
    except UnicodeDecodeError:
        return {"refused": "E_IN_UTF8"}
    target = "=" + name + ":"
    ops, text = [], b""

    def flush():
        nonlocal text
        if not text:
            return
        s = text.decode("utf-8")
        if len(text) <= PASTE_OVER and b"\n" not in text and not text.endswith(b";"):
            ops.append({"tmux": ["send-keys", "-t", target, "-l", "--", s]})
        else:
            ops.append({"tmux": ["load-buffer", "-b", buf_name, "-"], "stdin": s})
            ops.append({"tmux": ["paste-buffer", "-p", "-d", "-b", buf_name, "-t", target]})
        text = b""

    i = 0
    while i < len(data):
        three = data[i:i + 3]
        one = data[i:i + 1]
        if three in CSI_KEYS:
            flush(); ops.append({"tmux": ["send-keys", "-t", target, CSI_KEYS[three]]}); i += 3
        elif one == b"\x1b":
            flush(); ops.append({"tmux": ["send-keys", "-t", target, "Escape"]}); ops.append({"sleepMs": GAP_AFTER_ESCAPE_MS}); i += 1
        elif one in SINGLE_KEYS:
            had_text = bool(text)
            flush()
            if one == b"\r" and (had_text or (ops and "tmux" in ops[-1])):
                ops.append({"sleepMs": GAP_BEFORE_ENTER_MS})
            ops.append({"tmux": ["send-keys", "-t", target, SINGLE_KEYS[one]]}); i += 1
        elif one == b"\n":
            text += one; i += 1
        elif one[0] < 0x20:
            return {"refused": "E_IN_UNSUPPORTED", "byte": one.hex()}
        else:
            text += one; i += 1
    flush()
    return {"ops": ops}


# Feature `in.once` (batch B6): one IN = one whole chat message or one Escape, delivered at most once and never resent.
# Same frames as `in`, other rules: no input.log, no outbox, no inHi, no INSKIP, no E_IN_GAP / E_IN_CONFLICT, no `orig`.
FEAT_IN_ONCE = "in.once"
ONCE_SERVER_FEATS = ["ev", "sess", "tx", FEAT_IN_ONCE, "rpc.exec", "gzip"]  # what crd 0.3.0 offers, in daemon order
ONCE_MAX_BLOB = 32768
ONCE_TEXT_EXP_MS = 10000    # exp = daemon clock at the hand-over + this
ONCE_ESCAPE_EXP_MS = 4000
ONCE_ESCAPE_MERGE_MS = 1000
# `refused` = not one byte went into the pane. Value: may the client then use Stage A (only in an ACTIVE tab)? Only where the
# daemon did not look at the pane, so its answer says nothing new: Stage A types blind, and a code that comes from the screen
# (a draft, no input box, a foreign mode) may stand for a dialog the daemon did not recognise, or for a text that must not be sent.
ONCE_REFUSED = {
    "E_IN_UNSUPPORTED": False, "E_IN_SIZE": False, "E_IN_UTF8": False, "E_IN_EXPIRED": False, "E_NO_SESSION": False,
    "E_PANE_CMD": False, "E_DIALOG": False,
    "E_PANE_MODE": False, "E_DRAFT": False, "E_NO_PROMPT": False, "E_TMUX_SOCKET": True, "E_BUSY": True, "E_OFF": True,
    "E_SHUTDOWN": True,
}
# `unknown` = writing began and the result is not certain; never Stage A.
ONCE_UNKNOWN = ["E_IN_STAYED", "E_IN_PARTIAL"]


def once_blob(data):
    """None = a deliverable blob, else its refusal code; checked in this order: size, UTF-8, shape. The shapes: exactly
    ESC, or `<text>\\r` where text is not blank and its only control characters (category Cc) are \\n and \\t."""
    if len(data) > ONCE_MAX_BLOB:
        return "E_IN_SIZE"
    try:
        s = data.decode("utf-8")
    except UnicodeDecodeError:
        return "E_IN_UTF8"
    if s == "\x1b":
        return None
    text = s[:-1]
    if not s.endswith("\r") or not text.strip() or any(unicodedata.category(c) == "Cc" and c not in "\n\t" for c in text):
        return "E_IN_UNSUPPORTED"
    return None


def once_writes(pane, buf, data):
    """What a delivered blob writes, in order. The text goes only over stdin, never into an argv."""
    if data == b"\x1b":
        return [{"tmux": ["send-keys", "-t", pane, "Escape"]}, {"sleepMs": GAP_AFTER_ESCAPE_MS}]
    return [{"tmux": ["load-buffer", "-b", buf, "-"], "stdin": data[:-1].decode("utf-8")},
            {"tmux": ["paste-buffer", "-p", "-r", "-d", "-b", buf, "-t", pane]},
            {"sleepMs": GAP_BEFORE_ENTER_MS},
            {"tmux": ["send-keys", "-t", pane, "Enter"]}]


class InOnce:
    """The iseq counter of ONE connection: from 1, shared by all sids, gaps allowed. Every IN moves it, a refused one too."""

    def __init__(self):
        self.last = 0

    def offer(self, iseq, payload, outcome="applied"):
        """`outcome` = what delivery of a good blob would produce: 'applied' | 'refused:E_X' | 'unknown:E_X'."""
        if iseq <= self.last:
            return {"st": "dup"}
        self.last = iseq
        code = once_blob(payload)
        if code is not None:
            return {"st": "refused", "code": code}
        st, _, code = outcome.partition(":")
        if st == "applied":
            return {"st": st, "via": "keys"}
        assert code in (ONCE_REFUSED if st == "refused" else ONCE_UNKNOWN), outcome
        return {"st": st, "code": code}


def once_escapes(at_ms):
    """Escapes to one sid from any connection: True = typed, False = merged into the last typed one (still `applied`)."""
    out, typed = [], None
    for t in at_ms:
        out.append(typed is None or t - typed >= ONCE_ESCAPE_MERGE_MS)
        if out[-1]:
            typed = t
    return out


# --------------------------------------------------------------------------------------------------
# Feature term.pty (batch B7, vectors 51-64): the terminal of a tab over crd. A `gen` is one subscription, numbered by
# the client, rising over the whole connection. The durable `term` (12-14, 42) is an older draft no daemon offers.
# --------------------------------------------------------------------------------------------------
FEAT_TERM_PTY = "term.pty"
TERM_SERVER_FEATS = ["ev", "sess", "tx", FEAT_IN_ONCE, FEAT_TERM_PTY, "rpc.exec", "gzip"]  # daemon order
TERM_MAX_BLOB = 16384  # one TIN or TOUT
TERM_MARKER = re.compile(r"[A-Za-z0-9._-]{1,163}")
TERM_EXP_MS = 5000
TERM_LOCKED = -1  # the image lock P: -1 = locked until an image ends, 0 = open, else the offset whose ACK opens it
# TSTATE that ends a gen -> its reasons
TERM_ENDS = {
    "refused": ["E_NO_SESSION", "E_TMUX_SOCKET", "E_OFF", "E_SHUTDOWN", "E_BUSY", "E_TERM_TMUX", "E_TERM_IMAGE", "E_TERM_FAULT"],
    "detached": ["external"],
    "gone": ["ended", "server-changed"],
}
# TINACK refused codes (nothing went into the pane) -> how the client gets its input back: "self" (it asks at once),
# "button" (the user does), "cause" (as the code that stopped the input; "self" when it is not known), "gen" (a new
# gen), None (the gen ends).
TERM_REFUSED = {
    "E_TERM_LOCKED": "self", "E_TERM_SCROLL": "self", "E_TERM_PANE": "self", "E_TERM_HALT": "cause", "E_TERM_GEN": "gen",
    "E_PANE_MODE": "button", "E_BUSY": "button", "E_IN_EXPIRED": "button", "E_IN_SIZE": "button",
    "E_IN_UNSUPPORTED": "button", "E_IN_UTF8": "button",
    "E_NO_SESSION": None, "E_TMUX_SOCKET": None, "E_OFF": None, "E_SHUTDOWN": None,
}
TERM_UNKNOWN = {"E_TIMEOUT": "button", "E_IN_PARTIAL": "button"}
# Which refusal is told when several apply: the first of these groups.
TERM_RANK = [["E_TERM_GEN"], ["E_TERM_HALT"], ["E_IN_EXPIRED"], ["E_IN_SIZE", "E_IN_UNSUPPORTED", "E_IN_UTF8"],
             ["E_TERM_LOCKED"], ["E_BUSY"], ["E_NO_SESSION", "E_TMUX_SOCKET", "E_OFF", "E_SHUTDOWN"], ["E_TERM_PANE"],
             ["E_PANE_MODE"], ["E_TERM_SCROLL"]]
# Feature term.see (vectors 70, 71), offered only together with term.pty: TIN.see of a k or p says what the client's
# display showed when the user typed it; the daemon looks for that in the very tmux command that writes.
FEAT_TERM_SEE = "term.see"
# Claude's input box; neither it nor a dialog; the dialog TIN.sum is of, with the rows of TIN.saw; the same of a dialog whose top edge is out of sight
TERM_SEE = {"box", "none", "dialog", "part"}
TERM_SAW = re.compile(r"[A-Za-z0-9]+([ \n][A-Za-z0-9]+)*")  # words of ASCII letters and digits, one space between; rows by LF
TERM_MAX_SAW, TERM_MAX_SAW_ROWS = 1024, 16
TERM_SUM = re.compile(r"[0-9a-f]{64}")
TERM_SEE_REFUSED = {"E_TERM_SEEN": "self"}  # it was not there: not one byte went in, and it is told after every other reason
TERM_SEE_RANK = TERM_RANK + [["E_TERM_SEEN"]]
TERM_END_CODES = TERM_RANK[6]  # a gen refused with one of these passes it on to the inputs that have not started


def composed(row):
    """A letter and the marks behind it (NFD, as macOS writes names of files) as the one letter Unicode has for them, mark by mark: an emulator
    draws the one, tmux holds the others. A mark that does not fit stays, and what comes behind it stays with it."""
    out = ""
    for c in row:
        one = unicodedata.normalize("NFC", out[-1] + c) if out and unicodedata.category(c)[0] == "M" and unicodedata.category(out[-1])[0] == "L" else ""
        out = out[:-1] + one if len(one) == 1 else out + c
    return out


def letter_marks():
    """Every (letter, mark) of the basic plane that `composed` makes one letter of, with that letter: crd has no Unicode normalization."""
    chars = [c for c in map(chr, range(0x80, 0x10000)) if unicodedata.category(c)[0] in "LM"]
    pairs = [d.split() for d in map(unicodedata.decomposition, chars) if len(d.split()) == 2 and d[0] != "<"]
    first, second = ({chr(int(p[i], 16)) for p in pairs} for i in (0, 1))
    first |= {c for c in chars if unicodedata.normalize("NFD", c) != c}  # a mark that belongs before one the letter has: \u00fa and \u031b are \u1ee9
    second |= {c for c in chars if unicodedata.normalize("NFC", c)[0] in second}  # also two marks in one: u and \u0344 are \u01d8
    each = ((a, m, unicodedata.normalize("NFC", a + m)) for a in sorted(first) if unicodedata.category(a)[0] == "L"
            for m in sorted(second) if unicodedata.category(m)[0] == "M")
    return [(a, m, one) for a, m, one in each if len(one) == 1]


def marks_go():
    """crd/internal/tmuxgate/marks.go. Unicode never changes a composition it has, so another version of Python gives the same."""
    text = "".join(f"\\u{ord(c):04x}" for three in letter_marks() for c in three)
    rows = [text[i:i + 144] for i in range(0, len(text), 144)]
    return "// Code generated by protocol/crp/golden/gen.py; DO NOT EDIT.\n\npackage tmuxgate\n\n" \
        "// letterMarks is a letter, a mark and the letter Unicode has for both, one behind the other.\n" \
        "const letterMarks = \"\" +\n" + " +\n".join(f'\t"{r}"' for r in rows) + "\n"


def dialog_signs(row):
    """What a terminal cannot draw otherwise than tmux holds it: the signs of ASCII, the letters and digits (L*, Nd) of the basic plane.
    White space counts, as one space, only between two ASCII signs; a mark (M*) that is no part of a letter as if it was not there, but one of
    U+0300 to U+036F right behind a letter outside ASCII counts: it tells that letter from the bare one."""
    out, space, before = "", False, False
    for c in composed(row):
        cat = unicodedata.category(c)
        if cat[0] == "M":
            if "\u0300" <= c <= "\u036f" and not space and out[-1:] > "~" and unicodedata.category(out[-1])[0] in "LM":
                out += c
            continue
        if c.isspace() or c <= " " or c == "\x7f":
            space = True
            continue
        ascii_ = "!" <= c <= "~"
        if space and before and ascii_:
            out += " "
        space, before = False, ascii_
        if ascii_ or c <= "\uffff" and (cat[0] == "L" or cat == "Nd"):
            out += c
    return out


def dialog_sum(rows):
    """What TIN says of the dialog on a screen, (see, sum): SHA-256 of its rows by LF, without the empty ones, from its top edge ("dialog"), or
    from the top of the screen when the edge is out of sight ("part"), down to its last option. What the user changes himself is not in it: the
    pointer, the check boxes, the last option, what is added behind the first "Yes" of a permission. (None, None) = nothing to tell."""
    option = re.compile(r" +(?:❯ *)?([0-9]{1,3})\. ")
    column = lambda r: (m := option.match(r)) and m.start(1)
    number = lambda r: int(option.match(r)[1]) if column(r) == at else 0
    last = lambda f, end: next((i for i in range(end - 1, -1, -1) if f(rows[i])), -1)
    focus = last(re.compile(r" +❯ *[0-9]{1,3}\. ").match, len(rows))
    if focus < 0:
        return None, None
    at = column(rows[focus])
    first = last(lambda r: number(r) == 1, focus + 1)
    end = focus
    for i in range(focus + 1, len(rows)):
        if number(rows[i]) == number(rows[end]) + 1:
            end = i
    edge = last(lambda r: r.startswith(("─", "▔▔▔")), first)
    about, added = [], False
    for i in range(edge + 1, end):
        r = rows[i]
        if i >= first:
            if i == first and re.match(r" [ ❯] 1\. Yes,", r):
                r, added = "1. Yes", True
            elif added and number(r) != 2:
                continue
            else:
                r, added = re.sub(r"^( +(?:❯ *)?[0-9]{1,3}\. )\[[^A-Za-z0-9\]]*\] ", r"\1", r), False
        about.append(dialog_signs(r))
    about = [x for x in about if x]
    return ("part" if edge < 0 else "dialog", hashlib.sha256("\n".join(about).encode()).hexdigest()) if about else (None, None)


def term_first(codes):
    """The code to tell of those that apply; None when none does."""
    for group in TERM_SEE_RANK:
        for c in codes:
            if c in group:
                return c
    assert not any(codes), codes
    return None


class TermInput:
    """One TIN with what the gen looked like when it came: an input is judged by that AND by the state at its write."""

    def __init__(self, g, n, k, blob, more):
        self.n, self.k, self.blob, self.more, self.cont = n, k, blob, more, False
        self.rx = (g.p, g.stop, g.confirmed, g.redraws, g.ever)
        self.started, self.st, self.code = False, None, None

    @property
    def ctrl_c(self):
        return self.k == "k" and self.blob == b"\x03"


class TermGen:
    """Daemon side of one gen: image lock, stop of the input, order of the TINACKs, TSIZE. No tmux and no time in it.
    `bind` counts the panes the gen was bound to; `confirmed` is the one whose image the client has on its display."""

    def __init__(self, sid, gen, cols, rows, send):
        self.sid, self.gen, self.cols, self.rows, self.send = sid, gen, cols, rows, send
        self.attached = self.ended = False
        self.sent = self.acked = self.redraws = 0
        self.p, self.stop = TERM_LOCKED, "no"
        self.bind, self.confirmed, self.ever = 1, 0, False
        self.img = None  # the image that started last: {"bind", "renew", "open"}; "void" = the size changed since
        self.last, self.paste, self.owed = 0, False, []
        self.resize = self.redraw = False
        self.pty = (cols, rows)  # last taken: an image that starts is of this size
        self.later = None  # a TSIZE with renew that waits for the inputs before it: [cols, rows, last n]

    # --- image ---
    def attach(self):
        self.attached = True
        self.send("TSTATE", {"sid": self.sid, "gen": self.gen, "state": "attached"})

    def out(self, blob, start=False, end=False):
        assert self.attached and not self.ended and 0 < len(blob) <= TERM_MAX_BLOB
        h = {"sid": self.sid, "gen": self.gen}
        first = self.img is None
        if first:  # the first image carries no flag and meets no request
            self.img = {"bind": self.bind, "renew": False, "open": True}
        elif start:
            self.p, self.redraw = TERM_LOCKED, False
            self.redraws += 1
            self.img = {"bind": self.bind, "renew": self.stop == "asked", "open": True}
            h["redraw"] = True
            if self.img["renew"]:
                h["renew"] = True
        if (first or start) and self.pty != (self.cols, self.rows):  # of an older size: never painted
            self.img["open"], self.redraw = False, True
        self.sent += len(blob)
        h["o"] = self.sent
        if end and self.img["open"]:
            self.img["open"], self.p = False, self.sent
            h["painted"] = True
        self.send("TOUT", h, blob)

    def rebind(self):
        self.bind, self.confirmed = self.bind + 1, 0

    def ack(self, o):
        if o > self.sent:
            raise ProtoError("E_PROTO", "ACK above sent")
        if o < self.acked:
            return
        self.acked = o
        if self.p > 0 and o >= self.p and self.img.get("void"):
            self.p = TERM_LOCKED
        elif self.p > 0 and o >= self.p:
            self.p, self.confirmed, self.ever = 0, self.img["bind"], True
            if self.img["renew"] and self.stop == "asked":
                self.stop = "no"

    # --- input ---
    def recv(self, n, k, blob, more=False):
        if self.ended:
            e = TermInput(self, n, k, blob, more)
            e.st, e.code = "refused", "E_TERM_GEN"
            self.owed.append(e)
            return self.flush()
        if n != self.last + 1:
            raise ProtoError("E_PROTO", "TIN n out of order")
        if self.paste and k in "km":
            raise ProtoError("E_PROTO", "TIN k or m inside a paste")
        self.last = n
        e = TermInput(self, n, k, blob, more)
        if k == "p":
            e.cont, self.paste = self.paste, more and self.stop == "no"
        self.owed.append(e)
        if not self.attached:
            self.begin([n])

    def verdict(self, e, found):
        codes = [found]
        p, stop, confirmed, redraws, ever = e.rx
        if e.k == "r":
            codes += [] if self.attached else ["E_TERM_LOCKED"]
        elif e.ctrl_c:
            if not ever:
                codes.append("E_TERM_LOCKED")
            elif not confirmed == self.confirmed == self.bind:
                codes.append("E_TERM_PANE")
        else:
            if stop != "no" or self.stop != "no":
                codes.append("E_TERM_HALT")
            if p != 0 or self.p != 0 or redraws != self.redraws:
                codes.append("E_TERM_LOCKED")
            if not confirmed == self.confirmed == self.bind:
                codes.append("E_TERM_PANE")
        return term_first(codes)

    def of(self, ns):
        return [e for e in self.owed if e.n in ns]

    def begin(self, ns, found=None):
        """Right before the write of one input (all pieces of a paste): None = write it, else it is refused with that."""
        es = self.of(ns)
        if self.ended:
            return es[0].code
        code = term_first([self.verdict(e, found) for e in es])
        if code is None:
            for e in es:
                e.started = True
        else:
            self.settle(es, "refused", code)
        return code

    def done(self, ns, st, code=None):
        self.settle(self.of(ns), st, code)

    def settle(self, es, st, code):
        for e in es:
            e.st, e.code = st, code
            if st != "applied" and e.k in "kp" and self.stop == "no" and not self.ended:
                self.stop, self.paste = "halted", False
        self.flush()
        if self.later and not any(e.n <= self.later[2] and e.st is None for e in self.owed):
            (cols, rows, _), self.later = self.later, None
            self.apply_size(cols, rows, True)

    def flush(self):
        while self.owed and self.owed[0].st:
            e = last = self.owed.pop(0)
            while self.owed and (self.owed[0].st, self.owed[0].code, self.owed[0].n) == (e.st, e.code, last.n + 1):
                last = self.owed.pop(0)
            h = {"sid": self.sid, "gen": self.gen, "from": e.n, "n": last.n, "st": e.st}
            if e.code:
                h["code"] = e.code
            self.send("TINACK", h)

    # --- size ---
    def size(self, cols, rows, renew=False):
        if self.later:
            self.later[:2] = [cols, rows]
        elif renew and any(e.st is None for e in self.owed):
            self.later = [cols, rows, self.last]
        else:
            self.apply_size(cols, rows, renew)

    def apply_size(self, cols, rows, renew):
        same = (cols, rows) == (self.cols, self.rows)
        self.cols, self.rows = cols, rows
        if not same:
            self.resize = True
            if self.img and self.p != 0:
                self.img["void"] = self.redraw = True
        elif not renew:
            self.redraw = True
        if renew and self.stop != "asked":
            self.stop, self.paste, self.redraw = "asked", False, True

    def take(self):
        """The daemon in LIVE takes what is asked for: first the size, then at most one forced image."""
        r = {"cols": self.cols, "rows": self.rows, "resize": self.resize, "redraw": self.redraw}
        self.resize = self.redraw = False
        self.pty = (self.cols, self.rows)
        return r

    # --- end ---
    def end(self, state=None, reason=None):
        if self.ended:
            return
        self.ended, self.paste, self.later = True, False, None
        code = reason if state == "refused" and reason in TERM_END_CODES else "E_TERM_GEN"
        self.settle([e for e in self.owed if not e.started and e.st is None], "refused", code)
        if state:
            self.send("TSTATE", {"sid": self.sid, "gen": self.gen, "state": state, "reason": reason})


def term_sid_ok(sid):
    return 0 < len(sid.encode()) <= 1024 and not any(c == ":" or c < " " or c == "\x7f" for c in sid)


class TermTable:
    """Daemon side of one connection: which gen a frame belongs to."""

    def __init__(self, send):
        self.send, self.max, self.gens = send, 0, {}

    def find(self, sid, gen):
        """The live gen, or None for one that ended (its frames are dropped)."""
        if gen < 1 or gen > self.max:
            raise ProtoError("E_PROTO", "gen never subscribed")
        g = self.gens.get(gen)
        if g is None or g.ended:
            return None
        if g.sid != sid:
            raise ProtoError("E_PROTO", "gen of another sid")
        return g

    def frame(self, name, h, blob=None):
        if name == "SUB":
            if h["gen"] <= self.max:
                raise ProtoError("E_PROTO", "SUB gen not above the last one")
            if not (20 <= h["cols"] <= 500 and 5 <= h["rows"] <= 300 and TERM_MARKER.fullmatch(h["marker"])
                    and h["marker"] not in (".", "..")):
                raise ProtoError("E_PROTO", "bad SUB of term.pty")
            self.max = h["gen"]
            for g in list(self.gens.values()):
                if g.sid == h["sid"] and not g.ended:
                    g.end()
            self.gens = {n: g for n, g in self.gens.items() if not g.ended or g.owed}
            g = self.gens[h["gen"]] = TermGen(h["sid"], h["gen"], h["cols"], h["rows"], self.send)
            if not term_sid_ok(h["sid"]):
                g.end("refused", "E_NO_SESSION")
        elif name == "UNSUB":
            g = self.find(h["sid"], h["gen"])
            if g:
                g.end()
        elif name == "ACK":
            for sid, a in h["acks"][FEAT_TERM_PTY].items():
                g = self.find(sid, a["gen"])
                if g:
                    g.ack(a["o"])
        elif name == "TSIZE":
            g = self.find(h["sid"], h["gen"])
            if g:
                g.size(h["cols"], h["rows"], h.get("renew", False))
        elif name == "TIN":
            assert h["k"] in "kpmr" and 0 < len(blob) <= TERM_MAX_BLOB and (h["k"] == "p" or not h.get("more"))
            if "see" in h and (h["see"] not in TERM_SEE or h["k"] not in "kp") or ("saw" in h) != (h.get("see") in ("dialog", "part")) or \
                    "saw" in h and (len(h["saw"]) > TERM_MAX_SAW or h["saw"].count("\n") >= TERM_MAX_SAW_ROWS or not TERM_SAW.fullmatch(h["saw"])) or \
                    "sum" in h and ("saw" not in h or not TERM_SUM.fullmatch(h["sum"])):
                raise ProtoError("E_PROTO", "bad TIN")
            if self.find(h["sid"], h["gen"]):
                self.gens[h["gen"]].recv(h["n"], h["k"], blob, h.get("more", False))
            elif h["gen"] in self.gens:  # behind what this gen still owes
                self.gens[h["gen"]].recv(h["n"], h["k"], blob)
            else:
                self.send("TINACK", {"sid": h["sid"], "gen": h["gen"], "from": h["n"], "n": h["n"], "st": "refused",
                                     "code": "E_TERM_GEN"})


class TermClient:
    """Client side of one gen. It types only into an image it has ACKed, and after a hole only once the image it asked
    for is ACKed. The verdict on a frame: "take", "drop" (an ended gen, no violation) or "broken" (UNSUB, Stage A)."""

    def __init__(self):
        self.attached = self.ended = self.ever = self.halted = self.renew = self.paste = False
        self.locked, self.o, self.painted, self.n, self.owed, self.cause = True, 0, None, 0, [], None
        self.dims, self.void = None, False  # the last size sent; void = it changed since the image began

    @property
    def phase(self):
        return None if self.ended else "HALTED" if self.halted else "LOCKED" if self.locked else "LIVE"

    def on_state(self, h):
        if self.ended:
            return "drop"
        if ("reason" in h) == (h["state"] == "attached") or (h["state"] == "attached" and self.attached):
            return "broken"
        self.attached, self.ended = True, h["state"] != "attached"
        return "take"

    def on_out(self, h, size):
        if self.ended:
            return "drop"
        if not self.attached or h["o"] != self.o + size or (h.get("renew") and not h.get("redraw")):
            return "broken"
        self.o = h["o"]
        if h.get("redraw"):
            self.locked, self.painted, self.renew, self.void = True, None, h.get("renew", False), False
        if h.get("painted"):
            self.painted = self.o
        return "take"

    def on_tinack(self, h):
        ns = [n for n, _ in self.owed]
        if not ns or h["from"] != ns[0] or h["n"] not in ns or ("code" in h) != (h["st"] != "applied"):
            return "broken"
        cut = ns.index(h["n"]) + 1
        got, self.owed = self.owed[:cut], self.owed[cut:]
        if h["st"] != "applied" and any(k in "kp" for _, k in got) and not self.ended:
            if not self.halted:
                self.cause = h["code"]
            self.halted, self.paste = True, False
        return "take"

    def may_send(self, k, blob):
        if self.ended or not self.attached or (self.paste and k in "km"):
            return False
        if k == "r":
            return True
        if k == "k" and blob == b"\x03":
            return self.ever
        return not self.locked and not self.halted

    def sent_in(self, n, k, more):
        self.n = n
        self.owed.append((n, k))
        if k == "p":
            self.paste = more and not self.halted

    def may_renew(self):
        return self.attached and not self.ended and not self.owed

    def sent_size(self, cols, rows):
        if self.dims and self.dims != (cols, rows) and self.locked and self.o > 0:
            self.void = True
        self.dims = (cols, rows)

    def sent_ack(self, o):
        if self.painted is not None and o >= self.painted and self.void:
            self.painted = None
        elif self.painted is not None and o >= self.painted:
            self.painted, self.locked, self.ever = None, False, True
            if self.renew:
                self.halted, self.cause = False, None


class TermScript:
    """Plays a vector: the client's frames and the steps of the daemon go through TermTable, which makes the s2c frames;
    every frame goes through the TermClient of its gen. `steps` (modelInput) replays the same against Go and Kotlin."""

    def __init__(self, *conns):
        self.frames, self.steps, self.trace, self.took, self.client, self.held = [], [], [], [], [], []
        self.tables, self.clients, self.hold = {}, {}, False
        for c in conns or ("A",):
            self.tables[c] = TermTable(lambda *a, c=c: self.emit(c, *a))

    def emit(self, conn, name, h, blob=None):
        f = fr("s2c", name, h, blob, conn=conn)
        if self.hold:
            return self.held.append(f)
        self.frames.append(f)
        c = self.clients.get((conn, h.get("gen")))
        self.client.append(None if c is None else {
            "on": c.on_state(h) if name == "TSTATE" else c.on_out(h, len(blob)) if name == "TOUT" else c.on_tinack(h),
            "phase": c.phase})

    def step(self, conn, gen, s):
        if conn != "A":
            s["conn"] = conn
        self.steps.append(s)
        g = self.tables[conn].gens.get(gen)
        self.trace.append([g.p, g.stop] if g and not g.ended else None)

    def c(self, name, h, blob=None, conn="A", note=None):
        """A client frame; `sends` = a client that has processed everything above would send it."""
        t = self.tables[conn]
        idx = len(self.frames)
        self.frames.append(fr("c2s", name, h, blob, note=note, conn=conn))
        gen = h.get("gen") if name != "ACK" else next(iter(h["acks"][FEAT_TERM_PTY].values()))["gen"]
        cl = self.clients.get((conn, gen))
        sends = True
        if name == "SUB":
            sends = gen > t.max
            for g in t.gens.values():
                if g.sid == h["sid"] and (conn, g.gen) in self.clients:
                    self.clients[(conn, g.gen)].ended = True
            cl = self.clients[(conn, gen)] = TermClient()
            cl.sent_size(h["cols"], h["rows"])
        elif name == "UNSUB":
            sends, cl.ended = not cl.ended, True
        elif name == "ACK":
            o = next(iter(h["acks"][FEAT_TERM_PTY].values()))["o"]
            sends = not cl.ended and o <= cl.o
            if sends:
                cl.sent_ack(o)
        elif name == "TSIZE":
            sends = cl.may_renew() if h.get("renew") else not cl.ended
            cl.sent_size(h["cols"], h["rows"])
        elif name == "TIN":
            sends = cl.may_send(h["k"], blob) and h["n"] == cl.n + 1
            cl.sent_in(h["n"], h["k"], h.get("more", False))
        self.client.append({"sends": sends, "phase": cl.phase})
        try:
            t.frame(name, h, blob)
        except ProtoError as e:
            self.emit(conn, "BYE", {"code": e.code, "msg": str(e).split(": ", 1)[1]})
        self.step(conn, gen, {"frame": idx})

    def do(self, op, gen, conn="A", **a):
        g = self.tables[conn].gens[gen]
        s = {"do": op, "gen": gen}
        if op == "attach":
            g.attach()
        elif op == "out":
            blob = a.pop("blob")
            hold = a.pop("hold", False)
            s.update(blobHex=blob.hex(), **a)
            self.hold = hold
            g.out(blob, **a)
            self.hold = False
            if hold:
                s["hold"] = True
        elif op == "rebind":
            g.rebind()
        elif op == "begin":
            s.update(a)
            s["code"] = g.begin(a["ns"], a.get("found"))
        elif op == "done":
            s.update(a)
            g.done(a["ns"], a["st"], a.get("code"))
        elif op == "take":
            self.took.append(g.take())
        elif op == "end":
            s.update(a)
            g.end(a["state"], a["reason"])
        self.step(conn, gen, s)

    def release(self):
        """The writer sends TSTATE and TINACK before TOUT: a held TOUT reaches the wire only here."""
        held, self.held = self.held, []
        for f in held:
            self.emit(f["conn"], f["type"], f["header"], f["blob"])
        self.steps.append({"do": "release"})
        self.trace.append(None)

    # --- shorthands ---
    def sub(self, gen, sid=None, cols=120, rows=40, conn="A", **kw):
        self.c("SUB", {"st": FEAT_TERM_PTY, "sid": sid or SID, "gen": gen, "cols": cols, "rows": rows,
                       "marker": DEV_P + "_" + re.sub("[^A-Za-z0-9._-]", "_", sid or SID), **kw}, conn=conn)

    def ack(self, gen, o=None, sid=None, conn="A", note=None):
        o = self.tables[conn].gens[gen].sent if o is None else o
        self.c("ACK", {"acks": {FEAT_TERM_PTY: {sid or SID: {"gen": gen, "o": o}}}}, conn=conn, note=note)

    def tin(self, gen, n, k, blob, sid=None, conn="A", note=None, at=0, **kw):
        self.c("TIN", {"sid": sid or SID, "gen": gen, "n": n, "k": k, "exp": NOW + at + TERM_EXP_MS, **kw}, blob, conn=conn, note=note)

    def size(self, gen, cols=120, rows=40, note=None, **kw):
        self.c("TSIZE", {"sid": SID, "gen": gen, "cols": cols, "rows": rows, **kw}, note=note)

    def write(self, gen, ns, st="applied", code=None, conn="A"):
        """Checked and written: what the pane check and the write itself found."""
        self.do("begin", gen, conn, ns=ns)
        self.do("done", gen, conn, ns=ns, st=st, **({"code": code} if code else {}))

    def refuse(self, gen, ns, found=None, conn="A"):
        self.do("begin", gen, conn, ns=ns, **({"found": found} if found else {}))

    def image(self, gen, text=b"\x1b[H\x1b[2J$ ", ack=True, sid=None, conn="A"):
        self.do("out", gen, conn, blob=text, start=True, end=True)
        if ack:
            self.ack(gen, sid=sid, conn=conn)

    def open(self, gen, sid=None, conn="A", **kw):
        """SUB, attached, the first image and its ACK: the gen takes keys."""
        self.sub(gen, sid, conn=conn, **kw)
        self.do("attach", gen, conn)
        self.image(gen, sid=sid, conn=conn)

    def renew(self, gen):
        self.size(gen, renew=True)
        self.do("take", gen)
        self.image(gen)

    def doc(self, vid, title, description, expect=None, model=None, **kw):
        e = {"trace": self.trace, "client": self.client}
        if self.took:
            e["took"] = self.took
        return dict(id=vid, spec="B7 12 §2", title=title, description=description, frames=self.frames,
                    expect={**e, **(expect or {})}, modelInput={**(model or {}), "steps": self.steps}, **kw)


_NUM = r"[0-9]{1,%d}"
TERM_REPLIES = [re.compile(x.encode(), re.S) for x in (
    r"\x1b\[\?" + _NUM % 3 + r"(;" + _NUM % 3 + r"){0,15}c",                    # DA
    r"\x1b\[>" + _NUM % 5 + ";" + _NUM % 5 + ";" + _NUM % 5 + "c",              # DA2
    r"\x1b\[" + _NUM % 3 + ";" + _NUM % 3 + "R",                                # CPR
    r"\x1bP>\|[\x20-\x7e]{1,64}\x1b\\",                                         # XTVERSION
    r"\x1b\](4;([0-9]|[1-9][0-9]|1[0-9][0-9]|2[0-4][0-9]|25[0-5])|1[012]);rgb:[0-9a-fA-F]{1,4}(/[0-9a-fA-F]{1,4}){2}(\x07|\x1b\\)",
)]
TERM_MOUSE = re.compile(rb"(\x1b\[<[0-9]+;[0-9]+;[0-9]+[Mm])+")
TERM_KEY = re.compile(rb"\x1b\[[0-?]*[ -/]*[@-~]|\x1bO[@-~]|\x1b(?![\[O])(?=\x1b|\Z)|(\x1b(?![\[O]))?([\x00-\x1a\x1c-\x7f]|"
                      rb"[\xc2-\xdf][\x80-\xbf]|[\xe0-\xef][\x80-\xbf]{2}|[\xf0-\xf4][\x80-\xbf]{3})")


def term_whole(k, blob):
    """Whether a TIN of kind `k` may carry these bytes: whole keys (k), whole SGR mouse events (m), exactly one reply of
    a known shape (r), anything (p: a piece may end inside a character)."""
    if k == "p":
        return True
    if k == "m":
        return TERM_MOUSE.fullmatch(blob) is not None
    if k == "r":
        return any(r.fullmatch(blob) for r in TERM_REPLIES)
    pos = 0
    while pos < len(blob):
        m = TERM_KEY.match(blob, pos)
        if m is None or TERM_MOUSE.match(blob, pos):
            return False
        try:
            m.group().decode("utf-8")
        except UnicodeDecodeError:
            return False
        pos = m.end()
    return True


# rpc exec deny-scan (spec 6.2). A safety net against client bugs, NOT an auth boundary. ASCII-only tokenizer, no
# regex lookbehind (Go RE2 has none): Go and Kotlin port this function, not a regex.
RPC_TAGS = {
    "reconcile", "git.status", "health", "redraw", "probe.has-session", "probe.transcript", "remote.scroll",
    "logship", "flags",
    # feature rpc.cmd (batch B7)
    "manifest.read", "close.state", "closed.list", "sess.list", "pane.probe", "dir.list", "cmds.list", "history.list",
    "accounts.list", "omc.status", "claudemd.read", "fav.write", "fav.move", "claudemd.save",
}
RPC_TMUX_VERBS = {
    "list-sessions", "list-panes", "list-clients", "list-windows", "has-session", "display-message",
    "show-environment", "capture-pane", "refresh-client", "send-keys", "copy-mode",
}
RPC_FORBIDDEN_TEXT = [
    "kill-server", "start-server", "new-session", "kill-session", "respawn-pane", "respawn-window",
    "rename-session", "resize-window", "window-size", "source-file", "run-shell", "if-shell",
    "new-window", "split-window", "systemd-run", "systemctl", "daemon-reload", "set-option", "set-window-option",
    # revision 2
    "#(", "copy-pipe", "pipe-pane", "respawn", "tmux-sockheal", "drift.sh", "restore.sh", "/tmux-", "TMUX_TMPDIR",
    "pkill", "killall", "kill -", ".credentials", "loginctl",
]
FORBIDDEN_CMD_WORDS = {"eval", "source", ".", "kill", "pkill", "killall", "loginctl"}
SHELLS = {"sh", "bash", "dash", "zsh", "ksh"}
KEYWORDS_CMD = {"if", "then", "else", "elif", "do", "while", "until", "!", "{", "}", "time", "fi", "done", "esac"}
KEYWORDS_NONCMD = {"case", "for", "select"}
SCROLL_KEYS = {"page-up", "page-down", "halfpage-up", "halfpage-down", "scroll-up", "scroll-down", "cancel"}
ASSIGN = re.compile(r"[A-Za-z_][A-Za-z0-9_]*=")
REDIR = re.compile(r"[0-9]*(?:>>|<>|>&|<&|>|<)")
# KK-01: a redirection operator at the start of a word's unquoted lead, at command position (`done <"$F"`).
REDIR_OP = re.compile(r"[0-9]*(?:<<<|<<-|<<|>>|<>|>&|<&|>\||>|<)")
FLAG_CLUSTER = re.compile(r"-[A-Za-z]+")


class Denied(Exception):
    pass


def sh_tokens(s):
    """ASCII shell-ish tokenizer. Yields ("w", text, [(quote, content), ...], lead) and ("op", op).
    Blanks: space and tab only. Operators: newline ; & | ( ) ` and `$(`. Quotes and backslashes are resolved.
    lead = the word's plain prefix before its first quote or backslash (KK-01: only an unquoted `>` redirects)."""
    out, i, n = [], 0, len(s)
    cur, parts, inword, lead = [], [], False, None

    def end():
        nonlocal cur, parts, inword, lead
        if inword:
            text = "".join(cur)
            out.append(("w", text, parts, text if lead is None else lead))
        cur, parts, inword, lead = [], [], False, None

    def plain_end():
        nonlocal lead
        if lead is None:
            lead = "".join(cur)

    while i < n:
        c = s[i]
        if c in " \t":
            end(); i += 1
        elif c == "$" and i + 1 < n and s[i + 1] == "(":
            end(); out.append(("op", "$(")); i += 2
        elif c in "\n;&|()`":
            end(); out.append(("op", c)); i += 1
        elif c == "'":
            plain_end()
            j = s.find("'", i + 1)
            j = n if j < 0 else j
            content = s[i + 1:j]
            cur.append(content); parts.append(("'", content)); inword = True; i = j + 1
        elif c == '"':
            plain_end()
            j, buf = i + 1, []
            while j < n and s[j] != '"':
                if s[j] == "\\" and j + 1 < n and s[j + 1] in '"\\$`':
                    buf.append(s[j + 1]); j += 2
                else:
                    buf.append(s[j]); j += 1
            content = "".join(buf)
            cur.append(content); parts.append(('"', content)); inword = True; i = j + 1
        elif c == "\\":
            plain_end()
            if i + 1 < n and s[i + 1] == "\n":
                i += 2
            else:
                cur.append(s[i + 1:i + 2]); inword = True; i += 2
        else:
            cur.append(c); inword = True; i += 1
    end()
    return out


def _tmux_check(words, tag):
    """words = the words after a `tmux` word up to the next shell operator."""
    words = list(words)
    i = 0
    while i < len(words) and words[i].startswith("-"):
        if words[i] not in ("-u", "-N"):
            raise Denied("tmux-flag:" + words[i])
        i += 1
    while True:
        if i >= len(words) or words[i] in ("", ";"):
            raise Denied("tmux-verb:" + (words[i] if i < len(words) else ""))
        verb, i, sep = words[i], i + 1, False
        if verb.endswith(";"):
            verb, sep = verb[:-1], True
        if verb not in RPC_TMUX_VERBS:
            raise Denied("tmux-verb:" + verb)
        args = []
        while not sep and i < len(words):
            w = words[i]
            i += 1
            if w.endswith(";"):
                sep = True
                w = w[:-1]
                if not w:
                    break
            args.append(w)
        clean, k = [], 0
        while k < len(args):  # drop redirections: `2>/dev/null`, `> f`
            m = REDIR.match(args[k])
            if m:
                k += 2 if m.end() == len(args[k]) else 1
                continue
            clean.append(args[k]); k += 1
        for a in clean:
            if FLAG_CLUSTER.fullmatch(a) and ("A" in a or "g" in a):
                raise Denied("tmux-flag:" + ("-A" if "A" in a else "-g"))
        if verb == "send-keys":
            if tag != "remote.scroll" or len(clean) != 4 or clean[0] != "-t" or clean[2] != "-X" or clean[3] not in SCROLL_KEYS:
                raise Denied("tmux-args:send-keys")
        if verb == "refresh-client":
            k = 0
            while k < len(clean):
                if clean[k] == "-t" and k + 1 < len(clean):
                    k += 2
                elif clean[k] == "-S":
                    k += 1
                else:
                    raise Denied("tmux-args:refresh-client")
        if not sep:
            return


def _scan(cmd, tag, full, depth):
    if depth > 4:
        raise Denied("depth")
    toks = sh_tokens(cmd)
    cmd_pos = True
    target = False  # KK-01: the next word is the target of a bare redirection operator
    simple = []  # words of the current simple command
    idx = 0
    while idx <= len(toks):
        tok = toks[idx] if idx < len(toks) else ("op", "\n")
        idx += 1
        if tok[0] == "op":
            if simple:
                _check_simple(simple, tag, full, depth)
            simple = []
            cmd_pos = tok[1] != ")"
            target = False
            continue
        text, parts, lead = tok[1], tok[2], tok[3]
        if target:
            simple.append((text, parts, False))
            target = False
            continue
        m = REDIR_OP.match(lead) if cmd_pos else None
        if m:  # a redirection and its target never take the command position (`done <"$F"`, `} >"$F"`)
            simple.append((text, parts, False))
            target = not parts and m.end() == len(text)  # `>''` names its (empty) target itself
            continue
        simple.append((text, parts, cmd_pos))
        if cmd_pos:
            if ASSIGN.match(text) or text in KEYWORDS_CMD:
                continue
            cmd_pos = False
            if text in KEYWORDS_NONCMD:
                continue
    return None


def _check_simple(simple, tag, full, depth):
    words = [w[0] for w in simple]
    for k, (text, parts, at_cmd) in enumerate(simple):
        base = text.rsplit("/", 1)[-1]
        if full and at_cmd and not ASSIGN.match(text) and text not in KEYWORDS_CMD and text not in KEYWORDS_NONCMD:
            if "$" in text or "`" in text:
                raise Denied("cmdvar")
            if base in FORBIDDEN_CMD_WORDS:
                raise Denied("cmd:" + base)
        if base == "tmux":
            _tmux_check(words[k + 1:], tag)
        if base in SHELLS:
            for j in range(k + 1, len(simple) - 1):
                if FLAG_CLUSTER.fullmatch(words[j]) and "c" in words[j]:
                    _scan(words[j + 1], tag, True, depth + 1)
                    break
        for _q, content in parts:
            _scan(content, tag, False, depth + 1)


def deny_scan(tag, cmd):
    """None = allowed; otherwise the rule that refused it."""
    if tag not in RPC_TAGS:
        return "tag:" + tag
    for word in RPC_FORBIDDEN_TEXT:
        if word in cmd:
            return "text:" + word
    try:
        _scan(cmd, tag, True, 0)
    except Denied as e:
        return str(e)
    return None


# --------------------------------------------------------------------------------------------------
# Feature rpc.cmd (batch B7): more tags for `rpc exec`. Each tag has a stdin and a stdout limit; the four writes are
# compared with an exact template and carry `exp`, the daemon's clock after which they may not begin or go on.
# --------------------------------------------------------------------------------------------------
FEAT_RPC_CMD = "rpc.cmd"  # offered only together with rpc.exec; without it neither a new tag nor logship is sent
CMD_SERVER_FEATS = ["ev", "sess", "tx", FEAT_IN_ONCE, FEAT_TERM_PTY, "rpc.exec", FEAT_RPC_CMD, "gzip"]  # daemon order
RPC_EXP_AHEAD_MS = 20000

# A hole of a template is {{NAME}}; every other byte must be the same. A hole that stands twice holds the same text twice.
#   Q1 Q2  one single-quoted string, not empty, a quote inside only as '\'' ; no NUL, CR, LF
#   P      Q, or ~/ outside the quotes and Q right behind it; the last part of the path, read without the quotes, is
#          CLAUDE.md. A quoted ~/ is not the home directory, so it is refused.
#   H1     64 lower-case hex digits; H0 the same or -
#   L      a log file: an install id [A-Za-z0-9._-]{1,64}, not . or .., and .log
RPC_TEMPLATES = {
    "fav.write": [
        # add
        r'''N={{Q1}}
      D="$HOME/.claude-remote"; mkdir -p "$D" 2>/dev/null; F="$D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "$F" ] || [ -L "$F" ]; then [ -f "$F" ] && [ ! -L "$F" ] && [ -r "$F" ] || exit 1; fi
        T=$(mktemp "$D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "$F" ]; then tr -d '\r' < "$F" | LC_ALL=C grep -aqxF -- "$N"; G=$?; else G=1; fi; [ "$G" -le 1 ] || exit 1
if [ "$G" = 1 ]; then { [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length'; printf '%s\n' "$N"; } | tail -n 500 > "$T" && mv -f "$T" "$F" || exit 1; fi
        ); S=$?; rm -f "$T"; [ "$S" = 0 ] || exit "$S"
        echo __CR_FAV_BEGIN__
        [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length { print "FAV " $0 }'
        exit 0
      ) 9<>"$D/favorites.lock"; R=$?; echo; echo "__CR_FAV__ rc=$R"''',
        # remove
        r'''N={{Q1}}
      D="$HOME/.claude-remote"; mkdir -p "$D" 2>/dev/null; F="$D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "$F" ] || [ -L "$F" ]; then [ -f "$F" ] && [ ! -L "$F" ] && [ -r "$F" ] || exit 1; fi
        T=$(mktemp "$D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "$F" ]; then tr -d '\r' < "$F" | LC_ALL=C grep -aqxF -- "$N"; G=$?; else G=1; fi; [ "$G" -le 1 ] || exit 1
if [ "$G" = 0 ]; then tr -d '\r' < "$F" | LC_ALL=C grep -avxF -- "$N" | awk 'length' | tail -n 500 > "$T" && mv -f "$T" "$F" || exit 1; fi
        ); S=$?; rm -f "$T"; [ "$S" = 0 ] || exit "$S"
        echo __CR_FAV_BEGIN__
        [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length { print "FAV " $0 }'
        exit 0
      ) 9<>"$D/favorites.lock"; R=$?; echo; echo "__CR_FAV__ rc=$R"''',
    ],
    "fav.move": [
        r'''O={{Q1}}; N={{Q2}}
      D="$HOME/.claude-remote"; mkdir -p "$D" 2>/dev/null; F="$D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "$F" ] || [ -L "$F" ]; then [ -f "$F" ] && [ ! -L "$F" ] && [ -r "$F" ] || exit 1; fi
        T=$(mktemp "$D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "$F" ]; then tr -d '\r' < "$F" | LC_ALL=C grep -aqxF -- "$O"; G=$?; else G=1; fi; [ "$G" -le 1 ] || exit 1
if [ "$G" = 0 ]; then { tr -d '\r' < "$F" | LC_ALL=C grep -avxF -e "$O" -e "$N"; printf '%s\n' "$N"; } | awk 'length' | tail -n 500 > "$T" && mv -f "$T" "$F" || exit 1; fi
        ); S=$?; rm -f "$T"; [ "$S" = 0 ] || exit "$S"
        echo __CR_FAV_BEGIN__
        [ -e "$F" ] && tr -d '\r' < "$F" | awk 'length { print "FAV " $0 }'
        exit 0
      ) 9<>"$D/favorites.lock"; R=$?; echo; echo "__CR_FAV__ rc=$R"''',
    ],
    "claudemd.save": [
        r'''h() { sha256sum < "$1" | cut -d' ' -f1; }; f=$(readlink -f -- {{P}}) || exit 1; [ ! -e "$f" ] || [ -f "$f" ] || exit 1; t=$(mktemp "$f.XXXXXX") || exit 1; trap 'rm -f -- "$t"' EXIT; if [ -e "$f" ]; then cp -p -- "$f" "$t"; else chmod =rw "$t"; fi || exit 1; cat > "$t" && [ "$(h "$t")" = {{H1}} ] || exit 1; c=-; [ ! -e "$f" ] || c=$(h "$f"); [ "$c" != {{H1}} ] || exit 0; [ "$c" = {{H0}} ] || exit 9; mv -f -- "$t" "$f"''',
    ],
    "logship": [
        r'''D="$HOME/.claude-remote/logs"; mkdir -p "$D"; F="$D/{{L}}"; if [ -f "$F" ] && [ "$(wc -c < "$F")" -gt 41943040 ]; then tail -c 37748736 "$F" | tail -n +2 > "$F.tmp" && mv "$F.tmp" "$F"; fi; cat >> "$F"''',
    ],
}
RPC_WRITES = sorted(RPC_TEMPLATES)
RPC_OLD_TAGS = ["reconcile", "git.status", "health", "redraw", "probe.has-session", "probe.transcript", "remote.scroll", "flags"]


def _tag_rule(tag):
    if tag in RPC_OLD_TAGS:
        return {"stdin": 256 << 10, "stdout": 8 << 20, "template": False, "exp": False, "feature": False}
    return {"stdin": {"claudemd.save": 32 << 10, "logship": 16 << 10}.get(tag, 0), "stdout": 128 << 10,
            "template": tag in RPC_TEMPLATES, "exp": tag in RPC_TEMPLATES, "feature": True}


TAG_RULES = {t: _tag_rule(t) for t in sorted(RPC_TAGS)}
HOLE = re.compile(r"\{\{([A-Z][0-9]?)\}\}")
HOLE_SQ = re.compile(r"'[^'\x00\r\n]*'(?:\\''[^'\x00\r\n]*')*")
HOLE_HEX = re.compile(r"[0-9a-f]{64}")
HOLE_LOG = re.compile(r"[A-Za-z0-9._-]{1,64}\.log")


def sq_text(q):
    """The text of one single-quoted string of HOLE_SQ."""
    return q[1:-1].replace("'\\''", "'")


def hole_end(name, s, i):
    """End of the hole `name` that begins at s[i], or -1."""
    if name[0] in "QP":
        home = name == "P" and s.startswith("~/", i)
        m = HOLE_SQ.match(s, i + 2 if home else i)
        if not m or name[0] == "Q" and m.group() == "''":
            return -1
        if name == "P":
            path = sq_text(m.group())
            if path.rsplit("/", 1)[-1] != "CLAUDE.md" or (not home and path.startswith("~/")):
                return -1
        return m.end()
    if name == "H0" and s.startswith("-", i):
        return i + 1
    m = (HOLE_LOG if name == "L" else HOLE_HEX).match(s, i)
    return -1 if not m or m.group() in ("..log", "...log") else m.end()


def template_match(tpl, cmd):
    parts, i, seen = HOLE.split(tpl), 0, {}
    for k, part in enumerate(parts):  # literal, hole, literal, hole, ..., literal
        if k % 2 == 0:
            if not cmd.startswith(part, i):
                return False
            i += len(part)
            continue
        j = hole_end(part, cmd, i)
        if j < 0 or seen.setdefault(part, cmd[i:j]) != cmd[i:j]:
            return False
        i = j
    return i == len(cmd)


def template_render(tpl, **holes):
    return HOLE.sub(lambda m: holes[m.group(1)], tpl)


def rpc_check(tag, cmd, stdin_len, exp, now, feats):
    """The rule that refuses an RPC (E_DENIED), or None. Runs behind `m`, `size` and `nul`; nothing was started."""
    rule = TAG_RULES.get(tag)
    if rule is not None and rule["feature"] and FEAT_RPC_CMD not in feats:
        return "tag:" + tag
    denied = deny_scan(tag, cmd)
    if denied is not None:
        return denied
    if stdin_len > rule["stdin"]:
        return "stdin"
    if rule["template"] and not any(template_match(t, cmd) for t in RPC_TEMPLATES[tag]):
        return "template"
    if rule["exp"] and (exp is None or exp > now + RPC_EXP_AHEAD_MS):
        return "exp"
    return None


def rpc_admit(tag, ms, exp, now):
    """Under the lock that admits the RPC: E_EXPIRED (nothing was started), or the ms it may take from now on. The end is
    fixed here, not when the process starts."""
    if not TAG_RULES[tag]["exp"]:
        return ms
    return "E_EXPIRED" if exp <= now else min(ms, exp - now)


def size_owner(events):
    """Window-size owner per session (spec 5.3). Ownership moves only on SUB{active:true}, or on IN from a device that
    holds a term subscription for that sid; a TSTATE goes to EVERY subscriber whenever owner or geometry changes."""
    owner, size, subs, out = {}, {}, {}, []

    def bcast(sid):
        return [{"to": d, "tstate": {"sid": sid, "state": "attached", "cols": size[sid][0], "rows": size[sid][1],
                                     "owner": owner.get(sid)}} for d in sorted(subs.get(sid, set()))]

    for ev in events:
        sid, dev, kind = ev["sid"], ev["dev"], ev["kind"]
        if kind == "sub":
            subs.setdefault(sid, set()).add(dev)
            changed = False
            if ev.get("active"):
                changed = owner.get(sid) != dev or size.get(sid) != (ev["cols"], ev["rows"])
                owner[sid], size[sid] = dev, (ev["cols"], ev["rows"])
            out.append({"event": ev, "owner": owner.get(sid), "tstate": bcast(sid) if changed else [
                {"to": dev, "tstate": {"sid": sid, "state": "attached", "cols": size[sid][0], "rows": size[sid][1],
                                       "owner": owner.get(sid)}}]})
        elif kind == "in":
            moved = dev in subs.get(sid, set()) and owner.get(sid) != dev
            if moved:
                owner[sid] = dev
            out.append({"event": ev, "owner": owner.get(sid), "ownerMoved": moved, "tstate": bcast(sid) if moved else []})
        elif kind == "tsize":
            applied = owner.get(sid) == dev
            if applied:
                size[sid] = (ev["cols"], ev["rows"])
            out.append({"event": ev, "applied": applied, **({"tstate": bcast(sid)} if applied else {"err": "E_NOT_ACTIVE"})})
    return out


# --------------------------------------------------------------------------------------------------
# Real command shapes of the tagged sites (B2, f58cdb1), for the allow table. B2's test renders the builders instead.
# KK-01: the redraw shape (`done <"$CR_F"`) was refused as cmdvar before the redirection fix.
# --------------------------------------------------------------------------------------------------
RECONCILE_CMD = r"""set +e
D="$HOME/.claude-remote"; mkdir -p "$D"; LOCK="$D/sessions.lock"; touch "$LOCK"
( flock -s 9
cat "$D/forgotten" 2>/dev/null
find "$D/forgotten.d" -maxdepth 1 -type f -mtime -14 -printf '%f\n' 2>/dev/null
echo ---
cat "$D/sessions.json" 2>/dev/null || :
echo
) 9<>"$LOCK"; echo "__END_snap__ rc=$?"
tmux -u list-sessions -F '#{session_name}' 2>/dev/null; echo "__END_tmux__ rc=$?"
NAMES=$(printf '%s\n' 'claude-server-a' 'claude-server-b')
PANES=$(tmux -u list-panes -a -F '#{session_name} #{pane_pid}' 2>/dev/null); R=$?
printf '%s\n' "$PANES" | while IFS= read -r l; do n="${l% *}"; printf '%s\n' "$NAMES" | grep -qxF -- "$n" && printf '%s\n' "$l"; done
echo "__END_panes__ rc=$R"
PS=$(ps -eo pid=,ppid=,comm= 2>/dev/null); R=$?; printf '%s\n' "$PS"; echo "__END_ps__ rc=$R"
dis() { f="$1"; if [ -r "$f" ]; then if grep -Eq '"disableAllHooks"[[:space:]]*:[[:space:]]*true' "$f" 2>/dev/null; then echo 1; else echo 0; fi; elif [ -e "$f" ]; then echo -; else echo 0; fi; }
if [ -e "$D/hookev.off" ]; then OFF=1; else OFF=0; fi
for p in $(printf '%s\n' "$PS" | awk '$3=="claude" || $3 ~ /^[0-9]+(\.[0-9]+)+$/ {print $1}'); do
E=$(readlink /proc/$p/exe 2>/dev/null); echo "EXE $p ${E:--}"
CFG=$(tr '\0' '\n' < /proc/$p/environ 2>/dev/null | sed -n 's|^CLAUDE_CONFIG_DIR=||p' | head -1); C="${CFG:-$HOME/.claude}"
if [ -r "$C/settings.json" ]; then if grep -q 'claude-remote-ev v' "$C/settings.json" 2>/dev/null; then M=1; else M=0; fi; elif [ -e "$C/settings.json" ]; then M=-; else M=0; fi
D1=$(dis "$C/settings.json"); D2=$(dis "$C/settings.local.json")
if [ "$D1" = 1 ] || [ "$D2" = 1 ]; then X=1; elif [ "$D1" = - ] || [ "$D2" = - ]; then X=-; else X=0; fi
echo "CAPF $p $M $X $OFF"
f="$C/sessions/$p.json"
if [ -f "$f" ]; then v=$(jq -r '.sessionId // empty' "$f" 2>/dev/null); ok=-; [ -n "$v" ] && { ls "$HOME"/.claude/projects/*/"$v".jsonl >/dev/null 2>&1 || ls "$C"/projects/*/"$v".jsonl >/dev/null 2>&1; } && ok=$v; echo "SID $p $ok"; fi
done; true; echo "__END_claude__ rc=$?"
ONOW=$(date +%s); for f in "$D"/opened.d/*; do [ -f "$f" ] || continue; OM=$(stat -c %Y "$f" 2>/dev/null || echo 0); [ $(( ONOW - OM )) -lt 86400 ] || continue; printf 'OPENED %s %s ' "$OM" "$(printf '%s' "${f##*/}" | base64 -w0)"; head -c 2048 "$f" 2>/dev/null | tr '\n\r\t' '   '; echo; done; echo "__END_opened__ rc=0"
R=0; FV="$D/favorites"; if [ -e "$FV" ] || [ -L "$FV" ]; then if [ -f "$FV" ] && [ ! -L "$FV" ]; then awk '{ gsub(/\r/, ""); print "FAV " $0 }' "$FV" || R=$?; else R=1; fi; fi; echo "__END_fav__ rc=$R""" + '"'
GIT_STATUS_CMD = """F='~/claude-remote'
E="${F/#~/$HOME}"
case "$E" in /*) ;; *) E="$HOME/$E";; esac
cd "$E" 2>/dev/null || exit 0
git rev-parse --abbrev-ref HEAD 2>/dev/null
git status --porcelain 2>/dev/null | head -1
git rev-list --left-right --count @{u}...HEAD 2>/dev/null"""
PROBE_TRANSCRIPT_CMD = """F='~/claude-remote'
E="${F/#~/$HOME}"
case "$E" in /*) ;; *) E="$HOME/$E";; esac
# UUID is globally unique — a transcript matching it anywhere means
# it exists, immune to the lossy cwd->dir encoding. Fall back to the
# corrected encoding (every non-alphanumeric -> '-') for a not-yet-
# globbable path.
ENC=$(echo "$E" | sed 's|[^a-zA-Z0-9]|-|g')
if ls "$HOME/.claude/projects/"*/"0f8e2c1a-1111-4222-8333-944455556666.jsonl" >/dev/null 2>&1 || [ -f "$HOME/.claude/projects/$ENC/0f8e2c1a-1111-4222-8333-944455556666.jsonl" ]; then echo YES; else echo NO; fi"""
TMUX_OUT_FILE = "CR_F=$(mktemp) || exit 1; trap 'rm -f \"${CR_F:?}\"' EXIT; trap 'exit 1' HUP PIPE TERM;"
NO_SESSION_RE = "can't find session|no server running|error connecting to .*\\(No such file or directory\\)"


def bounded_tmux(args, env=""):
    return f"if command -v timeout >/dev/null 2>&1; then {env}timeout 3 tmux {args}; else {env}tmux {args}; fi"


HAS_SESSION_CMD = (TMUX_OUT_FILE + " " + bounded_tmux("has-session -t '=claude-server-cashy' </dev/null >/dev/null 2>\"$CR_F\"",
                                                      env="LC_ALL=C ")
                   + "; CR_R=$?; if [ $CR_R -eq 0 ]; then echo YES; elif [ $CR_R -eq 1 ] && grep -qE \"" + NO_SESSION_RE
                   + "\" \"$CR_F\"; then echo NO; fi")
REFRESH_CMD = (TMUX_OUT_FILE + " " + bounded_tmux("list-clients -t '=claude-server-cashy' -F '#{client_name}' </dev/null >\"$CR_F\" 2>/dev/null")
               + "; while IFS= read -r c; do " + bounded_tmux("refresh-client -t \"$c\" </dev/null >/dev/null 2>&1")
               + " && echo OK; done <\"$CR_F\"")
ALLOW_TABLE = [
    ("reconcile", RECONCILE_CMD, "ManifestCommands.kt:640-668 RECONCILE_ALL (@@TD@@=14, @@OPENED_S@@=86400, two names)"),
    ("git.status", GIT_STATUS_CMD, "GitStatusService.kt:81-89"),
    ("probe.transcript", PROBE_TRANSCRIPT_CMD, "TmuxProbes.kt:328-342"),
    ("probe.has-session", HAS_SESSION_CMD, "TmuxProbes.kt:300-304 hasSessionCmd"),
    ("redraw", REFRESH_CMD, "TmuxProbes.kt:311-317 refreshCmd"),
    ("remote.scroll", "tmux copy-mode -e -t '=claude-server-cashy:'; tmux send-keys -t '=claude-server-cashy:' -X page-up",
     "RemoteOpsService.kt:54"),
    ("health", "echo pong", "ServerHealthService.kt:130"),
    ("logship", "D=\"$HOME/.claude-remote/logs\"; mkdir -p \"$D\"; F=\"$D/android-706cbd7b.log\"; if [ -f \"$F\" ] && "
                "[ \"$(wc -c < \"$F\")\" -gt 41943040 ]; then tail -c 37748736 \"$F\" | tail -n +2 > \"$F.tmp\" && "
                "mv \"$F.tmp\" \"$F\"; fi; cat >> \"$F\"", "LogShipper.kt:211-216"),
    ("flags", "echo '===CRB flags==='; CF=\"$HOME/.claude-remote/client-flags.json\"; [ -f \"$CF\" ] && head -c 4096 \"$CF\"; echo",
     "ServerBootstrap.kt:135-136"),
    ("reconcile", "timeout 2 sh -c \"tmux list-sessions -F '#{session_name}|#{session_created}'\"", "vector 17 shape"),
]
# The reads of rpc.cmd as the builders render them (session claude-server-cashy, folder claude-remote); the Kotlin test compares
# each with its builder.
CMD_READS = [
    ("manifest.read", r'''set -u; D="$HOME/.claude-remote"; mkdir -p "$D"; LOCK="$D/sessions.lock"; touch "$LOCK"; ( flock -s 9; cat "$D/forgotten" 2>/dev/null; find "$D/forgotten.d" -maxdepth 1 -type f -mtime -14 -printf '%f\n' 2>/dev/null; echo ---; cat "$D/sessions.json" 2>/dev/null; ) 9<>"$LOCK"''',
     "ManifestCommands.serverSnapshot"),
    ("close.state", r'''set -u; D="$HOME/.claude-remote"; mkdir -p "$D"; LOCK="$D/sessions.lock"; touch "$LOCK"; N='claude-server-cashy'; ( flock -s 9; T=0; if grep -qxF "$N" "$D/forgotten" 2>/dev/null; then T=1; fi; if [ "$T" = 0 ] && [ -f "$D/forgotten.d/$N" ] && [ -n "$(find "$D/forgotten.d/$N" -maxdepth 0 -mtime -14 2>/dev/null)" ]; then T=1; fi; echo "TOMBSTONED:$T"; echo ---; cat "$D/sessions.json" 2>/dev/null; ) 9<>"$LOCK"''',
     "ManifestCommands.closeState"),
    ("closed.list", r"""F="$HOME/.claude-remote/closed.jsonl"; [ -f "$F" ] && tail -n 50 "$F"; echo; echo __CR_CLOSED_END__""",
     "ManifestCommands.readClosed"),
    ("sess.list", r"""tmux -u list-sessions -F '#{session_name}|#{session_windows}|#{session_attached}|#{session_created}|#{session_activity}' 2>/dev/null""",
     "TmuxManager.listSessionsCommand"),
    ("sess.list", r'''timeout 2 sh -c "tmux -u list-sessions -F '#{session_name}|#{session_windows}|#{session_attached}|#{session_created}|#{session_activity}' 2>/dev/null; echo \"__CR_LISTED__ \$?\"; cat \"\$HOME/.claude-remote/sessions.json\" 2>/dev/null; echo; true"; echo "__CR_LISTING_RC__ $?"''',
     "TmuxManager.freshNameListingCommand"),
    ("pane.probe", r"""tmux has-session -t '=claude-server-cashy' 2>/dev/null && tmux -u display-message -p -t '=claude-server-cashy:' '#{pane_current_path}' 2>/dev/null || echo __NO_SESSION__""",
     "RemoteOpsService.paneCwdCmd"),
    ("pane.probe", r"""P=$(tmux display-message -p -t '=claude-server-cashy:' '#{pane_pid}' 2>/dev/null); F=; if [ -n "$P" ]; then for q in $P $(pgrep -P "$P" 2>/dev/null) $(for c in $(pgrep -P "$P" 2>/dev/null); do pgrep -P "$c" 2>/dev/null; done); do if [ -z "$F" ] && [ "$(cat /proc/$q/comm 2>/dev/null)" = claude ]; then F=$(readlink /proc/$q/cwd 2>/dev/null); [ -d "$F" ] || F=; fi; done; fi; if [ -n "$F" ]; then if [ -d "$HOME"/'claude-remote' ]; then D=ok; else D=missing; fi; printf 'claude|%s|%s\n' "$F" "$D"; fi""",
     "ClaudeConfig.paneFolderProbe"),
    ("pane.probe", r"""export PATH="$HOME/.local/bin:$HOME/.npm-global/bin:$PATH"; cfg() { tr '\0' '\n' < /proc/$1/environ 2>/dev/null | sed -n 's/^CLAUDE_CONFIG_DIR=//p' | head -1; }; isc() { [ "$(cat /proc/$1/comm 2>/dev/null)" = claude ] && seen=1; }; seen=; for p in $(tmux list-panes -t '=claude-server-cashy:' -F '#{pane_pid}' 2>/dev/null); do for pid in $p $(pgrep -P $p 2>/dev/null); do d=$(cfg $pid); [ -n "$d" ] && { echo "$d"; exit 0; }; isc $pid; for g in $(pgrep -P $pid 2>/dev/null); do d=$(cfg $g); [ -n "$d" ] && { echo "$d"; exit 0; }; isc $g; done; done; done; [ -n "$seen" ] && echo __DEFAULT__ || echo __NOCLAUDE__""",
     "AccountService.sessionAccountCmd"),
    ("dir.list", r"""echo '<<<CR-ROOT>>>'; cd -- "$HOME" 2>/dev/null && pwd || exit 0; echo '<<<CR-DIRS>>>'; find "$HOME" -mindepth 1 -maxdepth 3 \( -name 'node_modules' -o -name 'build' -o -name 'dist' -o -name 'out' -o -name 'target' -o -name 'vendor' -o -name 'Pods' -o -name '__pycache__' -o -name 'venv' -o -name '.venv' -o -name '.gradle' -o -name '.cache' -o -name '.npm' -o -name '.m2' -o -name '.cargo' -o -name '.next' -o -name '.idea' -o -name '.terraform' -o -name '.git' \) -prune -o \( -type d -name '.*' -printf '%T@ %p\n' -prune \) -o \( -type d -printf '%T@ %p\n' \) 2>/dev/null | head -3000; echo '<<<CR-PROJ>>>'; find "$HOME" -mindepth 1 -maxdepth 4 \( -name 'node_modules' -o -name 'build' -o -name 'dist' -o -name 'out' -o -name 'target' -o -name 'vendor' -o -name 'Pods' -o -name '__pycache__' -o -name 'venv' -o -name '.venv' -o -name '.gradle' -o -name '.cache' -o -name '.npm' -o -name '.m2' -o -name '.cargo' -o -name '.next' -o -name '.idea' -o -name '.terraform' \) -prune -o \( -name '.git' -o -name '.claude' \) -prune -printf '%h\n' -o \( -type d -name '.*' -prune \) 2>/dev/null | head -500""",
     "RemoteDirScan.command"),
    ("dir.list", r"""echo '<<<CR-ROOT>>>'; cd "$HOME" 2>/dev/null && pwd || exit 0; echo '<<<CR-DIRS>>>'; ls -1d "$HOME"/*/ 2>/dev/null | head -3000""",
     "RemoteDirScan.fallbackCommand"),
    ("cmds.list", r"""if [ -f ~/.claude/cache/changelog.md ]; then
    grep -oP '`/[a-z][-a-z]*`' ~/.claude/cache/changelog.md 2>/dev/null | sort -u | sed 's/`//g' | while read c; do
        printf '%s\t\tCommands\n' "$c"
    done
fi
for dir in ~/.claude/commands; do
    [ -d "$dir" ] || continue
    find "$dir" -maxdepth 2 -name '*.md' 2>/dev/null | while read f; do
        name=$(basename "$f" .md)
        printf '/%s\t\tUser\n' "$name"
    done
done
if [ -d ~/.claude/plugins/cache ]; then
    find ~/.claude/plugins/cache -maxdepth 6 -name SKILL.md 2>/dev/null | while read f; do
        name=$(awk '/^name:/ {sub(/^name:[ ]*/, ""); print; exit}' "$f" 2>/dev/null)
        desc=$(awk '/^description:/ {sub(/^description:[ ]*/, ""); print; exit}' "$f" 2>/dev/null)
        [ -n "$name" ] && printf '/%s\t%s\tPlugin Skills\n' "$name" "$desc"
    done
fi""",
     "CommandFetcher.SCAN_SCRIPT"),
    ("history.list", r"""D="$HOME/.claude/projects"; [ -d "$D" ] || { echo __CR_HISTORY_END__; exit 0; }; k() { [ $1 -lt 126 ] || [ $1 = 141 ] || echo x >&3; }; { K=$( { ALL=$({ find "$D" -mindepth 2 -maxdepth 2 -type f -name '*.jsonl' 2>/dev/null; k $?; } | grep -E '/[0-9a-fA-F-]{36}\.jsonl$') || k $?; [ -n "$ALL" ] || find "$D" -mindepth 2 -maxdepth 2 >/dev/null 2>&1 || k 126; TOTAL=$(printf '%s\n' "$ALL" | grep -c .) || k $?; printf 'TOTAL:%s\n' "$TOTAL"; FILES=$({ find "$D" -mindepth 2 -maxdepth 2 -type f -name '*.jsonl' -printf '%T@\t%p\n' 2>/dev/null; k $?; } | { grep -E '/[0-9a-fA-F-]{36}\.jsonl$'; k $?; } | { sort -rn; k $?; } | { head -n 50; k $?; } | cut -f2-) || k $?; if [ -z "$FILES" ]; then FILES=$(printf '%s\n' "$ALL" | while IFS= read -r f; do printf '%s\t%s\n' "$(stat -c '%Y' "$f" 2>/dev/null || stat -f '%m' "$f" 2>/dev/null || echo 0)" "$f"; done | { sort -rn; k $?; } | { head -n 50; k $?; } | cut -f2-) || k $?; fi; printf '%s\n' "$FILES" | { while IFS= read -r f; do [ -f "$f" ] || continue; U=${f##*/}; U=${U%.jsonl}; MT=$(stat -c '%Y' "$f" 2>/dev/null || stat -f '%m' "$f" 2>/dev/null || echo 0); P=${f%/*}; CWD=$({ head -n 40 "$f" 2>/dev/null; k $?; } | jq -nrR --arg p "${P##*/}" '[inputs | fromjson? | .cwd? | strings | select(.!="")] | (map(select(gsub("[^a-zA-Z0-9]";"-")==$p)) + .)[0] // empty | split("\n")[0]' 2>/dev/null) || k $?; PV=$({ tail -n 40 "$f" 2>/dev/null; k $?; } | jq -rs '[.[] | (.message.content) | select(.!=null) | if type=="string" then . else ([.[]? | .text? // ""] | join(" ")) end | select(.!="")] | last // "" | .[0:80] | gsub("[\n\t\r]";" ")' 2>/dev/null) || k $?; printf '%s\t%s\t%s\t%s\n' "$U" "$MT" "$CWD" "$PV"; done; echo . >&3; }; } 3>&1 >&4 ); } 4>&1; [ "$K" != . ] || echo __CR_HISTORY_END__""",
     "ClaudeHistoryScanner.buildCommand"),
    ("accounts.list", r"""python3 -c 'import json,os,glob
h=os.path.expanduser("~")
def em(p):
 try: a=json.load(open(p)).get("oauthAccount") or {}
 except Exception: a={}
 return json.dumps({"email":a.get("emailAddress") or "","orgName":a.get("organizationName") or ""},ensure_ascii=False)
print("===default");print(em(h+"/.claude.json"))
for d in sorted(glob.glob(h+"/.claude-remote/accounts/*/")):
 print("==="+os.path.basename(d.rstrip("/")));print(em(d+".claude.json"))' 2>/dev/null""",
     "AccountService.LIST_ACCOUNTS_QUICK_CMD"),
    ("omc.status", r"""F='~/claude-remote'; case "$F" in "~"*) F="$HOME${F#"~"}";; esac; D=$(cd "$F" 2>/dev/null && pwd); [ -z "$D" ] && exit 0; U='0f8e2c1a-1111-4222-8333-944455556666'; SKILL="$D/.omc/state/sessions/$U/skill-active-state.json"; SUB="$D/.omc/state/subagent-tracking.json"; for f in "$SKILL" "$SUB"; do if [ -n "$U" -o "$f" = "$SUB" ] && [ -f "$f" ]; then echo "===FILE $f"; stat -c '%Y' "$f" 2>/dev/null || stat -f '%m' "$f" 2>/dev/null || echo 0; cat "$f" 2>/dev/null; else echo "===MISSING $f"; fi; done; echo ===END""",
     "SessionStatusPoller.buildCmd"),
    ("claudemd.read", r'''f=~/'claude-remote/CLAUDE.md'; s=project; if [ ! -e "$f" ]; then [ ! -L "$f" ] && [ -x "${f%/*}/" ] || exit 1; f=~/'.claude/CLAUDE.md'; s=global; if [ ! -e "$f" ]; then [ ! -L "$f" ] || exit 1; echo '__CR_MD__ none'; exit 0; fi; fi; [ -f "$f" ] && c=$(sha256sum < "$f") || exit 1; echo "__CR_MD__ $s ${c%% *}"; cat < "$f"''',
     "RemoteOpsService.readClaudeMdCmd"),
]
DENY_TABLE = [
    # (tag, cmd, why) -- every shape a critique showed slipping through revision 1, plus the old vectors' shapes
    ("redraw", "/usr/bin/tmux new -A -s x", "absolute path to the second tmux on the box (3.3a)"),
    ("redraw", "\\tmux new -d -s x", "backslash-escaped command word"),
    ("redraw", "'tmux' new -d -s x", "quoted command word"),
    ("redraw", "tm\\ux new -d -s x", "backslash inside the word"),
    ("redraw", "command tmux new -s x", "wrapper"),
    ("redraw", "env tmux new -s x", "wrapper"),
    ("redraw", "echo x|xargs tmux kill-ser", "tmux as an argument of xargs"),
    ("redraw", "T=tmux; $T new -d -s x", "variable at command position"),
    ("redraw", "\"$(command -v tmux)\" kill-ser", "command substitution at command position"),
    ("redraw", "tmux $(echo kill-ser)", "verb from a substitution: bare tmux = new-session"),
    ("redraw", "tmux\nnew -s x", "newline: bare tmux is new-session"),
    ("redraw", "tmux list-sessions ';' new -d -s x", "quoted ';' argv is a tmux separator"),
    ("redraw", "tmux list-sessions \";\" new -d -s x", "double-quoted ';'"),
    ("redraw", "tmux list-sessions foo\\; new -d -s x", "argument ending in ';' is a tmux separator"),
    ("redraw", "tmux -S /tmp/other list-sessions", "global -S"),
    ("redraw", "tmux -L x list-sessions", "global -L"),
    ("redraw", "tmux list-sessions && tmux detach-client -a", "verb not allowlisted"),
    ("redraw", "tmux refresh-client -t /dev/pts/3 -C 10x10", "refresh-client may only take -t and -S"),
    ("redraw", "tmux show-environment -g", "-g"),
    ("redraw", "tmux list-panes -ag -F x", "-g inside a flag cluster"),
    ("redraw", "tmux display-message -p '#(pkill -f claude)'", "#() runs a shell in the tmux server"),
    ("redraw", "tmux list-sessions -F '#(tmux kill-ser)'", "#() runs a shell in the tmux server"),
    ("reconcile", "tmux send-keys -t =x: '/exit' Enter", "send-keys outside remote.scroll"),
    ("remote.scroll", "tmux send-keys -t =x: C-d", "send-keys not in the scroll shape"),
    ("remote.scroll", "tmux send-keys -X -t x copy-pipe-and-cancel 'rm -rf ~'", "copy-pipe"),
    ("reconcile", "kill -9 $(pgrep -f 'tmux: server')", "kill"),
    ("reconcile", "pkill -x tmux", "pkill"),
    ("reconcile", "rm -rf /tmp/tmux-1000", "the socket directory"),
    ("reconcile", "rm -f ${TMUX_TMPDIR:-/tmp}/tmux-$(id -u)/default", "the socket"),
    ("reconcile", "bash ~/.claude-remote/tmux-sockheal.sh", "a heal script"),
    ("reconcile", "bash ~/.claude-remote/drift.sh", "drift"),
    ("reconcile", "eval \"$X\"", "eval"),
    ("reconcile", "cat ~/.claude/.credentials.json", "credentials"),
    ("reconcile", "loginctl terminate-user lucas", "loginctl"),
    ("reconcile", "sh -c 'X=tmux; $X kill-ser'", "nested sh -c gets the full rules"),
    ("probe.has-session", "tmux has-session -t '=claude-server-tmux-split-window-demo' 2>/dev/null && echo YES || echo NO",
     "data-dependent over-refusal: the client pre-scans and sends this untagged over Stage A (spec 6.2)"),
]


# --------------------------------------------------------------------------------------------------
# Vectors
# --------------------------------------------------------------------------------------------------
DEV_P, DEV_D = "android-706cbd7b", "desktop-d14d0402"
LINK_LAN, LINK_CF = "5b1e2f0c9a7d3e41", "c03d81aa47e2b915"   # first 16 hex of sha256(serverId)
IE_P = "5f1c0e9a7b3d2c41"
EP = "a1b2c3d4"
EP_OLD = "0badc0de"
NOW = 1793990000000
EXP = NOW + 60000
INGEN = "6e2a91f0"
SID = "claude-server-claude-remote--crtest-1"
EV_LINE = "claude-remote-ev ask Y2xhdWRlLXNlcnZlci1jbGF1ZGUtcmVtb3RlLS1jcnRlc3QtMQ== 1793989999123 2475820 SmFrb3UgYmFydnUgbcOhxaEgbmVqcmFkxaFpPw=="


def hello(proto=(1,), resume=None, feats=("ev", "sess", "tx", "term", "in", "rpc.exec", "gzip"), dev=DEV_P, ie=IE_P,
          link=LINK_LAN, att=7, max_frame=DEFAULT_MAX_FRAME):
    h = {"proto": list(proto), "dev": dev, "link": link, "att": att, "ie": ie, "app": "1.0.560", "feats": list(feats),
         "maxFrame": max_frame, "fg": True, "pingMs": 15000}
    if resume is not None:
        h["resume"] = resume
    return h


def welcome_from(neg, streams, resumed=None, conn="c-0001", inhi=None):
    h = {"proto": neg["proto"], "conn": conn, "srv": "crd 0.1.0", "feats": neg["feats"], "maxFrame": neg["maxFrame"],
         "now": NOW, "host": {"id": "9f2c41aa", "boot": "b-77e1", "tmuxPid": 3167208}, "streams": streams, "inGen": INGEN}
    if resumed is not None:
        h["resumed"] = resumed
    if inhi is not None:
        h["inHi"] = inhi
    return h


def fr(direction, type_name, header, blob=None, note=None, conn="A"):
    d = {"conn": conn, "dir": direction, "type": type_name, "header": header}
    if blob is not None:
        d["blob"] = blob
    if note:
        d["note"] = note
    return d


def ev_line_frames(ring, items, conn="A"):
    return [fr("s2c", "EV", {"st": "ev", "ep": ring.ep, "seq": s, "src": src, "at": NOW}, p.encode(), conn=conn)
            for s, src, p in items]


def ring_streams(ring):
    return {"ep": ring.ep, "first": ring.first, "last": ring.last}


def append_lines(ring, a, b, cycle):
    """ring.append(cycle[s % len(cycle)], "line-<s>") for s in a..b, recorded as one op (modelInput)."""
    ring.ops.append({"op": "appendLines", "from": a, "to": b, "srcCycle": list(cycle)})
    ring.recording = False
    for s in range(a, b + 1):
        ring.append(cycle[s % len(cycle)], f"line-{s}")
    ring.recording = True


def ring_input(ring):
    return {"ep": ring.ep, "capacity": ring.capacity, "perSrc": ring.per_src, "ops": ring.ops}


def content_of(segs):
    """Transcript content from (text, times) segments; tx_input() records the same segments."""
    return b"".join(t.encode() * n for t, n in segs)


def tx_input(off, *polls):
    return {"off": off, "polls": [[{"text": t, "times": n} for t, n in segs] for segs in polls]}


NEG_REF = {"serverProto": list(SERVER_PROTO), "serverFeats": SERVER_FEATS, "serverMaxFrame": DEFAULT_MAX_FRAME}


def in_ack(sid, iseq, r, **extra):
    h = {"sid": sid, "iseq": iseq, "st": r["st"]}
    for k in ("code", "orig", "hi", "via"):
        if k in r:
            h[k] = r[k]
    h.update(extra)
    return h


def build_vectors():
    V = []
    W = welcome_from

    # 1. preamble behind login-shell noise
    neg = negotiate(hello())
    junk = "Last login: Fri Nov  6 17:00:01 2026 from 192.0.2.1\n"  # RFC 5737 documentation address
    V.append(dict(
        id="01-preamble-junk", spec="2.2, 3.1",
        title="Server stream behind login-shell noise",
        description="sshd ran `crd --stdio` through the user's shell, which printed a motd line first. The client skips "
                    "up to 64 KiB before the magic; everything after the magic is frames. An empty ring reports "
                    "first = last + 1.",
        junk={"A/s2c": junk},
        frames=[fr("s2c", "WELCOME", W(neg, {"ev": {"ep": EP, "first": 1, "last": 0}, "sess": {"ep": EP, "first": 1, "last": 0}}))],
        expect={"junkSkipped": len(junk)},
    ))

    # 2. hello fresh + welcome + SUB + ev snapshot (new)
    ring = Ring(EP, 4096)
    for s in range(1, 4):
        ring.append("events", EV_LINE.replace("1793989999123", str(1793989999000 + s)))
    res = ring.resume(None)
    neg = negotiate(hello())
    V.append(dict(
        id="02-handshake-fresh", spec="2.3, 4.3",
        title="First connection: HELLO, WELCOME, then SUB ev and SNAP(new) with backlog",
        description="The client sends nothing but HELLO before WELCOME. A SUB without a position (and no HELLO.resume "
                    "for that stream) gets SNAP(reason=new) and the backlog (newest 25 per source); live items continue "
                    "at seq+1.",
        frames=[fr("c2s", "HELLO", hello()),
                fr("s2c", "WELCOME", W(neg, {"ev": ring_streams(ring)})),
                fr("c2s", "SUB", {"st": "ev"}),
                fr("s2c", "SNAP", ring.snap_header("ev", res[1]))]
               + ev_line_frames(ring, res[2]),
        expect={"negotiation": neg, "resume": res[0], "reason": res[1], "backlogSeqs": [i[0] for i in res[2]]},
        modelInput={"ring": ring_input(ring)},
    ))

    # 3. version mismatch
    h = hello(proto=(2,))
    neg = negotiate(h)
    V.append(dict(
        id="03-version-mismatch", spec="2.3, 8.3",
        title="No common protocol version: BYE E_VERSION, client falls back to Stage A",
        description="Client speaks only CRP/2, daemon 1..1. The daemon sends BYE{code:E_VERSION,min,max} and closes; "
                    "the client marks crd incompatible for this server and uses the Stage A exec paths.",
        frames=[fr("c2s", "HELLO", h), fr("s2c", "BYE", {"code": neg["code"], "min": neg["min"], "max": neg["max"],
                                                         "msg": "no common protocol version"})],
        expect={"negotiation": neg, "client": "fallback-stage-a"},
    ))

    # 4. down-level negotiation + feature intersection
    h = hello(proto=(1, 2), feats=("ev", "tx", "rpc.exec", "zstd"))
    neg = negotiate(h)
    V.append(dict(
        id="04-version-downlevel", spec="2.3",
        title="Client 1..2, daemon 1..1: WELCOME proto 1, features = intersection",
        description="The higher common version wins; unknown client features (zstd) are dropped; the client MUST NOT "
                    "use a feature that is not in WELCOME.feats.",
        frames=[fr("c2s", "HELLO", h), fr("s2c", "WELCOME", W(neg, {"ev": {"ep": EP, "first": 1, "last": 0}}))],
        expect={"negotiation": neg},
    ))

    # 5. ev delta + ack
    g = AckGuard(EP)
    g.sent(42)
    V.append(dict(
        id="05-ev-delta-ack", spec="4.2",
        title="Durable ev item and the client's ACK",
        description="The blob is the events-file line without its newline, unchanged, so HookEventReducer parses it as today. "
                    "The ACK names the highest seq the client has processed in order (excerpt of a live connection).",
        excerpt=True,
        frames=[fr("s2c", "EV", {"st": "ev", "ep": EP, "seq": 42, "src": "events", "at": NOW}, EV_LINE.encode()),
                fr("c2s", "ACK", {"acks": {"ev": {"ep": EP, "seq": 42}}})],
        expect={"clientPosition": {"ev": {"ep": EP, "seq": 42}}, "daemonAck": g.ack(EP, 42)},
    ))

    # 6. resume inside the ring -> replay
    ring = Ring(EP, 4096)
    append_lines(ring, 1, 45, ["notify", "events", "events"])  # "events" if s % 3 else "notify"
    resume = {"ev": {"ep": EP, "seq": 43}}
    res = ring.resume(resume["ev"])
    neg = negotiate(hello(resume=resume))
    V.append(dict(
        id="06-resume-replay", spec="4.3",
        title="Reconnect over another transport, position inside the ring: exact replay",
        description="The channel died on CF, the client reconnected over LAN and resumed with ev seq 43. The ring holds "
                    "1..45, so the daemon replays 44..45 and nothing else.",
        frames=[fr("c2s", "HELLO", hello(resume=resume, att=8)),
                fr("s2c", "WELCOME", W(neg, {"ev": ring_streams(ring)}, resumed={"ev": "replay"}))]
               + ev_line_frames(ring, res[1]),
        expect={"resume": res[0], "replaySeqs": [i[0] for i in res[1]]},
        modelInput={"ring": ring_input(ring)},
    ))

    # 7. resume after overflow -> snapshot
    ring = Ring(EP, 1000)
    append_lines(ring, 1, 2000, ["events", "notify", "forget"])
    resume = {"ev": {"ep": EP, "seq": 500}}
    res = ring.resume(resume["ev"])
    back = res[2]
    snap = ring.snap_header("ev", res[1])
    V.append(dict(
        id="07-resume-overflow", spec="4.3, 4.4",
        title="Position older than the ring: SNAP(overflow) + backlog",
        description="Client was away; it has seq 500, the ring kept 1001..2000. The daemon sends SNAP(reason=overflow, "
                    "from, seq) and the backlog (newest 25 per source, ending with the item seq S). The client re-reduces "
                    "the backlog with the same replay rules as Stage A's `tail -n 25` (dedup on (tmux,ev,ms), age limits).",
        frames=[fr("c2s", "HELLO", hello(resume=resume)),
                fr("s2c", "WELCOME", W(negotiate(hello(resume=resume)), {"ev": ring_streams(ring)}, resumed={"ev": "snapshot"})),
                fr("s2c", "SNAP", snap)]
               + ev_line_frames(ring, back[:3]),
        expect={"resume": res[0], "reason": res[1], "ringFirst": ring.first, "backlogCount": len(back),
                "backlogFirstSeq": back[0][0], "backlogLastSeq": back[-1][0], "framesShown": 3},
        modelInput={"ring": ring_input(ring)},
    ))

    # 8. epoch change (daemon restarted, ring seeded from the files)
    ring = Ring(EP, 4096)
    ring.seed({"events": [f"ev-{i}" for i in range(1, 4)], "notify": ["stop-1", "stop-2"]})
    resume = {"ev": {"ep": EP_OLD, "seq": 812}}
    res = ring.resume(resume["ev"])
    V.append(dict(
        id="08-resume-epoch-change", spec="4.3, 4.4, 8.2",
        title="Daemon restarted (new epoch): SNAP(epoch) with the seeded backlog",
        description="Rings live in memory; a restarted daemon has a new ep and seeded its ring from the last 25 lines of "
                    "each source file. Any resume with the old ep is a SNAP(reason=epoch).",
        frames=[fr("c2s", "HELLO", hello(resume=resume)),
                fr("s2c", "WELCOME", W(negotiate(hello(resume=resume)), {"ev": ring_streams(ring)}, resumed={"ev": "snapshot"})),
                fr("s2c", "SNAP", ring.snap_header("ev", res[1]))] + ev_line_frames(ring, res[2]),
        expect={"resume": res[0], "reason": res[1], "backlogSeqs": [i[0] for i in res[2]]},
        modelInput={"ring": ring_input(ring)},
    ))

    # 9. sess snapshot + diff
    table = [{"name": SID, "created": 1793900000, "clients": 1, "panePid": 2475820, "cmd": "claude", "dead": False},
             {"name": "claude-server-cashy", "created": 1793800000, "clients": 0, "panePid": 2400001, "cmd": "claude", "dead": False}]
    V.append(dict(
        id="09-sess-snapshot-diff", spec="4.5",
        title="Session table: SNAP with the full table, then a diff",
        description="Informational stream (online dots, [exited], titles). It NEVER drives a forget, a rebuild or a "
                    "relaunch: forget stays on the reconcile exec with tombstones (CLAUDE.md forget rules).",
        excerpt=True,
        frames=[fr("c2s", "SUB", {"st": "sess"}),
                fr("s2c", "SNAP", {"st": "sess", "ep": EP, "seq": 17, "from": 18, "reason": "new", "sessions": table}),
                fr("s2c", "EV", {"st": "sess", "ep": EP, "seq": 18, "ops": [{"op": "put", "row": dict(table[1], clients=1)}, {"op": "del", "name": SID}]})],
        expect={"tableAfter": [dict(table[1], clients=1)]},
    ))

    # 10. tx subscribe + delta
    segs = [('{"type":"user","n":1}\n', 40), ('{"type":"assistant","n":2}\n{"type":"assist', 1)]
    content = content_of(segs)
    off = 22 * 40
    w = TxWatch(off)
    r = w.poll(content)
    (h10, b10), = tx_pieces("w7", "0f8e2c1a-1111-4222-8333-944455556666", r)
    V.append(dict(
        id="10-tx-sub-delta", spec="4.6",
        title="Transcript watch from an offset: one delta up to the last complete line",
        description="Same semantics as streamd v4: f = start offset, o = offset after the chunk; a partial last line is "
                    "held back. The file itself is the durable log, so a resume is a new SUB with the client's offset.",
        excerpt=True,
        frames=[fr("c2s", "SUB", {"st": "tx", "wid": "w7", "uuid": "0f8e2c1a-1111-4222-8333-944455556666", "cwd": "~/claude-remote", "off": off, "enc": "none"}),
                fr("s2c", "TX", h10, b10),
                fr("c2s", "ACK", {"acks": {}, "tx": {"w7": r["o"]}})],
        expect={"model": {k: v for k, v in r.items() if k != "chunk"}, "watchOff": w.off},
        modelInput={"tx": tx_input(off, segs)},
    ))

    # 11. tx after truncation
    segs = [('{"n":1}\n{"n":2}\n', 1), ('{"n":3}\n', 30)]
    content = content_of(segs)
    off = 5000
    w = TxWatch(off)
    r = w.poll(content)
    (h11, b11), = tx_pieces("w8", "1a2b3c4d-0000-4000-8000-000000000001", r)
    V.append(dict(
        id="11-tx-truncated", spec="4.6, 4.4",
        title="Transcript shorter than the client's offset: reset delta",
        description="sz < off (file replaced). streamd re-reads from max(0, sz-TAIL); CRP marks it reset:true so the client "
                    "drops what it had for this watch instead of appending.",
        excerpt=True,
        frames=[fr("c2s", "SUB", {"st": "tx", "wid": "w8", "uuid": "1a2b3c4d-0000-4000-8000-000000000001", "cwd": "~", "off": off, "enc": "none"}),
                fr("s2c", "TX", h11, b11)],
        expect={"model": {k: v for k, v in r.items() if k != "chunk"}},
        modelInput={"tx": tx_input(off, segs)},
    ))

    # 12. term subscribe, output
    out1 = b"\x1b[?1049h\x1b[H\x1b[2J\xe2\x95\xad\xe2\x94\x80 Claude Code"
    out2 = b"\r\n> "
    V.append(dict(
        id="12-term-sub-out", spec="5.1, 5.2",
        title="Terminal subscribe from the active device; raw PTY bytes",
        description="Non-durable. The blob is the tmux client's PTY output byte for byte (here the alternate screen and a "
                    "UTF-8 box character). tseq counts frames per (connection, sid) from 1. The daemon's tmux argv carries "
                    "-N (never start a server) and -S with the guarded socket path.",
        excerpt=True,
        frames=[fr("c2s", "SUB", {"st": "term", "sid": SID, "cols": 120, "rows": 40, "active": True}),
                fr("s2c", "TSTATE", {"sid": SID, "state": "attached", "cols": 120, "rows": 40, "owner": DEV_P}),
                fr("s2c", "TOUT", {"sid": SID, "tseq": 1}, out1),
                fr("s2c", "TOUT", {"sid": SID, "tseq": 2}, out2)],
        expect={"daemonTmux": ["tmux", "-N", "-S", "<guarded socket path>", "attach-session", "-t", "=" + SID, "-f", "!ignore-size"],
                "ptySize": [120, 40]},
    ))

    # 13. term gap -> redraw
    V.append(dict(
        id="13-term-gap-redraw", spec="5.2",
        title="Output dropped under backpressure: tseq jump + redraw",
        description="The per-subscriber queue overflowed, frames 8..10 were dropped. The daemon ran `refresh-client` on its "
                    "own client and the next TOUT carries redraw:true; the client never guesses bytes, it lets the full "
                    "repaint overwrite the screen.",
        excerpt=True,
        frames=[fr("s2c", "TOUT", {"sid": SID, "tseq": 7}, b"abc"),
                fr("s2c", "TOUT", {"sid": SID, "tseq": 11, "redraw": True}, b"\x1b[H\x1b[2J...full screen...")],
        expect={"gap": [8, 10], "daemonTmux": ["tmux", "-N", "-S", "<guarded socket path>", "refresh-client", "-t", "<own client tty>"]},
    ))

    # 14. size owner with two subscribers on two connections
    evs = [{"sid": SID, "dev": DEV_D, "kind": "sub", "active": True, "cols": 200, "rows": 50},
           {"sid": SID, "dev": DEV_P, "kind": "tsize", "cols": 60, "rows": 30},
           {"sid": SID, "dev": DEV_P, "kind": "in", "note": "watch reply, phone has no term SUB"},
           {"sid": SID, "dev": DEV_P, "kind": "tsize", "cols": 60, "rows": 30},
           {"sid": SID, "dev": DEV_P, "kind": "sub", "active": True, "cols": 60, "rows": 30}]
    own = size_owner(evs)
    ts = lambda o, dev: o["tstate"][[x["to"] for x in o["tstate"]].index(dev)]["tstate"]
    V.append(dict(
        id="14-term-resize-owner", spec="5.3",
        title="Only the owner sizes the window; IN without a term SUB does not take ownership; TSTATE goes to all",
        description="Desktop (conn A) subscribed active at 200x50. The phone (conn B) TSIZE is refused (ERR E_NOT_ACTIVE, "
                    "non-fatal). A watch reply from the phone (IN, no term SUB) is typed through the existing attach but "
                    "does NOT move ownership, so the next TSIZE is refused too. Then the phone subscribes active: it owns "
                    "the size, and the TSTATE with the new geometry goes to EVERY subscriber; the desktop adopts 60x30 "
                    "(letterbox) instead of drawing 60x30 bytes into a 200x50 emulator.",
        excerpt=True,
        frames=[fr("c2s", "SUB", {"st": "term", "sid": SID, "cols": 200, "rows": 50, "active": True}, conn="A"),
                fr("s2c", "TSTATE", ts(own[0], DEV_D), conn="A"),
                fr("c2s", "TSIZE", {"sid": SID, "cols": 60, "rows": 30}, conn="B"),
                fr("s2c", "ERR", {"code": "E_NOT_ACTIVE", "re": "TSIZE", "sid": SID}, conn="B"),
                fr("c2s", "IN", {"sid": SID, "iseq": 3, "exp": EXP}, b"x", conn="B"),
                fr("s2c", "INACK", {"sid": SID, "iseq": 3, "st": "applied", "via": "pty"}, conn="B"),
                fr("c2s", "TSIZE", {"sid": SID, "cols": 60, "rows": 30}, conn="B"),
                fr("s2c", "ERR", {"code": "E_NOT_ACTIVE", "re": "TSIZE", "sid": SID}, conn="B"),
                fr("c2s", "SUB", {"st": "term", "sid": SID, "cols": 60, "rows": 30, "active": True}, conn="B"),
                fr("s2c", "TSTATE", ts(own[4], DEV_P), conn="B"),
                fr("s2c", "TSTATE", ts(own[4], DEV_D), conn="A")],
        expect={"model": own},
    ))

    # 15. parked input applied, then duplicate
    dd = InDedup()
    key = (DEV_P, IE_P, SID)
    dd.hi[key] = 6
    payload = "Odpověz jen slovem OK\r".encode()
    s1 = dd.offer(key, 7, payload)
    s2 = dd.offer(key, 7, payload)
    V.append(dict(
        id="15-in-applied-dup", spec="5.4",
        title="Parked input with server pacing; the retransmit after reconnect is a dup with the original result",
        description="No term attach for this sid, so the daemon delivers through send-keys with the S0.4 pacing: text with "
                    "-l, 60 ms, Enter. The same iseq (same payload) resent after a reconnect is answered dup, orig=applied, "
                    "and NOT typed again.",
        excerpt=True,
        frames=[fr("c2s", "IN", {"sid": SID, "iseq": 7, "exp": EXP}, payload),
                fr("s2c", "INACK", in_ack(SID, 7, s1, via="keys")),
                fr("c2s", "IN", {"sid": SID, "iseq": 7, "exp": EXP}, payload, note="retransmit on the new connection"),
                fr("s2c", "INACK", in_ack(SID, 7, s2))],
        expect={"statuses": [s1, s2], "plan": pacing_plan(SID, payload), "payloadHash": in_hash(payload)},
    ))

    # 16. input across a daemon crash + gap
    dd = InDedup()
    dd.hi[key] = 8
    dd.crash_after_intent(key, 9, b"1")
    ring = Ring(EP, 4096)
    ring.seed({"events": ["ev-a"]})
    a = dd.offer(key, 9, b"1")
    b = dd.offer(key, 11, b"y")
    c = dd.offer(key, 10, b"\x1b")
    d = dd.offer(key, 11, b"y")
    neg = negotiate(hello())
    V.append(dict(
        id="16-in-unknown-and-gap", spec="5.4, 8.2",
        title="Intent persisted, daemon died before tmux confirmed: unknown; a gap is refused and consumes nothing",
        description="At-most-once: iseq 9 is never typed twice; the client is told 'unknown' and shows that the reply may "
                    "have arrived only partly. iseq 11 before 10 is refused E_IN_GAP (not consumed); the client sends 10, "
                    "then 11 again.",
        frames=[fr("c2s", "HELLO", hello(resume={"ev": {"ep": EP_OLD, "seq": 3}})),
                fr("s2c", "WELCOME", W(neg, {"ev": ring_streams(ring)}, resumed={"ev": "snapshot"},
                                       inhi={SID: {"iseq": 9, "unknown": [9]}})),
                fr("s2c", "SNAP", ring.snap_header("ev", "epoch"))] + ev_line_frames(ring, ring.backlog()) + [
                fr("c2s", "IN", {"sid": SID, "iseq": 9, "exp": EXP}, b"1"),
                fr("s2c", "INACK", in_ack(SID, 9, a)),
                fr("c2s", "IN", {"sid": SID, "iseq": 11, "exp": EXP}, b"y"),
                fr("s2c", "INACK", in_ack(SID, 11, b)),
                fr("c2s", "IN", {"sid": SID, "iseq": 10, "exp": EXP}, b"\x1b"),
                fr("s2c", "INACK", in_ack(SID, 10, c, via="keys")),
                fr("c2s", "IN", {"sid": SID, "iseq": 11, "exp": EXP}, b"y"),
                fr("s2c", "INACK", in_ack(SID, 11, d, via="keys"))],
        expect={"statuses": [a, b, c, d], "planEscape": pacing_plan(SID, b"\x1b")},
    ))

    # 17. rpc exec allowed
    cmd = "timeout 2 sh -c \"tmux list-sessions -F '#{session_name}|#{session_created}'\""
    assert deny_scan("reconcile", cmd) is None
    out = (SID + "|1793900000\nclaude-server-cashy|1793800000\n").encode()
    V.append(dict(
        id="17-rpc-exec-allowed", spec="6.1, 6.2",
        title="rpc exec: allowed tag and verbs, complete result",
        description="RPCRES is sent once with the whole stdout (or RPCPART pieces before it); never a partial result with ok:true.",
        excerpt=True,
        frames=[fr("c2s", "RPC", {"id": 31, "m": "exec", "tag": "reconcile", "cmd": cmd, "ms": 10000, "kind": "short"}),
                fr("s2c", "RPCRES", {"id": 31, "ok": True, "rc": 0, "part": 0, "last": True}, out)],
        expect={"denyScan": None},
    ))

    # 18. rpc exec with a stdout split in parts
    big = ("x" * 50 + "\n").encode() * 3
    V.append(dict(
        id="18-rpc-exec-parts", spec="6.1",
        title="rpc exec output in pieces: RPCPART frames, then RPCRES",
        description="Parts are numbered from 0 and concatenated in order; ok/rc arrive only with the last part. (Pieces are "
                    "<= 48 KiB on the wire; this vector uses 100 B to stay small.)",
        excerpt=True,
        frames=[fr("c2s", "RPC", {"id": 32, "m": "exec", "tag": "git.status", "cmd": "git -C ~/claude-remote status --porcelain", "ms": 20000, "kind": "short"}),
                fr("s2c", "RPCPART", {"id": 32, "part": 0}, big[:100]),
                fr("s2c", "RPCRES", {"id": 32, "ok": True, "rc": 0, "part": 1, "last": True}, big[100:])],
        expect={"stdoutBytes": len(big), "denyScan": deny_scan("git.status", "git -C ~/claude-remote status --porcelain")},
    ))

    # 19-23. rpc exec refused
    refused = [
        ("19-rpc-denied-kill-server", "reconcile", "tmux list-sessions; tmux kill-server", "A forbidden verb anywhere in the command"),
        ("20-rpc-denied-unknown-tag", "debug.shell", "id -u", "A tag that is not on the list"),
        ("21-rpc-denied-new-alias", "redraw", "tmux new -A -s x", "tmux accepts aliases and unique prefixes: the verb must be an exact allowlisted name"),
        ("22-rpc-denied-fresh-create", "probe.has-session",
         "export XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}; CR_SG=0; [ -x \"$HOME/.claude-remote/tmux-sockheal.sh\" ] && "
         "{ \"$HOME/.claude-remote/tmux-sockheal.sh\"; CR_SG=$?; }; tmux list-sessions >/dev/null 2>&1 || systemd-run --user --scope "
         "--quiet tmux new-session -d -x 200 -y 50 -s __anchor__ sleep infinity >/dev/null 2>&1 || true; "
         "tmux set-option -g exit-empty off 2>/dev/null || true",
         "The shape of ClaudeConfig.buildTmuxRunCommand (V16 fresh create) is refused: creation stays on the Stage A exec channel (D-B0-4)"),
        ("23-rpc-denied-set-g", "redraw", "tmux refresh-client -S \\; set -g status off", "A chained `\\;` verb is checked like the first one"),
    ]
    rid = 40
    for vid, tag, c, why in refused:
        rule = deny_scan(tag, c)
        assert rule is not None, vid
        V.append(dict(
            id=vid, spec="6.2",
            title="rpc exec refused: " + rule,
            description=why + ". The daemon runs nothing; RPCRES ok:false E_DENIED with the rule. The client maps it to "
                              "ExecUnavailable(REFUSED) and does NOT retry it on another transport.",
            excerpt=True,
            frames=[fr("c2s", "RPC", {"id": rid, "m": "exec", "tag": tag, "cmd": c, "ms": 5000, "kind": "short"}),
                    fr("s2c", "RPCRES", {"id": rid, "ok": False, "code": "E_DENIED", "rule": rule, "part": 0, "last": True})],
            expect={"denyScan": rule, "kotlin": "ExecUnavailable(REFUSED)"},
        ))
        rid += 1

    # 24. ping/pong + superseded by a newer attempt of the same (dev, link)
    t = ConnTable()
    r1 = t.hello("A", DEV_P, LINK_CF, 7)
    r2 = t.hello("B", DEV_P, LINK_CF, 8)
    V.append(dict(
        id="24-ping-pong-superseded", spec="2.4, 2.5",
        title="Liveness, and a newer HELLO of the same (dev, link) supersedes the old connection",
        description="PONG echoes t and adds the server clock. Conn A (att 7, a half-open CF path) is superseded by conn B "
                    "(same dev and link, att 8): A gets BYE SUPERSEDED (no retryMs) and is closed; frames still arriving "
                    "on A are discarded. The client ignores a SUPERSEDED on a connection it has already replaced.",
        frames=[fr("c2s", "HELLO", hello(link=LINK_CF, att=7), conn="A"),
                fr("s2c", "WELCOME", W(negotiate(hello()), {"ev": {"ep": EP, "first": 1, "last": 0}}, conn="c-0007"), conn="A"),
                fr("c2s", "PING", {"t": 123456}, conn="A"), fr("s2c", "PONG", {"t": 123456, "now": NOW}, conn="A"),
                fr("c2s", "HELLO", hello(link=LINK_CF, att=8), conn="B"),
                fr("s2c", "WELCOME", W(negotiate(hello()), {"ev": {"ep": EP, "first": 1, "last": 0}}, conn="c-0008"), conn="B"),
                fr("s2c", "BYE", {"code": "SUPERSEDED", "msg": "newer connection of this device and link"}, conn="A")],
        expect={"table": [r1, r2], "clientOnSuperseded": "ignore if already replaced; else Down(superseded), no reconnect for 60 s"},
    ))

    # 25. transcript line larger than a frame: TX pieces with more:true
    segs = [('{"n":1}\n{"type":"user","message":{"content":[{"type":"image","source":{"data":"', 1), ("A", 70000),
            ('"}}]}}\n{"n":3}\n', 1)]
    content = content_of(segs)
    w = TxWatch(8)
    r = w.poll(content)
    pieces = tx_pieces("w9", "0f8e2c1a-1111-4222-8333-944455556666", r)
    neg = negotiate(hello(max_frame=MIN_MAX_FRAME))
    V.append(dict(
        id="25-tx-line-pieces", spec="2.6, 4.6",
        title="A transcript line larger than maxFrame: TX pieces with more:true",
        description="Real transcripts carry lines up to 1.5 MB (base64 images). The daemon never sends a frame above the "
                    "negotiated maxFrame: a delta is cut into pieces of <= 48 KiB regardless of line ends; every piece but "
                    "the last carries more:true, f/o are file offsets of the piece. The client concatenates pieces and "
                    "hands the delta (f of the first, o of the last) to the transcript reader once the last piece arrived. "
                    "This connection negotiated the minimum maxFrame 65536.",
        maxFrame=MIN_MAX_FRAME,
        frames=[fr("c2s", "HELLO", hello(max_frame=MIN_MAX_FRAME)),
                fr("s2c", "WELCOME", W(neg, {})),
                fr("c2s", "SUB", {"st": "tx", "wid": "w9", "uuid": "0f8e2c1a-1111-4222-8333-944455556666", "cwd": "~/claude-remote", "off": 8, "enc": "none"})]
               + [fr("s2c", "TX", h, b) for h, b in pieces]
               + [fr("c2s", "ACK", {"acks": {}, "tx": {"w9": pieces[-1][0]["o"]}})],
        expect={"negotiation": neg, "pieces": [{"f": h["f"], "o": h["o"], "more": h.get("more", False)} for h, _ in pieces],
                "delta": {"f": r["f"], "o": r["o"], "bytes": len(r["chunk"])}},
        modelInput={"tx": tx_input(8, segs)},
    ))

    # 26. reset survives an empty adjusted read
    segs1 = [('{"a":1}\n', 1), ("x", TAIL + 5000), ("\n", 1)]
    segs2 = segs1 + [('{"b":2}\n', 1)]
    content1 = content_of(segs1)
    w = TxWatch(0)
    p1 = w.poll(content1)
    content2 = content_of(segs2)
    p2 = w.poll(content2)
    V.append(dict(
        id="26-tx-reset-pending", spec="4.6",
        title="An adjusted read that yields nothing keeps reset pending until the next delta",
        description="off=0 on a file larger than 200 000 B whose last 200 000 B lie inside one giant line: streamd drops "
                    "the partial first line, the chunk is empty and nothing is sent, but the offset moves. CRP keeps "
                    "reset pending, so the next delta carries reset:true (revision 1 lost it).",
        excerpt=True,
        frames=[fr("c2s", "SUB", {"st": "tx", "wid": "w10", "uuid": "1a2b3c4d-0000-4000-8000-000000000002", "cwd": "~", "off": 0, "enc": "none"})]
               + [fr("s2c", "TX", h, b) for h, b in tx_pieces("w10", "1a2b3c4d-0000-4000-8000-000000000002", p2)],
        expect={"poll1": p1, "poll2": {k: v for k, v in p2.items() if k != "chunk"}},
        modelInput={"tx": tx_input(0, segs1, segs2)},
    ))

    # 27. empty ring after a quiet weekend
    ring = Ring(EP, 4096)
    append_lines(ring, 1, 4000, ["events", "notify"])
    ring.trim_before(4001)  # 24 h without hooks: the age limit emptied the resume ring
    ra = ring.resume({"ep": EP, "seq": 4000})
    rb = ring.resume({"ep": EP, "seq": 3990})
    rc = ring.resume({"ep": EP, "seq": 4005})
    nxt = ring.append("events", "line-4001")
    V.append(dict(
        id="27-ev-empty-ring", spec="4.3, 4.4",
        title="Resume against an empty ring: `last` is the counter, the backlog ignores age",
        description="After 24 h without hook events the age limit emptied the resume ring (first = last + 1 = 4001). "
                    "Device A at 4000 resumes with an empty replay; device B at 3990 gets SNAP(overflow) whose backlog is "
                    "still the newest 25 per source (Stage A's tail -n 25 has no age limit either) and ends at S = 4000. "
                    "The next live item is 4001 on both. A position above `last` (client bug) is SNAP(ahead) (expect only).",
        frames=[fr("c2s", "HELLO", hello(resume={"ev": {"ep": EP, "seq": 4000}}), conn="A"),
                fr("s2c", "WELCOME", W(negotiate(hello()), {"ev": {"ep": EP, "first": 4001, "last": 4000}}, resumed={"ev": "replay"}), conn="A"),
                fr("c2s", "HELLO", hello(dev=DEV_D, resume={"ev": {"ep": EP, "seq": 3990}}), conn="B"),
                fr("s2c", "WELCOME", W(negotiate(hello()), {"ev": {"ep": EP, "first": 4001, "last": 4000}}, resumed={"ev": "snapshot"}, conn="c-0002"), conn="B"),
                fr("s2c", "SNAP", {"st": "ev", "ep": EP, "seq": 4000, "from": rb[2][0][0], "reason": rb[1]}, conn="B")]
               + ev_line_frames(ring, rb[2][-2:], conn="B")
               + ev_line_frames(ring, [ring.items[-1]], conn="A") + ev_line_frames(ring, [ring.items[-1]], conn="B"),
        expect={"A": {"resume": ra[0], "replaySeqs": [i[0] for i in ra[1]]},
                "B": {"resume": rb[0], "reason": rb[1], "backlogCount": len(rb[2]), "backlogLastSeq": rb[2][-1][0], "framesShown": 2},
                "C-ahead (model only)": {"resume": rc[0], "reason": rc[1], "backlogCount": len(rc[2])},
                "nextLiveSeq": nxt},
        modelInput={"ring": ring_input(ring)},
    ))

    # 28. daemon start seeds the ring from the files
    files = {"events": [f"claude-remote-ev work x {i}" for i in range(1, 31)], "notify": ["stop-a", "stop-b"],
             "legacy": [], "forget": ["forget claude-server-old"]}
    ring = Ring(EP, 4096)
    ring.seed(files)
    V.append(dict(
        id="28-ev-restart-seed", spec="4.4, 4.7",
        title="Daemon start: seed the ring with the last 25 lines of each source, then follow from EOF",
        description="A new epoch does not start empty: the daemon reads the last 25 lines of events, notify, legacy and "
                    "forget (in that order), assigns seq 1.. and only then follows the files from EOF. A Stop marker written "
                    "during the restart window is therefore in the backlog, as with Stage A's tail -n 25.",
        frames=[fr("c2s", "HELLO", hello()),
                fr("s2c", "WELCOME", W(negotiate(hello()), {"ev": ring_streams(ring)})),
                fr("c2s", "SUB", {"st": "ev"}),
                fr("s2c", "SNAP", ring.snap_header("ev", "new"))] + ev_line_frames(ring, ring.backlog()[-3:]),
        expect={"seeded": [{"seq": s, "src": src} for s, src, _ in ring.items], "last": ring.last, "framesShown": 3},
        modelInput={"ring": ring_input(ring)},
    ))

    # 29. mid-connection overflow of a paused stream
    ring = Ring(EP, 100)
    append_lines(ring, 1, 50, ["events"])
    sent = 50  # the connection is paused: 50 unacked items (window shrunk to 50 in this model)
    append_lines(ring, 51, 180, ["events"])
    nx = ring.next_for(sent)
    cs = ClientStream(EP, 50)
    steps = [cs.on_snap(EP, ring.last, nx[2][0][0])] + [cs.on_item(EP, it[0]) for it in nx[2]] + [cs.on_item(EP, 182)]
    V.append(dict(
        id="29-ev-midstream-overflow", spec="4.2, 4.3",
        title="A paused connection whose next item left the ring gets SNAP(overflow) in the middle of the connection",
        description="The client stopped acking (background), the daemon paused the stream at seq 50; meanwhile the ring "
                    "(capacity 100 in this model) moved to 81..180. On the next ACK the daemon cannot send 51, so it sends "
                    "SNAP(overflow) + backlog in the live connection. A client that ever sees seq > position+1 in the same "
                    "ep outside a backlog MUST close and resume (here: 182 after 180).",
        excerpt=True,
        frames=[fr("c2s", "ACK", {"acks": {"ev": {"ep": EP, "seq": 50}}}),
                fr("s2c", "SNAP", ring.snap_header("ev", "overflow"))] + ev_line_frames(ring, nx[2][-2:]),
        expect={"next": [nx[0], nx[1]], "backlogCount": len(nx[2]), "clientSteps": steps[:1] + steps[-3:],
                "clientPosition": cs.pos},
        modelInput={"ring": ring_input(ring)},
    ))

    # 30. ack rules
    g = AckGuard(EP, resume_seq=43)
    acks = [("after-resume", EP, 43), ("old-ep", EP_OLD, 900), ("below", EP, 40), ("above-sent", EP, 99)]
    results = {}
    for name, ep, seq in acks:
        results[name] = g.ack(ep, seq)
    ring = Ring(EP, 4096)
    append_lines(ring, 1, 43, ["events"])
    V.append(dict(
        id="30-ack-rules", spec="4.2",
        title="ACK right after resume is legal; an ACK with another ep is ignored; above what was sent is E_PROTO",
        description="'Sent' = max(resume position, highest seq sent, S of the last SNAP). The client may ACK its resume "
                    "position at once (revision 1 would have answered E_PROTO and looped). An ACK carrying an older ep "
                    "(delayed across a SNAP(epoch)) is ignored; one below the last ACK is ignored; one above 'sent' is a "
                    "protocol error.",
        frames=[fr("c2s", "HELLO", hello(resume={"ev": {"ep": EP, "seq": 43}})),
                fr("s2c", "WELCOME", W(negotiate(hello()), {"ev": ring_streams(ring)}, resumed={"ev": "replay"})),
                fr("c2s", "ACK", {"acks": {"ev": {"ep": EP, "seq": 43}}}),
                fr("c2s", "ACK", {"acks": {"ev": {"ep": EP_OLD, "seq": 900}}}),
                fr("c2s", "ACK", {"acks": {"ev": {"ep": EP, "seq": 40}}}),
                fr("c2s", "ACK", {"acks": {"ev": {"ep": EP, "seq": 99}}}),
                fr("s2c", "BYE", {"code": "E_PROTO", "msg": "ACK above sent"})],
        expect={"daemon": results},
        modelInput={"ring": ring_input(ring)},
    ))

    # 31. two links of one device to the same host: no supersede
    t = ConnTable()
    a = t.hello("A", DEV_P, LINK_LAN, 3)
    b = t.hello("B", DEV_P, LINK_CF, 1)
    V.append(dict(
        id="31-hello-two-links", spec="2.1, 2.5",
        title="Same device, two serverIds (LAN entry and CF entry) to one host: two connections, no supersede",
        description="Connections are keyed by (dev, link), link = first 16 hex of sha256(serverId). Revision 1 keyed by dev "
                    "alone and the two entries would supersede each other forever. Each link has its own `ie`, so the "
                    "two connections never share an input key.",
        frames=[fr("c2s", "HELLO", hello(link=LINK_LAN, att=3), conn="A"),
                fr("s2c", "WELCOME", W(negotiate(hello()), {}, conn="c-0011"), conn="A"),
                fr("c2s", "HELLO", hello(link=LINK_CF, att=1, ie="9d0c7e3b2a1f4856"), conn="B"),
                fr("s2c", "WELCOME", W(negotiate(hello()), {}, conn="c-0012"), conn="B")],
        expect={"table": [a, b]},
    ))

    # 32. stale HELLO from an abandoned path
    t = ConnTable()
    a = t.hello("A", DEV_P, LINK_CF, 9)
    b = t.hello("B", DEV_P, LINK_CF, 8)
    V.append(dict(
        id="32-hello-stale-att", spec="2.5",
        title="A delayed HELLO with a lower attempt number is refused STALE and does not touch the live connection",
        description="The client gave up on a half-open CF channel (attempt 8) and reconnected over the same link with "
                    "attempt 9. The bytes of attempt 8 that were stuck on the dead path arrive afterwards. Without `att` the daemon would let "
                    "the stale HELLO supersede the live connection. The client increments and persists att before every HELLO.",
        frames=[fr("c2s", "HELLO", hello(link=LINK_CF, att=9), conn="A"),
                fr("s2c", "WELCOME", W(negotiate(hello()), {}, conn="c-0021"), conn="A"),
                fr("c2s", "HELLO", hello(link=LINK_CF, att=8), conn="B"),
                fr("s2c", "BYE", {"code": "STALE", "msg": "older attempt than the live connection"}, conn="B")],
        expect={"table": [a, b]},
    ))

    # 33. refusal in the middle of a pipeline, permanent vs transient
    dd = InDedup()
    dd.hi[key] = 9
    bad = b"\x01"
    r10 = dd.offer(key, 10, bad, outcome="refused:" + pacing_plan(SID, bad)["refused"])
    r11 = dd.offer(key, 11, b"a")
    r12t = dd.offer(key, 12, b"b", outcome="refused:E_TMUX_SOCKET")
    r12 = dd.offer(key, 12, b"b")
    r10d = dd.offer(key, 10, bad)
    V.append(dict(
        id="33-in-refused-midpipeline", spec="5.4",
        title="A permanent refusal consumes its iseq; a transient one does not; a dup reports the original result",
        description="10 carries an unsupported control byte: refused E_IN_UNSUPPORTED, final, iseq consumed, so 11 applies "
                    "(revision 1 would answer E_IN_GAP for 11 forever). 12 meets an unusable tmux socket: E_TMUX_SOCKET is "
                    "transient, nothing is consumed, the client resends 12 later and it applies. A resend of 10 is "
                    "dup with orig=refused:E_IN_UNSUPPORTED.",
        excerpt=True,
        frames=[fr("c2s", "IN", {"sid": SID, "iseq": 10, "exp": EXP}, bad),
                fr("c2s", "IN", {"sid": SID, "iseq": 11, "exp": EXP}, b"a"),
                fr("s2c", "INACK", in_ack(SID, 10, r10)),
                fr("s2c", "INACK", in_ack(SID, 11, r11, via="keys")),
                fr("c2s", "IN", {"sid": SID, "iseq": 12, "exp": EXP}, b"b"),
                fr("s2c", "INACK", in_ack(SID, 12, r12t)),
                fr("c2s", "IN", {"sid": SID, "iseq": 12, "exp": EXP}, b"b"),
                fr("s2c", "INACK", in_ack(SID, 12, r12, via="keys")),
                fr("c2s", "IN", {"sid": SID, "iseq": 10, "exp": EXP}, bad),
                fr("s2c", "INACK", in_ack(SID, 10, r10d))],
        expect={"statuses": [r10, r11, r12t, r12, r10d]},
    ))

    # 34. same iseq, different payload
    dd = InDedup()
    dd.hi[key] = 20
    first_ = dd.offer(key, 21, b"ano\r")
    conflict = dd.offer(key, 21, b"ne\r")
    V.append(dict(
        id="34-in-conflict", spec="5.4",
        title="A reused iseq with a different payload is E_IN_CONFLICT, never a silent dup",
        description="The daemon records sha256(payload)[:16] with every final answer. A different payload under an iseq it "
                    "already answered means the client's counter and the daemon's state disagree (lost outbox, cloned host); "
                    "the daemon refuses with E_IN_CONFLICT (nothing consumed) and the client rotates `ie` for that link "
                    "and sends the text as iseq 1 of the new key.",
        excerpt=True,
        frames=[fr("c2s", "IN", {"sid": SID, "iseq": 21, "exp": EXP}, b"ano\r"),
                fr("s2c", "INACK", in_ack(SID, 21, first_, via="keys")),
                fr("c2s", "IN", {"sid": SID, "iseq": 21, "exp": EXP}, b"ne\r"),
                fr("s2c", "INACK", in_ack(SID, 21, conflict))],
        expect={"statuses": [first_, conflict], "client": "rotate-ie"},
    ))

    # 35. INSKIP: abandon iseqs the client no longer has
    dd = InDedup()
    gap = dd.offer(key, 57, b"ok\r")
    sk = dd.skip(key, 56)
    ok = dd.offer(key, 57, b"ok\r")
    old = dd.offer(key, 30, b"whatever")
    V.append(dict(
        id="35-in-skip", spec="5.4",
        title="A gap the client cannot fill: INSKIP moves hi without typing anything",
        description="The daemon pruned the key of a session that came back under the same name (hi 0); the client's next "
                    "iseq is 57 and its outbox holds nothing below it. E_IN_GAP carries the daemon's hi; the client sends "
                    "INSKIP{to:56} (only ever for iseqs it has no payload for), then 57 applies. A later resend of an "
                    "abandoned iseq is dup orig=skipped.",
        excerpt=True,
        frames=[fr("c2s", "IN", {"sid": SID, "iseq": 57, "exp": EXP}, b"ok\r"),
                fr("s2c", "INACK", in_ack(SID, 57, gap)),
                fr("c2s", "INSKIP", {"sid": SID, "to": 56}),
                fr("s2c", "INACK", {"sid": SID, "iseq": 56, "st": "skipped"}),
                fr("c2s", "IN", {"sid": SID, "iseq": 57, "exp": EXP}, b"ok\r"),
                fr("s2c", "INACK", in_ack(SID, 57, ok, via="keys"))],
        expect={"statuses": [gap, sk, ok], "resendOf30": old},
    ))

    # 36. daemon lost its input state
    cases = {
        "inGen-changed": client_on_welcome("1c0ffee0", INGEN, {SID: 57}, {SID: {"iseq": 57}}),
        "inHi-below-acked": client_on_welcome(INGEN, INGEN, {SID: 57}, {SID: {"iseq": 40}}),
        "normal": client_on_welcome(INGEN, INGEN, {SID: 57}, {SID: {"iseq": 59}}),
    }
    V.append(dict(
        id="36-in-state-lost", spec="5.4",
        title="The daemon's input state is not the one the client talked to: rotate `ie`, never resend",
        description="WELCOME.inGen identifies the daemon's input.log generation (new when the state is created from "
                    "scratch). A changed inGen, or inHi below what the client already had acknowledged (an older copy of "
                    "the state, e.g. the cloned CT of 2026-10-31), makes the client rotate `ie` for that link: counters "
                    "restart at 1, acknowledged input is never resent, unacknowledged input is shown 'unknown'. Otherwise "
                    "the next iseq is max(local, inHi) + 1 and the outbox above inHi is resent in order.",
        frames=[fr("c2s", "HELLO", hello()),
                fr("s2c", "WELCOME", W(negotiate(hello()), {}, inhi={SID: {"iseq": 40}}))],
        expect=cases,
    ))

    # 37. paste plan: newline, trailing ';', invalid UTF-8
    plans = {
        "newline": pacing_plan(SID, "první řádek\ndruhý\r".encode()),
        "trailing-semicolon": pacing_plan(SID, b"echo a;\r"),
        "split-utf8": pacing_plan(SID, "ž".encode()[:1]),
        "ctrl-u": pacing_plan(SID, b"\x15"),
    }
    V.append(dict(
        id="37-in-paste-plan", spec="5.4",
        title="Delivery plans: multi-line text and a trailing ';' go through paste-buffer; broken UTF-8 is refused",
        description="A newline inside a reply is pasted (bracketed paste keeps it a newline, not a submit); a run ending "
                    "in ';' is pasted because tmux reads an argv ending in ';' as a command separator; an IN that does not "
                    "hold complete UTF-8 sequences is refused E_IN_UTF8 (final, consumes the iseq).",
        excerpt=True,
        frames=[fr("c2s", "IN", {"sid": SID, "iseq": 70, "exp": EXP}, "první řádek\ndruhý\r".encode()),
                fr("s2c", "INACK", {"sid": SID, "iseq": 70, "st": "applied", "via": "keys"}),
                fr("c2s", "IN", {"sid": SID, "iseq": 71, "exp": EXP}, "ž".encode()[:1]),
                fr("s2c", "INACK", {"sid": SID, "iseq": 71, "st": "refused", "code": "E_IN_UTF8"})],
        expect={"plans": plans},
    ))

    # 38. deny table
    deny = [{"tag": tg, "cmd": c, "rule": deny_scan(tg, c), "why": why} for tg, c, why in DENY_TABLE]
    for d_ in deny:
        assert d_["rule"] is not None, d_
    V.append(dict(
        id="38-rpc-deny-table", spec="6.2",
        title="deny_scan negative table: every bypass the critiques found is refused",
        description="Go and Kotlin MUST return exactly `rule` for every row. The frames show the first row on the wire.",
        excerpt=True,
        frames=[fr("c2s", "RPC", {"id": 60, "m": "exec", "tag": deny[0]["tag"], "cmd": deny[0]["cmd"], "ms": 5000, "kind": "short"}),
                fr("s2c", "RPCRES", {"id": 60, "ok": False, "code": "E_DENIED", "rule": deny[0]["rule"], "part": 0, "last": True})],
        expect={"cases": deny},
    ))

    # 39. allow table
    allow = [{"tag": tg, "cmd": c, "rule": deny_scan(tg, c), "site": site} for tg, c, site in ALLOW_TABLE]
    for a_ in allow:
        assert a_["rule"] is None, a_
    V.append(dict(
        id="39-rpc-allow-table", spec="6.2, 9.3",
        title="deny_scan positive table: the tagged sites' real command shapes pass",
        description="Rendered from the builders at 2841e18 with representative inputs. B2's test renders the builders "
                    "themselves; this table pins the scanner against false refusals of today's shapes.",
        excerpt=True,
        frames=[fr("c2s", "RPC", {"id": 61, "m": "exec", "tag": "health", "cmd": "echo pong", "ms": 10000, "kind": "short"}),
                fr("s2c", "RPCRES", {"id": 61, "ok": True, "rc": 0, "part": 0, "last": True}, b"pong\n")],
        expect={"cases": allow},
    ))

    # 40. rpc errors
    V.append(dict(
        id="40-rpc-errors", spec="6.1, 9.2",
        title="rpc exec failures: E_TIMEOUT, E_BUSY, E_OUTPUT",
        description="ms exceeded (child killed, TERM, 1 s, KILL) => E_TIMEOUT => ExecUnavailable(TIMEOUT); over the in-flight "
                    "limit => E_BUSY => GATE_TIMEOUT; stdout over 8 MiB => E_OUTPUT => IO, never a partial ok:true.",
        excerpt=True,
        frames=[fr("c2s", "RPC", {"id": 70, "m": "exec", "tag": "git.status", "cmd": "git status", "ms": 20000, "kind": "short"}),
                fr("s2c", "RPCRES", {"id": 70, "ok": False, "code": "E_TIMEOUT", "rc": -1, "part": 0, "last": True}),
                fr("c2s", "RPC", {"id": 71, "m": "exec", "tag": "health", "cmd": "echo pong", "ms": 10000, "kind": "short"}),
                fr("s2c", "RPCRES", {"id": 71, "ok": False, "code": "E_BUSY", "part": 0, "last": True}),
                fr("c2s", "RPC", {"id": 72, "m": "exec", "tag": "reconcile", "cmd": "cat big", "ms": 10000, "kind": "short"}),
                fr("s2c", "RPCRES", {"id": 72, "ok": False, "code": "E_OUTPUT", "rc": 0, "part": 0, "last": True})],
        expect={"kotlin": {"E_TIMEOUT": "TIMEOUT", "E_BUSY": "GATE_TIMEOUT", "E_OUTPUT": "IO"}},
    ))

    # 41. canonical JSON with non-ASCII and characters Go escapes by default
    sub = {"st": "tx", "wid": "w11", "uuid": "1a2b3c4d-0000-4000-8000-000000000003",
           "cwd": "~/Dokumenty/Účetnictví 2026/<a&b> x\"q\\\t", "off": -1, "enc": "none"}
    V.append(dict(
        id="41-header-nonascii", spec="3.1",
        title="Canonical header JSON: UTF-8 raw, U+2028 and <>& raw, only quote, backslash and C0 escaped",
        description="Go's json.Marshal escapes <, >, & and U+2028 and MUST NOT be used for headers; kotlinx.serialization "
                    "does not sort keys and MUST NOT be used either. Both implementations need a small canonical writer.",
        excerpt=True,
        frames=[fr("c2s", "SUB", sub)],
        expect={"headerHex": canon(sub).hex()},
    ))

    # 42. tmux socket unusable, tmux server replaced
    table = [{"name": "claude-server-cashy", "created": 1793800000, "clients": 0, "panePid": 2400001, "cmd": "claude", "dead": False}]
    V.append(dict(
        id="42-tmux-socket-and-server-change", spec="5.1, 6.3",
        title="Socket unusable: TSTATE refused; tmux server replaced: server-changed and SNAP(tmux-restart), never mass `gone`",
        description="The guard refuses while the socket is missing or has != 1 listener (E_TMUX_SOCKET, transient). When the "
                    "listener's identity (pid + start time) changes, the daemon sends TSTATE server-changed to term "
                    "subscribers and a sess SNAP(reason=tmux-restart) instead of `del` for every row. Neither ever drives "
                    "a rebuild, relaunch or respawn on the client: that stays a Stage A decision with its own guard.",
        excerpt=True,
        frames=[fr("s2c", "TSTATE", {"sid": SID, "state": "refused", "reason": "E_TMUX_SOCKET"}),
                fr("s2c", "TSTATE", {"sid": SID, "state": "server-changed"}),
                fr("s2c", "SNAP", {"st": "sess", "ep": EP, "seq": 90, "from": 91, "reason": "tmux-restart", "sessions": table})],
        expect={"client": {"server-changed": "re-SUB later; no rebuild", "tmux-restart": "replace table; no forget, no rebuild"}},
    ))

    # 43. STATE{fg}
    V.append(dict(
        id="43-state-fg", spec="2.4",
        title="Foreground/background change mid-connection: STATE{fg, pingMs}",
        description="The client tells the daemon its ping interval (15 s foreground, in the background the client picks it, "
                    "<= 300 s, 5 s with an active term SUB). The daemon never pings on its own and closes a connection only "
                    "after 3 x pingMs (min 45 s) without any frame. The client declares the connection dead after 2 x pingMs "
                    "+ 5 s without any frame RECEIVED, counted from the last received frame, not from its own last send.",
        excerpt=True,
        frames=[fr("c2s", "STATE", {"fg": False, "pingMs": 60000}),
                fr("c2s", "PING", {"t": 900}), fr("s2c", "PONG", {"t": 900, "now": NOW})],
        expect={"daemonCloseAfterMs": max(45000, 3 * 60000), "clientDeadAfterMs": 2 * 60000 + 5000},
    ))

    # 44. E_OFF and E_SHUTDOWN mid-connection
    V.append(dict(
        id="44-bye-off-shutdown", spec="1.4, 7.3, 7.8",
        title="crd.off appears: BYE E_OFF on every live connection; daemon stop: BYE E_SHUTDOWN with retryMs",
        description="The daemon watches ~/.claude-remote/crd.off; on its appearance every connection gets BYE E_OFF (client: "
                    "Stage A, retry only after the next bootstrap). On SIGTERM it finishes the running per-session input "
                    "plan, refuses the queue E_SHUTDOWN (transient), and sends BYE E_SHUTDOWN{retryMs}: the client falls back "
                    "at once and retries CRP after retryMs.",
        excerpt=True,
        frames=[fr("s2c", "BYE", {"code": "E_OFF", "msg": "crd.off present"}, conn="A"),
                fr("s2c", "INACK", {"sid": SID, "iseq": 80, "st": "refused", "code": "E_SHUTDOWN"}, conn="B"),
                fr("s2c", "BYE", {"code": "E_SHUTDOWN", "retryMs": 3000}, conn="B")],
        expect={"client": {"E_OFF": "fallback off", "E_SHUTDOWN": "fallback, retry after retryMs"}},
    ))

    # 45. HELLO with a maxFrame below the minimum
    h = hello(max_frame=4096)
    neg = negotiate(h)
    V.append(dict(
        id="45-hello-maxframe-too-small", spec="2.6, 3.2",
        title="maxFrame below 65536 is refused at the handshake",
        description="Every per-frame limit (pieces of 48 KiB, RPC header <= 32 KiB) is sized to fit the minimum maxFrame.",
        frames=[fr("c2s", "HELLO", h), fr("s2c", "BYE", {"code": neg["code"], "msg": neg["msg"]})],
        expect={"negotiation": neg},
    ))

    # 46-50. feature in.once (batch B6)
    pane, buf, sid2 = "%7", "crp-in-0f1e2d3c4b5a6978", "claude-server-My Project"
    text_exp, esc_exp = NOW + ONCE_TEXT_EXP_MS, NOW + ONCE_ESCAPE_EXP_MS

    def in_once(c, sid, iseq, blob, outcome="applied", exp=text_exp, conn="A", note=None):
        """(status, [IN, INACK]) of one IN on the connection with the counter `c`."""
        r = c.offer(iseq, blob, outcome)
        return r, [fr("c2s", "IN", {"sid": sid, "iseq": iseq, "exp": exp}, blob, note=note, conn=conn),
                   fr("s2c", "INACK", in_ack(sid, iseq, r), conn=conn)]

    # 46. applied
    h = hello(feats=("rpc.exec", "ev", "tx", "gzip", FEAT_IN_ONCE))
    neg = negotiate(h, server_feats=ONCE_SERVER_FEATS)
    c = InOnce()
    blobs = ["Odpověz jen slovem OK\r".encode(), "první řádek\n\tdruhý: #(date) kill-session -g;\r".encode(), b"/effort high\r"]
    got = [in_once(c, SID, i + 1, b) for i, b in enumerate(blobs)]
    V.append(dict(
        id="46-in-once-applied", spec="B6 R1-R4",
        title="in.once: one IN is one whole message; applied = Enter went through and the text left the input box",
        description="The daemon offers in.once, not in: no inHi, inGen means nothing to it. iseq counts the INs of this "
                    "connection from 1. The blob is `<text>` CR; all text, slash commands too, goes through load-buffer "
                    "(stdin) and paste-buffer -p -r -d, never send-keys -l, so its content meets no argv rule. `via` is "
                    "informative and only on applied.",
        frames=[fr("c2s", "HELLO", h), fr("s2c", "WELCOME", W(neg, {}))] + [f for _, fs in got for f in fs],
        expect={"negotiation": neg, "statuses": [r for r, _ in got], "writes": [once_writes(pane, buf, b) for b in blobs]},
        modelInput={"negotiate": {"serverProto": list(SERVER_PROTO), "serverFeats": ONCE_SERVER_FEATS,
                                  "serverMaxFrame": DEFAULT_MAX_FRAME}, "pane": pane, "buf": buf},
    ))

    # 47. refused
    c = InOnce()
    cases = [(b"\r", "applied"), ("ž".encode()[:1], "applied")] + [
        (b"ano\r", "refused:" + code) for code in ONCE_REFUSED if not code.startswith("E_IN_") or code == "E_IN_EXPIRED"]
    got = [in_once(c, SID, i + 1, b, o) for i, (b, o) in enumerate(cases)]
    fill = lambda n, tail=b"": {"fillHex": "61", "fill": n, "tailHex": tail.hex()}
    raw = lambda b: {"fillHex": "", "fill": 0, "tailHex": b.hex()}
    table = [
        (raw(b"ano\r"), "text and its Enter"), (raw(b"a\n\tb\r"), "newline and tab are the only control characters of a text"),
        (raw(b"\x1b"), "Escape alone"), (raw(b""), "empty"), (raw(b"ano"), "no Enter"), (raw(b"\r"), "Enter alone"),
        (raw(b" \n\t\r"), "blank text"), (raw("\u00a0\u2003\u2028\r".encode()), "blank text, Unicode spaces"),
        (raw(b"a\rb\r"), "CR inside the text"), (raw(b"a\r\r"), "two Enters"), (raw(b"\x1b\r"), "Escape and Enter"),
        (raw(b"\x1b\x1b"), "two Escapes"), (raw(b"a\x1b[31mb\r"), "ANSI colour"), (raw(b"a\x00\r"), "NUL"),
        (raw(b"a\x7f\r"), "DEL"), (raw("a\u009b\r".encode()), "C1 control"),
        (raw(b"a\xc5\r"), "broken UTF-8"), (raw(b"\xed\xa0\x80\r"), "encoded surrogate"), (raw(b"\xff\x00"), "UTF-8 before the shape"),
        (fill(ONCE_MAX_BLOB - 1, b"\r"), "32768 bytes, Enter included"), (fill(ONCE_MAX_BLOB, b"\r"), "32769 bytes"),
        (fill(ONCE_MAX_BLOB, b"\xff"), "size before UTF-8"),
    ]
    V.append(dict(
        id="47-in-once-refused", spec="B6 R2, R3, R5, R6, R9",
        title="in.once: refused = not one byte went into the pane, and it is final",
        description="Every refusal moves the counter and is never resent under CRP. expect.blobs is the shape rule for both "
                    "sides (blob = fill x fillHex + tailHex; code null = deliverable; order size, UTF-8, shape). expect.codes "
                    "lists every refused code; stageA = the client may then type it over Stage A, only in an ACTIVE tab. A code "
                    "the client does not know counts as refused without Stage A.",
        excerpt=True,
        frames=[f for _, fs in got for f in fs],
        expect={"statuses": [r for r, _ in got],
                "blobs": [{**b, "code": once_blob(bytes.fromhex(b["fillHex"]) * b["fill"] + bytes.fromhex(b["tailHex"])), "why": why}
                          for b, why in table],
                "codes": [{"code": k, "stageA": a} for k, a in ONCE_REFUSED.items()]},
        modelInput={"outcomes": [o for _, o in cases]},
    ))

    # 48. unknown
    c = InOnce()
    cases = [(b"ano\r", "unknown:" + code) for code in ONCE_UNKNOWN]
    got = [in_once(c, SID, i + 1, b, o) for i, (b, o) in enumerate(cases)]
    V.append(dict(
        id="48-in-once-unknown", spec="B6 R3, R5",
        title="in.once: unknown = writing began and the result is not certain; final, no Enter after a failure",
        description="E_IN_STAYED: Enter was sent but the text was not seen leaving the input box. E_IN_PARTIAL: a write failed or "
                    "timed out, or the check before Enter did not find our text alone in the box; no further key is sent. The "
                    "client shows 'may have arrived' and never sends it again by itself. A connection that ends without an "
                    "INACK, and an unknown `st`, mean the same.",
        excerpt=True,
        frames=[f for _, fs in got for f in fs],
        expect={"statuses": [r for r, _ in got], "codes": ONCE_UNKNOWN},
        modelInput={"outcomes": [o for _, o in cases]},
    ))

    # 49. dup
    c = InOnce()
    steps = [(SID, 1, b"ano\r", None), (sid2, 2, b"ano\r", "the counter is shared by all sids"),
             (SID, 2, b"ano\r", "iseq <= last, whatever the sid"), (SID, 9, b"ano\r", "a gap is fine; the same text again is a new message"),
             (SID, 5, b"ne\r", "a skipped iseq cannot be used later")]
    got = [in_once(c, s_, i, b, note=n) for s_, i, b, n in steps]
    V.append(dict(
        id="49-in-once-dup", spec="B6 R1",
        title="in.once: iseq rises over the whole connection; an iseq not above the last one is dup and types nothing",
        description="No payload hash, no E_IN_GAP, no E_IN_CONFLICT and no `orig`: dup says only that this frame typed nothing "
                    "(a client bug; the client shows it as unknown). expect.typed = the iseqs that were delivered.",
        excerpt=True,
        frames=[f for _, fs in got for f in fs],
        expect={"statuses": [r for r, _ in got], "typed": [s_[1] for s_, (r, _) in zip(steps, got) if r["st"] == "applied"]},
    ))

    # 50. escape
    conns, at = {"A": InOnce(), "B": InOnce()}, [0, 600, 1500]
    got = [in_once(conns[cn], SID, i, b"\x1b", exp=esc_exp + t, conn=cn) for (cn, i), t in zip([("A", 1), ("B", 1), ("A", 2)], at)]
    typed = once_escapes(at)
    V.append(dict(
        id="50-in-once-escape", spec="B6 R2, R5",
        title="in.once: Escape alone; a second one to the same sid within 1 s is applied without a key",
        description="Two devices (conn A and B, each with its own iseq) press Escape at 0, 600 and 1500 ms (modelInput.atMs, "
                    "daemon clock). The window runs from the last TYPED Escape, so the one at 600 is merged and the one at 1500 is "
                    "typed. exp is 4 s. A dialog does not stop Escape; the sid's queue then waits 300 ms.",
        excerpt=True,
        frames=[f for _, fs in got for f in fs],
        expect={"statuses": [r for r, _ in got], "writes": [once_writes(pane, buf, b"\x1b") if t else [] for t in typed]},
        modelInput={"atMs": at, "pane": pane, "buf": buf},
    ))

    # 51-64. feature term.pty (batch B7)
    sid2, img = "claude-server-My Project", b"\x1b[?1049h\x1b[H\x1b[2J\xe2\x9d\xaf "
    red = b"\x1b[?1049h\x1b[?1h\x1b=\x1b[?2004h\x1b[1;1H"

    # 51. attach
    h = hello(feats=("rpc.exec", "ev", "tx", "gzip", FEAT_IN_ONCE, FEAT_TERM_PTY))
    neg = negotiate(h, server_feats=TERM_SERVER_FEATS)
    s = TermScript()
    s.sub(1)
    s.do("attach", 1)
    s.do("out", 1, blob=img[:12], start=True)
    s.do("out", 1, blob=img[12:], end=True)
    s.do("out", 1, blob=b"live")
    s.ack(1, len(img), note="behind it the client types")
    s.ack(1)
    s.sub(2, sid2, quiet=True)
    s.do("attach", 2)
    s.image(2, ack=False)
    v = s.doc(
        "51-term-pty-attach", "term.pty: SUB, attached, the first image, its ACK; a second gen that stays quiet",
        "`o` counts the bytes of the gen up to the end of the frame. `painted` ends exactly with the last byte of a whole "
        "image; its ACK, sent when the emulator has processed it on a visible terminal, opens the keyboard on both sides. "
        "The first image carries neither redraw nor renew. A quiet gen takes neither the window size nor the marker. "
        "expect.trace = [P, stop] of the step's gen behind every step of modelInput.steps (P: -1 locked, 0 open, else the "
        "offset whose ACK opens it; null = the gen has ended); expect.client = the client's view behind every frame below "
        "HELLO and WELCOME.",
        expect={"negotiation": neg},
        model={"negotiate": {"serverProto": list(SERVER_PROTO), "serverFeats": TERM_SERVER_FEATS, "serverMaxFrame": DEFAULT_MAX_FRAME}})
    v["frames"] = [fr("c2s", "HELLO", h), fr("s2c", "WELCOME", W(neg, {}))] + v["frames"]
    V.append(v)

    # 52. locked, renewed
    s = TermScript()
    s.sub(1)
    s.tin(1, 1, "r", b"\x1b[?6c", note="before attached nothing is accepted and nothing is kept")
    s.do("attach", 1)
    s.image(1, img, ack=False)
    s.tin(1, 2, "k", b"a", note="the image is painted but not ACKed")
    s.refuse(1, [2])
    s.tin(1, 3, "r", b"\x1b[?6c", note="a reply of the emulator does not wait for the image")
    s.write(1, [3])
    s.ack(1)
    s.tin(1, 4, "k", b"b", note="the image is ACKed, but the input stands behind the hole")
    s.refuse(1, [4])
    s.size(1, renew=True)
    s.do("take", 1)
    s.do("out", 1, blob=b"tail")
    s.ack(1, note="an ACK of plain output between the request and the new image renews nothing")
    s.tin(1, 5, "k", b"c")
    s.refuse(1, [5])
    s.image(1, red)
    s.tin(1, 6, "k", b"d")
    s.write(1, [6])
    s.tin(1, 7, "k", b"e", note="a second hole in the same gen")
    s.refuse(1, [7], "E_PANE_MODE")
    s.do("out", 1, blob=b"more")
    s.size(1, renew=True)
    s.ack(1, note="the last image was renewed once; that does not count twice")
    s.tin(1, 8, "k", b"f")
    s.refuse(1, [8])
    s.do("take", 1)
    s.image(1, red)
    s.tin(1, 9, "k", b"g")
    s.write(1, [9])
    V.append(s.doc(
        "52-term-pty-locked", "term.pty: no key before the ACK of the image; TSIZE renew, a new image, its ACK, then keys again",
        "A refused key is a hole: nothing behind it is written until the client asks for a new image (TSIZE renew) and ACKs "
        "it. Only the ACK that takes P from an offset to 0 can renew, and only for an image that began with renew.",
        excerpt=True))

    # 53. input kinds, ranges, codes
    s = TermScript()
    s.open(1)
    s.tin(1, 1, "k", b"a\x1b[A")
    s.tin(1, 2, "m", b"\x1b[<0;5;6M")
    s.tin(1, 3, "r", b"\x1b[24;80R", note="written before 1 and 2, told after them")
    s.write(1, [3])
    s.tin(1, 4, "p", "vložit\nřádek".encode())
    s.do("begin", 1, ns=[1])
    s.do("begin", 1, ns=[2])
    s.do("begin", 1, ns=[4])
    s.do("done", 1, ns=[1], st="applied")
    s.do("done", 1, ns=[2, 4], st="applied")
    n = 5
    for kk, code in (("m", "E_IN_UNSUPPORTED"), ("r", "E_IN_UNSUPPORTED")):
        s.tin(1, n, kk, b"\x1b[<2;1;1M" if kk == "m" else b"\x1b]52;c;YQ==\x07", note="does not stop the input")
        s.refuse(1, [n], code)
        n += 1
    for code, why in TERM_REFUSED.items():
        if why is None or code in ("E_TERM_LOCKED", "E_TERM_HALT", "E_TERM_GEN", "E_TERM_PANE"):
            continue
        s.tin(1, n, "p" if code == "E_IN_SIZE" else "k", b"x")
        s.refuse(1, [n], code)
        s.renew(1)
        n += 1
    for code in TERM_UNKNOWN:
        s.tin(1, n, "k", b"y")
        s.write(1, [n], "unknown", code)
        s.renew(1)
        n += 1
    s.tin(1, n, "k", b"z", note="the active pane changed")
    s.do("rebind", 1)
    s.refuse(1, [n], "E_PANE_MODE")
    s.tin(1, n + 1, "k", b"z", note="several reasons: the order of expect.rank decides")
    s.refuse(1, [n + 1], "E_IN_EXPIRED")
    s.renew(1)
    s.do("out", 1, blob=red, start=True)
    s.tin(1, n + 2, "k", b"z")
    s.refuse(1, [n + 2], "E_BUSY")
    s.c("UNSUB", {"st": FEAT_TERM_PTY, "sid": SID, "gen": 1})
    s.tin(1, n + 3, "k", b"z")
    for i, code in enumerate(TERM_END_CODES):
        s.open(i + 2)
        s.tin(i + 2, 1, "k", b"a")
        s.tin(i + 2, 2, "k", b"b")
        s.refuse(i + 2, [1], code)
        s.do("end", i + 2, state="refused", reason=code)
    V.append(s.doc(
        "53-term-pty-input", "term.pty: k, p, m, r; TINACK ranges in the order of n; every refused and unknown code",
        "applied / refused = not one byte went into the pane / unknown = writing began and its end is not certain. A refused "
        "or unknown k or p stops the input, m and r do not. expect.codes: how the client gets its input back (self, button, "
        "cause = as the code that stopped it, or self when that is not known, gen = a new gen, null = the gen ends).",
        excerpt=True,
        expect={"codes": {"refused": TERM_REFUSED, "unknown": TERM_UNKNOWN}, "rank": TERM_RANK}))

    # 54. paste
    s = TermScript()
    s.open(1)
    s.tin(1, 1, "p", b"jedna ", more=True)
    s.tin(1, 2, "r", b"\x1b[?6c", note="the only kind allowed between the pieces")
    s.write(1, [2])
    s.tin(1, 3, "p", "dvě ".encode(), more=True, at=100)
    s.tin(1, 4, "p", "tři".encode(), at=200)
    s.write(1, [1, 3, 4])
    s.tin(1, 5, "p", b"a", more=True, note="its next piece does not come in time")
    s.refuse(1, [5], "E_IN_EXPIRED")
    s.tin(1, 6, "p", b"b", more=True, note="on its way when the paste was refused; it opens no paste")
    s.tin(1, 7, "k", b"\x03", note="so this is no violation")
    s.refuse(1, [6])
    s.write(1, [7])
    V.append(s.doc(
        "54-term-pty-paste", "term.pty: one paste in pieces has one result; a missing piece refuses it",
        "Every piece has its own n and `more` until the last one. A paste is open from a piece with more until one without "
        "it, but no longer than the input runs: a refusal closes it. A k or m inside an open paste is a violation.",
        excerpt=True))

    # 55. redraw
    s = TermScript()
    s.open(1)
    s.tin(1, 1, "k", b"a", note="the daemon has dropped output and drains: that locks nothing")
    s.write(1, [1])
    s.do("out", 1, blob=red, start=True)
    s.do("out", 1, blob=b"obraz", end=True)
    s.ack(1, len(b"\x1b[H\x1b[2J$ ") + len(red), note="not up to painted")
    s.ack(1)
    s.do("out", 1, blob=red, start=True, end=True)
    s.do("out", 1, blob=b"x")
    s.tin(1, 2, "k", b"b", note="came before the ACK, decided after it: the user had not seen this image")
    s.ack(1)
    s.refuse(1, [2])
    s.renew(1)
    s.tin(1, 3, "k", b"c", note="came before a redraw, decided after the ACK of the new image")
    s.image(1, red)
    s.refuse(1, [3])
    s.renew(1)
    s.image(1, red, ack=False)
    old = s.tables["A"].gens[1].sent
    s.do("out", 1, blob=red, start=True)
    s.ack(1, old, note="the ACK of an earlier painted opens nothing behind a redraw")
    s.tin(1, 4, "k", b"d")
    s.refuse(1, [4])
    V.append(s.doc(
        "55-term-pty-redraw", "term.pty: a later image locks from its first frame (redraw), not from the drop before it",
        "The lock begins when the first frame of the new image is sent. An input is judged as it was received and again right "
        "before its write, and no redraw may have gone out in between. `o` has no gap: what the daemon dropped is not counted.",
        excerpt=True))

    # 56. gen
    s = TermScript()
    s.open(1)
    s.open(2, sid2)
    s.tin(2, 1, "k", b"a", sid=sid2)
    s.write(2, [1])
    s.do("out", 1, blob=b"stary", hold=True)
    s.sub(3)
    s.do("attach", 3)
    s.release()
    s.image(3)
    s.tin(1, 1, "k", b"b", note="an ended gen")
    s.tin(3, 1, "k", b"c")
    s.do("begin", 3, ns=[1])
    s.tin(3, 2, "k", b"d")
    s.tin(3, 3, "r", b"\x1b[?6c")
    s.c("UNSUB", {"st": FEAT_TERM_PTY, "sid": SID, "gen": 3})
    s.tin(3, 9, "k", b"e", note="n is not checked any more; its answer comes behind the owed ones")
    s.ack(3, 5)
    s.size(3, 100, 30)
    s.do("done", 3, ns=[1], st="applied")
    s.tin(2, 2, "k", b"f", sid=sid2)
    s.write(2, [2])
    V.append(s.doc(
        "56-term-pty-gen", "term.pty: a SUB on the same sid replaces the gen; what an ended gen owes is still answered",
        "gen rises over the connection, across sids. A replaced or unsubscribed gen ends without TSTATE. Of its TINs the one "
        "being written gets its real result, the rest E_TERM_GEN, in the order of n. TSTATE and TINACK overtake TOUT in the "
        "writer: a TOUT of an ended gen that comes late is dropped and not ACKed.",
        excerpt=True))

    # 57. end
    s = TermScript()
    gen = 0
    for state, reasons in TERM_ENDS.items():
        for i, reason in enumerate(reasons):
            gen += 1
            if state == "refused" and i % 2 == 0:
                s.sub(gen)
            else:
                s.open(gen)
                s.tin(gen, 1, "k", b"a")
            s.do("end", gen, state=state, reason=reason)
    s.sub(gen + 1, "bad:name")
    V.append(s.doc(
        "57-term-pty-end", "term.pty: refused, gone and detached with every reason",
        "Each of them ends the gen, before or after attached. With E_OFF, E_SHUTDOWN, E_NO_SESSION and E_TMUX_SOCKET the "
        "inputs that have not started get that code, else E_TERM_GEN, before the TSTATE. A sid that cannot be a session name "
        "is refused E_NO_SESSION, no violation.",
        excerpt=True, expect={"reasons": TERM_ENDS}))

    # 58. keys
    keys = [("k", x) for x in (
        "61", "c5be", "f09f9880", "20", "0d", "09", "00", "03", "7f", "1b", "1b1b", "1b61", "1bc5be", "1b0d", "1b7f", "1b5b41", "1b4f41",
        "1b5b313b3541", "1b5b337e", "1b5b31353b327e", "1b5b5a", "1b5b32373b353b39393b7e", "61621b5b42c5be0d", "1b1b5b41", "1b5d", "1b50",
        "c5", "c5be61c5", "ff", "eda080", "1b5b", "1b4f", "1b5b31", "1b5b313b", "611b5b", "1b5b3c303b353b364d")]
    keys += [("m", x) for x in ("1b5b3c303b353b364d", "1b5b3c303b353b366d", "1b5b3c36353b313b314d1b5b3c36353b313b314d", "1b5b3c303b35",
                                "1b5b4d202121", "1b5b3c303b353b364d61", "61")]
    keys += [("r", x.encode().hex()) for x in (
        "\x1b[?6c", "\x1b[?64;1;2;6;22c", "\x1b[>0;276;0c", "\x1b[24;80R", "\x1bP>|JediTerm 3.0\x1b\\", "\x1b]11;rgb:1e1e/1e1e/1e1e\x07",
        "\x1b]4;255;rgb:ff/00/00\x1b\\", "\x1b]4;256;rgb:ff/00/00\x1b\\", "\x1b[?6c\r", "\x1b[?6c\x1b[?6c", "\x1b[24;8000R", "\x1b[?c",
        "\x1bP>|\x1b\\", "\x1b]52;c;YQ==\x07", "\x1b]10;?\x07", "\x1b[I", "a")]
    keys += [("p", "c5"), ("p", "1b5b3230317e")]
    s = TermScript()
    s.open(1)
    for i, x in enumerate(("61621b5b42c5be0d", "1b1b5b41")):
        s.tin(1, i + 1, "k", bytes.fromhex(x))
        s.write(1, [i + 1])
    V.append(s.doc(
        "58-term-pty-keys", "term.pty: what each kind of TIN may carry",
        "expect.keys: `whole` = the bytes are whole keys (k: characters, C0, ESC alone, ESC + character = Alt, CSI and SS3 "
        "sequences), whole SGR mouse events (m), or exactly one reply of a known shape (r); a piece of a paste (p) is free. "
        "The client cuts by it, the daemon refuses E_IN_UNSUPPORTED or E_IN_UTF8 what does not hold it. Whole is not yet "
        "known: which keys and buttons the daemon types is its own table, and no tmux name is on the wire.",
        excerpt=True, expect={"keys": [{"k": kk, "hex": x, "whole": term_whole(kk, bytes.fromhex(x))} for kk, x in keys]}))

    # 59. size
    s = TermScript()
    s.sub(1)
    s.size(1, note="asked for before the first image: that one does not meet it")
    s.do("attach", 1)
    s.do("out", 1, blob=img, start=True)
    s.size(1, 100, 30)
    s.size(1, 90, 30, note="only the last size counts")
    s.do("out", 1, blob=b"$ ", end=True)
    s.ack(1)
    s.do("take", 1)
    s.image(1, red)
    s.size(1, 80, 24, note="another size in LIVE: no image, no lock")
    s.do("take", 1)
    s.tin(1, 1, "k", b"a")
    s.write(1, [1])
    s.size(1, 80, 24, note="the same size asks for an image")
    s.do("take", 1)
    s.size(1, 80, 24, note="met by the image that starts after it")
    s.image(1, red)
    s.do("take", 1)
    s.tin(1, 2, "k", b"b")
    s.do("begin", 1, ns=[2])
    s.size(1, 81, 24, renew=True, note="waits for the result of 2")
    s.size(1, 82, 24)
    s.do("take", 1)
    s.do("done", 1, ns=[2], st="applied")
    s.do("take", 1)
    s.image(1, red)
    s.tin(1, 3, "k", b"c")
    s.write(1, [3])
    V.append(s.doc(
        "59-term-pty-size", "term.pty: another size changes the PTY only; the same size asks for a new image",
        "expect.took = what each `take` step hands to the daemon in LIVE: first the last size, then at most one image. Sizes "
        "that come meanwhile wait. How often the daemon takes them is its own limit, not on the wire.",
        excerpt=True))

    # 62. n
    s = TermScript("A", "B")
    s.open(1)
    s.tin(1, 1, "k", b"a")
    s.write(1, [1])
    s.tin(1, 1, "k", b"a", note="repeated")
    s.open(1, conn="B")
    s.tin(1, 2, "k", b"a", conn="B", note="skipped 1")
    V.append(s.doc(
        "62-neg-term-pty-n", "term.pty: a repeated n and a skipped n end the connection",
        "In a live gen n goes up by exactly one from 1. The codec accepts both frames; the layer ends the connection with "
        "E_PROTO and writes nothing.",
        excerpt=True))

    # 63. halt
    s = TermScript()
    s.open(1)
    s.tin(1, 1, "k", b"ls")
    s.tin(1, 2, "k", b"\r")
    s.write(1, [1], "unknown", "E_TIMEOUT")
    s.refuse(1, [2])
    s.image(1, red)
    s.tin(1, 3, "k", b"\r", note="a new image that nobody asked for")
    s.refuse(1, [3])
    s.renew(1)
    s.tin(1, 4, "k", b"a")
    s.write(1, [4])
    s.tin(1, 5, "k", b"b")
    s.write(1, [5], "unknown", "E_IN_PARTIAL")
    s.do("out", 1, blob=b"vystup")
    s.size(1, renew=True)
    s.ack(1, note="plain output, in a gen that was renewed before")
    s.tin(1, 6, "k", b"c")
    s.refuse(1, [6])
    s.do("take", 1)
    s.image(1, red)
    s.size(1, renew=True, note="not stopped: the image still says renew, or a client that believes it is would wait for ever")
    s.do("take", 1)
    s.image(1, red)
    s.tin(1, 7, "k", b"d")
    s.write(1, [7])
    s.sub(2)
    s.do("attach", 2)
    s.tin(2, 1, "k", b"a")
    s.refuse(2, [1])
    s.size(2, renew=True)
    s.image(2, img)
    s.tin(2, 2, "k", b"b", note="the first image never renews, also when it was asked for before it")
    s.refuse(2, [2])
    s.do("take", 2)
    s.image(2, red)
    s.tin(2, 3, "k", b"c")
    s.write(2, [3])
    V.append(s.doc(
        "63-term-pty-halt", "term.pty: nothing is written behind a hole until the client renews",
        "Enter behind a lost key would send a mutilated command. The input stands (E_TERM_HALT) until TSIZE renew, an image "
        "that begins with renew, and its ACK. The client asks only when every TIN of the gen is answered.",
        excerpt=True))

    # 64. ctrl-c
    s = TermScript()
    s.sub(1)
    s.do("attach", 1)
    s.image(1, img, ack=False)
    s.tin(1, 1, "k", b"\x03", note="no image was ever ACKed")
    s.refuse(1, [1])
    s.ack(1)
    s.tin(1, 2, "k", b"\x03", note="the input stands")
    s.write(1, [2])
    s.do("out", 1, blob=red, start=True)
    s.tin(1, 3, "k", b"\x03", note="behind a redraw")
    s.write(1, [3])
    s.tin(1, 4, "k", b"\x03\r")
    s.refuse(1, [4])
    s.tin(1, 5, "k", b"\x1b")
    s.refuse(1, [5])
    s.tin(1, 6, "k", b"\x03", note="the pane changes before the write")
    s.do("rebind", 1)
    s.refuse(1, [6])
    s.do("out", 1, blob=b"$ ", end=True)
    s.ack(1, note="the image of the pane before")
    s.tin(1, 7, "k", b"\x03")
    s.refuse(1, [7])
    s.image(1, red)
    s.tin(1, 8, "k", b"\x03")
    s.write(1, [8])
    V.append(s.doc(
        "64-term-pty-ctrl-c", "term.pty: Ctrl-C alone passes the lock and the stop, never into a pane the user has not seen",
        "A TIN k of exactly 03 needs an ACKed image and the same pane at its receipt and at its write. It opens nothing and "
        "overtakes nothing. Before the first ACK it is E_TERM_LOCKED, after a change of the pane E_TERM_PANE.",
        excerpt=True))

    # 70, 71. feature term.see (crd 0.5.0)
    h = hello(feats=("rpc.exec", "ev", "tx", "gzip", FEAT_IN_ONCE, FEAT_TERM_PTY, FEAT_TERM_SEE))
    see_feats = [x for f in TERM_SERVER_FEATS for x in ((f, FEAT_TERM_SEE) if f == FEAT_TERM_PTY else (f,))]
    neg = negotiate(h, server_feats=see_feats)
    bar, dots, opts = "─" * 24, "╌" * 24, [" ❯ 1. Yes", "   2. No", "", " esc to cancel"]
    script = lambda first: [bar, " Bash command", " a script", "", dots, f" │ {first}"] + [f" │ echo {i}" for i in range(9)] + \
        [dots, "", " Do you want to proceed?"] + opts
    edit = lambda n, new: [bar, " Edit file", " a.txt", "", dots, f" {n} -x", f" {n} +{new}", dots, "", " Do you want to make this edit to a.txt?"] + opts
    ask = lambda first, focus, own="Type something else", note="all of it": [bar, "  Ask · Data", "", "  What about it?"] + \
        [f"  {'❯' if n == focus else ' '} {n}. {o}" if n else "       " + o for n, o in ((1, first), (0, note), (2, "Cancel"), (0, "nothing"), (3, own))] + ["", "  esc to cancel"]
    marks_left = " \u01d8 \u043e\u0301  q \uff11 = \u0e01 1"  # a letter of two marks in one, and what counts of a mark that is no part of a letter
    seen_screens = [
        ("a command", [" ● before", bar, " Bash command", " make file", "", dots, " touch ./x  y", dots, "", " Do you want to proceed?"] + opts),
        ("the same one, its second option chosen, other text around it", ["● else", bar, " Bash command", " make file", "", dots, " touch ./x  y", dots, "",
         " Do you want to proceed?", "   1. Yes", " ❯ 2. No", "", " tab to amend"]),
        ("the same one, words of the user behind both answers", [bar, " Bash command", " make file", "", dots, " touch ./x  y", dots, "",
         " Do you want to proceed?", "   1. Yes, and then", "           2. run the tests", " ❯ 2. No, never", "", " esc to cancel"]),
        ("a command with three options", [bar, " Bash command", " make file", "", " Do you want to proceed?", " ❯ 1. Yes", "   2. Yes, and always",
         "      for touch", "   3. No", "", " esc to cancel"]),
        ("the same one, words of the user behind the first answer", [bar, " Bash command", " make file", "", " Do you want to proceed?",
         " ❯ 1. Yes, and then", "      run the tests", "   2. Yes, and always", "      for touch", "   3. No", "", " esc to cancel"]),
        ("the same one, another second option", [bar, " Bash command", " make file", "", " Do you want to proceed?", " ❯ 1. Yes, and then",
         "   2. Yes, and always", "      for rm", "   3. No", "", " esc to cancel"]),
        ("a question with a line between its options", [bar, "  Which?", "  ❯ 1. Keep", bar, "    2. Cancel", bar, "    3. Type something else"]),
        ("the same one, the pointer below the line", [bar, "  Which?", "    1. Keep", bar, "  ❯ 2. Cancel", bar, "    3. Type something else"]),
        ("the same one, another option above the line", [bar, "  Which?", "    1. Delete", bar, "  ❯ 2. Cancel", bar, "    3. Type something else"]),
        ("another sign in it", [bar, " Bash command", " make file", "", dots, " touch /x  y", dots, "", " Do you want to proceed?"] + opts),
        ("a script", script("touch a")), ("a script with another first row", script("touch b")),
        ("an edit", edit(1, "one")),
        ("the next edit of the file, the rows of the first one still in the history", edit(1, "one")[1:7] + edit(1, "two")),
        ("a plan with a numbered list", ["▔" * 24, "   Ready to code?", "  " + dots, "   1. Change the colour", "   2. Run the tests", "  " + dots, "",
         "  " + bar, "   Would you like to proceed?", "", "   ❯ 1. Yes", "     2. Tell Claude what to change"]),
        ("the same plan, words of the user in its last option", ["▔" * 24, "   Ready to code?", "  " + dots, "   1. Change the colour",
         "   2. Run the tests", "  " + dots, "", "  " + bar, "   Would you like to proceed?", "", "     1. Yes", "   ❯ 2. 1. not so", "        3. fast"]),
        ("a question", ask("Keep", 1)), ("the same one, the pointer on another option", ask("Keep", 2)), ("the same one, an answer of one's own", ask("Keep", 3, "ano 1")),
        ("the same words, another first option", ask("Delete", 1)), ("the same words, the first option says something else", ask("Keep", 1, note="for a day")),
        ("a question with check boxes", ask("[ ] Keep", 1)), ("the same one, a box checked", ask("[✔] Keep", 1)),
        ("a question whose first option begins like an amended one", ask("Yes, keep it", 1)), ("the same, but not that one", ask("Yes, delete it", 1)),
        ("letters", [bar, " Příkaz: žluť №5 Привет ٣", " " + opts[0]]),
        ("wide signs and what some terminals draw behind them", [bar, " 人人 a 🚀 b e\u0301 f", " " + opts[0]]),
        ("the same with blank second halves", [bar, " 人 人  a 🚀  b é f", " " + opts[0]]),
        ("letters and their marks apart, as macOS writes names of files", [bar, " touch 'pr\u030ci\u0301loha e\u0302\u0301 a\u0323\u0301'",
         " u\u0344 \u043e\u0301 \u0301 q\u0303 \uff11\u0301 =\u0338 \u0e01\u0e31 1", " " + opts[0]]),
        ("the same ones, one sign each where there is one", [bar, " touch 'příloha ế ạ\u0301'", marks_left, " " + opts[0]]),
        ("a letter with another mark", [bar, " touch 'příloha ề ạ\u0301'", marks_left, " " + opts[0]]),
        ("a letter without its mark", [bar, " touch 'priloha ế ạ\u0301'", marks_left, " " + opts[0]]),
        ("a letter without its second mark", [bar, " touch 'příloha ế ạ'", marks_left, " " + opts[0]]),
        ("a letter whose only mark is one no letter has", [bar, " touch 'příloha ế ạ\u0301'", marks_left.replace("\u0301", ""), " " + opts[0]]),
        ("without its top edge", script("touch a")[4:]), ("without its top edge, another first row", script("touch b")[4:]),
        ("the same one, its second option chosen", script("touch a")[4:-4] + ["   1. Yes", " ❯ 2. No"]), ("another part of it on the screen", script("touch a")[6:]),
        ("without its first option", [" echo", "   ❯ 2. b", "     3. c"]), ("without an option that has the sign", script("touch a")[:-4]),
        ("nothing above its options", [bar, "", " ❯ 1. Yes"]), ("only its last option", ["   ❯ 3. c", " esc to cancel"]),
        ("a message in the first column", [bar, " Which?", "❯ 1. a"]), ("an empty screen", []),
    ]
    sees = {what: dialog_sum(rows) for what, rows in seen_screens}
    sums = {what: x[1] for what, x in sees.items()}
    alike = [("a command", "the same one, its second option chosen, other text around it", "the same one, words of the user behind both answers"),
             ("a command with three options", "the same one, words of the user behind the first answer"),
             ("a question with a line between its options", "the same one, the pointer below the line"),
             ("a plan with a numbered list", "the same plan, words of the user in its last option"),
             ("a question", "the same one, the pointer on another option", "the same one, an answer of one's own"),
             ("a question with check boxes", "the same one, a box checked", "a question"),
             ("without its top edge", "the same one, its second option chosen"),
             ("wide signs and what some terminals draw behind them", "the same with blank second halves"),
             ("letters and their marks apart, as macOS writes names of files", "the same ones, one sign each where there is one"),
             tuple(what for what, x in sums.items() if x is None)]
    assert all(len({sees[w] for w in a}) == 1 for a in alike) and len(alike[-1]) == 5 and \
        len(set(sums.values())) == len(sums) - sum(len(a) - 1 for a in alike) and \
        [w for w, x in sees.items() if x[0] == "part"] == ["without its top edge", "without its top edge, another first row",
        "the same one, its second option chosen", "another part of it on the screen", "without its first option"], sees
    s = TermScript()
    s.open(1)
    s.tin(1, 1, "k", b"a", see="box")
    s.write(1, [1])
    s.tin(1, 2, "k", b"1", see="box", note="a dialog has taken the place of the box, and the client had not shown it yet")
    s.tin(1, 3, "k", b"\r", see="box", note="written together with 2: refused together")
    s.do("begin", 1, ns=[2])
    s.do("begin", 1, ns=[3])
    s.do("done", 1, ns=[2, 3], st="refused", code="E_TERM_SEEN")
    s.renew(1)
    s.tin(1, 4, "k", b"1", note="without see: the user answers the dialog on the display")
    s.write(1, [4])
    s.tin(1, 5, "p", b"jedna ", more=True, see="box")
    s.tin(1, 6, "p", b"dva", see="box", note="the first piece speaks for the whole paste")
    s.do("begin", 1, ns=[5, 6])
    s.do("done", 1, ns=[5, 6], st="refused", code="E_TERM_SEEN")
    s.renew(1)
    s.tin(1, 7, "k", b"x", see="box", note="copy-mode and no box: the other reason is told")
    s.refuse(1, [7], "E_TERM_SCROLL")
    s.renew(1)
    s.tin(1, 8, "k", b"1", see="dialog", saw="Bash command\nmake file\nDo you want to proceed\n2 No", sum=sums["a command"], note="the user answers the dialog on the display")
    s.write(1, [8])
    s.tin(1, 9, "k", b"1", see="dialog", saw="Bash command\nmake file\nDo you want to proceed\n2 No", sum=sums["a command"], note="another dialog has taken its place")
    s.write(1, [9], st="refused", code="E_TERM_SEEN")
    s.renew(1)
    s.tin(1, 10, "k", b"1", see="dialog", saw="2 No", note="the display had nothing to tell the dialog by: never written")
    s.write(1, [10], st="refused", code="E_TERM_SEEN")
    s.renew(1)
    s.tin(1, 11, "k", b"1", see="none", note="typed into a shell, and there is no dialog")
    s.write(1, [11])
    s.tin(1, 12, "k", b"1", see="part", saw="echo 8\nDo you want to proceed", sum=sums["without its top edge"], note="the top edge of the dialog is out of sight, on both sides")
    s.tin(1, 13, "k", b"1", see="part", saw="echo 8\nDo you want to proceed", sum=sums["without its top edge"], note="never in one write with the one before it")
    s.write(1, [12])
    s.write(1, [13], st="refused", code="E_TERM_SEEN")
    v = s.doc(
        "70-term-pty-see", "term.see: a key goes in only while the screen shows what the user saw",
        "TIN.see is optional and only k and p may carry it: \"box\" = Claude's input box, \"none\" = neither the box nor a dialog, "
        "\"dialog\" = a dialog: TIN.sum is the SHA-256 of its rows from the top edge down to its last option, that one left out (expect.screens: "
        "rows of a screen and what is said of them), \"part\" = a dialog whose top edge is out of sight: its rows from the top of the screen. "
        "TIN.saw are some of these rows: the words of each, ASCII letters and digits, one space between, rows by LF, at most 1024 bytes and 16 "
        "rows. Without sum there is nothing to tell the dialog by, and nothing goes in. The daemon compares see and sum right before each write, which "
        "holds no other input then, and asks for the rows (every one must be on the "
        "screen), the box or the lack of a dialog in the same tmux command that writes; when it is not so not one byte goes in: refused E_TERM_SEEN, the lowest of all reasons. Without "
        "see nothing changes. A client sends it only when WELCOME offers term.see. expect.codes and expect.rank add to those "
        "of vector 53.",
        expect={"negotiation": neg, "codes": {"refused": TERM_SEE_REFUSED}, "rank": TERM_SEE_RANK[-1:],
                "screens": [{"note": what, "rows": rows, "see": sees[what][0], "sum": sums[what]} for what, rows in seen_screens]},
        model={"negotiate": {"serverProto": list(SERVER_PROTO), "serverFeats": see_feats, "serverMaxFrame": DEFAULT_MAX_FRAME}})
    v["frames"] = [fr("c2s", "HELLO", h), fr("s2c", "WELCOME", W(neg, {}))] + v["frames"]
    V.append(v)

    s = TermScript(*"ABCDEFGHI")
    for c in "ABCDEFGHI":
        s.open(1, conn=c)
    s.tin(1, 1, "k", b"a", see="panel", note="not a value of see")
    s.tin(1, 1, "m", b"\x1b[<0;5;6M", conn="B", see="box", note="only k and p are typed")
    s.tin(1, 1, "r", b"\x1b[?6c", conn="C", see="box")
    s.tin(1, 1, "k", b"1", conn="D", see="dialog", note="a dialog without its rows")
    s.tin(1, 1, "k", b"1", conn="E", see="dialog", saw="Do you want to proceed?", note="only letters, digits, a space, LF")
    s.tin(1, 1, "k", b"1", conn="F", see="box", saw="Bash command", note="the box has no rows")
    s.tin(1, 1, "k", b"1", conn="G", see="dialog", saw="\n".join("a" * 17), note="17 rows")
    s.tin(1, 1, "k", b"1", conn="H", see="dialog", saw="2 No", sum=sums["a command"].upper(), note="a sum is 64 digits, a to f small")
    s.tin(1, 1, "k", b"1", conn="I", see="none", sum=sums["a command"], note="a sum without a dialog")
    V.append(s.doc(
        "71-neg-term-pty-see", "term.see: another value of see, saw or sum, and see on a mouse event or a reply, end the connection",
        "The codec accepts the frames; the layer ends the connection with E_PROTO and writes nothing.",
        excerpt=True))

    # 65-69. feature rpc.cmd (batch B7)
    CMD_FEATS = [FEAT_RPC_CMD]

    def cmd_rpc(rid, tag, cmd, ms=10000, exp=None, blob=None, note=None):
        h_ = {"id": rid, "m": "exec", "tag": tag, "cmd": cmd, "ms": ms, "kind": "short"}
        if exp is not None:
            h_["exp"] = exp
        return fr("c2s", "RPC", h_, blob, note=note)

    def cmd_ok(rid, out=None):
        return fr("s2c", "RPCRES", {"id": rid, "ok": True, "rc": 0, "part": 0, "last": True}, out)

    def cmd_err(rid, code, **extra):
        return fr("s2c", "RPCRES", {"id": rid, "ok": False, "code": code, "part": 0, "last": True, **extra})

    def cmd_denied(rid, tag, cmd, stdin_len=0, exp=None):
        rule_ = rpc_check(tag, cmd, stdin_len, exp, NOW, CMD_FEATS)
        assert rule_ is not None, (tag, cmd)
        return cmd_err(rid, "E_DENIED", rule=rule_)

    fav_add, fav_remove = RPC_TEMPLATES["fav.write"]
    fav_move, save, logship = (RPC_TEMPLATES[t][0] for t in ("fav.move", "claudemd.save", "logship"))
    reads = {site: (tg, c) for tg, c, site in CMD_READS}
    sha_new, sha_old = hashlib.sha256(b"# new\n").hexdigest(), hashlib.sha256(b"# old\n").hexdigest()
    add_cashy = template_render(fav_add, Q1="'claude-server-cashy'")

    # 65. negotiation and reads
    h = hello(feats=("rpc.exec", "ev", "tx", "gzip", FEAT_IN_ONCE, FEAT_TERM_PTY, FEAT_RPC_CMD))
    neg = negotiate(h, server_feats=CMD_SERVER_FEATS)
    builders = [{"tag": tg, "cmd": c, "rule": rpc_check(tg, c, 0, None, NOW, CMD_FEATS), "site": site} for tg, c, site in CMD_READS]
    assert all(b["rule"] is None for b in builders), builders
    V.append(dict(
        id="65-rpc-cmd-read", spec="6.1, 6.2",
        title="rpc.cmd: negotiated, a read; the rules of every tag",
        description="A client sends a tag whose rule says `feature` only when WELCOME has rpc.cmd; without it the daemon refuses it "
                    "(expect.withoutFeature), logship too. expect.rules: the largest stdin and stdout in bytes, whether the command "
                    "must match a template (66), whether the header must carry `exp` (68). expect.builders: the reads as the app "
                    "renders them, each one allowed.",
        frames=[fr("c2s", "HELLO", h), fr("s2c", "WELCOME", W(neg, {})),
                cmd_rpc(1, *reads["ManifestCommands.readClosed"]), cmd_ok(1, b"\n__CR_CLOSED_END__\n"),
                cmd_rpc(2, *reads["TmuxManager.listSessionsCommand"]), cmd_ok(2, b"claude-server-cashy|1|0|1793980000|1793989000\n")],
        expect={"negotiation": neg, "rules": TAG_RULES, "builders": builders,
                "withoutFeature": {t: rpc_check(t, "true", 0, None, NOW, []) for t in sorted(RPC_TAGS)}},
        modelInput={"negotiate": {"serverProto": list(SERVER_PROTO), "serverFeats": CMD_SERVER_FEATS, "serverMaxFrame": DEFAULT_MAX_FRAME}},
    ))

    # 66. writes and their templates
    def md(path, new=sha_new, old=sha_old, tpl=save):
        return template_render(tpl, P=path, H1=new, H0=old)

    cases = [
        ("fav.write", add_cashy, None, "add"),
        ("fav.write", template_render(fav_remove, Q1="'claude-server-cashy'"), None, "remove"),
        ("fav.write", template_render(fav_add, Q1="'claude-server-ölo'\\''x'"), None, "a quote and diacritics"),
        ("fav.write", template_render(fav_add, Q1="'" + "'\\''" * 2 + "'"), None, "a name of two quotes"),
        ("fav.write", template_render(fav_add, Q1="'-n x$(id);`id`'"), None, "quoted text is only text"),
        ("fav.move", template_render(fav_move, Q1="'claude-server-a'", Q2="'claude-server-My Project'"), None, "move"),
        ("fav.move", template_render(fav_move, Q1="'a'", Q2="'a'"), None, "both names are the same"),
        ("claudemd.save", md("~/'claude-remote/CLAUDE.md'"), None, "the home directory"),
        ("claudemd.save", md("~/'CLAUDE.md'"), None, "right in the home directory"),
        ("claudemd.save", md("'/home/lucas/it'\\''s ö/CLAUDE.md'", old="-"), None, "no old file"),
        ("claudemd.save", md("'/x/CLAUDE.md'", new=sha_old), None, "old and new text are the same"),
        ("logship", template_render(logship, L="android-706cbd7b.log"), None, "append"),
        ("logship", template_render(logship, L="....log"), None, "three dots are a name"),
        ("logship", template_render(logship, L="a" * 64 + ".log"), None, "64 characters"),
        ("logship", template_render(logship, L="x.log.log"), None, "an id that ends in .log"),
        # refused
        ("fav.write", add_cashy + "; true", "template", "one more command"),
        ("fav.write", add_cashy + "\n", "template", "one more byte"),
        ("fav.write", " " + add_cashy, "template", "a byte in front"),
        ("fav.write", add_cashy[:-1], "template", "one byte less"),
        ("fav.write", add_cashy.replace("tail -n 500", "tail -n 501"), "template", "another byte"),
        ("fav.write", template_render(fav_add, Q1="$(id)"), "template", "a substitution in the hole"),
        ("fav.write", template_render(fav_add, Q1="\"a\""), "template", "double quotes"),
        ("fav.write", template_render(fav_add, Q1="a"), "template", "no quotes"),
        ("fav.write", template_render(fav_add, Q1="'a'b"), "template", "text behind the quotes"),
        ("fav.write", template_render(fav_add, Q1="'a''b'"), "template", "two strings"),
        ("fav.write", template_render(fav_add, Q1="'a';true;'b'"), "template", "a command between two strings"),
        ("fav.write", template_render(fav_add, Q1="'a\nb'"), "template", "a newline in the name"),
        ("fav.write", template_render(fav_add, Q1="'a\rb'"), "template", "a carriage return in the name"),
        ("fav.write", template_render(fav_add, Q1="'a'\\''b\nc'"), "template", "a newline behind a quote"),
        ("fav.write", template_render(fav_move, Q1="'a'", Q2="'b'"), "template", "the template of another tag"),
        ("fav.move", add_cashy, "template", "the template of another tag"),
        ("fav.write", "true", "template", "another command"),
        ("fav.write", template_render(fav_add, Q1="'claude-server-kill-session'"), "text:kill-session", "deny_scan goes first"),
        ("claudemd.save", md("'/x/notes.md'"), "template", "another file"),
        ("claudemd.save", md("'/x/CLAUDE.md/'"), "template", "a slash at the end"),
        ("claudemd.save", md("'/x/CLAUDE.md/y'"), "template", "a file in a folder of that name"),
        ("claudemd.save", md("'/x/MYCLAUDE.md'"), "template", "a longer name"),
        ("claudemd.save", md("'/x/'\\''CLAUDE.md'"), "template", "the name begins with a quote"),
        ("claudemd.save", md("'~/claude-remote/CLAUDE.md'"), "template", "a quoted ~/ is not the home directory"),
        ("claudemd.save", md("~'/x/CLAUDE.md'"), "template", "~ without its slash"),
        ("claudemd.save", md("~/x/CLAUDE.md"), "template", "no quotes"),
        ("claudemd.save", md("\"$HOME\"/'CLAUDE.md'"), "template", "a variable"),
        ("claudemd.save", md("'/x\n/CLAUDE.md'"), "template", "a newline in the path"),
        ("claudemd.save", md("'/x/CLAUDE.md'", new=sha_new.upper()), "template", "upper-case digits"),
        ("claudemd.save", md("'/x/CLAUDE.md'", new=sha_new[1:]), "template", "63 digits"),
        ("claudemd.save", md("'/x/CLAUDE.md'", new=sha_new + "0"), "template", "65 digits"),
        ("claudemd.save", md("'/x/CLAUDE.md'", new="-"), "template", "no new hash"),
        ("claudemd.save", md("'/x/CLAUDE.md'", old=""), "template", "an empty old hash"),
        ("claudemd.save", md("'/x/CLAUDE.md'", tpl=save.replace("{{H1}}", sha_old, 1)), "template", "two different new hashes"),
        ("logship", template_render(logship, L="../x.log"), "template", "a path"),
        ("logship", template_render(logship, L="...log"), "template", "the folder above"),
        ("logship", template_render(logship, L="..log"), "template", "the folder itself"),
        ("logship", template_render(logship, L=".log"), "template", "no id"),
        ("logship", template_render(logship, L="a" * 65 + ".log"), "template", "65 characters"),
        ("logship", template_render(logship, L="a b.log"), "template", "a space"),
        ("logship", template_render(logship, L="$(id).log"), "template", "a substitution"),
        ("logship", template_render(logship, L="ö.log"), "template", "not ASCII"),
        ("logship", template_render(logship, L="a.txt"), "template", "another extension"),
        ("logship", "cat", "template", "another command"),
        # an empty name
        ("fav.write", template_render(fav_add, Q1="''"), "template", "an empty name"),
        ("fav.write", template_render(fav_remove, Q1="''"), "template", "an empty name"),
        ("fav.move", template_render(fav_move, Q1="''", Q2="'b'"), "template", "an empty old name"),
        ("fav.move", template_render(fav_move, Q1="'a'", Q2="''"), "template", "an empty new name"),
    ]
    # Every hole with something else in place of its text, in front of it and behind it. Four characters are as long as the
    # next quoted string of the texts ('\r', and 'cd' in the move) and 64 as long as the next hash: a hole whose pattern
    # is not anchored to its start takes the length from there.
    for tg, tpl, good in [("fav.write", fav_add, {"Q1": "'ab'"}), ("fav.write", fav_remove, {"Q1": "'ab'"}),
                          ("fav.move", fav_move, {"Q1": "'ab'", "Q2": "'cd'"}),
                          ("claudemd.save", save, {"P": "'/x/CLAUDE.md'", "H1": sha_new, "H0": sha_old}),
                          ("logship", logship, {"L": "a.log"})]:
        assert rpc_check(tg, template_render(tpl, **good), 0, NOW + 5000, NOW, CMD_FEATS) is None, (tg, good)
        for hole, ok in good.items():
            for junk in ("$(x)", "a;id", "x|sh", "a\nid"):
                for text, where in ((junk, "instead of"), (junk + ok, "in front of"), (ok + junk, "behind")):
                    cases.append((tg, template_render(tpl, **{**good, hole: text}), "template", f"{junk!r} {where} {hole}"))
            cases.append((tg, template_render(tpl, **{**good, hole: ""}), "template", f"nothing instead of {hole}"))
    cases += [("claudemd.save", md("'/x/CLAUDE.md'", new="$(x)" * 16), "template", "a command as long as a hash"),
              ("claudemd.save", md("~/$(x)'x/CLAUDE.md'"), "template", "a command between ~/ and the quotes"),
              ("fav.move", template_render(fav_move, Q1="ab'", Q2="cd'"), "template", "no opening quotes"),
              ("claudemd.save", md("$(x)~/'x/CLAUDE.md'"), "template", "a command in front of ~/"),
              ("claudemd.save", md("a;id ~/'x/CLAUDE.md'"), "template", "a command in front of ~/")]
    # One other byte in front of the last hole, the length unchanged: the text between the holes is compared, not counted.
    for tg, tpl, good, was, now in [("fav.write", fav_add, {"Q1": "'ab'"}, "N=", "M="), ("fav.write", fav_remove, {"Q1": "'ab'"}, "N=", "M="),
                                    ("fav.move", fav_move, {"Q1": "'ab'", "Q2": "'cd'"}, "; N=", "; M="),
                                    ("claudemd.save", save, {"P": "'/x/CLAUDE.md'", "H1": sha_new, "H0": sha_old}, "mktemp", "mktemq"),
                                    ("logship", logship, {"L": "a.log"}, "logs", "logz")]:
        assert was in tpl[:tpl.rindex("{{")]
        cases.append((tg, template_render(tpl.replace(was, now, 1), **good), "template", "another byte in front of a hole"))
    for tg, c, rule, why in cases:
        got = rpc_check(tg, c, 0, NOW + 5000, NOW, CMD_FEATS)
        assert got == rule, (why, got, rule)
    ack = b"__CR_FAV_BEGIN__\nFAV claude-server-cashy\n\n__CR_FAV__ rc=0\n"
    V.append(dict(
        id="66-rpc-cmd-template", spec="6.2",
        title="rpc.cmd: a write runs only when every byte of its command matches the template",
        description="expect.templates: the texts, a hole is {{NAME}} (gen.py RPC_TEMPLATES says what each may hold; one that stands "
                    "twice holds the same text). Go and Kotlin MUST return exactly `rule` for every row of expect.cases (null = "
                    "allowed). A refused command never starts a process.",
        excerpt=True,
        frames=[cmd_rpc(80, "fav.write", add_cashy, ms=5000, exp=NOW + 5000), cmd_ok(80, ack),
                cmd_rpc(81, "fav.write", add_cashy + "; true", ms=5000, exp=NOW + 5000),
                cmd_denied(81, "fav.write", add_cashy + "; true", exp=NOW + 5000),
                cmd_rpc(82, "claudemd.save", md("~/'claude-remote/CLAUDE.md'"), exp=NOW + 10000, blob=b"# new\n"), cmd_ok(82)],
        expect={"templates": RPC_TEMPLATES,
                "cases": [{"tag": tg, "cmd": c, "rule": rule, "why": why} for tg, c, rule, why in cases]},
    ))

    # 67. stdin
    fill = {"fav.write": add_cashy, "fav.move": template_render(fav_move, Q1="'a'", Q2="'b'"),
            "claudemd.save": md("'/x/CLAUDE.md'"), "logship": template_render(logship, L="android-706cbd7b.log")}
    cases = [{"tag": t, "cmd": fill.get(t, "true"), "stdin": n,
              "rule": rpc_check(t, fill.get(t, "true"), n, NOW + 5000, NOW, CMD_FEATS)}
             for t in sorted(RPC_TAGS) for n in (0, TAG_RULES[t]["stdin"], TAG_RULES[t]["stdin"] + 1)]
    assert all((c["rule"] == "stdin") == (c["stdin"] > TAG_RULES[c["tag"]]["stdin"]) for c in cases)
    snap = reads["ManifestCommands.serverSnapshot"]
    V.append(dict(
        id="67-rpc-cmd-stdin", spec="6.2",
        title="rpc.cmd: stdin over the limit of the tag is refused",
        description="Most of the new tags take none, so a script on stdin never gets round deny_scan. An empty blob is no stdin: an "
                    "empty CLAUDE.md is saved with one. The older tags keep 256 KiB, where the rule `size` comes first.",
        excerpt=True,
        frames=[cmd_rpc(83, *snap, blob=b"x"), cmd_denied(83, *snap, stdin_len=1),
                cmd_rpc(84, "claudemd.save", md("'/x/CLAUDE.md'", new=hashlib.sha256(b"").hexdigest()), exp=NOW + 10000, blob=b""),
                cmd_ok(84)],
        expect={"cases": cases},
    ))

    # 68. exp
    exps = [None, NOW - 1, NOW, NOW + 1, NOW + 5000, NOW + RPC_EXP_AHEAD_MS, NOW + RPC_EXP_AHEAD_MS + 1]
    cases = [{"tag": t, "cmd": fill[t], "exp": e, "now": NOW, "rule": rpc_check(t, fill[t], 0, e, NOW, CMD_FEATS)}
             for t in RPC_WRITES for e in exps]
    cases += [{"tag": "closed.list", "cmd": "true", "exp": e, "now": NOW, "rule": rpc_check("closed.list", "true", 0, e, NOW, CMD_FEATS)}
              for e in exps]
    admit = [{"tag": t, "ms": ms, "exp": e, "now": NOW, "result": rpc_admit(t, ms, e, NOW)}
             for t in ("fav.write", "closed.list") for ms in (1000, 10000) for e in exps[1:-1]]
    V.append(dict(
        id="68-rpc-cmd-exp", spec="6.1, 6.2",
        title="rpc.cmd: a write carries exp; missing or too far ahead it is refused, late it is E_EXPIRED",
        description="exp is the daemon's clock in ms. Missing or more than 20 s ahead: E_DENIED exp. Then, under the lock that admits "
                    "the RPC: exp <= now is E_EXPIRED (nothing was started, and the client does not take another way), else ms becomes "
                    "min(ms, exp - now) and runs from there, not from the start of the process (expect.admit). Tags without the "
                    "rule ignore exp.",
        excerpt=True,
        frames=[cmd_rpc(85, "fav.write", add_cashy, ms=5000), cmd_denied(85, "fav.write", add_cashy),
                cmd_rpc(86, "fav.write", add_cashy, ms=5000, exp=NOW + RPC_EXP_AHEAD_MS + 1),
                cmd_denied(86, "fav.write", add_cashy, exp=NOW + RPC_EXP_AHEAD_MS + 1),
                cmd_rpc(87, "fav.write", add_cashy, ms=5000, exp=NOW - 1, note="held up on the way"), cmd_err(87, "E_EXPIRED"),
                cmd_rpc(88, "fav.write", add_cashy, ms=5000, exp=NOW + 5000), cmd_ok(88, ack)],
        expect={"cases": cases, "admit": admit},
    ))

    # 69. output
    V.append(dict(
        id="69-rpc-cmd-output", spec="6.1, 6.2",
        title="rpc.cmd: stdout over 128 KiB is E_OUTPUT",
        description="As in 40, with the limit of the tag: the child runs to its end, no piece of its output is sent. The tags of rpc.cmd "
                    "also answer E_OUTPUT when the daemon has no room for output once the command runs: E_BUSY always means that "
                    "nothing was started.",
        excerpt=True,
        frames=[cmd_rpc(89, *reads["CommandFetcher.SCAN_SCRIPT"]), cmd_err(89, "E_OUTPUT", rc=0)],
        expect={"stdoutLimit": TAG_RULES["cmds.list"]["stdout"],
                "ran": {"E_DENIED": False, "E_EXPIRED": False, "E_BUSY": False, "E_OUTPUT": True, "E_TIMEOUT": None}},
    ))

    for v in V:
        if any(f["type"] == "HELLO" for f in v["frames"]):
            v.setdefault("modelInput", {}).setdefault("negotiate", NEG_REF)
    return V


NEGATIVE = [
    # (id, title, raw bytes builder, decode kwargs, expected code)
    ("60-neg-term-pty-tout", "TOUT without tseq and without gen and o",
     lambda: MAGIC + encode("TOUT", {"sid": SID, "gen": 1}, b"x"), {"direction": "s2c", "excerpt": True}, "E_PROTO"),
    ("61-neg-term-pty-tin-blob", "TIN without a blob",
     lambda: MAGIC + encode("TIN", {"sid": SID, "gen": 1, "n": 1, "k": "k", "exp": EXP}), {"direction": "c2s", "excerpt": True}, "E_PROTO"),
    ("90-neg-frame-too-large", "Length field above maxFrame",
     lambda: MAGIC + struct.pack(">I", 2 << 20) + b"\x20\x01\x00\x00", {"direction": "s2c", "excerpt": True}, "E_FRAME"),
    ("91-neg-reserved-flags", "Reserved flag bits set",
     lambda: MAGIC + encode("PING", {"t": 1})[:5] + b"\x02" + encode("PING", {"t": 1})[6:], {"direction": "c2s", "excerpt": True}, "E_PROTO"),
    ("92-neg-unknown-core-type", "Unknown type below 0x80",
     lambda: MAGIC + struct.pack(">IBBH", 4, 0x7E, 0, 0), {"direction": "c2s", "excerpt": True}, "E_PROTO"),
    ("93-ext-type-ignored", "Unknown type in the extension range 0x80..0xFF is skipped",
     lambda: MAGIC + struct.pack(">IBBH", 6, 0x90, 0, 2) + b"{}" + encode("PING", {"t": 7}), {"direction": "c2s", "excerpt": True}, None),
    ("94-neg-no-magic", "No magic within 64 KiB (crd missing: shell printed 'command not found')",
     lambda: b"sh: 1: crd: not found\n", {"direction": "s2c", "skip_junk": True}, "E_NO_DAEMON"),
    ("95-neg-missing-field", "EV without seq",
     lambda: MAGIC + encode("EV", {"st": "ev", "ep": EP}, b"x"), {"direction": "s2c", "excerpt": True}, "E_PROTO"),
    ("96-neg-wrong-direction", "A server-to-client type (TX) in the client's stream",
     lambda: MAGIC + encode("TX", {"wid": "w", "u": "u", "f": 0, "o": 1, "enc": "none"}, b"x"), {"direction": "c2s", "excerpt": True}, "E_PROTO"),
    ("97-neg-blob-on-blobless-type", "PING with the blob flag and bytes",
     lambda: MAGIC + struct.pack(">IBBH", 4 + 7 + 1, 0x04, 0x01, 7) + b'{"t":1}' + b"z", {"direction": "c2s", "excerpt": True}, "E_PROTO"),
    ("98-neg-field-type", "EV with seq as a string",
     lambda: MAGIC + encode("EV", {"st": "ev", "ep": EP, "seq": "5"}, b"x"), {"direction": "s2c", "excerpt": True}, "E_PROTO"),
    ("99-neg-first-not-hello", "Client stream whose first frame is not HELLO",
     lambda: MAGIC + encode("PING", {"t": 1}), {"direction": "c2s"}, "E_PROTO"),
]

BLOB_TEXT_MAX = 4096  # blobText is recorded only for small UTF-8 blobs (keeps the files readable)


def stream_key(f):
    return f.get("conn", "A") + "/" + f["dir"]


def materialize(v):
    raws, order = {}, []
    out_frames = []
    for f in v["frames"]:
        b = encode(f["type"], f["header"], f.get("blob"))
        d = {"conn": f.get("conn", "A"), "dir": f["dir"], "hex": b.hex(), "type": CODE[f["type"]], "typeName": f["type"],
             "header": f["header"]}
        if "blob" in f:
            d["blobHex"] = f["blob"].hex()
            if len(f["blob"]) <= BLOB_TEXT_MAX:
                try:
                    d["blobText"] = f["blob"].decode("utf-8")
                except UnicodeDecodeError:
                    pass
        if "note" in f:
            d["note"] = f["note"]
        out_frames.append(d)
        k = stream_key(f)
        if k not in raws:
            raws[k] = MAGIC
            order.append(k)
        raws[k] += b
    streams = []
    for k in order:
        conn, direction = k.split("/")
        junk = v.get("junk", {}).get(k, "").encode()
        s = {"conn": conn, "dir": direction, "excerpt": bool(v.get("excerpt", False)),
             "maxFrame": v.get("maxFrame", DEFAULT_MAX_FRAME), "hex": (junk + raws[k]).hex()}
        if junk:
            s["junkHex"] = junk.hex()
        streams.append(s)
    doc = {"id": v["id"], "title": v["title"], "spec": v["spec"], "description": v["description"],
           "framing": "every frame: u32be len | u8 type | u8 flags | u16be hlen | header JSON | blob; each (conn, dir) "
                      "stream starts with the 8-byte magic",
           "frames": out_frames, "streams": streams, "expect": v["expect"]}
    if "modelInput" in v:
        doc["modelInput"] = v["modelInput"]
    return doc


def verify(doc):
    """Re-decode every stream; it must reproduce that (conn, dir)'s frames (header, blob, type) exactly."""
    for s in doc["streams"]:
        raw = bytes.fromhex(s["hex"])
        skip = "junkHex" in s
        got = decode_stream(raw, s["dir"], max_frame=s["maxFrame"], excerpt=s["excerpt"], skip_junk=skip)
        if skip and got["junkSkipped"] != len(bytes.fromhex(s["junkHex"])):
            raise AssertionError(doc["id"] + ": junk length")
        mine = [f for f in doc["frames"] if f["conn"] == s["conn"] and f["dir"] == s["dir"]]
        if len(got["frames"]) != len(mine):
            raise AssertionError(f"{doc['id']} {s['conn']}/{s['dir']}: {len(got['frames'])} frames decoded, {len(mine)} recorded")
        for g, r in zip(got["frames"], mine):
            if g["typeName"] != r["typeName"] or g["header"] != r["header"] or g.get("blobHex") != r.get("blobHex"):
                raise AssertionError(f"{doc['id']}: frame mismatch {g} vs {r}")
            if encode(r["typeName"], r["header"], bytes.fromhex(r["blobHex"]) if "blobHex" in r else None).hex() != r["hex"]:
                raise AssertionError(f"{doc['id']}: re-encode differs")
            if len(bytes.fromhex(r["hex"])) - 4 > s["maxFrame"]:
                raise AssertionError(f"{doc['id']}: frame above maxFrame")


def negative_docs():
    docs = []
    for vid, title, build, kw, code in NEGATIVE:
        raw = build()
        try:
            got = decode_stream(raw, **kw)
            err = None
            decoded = [{"typeName": f.get("typeName"), "header": f.get("header"), "ignored": f.get("ignored", False)} for f in got["frames"]]
        except ProtoError as e:
            err, decoded = e.code, None
        if err != code:
            raise AssertionError(f"{vid}: expected {code}, got {err}")
        docs.append({"id": vid, "title": title, "spec": "3.1, 3.2", "streamHex": raw.hex(),
                     "description": "Receiver behaviour on a malformed or foreign stream.",
                     "expect": {"error": code, "decoded": decoded}, "decodeOptions": kw})
    return docs


def main():
    check_only = "--check" in sys.argv[1:]
    docs = sorted([materialize(v) for v in build_vectors()] + negative_docs(), key=lambda d: d["id"])
    for d in docs:
        if "frames" in d:
            verify(d)
    if check_only:
        bad = 0
        if open(MARKS_GO, encoding="utf-8").read() != marks_go():
            print("MISMATCH", MARKS_GO); bad += 1
        for d in docs:
            p = os.path.join(HERE, d["id"] + ".json")
            on_disk = json.load(open(p, encoding="utf-8")) if os.path.exists(p) else None
            if on_disk != d:
                print("MISMATCH", d["id"]); bad += 1
        known = {d["id"] + ".json" for d in docs} | {"index.json"}
        for name in sorted(os.listdir(HERE)):
            if name.endswith(".json") and name not in known:
                print("STALE FILE", name); bad += 1
        print(f"checked {len(docs)} vectors, {bad} mismatches")
        return 1 if bad else 0
    with open(MARKS_GO, "w", encoding="utf-8") as f:
        f.write(marks_go())
    for d in docs:
        with open(os.path.join(HERE, d["id"] + ".json"), "w", encoding="utf-8") as f:
            json.dump(d, f, ensure_ascii=False, indent=2, sort_keys=False)
            f.write("\n")
    index = [{"id": d["id"], "title": d["title"], "spec": d["spec"], "frames": len(d.get("frames", [])),
              "expectError": d["expect"].get("error") if "error" in d["expect"] else None} for d in docs]
    with open(os.path.join(HERE, "index.json"), "w", encoding="utf-8") as f:
        json.dump({"protocol": "CRP/1", "revision": 2, "magicHex": MAGIC.hex(), "generator": "gen.py", "count": len(docs),
                   "vectors": index}, f, ensure_ascii=False, indent=2)
        f.write("\n")
    # read back what was written and verify it again
    for d in docs:
        back = json.load(open(os.path.join(HERE, d["id"] + ".json"), encoding="utf-8"))
        if back != d:
            raise AssertionError("write/read mismatch " + d["id"])
        if "frames" in back:
            verify(back)
    print(f"wrote and verified {len(docs)} vectors ({sum(1 for d in docs if 'frames' in d)} positive, "
          f"{sum(1 for d in docs if 'frames' not in d)} negative) in {HERE}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
