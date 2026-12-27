"""Jarvis F5f: another session moves to another account, its conversation kept (contract A, the server's half).

Lukáš 2026-12-07: "potřebuju, aby to Jarvis mohl vyřešit sám." Only the APP switches (V1 a): it owns the tab, its
storage and the manifest push, and the respawn under the new CLAUDE_CONFIG_DIR with `--resume`. The server decides,
asks and checks. `jarvisops` (cr-sessions switch-account) writes the request after its checks; `SwitchWorker` in
jarvis-d reads the answer, checks the PROCESS, and only then queues the session's fixed "pokračuj" and tells Lukáš.

Contract A (01-dodatek-po-kritice.md, word for word on both sides; golden files in fixtures/session-switch/):
  `<state>/session-switch/` (700, files 600, tmp + rename)
  A1 request `<id>.json`, id `sw-<UTC YYYYMMDDTHHMMSS>-<4hex>`:
     {"v":1,"id","at","expires":at+10min,"tmux","claudeSessionId","from","to","why","ops":"x-…|null"}
     `ops` = the id of the action in `ops/ledger.jsonl` (logged there BEFORE the file is written).
  A2 the app claims it in one shell on the server (now < expires, the ops id in the ledger) by `mv <id>.json
     <id>.taken`; its answer is `<id>.result.json` {"id","tmux","to","by":"app:<installId>","at","ok":true|false|null,
     "error"}.
     V1 (the claim in two steps): right before the respawn, in the switch's own shell, the app moves `mv -n <id>.taken
     <id>.running`; `.taken` gone = jarvis-d decided the request, nothing runs. jarvis-d never removes a `.running` nor
     calls it lost before its result: the process decides, and it goes with the result (with `.taken`) or once
     jarvis-d decided the request (G4 N6).
  A3 busy and every refusal of the app before the respawn is NO result: the app moves `.taken` back to `.json`. Final
     are only ok:true, ok:false (mismatch, nologin, notallowed, a failed respawn) and ok:null (the end of the run not
     seen). A `.taken` without a result 10 min after we first saw it: the process decides, and Lukáš hears a sentence.
  A4 results stay 24 h (the other clients align their tabs by them); jarvis-d removes older ones.
  A5 an older app does not know the directory: the request expires and Lukáš hears that no device took it.
  A6 one open request per tmux name (`pending_for`, under `lock`).

Everything in the directory is data written by some process of this uid: a file whose id has no `switch-request` in
the ops ledger is foreign; jarvis-d removes a foreign open request and tells Lukáš once, and never acts on it.
"""
import contextlib
import datetime
import fcntl
import json
import os
import re
import secrets

import jarvislib as J

DIR = "session-switch"
REQ_ID_RE = re.compile(r"sw-\d{8}T\d{6}-[0-9a-f]{4}")
REQUEST_KEYS = ("v", "id", "at", "expires", "tmux", "claudeSessionId", "from", "to", "why", "ops")
RESULT_KEYS = ("id", "tmux", "to", "by", "at", "ok", "error")
REQUEST_TTL_MS = 10 * 60 * 1000
# A3: a claim without an answer this long after jarvis-d first saw it: the process decides
TAKEN_WAIT_MS = 10 * 60 * 1000
# after an answer (or a claim that never answered) the process must show the new account within this long
VERIFY_MS = 3 * 60 * 1000
# C6 a: the fixed "pokračuj" may be pasted over the old limit mark (the respawned session still carries it until it
# answers once) only within this long after the switch was verified
DELIVER_MS = 15 * 60 * 1000
KEEP_MS = 24 * 3600 * 1000
# S15: the app's own temp file of an answer (`.sw-<id>.result.tmp`) left by a run that died
APP_TMP_MS = 10 * 60 * 1000
# S10: the most of the ops ledger one tick reads (the ledger itself rotates at 2 MB)
LEDGER_READ_MAX = 8 * 1024 * 1024
# C5
COOLDOWN_MS = 2 * 3600 * 1000
RELAPSE_MS = 30 * 60 * 1000
PER_CONFIRM = 5
PER_DAY = 20
WHY_MAX = 200
# V5 + G3: one `jsay` line of Lukáš's at most this long (jarvisalert.TEXT_MAX); the phone shows only the last line, so
# a report is one line, and only one that does not fit goes in more lines, never cut
SAY_MAX = 400
# K3: a request file renamed again after its own write (tmp + rename) = the app took it and gave it back; the
# directory's mtime and the file's ctime of one rename may differ by a clock tick
RENAMED_NS = 1_000_000_000
RENAME_SKEW_NS = 20_000_000

