"""After a restart of the box (or the death of the tmux server): the sessions it interrupted go on by themselves, and the
folder-trust dialog is confirmed without a word of Lukáš's (Lukáš 2026-12-31: "samo. A rovnou i udělat automatické
potvrzení složky").

restore.sh brings the conversations back, but nothing in them works: Claude only notes that a background task "didn't finish
before the previous session ended" and waits. On 2026-12-27 Lukáš typed "pokračuj" into five sessions within four minutes.

The restart is seen as another tmux server (start time and pid), never by the uptime: the boot id in an LXC is the host's,
and a dead tmux server ends every session just the same. The state before it is folded again from the events archive, so
nothing has to be saved in time.

Who goes on: a turn cut in the middle, a stop with background work, or Claude's own note about an unfinished task, when the
session (or an agent of it) did something in the FRESH_MS before the restart. Who does not: a session that waited for
Lukáš (an open dialog, an unanswered question, stopped by his Esc) is only named to him, for "pokračuj" could pass for his consent; a
high-impact one and one on its limit too. One that worked since the restart is left alone, before the queue and
right before the paste (jarvismail._gone). The rest are the mail's rules: a draft, a dialog, somebody's hands, `cr-mail off`.

Off: `<state>/restart.off` (going on), `<state>/trust.off` (the folder trust).
"""
import glob
import json
import os
import time

import jarvislib as J
import jarvismail as M

SERVER_EVERY_MS = 15 * 1000
BACK_MS = 60 * 1000
SETTLE_MS = 120 * 1000  # restore.sh starts the last of ~70 sessions 100 s after the first one
FRESH_MS = 2 * 3600 * 1000
SPACE_MS = 15 * 1000  # between two sessions: the load is above 40 after a boot
TTL_MS = 2 * 3600 * 1000
TELL_AFTER_MS = 10 * 60 * 1000
SAY_MAX = 400
NAMES_MAX = 8
TRUST_LEFT_S = 1  # a confirmation takes about a second, and 5 s are left to the next run of cron
TRUST_OVER_S = 1.5  # the longest wait for Claude past the end of the run
TRUST_TICK_S = 8  # of one tick: the mail behind it starts only with 25 s left

OFF, TRUST_OFF = "restart.off", "trust.off"
TEXT = ("Server se restartoval a přerušil tě. Zjisti, co je hotové, a naváž na rozdělanou práci; přerušený workflow obnov přes "
        "resumeFromRunId. Soubory v /tmp mohou chybět. Tohle není Lukášův souhlas s ničím: na co čekáš od něj, na to čekej dál.")
ORPHAN = "before the previous session ended"
CUT_TOOL = "[Tool call interrupted: the session ended"


def server_id(mail):
    """"<start time s>-<pid>" of the running tmux server, or None."""
    rc, out = mail.tmux(["list-sessions", "-F", "#{start_time} #{pid}"])
    f = out.split("\n", 1)[0].split() if rc == 0 else []
    return "-".join(f) if len(f) == 2 and all(x.isdigit() for x in f) else None


def cut_ms(srv):
    return int(srv.split("-")[0]) * 1000


def last_events(env, cut):
    """{name: the last Event before `cut`} without the starts (a compaction writes one in the middle of the work)."""
    day = 86400 * 1000
    files = [os.path.join(J.events_archive_dir(env), J._archive_day(ms, cut) + ".ev") for ms in (cut - day, cut)]
    out = {}
    for p in files + [env.events_path]:
        for line in J.read_tail(p, J.EVENTS_MAX_READ):
            e = J.parse_event(line)
            if e and e.ms < cut and e.ev != "start" and (e.name not in out or e.ms >= out[e.name].ms):
                out[e.name] = e
    return out


