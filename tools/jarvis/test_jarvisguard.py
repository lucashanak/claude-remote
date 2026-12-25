"""Jarvis F5g: the guard of Jarvis himself (jarvisguard): what is an outage, one line per outage, one when it is over,
across new runs of jarvis-d. Fake box of jarvis_fixtures + the in-memory tmux of test_jarvismail; no real tmux.

PolicyTest gives the guard plain dicts, one new Guard (state through JSON) per simulated minute. DaemonTest is the
whole way: the registry files, the panes, a new jarvis-d process every minute, the alerts file.
"""
import datetime
import json
import os
import sys
import textwrap
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import jarvis_d  # noqa: E402
import jarvisalert as JA  # noqa: E402
import jarvisguard as JG  # noqa: E402
import jarvislib as J  # noqa: E402
import test_jarvismail as TM  # noqa: E402
from jarvis_fixtures import ev_line, user  # noqa: E402

JARVIS, OTHER = TM.JARVIS, TM.OTHER
MIN = 60 * 1000
DAY = 24 * 60
SID = "0000000b-0000-4000-8000-000000000000"
T = JG.TEXT
B = JG.BLOCKED
# Claude Code 2.1.34x after an account switch or a restart (2026-12-23): the focus may stand on the way out
OWNER_DIALOG = """  This session belongs to another account
  ❯ 1. Exit Claude Code
    2. Change login
    3. Copy to b@example.com and continue
  Enter to confirm · Esc to cancel
"""