# C6 a: the session's instruction after a verified switch. Fixed text (Lukáš approves it before merge); only the
# account and the code's own reason go in, never Jarvis's text.
PROMPT_TEXT = ("Jarvis tuhle session přesunul na účet {to}, protože {why}. Pokud ti běžel workflow, restart ho ukončil: "
               "zkus ho navázat přes resumeFromRunId; když to nepůjde, vezmi hotové výsledky z jeho journal.jsonl a "
               "pokračuj od prvního nehotového kroku. Jinak pokračuj, kde jsi skončil.")
# the contract's error codes (02-dodatek: `error` = "<code>" or "<code>: <detail>") in Lukáš's words; anything else is
# quoted escaped
ERROR_CZ = {"nologin": "cílový účet není přihlášený",
            "mismatch": "běžící session nesedí s tabem aplikace (režim, model nebo konverzace)",
            "notallowed": "cílový účet není mezi povolenými účty složky",
            "respawnfail": "restart session se nepovedl",
            "typefail": "session po restartu nenaběhla",
            "transcript": "konverzaci session jsem na cílovém účtu nenašel, nic jsem nespustil",
            "unknown": "nevím, jestli proběhl"}
MISMATCH_CZ = "běžící session nesedí s tabem aplikace"
# keyed by the detail's first word (`mode <class>`, `model <m>`)
MISMATCH_DETAIL_CZ = {"conversation": "v session běží jiná konverzace", "panes": "session má víc panelů",
                      "flags": "session běží s jinými oprávněními", "mode": "session běží v jiném režimu",
                      "model": "session běží s jiným modelem"}
# V7 + G4 N7: `notallowed: <detail>` by the app's exact detail (SessionSwitch.notAllowed); any other detail or none =
# ERROR_CZ["notallowed"]
NOTALLOWED_PROD = "{short} je PROD/DB-/deploy/Proxmox session, tu nikdy nepřesouvám"
NOTALLOWED_LOCAL = "{short} běží na lokálním modelu, účet se tam nepřepíná"
# S1: the warning of a switch that stops a session's workflow and processes (said before and after)
WARN_BEFORE = "restart ukončí workflow a procesy, které v {short} běží"
WARN_AFTER = "Restart ukončil workflow a procesy, které v {short} běžely."


def new_id(ms, used=()):
    """F5m: the app takes exactly 4 hex digits here (SessionSwitch.ID), so an id in use is drawn again, not made longer
    as the other ids."""
    t = datetime.datetime.fromtimestamp(ms / 1000, datetime.timezone.utc).strftime("%Y%m%dT%H%M%S")
    while True:
        rid = f"sw-{t}-{secrets.token_hex(2)}"
        if rid not in used:
            return rid


def sdir(env):
    return env.path(DIR)


def ensure(env):
    d = sdir(env)
    os.makedirs(d, mode=0o700, exist_ok=True)
    os.chmod(d, 0o700)
    return d


@contextlib.contextmanager
def lock(env):
    """A6: the check "no open request for this name" and the write go under one lock (two runners never both pass)."""
    d = ensure(env)
    with open(os.path.join(d, ".lock"), "a+") as f:
        fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        try:
            yield
        finally:
            fcntl.flock(f.fileno(), fcntl.LOCK_UN)


