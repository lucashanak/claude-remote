"""Jarvis F5g: is Jarvis himself all right? Two outages (6.7 and 13 days, 2026-11-26 and 2026-12-09) went unsaid: he
stood on a dialog after an account switch, and nothing looks at the `self` session.

Guard runs in every tick of jarvis-d, before the mail, whatever the wakes, the saver or a switch do. It reads and writes
lines for Lukáš, fixed ones from this file: never a text of the screen. Into Jarvis's pane it sends one thing only (F6a):
C-e C-u over a box that holds exactly the line of a wake that is over (`_free_box`), row by row. Every other cause needs a hand: a key
into a dialog or into a screen that cannot be read may answer something nobody asked about (the owner dialog may stand on
"Exit Claude Code"), and starting or killing him is not this file's to do.

- Healthy = `jarvislib.alive` (the live registry record on his pane, no dialog) while tmux answers. Every other state is
  an outage once it was OBSERVED for BAD_MS; a hole in the watching (GAP_MS: the box or the daemon was down) starts the
  count again. It ends after OK_MS of health in a row, so a crash loop is one episode and not many.
- One `jblock` per episode, a reminder every REMIND_MS, one `jsay` when it is over. Both carry the name of Jarvis's
  session: the app replaces the warning by the later line of the same session.
- Also an outage: busy without a write to the transcript for SILENT_MS, and an idle Jarvis none of the last wakes could
  reach or get an answer from (F6a: UNREACHABLE_N in a row, whatever time they took, read from the mail's ledger; the line
  names the reason of the last one). Emptying his box proves nothing by itself: only the reason `draft` goes with it. A batch that waited for something that passes (a conversation, a proposal, quiet
  mode, the saver …) neither counts nor starts the count again.
- Not an outage: closed on purpose (`closed.jsonl`, after the last moment his session was there), and a dialog of the
  account's limit while the account is spent.
- "He runs, but no wake reaches him" and then another outage is a new one: that line said he runs (kolo 3).
- Quiet mode or Lukáš at Jarvis's keyboard hold a line back, the count goes on.
"""
import os
import re

import jarvislib as J

BAD_MS = 10 * 60 * 1000
OK_MS = 2 * 60 * 1000
GAP_MS = 3 * 60 * 1000
REMIND_MS = 12 * 3600 * 1000
SILENT_MS = 30 * 60 * 1000
CLIENT_MS = 2 * 60 * 1000
# a close is recorded, and a limit hit, a moment before or after the last healthy tick
SLACK_MS = 60 * 1000
UNREACHABLE_N = 3
# Claude 2.1.358: C-u takes out one row of the screen, not the whole wrapped line (86 characters: 2 rows of 80 columns)
CLEAR_MAX = 8
# he was woken, and no words came back
NO_ANSWER = ("no-reply", "unreadable")
ABSENT = (None, "gone", "missing")

# The dialog after a restart or an account switch may stand on "Exit Claude Code" (2026-12-23): never advise a bare Enter
TEXT = {
    "dialog": "Jarvis stojí na dialogu a nereaguje. Otevřete ho v aplikaci a zvolte pokračování, pane; "
              "samotný Enter ho může ukončit.",
    "down": "Jarvis neběží. Spusťte ho v aplikaci, pane.",
    "start": "Jarvis se nespustil do konce, nejspíš čeká na potvrzení nebo přihlášení. Otevřete ho v aplikaci, pane.",
    "tmux": "Stav Jarvise nejde zjistit, pane, tmux na serveru neodpovídá.",
    "unknown": "Stav Jarvise nejde zjistit. Podívejte se na něj v aplikaci, pane.",
    "silent": "Jarvis přes půl hodiny pracuje bez známky života. Podívejte se na něj v aplikaci, pane.",
}
# F6a A3: why the wakes do not get through (the mail's reasons, Mail.probe and AlertWorker._fallback) and what to do. Only
# what does not pass by itself is here; "mode" = his window stands in tmux's copy-mode
_DIALOG = ("Jarvise se nedaří probudit, pane, stojí na dialogu. Otevřete ho v aplikaci a zvolte pokračování; "
           "samotný Enter ho může ukončit.")