class Base(TM.Base):
    def setUp(self):
        super().setUp()
        self.prompt(age_s=86400)
        self.t0 = self.fx.clock.ms
        self.g = None

    def tearDown(self):
        for c in self.tm.keys():
            self.assertIn(c[3:], (["Enter"], ["C-e", "C-u"]), c)  # never C-c, never Escape

    def lines(self):
        """[(minute, kind, text)] of what Lukáš was told, each under the name of Jarvis's session."""
        try:
            with open(self.env.alerts_path) as f:
                got = [a for a in map(JA.parse_alert, f) if a and "id" in a]
        except FileNotFoundError:
            return []
        self.names = {a["name"] for a in got}
        return [((a["ms"] - self.t0) // MIN, a["kind"], a["text"]) for a in got]

    def close_record(self, name=JARVIS, ms=None, durable=True):
        at = datetime.datetime.fromtimestamp((self.fx.clock.ms if ms is None else ms) / 1000, datetime.timezone.utc)
        self.fx.closed({"tmuxName": name, "at": at.strftime("%Y-%m-%dT%H:%M:%SZ"), "durable": durable, "by": "app:x"})


class PolicyTest(Base):
    def setUp(self):
        super().setUp()
        self.usage = {}
        self.name, self.others, self.dstate = JARVIS, {}, None

    def me(self, state="idle", **kw):
        return dict({"name": JARVIS, "self": True, "state": state, "pid": 11, "sessionId": SID, "verified": True,
                     "waitingFor": None, "stateSince": self.fx.clock.ms}, **kw)

    def run_min(self, minutes, me=None, tmux_ok=True, self_name=JARVIS, step=1):
        """`minutes` of a state, one new process (its state through JSON) per `step` minutes."""
        for _ in range(0, minutes, step):
            g = JG.Guard(self.env, self.dstate, mail=self.m, persist=lambda: None)
            sessions = dict(self.others)
            m = me() if callable(me) else me
            if m:
                sessions[self.name] = m
            g.tick(sessions, self_name, tmux_ok, self.fx.clock.ms, self.usage)
            self.dstate = json.loads(json.dumps(g.state))
            self.g = g
            self.fx.clock.advance(step * 60)

    def ok(self, minutes=5, **kw):
        self.run_min(minutes, lambda: self.me(**kw))

    def dialog(self, minutes, **kw):
        self.run_min(minutes, lambda: self.me("waiting", waitingFor="dialog open", **kw))

    def test_a_dialog_is_told_once_and_its_end_once(self):
        self.ok()
        self.dialog(30)
        self.ok(10)
        self.assertEqual(self.lines(), [(15, "jblock", T["dialog"]), (37, "jsay", JG.UP_TEXT)])
        self.assertEqual(self.names, {JARVIS})  # the app replaces the warning only by a line of the same session

    def test_a_dialog_of_three_days_is_reminded_every_twelve_hours(self):
        self.ok()
        self.run_min(3 * DAY, lambda: self.me("waiting"), step=2)
        self.assertEqual([m for m, _k, _t in self.lines()], [15 + n * DAY // 2 for n in range(6)])

    def test_nine_minutes_are_no_outage(self):
        self.ok()
        self.run_min(9, self.me("dead", pid=None))
        self.ok()
        self.assertEqual(self.lines(), [])

    def test_every_state_that_is_no_proof_of_life(self):
        inferred = self.me("idle", noRegistry=True, verified=False, stateInferred=True)
        trust = self.me("waiting", noRegistry=True, verified=False, waitingFor=J.TRUST_CZ)
        for me, tmux_ok, why in ((self.me("dead", pid=None), True, "down"), (None, True, "down"),
                                 (self.me("gone"), True, "down"), (self.me("missing", pid=None), True, "down"),
                                 (inferred, True, "start"), (trust, True, "start"),
                                 (self.me("idle"), False, "tmux"), (self.me("idle", verified=False), True, "unknown"),
                                 (self.me("unknown"), True, "unknown"), ({"name": JARVIS, "state": "unknown"}, True,
                                                                         "unknown")):
            self.setUp()
            self.ok()
            self.run_min(20, me, tmux_ok)
            self.assertEqual(self.lines(), [(15, "jblock", T[why])], (me, tmux_ok))

    def test_a_change_of_the_reason_is_no_new_outage(self):
        self.ok()
        self.dialog(15)
        self.run_min(30, self.me("dead", pid=None))
        self.assertEqual(len(self.lines()), 1)

    def test_w3_reasons_that_take_turns_are_one_outage(self):
        self.ok()
        for _ in range(3):
            self.run_min(6, self.me("dead", pid=None))
            self.dialog(6)
        self.assertEqual([(m, t) for m, _k, t in self.lines()], [(15, T["dialog"])])

    def test_only_watched_time_counts(self):
        self.ok()
        self.dialog(6)
        self.fx.clock.advance(8 * 3600)  # the box was off
        self.dialog(6)
        self.assertEqual(self.lines(), [])
        self.ok()
        self.assertEqual(self.lines(), [])

    def test_a_hole_in_the_watching_keeps_what_was_told(self):
        self.ok()
        self.dialog(15)
        self.fx.clock.advance(3600)
        self.dialog(15)
        self.assertEqual(len(self.lines()), 1)
        self.ok()
        self.assertEqual([k for _m, k, _t in self.lines()], ["jblock", "jsay"])

    def test_a_crash_loop_is_one_outage(self):
        self.ok()
        for _ in range(20):
            self.run_min(1, self.me("dead", pid=None))
            self.ok(1)
        self.assertEqual([k for _m, k, _t in self.lines()], ["jblock"])

    def test_closed_on_purpose_is_silence(self):
        self.ok()
        self.close_record()
        self.run_min(180, None)
        self.assertEqual(self.lines(), [])
        # 200 later closes push his record out of the window: he stays closed; and tmux may go down as well
        for _ in range(201):
            self.close_record("claude-server-x")
        self.run_min(30, None)
        self.run_min(30, None, tmux_ok=False)
        self.assertEqual(self.lines(), [])
        self.ok()
        self.dialog(15)  # opened again: watched again
        self.assertEqual([t for _m, _k, t in self.lines()], [T["dialog"]])
        self.ok()
        self.run_min(15, None)  # and this time nobody closed him
        self.assertEqual([t for _m, _k, t in self.lines()], [T["dialog"], JG.UP_TEXT, T["down"]])

    def test_closing_a_told_outage_ends_it_without_a_word(self):
        self.ok()
        self.dialog(15)
        self.close_record()
        self.run_min(30, None)
        self.ok()
        self.assertEqual([k for _m, k, _t in self.lines()], ["jblock"])

    def test_only_his_own_last_durable_fresh_close_counts(self):
        for rec in ({"ms": self.fx.clock.ms - 10 * MIN}, {"durable": False}, {"name": OTHER}, None):
            self.setUp()
            self.ok()
            if rec:
                self.close_record(**rec)
            self.run_min(20, None)
            self.assertEqual([t for _m, _k, t in self.lines()], [T["down"]], rec)
        self.setUp()
        self.ok()
        self.close_record()
        self.run_min(20, self.me("dead", pid=None))  # closed once, and his pane stands there without claude
        self.assertEqual(len(self.lines()), 1)

    def test_r8_gone_after_he_was_opened_again_is_no_close(self):
        self.ok()
        self.dialog(3)
        self.close_record()  # closed in the app, opened again, on the dialog again: he was never healthy in between
        self.run_min(1, None)
        self.dialog(5)
        self.run_min(15, None)
        self.assertEqual([t for _m, _k, t in self.lines()], [T["down"]])

    def test_n3_a_close_recorded_just_before_the_last_look_counts(self):
        self.ok()
        self.close_record(ms=self.fx.clock.ms - 90 * 1000)  # the last tick saw his session 60 s ago
        self.run_min(20, None)
        self.assertEqual(self.lines(), [])

    def test_r8_a_guard_that_never_saw_him_asks_when_he_last_started(self):
        def self_at(days):
            t = self.t0 / 1000 - days * 86400
            os.utime(self.env.path("self"), (t, t))
        for started, silent in ((1, False), (30, True)):
            self.setUp()
            self.close_record(ms=self.t0 - 20 * DAY * MIN)
            self_at(started)
            self.run_min(20, None)
            self.assertEqual([t for _m, _k, t in self.lines()], [] if silent else [T["down"]], started)
        self.setUp()
        self.close_record()
        os.unlink(self.env.path("self"))
        self.run_min(20, None)
        self.assertEqual([t for _m, _k, t in self.lines()], [T["down"]])

    def limit(self, five=100, hit=None, age_s=0):
        self.usage = {"default": {"fiveHour": five, "sevenDay": 40, "ageS": age_s}}
        ms = self.fx.clock.ms if hit is None else hit
        return lambda: self.me("waiting", waitingFor="dialog open", cfgDir=os.path.join(self.fx.home, ".claude"),
                               account="other", limit={"ms": ms, "text": "limit"})

    def test_the_limits_own_dialog_pauses_the_count(self):
        self.ok()
        self.dialog(6)
        lim = self.limit()
        self.run_min(300, lim)
        self.assertEqual(self.lines(), [])
        self.usage["default"]["fiveHour"] = 3  # the reset: the dialog stands on, and the count goes on from 6 min
        self.run_min(3, lim)
        self.assertEqual(self.lines(), [])
        self.run_min(2, lim)
        self.assertEqual([t for _m, _k, t in self.lines()], [T["dialog"]])

    def test_a_limit_is_an_excuse_only_when_fresh_and_his_own(self):
        for kw in ({"five": 99}, {"age_s": 3600}, {"hit": self.fx.clock.ms - 60 * MIN}):
            self.setUp()
            self.ok()
            self.run_min(20, self.limit(**kw))
            self.assertEqual(len(self.lines()), 1, kw)
        self.setUp()
        self.ok()
        lim = self.limit()
        self.usage = {"other": self.usage["default"]}  # the manifest's account is spent, not the one he runs on
        self.run_min(20, lim)
        self.assertEqual(len(self.lines()), 1)

    def test_busy_without_a_sign_of_life(self):
        tr = self.fx.transcript("/home/u/jarvis", SID, [user("x")])
        since = self.fx.clock.ms
        os.utime(tr, (since / 1000, since / 1000))
        self.ok(35, state="busy", stateSince=since, transcript=tr)
        self.assertEqual(self.lines(), [])
        self.ok(10, state="busy", stateSince=since, transcript=tr)
        self.assertEqual(self.lines(), [(40, "jblock", T["silent"])])
        # a turn that has just begun over an old transcript
        self.setUp()
        now = self.fx.clock.ms
        os.utime(tr, (now / 1000 - 7200,) * 2)
        self.ok(20, state="busy", stateSince=now, transcript=tr)
        self.assertEqual(self.lines(), [])
        # one that writes, itself or through its agents, is at work for as long as it likes
        self.setUp()
        sub = os.path.join(tr[:-6], "subagents")
        os.makedirs(sub, exist_ok=True)
        with open(os.path.join(sub, "a.jsonl"), "w") as f:
            f.write("{}\n")
        for _ in range(9):
            os.utime(os.path.join(sub, "a.jsonl"), (self.fx.clock.ms / 1000,) * 2)
            self.ok(20, state="busy", stateSince=since, transcript=tr)
        self.assertEqual(self.lines(), [])

    def test_quiet_mode_puts_the_lines_off(self):
        JA.write_mode(self.env, "dnd")
        self.ok()
        self.dialog(30)
        self.assertEqual(self.lines(), [])
        self.assertEqual(self.g.state["toldAt"], 0)
        JA.write_mode(self.env, "normal")
        self.dialog(3)
        self.assertEqual([k for _m, k, _t in self.lines()], ["jblock"])
        JA.write_mode(self.env, "dnd")
        self.ok(10)
        self.assertEqual(len(self.lines()), 1)
        JA.write_mode(self.env, "normal")
        self.ok(1)
        self.assertEqual([k for _m, k, _t in self.lines()], ["jblock", "jsay"])

    def test_lukas_at_jarvis_keyboard_puts_the_line_off(self):
        self.ok()
        for _ in range(15):
            self.tm.panes["%1"].activity = [self.fx.clock.ms // 1000 - 30]
            self.dialog(1)
        self.assertEqual(self.lines(), [])
        self.dialog(3)
        self.assertEqual(len(self.lines()), 1)

    def test_a_renamed_jarvis_is_found_by_his_process_then_by_the_alias(self):
        new = "claude-server-jarvis-yolo--velitel"
        self.ok()
        self.name = new  # `<state>/self` still holds the old name
        self.ok(20)
        self.assertEqual(self.lines(), [])
        self.assertEqual(self.g.state["name"], new)
        self.run_min(15, self.me("dead", pid=None))  # and he is watched under it, dead as well
        self.assertEqual(len(self.lines()), 1)
        self.assertEqual(self.names, {new})
        self.setUp()
        self.ok()
        self.name = "claude-server-x-yolo--jarvis"
        self.ok(20, pid=77, sessionId="other")
        self.assertEqual((self.lines(), self.g.state["name"]), ([], self.name))

    def test_the_pid_of_another_session_is_not_jarvis(self):
        self.ok()
        self.others = {OTHER: self.me(name=OTHER, sessionId="another")}  # the box restarted, the pid came round
        self.run_min(15, None)
        self.assertEqual([t for _m, _k, t in self.lines()], [T["down"]])

    def test_the_last_known_name_stands_in_for_a_missing_self_file(self):
        self.ok()
        self.run_min(15, None, self_name=None)
        self.assertEqual(len(self.lines()), 1)
        self.setUp()
        self.run_min(30, None, self_name=None)  # a box without Jarvis
        self.assertEqual(self.lines(), [])

    # ------------------------------------------------------------- idle, and no wake gets through

    def wake(self, ev="wake-fallback", **kw):
        with self.m.lock():
            self.m.log(ev, **kw)

    def held(self, *whys, every=31):
        for w in whys:
            self.ok(every)
            self.wake(why=w)

    def test_three_wakes_in_a_row_that_could_not_reach_him(self):
        for w in ("draft", "mode", "no-claude", "selector", "time/draft"):
            self.setUp()
            self.held(*["hold:" + w] * 3)
            self.ok(1)
            self.assertEqual([t for _m, _k, t in self.lines()], [B[w.removeprefix("time/")]], w)
        self.ok(60)
        self.assertEqual(len(self.lines()), 1)
        self.wake("wake", result="delivered")
        self.ok(5)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["draft"], JG.UP_BLOCKED_TEXT])

    def test_r8_unreachable_is_reminded_only_after_another_failure(self):
        self.held(*["hold:draft"] * 3)
        self.run_min(3 * DAY, lambda: self.me(), step=2)
        self.assertEqual(len(self.lines()), 1)
        self.wake(why="hold:draft")
        self.ok(4)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["draft"]] * 2)

    def test_r8_another_process_starts_the_count_of_wakes_again(self):
        self.held("hold:draft", "hold:draft")
        self.ok(31, pid=12)
        self.wake(why="hold:draft")
        self.ok(3, pid=12)
        self.assertEqual(self.lines(), [])

    def unreachable(self):
        """He was told "he runs, but no wake reaches him". Returns the minute it is now."""
        self.setUp()
        self.held(*["hold:draft"] * 3)
        self.ok(2)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["draft"]])
        return (self.fx.clock.ms - self.t0) // MIN

    def test_t1_another_outage_after_unreachable_is_a_new_one(self):
        for me, why in ((self.me("dead", pid=None), "down"), (None, "down"), (self.me("waiting"), "dialog")):
            m = self.unreachable()
            self.run_min(60, me)
            self.assertEqual(self.lines()[1:], [(m + 10, "jblock", T[why])], why)  # 10 min of ITS own, then once
            self.ok()
            self.assertEqual([t for _m, _k, t in self.lines()[2:]], [JG.UP_TEXT], why)

    def test_t1_a_short_outage_after_unreachable_says_only_the_end_of_what_was_told(self):
        self.unreachable()
        self.run_min(9, self.me("dead", pid=None))
        self.ok()
        self.assertEqual([t for _m, _k, t in self.lines()], [B["draft"], JG.UP_BLOCKED_TEXT])

    def test_w3_a_moment_without_an_answer_does_not_reach_him(self):
        for kw in ({"me": self.me(), "tmux_ok": False}, {"me": None, "tmux_ok": False},
                   {"me": self.me("waiting", waitingFor="dialog open")}, {"me": self.me("unknown")}):
            self.unreachable()
            self.run_min(1, **kw)
            self.ok(10)
            self.assertEqual(len(self.lines()), 1, kw)  # the draft still lies in his box
            self.wake("wake", result="delivered")
            self.ok(5)
            self.assertEqual([t for _m, _k, t in self.lines()], [B["draft"], JG.UP_BLOCKED_TEXT], kw)

    def test_w3_another_process_after_unreachable_can_be_reached(self):
        self.unreachable()
        self.run_min(1, self.me(), tmux_ok=False)
        self.ok(pid=12)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["draft"], JG.UP_BLOCKED_TEXT])

    def test_t1_a_switch_after_unreachable_may_say_he_is_down(self):
        self.unreachable()
        self.assertTrue(self.g.claim(self.fx.clock.ms))
        self.assertFalse(self.g.claim(self.fx.clock.ms))
        self.dstate = json.loads(json.dumps(self.g.state))
        self.run_min(30, self.me("dead", pid=None))
        self.assertEqual(len(self.lines()), 1)  # the switch said it
        self.ok()
        self.assertEqual([t for _m, _k, t in self.lines()[1:]], [JG.UP_TEXT])

    def test_g18_wakes_before_a_silent_tmux_do_not_count(self):
        self.held("hold:draft", "hold:draft")
        self.run_min(2, self.me(), tmux_ok=False)
        self.held("hold:draft")
        self.ok(3)
        self.assertEqual(self.lines(), [])

    def test_g08_a_claim_is_saved_at_once(self):
        saved = []
        g = JG.Guard(self.env, None, mail=self.m, persist=lambda: saved.append(g.state["toldAt"]))
        self.assertTrue(g.claim(self.fx.clock.ms))
        self.assertEqual(saved, [self.fx.clock.ms])

    def test_what_is_no_unreachable_jarvis(self):
        for whys, every in ((["hold:draft"] * 2, 70), (["hold:conversation"] * 5, 31),
                            (["hold:proposal", "hold:gap", "saver", "hold:time", "hold:question", "hold:time/gap", "hold:busy", "wake-off",
                              "no-reply"], 31)):
            self.setUp()
            self.held(*whys, every=every)
            self.ok(1)
            self.assertEqual(self.lines(), [], whys)

    def test_a_wake_or_a_prompt_that_got_through_starts_again(self):
        for through in (lambda: self.wake("wake", result="delivered"), lambda: self.wake("wake-said", kind="jsay"),
                        lambda: self.wake("wake-enter", result="delivered")):
            self.setUp()
            self.held("hold:draft", "hold:draft")
            through()
            self.held("hold:draft")
            self.ok(1)
            self.assertEqual(self.lines(), [])
        self.setUp()
        self.held("hold:draft", "hold:draft", "hold:draft")
        self.fx.clock.advance(1)
        self.prompt(age_s=0)
        self.ok(5)
        self.assertEqual(self.lines(), [])

    def test_f6a_three_batches_in_a_quarter_of_an_hour_say_why_and_what_to_do(self):
        """24. 12.: 31 wakes in a row ended in `screen-unknown` and nobody was told."""
        for w, word in (("screen-unknown", "/rename jarvis"), ("waiting", "dialogu"), ("selector", "samotný Enter"),
                        ("no-claude", "Spusťte"), ("dead", "Spusťte"), ("draft", "smažte"), ("mode", "na konec"),
                        ("unknown", "Otevřete")):
            self.setUp()
            self.held("hold:" + w, "hold:" + w, every=6)
            self.ok(5)
            self.assertEqual(self.lines(), [], w)
            self.held("hold:conversation", "hold:proposal", "hold:question", "hold:gap", "saver", "hold:" + w, every=6)
            self.ok(1)
            self.assertEqual([(k, t) for _m, k, t in self.lines()], [("jblock", B[w])], w)
            self.assertIn(word, B[w])
            self.held(*["hold:" + w] * 5)
            self.assertEqual(len(self.lines()), 1, w)

    def test_f6a_wakes_he_took_and_did_not_answer(self):
        for w in ("no-reply", "unreadable"):
            self.setUp()
            for n in range(3):
                self.assertEqual(self.lines(), [], w)
                self.ok(6)
                self.wake("wake", result="delivered")
                self.ok(3)
                self.wake(why=w)
            self.ok(3)
            self.assertEqual([t for _m, _k, t in self.lines()], [B[w]], w)
            self.wake("wake", result="delivered")
            self.ok(4)
            self.assertEqual(len(self.lines()), 1, w)  # taken is not answered
            self.wake("wake-said", kind="silent")
            self.ok(4)
            self.assertEqual([t for _m, _k, t in self.lines()], [B[w], JG.UP_BLOCKED_TEXT], w)

    def test_f6a_the_reminder_after_twelve_hours_of_failures(self):
        self.held(*["hold:screen-unknown"] * 28)
        self.assertEqual([m for m, _k, _t in self.lines()], [93, 93 + 12 * 60])

    # ------------------------------------------------------------- the line of a wake left in his box

    WAKE = "w-20261224T101500-ab12"

    LINE = f"[jarvis wake {WAKE}] 1 událost · cr-digest wake {WAKE}"

    def claude_box(self, cols=80, on_key=lambda: None):
        """His box as Claude 2.1.358 draws it: wrapped at blanks, and C-u takes out one row of the screen."""
        orig, p = self.tm.__call__, self.tm.panes["%1"]

        def rows():
            return textwrap.wrap(p.box, cols - 3, break_on_hyphens=False) or [""]

        def tmux(args):
            if args[-2:] == ["C-e", "C-u"]:
                self.tm.calls.append(list(args))
                p.box = " ".join(rows()[:-1])
                on_key()
                return 0, ""
            if args[0] == "capture-pane" and p.box and p.raw is None:
                self.tm.calls.append(list(args))
                return 0, "\n".join(["● Hotovo", "─" * cols, "❯\u00a0" + "\n  ".join(rows()), "─" * cols, "  profile:x"])
            return orig(args)
        self.m.tmux = tmux

    def left(self, box=None, over=True, **kw):
        self.setUp()
        self.ok(5)
        self.tm.panes["%1"].box = self.LINE if box is None else box
        self.claude_box(**kw)
        if over:
            self.wake(wake=self.WAKE, why="no-reply")
        self.wake(wake="w-20261224T102500-cd34", why="hold:draft")

    def test_f6a_the_line_of_a_wake_that_is_over_is_taken_out(self):
        for cols, keys in ((200, 1), (80, 2), (45, 3)):
            self.left(cols=cols)
            self.ok(1)
            self.assertEqual((self.tm.panes["%1"].box, [c[3:] for c in self.tm.keys()]), ("", [["C-e", "C-u"]] * keys), cols)
            self.assertEqual([e["result"] for e in self.m.ledger() if e["ev"] == "wake-box"], ["cleared"])
            self.held("hold:draft")
            self.ok(1)
            self.assertEqual(self.lines(), [])  # the "draft" of that line is over with it
            self.held("hold:draft")
            self.ok(1)
            self.assertEqual(len(self.lines()), 1)  # the wake nobody answered is not

    def test_f6a_what_an_older_guard_left_of_the_line_is_taken_out_too(self):
        for box in (f"[jarvis wake {self.WAKE}] 1 událost · cr-digest wake", f"[jarvis wake {self.WAKE}] 12",
                    f"[jarvis wake {self.WAKE}] 3 události · cr-dig", f"[jarvis wake {self.WAKE}]"):
            self.left(box)
            self.ok(1)
            self.assertEqual(self.tm.panes["%1"].box, "", box)

    def test_f6a_the_next_row_goes_only_after_the_same_questions(self):
        p = lambda: self.tm.panes["%1"]  # noqa: E731
        for what, act in (("he types", lambda: setattr(p(), "activity", [self.fx.clock.ms // 1000])),
                          ("copy-mode", lambda: setattr(p(), "mode", "1")),
                          ("a dialog", lambda: setattr(p(), "raw", TM.screen(selector=True))),
                          ("other words", lambda: setattr(p(), "box", "ahoj")),
                          ("he works", lambda: self.fx.registry(JARVIS, 11, "%1", status="busy"))):
            self.left(cols=45, on_key=act)
            self.ok(1)
            self.assertEqual(len(self.tm.keys()), 1, what)
            self.assertEqual([e["result"] for e in self.m.ledger() if e["ev"] == "wake-box"], ["failed"], what)

    def test_f6a_wakes_whose_enter_gets_lost_are_told_though_the_box_is_emptied(self):
        """He takes no Enter: every wake leaves its line, every line is taken out, and that is no recovery."""
        self.ok(5)
        self.claude_box()
        for n in range(12):
            self.assertEqual(len(self.lines()), int(n >= 3), n)
            self.tm.panes["%1"].box = self.LINE
            self.wake("wake", result="uncertain:no-confirm", wake=self.WAKE)
            self.ok(3)
            self.wake(wake=self.WAKE, why="no-reply")
            self.ok(4)
            self.assertEqual(self.tm.panes["%1"].box, "")
        self.assertEqual([t for _m, _k, t in self.lines()], [B["no-enter"]])
        self.assertEqual([e["result"] for e in self.m.ledger() if e["ev"] == "wake-box"], ["cleared"] * 12)
        self.wake("wake", result="delivered")
        self.ok(4)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["no-enter"], JG.UP_BLOCKED_TEXT])

    def test_f6a_three_in_a_row_is_said_only_of_three_of_a_kind(self):
        for whys, text in ((["unreadable", "no-reply", "no-reply"], "Jarvis se probudí, ale neodpověděl, pane."),
                           (["no-reply", "no-reply", "unreadable"], "ale jeho odpověď nešla přečíst, pane."),
                           (["no-reply"] * 3, "třikrát po sobě neodpověděl")):
            self.setUp()
            for w in whys:
                self.ok(6)
                self.wake("wake", result="delivered")
                self.wake(why=w)
            self.ok(1)
            self.assertIn(text, self.lines()[-1][2], whys)
        # and a wake whose Enter did not go is no wake that he left without an answer
        self.setUp()
        self.held("hold:draft", "hold:draft")
        self.wake("wake", result="uncertain:marker-missing")
        self.held("no-reply")
        self.ok(1)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["no-enter"]])

    def test_f6a_a_prompt_does_not_mend_a_screen_that_cannot_be_read(self):
        def talk():
            self.fx.clock.advance(1)
            self.prompt(age_s=0)
        self.tm.panes["%1"].raw = "● Hotovo\n\n$ "
        for _ in range(4):
            self.held(*["hold:screen-unknown"] * 3)
            self.ok(2)
            talk()
            self.ok(10)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["screen-unknown"]])
        self.tm.panes["%1"].raw = None  # `/rename jarvis`, and the box is there
        talk()
        self.ok(5)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["screen-unknown"], JG.UP_BLOCKED_TEXT])
        self.held("hold:screen-unknown", "hold:screen-unknown")  # counted from the start
        self.ok(1)
        self.assertEqual(len(self.lines()), 2)

    def test_f6a_after_his_prompt_the_count_starts_again(self):
        self.held(*["hold:draft"] * 3)
        self.fx.clock.advance(1)
        self.prompt(age_s=0)
        self.held("hold:draft", "hold:draft")
        self.ok(1)
        self.assertEqual([k for _m, k, _t in self.lines()], ["jblock", "jsay"][:len(self.lines())])
        n = len(self.lines())
        self.held("hold:draft")
        self.ok(1)
        self.assertEqual(len(self.lines()), n + 1)

    def test_f6a_a_batch_lukas_took_over_starts_the_count_again(self):
        self.held("hold:draft", "hold:draft", "lukas-took-over", "hold:draft")
        self.ok(1)
        self.assertEqual(self.lines(), [])

    def test_f6a_the_line_goes_right_after_the_wake_that_left_it(self):
        self.ok(5)
        self.claude_box()
        self.tm.panes["%1"].box = self.LINE
        self.wake(wake=self.WAKE, why="no-reply")
        self.ok(1)
        self.assertEqual(self.tm.panes["%1"].box, "")

    def test_f6a_anything_else_in_the_box_stays(self):
        line = self.LINE
        for box in ("rozepsaný text", "[jarvis wake", f"[jarvis wake {self.WAKE}] 1 udělej", line[:-1] + "9", line + " a ještě", "Pane: " + line, "/clear"):
            self.left(box)
            self.ok(3)
            self.assertEqual((self.tm.panes["%1"].box, self.tm.keys()), (box, []), box)
        self.left(over=False)  # that wake is still under way: its Enter may come
        self.ok(3)
        self.assertEqual(self.tm.keys(), [])

    def test_f6a_no_key_into_a_dialog_or_over_somebodys_hands(self):
        for what in ("selector", "activity", "mode", "busy", "off"):
            self.left()
            p = self.tm.panes["%1"]
            if what == "selector":
                p.raw = TM.screen(box=p.box) + "\n  1. Ano\n❯ 2. Ne\nEnter to confirm"
            elif what == "activity":
                p.activity = [self.fx.clock.ms // 1000 - 5]
            elif what == "mode":
                p.mode = "1"
            elif what == "busy":
                self.fx.registry(JARVIS, 11, "%1", status="busy")
            else:
                open(self.env.path("off"), "w").close()
            self.ok(1)
            self.assertEqual(self.tm.keys(), [], what)

    def test_f6a_one_try_for_every_failed_wake(self):
        self.left()
        self.tm.panes["%1"].echo = True
        orig = self.tm.__call__
        self.m.tmux = orig  # the keys do nothing
        self.ok(10)
        self.assertEqual(len(self.tm.keys()), 1)
        self.wake(why="hold:draft")
        self.ok(3)
        self.assertEqual(len(self.tm.keys()), 2)
        self.assertEqual([t for _m, _k, t in self.lines()], [B["draft"]])

    def test_wakes_lost_in_an_outage_are_not_counted_after_it(self):
        self.ok()
        for _ in range(4):
            self.dialog(30)
            self.wake(why="hold:no-claude")
        self.ok(20)
        self.assertEqual([t for _m, _k, t in self.lines()], [T["dialog"], JG.UP_TEXT])

    # ------------------------------------------------------------- the order of saving and saying

    def test_the_state_is_saved_before_the_line_goes_out(self):
        seen = []
        g = JG.Guard(self.env, {"name": JARVIS, "toldAt": 0}, mail=self.m,
                     persist=lambda: seen.append((g.state["toldAt"], len(self.lines()))))
        for _ in range(12):
            g.tick({JARVIS: self.me("waiting")}, JARVIS, True, self.fx.clock.ms, {})
            self.fx.clock.advance(60)
        self.assertEqual(seen, [(self.t0 + 10 * MIN, 0)])
        for _ in range(4):
            g.tick({JARVIS: self.me()}, JARVIS, True, self.fx.clock.ms, {})
            self.fx.clock.advance(60)
        self.assertEqual(seen[1:], [(0, 1)])

    def test_a_down_told_by_the_switch_is_this_outage(self):
        self.ok()
        self.run_min(2, self.me("dead", pid=None))
        self.assertTrue(self.g.claim(self.fx.clock.ms))
        self.assertFalse(self.g.claim(self.fx.clock.ms))
        self.dstate = self.g.state
        self.run_min(30, self.me("dead", pid=None))
        self.assertEqual(self.lines(), [])
        self.ok()
        self.assertEqual([t for _m, _k, t in self.lines()], [JG.UP_TEXT])

    def test_a_garbled_state_starts_clean(self):
        for st in (None, [], {"badSince": "x", "name": 7, "pid": None, "closed": 1}):
            self.setUp()
            self.dstate = st
            self.dialog(15)
            self.assertEqual(len(self.lines()), 1, st)


class DaemonTest(Base):
    """A new jarvis-d process every minute over the fake box."""

    def daemon(self):
        d = jarvis_d.Daemon(self.env)
        d.mail.mail.tmux = self.tm
        d.mail.mail.sleep = lambda s: None
        d.time_left = lambda: 20.0  # no wake, no switch: only the picture and the guard
        return d

    def run_min(self, minutes):
        for _ in range(minutes):
            self.daemon().tick()
            self.fx.clock.advance(60)

    def test_the_account_dialog_of_9_december(self):
        self.run_min(3)
        self.fx.registry(JARVIS, 11, "%1", status="waiting", waiting_for="dialog open", status_at=self.fx.clock.ms)
        self.fx.append_events(ev_line("start", JARVIS, self.fx.clock.ms, 11))  # it came, 8 s after the respawn
        self.run_min(20)
        self.fx.registry(JARVIS, 11, "%1", status="idle", status_at=self.fx.clock.ms)
        self.run_min(4)
        self.assertEqual(self.lines(), [(13, "jblock", T["dialog"]), (25, "jsay", JG.UP_TEXT)])

    def test_a_claude_without_a_record_of_26_november(self):
        fx = self.fx
        self.run_min(3)
        os.unlink(os.path.join(fx.home, ".claude", "sessions", "11.json"))
        fx.ptable = {10: (1, "bash"), 11: (10, "claude")}
        fx.screens["%1"] = TM.screen()  # an input box on the screen: `idle`, but only inferred
        self.run_min(15)
        self.assertEqual(self.lines(), [(13, "jblock", T["start"])])

    def reboot(self):
        """The box was off for 20 minutes: another claude in his pane, its record gone with the old one."""
        self.run_min(3)
        os.unlink(os.path.join(self.fx.home, ".claude", "sessions", "11.json"))
        self.fx.procs.clear()
        self.fx.clock.advance(20 * 60)
        self.t0 = self.fx.clock.ms
        self.fx.ptable, self.fx.ppids[21] = {10: (1, "bash"), 21: (10, "claude")}, 10

    def test_t3_the_account_dialog_after_a_restart_of_the_box(self):
        self.reboot()
        self.fx.registry(JARVIS, 21, "%1", status="waiting", waiting_for="dialog open", status_at=self.fx.clock.ms)
        self.run_min(20)
        self.assertEqual(self.lines(), [(10, "jblock", "Jarvis stojí na dialogu a nereaguje. Otevřete ho v aplikaci a "
                                         "zvolte pokračování, pane; samotný Enter ho může ukončit.")])
        self.fx.registry(JARVIS, 21, "%1", status="idle", status_at=self.fx.clock.ms)
        self.run_min(4)
        self.assertEqual([t for _m, _k, t in self.lines()[1:]], [JG.UP_TEXT])

    def test_t3_the_same_dialog_without_a_record(self):
        self.reboot()
        self.fx.screens["%1"] = OWNER_DIALOG
        self.run_min(20)
        self.assertTrue(J.read_json(self.env.path("status.json"))["sessions"][JARVIS]["noRegistry"])
        self.assertEqual(self.lines(), [(10, "jblock", T["start"])])

    def test_t3_no_line_tells_him_to_just_confirm(self):
        for why, text in T.items():
            self.assertNotIn("potvrďte", text, why)

    def test_tmux_down_is_no_health(self):
        self.run_min(3)
        self.fx.panes = None
        self.fx.procs.clear()  # the old record is carried on, `idle` and verified
        self.run_min(15)
        self.assertEqual([t for _m, _k, t in self.lines()], [T["tmux"]])

    def test_the_guards_state_survives_a_run_without_the_module(self):
        self.fx.registry(JARVIS, 11, "%1", status="waiting", status_at=self.fx.clock.ms)
        self.run_min(5)
        before = J.read_json(self.env.path("d-state.json"))["guard"]
        self.assertEqual(before["badSince"], self.t0)
        with mock.patch.dict(sys.modules, {"jarvisguard": None}):
            self.run_min(1)
        self.assertEqual(J.read_json(self.env.path("d-state.json"))["guard"], before)

    def test_the_switch_and_the_guard_are_one(self):
        d = self.daemon()
        self.assertIs(d.acct.guard, d.guard)
        d.time_left, got = lambda: 60.0, []
        d.acct.tick = lambda *a, **kw: got.append(kw["tmux_ok"])
        d.tick()
        self.fx.panes = None
        self.fx.clock.advance(120)
        d.tick()
        self.assertEqual(got, [True, False])  # the switch must not be proven by a picture without tmux

    def test_a_failing_guard_never_stops_the_tick(self):
        d = self.daemon()
        d.guard.tick = lambda *a: 1 / 0
        self.assertEqual(d.tick()["self"], JARVIS)
        self.assertIn("ZeroDivisionError", " ".join(e["msg"] for e in d.errors))


if __name__ == "__main__":
    unittest.main()