def request_text(req):
    """The request as it is written: one line, the contract's key order, compact, UTF-8 (the golden file)."""
    return json.dumps({k: req.get(k) for k in REQUEST_KEYS}, ensure_ascii=False, separators=(",", ":")) + "\n"


def build_request(rid, at, tmux, sid, frm, to, why, ops):
    return {"v": 1, "id": rid, "at": at, "expires": at + REQUEST_TTL_MS, "tmux": tmux, "claudeSessionId": sid,
            "from": frm, "to": to, "why": J.safe_text(why, WHY_MAX) or None, "ops": ops}


def path(env, rid, suffix):
    return os.path.join(sdir(env), f"{rid}.{suffix}")


def listing(env):
    """{id: set of suffixes ("json", "taken", "running", "result.json")} of the files that follow the contract's
    names."""
    out = {}
    try:
        names = os.listdir(sdir(env))
    except OSError:
        return out
    for n in names:
        for suf in ("result.json", "json", "taken", "running"):
            if n.endswith("." + suf) and REQ_ID_RE.fullmatch(n[:-len(suf) - 1]):
                out.setdefault(n[:-len(suf) - 1], set()).add(suf)
                break
    return out


def read_request(env, rid, suffix="json"):
    d = J.read_json(path(env, rid, suffix), max_bytes=65536)
    return d if isinstance(d, dict) and d.get("id") == rid else None


def read_result(env, rid):
    d = J.read_json(path(env, rid, "result.json"), max_bytes=65536)
    if not isinstance(d, dict) or d.get("id") != rid:
        return None
    ok = d.get("ok")
    return {"id": rid, "tmux": d.get("tmux") if isinstance(d.get("tmux"), str) else None,
            "to": d.get("to") if isinstance(d.get("to"), str) else None,
            "by": str(d.get("by") or "")[:80], "at": J._int(d.get("at")),
            "ok": ok if ok in (True, False) else None, "error": str(d.get("error") or "")[:60] or None}


def pending_for(env, name, now, undone=()):
    """A6: the id of an open request for `name`, or None. Open is an unexpired `.json`, a `.taken` without its result,
    and (S6) every id of `undone` (the name's requests in the ops ledger without their `switch-done`) that is not an
    expired unclaimed `.json` alone: an answer jarvis-d has not read yet, a claim it called lost and still checks,
    a `.running` jarvis-d has not decided yet (V1)."""
    files = listing(env)
    for rid, sufs in sorted(files.items()):
        if "result.json" in sufs:
            continue
        if "taken" in sufs:
            r = read_request(env, rid, "taken")
            if r and r.get("tmux") == name:
                return rid
        if "json" in sufs:
            r = read_request(env, rid)
            if r and r.get("tmux") == name and now < J._int(r.get("expires")):
                return rid
    for rid in sorted(undone or ()):
        if files.get(rid) != {"json"}:  # an unclaimed `.json` past `expires` nobody may take any more (A6)
            return rid
    return None


def write_request(env, req):
    """Under lock(). tmp + rename, 600."""
    ensure(env)
    J.atomic_write(path(env, req["id"], "json"), request_text(req))


def unlink(env, rid, suffix):
    """True when this call removed the file (S9: False = it was gone, e.g. the app's `mv` won)."""
    try:
        os.unlink(path(env, rid, suffix))
        return True
    except OSError:
        return False