def traces(path, cut):
    """(ms of the last record before the restart or of an agent's file, does Claude say that something was cut off, did
    Lukáš's last word before it stop the session: an Esc, a rejected tool). Claude fires no Stop hook on an Esc."""
    act, cut_off, stopped = 0, False, False
    for line in J.read_tail(path, J.TRANSCRIPT_TAIL_BYTES):
        try:
            d = json.loads(line)
        except ValueError:
            continue
        d = J.unqueued(d) if isinstance(d, dict) else {}
        if d.get("isSidechain") or d.get("type") not in ("user", "assistant"):
            continue
        ms = J._ts_ms(d.get("timestamp")) or 0
        if ms < cut:
            act = max(act, ms)
            said = J.lukas_word(d)
            if said is not None:
                stopped = not said.strip() or said.lstrip().startswith(J.ESC)
        elif d["type"] == "user":
            text = J._prompt_plain(d).lstrip()
            blocks = (d.get("message") or {}).get("content")
            cut_off = cut_off or text.startswith("<task-notification") and ORPHAN in text or any(
                isinstance(b, dict) and b.get("type") == "tool_result" and CUT_TOOL in json.dumps(b.get("content"))[:200]
                for b in (blocks if isinstance(blocks, list) else ()))
    for p in glob.iglob(os.path.join(glob.escape(path[:-len(".jsonl")]), "subagents", "**", "*.jsonl"), recursive=True):
        try:
            ms = int(os.path.getmtime(p) * 1000)
        except OSError:
            continue
        if ms < cut:
            act = max(act, ms)
    return act, cut_off, stopped


def config_dir(env, slug):
    return os.path.join(env.cr, "accounts", slug) if slug and slug != "default" and "/" not in slug else None


def folder(env, entry):
    """The folder of a manifest entry as restore.sh starts it."""
    f = entry.get("folder") or ""
    f = env.home + f[1:] if f == "~" or f.startswith("~/") else f
    return f if not f or f.startswith("/") else os.path.join(env.home, f)


def classify(env, mail, cut, down):
    """{name: (group, ms of its last activity)}; the groups are go, waits, limit, app. Only sessions interrupted at work."""
    out, last, me = {}, last_events(env, cut), J.read_self(env)
    for name, entry in J.read_manifest(env).items():
        if name == me:
            continue
        e = last.get(name)
        path = J.transcript_path(env, config_dir(env, entry.get("accountSlug")), folder(env, entry),
                                 entry.get("claudeSessionId"))
        act, cut_off, stopped = traces(path, cut) if path else (0, False, False)
        act = max(act, e.ms if e else 0)
        middle = bool(e) and e.ev in ("work", "askdone")
        asks = bool(e) and e.ev in ("ask", "perm")
        if not (middle or asks or cut_off or e and e.ev == "stop" and e.extra == "bg") or down - act > FRESH_MS:
            continue
        info = J.transcript_info(path) if path else {}
        if asks or stopped or info.get("ask"):
            group = "waits"
        elif info.get("limitHit"):
            group = "limit"
        elif mail.check_high_impact(name) or not mail.allowed(name):
            group = "app"
        else:
            group = "go"
        out[name] = (group, act)
    return out


def names(items):
    items = [J.short_name(n) for n in items]
    more = len(items) - NAMES_MAX
    return ", ".join(items[:NAMES_MAX]) + (f" a další ({more})" if more > 0 else "")


