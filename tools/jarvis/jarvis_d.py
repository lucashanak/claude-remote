#!/usr/bin/env python3
"""jarvis-d: Jarvis's read-only state daemon (F1, no LLM).

    jarvis-d [--once] [--duration S] [--tick S]

Started by cron every minute. It takes `<state>/jarvis-d.lock` with flock(LOCK_NB) and leaves at once when another
run holds it, so there is never more than one. One run is a LOOP of ~55 s with a 5 s tick, not a single pass:
- a 60 s pass would make "waiting for Lukáš" up to a minute late, and F3's blocking alerts (R10) and the
  UserPromptSubmit delta both want seconds;
- a tick is cheap: ~200 small registry files, a stat of the events file, and one `tmux list-panes`
  (the tmux server is shared by 50+ sessions, so it is asked as little as possible);
- ending at 55 s leaves the lock free before the next cron start, and a crash costs at most one minute.
`--once` is one tick (tests, manual runs).

Reads: the events file (inode + offset, rotation, a partial last line is left for the next tick), the 4 registries,
tmux (read only), the manifest, the usage cache (never `.credentials.json`), `closed.jsonl`, transcript tails.
Writes, only under JARVIS_STATE_DIR (default ~/.claude-remote/jarvis), each with tmp + rename:
- `status.json`  the state of every session, `gen` / `changedGen` for the delta, `inbox`, `d_heartbeat`;
- `d-state.json` the events cursor (inode, offset, ring of recent line hashes) and the per-session event fold;
- `jarvis-d.log` errors only, capped.
Appends (O_APPEND, 0600) to `events-archive/<UTC day>.ev` every event line it reads, after the cursor is saved, and
removes day files older than 30 days: the app's rotation keeps only the last 200 lines of `events`.
Events of Jarvis's own session (name in `<state>/self`) are ignored (I8), so its own Stop never shows up as news.

F2a: it is also the mail deliverer (jarvismail.MailWorker): a `stop` of a target with queued mail is tried 1.5 s later
(2 min for `stop bg`), the whole queue every 60 s, implicit replies and crash recovery every tick. It never wakes
Jarvis (F3). Every 60 s it compares the installed files with the installer's SHA-256 record (`integrity`).

F2b: it checks the watches ("dej vědět, až…", jarviswatch.WatchWorker) and the evidence of delegated tasks after the
mail, every tick. It is the only caller of `gh` (at most once per 2 min per watch or commit, 15 s timeout, never when
the run has under 25 s left). Fired watches and proofs go to watches.jsonl, which the delta shows on top; status.json
carries `watches` {open, fired in the last hour, evidence} for F3, which will wake Jarvis and push to the app.

F3: it is the only writer of `~/.cache/claude-remote/jarvis-alerts` (jarvisalert.AlertWorker: blocks after their
grace, task results, fired watches, reminders, incidents, batched to one line per 5 min (1 min for a dialog or a question), modes and "nehlas" rules,
a heartbeat line every ~60 s) and the only one that wakes Jarvis (`[jarvis wake] …`, the mail's checks, see
jarvisalert for how often). status.json carries `alerts` {mode, pending, today's counts} for the brief and the app.

F5f: it reads the app's answers to account-switch requests of other sessions (`<state>/session-switch/`,
jarvisswitch.SwitchWorker), checks the process (CLAUDE_CONFIG_DIR of the claude under the pane, `--resume <uuid>`),
only then queues the session's fixed "pokračuj" and cancels its `--after limit` resume, tells Lukáš one `jsay` line per
action, removes answers older than 24 h and reports files it did not write.

F5c (active Jarvis): the alert batch wakes Jarvis first (`[jarvis wake w-…] N událostí · cr-digest wake w-…`, ≤ 1 per
5 min, ≤ 60 a day, never during Lukáš's conversation or a pending proposal), and his answer to that turn (his last
text after the Stop, the body the Stop notification shows) is written as ONE `jsay|jblock|jask` line in his words;
`[ticho]` = nothing, no paste or no answer within 3 min = the batch's F3 templates. New sources: stuck (busy without
a sign of life for 30 min), crashed (gone/dead mid-work or with Jarvis's task), usage crossing 80/90 %, and a round
every 30 min. `<state>/wake-off` switches the wakes off (templates only), the saver does the same while Jarvis's own
account is spent (≥ 95 % 7 d / ≥ 85 % 5 h). `alerts` in status.json adds {wake: on|<why off>, saver}.

F6b: jarvisdecide.Morning says once a day, on Lukáš's first sign of life after the night (at 9:00 at the latest), what he
has to decide: a line of the code's own, without a wake; its state is `morning` in d-state.json.

F6b: jarvisgoal.GoalWorker tells Lukáš about every approval of a goal and pushes the approved goals on (at most one a
tick), by the rules of jarvisgoal.check; its state is `goals` in d-state.json, its verdicts `<state>/goal-push.json`.

Voice assistant: jarvisvoice.FlushTrigger starts a detached `cr-voice flush` when a dictated note is due for the wiki
(a stat per tick, nothing waits for the wiki).

jarvisrestart.RestartWorker lets the sessions a restart interrupted go on and confirms the folder-trust dialog; its state is
`restart` in d-state.json.

F5g: jarvisguard.Guard looks at Jarvis himself in every tick (dialog, not running, no registry record, tmux silent) and
tells Lukáš once per outage, with the reason when three wakes in a row did not get through (F6a); its state is `guard` in
d-state.json.
"""
import argparse
import fcntl
import json
import os
import signal
import sys
import time
import traceback