def error_cz(err, short=""):
    """The app's `error` (`<code>` or `<code>: <detail>`, the code is the first token before `:`) in Lukáš's words;
    `short` = the session's short name (V7: a `notallowed` detail names it)."""
    if not err:
        return "aplikace nenapsala proč"
    code, _, detail = err.partition(":")
    code, detail = code.strip(), " ".join(detail.split())
    if code not in ERROR_CZ:
        return f"aplikace hlásí «{J.safe_text(err, 60)}»"
    if code == "mismatch" and detail:
        cz = MISMATCH_DETAIL_CZ.get(detail.split()[0])
        return f"{MISMATCH_CZ}: {cz}" if cz else f"{MISMATCH_CZ} ({J.safe_text(detail, 40)})"
    if code == "notallowed" and detail == "PROD/DB-/deploy/Proxmox session":  # G4 N7: the app's exact strings
        return NOTALLOWED_PROD.format(short=short)
    if code == "notallowed" and detail == "a local-model session has no account to move":
        return NOTALLOWED_LOCAL.format(short=short)
    return ERROR_CZ[code]


def prompt_text(to, why):
    return PROMPT_TEXT.format(to=to, why=why)


# ---------------------------------------------------------------------------------------------------------- the process

def running_on(env, s, sid):
    """(slot, resumed): the account the session's live claude runs on (its CLAUDE_CONFIG_DIR) and whether it was
    started with `--resume <sid>`; (None, False) when no claude runs under its pane (C6)."""
    import jarvisops as JO
    s = s or {}
    pid = s.get("pid")
    if not pid or not (s.get("verified") or s.get("noRegistry")) or s.get("state") in ("dead", "missing", "gone"):
        return None, False
    slot = JO.slot_from_environ(env, env.proc_environ(pid))
    argv = env.proc_cmdline(pid) or []
    resumed = bool(sid) and any((a == "--resume" and i + 1 < len(argv) and argv[i + 1] == sid) or a == f"--resume={sid}"
                                for i, a in enumerate(argv))
    return slot, resumed


# ---------------------------------------------------------------------------------------------------------- jarvis-d