_GONE = "Jarvise se nedaří probudit, pane, Claude v jeho session neběží. Spusťte ho v aplikaci."
_LOST = "Jarvise se nedaří probudit, pane, a důvod nejde zjistit. Otevřete ho v aplikaci."
BLOCKED = {
    "screen-unknown": "Jarvise se nedaří probudit, pane, na jeho obrazovce nejde poznat vstupní pole. Otevřete ho "
                      "v aplikaci a napište mu /rename jarvis.",
    "waiting": _DIALOG, "selector": _DIALOG, "ask": _DIALOG, "perm": _DIALOG,
    "no-claude": _GONE, "dead": _GONE,
    "draft": "Jarvise se nedaří probudit, pane, ve vstupním poli má rozepsaný text. Otevřete ho v aplikaci a text "
             "odešlete, nebo smažte.",
    "mode": "Jarvise se nedaří probudit, pane, jeho okno zůstalo odrolované v historii. Otevřete ho v aplikaci a vraťte "
            "se na konec.",
    "no-enter": "Jarvise se nedaří probudit, pane, zpráva se mu dostane do vstupního pole, ale neodešle se. Podívejte se "
                "na něj v aplikaci.",
    "no-reply": "Jarvis se probudí, ale třikrát po sobě neodpověděl, pane. Podívejte se na něj v aplikaci.",
    "unreadable": "Jarvis odpovídá, ale jeho odpověď třikrát po sobě nešla přečíst, pane. Podívejte se na něj v aplikaci.",
    "unknown": _LOST, "load-buffer": _LOST, "paste-failed": _LOST,
}
COUNTED = " třikrát po sobě"  # said only when it is true of all three
# the line of a wake as the box shows it, without blanks (Mail.norm_box), or what C-u left of it
WAKE_BOX_RE = re.compile(r"\[jarviswake(w-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2})\](\d{0,4})(.*)")
UP_TEXT = "Jarvis zase běží, pane."
UP_BLOCKED_TEXT = "Probuzení se k Jarvisovi už zase dostane, pane."


def wake_in_box(norm):
    """The id of the wake whose line, or a beginning of it with the whole id, is all the box holds; else None."""
    m = WAKE_BOX_RE.fullmatch(norm)
    if m and (m[2] or not m[3]) and any(f"událost{e}·cr-digestwake{m[1]}".startswith(m[3]) for e in ("", "i", "í")):
        return m[1]
    return None