sys.path.insert(0, os.path.dirname(os.path.realpath(__file__)))
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402
import jarviswatch as JW  # noqa: E402

TICK_S = 5
DURATION_S = 55
PANES_EVERY_MS = 4000  # every tick: a session the app has just opened may stand on its trust dialog
USAGE_EVERY_MS = 30000
GONE_KEEP_MS = 3600 * 1000
LOG_MAX = 256 * 1024
INTEGRITY_EVERY_MS = 60000
# One failed `list-panes` (timeout under load) must not make every session without a live registry record vanish
# and come back as "zmizela" and "nová": the last good answer stands in for this long, and when there is none,
# sessions that drop out are carried over unchanged instead of being called gone.
PANES_STALE_OK_MS = 60000
# an approved action may wait for cr-session (open: up to ~8 s for the registry, close: facts twice)
JO_MIN_TIME_LEFT_S = 30
LAST_LOOK_S = 2


class Daemon:
    def __init__(self, env):
        self.env = env
        st = J.read_json(env.path("d-state.json"), {}) or {}
        prev = J.read_json(env.path("status.json"), {}) or {}
        self.reader = J.EventsReader(st.get("reader"))
        self.fold = J.Fold(st.get("fold"))
        self.gen = max(_i(st.get("gen")), _i(prev.get("gen")))
        self.prev = prev.get("sessions") if isinstance(prev.get("sessions"), dict) else {}
        self.first = not self.prev
        self.started = env.now_ms()
        self.tr_cache = {}
        # Seed the transcript cache from the last status: a new cron run does not re-read 50 transcript tails. Every
        # field of transcript_info must be here (F5g O1: `question` was not, and 119 of 121 questions came without
        # their text); `_safe` = escaped already; another `trV` = read by an older version, so read again.
        for s in self.prev.values():
            if isinstance(s, dict) and s.get("transcript") and s.get("trKey") and s.get("trV") == J.TR_V:
                self.tr_cache[s["transcript"]] = (s["trKey"], {
                    "_key": s["trKey"], "_safe": True, "question": s.get("question"), "questionEnd": -1,  # cut already
                    "questionCut": s.get("questionCut"), "questionHash": s.get("questionHash"),
                    "title": s.get("title"), "lastPrompt": s.get("lastPrompt"),
                    "lastPromptMs": s.get("lastPromptMs"), "lastHumanMs": s.get("lastHumanMs"),
                    "lastWordMs": s.get("lastWordMs"),
                    "lastAssistantMs": s.get("lastAssistantMs"),
                    "endsWithQuestion": s.get("endsWithQuestion"), "ask": s.get("ask"),
                    # live 2026-11-10: without it every new cron run dropped `limit` of a session that stands on
                    # its limit (its transcript does not change, so the seeded entry is used as it is)
                    "limitHit": s.get("limit") if isinstance(s.get("limit"), dict) else None})
        # F5d: the screen readings of claude without a record carry over (their hysteresis, rev-f5d)
        for s in self.prev.values():
            if isinstance(s, dict) and s.get("noRegistry") and isinstance(s.get("screenPane"), str):
                self.tr_cache[("screen", s["screenPane"])] = (0, s.get("screen"), s.get("screen"))
        self.fetched, self.panes_at, self.live_key = None, 0, None
        self.good_panes, self.good_at = None, 0
        self.usage, self.usage_at = {}, 0
        self.errors = []
        self.mail = M.MailWorker(env, log=self.log)
        self.watch = JW.WatchWorker(env, log=self.log)
        # F3: its state rides in d-state.json (no new file rewritten every tick, the live-file canary knows that one),
        # written ahead of every alert line and wake (rev-f3 LOW5). Imported lazily (LOW10): a broken jarvisalert
        # costs the alerts, never the picture, the mail or the watches.
        self.alerts = None
        self._alerts_state = st.get("alerts")
        try:
            import jarvisalert as JA
            self.alerts = JA.AlertWorker(env, st.get("alerts"), mail=self.mail.mail, log=self.log,
                                         persist=self._write_dstate)
        except Exception:
            self.log("alerts off: " + traceback.format_exc(limit=3))
        # F5g: is Jarvis himself all right (one line per outage, one when it is over); lazy like the alerts
        self.guard = None
        self._guard_state = st.get("guard")
        try:
            import jarvisguard as JG
            self.guard = JG.Guard(env, st.get("guard"), mail=self.mail.mail, log=self.log, persist=self._write_dstate)
        except Exception:
            self.log("guard off: " + traceback.format_exc(limit=3))
        # F5d: Jarvis's own account (autopick among the slots in <state>/accounts); lazy like the alerts
        self.acct = None
        self._acct_state = st.get("acct")
        try:
            import jarvisacct as JC
            self.acct = JC.AccountWorker(env, st.get("acct"), mail=self.mail.mail, log=self.log, guard=self.guard)
        except Exception:
            self.log("acct off: " + traceback.format_exc(limit=3))
        # F5g V3: Jarvis's fresh conversation once a day (`/clear`, then its name); lazy, and only next to a working guard
        self.fresh = None
        self._fresh_state = st.get("fresh")
        try:
            import jarvisfresh as JF
            self.fresh = JF.FreshWorker(env, st.get("fresh"), mail=self.mail.mail, log=self.log,
                                        persist=self._write_dstate, guard=self.guard)
            if self.alerts:
                self.alerts.fresh_open = self.fresh.open
            if self.acct:
                self.acct.fresh_holds = self.fresh.holds_switch
        except Exception:
            self.log("fresh off: " + traceback.format_exc(limit=3))
        # F5f: another session's account switch (the app's answers, the process check, the fixed "pokračuj"); lazy
        self.switch = None
        self._switch_state = st.get("sw")
        try:
            import jarvisswitch as JS
            self.switch = JS.SwitchWorker(env, st.get("sw"), mail=self.mail.mail, log=self.log)
        except Exception:
            self.log("switch off: " + traceback.format_exc(limit=3))
        # F6b: the morning line (what Lukáš has to decide); lazy like the rest
        self.morning = None
        self._morning_state = st.get("morning")
        try:
            import jarvisdecide as JD
            self.morning = JD.Morning(env, st.get("morning"), mail=self.mail.mail, log=self.log,
                                      persist=self._write_dstate)
        except Exception:
            self.log("morning off: " + traceback.format_exc(limit=3))
        self.goals = None
        self._goals_state = st.get("goals")
        try:
            import jarvisgoal as JG
            self.goals = JG.GoalWorker(env, st.get("goals"), mail=self.mail.mail, log=self.log,
                                       persist=self._write_dstate)
        except Exception:
            self.log("goals off: " + traceback.format_exc(limit=3))
        # the voice assistant: starts a detached flusher when a dictated note is due for the wiki; lazy like the rest
        self.voice = None
        try:
            import jarvisvoice as JV
            self.voice = JV.FlushTrigger(env)
        except Exception:
            self.log("voice off: " + traceback.format_exc(limit=3))
        # after a restart of the box the interrupted sessions go on; the folder-trust dialog is confirmed; lazy
        self.restart = None
        self._restart_state = st.get("restart")
        try:
            import jarvisrestart as JR
            self.restart = JR.RestartWorker(env, st.get("restart"), mail=self.mail.mail, log=self.log,
                                            persist=self._write_dstate)
        except Exception:
            self.log("restart off: " + traceback.format_exc(limit=3))
        self.time_left = lambda: 60.0
        self.look_s = 0.0
        self.integrity, self.integrity_at = [], 0
        self.archive_pruned = False
        # lines read but not archived yet: a tick that fails in this process keeps them for the next one
        self.archive_pending = []

    def tick(self):
        env = self.env
        now, t0 = env.now_ms(), time.monotonic()
        regs = J.read_registry(env)
        live_key = sorted((r.pid, r.proc_start) for r in regs if r.alive)
        # a failed answer is retried on the next tick (fetched stays None)
        if self.fetched is None or live_key != self.live_key or now - self.panes_at >= PANES_EVERY_MS:
            self.fetched, self.panes_at, self.live_key = env.tmux_panes(), now, live_key
            if self.fetched is not None:
                self.good_panes, self.good_at = self.fetched, now
        tmux_ok = self.fetched is not None
        panes = self.fetched if tmux_ok else (
            self.good_panes if self.good_panes is not None and now - self.good_at <= PANES_STALE_OK_MS else None)
        self_name = J.resolve_self(env, regs, panes, ancestor=False)
        new = self.reader.read(env.events_path)
        self.archive_pending.extend(self.reader.lines)
        for e in new:
            self.fold.apply(e, ignore=self_name)
        self.mail.on_events(new)
        self.fold.prune(now)
        if now - self.usage_at >= USAGE_EVERY_MS:
            self.usage, self.usage_at = J.read_usage(env, now), now
        sessions = J.build_sessions(env, regs, panes, J.read_manifest(env), self.fold, self_name,
                                    self.tr_cache, now)
        self.look_s = time.monotonic() - t0
        changed = self._diff(sessions, now, tmux_ok)
        if changed:
            self.gen += 1
            for name in changed:
                sessions[name]["changedGen"] = self.gen
        self.prev = sessions
        self.first = False
        if now - self.integrity_at >= INTEGRITY_EVERY_MS:
            self.integrity_at = now
            # before status.json, so it must never throw: an unreadable install record would otherwise stop the
            # whole picture every tick (rev-f2a LOW4)
            self.integrity = self._integrity()
            if self.integrity:
                self.log("Jarvisovy nástroje se změnily mimo instalaci: " + ", ".join(self.integrity[:8]))
        closed = J.read_closed(env)
        for c in closed:
            c["title"] = J.safe_text(c.get("title"), 100) or None
        status = {
            "v": 1, "gen": self.gen, "at": now, "d_heartbeat": now, "d_pid": os.getpid(), "d_started": self.started,
            "self": self_name, "tmuxOk": tmux_ok,
            "tmuxAgeMs": (now - self.good_at) if self.good_panes is not None else None,
            "registryRecords": len(regs), "registryLive": sum(1 for r in regs if r.alive),
            "eventsRotations": self.reader.rotations,
            "counts": _counts(sessions),
            "inbox": [{"name": s["name"], "short": s["short"], **s["attention"]} for s in J.inbox(sessions)],
            "usage": self.usage, "closed": closed, "errors": self.errors[-5:], "integrity": self.integrity,
            "watches": self.watch.summary, "alerts": self.alerts.summary if self.alerts else None,
            "jarvisAccount": self.acct.summary if self.acct else None,
            "sessions": sessions,
        }
        J.atomic_write(env.path("status.json"), json.dumps(status, ensure_ascii=False, separators=(",", ":")))
        # F5g: before d-state.json, which takes its count along, and before the mail, which may wait 20 s
        if self.guard:
            try:
                self.guard.tick(sessions, self_name, panes is not None, now, self.usage)
            except Exception:
                self.log("guard: " + traceback.format_exc(limit=3))
        self._write_dstate()
        # after the cursor is saved, so a line is never archived twice: a tick that fails earlier keeps its lines in
        # archive_pending for the next tick of this process, and a new cron process re-reads them from the old cursor
        # (a crash right here loses one tick of history at most)
        self._archive(now)
        # before the mail, which may wait, and at any second of the run: Lukáš stands in front of this dialog
        self._trust(sessions)
        # after status.json: a delivery may wait up to 20 s for its confirmation, the picture must not wait for it
        try:
            self.mail.tick(sessions, self.fold, now, self.time_left)
        except Exception:
            self.log("mail: " + traceback.format_exc(limit=3))
        # after the mail: a watch tick may wait for GitHub; its summary reaches status.json on the next tick
        try:
            self.watch.tick(new, sessions, self.fold, self.usage, now, self.time_left)
        except Exception:
            self.log("watch: " + traceback.format_exc(limit=3))
        if self.restart and self.time_left() >= JO_MIN_TIME_LEFT_S:
            try:
                if self.restart.tick(sessions, env.now_ms(), self.time_left):
                    self._write_dstate()
            except Exception:
                self.log("restart: " + traceback.format_exc(limit=3))
        # F3, after the watches (a watch fired in this tick is told in this tick): the heartbeat, the alerts, and
        # the wake, which may wait ~10 s for its confirmation like a delivery. Its state is written at once when it
        # changed, so a crash right after an alert never tells it twice.
        try:
            if self.alerts and self.alerts.tick(new, sessions, self.fold, now, self_name, self.time_left):
                self._write_dstate()
        except Exception:
            self.log("alerts: " + traceback.format_exc(limit=3))
        if self.morning:
            try:
                if self.morning.tick(sessions, now):
                    self._write_dstate()
            except Exception:
                self.log("morning: " + traceback.format_exc(limit=3))
        if self.goals:
            try:
                self.goals.tick(sessions, self.fold, self.usage, now, self.time_left)
            except Exception:
                self.log("goals: " + traceback.format_exc(limit=3))
        # F5d: after the alerts (an open wake holds a switch back); its summary reaches status.json next tick
        if self.acct and self.time_left() >= JO_MIN_TIME_LEFT_S:
            try:
                wake_open = bool(self.alerts and self.alerts.state.get("wb"))
                if self.acct.tick(sessions, self_name, now, self.fold, self.usage or None, wake_open,
                                  tmux_ok=panes is not None):
                    self._write_dstate()
            except Exception:
                self.log("acct: " + traceback.format_exc(limit=3))
        # F5g V3: after the account (a switch he waits for goes first)
        if self.fresh and self.alerts and self.acct and self.guard:
            try:
                if self.fresh.tick(sessions, self_name, self.fold, env.now_ms(), self.alerts.state, self.acct.state,
                                   tmux_ok, self.time_left):
                    self._write_dstate()
            except Exception:
                self.log("fresh: " + traceback.format_exc(limit=3))
        # F5f: after Jarvis's own account; before the mail's next tick picks up the "pokračuj" it may queue
        if self.switch:
            try:
                if self.switch.tick(sessions, now, self.usage or None):
                    self._write_dstate()
            except Exception:
                self.log("switch: " + traceback.format_exc(limit=3))
        if self.voice:
            try:
                self.voice.tick(now)
            except Exception as e:  # only the type: its files hold what Lukáš dictated
                self.log("voice: " + type(e).__name__)
        # F4, last: proposals past their 10 minutes expire, and an approved action whose detached runner never
        # started (the prompt hook could not spawn it) runs here, only with time left for cr-session's wait
        if self.time_left() >= JO_MIN_TIME_LEFT_S:
            try:
                import jarvisops as JO
                JO.Ops(env, mail=self.mail.mail).sweep(now, sessions, self.fold)
            except Exception:
                self.log("ops: " + traceback.format_exc(limit=3))
        return status

    def _trust(self, sessions):
        if self.restart:
            try:
                if self.restart.trust(sessions, self.env.now_ms(), self.time_left):
                    self._write_dstate()
            except Exception:
                self.log("trust: " + traceback.format_exc(limit=3))

    def last_look(self):
        """The folder trust once more at the end of a run: the next tick is 10 s after the last one. Writes no picture."""
        env = self.env
        if self.look_s > 1 or self.time_left() < 1:
            return  # a slow box: the run must end before cron starts the next one
        regs, panes = J.read_registry(env), env.tmux_panes()
        if panes is not None:
            self._trust(J.build_sessions(env, regs, panes, J.read_manifest(env), self.fold,
                                         J.resolve_self(env, regs, panes, ancestor=False), self.tr_cache, env.now_ms()))

    def _archive(self, now):
        """Keeps what the app's rotation drops (jarvislib EVENTS_ARCHIVE_*). Never stops the tick."""
        try:
            items = self.archive_pending
            if not os.path.exists(J.events_archive_dir(self.env)):
                items = J.seed_events_archive(self.env, self.env.events_path, self.reader.off, now)
            J.archive_events(self.env, items, now)
            self.archive_pending = []
            if not self.archive_pruned:
                self.archive_pruned = True
                J.prune_events_archive(self.env, now)
        except Exception:
            del self.archive_pending[:-20000]
            self.log("events archive: " + traceback.format_exc(limit=3))

    def _write_dstate(self):
        J.atomic_write(self.env.path("d-state.json"), json.dumps(
            {"v": 1, "gen": self.gen, "reader": self.reader.state(), "fold": self.fold.s,
             "alerts": self.alerts.state if self.alerts else self._alerts_state,
             "acct": self.acct.state if self.acct else self._acct_state,
             "guard": self.guard.state if self.guard else self._guard_state,
             "fresh": self.fresh.state if self.fresh else self._fresh_state,
             "morning": self.morning.state if self.morning else self._morning_state,
             "goals": self.goals.state if self.goals else self._goals_state,
             "restart": self.restart.state if self.restart else self._restart_state,
             "sw": self.switch.state if self.switch else self._switch_state},
            separators=(",", ":")))

    def _integrity(self):
        try:
            return M.integrity(os.path.dirname(os.path.realpath(__file__)), os.path.join(self.env.home, "jarvis"))
        except Exception as e:  # noqa: BLE001
            return [f"(kontrola selhala: {type(e).__name__})"]

    def _diff(self, sessions, now, tmux_ok=True):
        """Names whose significant fields changed since the last tick; carries prevState/changedGen forward."""
        changed = []
        for name, s in sessions.items():
            p = self.prev.get(name)
            if not isinstance(p, dict):
                s.update(prevState=None, changedAt=now, changedGen=0, new=not self.first)
                changed.append(name)
            elif J.significant(p) != J.significant(s):
                s.update(prevState=p.get("state"), changedAt=now, changedGen=0, new=False,
                         stopBg=self._stop_bg(name))
                changed.append(name)
            else:
                for k in ("prevState", "changedAt", "changedGen", "new", "stopBg"):
                    s[k] = p.get(k)
        # A session that vanished stays one hour as `gone`, so the delta can say so once.
        for name, p in self.prev.items():
            if name in sessions or not isinstance(p, dict):
                continue
            if not tmux_ok and p.get("state") != "gone":
                sessions[name] = p  # tmux did not answer: not seeing a session is not seeing it vanish
            elif p.get("state") != "gone":
                g = dict(p, prevState=p.get("state"), state="gone", attention=None, changedAt=now, new=False)
                sessions[name] = g
                changed.append(name)
            elif now - _i(p.get("changedAt")) < GONE_KEEP_MS:
                sessions[name] = p
        return changed

    def _stop_bg(self, name):
        st = (self.fold.s.get(name) or {}).get("stop") or {}
        return bool(st.get("bg"))

    def log(self, msg):
        self.errors.append({"at": self.env.now_ms(), "msg": msg[-300:]})
        self.errors = self.errors[-20:]
        p = self.env.path("jarvis-d.log")
        try:
            if os.path.exists(p) and os.path.getsize(p) > LOG_MAX:
                os.replace(p, p + ".1")
            with open(p, "a", encoding="utf-8") as f:
                f.write(time.strftime("%Y-%m-%dT%H:%M:%S ") + msg.replace("\n", " | ") + "\n")
        except OSError:
            pass