class SwitchWorker:
    """jarvis-d's half (C6, A3-A5). Its state rides in d-state.json `sw`: per request its ledger line (`e`), what was
    seen (claimed, given back, verifying since) and which ids are final; `led` = how far it read the ops ledger (S10:
    each tick reads only the new lines, so a request it knows never turns "foreign" because the ledger grew)."""

    def __init__(self, env, state=None, mail=None, log=None):
        import jarvismail as M
        self.env = env
        self.M = M
        self.mail = mail or M.Mail(env)
        self.log = log or (lambda msg: None)
        st = state if isinstance(state, dict) else {}
        self.s = {"req": st.get("req") if isinstance(st.get("req"), dict) else {},
                  "foreign": st.get("foreign") if isinstance(st.get("foreign"), dict) else {},
                  "led": st.get("led") if isinstance(st.get("led"), dict) else {}}

    @property
    def state(self):
        return self.s

    def ops(self):
        import jarvisops as JO
        return JO.Ops(self.env, mail=self.mail)

    def tick(self, sessions, now, usage=None):
        """One pass. True when the state changed (d-state.json to write)."""
        if not os.path.isdir(sdir(self.env)) and not self.s["req"]:
            return False  # never used: no directory from the daemon's tick
        before = json.dumps(self.s, sort_keys=True)
        files = listing(self.env)  # before the ledger: a request written meanwhile has its ledger line already
        self._read_ledger(now)
        reqs = {rid: st["e"] for rid, st in self.s["req"].items() if isinstance(st.get("e"), dict)}
        self._foreign(files, reqs, now)
        for rid, e in sorted(reqs.items()):
            st = self.s["req"][rid]
            if st.get("final"):
                continue
            try:
                self._one(rid, e, st, files.get(rid, set()), sessions or {}, now, usage)
            except Exception as ex:  # noqa: BLE001  one bad request must not stop the others
                self.log(f"switch {rid}: {type(ex).__name__}: {ex}"[:300])
        self._tell(reqs, now, usage)
        self._prune(files, reqs, now)
        return json.dumps(self.s, sort_keys=True) != before

    def _read_ledger(self, now):
        """S10: the ops ledger's lines written since the last tick (the whole file again after its rotation or a lost
        state). `switch-request` lines younger than a day go into the state; `switch-done` and `switch-told` lines
        are adopted (S7: after a crash between the ledger and d-state.json nothing is done or said twice)."""
        p = os.path.join(self.ops().dir, "ledger.jsonl")
        led = self.s["led"]
        try:
            with open(p, "rb") as f:
                size = os.fstat(f.fileno()).st_size
                ino = os.fstat(f.fileno()).st_ino
                pos = J._int(led.get("pos")) or 0
                if led.get("ino") != ino or size < pos:
                    pos = 0
                cut = size - pos > LEDGER_READ_MAX
                if cut:
                    pos = size - LEDGER_READ_MAX
                f.seek(pos)
                raw = f.read(size - pos)
        except OSError:
            return
        if cut:
            nl = raw.find(b"\n")
            pos, raw = (pos + nl + 1, raw[nl + 1:]) if nl >= 0 else (size, b"")
        end = raw.rfind(b"\n")
        self.s["led"] = {"ino": ino, "pos": pos + end + 1}
        for line in raw[:end + 1].decode("utf-8", "replace").splitlines():
            try:
                d = json.loads(line)
            except ValueError:
                continue
            if not isinstance(d, dict) or not str(d.get("ev", "")).startswith("switch-"):
                continue
            ev, sw, at = d["ev"], str(d.get("sw")), J._int(d.get("at")) or 0
            if ev == "switch-request" and REQ_ID_RE.fullmatch(sw) and now - at <= KEEP_MS + 3600 * 1000:
                st = self.s["req"].setdefault(sw, {"ops": d.get("id"), "at": at})
                st.setdefault("e", d)
            elif ev == "switch-done" and sw in self.s["req"] and not self.s["req"][sw].get("final"):
                st = self.s["req"][sw]
                st.update({k: v for k, v in d.items() if k not in ("ev", "sw", "at", "outcome")},
                          final=d.get("outcome"), finalAt=at)
                st.pop("verify", None)
            elif ev == "switch-told":
                for st in self.s["req"].values():
                    if st.get("ops") == d.get("id") and st.get("final"):
                        st["told"] = True

    def _one(self, rid, e, st, sufs, sessions, now, usage):
        name = e.get("name")
        if not st.get("verify"):
            res = read_result(self.env, rid) if "result.json" in sufs else None
            if res is not None and res["tmux"] not in (None, name):
                res = None  # an answer about another session is no answer to this request
            if res is not None:
                with self.ops().lock():
                    self.ops().log("switch-result", sw=rid, name=name, ok=res["ok"], by=res["by"], error=res["error"])
                unlink(self.env, rid, "taken")
                unlink(self.env, rid, "running")  # V1: the second claim goes with its result
                if res["ok"] is False:
                    self._final(rid, st, "failed", now, error=res["error"])
                    return
                st["verify"] = {"since": now, "ok": res["ok"]}
            elif "running" in sufs:
                # V1: the app started the respawn and has not answered yet: never lost, never removed; the process
                # decides (its result, if it comes meanwhile, is read first)
                st["runningAt"] = st.get("runningAt") or now
                slot, resumed = running_on(self.env, sessions.get(name) or {}, e.get("sid"))
                if slot == e.get("to") and resumed:
                    self._switched(rid, e, st, now)
                elif now - st["runningAt"] > VERIFY_MS:
                    self._final(rid, st, "unverified", now, seen=slot if slot else None, running=True)
                return
            elif "taken" in sufs:
                st["takenAt"] = st.get("takenAt") or now
                st["wasTaken"] = True
                # A3 + S8: a claim without an answer is decided by the process 10 min after it was first seen, and
                # at the latest VERIFY_MS after the request expired (the app never gives a `.taken` back after that)
                if now - st["takenAt"] <= TAKEN_WAIT_MS and now <= (J._int(e.get("expires")) or 0) + VERIFY_MS:
                    return
                if not unlink(self.env, rid, "taken"):
                    return  # V1: the app's second claim (`.taken` → `.running`) won the race; it is no lost claim
                with self.ops().lock():
                    self.ops().log("switch-lost", sw=rid, name=name)
                st["verify"] = {"since": now, "ok": None, "lost": True}
            elif "json" in sufs:
                if st.get("takenAt"):
                    st["takenAt"] = None  # the app gave it back (busy): it may be claimed again
                try:
                    f, d = os.stat(path(self.env, rid, "json")), os.stat(sdir(self.env))
                except OSError:
                    f = d = None
                if f is not None:
                    # G4 N5 + K3: the app's claim and give-back are two renames; a rename changes the file's ctime
                    # (never its mtime) and, at the same moment, the directory's mtime. A ctime past our own write
                    # (RENAMED_NS after the mtime, or another than jarvis-d saw before) is a claim only when the
                    # directory changed with it: a chmod, a chown or a link changes the file alone.
                    later = f.st_ctime_ns - f.st_mtime_ns >= RENAMED_NS or st.get("jsonCtime") not in (
                        None, f.st_ctime_ns)
                    if later and d.st_mtime_ns >= f.st_ctime_ns - RENAME_SKEW_NS:
                        st["wasTaken"] = True
                    st["jsonCtime"] = f.st_ctime_ns
                if now > J._int(e.get("expires")):
                    if not unlink(self.env, rid, "json"):
                        return  # S9: the app's `mv` won the race; its claim or its answer decides
                    self._final(rid, st, "busy" if st.get("wasTaken") else "expired", now)
                return
            else:
                # nothing on disk and no answer: after the claim's own time the process decides
                if now <= J._int(e.get("expires")) + TAKEN_WAIT_MS:
                    return
                st["verify"] = {"since": now, "ok": None, "lost": True}
        v = st["verify"]
        s = sessions.get(name) or {}
        slot, resumed = running_on(self.env, s, e.get("sid"))
        if slot == e.get("to") and resumed:
            self._switched(rid, e, st, now)
        elif (v.get("lost") and slot and slot == e.get("frm")) or now - J._int(v.get("since")) > VERIFY_MS:
            # S8: a lost claim whose session still runs on its old account is decided at once
            self._final(rid, st, "unverified", now, seen=slot if slot else None, lost=True if v.get("lost") else None)

    def _switched(self, rid, e, st, now):
        """C6: verified by the process. b) first (S3): a queued `cr-mail resume … --after limit` of the same session
        goes (it would say "pokračuj" a second time at the reset, and it must not count against the instruction);
        a) the fixed "pokračuj", written here (never `send_auto`: no Jarvis pane in jarvis-d), pasted over the limit
        marks older than this verification (S5) only within DELIVER_MS; the session's unanswered mail queued before
        the switch was asked for does not stop it."""
        import jarvisops as JO
        name = e.get("name")
        why = e.get("pwhy") or f"účet {JO.acct_say(e.get('frm'))} došel"
        cancelled = self.mail.cancel_resume(name, "switched")
        rec, err = self.mail.queue_switch(name, prompt_text(JO.acct_say(e.get("to")), why), rid,
                                          now + DELIVER_MS, verified_at=now, since=J._int(e.get("at")) or 0)
        self._final(rid, st, "switched", now, mail=rec["id"] if rec else None, mailError=err,
                    cancelled=cancelled or None)

    def _final(self, rid, st, outcome, now, **kw):
        st.update(final=outcome, finalAt=now, **{k: v for k, v in kw.items() if v is not None})
        st.pop("verify", None)
        unlink(self.env, rid, "running")  # G4 N6: decided; the app never reads it after its respawn started
        with self.ops().lock():
            self.ops().log("switch-done", sw=rid, outcome=outcome, **{k: v for k, v in kw.items() if v is not None})

    # ------------------------------------------------------------------ Lukáš's sentences

    def _tell(self, reqs, now, usage):
        """One `jsay` line per action (ops id) once all its requests are final (C6 c, A5); more lines only when one
    would be longer than SAY_MAX (V5)."""
        import jarvisalert as JA
        import jarvisops as JO
        groups = {}
        for rid, e in reqs.items():
            groups.setdefault(e.get("id"), []).append((rid, e))
        for xid, items in sorted(groups.items(), key=lambda kv: kv[0] or ""):
            sts = [self.s["req"].get(rid) or {} for rid, _ in items]
            if not all(s.get("final") for s in sts) or all(s.get("told") for s in sts):
                continue
            lines = sentences([(e, st) for (_, e), st in zip(items, sts)], usage, self.env, JO)
            name = items[0][1].get("name") if len(items) == 1 else None
            for text in lines:  # V5: rather more lines than a session's result cut off
                JA.AlertFile(self.env).write(JA.alert_line(JA.new_id("a", now), "jsay", now, text, name))
            for st in sts:
                st["told"] = True
            with self.ops().lock():
                self.ops().log("switch-told", id=xid, message=" ".join(lines)[:2000])

    # ------------------------------------------------------------------ foreign files, pruning

    def _foreign(self, files, reqs, now):
        """C6 + S10: a request or an answer whose id jarvis-d never wrote goes (an answer would align the other
        clients' tabs); Lukáš hears it once per id."""
        import jarvisalert as JA
        for rid, sufs in sorted(files.items()):
            if rid in reqs:
                continue
            told = rid in self.s["foreign"]
            r = {} if told else (read_request(self.env, rid, "json") or read_request(self.env, rid, "taken")
                                 or read_request(self.env, rid, "running") or read_result(self.env, rid) or {})
            for suf in ("json", "result.json"):
                if suf in sufs:
                    unlink(self.env, rid, suf)  # nobody takes a request we never wrote, nobody aligns by its answer
            if told:
                continue
            self.s["foreign"][rid] = now
            short = J.short_name(r["tmux"]) if isinstance(r.get("tmux"), str) else "neznámá session"
            JA.AlertFile(self.env).write(JA.alert_line(
                JA.new_id("a", now), "jsay", now,
                f"Do přesunů účtů zapsal někdo jiný než já ({short}). Nic jsem podle toho nedělal, zkontroluj to.",
                r.get("tmux") if isinstance(r.get("tmux"), str) else None))
            with self.ops().lock():
                self.ops().log("switch-foreign", sw=rid, files=",".join(sorted(sufs)))

    def _prune(self, files, reqs, now):
        """A4: answers and leftovers older than 24 h go (ok:true ones serve the other clients until then); our own
        temp files after an hour, the app's `.sw-….result.tmp` after 10 minutes (S15)."""
        d = sdir(self.env)
        for rid, sufs in files.items():
            for suf in sufs:
                p = path(self.env, rid, suf)
                try:
                    if now - os.stat(p).st_mtime * 1000 > KEEP_MS:
                        os.unlink(p)
                except OSError:
                    pass
        try:
            for n in os.listdir(d):
                if n.startswith(".tmp."):
                    keep = 3600 * 1000
                elif n.startswith(".sw-") and n.endswith(".result.tmp"):
                    keep = APP_TMP_MS
                else:
                    continue
                p = os.path.join(d, n)
                if now - os.stat(p).st_mtime * 1000 > keep:
                    os.unlink(p)
        except OSError:
            pass
        for k in [k for k, v in self.s["req"].items() if now - J._int(v.get("at")) > KEEP_MS + 2 * 3600 * 1000]:
            del self.s["req"][k]
        for k in [k for k, v in self.s["foreign"].items() if now - J._int(v) > KEEP_MS + 2 * 3600 * 1000]:
            del self.s["foreign"][k]