class Guard:
    """`state` rides in d-state.json. `persist` saves it BEFORE a line goes out: a crash in between loses that line, it
    never says it twice."""

    def __init__(self, env, state=None, mail=None, log=None, persist=None):
        import jarvismail as M
        self.env = env
        self.mail = mail or M.Mail(env)
        self.log = log or (lambda msg: None)
        self.persist = persist or (lambda: None)
        st = state if isinstance(state, dict) else {}
        self.s = {k: st.get(k) if isinstance(st.get(k), str) else None for k in ("name", "sid", "why", "toldWhy")}
        self.s.update({k: J._int(st.get(k)) or 0 for k in ("pid", "badSince", "okSince", "aliveSince", "lastOk",
                                                           "hereAt", "toldAt", "seenAt", "fixAt", "readAt")})
        self.s["closed"] = st.get("closed") is True
        self._fails_key, self._seen_fails, self._fails = None, [], []

    @property
    def state(self):
        return self.s

    def tick(self, sessions, self_name, tmux_ok, now, usage=None):
        s = self.s
        name = s["name"] = self._name(sessions, self_name)
        if not name:
            return  # no Jarvis on this box yet
        seen, s["seenAt"] = s["seenAt"], now
        if not 0 <= now - seen <= GAP_MS:
            s["badSince"] = s["okSince"] = 0
        why = self._why(sessions.get(name) or {}, tmux_ok, now, usage)
        if why in (None, "blocked") and self._free_box(name):
            why = "blocked" if self._blocked(now) else None
        if why == "closed":
            s.update(closed=True, badSince=0, okSince=0, toldAt=0, why=None, toldWhy=None)
        elif why == "paused":
            s["okSince"] = 0
            if s["badSince"]:
                s["badSince"] += now - seen
        elif why:
            if s["why"] == "blocked" and why != "blocked":
                s["badSince"] = 0  # the wakes that failed are no evidence of this one
            s.update(why=why, okSince=0, badSince=s["badSince"] or now)
            # "blocked" has the failed wakes behind it already
            if (why == "blocked" or now - s["badSince"] >= BAD_MS) \
                    and (not s["toldAt"] or self._again(why, now)) \
                    and not self._quiet(now) and not self._attended(name, now):
                s.update(toldAt=now, toldWhy=why)
                self._say(now, "jblock", self._blocked_text() if why == "blocked" else TEXT[why])
        else:
            s["okSince"] = s["okSince"] or now
            if now - s["okSince"] < OK_MS or (s["toldAt"] and self._quiet(now)):
                return
            told, text = s["toldAt"], UP_BLOCKED_TEXT if s["toldWhy"] == "blocked" else UP_TEXT
            s.update(badSince=0, toldAt=0, why=None, toldWhy=None)
            if told:
                self._say(now, "jsay", text)

    def claim(self, now):
        """jarvisacct is about to say that Jarvis is down after a switch: False when this episode was told already,
        else it counts as told from now on. "He runs, but cannot be reached" did not tell it."""
        if self.s["toldAt"] and self.s["toldWhy"] != "blocked":
            return False
        self.s.update(toldAt=now, okSince=0, badSince=self.s["badSince"] or now, why="down", toldWhy="down")
        self.persist()
        return True

    def _again(self, why, now):
        """After "he runs, but cannot be reached" any other outage is news. Else the reminder after REMIND_MS; "cannot be reached"
        is old news until another wake failed (nobody may have tried since Lukáš cleared the box)."""
        told = self.s["toldAt"]
        if self.s["toldWhy"] == "blocked" and why != "blocked":
            return True
        return now - told >= REMIND_MS and (why != "blocked" or self._fails[-1][0] > told)

    # ------------------------------------------------------------------ what is wrong

    def _name(self, sessions, self_name):
        """Jarvis's session now. `<state>/self` is written only when he starts: after a rename in the app it names a
        session that is gone, so he is found by his process, then by the last known name, then by the one alias."""
        def here(n):
            return (sessions.get(n) or {}).get("state") not in ABSENT
        s = self.s
        if self_name and here(self_name):
            return self_name
        for n, x in sessions.items():
            # the pid alone could be another session's after a restart of the box
            if s["pid"] and x.get("pid") == s["pid"] and x.get("sessionId") == s["sid"] and here(n):
                return n
        if s["name"] and here(s["name"]):
            return s["name"]
        alias = [n for n, x in sessions.items() if x.get("pid") and here(n) and J.parse_name(n)[1] == J.SELF_ALIAS]
        return alias[0] if len(alias) == 1 else s["name"] or self_name

    def _why(self, me, tmux_ok, now, usage):
        """None (healthy), "closed", "paused", or a key of TEXT."""
        s = self.s
        # without tmux the picture carries the last record on, `idle` and all: it says nothing about now
        ok = tmux_ok and J.alive(me)
        # a moment of silence or a dialog clears no box: after "cannot be reached" the wakes that failed still count, until
        # another process stands there
        if not ok and (s["toldWhy"] != "blocked" or (tmux_ok and me.get("state") in ("dead", *ABSENT))):
            s["aliveSince"] = 0
        if not tmux_ok:
            return "closed" if s["closed"] else "tmux"
        st = me.get("state")
        if st in ABSENT:
            return "closed" if s["closed"] or self._closed() else "down"
        s.update(closed=False, hereAt=now)
        if ok:
            # another process: what the wakes could not do with the last one says nothing about it
            s.update(aliveSince=s["aliveSince"] if s["pid"] == me["pid"] and s["aliveSince"] else now,
                     pid=me["pid"], sid=me.get("sessionId"), lastOk=now)
            if st == "busy" and self._silent(me, now):
                return "silent"
            return "blocked" if self._blocked(now) else None
        if st == "dead":
            return "down"
        if me.get("noRegistry"):
            return "start"
        if st == "waiting" or me.get("waitingFor"):
            return "paused" if self._limited(me, usage) else "dialog"
        return "unknown"

    def _closed(self):
        """Closed on purpose: the last record of his name, durable, not older than the last moment his session was there
        (never seen yet: his last start, when the SessionStart hook writes `<state>/self`). An `exit` typed in the
        terminal leaves none: that is an outage. (An `end` event proves nothing: a fork sends one too.)"""
        floor = self.s["hereAt"]
        if not floor:
            try:
                floor = int(os.stat(self.env.path("self")).st_mtime * 1000)
            except OSError:
                return False
        for c in reversed(J.read_closed(self.env, 200)):
            if c["name"] == self.s["name"]:
                return c["durable"] and (c["atMs"] or 0) >= floor - SLACK_MS
        return False

    def _silent(self, me, now):
        since = J._int(me.get("stateSince")) or 0
        return now - since >= SILENT_MS and now - J.transcript_activity_ms(me.get("transcript")) >= SILENT_MS

    def _limited(self, me, usage):
        """The registry calls the limit's own menu a dialog: that one waits for the reset, not for Lukáš. Only with a
        hit newer than his last health and fresh numbers of the slot he RUNS on; anything unknown stays a dialog."""
        import jarvisacct as JC
        lim = me.get("limit") or {}
        hit = max(J._int(lim.get("ms")) or 0, J._int(lim.get("lastHitMs")) or 0)
        if not hit or hit < self.s["lastOk"] - SLACK_MS:
            return False
        c = JC.candidate(JC.slot_of(me, self.env), usage)
        return JC.fresh(c) and max(c["fiveHour"], c["sevenDay"]) >= 100

    def _blocked_text(self):
        last = [w for _at, w in self._fails[-UNREACHABLE_N:]]
        text = BLOCKED[last[-1]]
        return text if len(set(last)) == 1 else text.replace(COUNTED, "")

    def _blocked(self, now):
        """The last UNREACHABLE_N wakes since he is up fell back to templates over something that does not pass by
        itself (BLOCKED). `_fails` = [(ms, reason)] of those in a row, without what a later prompt or reading undid."""
        try:
            st = os.stat(self.mail.ledger_path)
        except OSError:
            return False
        key = (st.st_size, st.st_mtime_ns, self.s["aliveSince"])
        if key != self._fails_key:
            fails, taken = [], True
            for e in self.mail.ledger(self.s["aliveSince"], 256 * 1024):
                ev = e.get("ev")
                if ev == "wake-said":
                    fails = []
                elif ev == "wake-box" and e.get("result") == "cleared":
                    # the box is empty again. That the next Enter takes is not said by it: a wake lost that way still counts
                    fails = [f for f in fails if f[1] != "draft"]
                elif ev in ("wake", "wake-enter"):
                    taken = str(e.get("result")).startswith("delivered")
                    if taken:
                        fails = [f for f in fails if f[1] in NO_ANSWER]  # his box takes a line; will he answer?
                elif ev == "wake-fallback":
                    why = str(e.get("why")).removeprefix("hold:").removeprefix("time/")
                    if why == "lukas-took-over":
                        fails = []  # his words went in, and he reads the answer himself
                    elif why in BLOCKED:
                        fails.append((e["at"], "no-enter" if why == "no-reply" and not taken else why))
            self._fails_key, self._seen_fails = key, fails
        # a prompt he took since then went through the same box; but Lukáš's hands need no box that WE can read
        lp = [J.read_json(self.env.path(p)) for p in ("last-prompt", "last-prompt.prev", "last-prompt.held")]
        prompt = max((J._int(d.get("at")) or 0) if isinstance(d, dict) else 0 for d in lp)
        f = self._fails = [x for x in self._seen_fails
                           if x[0] > (self.s["readAt"] if x[1] == "screen-unknown" else max(prompt, self.s["readAt"]))]
        if len(f) < UNREACHABLE_N:
            return False
        if prompt > f[-1][0] and self._readable():
            self.s["readAt"] = now  # "screen-unknown", and he has mended it
            return False
        return True

    def _readable(self):
        t = self.mail.resolve_target(self.s["name"])
        f = self.mail.capture(t) if not isinstance(t, str) else None
        return bool(f and f["box"] and not f["selector"])

    # ------------------------------------------------------------------ what it can mend itself

    def _free_box(self, name):
        """F6a A3: a wake whose Enter got lost for good leaves its line in his box, and every later wake stops at the
        "draft". C-e C-u take it out, once per failed wake, and only when it is certain: the box holds exactly the line of
        a wake that already went out as templates, and everything an Enter asks for holds (Mail.ready_for_enter: he is
        idle, no dialog, nobody typing, no hold). Any other text is somebody's draft and stays. C-u takes one row of the
        screen: the keys go again, each time after the same questions, while what is left is a beginning of that line."""
        at, why = self._fails[-1] if self._fails else (0, None)
        if why not in ("draft", "no-reply", "no-enter") or at <= self.s["fixAt"]:
            return False
        m = self.mail
        with m.target_lock(name) as got:
            t = m.resolve_target(name) if got else "locked"
            f = m.capture(t) if not isinstance(t, str) else None
            if not f:
                return False  # asked again in the next tick
            wid = wake_in_box(f["norm"]) if f["box"] else None
            over = wid and any(e.get("ev") == "wake-fallback" and e.get("wake") == wid for e in m.ledger(0, 256 * 1024))
            if over and m.ready_for_enter(t, f["text"]):
                return False
            self.s["fixAt"] = at
            if not over:
                return False
            self.persist()
            for _ in range(CLEAR_MAX):
                was = f["norm"]
                m.tmux(["send-keys", "-t", t.pane, "C-e", "C-u"])
                m.sleep(max(0.2, m.paste_check_s))
                f = m.capture(t)
                ok = bool(f and f["box"] and not f["norm"])
                if ok or not (f and f["box"] and len(f["norm"]) < len(was) and was.startswith(f["norm"])) \
                        or m.ready_for_enter(t, f["text"]):
                    break
            with m.lock():
                m.log("wake-box", wake=wid, result="cleared" if ok else "failed")
            self.log("guard: the line of a wake left in the box, " + ("cleared" if ok else "not cleared"))
            return ok

    # ------------------------------------------------------------------ saying it

    def _quiet(self, now):
        import jarvisalert as JA
        return JA.read_mode(self.env, now)[0] == "dnd"

    def _attended(self, name, now):
        """Someone typed into Jarvis's session under 2 min ago: he sees it himself."""
        rc, out = self.mail.tmux(["list-clients", "-t", "=" + name, "-F", "#{client_activity}"])
        return rc == 0 and any(x.isdigit() and now // 1000 - int(x) < CLIENT_MS // 1000 for x in out.split())

    def _say(self, now, kind, text):
        import jarvisalert as JA
        self.persist()
        JA.AlertFile(self.env).write(JA.alert_line(JA.new_id("a", now), kind, now, text, self.s["name"]))
        self.log("guard: " + text)