def _i(v):
    try:
        return int(v)
    except (TypeError, ValueError):
        return 0


def _counts(sessions):
    c = {}
    for s in sessions.values():
        if not s.get("self"):
            c[s["state"]] = c.get(s["state"], 0) + 1
    return c


def main(argv=None, env=None, sleep=time.sleep, monotonic=time.monotonic):
    ap = argparse.ArgumentParser(prog="jarvis-d", description="Jarvis read-only state daemon (cron, singleton).")
    ap.add_argument("--once", action="store_true", help="one tick and exit")
    ap.add_argument("--duration", type=float, default=DURATION_S, help="seconds to loop (default 55)")
    ap.add_argument("--tick", type=float, default=TICK_S, help="seconds between ticks (default 5)")
    a = ap.parse_args(argv)
    env = env or J.Env()
    # the log and the lock are created with open(); without this they come out 644 under cron's umask
    old_umask = os.umask(0o077)
    try:
        return _run(a, env, sleep, monotonic)
    finally:
        os.umask(old_umask)


def _run(a, env, sleep, monotonic):
    os.makedirs(env.state_dir, mode=0o700, exist_ok=True)
    lock = open(env.path("jarvis-d.lock"), "a+")
    try:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        lock.close()
        return 0  # another run holds it: that is the singleton working, not an error
    with lock:
        stop = []
        try:
            signal.signal(signal.SIGTERM, lambda *_: stop.append(1))
        except ValueError:
            pass  # not the main thread (tests)
        d = Daemon(env)
        end = monotonic() + (0 if a.once else a.duration)
        # --once (tests, by hand) may finish a delivery; a cron run never starts one it cannot finish before 55 s
        d.time_left = (lambda: 60.0) if a.once else (lambda: end - monotonic())
        while not stop:
            t0 = monotonic()
            try:
                d.tick()
            except Exception:
                d.log(traceback.format_exc(limit=3))
            if a.once or monotonic() + a.tick >= end:
                break
            sleep(max(0.0, a.tick - (monotonic() - t0)))
        if not a.once and not stop:
            sleep(max(0.0, end - LAST_LOOK_S - monotonic()))
            try:
                d.last_look()
            except Exception:
                d.log(traceback.format_exc(limit=3))
    return 0


if __name__ == "__main__":
    sys.exit(main())