def sentences(items, usage, env, JO):
    """Lukáš's sentences for one action: "Přesunul jsem A, B na účet X (Y % týdne).", why the rest did not move, then
    one warning naming them all, as ONE line of at most SAY_MAX characters (G3: the phone shows the last line only).
    Only a report that does not fit goes in more lines, each sentence whole, and a last line that sums up every
    failure (K2)."""
    ok, bad, warn = {}, [], []
    shorts = J.short_names([e.get("name") or "" for e, _ in items])  # L3: two "dup" stay two names
    for e, st in items:
        short = shorts[e.get("name") or ""]
        out = st.get("final")
        if out == "switched":
            ok.setdefault(e.get("to"), []).append(short)
            if e.get("warn"):
                warn.append(short)
        elif out == "failed":
            bad.append(f"Přesun {short} se nepovedl: {error_cz(st.get('error'), short)}.")
        elif out == "expired":
            bad.append(f"Přesun {short} žádné zařízení s aplikací nevzalo, otevři aplikaci.")
        elif out == "busy":
            bad.append(f"Přesun {short} vypršel: aplikace ho vzala a vrátila, session nepřesunula.")
        else:
            seen = st.get("seen")
            if st.get("lost") and seen == e.get("frm"):
                bad.append(f"Přesun {short} aplikace vzala, ale nedokončila; session zůstala na účtu {JO.acct_say(seen)}.")
            elif st.get("running"):
                bad.append(f"Přesun {short} na účet {JO.acct_say(e.get('to'))} jsem neověřil: aplikace ho spustila, ale "
                           "výsledek nenapsala; " + (f"session běží na účtu {JO.acct_say(seen)}." if seen else
                                                     "session neběží nebo nevidím její proces, podívej se do aplikace."))
            else:
                bad.append(f"Přesun {short} na účet {JO.acct_say(e.get('to'))} jsem neověřil: "
                           + (f"session běží na účtu {JO.acct_say(seen)}." if seen else "session neběží nebo nevidím "
                              "její proces, podívej se do aplikace."))
        if out == "switched" and st.get("mailError"):
            bad.append(f"Pokyn pokračovat do {short} jsem neposlal: {J.safe_text(st['mailError'], 120)}.")
    parts = []
    for to, names in ok.items():
        u = (usage or {}).get(to or "default") or {}
        week = u.get("sevenDay")
        parts.append(f"Přesunul jsem {', '.join(names)} na účet {JO.acct_say(to)}"
                     + (f" ({round(week)} % týdne)." if isinstance(week, (int, float)) else "."))
    if warn:
        # G3: one sentence for all the warnings
        warn = [WARN_AFTER.format(short=warn[0] if len(warn) == 1 else ", ".join(warn[:-1]) + " a " + warn[-1])]
    one = " ".join(parts + bad + warn)
    if len(one) <= SAY_MAX:
        return [one] if one else []
    # K2: it does not fit: more lines, the last one (the only one the phone shows) names every session that did not
    # move or was not verified, and every one whose "pokračuj" did not go
    lines = _pack(parts + bad + warn)
    failed = [shorts[e.get("name") or ""] for e, st in items if st.get("final") != "switched"]
    unsent = [shorts[e.get("name") or ""] for e, st in items
              if st.get("final") == "switched" and st.get("mailError")]
    tail = (["Nepřesunul nebo neověřil jsem " + ", ".join(failed)] if failed else []) + \
        (["pokyn pokračovat jsem neposlal do " + ", ".join(unsent)] if unsent else [])
    if tail:
        tail = "; ".join(tail) + "; podrobnosti v aplikaci."
        lines.append(tail[0].upper() + tail[1:])  # at most PER_CONFIRM names of 40 characters: it always fits
    return lines


def _pack(parts):
    lines = []
    for part in parts:
        if lines and len(lines[-1]) + 1 + len(part) <= SAY_MAX:
            lines[-1] += " " + part
        else:
            lines.append(part)
    return lines
