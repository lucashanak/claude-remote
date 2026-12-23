"""Jarvis F5g V3: one fresh conversation a day. Jarvis runs for weeks in one conversation, which gets expensive (every
wake reads it all again) and muddled. FreshWorker puts `/clear` into his input box, in the same process, at the first
quiet moment after FRESH_HOUR local time; the SessionStart hook then gives him the brief.

Measured on Claude 2.1.355 (clear-probe): the paste opens the command menu, Enter runs `/clear`; no UserPromptSubmit and
no Stop come, the registry gets a new sessionId under the same pid within ~0.4 s and `start source=clear` follows.

- One attempt a day, saved BEFORE the paste: a daemon that dies in between never pastes a second `/clear`.
- Enter only over a box that holds exactly `/clear` (Mail.ready_for_enter), once. When it does not come true within
  VERIFY_MS and the box still holds exactly that, C-e C-u empty it; never C-c, never Escape. A box that stays full is
  then the guard's matter (jarvisguard: the wakes cannot get in, reason `draft`).
- Until it is decided no wake goes in (AlertWorker.wake_hold), and no account switch is asked for until 5 minutes after
  it (jarvisacct): the app learns the new conversation id only within a minute.
- `<state>/fresh-off` switches it off.
"""
import json
import os
import time

import jarvislib as J

FRESH_OFF = "fresh-off"
FRESH_HOUR = 4
FRESH_MIN_CTX = 40000          # tokens; a smaller conversation is fresh enough
QUIET_MS = 30 * 60 * 1000
VERIFY_MS = 60 * 1000
SWITCH_HOLD_MS = 5 * 60 * 1000
MIN_TIME_LEFT_S = 30           # of jarvis-d's run, as for a wake
PASTE_PAUSE_S = 0.2            # the box shows the paste after ~0.1 s
COMMAND = "/clear"
PROMPTS = ("last-prompt", "last-prompt.prev", "last-prompt.held", "last-prompt.wake")


def context_tokens(path):
    """How much the last answer of this transcript read (its `usage`), or 0 when unknown."""
    for line in reversed(J.read_tail(path, 1024 * 1024) if path else []):
        if '"usage"' not in line:
            continue
        try:
            d = json.loads(line)
            u = d["message"]["usage"]
            if d.get("type") == "assistant" and not d.get("isSidechain") and not d.get("isApiErrorMessage"):
                return sum(J._int(u.get(k)) or 0 for k in ("input_tokens", "cache_read_input_tokens",
                                                           "cache_creation_input_tokens"))
        except (ValueError, KeyError, TypeError, AttributeError):
            continue
    return 0