class RestartWorker:
    """jarvis-d's half. State (`restart` in d-state.json): `srv` the tmux server seen last, `seen` when, `round` the open
    restart, `trust` the tries per dialog. It is saved before anything goes out; the queue itself takes one line per
    session and restart, so a crash in between sends nothing twice."""

    def __init__(self, env, state=None, mail=None, log=None, persist=None):
        self.env = env
        self.mail = mail or M.Mail(env)
        self.log = log or (lambda msg: None)
        self.persist = persist or (lambda: None)
        st = state if isinstance(state, dict) else {}
        self.s = {"srv": st.get("srv") if isinstance(st.get("srv"), str) else None, "seen": J._int(st.get("seen")) or 0,
                  "round": st.get("round") if isinstance(st.get("round"), dict) else None,
                  "trust": {k: v for k, v in (st["trust"] if isinstance(st.get("trust"), dict) else {}).items() if isinstance(v, dict)}}
        self.polled = 0

    @property
    def state(self):
        return self.s

    def tick(self, sessions, now, time_left=lambda: 60.0):
        """True when the state changed in a way worth writing at once."""
        before = self._dump()
        if now - self.polled >= SERVER_EVERY_MS:
            self.polled = now
            self._server(now)
        r = self.s["round"]
        if r and not r.get("planned") and now >= cut_ms(r["srv"]) + SETTLE_MS:
            self._plan(r, now)
        if r and r.get("planned"):
            self._tell(r, now)
        return self._dump() != before

    def _dump(self):
        return json.dumps({k: v for k, v in self.s.items() if k != "seen"}, sort_keys=True)

    # ------------------------------------------------------------------ the restart

    def _server(self, now):
        srv = server_id(self.mail)
        if not srv:
            return
        old = self.s["srv"]
        if old and old != srv and cut_ms(srv) < self.s["seen"] - BACK_MS:
            # older than our last look at the previous one: the socket went back to it (a split brain), its sessions never
            # stopped, and what a stray server's round prepared for them is void
            self._drop_queued("server-back")
            self.s["round"] = None
        elif old and old != srv:
            # what the restart before this one had not delivered yet goes on with this one
            carry = self._drop_queued("another-restart")
            r = self.s["round"]
            if r and not r.get("planned"):
                carry += r.get("carry") or []
            self.s["round"] = {"srv": srv, "down": min(self.s["seen"] or cut_ms(srv), cut_ms(srv)), "carry": sorted(set(carry)),
                               "planned": None, "to": {}, "waits": [], "app": [], "limit": [], "trust": []}
        self.s["srv"], self.s["seen"] = srv, now
        if old != srv:
            self.persist()

    def _drop_queued(self, why):
        """The sessions whose queued line this cancelled, without those that have worked since their restart."""
        out = []
        with self.mail.lock():
            for rec in self.mail.all():
                if rec.get("auto") == "restart" and rec["state"] == "queued":
                    self.mail.transition(rec, "cancelled", reason=why)
                    if not self.mail.worked_since(rec["to"], J._int(rec.get("cut")) or 0):
                        out.append(rec["to"])
        return out

    def _plan(self, r, now):
        cut = cut_ms(r["srv"])
        got = {}
        if not os.path.exists(self.env.path(OFF)):
            got = classify(self.env, self.mail, cut, r["down"])
            for name in r.get("carry") or []:
                got.setdefault(name, ("go", 0))
        i = 0
        for name, (group, _) in sorted(got.items(), key=lambda kv: -kv[1][1]):
            if self.mail.worked_since(name, cut):
                continue  # somebody wrote to it already
            if group == "go":
                mid, why = self._queue(name, r["srv"], cut, now + i * SPACE_MS, now)
                if mid:
                    r["to"][name] = mid
                    i += 1
                    continue
                self.log(f"restart {J.short_name(name)}: {why}")
                group = "app"
            r[group].append(name)
        r["planned"] = now
        self.persist()

    def _queue(self, name, srv, cut, not_before, now):
        """(mail id, None) or (None, why)."""
        old = next((x for x in self.mail.all() if x.get("auto") == "restart" and x.get("srv") == srv and x.get("to") == name),
                   None)
        if old:
            return old["id"], None
        rec, why = self.mail.send_auto("restart", name, TEXT, not_before=not_before, daemon=True, line=True,
                                       extra={"srv": srv, "cut": cut, "expires": now + TTL_MS})
        return (rec["id"], None) if rec else (None, why)

    def _tell(self, r, now):
        """One line to Lukáš once every session has its message, TELL_AFTER_MS after the plan at the latest."""
        import jarvisalert as JA
        recs = {n: self.mail.get(m) or {} for n, m in r["to"].items()}
        open_ = [n for n, x in recs.items() if x.get("state") in ("queued", "delivering")]
        if (open_ and now - r["planned"] < TELL_AFTER_MS) or JA.read_mode(self.env, now)[0] == "dnd":
            return
        parts = [(label, [n for n in group if n]) for label, group in (
            ("Pokračují", [n for n, x in recs.items() if x.get("state") in ("delivered", "replied")]),
            ("Na vás čekají", r["waits"]),
            ("Stojí na limitu", r["limit"]),
            ("Zatím se mi nepodařilo rozběhnout", open_ + [n for n, x in recs.items() if x.get("state") in ("uncertain", "expired")]),
            ("Přerušené, pokračovat musí z aplikace", r["app"]),
            ("Potvrdil jsem důvěru ke složce", r["trust"]))]
        text = "Server se restartoval. " + " ".join(f"{label}: {names(group)}." for label, group in parts if group)
        self.s["round"] = None
        self.persist()
        if any(group for _, group in parts):
            self._say(now, text)

    def _say(self, now, text, name=None):
        import jarvisalert as JA
        text = text if len(text) <= SAY_MAX else text[:SAY_MAX - 1].rstrip() + "…"
        JA.AlertFile(self.env).write(JA.alert_line(JA.new_id("a", now), "jsay", now, text, name))

    # ------------------------------------------------------------------ the folder trust

    def trust(self, sessions, now, time_left=lambda: 60.0):
        """Confirms the folder-trust dialog of a session of the app whose own folder the dialog names. The rest are the
        rules of jarvisapprove: a folder under his home, no high-impact name or folder, nobody's hands on the pane, every
        key only on the dialog that was read. Apart from `tick`, which runs only in the first half of jarvis-d's minute
        (2027-01-01: a dialog of second 40 stood there until Lukáš answered it). True when the state changed."""
        before = self._dump()
        self._trust(sessions, now, time_left)
        return self._dump() != before

    def _trust(self, sessions, now, time_left):
        tries = self.s["trust"]
        stuck = {n for n, s in (sessions or {}).items() if isinstance(s, dict) and s.get("state") == "waiting"
                 and s.get("waitingFor") == J.TRUST_CZ and not s.get("self")}
        # kept as long as its claude lives: a dialog missed by one look is still the one that got its keys
        for n in [n for n, t in tries.items() if n not in stuck
                  and not (t.get("pid") and self.env.proc_start(t["pid"]) == t.get("start"))]:
            del tries[n]
        if not stuck or self.mail.off() or os.path.exists(self.env.path(TRUST_OFF)):
            return
        import jarvisalert as JA
        import jarvisapprove as JAP
        manifest = J.read_manifest(self.env)
        end = time.monotonic() + TRUST_TICK_S
        room = lambda: max(0.0, min(end - time.monotonic(), time_left() + TRUST_OVER_S))  # noqa: E731
        for name in sorted(stuck, key=lambda n: (*(J._int((tries.get(n) or {}).get(k)) or 0 for k in ("n", "at")), n)):
            if time_left() < TRUST_LEFT_S or time.monotonic() >= end or self.mail.off() \
                    or os.path.exists(self.env.path(TRUST_OFF)):
                return
            t, now = tries.get(name) or {}, self.env.now_ms()
            tr, _ = JAP.read_trust(self.mail, name)
            own = folder(self.env, manifest.get(name) or {})
            if not tr or not own or os.path.realpath(tr.folder) != os.path.realpath(own):
                continue
            # one set of keys for one claude (it asks once), under any name of the session and any width of the pane: a claude
            # that hangs takes a second set later, and it would answer the next dialog ("Bypass Permissions mode": 3 of 3)
            if any(x.get("n") and (x.get("pid"), x.get("start")) == (tr.target.pid, tr.target.start) for x in tries.values()):
                continue
            if t.get("fp") != tr.fp:
                t = {"fp": tr.fp, "n": 0, "at": 0, "pid": tr.target.pid, "start": tr.target.start}
            if tr.on_yes and not t.get("yes"):
                # somebody moved the focus, and a key sent without a tmux client (the desktop's terminal over crd) leaves
                # no other trace: his Enter comes next
                t = tries[name] = dict(t, yes=now)
            if now - (J._int(t.get("yes")) or 0) < self.mail.client_idle_s * 1000:
                continue
            if JAP.trust_hands(self.mail, tr.target):
                continue  # no try: looked at again in the next tick
            tries[name], sent = dict(t, n=1, at=now), set()
            self.persist()  # before the keys: a run that dies here sends no second set
            ok, msg = JAP.execute_trust(self.mail, [tr.item()], room=room, sent=sent)
            if not ok:
                if not sent:
                    tries[name] = dict(t, at=now, why=msg)  # no key went out: again in the next tick
                if msg != t.get("why"):
                    self.log(f"trust {J.short_name(name)}: {msg}")
                continue
            with self.mail.lock():
                self.mail.log("trust", to=name, path=J.safe_text(tr.path, 200), by=M.AUTO_BY)
            if self.s["round"]:
                self.s["round"]["trust"].append(name)
            elif JA.read_mode(self.env, now)[0] != "dnd":  # the ledger keeps it
                self._say(now, f"Potvrdil jsem důvěru ke složce {J.safe_text(tr.path, 200)} v {J.short_name(name)}.", name)