class FreshWorker:
    """`state` rides in d-state.json: {day, at, phase, entered, pid, procStart, sid, okAt, result}."""

    def __init__(self, env, state=None, mail=None, log=None, persist=None, guard=None):
        import jarvismail as M
        self.env = env
        self.mail = mail or M.Mail(env)
        self.log = log or (lambda msg: None)
        self.persist = persist or (lambda: None)
        self.guard = guard
        st = state if isinstance(state, dict) else {}
        self.s = {k: st.get(k) if isinstance(st.get(k), str) else None for k in ("day", "phase", "procStart", "sid",
                                                                                 "result")}
        self.s.update({k: J._int(st.get(k)) or 0 for k in ("at", "pid", "okAt")})
        self.s["entered"] = st.get("entered") is True

    @property
    def state(self):
        return self.s

    def open(self):
        """A `/clear` is under way: no wake meanwhile."""
        return bool(self.s["phase"])

    def holds_switch(self, now):
        return self.open() or 0 <= now - self.s["at"] < SWITCH_HOLD_MS

    def tick(self, sessions, self_name, fold, now, alerts, acct, tmux_ok, time_left):
        """`alerts` and `acct` = the states of those workers (dicts). True when the state changed."""
        before = json.dumps(self.s, sort_keys=True)
        if self.s["phase"]:
            self._verify(self_name, now)
        elif self._due(now) and self_name and \
                self.hold(sessions, self_name, now, alerts, acct, tmux_ok, time_left) is None:
            self._clear(self_name, fold, now)
        return json.dumps(self.s, sort_keys=True) != before

    def _due(self, now):
        lt = time.localtime(now / 1000)
        return lt.tm_hour >= FRESH_HOUR and self.s["day"] != time.strftime("%Y-%m-%d", lt)

    def hold(self, sessions, self_name, now, alerts, acct, tmux_ok, time_left):
        """None, or why not now. The screen and the registry come last, in the mail's probe (_clear)."""
        if os.path.exists(self.env.path(FRESH_OFF)) or self.mail.off():
            return "off"
        if not tmux_ok or time_left() < MIN_TIME_LEFT_S:
            return "time"
        g = self.guard.state if self.guard else {}
        if not g.get("okSince") or g.get("why") or g.get("badSince") or g.get("toldAt"):
            return "guard"
        if alerts.get("wb") or alerts.get("items"):
            return "wake"
        import jarvisacct as JC
        if acct.get("request") or acct.get("verify") or JC.switch_pending(self.env, now):
            return "switch"
        if self.mail._pending():
            return "proposal"
        me = sessions.get(self_name) or {}
        if me.get("endsWithQuestion"):
            return "question"
        prompts = [J.read_json(self.env.path(p)) for p in PROMPTS]
        if any(isinstance(d, dict) and now - (J._int(d.get("at")) or 0) < QUIET_MS for d in prompts):
            return "conversation"
        rc, out = self.mail.tmux(["list-clients", "-t", "=" + self_name, "-F", "#{client_activity}"])
        if rc != 0 or any(x.isdigit() and now // 1000 - int(x) < QUIET_MS // 1000 for x in out.split()):
            return "client"
        if context_tokens(me.get("transcript")) < FRESH_MIN_CTX:
            return "small"
        return None

    def _clear(self, name, fold, now):
        m = self.mail
        with m.target_lock(name) as got:
            t = m.probe(name, fold, now) if got else "locked"
            if isinstance(t, str):
                return
            m.ensure()
            path = os.path.join(m.odir, "fresh.line")
            J.atomic_write(path, COMMAND)
            self.s.update(day=time.strftime("%Y-%m-%d", time.localtime(now / 1000)), at=self.env.now_ms(),
                          phase="paste", entered=False, pid=t.pid, procStart=t.reg.proc_start, sid=t.reg.session_id,
                          result=None)
            self.persist()  # a crash from here on = this day's attempt is spent
            if m.tmux(["load-buffer", "-b", "crfresh", path])[0] != 0:
                self._done("load-buffer")
                return
            if m.tmux(["paste-buffer", "-d", "-b", "crfresh", "-t", t.pane])[0] != 0:
                m.tmux(["delete-buffer", "-b", "crfresh"])
                self._done("paste-failed")
                return
            m.sleep(max(PASTE_PAUSE_S, m.paste_check_s))
            why = m.ready_for_enter(t, COMMAND)
            if why:
                self.log(f"fresh: no Enter ({why})")
                return
            self.s["entered"] = True
            self.persist()
            m.tmux(["send-keys", "-t", t.pane, "Enter"])

    def _verify(self, name, now):
        s = self.s
        reg = next((r for r in J.read_registry(self.env) if r.alive and r.pid == s["pid"]
                    and r.proc_start == s["procStart"]), None)
        new = bool(reg and reg.session_id and reg.session_id != s["sid"])
        if new and self._started(name):
            self._forget_prompts()
            s["okAt"] = now
            self._done("ok")
        elif not reg:
            self._done("process-gone")
        elif 0 <= now - s["at"] < VERIFY_MS:
            if not s["entered"] and not new:
                self._clean(name)
        else:
            if new:
                self._forget_prompts()  # without its event, but the old conversation is gone all the same
                self._done("no-event")
            else:
                self._done("cleaned" if self._clean(name) else "failed")

    def _started(self, name):
        for line in reversed(J.read_tail(self.env.events_path, 262144)):
            e = J.parse_event(line)
            if e and e.name == name and e.ev == "start" and e.ms >= self.s["at"] - 50 \
                    and "source=clear" in e.extra.split():
                return True
        return False

    def _clean(self, name):
        """Empties a box that holds exactly our `/clear`. True when our text is not (or no longer) there."""
        m = self.mail
        t = m.resolve_target(name) if name else "no-self"
        if isinstance(t, str) or t.pid != self.s["pid"]:
            return False
        f = m.capture(t)
        if not f or not f["box"]:
            return False
        if f["norm"] != COMMAND:
            return not f["norm"]
        if m.ready_for_enter(t, COMMAND):
            return False  # a client typing, copy-mode, a dialog …: hands off
        m.tmux(["send-keys", "-t", t.pane, "C-e", "C-u"])
        m.sleep(max(PASTE_PAUSE_S, m.paste_check_s))
        f = m.capture(t)
        return bool(f and f["box"] and not f["norm"])

    def _forget_prompts(self):
        """An "ano" to something said in the old conversation must find nothing (a standing approval has its own record
        and comes back in the brief)."""
        for p in PROMPTS:
            try:
                os.unlink(self.env.path(p))
            except FileNotFoundError:
                pass

    def _done(self, result):
        self.s.update(phase=None, result=result)
        with self.mail.lock():
            self.mail.log("fresh", result=result)
        self.log(f"fresh: {result}")
