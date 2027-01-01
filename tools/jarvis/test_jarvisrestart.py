"""jarvisrestart.py: who goes on after a restart, who is only named, and the folder trust. Fake HOME, fake tmux, a settable
clock; every text here is made up."""
import base64
import json
import os
import sys
import unittest
import unittest.mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import jarvis_d as D  # noqa: E402
import jarvisapprove as JAP  # noqa: E402
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402
import jarvisrestart as R  # noqa: E402
import test_jarvisapprove as TP  # noqa: E402
import test_jarviscrash as TC  # noqa: E402
import test_jarvismail as TM  # noqa: E402
from jarvis_fixtures import T0, assistant, ev_line, rejected, user  # noqa: E402
from test_jarvismail import JARVIS, OTHER, TARGET, ts  # noqa: E402

MIN = 60 * 1000
CUT = T0 // 1000 * 1000  # the new tmux server's start
DOWN = CUT - 3 * MIN  # the last tick that saw the old one
OLD, NEW = f"{CUT // 1000 - 86400}-400", f"{CUT // 1000}-406"
NOTE = ("<task-notification> <task-id>w1</task-id> <status>stopped</status> <summary>Background workflow \"x\" didn't finish "
        "before the previous session ended</summary> </task-notification>")


def sid(pid):
    return f"{pid:08x}-0000-4000-8000-000000000000"


class ServerTmux:
    """The mail's fake tmux that also names its server."""

    def __init__(self, base):
        self.base, self.srv = base, NEW

    def __getattr__(self, k):
        return getattr(self.base, k)

    def __call__(self, args):
        if args[0] == "list-sessions":
            return (0, self.srv.replace("-", " ") + "\n") if self.srv else (1, "")
        return self.base(args)


def said(fx):
    """The lines told to Lukáš."""
    p = os.path.join(fx.home, ".cache", "claude-remote", "jarvis-alerts")
    if not os.path.exists(p):
        return []
    with open(p) as f:
        return [base64.b64decode(l.split()[4]).decode() for l in f if l.split()[2] == "jsay"]


class Base(TM.Base):
    def setUp(self):
        super().setUp()
        self.m.tmux = self.st = ServerTmux(self.tm)
        self.allow(TARGET, OTHER)
        self.manifest(TARGET, OTHER)
        self.fx.clock.ms = CUT + 5000

    PIDS = {TARGET: 200, OTHER: 300}

    def manifest(self, *names):
        self.fx.write_manifest([{"tmuxSessionName": n, "folder": "/home/u/proj", "claudeSessionId": sid(self.PIDS.get(n, 900)),
                                 "accountSlug": "default"} for n in names])

    def before(self, name, *evs, ago=5 * MIN, text="Pracuju na tom.", after=()):
        """`evs` = the session's events before the restart, its last answer `text`, `after` = records since then."""
        at = CUT - ago
        self.fx.append_events(*(ev_line(e.split(":")[0], name, at + i, 1, (e.split(":") + [None])[1])
                                for i, e in enumerate(evs)))
        return self.fx.transcript("/home/u/proj", sid(self.PIDS.get(name, 900)), [
            user("udělej to", ts=ts(at - MIN)), assistant(text, ts=ts(at)), *after])

    def worker(self, srv=OLD, **st):
        return R.RestartWorker(self.env, {"srv": srv, "seen": DOWN, **st}, mail=self.m)

    def run_round(self, w=None):
        w = w or self.worker()
        w.tick({}, self.fx.clock.ms)
        self.fx.clock.ms = CUT + R.SETTLE_MS
        w.polled = 0
        w.tick({}, self.fx.clock.ms)
        return w

    def queued(self):
        return {r["to"]: r for r in self.m.all() if r.get("auto") == "restart"}

    def groups(self):
        return {n: g for n, (g, _) in R.classify(self.env, self.m, CUT, DOWN).items()}


class WhoTest(Base):
    def test_the_three_signs_of_interrupted_work(self):
        for evs, after in ((("stop", "work"), ()), (("work", "ask:?", "askdone"), ()), (("work", "stop:bg"), ()),
                           (("work", "stop"), (user(NOTE, ts=ts(CUT + 2000)),))):
            open(self.fx.events, "w").close()
            self.before(TARGET, *evs, after=after)
            self.assertEqual(self.groups(), {TARGET: "go"}, evs)

    def test_a_tool_cut_off_and_a_compaction_in_the_middle(self):
        cut = {"type": "user", "timestamp": ts(CUT + 1000), "message": {"role": "user", "content": [
            {"type": "tool_result", "tool_use_id": "t", "content": R.CUT_TOOL + " before this call's result was recorded]"}]}}
        self.before(TARGET, "stop", after=(cut,))
        self.assertEqual(self.groups(), {TARGET: "go"})
        open(self.fx.events, "w").close()
        self.before(TARGET, "work", "start:source=compact exe=2.1.358")
        self.assertEqual(self.groups(), {TARGET: "go"})

    def test_who_stood_still_or_ended_does_not_go(self):
        for evs in (("work", "stop"), ("work", "end"), ()):
            open(self.fx.events, "w").close()
            self.before(TARGET, *evs)
            self.assertEqual(self.groups(), {}, evs)
        # a quote of Claude's note is not Claude's note
        self.before(TARGET, "stop", after=(user("co znamená: " + NOTE, ts=ts(CUT + 2000)),))
        self.assertEqual(self.groups(), {})

    def test_old_work_does_not_go_unless_an_agent_of_it_wrote(self):
        p = self.before(TARGET, "stop:bg", ago=15 * 60 * MIN)
        self.assertEqual(self.groups(), {})
        d = os.path.join(p[:-6], "subagents", "workflows", "wf_1")
        os.makedirs(d)
        a = os.path.join(d, "agent-1.jsonl")
        open(a, "w").close()
        os.utime(a, (CUT / 1000 + 60, CUT / 1000 + 60))  # touched since the restart: says nothing about before
        self.assertEqual(self.groups(), {})
        os.utime(a, (CUT / 1000 - 300, CUT / 1000 - 300))
        self.assertEqual(self.groups(), {TARGET: "go"})

    def test_who_waits_for_lukas_is_only_named(self):
        self.before(TARGET, "work", "stop:bg", text="Našel jsem 12 filmů.\n\nMám je smazat?")
        self.before(OTHER, "work", "perm:Bash: rm")
        self.assertEqual(self.groups(), {TARGET: "waits", OTHER: "waits"})

    def test_a_question_before_new_work_does_not_hold_it(self):
        self.before(TARGET, "stop", "work", text="Mám pokračovat?", after=(user("ano", ts=ts(CUT - MIN)),))
        self.assertEqual(self.groups(), {TARGET: "go"})
        # a machine's prompt started the turn: his question still stands
        open(self.fx.events, "w").close()
        self.before(TARGET, "stop", "work", text="Mám pokračovat?", after=(user("<task-notification> hotovo", ts=ts(CUT - MIN)),))
        self.assertEqual(self.groups(), {TARGET: "waits"})

    def test_what_lukas_stopped_does_not_go(self):
        for evs in (("work",), ("work", "stop:bg")):
            for rec in (user(J.ESC + " by user]", ts=ts(CUT - 4 * MIN)), rejected(ts=ts(CUT - 4 * MIN))):
                open(self.fx.events, "w").close()
                self.before(TARGET, *evs, after=(rec,))
                self.assertEqual(self.groups(), {TARGET: "waits"})
                open(self.fx.events, "w").close()
                self.before(TARGET, *evs, after=(rec, user("a teď znovu", ts=ts(CUT - 3 * MIN))))
                self.assertEqual(self.groups(), {TARGET: "go"})

    def test_high_impact_limit_and_jarvis(self):
        prod = "claude-server-korvetta-deploy-yolo--PR"
        self.allow("*")
        self.manifest(TARGET, prod, JARVIS)
        self.before(prod, "work")
        self.before(JARVIS, "work")
        self.before(TARGET, "work", after=(assistant("You've hit your weekly limit · resets 4pm (UTC)", ts=ts(CUT - MIN),
                                                     isApiErrorMessage=True, error="rate_limit"),))
        self.assertEqual(self.groups(), {TARGET: "limit", prod: "app"})


class RoundTest(Base):
    def test_first_run_and_the_same_server_do_nothing(self):
        self.before(TARGET, "work")
        for srv in (None, NEW):
            w = self.worker(srv=srv)
            self.run_round(w)
            self.assertEqual((w.s["srv"], w.s["round"], self.queued()), (NEW, None, {}))

    def test_no_answer_of_tmux_is_no_restart(self):
        self.st.srv = None
        w = self.worker()
        self.run_round(w)
        self.assertEqual((w.s["srv"], w.s["seen"], w.s["round"]), (OLD, DOWN, None))

    def test_queued_delivered_and_told_once(self):
        self.before(TARGET, "work")
        self.before(OTHER, "stop:bg", text="Mám to smazat?")
        w = self.worker()
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(self.queued(), {})  # not before restore.sh is through
        self.run_round(w)
        rec = self.queued()[TARGET]
        self.assertEqual((list(self.queued()), rec["state"]), ([TARGET], "queued"))
        self.assertLessEqual(len(self.m.line_of(rec)), M.LINE_MAX)
        self.assertEqual(said(self.fx), [])
        self.assertEqual(self.deliver(rec), "delivered")
        self.assertIn("není Lukášův souhlas", self.tp.submitted)
        w.tick({}, self.fx.clock.ms)
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(said(self.fx), [f"Server se restartoval. Pokračují: {J.short_name(TARGET)}. "
                                         f"Na vás čekají: {J.short_name(OTHER)}."])
        self.assertIsNone(w.s["round"])

    def owner_dialog(self, hours, waits=J.OWNER_CZ):
        """The line of TARGET after `hours` of jarvis-d's ticks over that dialog."""
        self.before(TARGET, "work")
        self.run_round()
        rec = self.queued()[TARGET]
        self.tp.selector = True
        mw = M.MailWorker(self.env, mail=self.m)
        for _ in range(hours * 4):
            self.fx.clock.advance(15 * 60)
            mw.tick({TARGET: {"state": "waiting", "waitingFor": waits}}, self.fold(), self.fx.clock.ms)
        return mw, rec

    def test_f10_the_line_waits_with_another_accounts_dialog_and_goes_after_the_copy(self):
        mw, rec = self.owner_dialog(20)
        self.assertEqual(self.m.get(rec["id"])["state"], "queued")
        self.tp.selector = False
        self.fx.clock.advance(61)
        mw.tick({TARGET: {"state": "idle"}}, self.fold(), self.fx.clock.ms)
        self.assertEqual(self.m.get(rec["id"])["state"], "delivered")

    def test_f10_not_when_the_session_has_worked_meanwhile(self):
        mw, rec = self.owner_dialog(5)
        self.tp.selector = False
        self.fx.append_events(ev_line("work", TARGET, self.fx.clock.ms))
        self.fx.clock.advance(61)
        mw.tick({TARGET: {"state": "idle"}}, self.fold(), self.fx.clock.ms)
        self.assertEqual(self.m.get(rec["id"])["state"], "cancelled")

    def test_f10_a_day_at_most(self):
        self.assertEqual(self.m.get(self.owner_dialog(25)[1]["id"])["state"], "expired")

    def test_f10_another_dialog_holds_nothing(self):
        self.assertEqual(self.m.get(self.owner_dialog(3, J.DIALOG_CZ)[1]["id"])["state"], "expired")

    def test_a_crash_before_the_state_was_written_sends_nothing_twice(self):
        self.before(TARGET, "work")
        self.run_round()
        self.run_round()
        self.assertEqual(len([r for r in self.m.all() if r.get("auto") == "restart"]), 1)

    def test_lukas_was_faster(self):
        self.before(TARGET, "work")
        self.before(OTHER, "work")
        self.fx.append_events(ev_line("work", OTHER, CUT + MIN, 300))
        w = self.run_round()
        self.assertEqual(list(self.queued()), [TARGET])
        self.fx.append_events(ev_line("work", TARGET, self.fx.clock.ms, 200), ev_line("stop", TARGET, self.fx.clock.ms + 1, 200))
        self.assertEqual(self.deliver(self.queued()[TARGET]), "cancelled")
        self.assertEqual(self.tm.writes(), [])
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(said(self.fx), [])

    def test_a_draft_is_never_overwritten_and_is_told(self):
        self.before(TARGET, "work")
        w = self.run_round()
        self.tp.box = "rozepsáno"
        self.assertEqual(self.deliver(self.queued()[TARGET]), "draft")
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(said(self.fx), [])
        self.fx.clock.ms += R.TELL_AFTER_MS
        w.tick({}, self.fx.clock.ms)
        self.assertIn("nepodařilo rozběhnout: " + J.short_name(TARGET), said(self.fx)[0])

    def test_a_second_restart_takes_over_what_was_not_sent(self):
        self.before(TARGET, "work", ago=R.FRESH_MS - MIN)  # too old for the second one by its own signs
        w = self.run_round()
        first = self.queued()[TARGET]["id"]
        cut2 = self.fx.clock.ms // 1000 * 1000 + 60000
        self.st.srv, self.fx.clock.ms, w.polled = f"{cut2 // 1000}-900", cut2 + 5000, 0
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(self.m.get(first)["state"], "cancelled")
        self.assertEqual(w.s["round"]["carry"], [TARGET])
        self.fx.clock.ms = cut2 + R.SETTLE_MS
        w.tick({}, self.fx.clock.ms)
        self.assertEqual([r["to"] for r in self.m.all() if r.get("auto") == "restart" and r["state"] == "queued"], [TARGET])

    def test_the_socket_going_back_to_an_older_server_is_no_restart(self):
        self.before(TARGET, "work")
        w = self.worker(srv=f"{CUT // 1000 + 600}-900", seen=CUT + 700 * 1000)
        self.fx.clock.ms = CUT + 720 * 1000
        w.tick({}, self.fx.clock.ms)
        self.assertEqual((w.s["srv"], w.s["round"], self.queued()), (NEW, None, {}))

    def test_a_stray_servers_round_ends_when_the_old_server_is_back(self):
        old = f"{CUT // 1000 - 86400}-400"
        for planned in (False, True):
            self.before(TARGET, "work")
            self.st.srv, self.fx.clock.ms = NEW, CUT + 5000
            w = self.worker(srv=old)
            w.tick({}, self.fx.clock.ms)
            self.assertEqual(w.s["round"]["srv"], NEW)
            self.fx.clock.ms = CUT + (R.SETTLE_MS if planned else MIN)
            w.polled = 0
            w.tick({}, self.fx.clock.ms)
            self.assertEqual(len([r for r in self.queued().values() if r["state"] == "queued"]), int(planned))
            self.st.srv = old
            for _ in range(20):
                self.fx.clock.advance(16)
                w.tick({}, self.fx.clock.ms)
            self.assertEqual((w.s["srv"], w.s["round"], said(self.fx)), (old, None, []))
            self.assertEqual([r for r in self.queued().values() if r["state"] == "queued"], [])

    def test_a_second_restart_leaves_out_who_has_worked_meanwhile(self):
        self.before(TARGET, "work", ago=R.FRESH_MS - MIN)
        w = self.run_round()
        now = self.fx.clock.ms
        self.fx.append_events(ev_line("work", TARGET, now, 200), ev_line("stop", TARGET, now + 1000, 200))
        self.st.srv, self.fx.clock.ms, w.polled = f"{now // 1000 + 60}-900", now + 65000, 0
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(w.s["round"]["carry"], [])

    def test_many_sessions_neither_stop_at_the_hourly_limit_nor_use_it_up(self):
        many = [f"claude-server-p-yolo--s{i}" for i in range(M.PER_HOUR + 5)]
        self.allow("*")
        self.manifest(*many)
        for n in many:
            self.before(n, "work")
        self.run_round()
        self.assertEqual(sorted(self.queued()), sorted(many))
        self.assertIsNone(self.m.check_send_limits(OTHER, self.fx.clock.ms))

    def test_an_hour_used_up_by_other_mail_does_not_stop_it(self):
        self.before(TARGET, "work")
        for i in range(M.PER_HOUR):
            self.m.log("proposed", id=f"m-x{i}", to=OTHER)
        self.assertIn("za poslední hodinu", self.m.check_send_limits(OTHER, self.fx.clock.ms))
        self.run_round()
        self.assertEqual(list(self.queued()), [TARGET])

    def test_it_is_not_announced_as_a_nudge(self):
        import jarvisalert as JA
        self.before(TARGET, "work")
        self.run_round()
        self.assertEqual(JA.AlertWorker(self.env, None, mail=self.m).auto_entries(0, self.fx.clock.ms + 1), [])

    def test_the_switches_and_quiet_mode(self):
        self.before(TARGET, "work")
        off = self.env.path(R.OFF)
        open(off, "w").close()
        w = self.run_round()
        self.assertEqual((self.queued(), w.s["round"], said(self.fx)), ({}, None, []))
        os.unlink(off)
        with open(self.env.path("mode"), "w") as f:
            f.write("dnd")
        w = self.run_round()
        self.deliver(self.queued()[TARGET])
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(said(self.fx), [])
        os.unlink(self.env.path("mode"))
        w.tick({}, self.fx.clock.ms)
        self.assertEqual(len(said(self.fx)), 1)

    def test_the_daemon_keeps_its_state(self):
        d = D.Daemon(self.env)
        d.restart.mail.tmux = self.st
        d.tick()
        self.assertEqual(J.read_json(self.env.path("d-state.json"))["restart"]["srv"], NEW)
        self.assertEqual(D.Daemon(self.env).restart.s["srv"], NEW)


class TrustTest(TP.TrustTest):
    """The fixture of jarvisapprove's trust dialogs: %20 and %21 in his home, %22 in /etc, %23 in ~/sub."""

    def setUp(self):
        super().setUp()
        self.fx.write_manifest([{"tmuxSessionName": n, "folder": f} for n, f in zip(self.NAMES, ("~", "~", "/etc", "~"))])
        self.sessions = J.read_json(self.env.path("status.json"))["sessions"]
        self.w = R.RestartWorker(self.env, mail=self.m)

    def go(self, **kw):
        self.w.trust(self.sessions, self.fx.clock.ms, **kw)

    def test_restart_confirms_only_the_sessions_own_folder(self):
        self.go()
        # /etc is no folder of his, ~/sub is not the folder the app started that session in
        self.assertEqual([self.tt.state[p] for p in ("%20", "%21", "%22", "%23")], ["trusted", "trusted", "open", "open"])
        self.assertEqual(self.keys(), ["Down", "End", "Enter"] * 2)
        self.assertEqual(len(said(self.fx)), 2)

    def test_restart_trust_says_nothing_in_quiet_mode(self):
        with open(self.env.path("mode"), "w") as f:
            f.write("dnd")
        self.go()
        self.assertEqual((self.tt.state["%20"], said(self.fx)), ("trusted", []))

    def test_restart_never_a_high_impact_folder(self):
        with unittest.mock.patch.object(M, "HIGH_IMPACT", M.re.compile("home")):
            self.go()
        self.assertEqual(self.keys(), [])

    def test_restart_hands_on_the_pane_wait_and_tries_end(self):
        self.tm.panes["%20"].activity = [self.fx.clock.ms // 1000]
        self.go()
        self.assertEqual((self.tt.state["%20"], self.tt.state["%21"]), ("open", "trusted"))
        self.fx.clock.advance(30)
        self.go()
        self.assertEqual(self.tt.state["%20"], "trusted")
        self.tt.state["%20"] = "open"
        self.tt.focus["%20"] = 1
        self.tt.deaf.add("%20")
        self.w.s["trust"] = {}
        with unittest.mock.patch.object(JAP, "CONFIRM_S", 0), unittest.mock.patch.object(JAP, "SETTLE_S", 0):
            for _ in range(5):
                self.fx.clock.advance(20)
                self.go()
        self.assertEqual(self.keys().count("Down"), 2 + 1)
        self.assertEqual(self.tt.state["%20"], "open")

    def test_restart_trust_switches(self):
        for f in (R.TRUST_OFF, "off"):
            open(self.env.path(f), "w").close()
            self.go()
            os.unlink(self.env.path(f))
        self.go(time_left=lambda: 0.5)
        self.assertEqual(self.keys(), [])


    def test_what_was_typed_before_this_claude_and_an_attach_are_no_hands(self):
        now = self.fx.clock.ms // 1000  # the claudes started 10 minutes ago
        for activity, want in ((f"{now} {now}", "trusted"), (f"{now} {now - 2}", "trusted"), (f"{now} {now - 3}", "open"),
                               (str(now), "open"), ("", "trusted"),
                               (f"{now - 19} {now - 99}", "open"), (f"{now - 20} {now - 99}", "trusted")):
            self.tt.state["%20"], self.tt.focus["%20"], self.w.s["trust"] = "open", 1, {}
            self.tm.panes["%20"].activity = [activity] if activity else []
            self.go()
            self.assertEqual(self.tt.state["%20"], want, activity)
            self.assertEqual("claude-server-~-yolo" in self.w.s["trust"], want == "trusted", "waiting for his hands is no try")
        # the switch of the account: he typed into the claude before this one a moment ago
        self.tm.panes["%20"].activity = [f"{now - 5} {now - 900}"]
        for ago, want in ((6, "open"), (4, "trusted")):
            self.tt.state["%20"], self.tt.focus["%20"], self.w.s["trust"] = "open", 1, {}
            with unittest.mock.patch.object(J, "_proc_start_ms", lambda env, pid, ago=ago: (now - ago) * 1000):
                self.go()
            self.assertEqual(self.tt.state["%20"], want, ago)

    def test_his_key_right_before_ours_stops_it(self):
        """His arrow is on its way, the screen does not show it yet."""
        def tmux(args):
            if args[0] == "if-shell":
                self.tm.panes["%20"].activity = [self.fx.clock.ms // 1000]
            return self.tt(args)
        self.m.tmux = tmux
        self.w.trust({self.NAMES[0]: self.sessions[self.NAMES[0]]}, self.fx.clock.ms)
        self.assertEqual((self.keys(), self.tt.state["%20"]), ([], "open"))

    def test_no_word_of_tmux_about_his_last_key_is_no_key_of_ours(self):
        self.m.tmux = lambda args: (1, "") if args[-1] == "#{session_activity}" else self.tt(args)
        self.go()
        self.assertEqual((self.keys(), self.tt.state["%20"]), ([], "open"))

    def test_the_confirmed_folder_of_a_restart_is_saved_for_its_line(self):
        self.w.s["round"] = {"trust": []}
        one = {self.NAMES[0]: self.sessions[self.NAMES[0]]}
        self.assertIs(self.w.trust(one, self.fx.clock.ms), True)
        self.assertEqual(self.w.s["round"]["trust"], [self.NAMES[0]])
        self.assertIs(self.w.trust({}, self.fx.clock.ms), False)

    def test_only_the_screen_of_a_young_claude_is_read_in_every_tick(self):
        looks, cache = [], {}
        env = self.make_env()
        env.capture_pane = lambda p: looks.append(p) or self.tt.screen("%20")
        for age, want in ((115, 3), (125, 1)):
            looks.clear(), cache.clear()
            with unittest.mock.patch.object(J, "_boot_ms", lambda age=age: self.fx.clock.ms - age * 1000 - 70010):
                for _ in range(3):
                    J.build_sessions(env, [], [x for x in self.fx.panes if x[0] == "%20"], {}, J.Fold(), None, cache, env.now_ms())
            self.assertEqual(len(looks), want, age)

    def only(self, *names):
        return {n: self.sessions[n] for n in (names or self.NAMES[:1])}

    def test_a_focus_somebody_moved_waits_for_his_enter(self):
        """A key over crd reaches the pane by send-keys: no client shows it, only the focus does."""
        for back in (False, True):
            self.tt.state["%20"], self.tt.focus["%20"], self.w.s["trust"] = "open", 2, {}
            self.tm.calls.clear()
            for s in (0, 5, 14):
                self.fx.clock.advance(s)
                self.w.trust(self.only(), self.fx.clock.ms)
                self.assertEqual(self.keys(), [], s)
                if back:
                    self.tt.focus["%20"] = 1  # and back again: he is still there
            self.fx.clock.advance(2)
            self.w.trust(self.only(), self.fx.clock.ms)
            self.assertEqual((self.keys()[-2:], self.tt.state["%20"]), (["End", "Enter"], "trusted"))

    def test_one_dialog_gets_one_set_of_keys(self):
        """A claude that hangs takes the second set later, and the next dialog gets it."""
        self.tt.deaf.add("%20")
        name, other = self.NAMES[0], "claude-server-~-yolo--jiny"

        def ticks(sessions, n=3):
            for _ in range(n):
                self.fx.clock.advance(70)
                self.w.trust(sessions, self.fx.clock.ms)
            return self.keys().count("Enter")
        with unittest.mock.patch.object(JAP, "CONFIRM_S", 0):
            self.assertEqual(ticks(self.only()), 1)
            self.assertEqual(ticks({}), 1)  # one look that missed the dialog forgets nothing
            self.assertEqual(ticks(self.only()), 1)
            self.w = R.RestartWorker(self.env, json.loads(json.dumps(self.w.state)), self.m)  # nor does the next run
            self.assertEqual(ticks(self.only()), 1)
            self.tm.panes["%20"].name = other
            self.fx.write_manifest([{"tmuxSessionName": other, "folder": "~"}])
            self.assertIsNone(JAP.read_trust(self.m, other)[1])
            self.assertEqual(ticks({other: self.sessions[name]}), 1)  # nor a new name of the session
            self.fx.procs[401] = "9999"  # another claude in the pane
            self.assertEqual(ticks({other: self.sessions[name]}), 2)
            self.assertNotIn(name, self.w.s["trust"])

    def test_another_width_of_the_pane_is_no_other_dialog(self):
        """tmux wraps the rows of a claude that hangs by itself: another text, the same dialog."""
        self.tt.deaf.add("%20")
        screen = self.tt.screen
        with unittest.mock.patch.object(JAP, "CONFIRM_S", 0):
            self.w.trust(self.only(), self.fx.clock.ms)
            fp = JAP.read_trust(self.m, self.NAMES[0])[0].fp
            self.tt.screen = lambda p: J._ANSI.sub("", screen(p)).replace("Security guide", "Security guide\n .com/docs")
            self.assertNotEqual(JAP.read_trust(self.m, self.NAMES[0])[0].fp, fp)
            self.w.trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.keys().count("Enter"), 1)

    def test_an_entry_that_is_no_record_is_dropped(self):
        name = self.NAMES[0]
        self.w = R.RestartWorker(self.env, {"trust": {name: 5, "x": None, "y": {"n": 1}}}, self.m)
        self.assertEqual(self.w.state["trust"], {"y": {"n": 1}})
        self.w.trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.tt.state["%20"], "trusted")

    def test_a_run_that_dies_over_the_keys_sends_no_second_set(self):
        def tmux(args):
            if args[0] == "if-shell":
                raise KeyboardInterrupt
            return self.tt(args)
        self.m.tmux, saved = tmux, []
        self.w.persist = lambda: saved.append(json.dumps(self.w.state))
        with self.assertRaises(KeyboardInterrupt):
            self.w.trust(self.only(), self.fx.clock.ms)
        self.m.tmux = self.tt
        R.RestartWorker(self.env, json.loads(saved[-1]) if saved else None, self.m).trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.keys(), [])

    def test_tmux_that_does_not_say_whether_the_keys_went_counts_as_sent(self):
        self.m.tmux = lambda args: (1, "") if args[0] == "if-shell" else self.tt(args)
        with unittest.mock.patch.object(JAP, "CONFIRM_S", 0):
            self.w.trust(self.only(), self.fx.clock.ms)
        self.m.tmux = self.tt
        self.w.trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.keys(), [])

    def test_a_try_without_a_key_comes_again_and_is_logged_once(self):
        logs, block = [], [True]
        self.w.log = logs.append

        def tmux(args):
            return (0, "") if args[0] == "if-shell" and block[0] else self.tt(args)
        self.m.tmux = tmux
        for _ in range(3):
            self.w.trust(self.only(), self.fx.clock.ms)
            self.fx.clock.advance(5)
        self.assertEqual((self.keys(), len(logs)), ([], 1), logs)
        self.assertIn("dialog se změnil", logs[0])
        block[0] = False
        self.w.trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.tt.state["%20"], "trusted")

    def test_another_claude_gets_its_own_keys(self):
        self.w.s["trust"] = {self.NAMES[0]: {"fp": "x", "n": 1, "at": self.fx.clock.ms - MIN, "yes": self.fx.clock.ms,
                                                 "pid": 401, "start": "1"}}  # the same pid again
        self.w.trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.tt.state["%20"], "trusted")

    def test_a_dialog_that_got_its_keys_goes_after_the_others(self):
        self.tt.deaf.add("%20")
        with unittest.mock.patch.object(JAP, "CONFIRM_S", 0):
            self.w.trust(self.only(), self.fx.clock.ms)
        self.w.s["trust"][self.NAMES[1]] = {"at": self.fx.clock.ms + 1}
        read, real = [], JAP.read_trust
        with unittest.mock.patch.object(JAP, "read_trust", lambda m, n: read.append(n) or real(m, n)):
            self.w.trust(self.only(*self.NAMES[:2]), self.fx.clock.ms)
        self.assertEqual((read[0], read[-1]), (self.NAMES[1], self.NAMES[0]))

    def test_the_next_dialog_of_a_young_claude_is_said_at_once(self):
        env, shown = self.make_env(), [None]
        env.capture_pane = lambda p: shown[0]
        cache = {}
        for raw, want in ((self.tt.screen("%20"), "trust"), (TC.dialog1(), "owner"), (TC.dialog2(), "owner2"), (TM.screen(), "idle")):
            shown[0] = raw
            self.assertEqual(J.screen_state(env, "%20", cache, env.now_ms(), young=True), want)

    def test_a_session_below_the_top_of_its_repository(self):
        sub = os.path.join(self.fx.home, "repo", "a")
        os.makedirs(sub), os.makedirs(os.path.join(self.fx.home, "repo", ".git"))
        open(os.path.join(self.fx.home, "repo", ".git", "HEAD"), "w").close()
        self.tt.FIXTURE, self.tt.FOLDER = "claude-2.1.358/trust_repo.ansi", "/home/uzivo/projekt"
        self.tt.screens["%20"], self.fx.cwds[401] = os.path.join(self.fx.home, "repo"), sub
        self.fx.write_manifest([{"tmuxSessionName": self.NAMES[0], "folder": "~/repo/a"}])
        self.tt.focus["%20"] = 2  # his hand over crd, here too
        self.w.trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.keys(), [])
        self.fx.clock.advance(21)
        self.w.trust(self.only(), self.fx.clock.ms)
        self.assertEqual(self.tt.state["%20"], "trusted")

    def test_the_switch_stops_the_sessions_that_are_left(self):
        for f in (R.TRUST_OFF, "off"):
            for p in ("%20", "%21"):
                self.tt.state[p], self.tt.focus[p] = "open", 1
            self.w.s["trust"] = {}

            def tmux(args):
                if args[0] == "if-shell":
                    open(self.env.path(f), "w").close()
                return self.tt(args)
            self.m.tmux = tmux
            self.w.trust(self.only(*self.NAMES[:2]), self.fx.clock.ms)
            self.assertEqual([self.tt.state[p] for p in ("%20", "%21")], ["trusted", "open"], f)
            os.unlink(self.env.path(f))

    def test_neither_a_session_outside_the_manifest_nor_his_own(self):
        self.fx.write_manifest([{"tmuxSessionName": self.NAMES[1], "folder": "~"}])
        self.sessions[self.NAMES[1]]["self"] = True
        self.w.trust(self.only(*self.NAMES[:2]), self.fx.clock.ms)
        self.assertEqual(self.keys(), [])

    def test_dialogs_that_hang_leave_the_mail_its_time(self):
        t = [0.0]
        self.tt.deaf.update(("%20", "%21"))
        names = {f"{self.NAMES[i % 2]}": None for i in range(2)}

        def slow(s):
            t[0] += s

        def tmux(args):
            t[0] += 0.1
            return self.tt(args)
        self.m.tmux = tmux
        real = JAP.execute_trust
        with unittest.mock.patch.object(R.time, "monotonic", lambda: t[0]), \
                unittest.mock.patch.object(JAP, "execute_trust", lambda *a, **k: real(*a, sleep=slow, **k)):
            self.w.trust(self.only(*names), self.fx.clock.ms)
            first = t[0]
            self.assertEqual(self.keys().count("Enter"), 2)
            self.assertLessEqual(first, R.TRUST_TICK_S + 1)
            with unittest.mock.patch.object(R, "TRUST_TICK_S", 3):  # the rest waits for the next tick, the longest waiting first
                self.w.s["trust"] = {}
                for want in (self.NAMES[0], self.NAMES[1]):
                    self.tm.calls.clear()
                    self.w.trust(self.only(*names), self.fx.clock.ms)
                    self.assertEqual([c[2] for c in self.tm.calls if c[-1] == "Enter"], ["%20" if want == self.NAMES[0] else "%21"])
                    self.fx.clock.advance(5)

class MinuteTest(TP.TrustTest):
    """jarvis-d's whole minutes over one session: when is the dialog of a claude that has just started confirmed?"""

    def confirmed(self, drawn, activity=(), new=False):
        """Seconds from the drawn dialog to the Enter; the claude starts 2 s before it over an empty screen, in a pane that
        was there before or in a session opened with it (`new`)."""
        self.setUp()
        fx, name, pane, zero, t = self.fx, self.NAMES[0], "%20", self.fx.clock.ms, [0.0]
        fx.write_manifest([{"tmuxSessionName": name, "folder": "~"}])
        for pid in (401, 411, 421, 431):
            fx.ptable.pop(pid), fx.procs.pop(pid)
        self.tm.panes[pane].activity = list(activity)
        rows = [x for x in fx.panes if x[2] != name]
        own, got = [x for x in fx.panes if x[2] == name], []
        if new:
            fx.panes[:] = rows

        def at(s):
            t[0] = max(t[0], s)
            fx.clock.ms = zero + int(t[0] * 1000)
            if t[0] >= drawn - 2 and 401 not in fx.procs:
                fx.panes[:] = rows + own
                fx.procs[401], fx.ptable[401] = str(int((drawn - 2) * 100)), (400, "claude")

        def tmux(_bin, args):
            if args[0] == "capture-pane" and args[-1] == pane and t[0] < drawn:
                return 0, ""
            out = self.tt(args)
            if self.tt.state[pane] != "open" and not got:
                got.append(t[0] - drawn)
                fx.registry(name, 401, pane, status="idle", status_at=fx.clock.ms)
            return out
        env = self.make_env()
        env.capture_pane = lambda p: tmux(None, ["capture-pane", "-p", "-e", "-t", p])[1] if p == pane else None
        with unittest.mock.patch.object(J, "_boot_ms", lambda: zero), unittest.mock.patch.object(M, "run_tmux", tmux):
            for minute in (0, 60):
                at(minute)
                D.main([], env=env, sleep=lambda s: at(t[0] + s), monotonic=lambda: t[0])
        self.assertEqual(self.tt.state[pane], "trusted" if got else "open")
        return got[0] if got else None

    def test_a_dialog_of_any_second_is_confirmed_within_seconds(self):
        for drawn, most in ((3, 5), (12, 5), (27, 5), (40, 5), (46, 5), (51, 2), (54, 6)):
            for new in (False, True):
                took = self.confirmed(drawn, new=new)
                self.assertIsNotNone(took, (drawn, new))
                self.assertLessEqual(took, most, (drawn, new))

    def test_his_last_key_before_the_switch_holds_nothing_up(self):
        now = self.fx.clock.ms // 1000
        self.assertLessEqual(self.confirmed(40, [f"{now + 37} {now - 900}"]), 5)
        self.assertGreaterEqual(self.confirmed(20, [f"{now + 21} {now - 900}"]), 20)  # a key of his on the dialog itself


class SlowTest(MinuteTest):
    """One run of jarvis-d with a clock that every call of tmux moves."""

    def run_of(self, per_call, drawn, n=1, deaf=True, mail=False):
        """(the run's end in s, when the mail's tick had its 25 s left last, the Enters sent)"""
        self.setUp()
        fx, zero, t = self.fx, self.fx.clock.ms, [0.0]
        names = self.NAMES + tuple(f"claude-server-~-yolo--dalsi{i}" for i in range(4, n))
        for i, x in enumerate(names[4:], 4):
            p, pp, pid = f"%{20 + i}", 400 + 10 * i, 401 + 10 * i
            fx.pane(p, pp, x)
            self.tm.add(TM.Pane(x, p, pp, pid))
            fx.ptable.update({pp: (1, "bash"), pid: (pp, "claude")})
            fx.procs[pid], self.tt.focus[p], self.tt.state[p] = str(7000 + i), 1, "open"
        fx.write_manifest([{"tmuxSessionName": x, "folder": "~"} for x in names])
        for i in range(n):
            self.tt.screens[f"%{20 + i}"] = fx.home
        for i in range(len(names)):
            fx.cwds[401 + 10 * i] = fx.home
            if i >= n:
                fx.ptable.pop(401 + 10 * i), fx.procs.pop(401 + 10 * i)
        if deaf:
            self.tt.deaf.update(self.tt.screens)

        def at(s):
            t[0] = max(t[0], s)
            fx.clock.ms = zero + int(t[0] * 1000)

        def tmux(_bin, args):
            at(t[0] + per_call)
            return (0, "") if args[0] == "capture-pane" and t[0] < drawn else self.tt(args)
        env = self.make_env()
        env.capture_pane = lambda p: tmux(None, ["capture-pane", "-p", "-e", "-t", p])[1] if p in self.tt.screens else None
        panes = env.tmux_panes
        env.tmux_panes = lambda: (at(t[0] + per_call), panes())[1]
        real, mails = JAP.execute_trust, []
        with unittest.mock.patch.object(J, "_boot_ms", lambda: zero), unittest.mock.patch.object(M, "run_tmux", tmux), \
                unittest.mock.patch.object(R.time, "monotonic", lambda: t[0]), \
                unittest.mock.patch.object(JAP, "execute_trust", lambda *a, **k: real(*a, sleep=lambda s: at(t[0] + s), **k)), \
                unittest.mock.patch.object(M.MailWorker, "tick", lambda w, s, f, now, left: mails.append((t[0], left()))):
            D.main([], env=env, sleep=lambda s: at(t[0] + s), monotonic=lambda: t[0])
        return t[0], mails, self.keys().count("Enter")

    def test_no_confirmation_runs_into_the_next_minute(self):
        for per_call in (0.003, 0.02, 0.1):
            for drawn in (5, 20, 38, 44, 47, 49, 51, 52.5):
                for n in (1, 8):
                    for deaf in (True, False):
                        end, _, sent = self.run_of(per_call, drawn, n, deaf)
                        self.assertLessEqual(end, 58, (per_call, drawn, n, deaf))
                        self.assertTrue(sent or drawn > 50, (per_call, drawn, n, deaf))
        self.assertLessEqual(self.run_of(0.4, 51, 4)[0], 58)

    def test_a_slow_box_or_a_late_run_takes_no_last_look(self):
        looks = []
        d = D.Daemon(self.make_env())
        d.env.tmux_panes = lambda: looks.append(1)
        for look_s, left, want in ((1.5, 2, 0), (0.1, 0.5, 0), (0.1, 2, 1)):
            d.look_s, d.time_left = look_s, lambda: left
            d.last_look()
            self.assertEqual(len(looks), want)
        t = [0.0]

        def slow():
            t[0] += 1.5
        d = D.Daemon(self.make_env())
        d.env.tmux_panes = slow
        with unittest.mock.patch.object(D.time, "monotonic", lambda: t[0]):
            d.tick()
        self.assertGreaterEqual(d.look_s, 1.5)

    def test_the_mail_gets_its_turn_next_to_dialogs_that_hang(self):
        _, mails, sent = self.run_of(0.1, 1, 8)
        self.assertGreater(sent, 3)
        self.assertGreaterEqual(len([1 for _, left in mails if left >= 25]), 2, mails)


class TrustMutationTest(unittest.TestCase):
    ANY, KEYS = "MinuteTest.test_a_dialog_of_any_second_is_confirmed_within_seconds", "TrustTest.test_his_key_right_before_ours_stops_it"
    HANDS = "TrustTest.test_what_was_typed_before_this_claude_and_an_attach_are_no_hands"
    MUTANTS = {
        "second-half": (D, "Daemon", "        if self.restart:\n            try:\n                if self.restart.trust(",
                        "        if self.restart and self.time_left() >= JO_MIN_TIME_LEFT_S:\n            try:\n"
                        "                if self.restart.trust(", ANY),
        "time-left": (R, "RestartWorker", "time_left() < TRUST_LEFT_S", "time_left() < 25", ANY),
        "old-panes": (D, "Daemon", "now - self.panes_at >= PANES_EVERY_MS", "now - self.panes_at >= 15000", ANY),
        "last-look": (D, "Daemon", "        if panes is not None:\n            self._trust(", "        if False:\n            self._trust(", ANY),
        "young-ttl": (J, "screen_state", "if hit and not young and now_ms", "if hit and now_ms", ANY),
        "young-hysteresis": (J, "screen_state", "if hit and not young and hit[1]", "if hit and hit[1]", ANY),
        "young": (J, "build_sessions", "young=born is not None and now_ms - born < SCREEN_YOUNG_MS", "young=False", ANY),
        "since": (JAP, "trust_hands", ", since=J._proc_start_ms(mail.env, t.pid)", "",
                  "MinuteTest.test_his_last_key_before_the_switch_holds_nothing_up"),
        "since-typed": (M, "Mail", "f[0] >= since // 1000 and ", "", HANDS),
        "since-attach": (M, "Mail", " and not (len(f) == 2 and f[0] - f[1] < ATTACH_S)", "", HANDS),
        "attach-any": (M, "Mail", "f[0] - f[1] < ATTACH_S", "True", HANDS),
        "no-try": (R, "RestartWorker", "if JAP.trust_hands(self.mail, tr.target):", "if False:", HANDS),
        "touched": (JAP, "execute_trust", ", touched=touched", "", KEYS),
        "yes-wait": (R, "RestartWorker", "if tr.on_yes and not t.get(\"yes\"):", "if False:", "TrustTest.test_a_focus_somebody_moved_waits_for_his_enter"),
        "yes-wait-no": (R, "RestartWorker", "if now - (J._int(t.get(\"yes\")) or 0) <", "if tr.on_yes and now - (J._int(t.get(\"yes\")) or 0) <",
                        "TrustTest.test_a_focus_somebody_moved_waits_for_his_enter"),
        "one-set": (R, "RestartWorker", 'if any(x.get("n") and (x.get("pid"), x.get("start")) == (tr.target.pid, tr.target.start) for x in tries.values()):', "if False:", "TrustTest.test_one_dialog_gets_one_set_of_keys"),
        "one-set-name": (R, "RestartWorker", 'if any(x.get("n") and (x.get("pid"), x.get("start")) == (tr.target.pid, tr.target.start) for x in tries.values()):', 'if t.get("fp") == tr.fp and t.get("n"):', "TrustTest.test_one_dialog_gets_one_set_of_keys"),
        "one-set-text": (R, "RestartWorker", 'if any(x.get("n") and (x.get("pid"), x.get("start")) == (tr.target.pid, tr.target.start) for x in tries.values()):',
                         'if any(x.get("fp") == tr.fp and x.get("n") for x in tries.values()):', "TrustTest.test_another_width_of_the_pane_is_no_other_dialog"),
        "one-set-pid": (R, "RestartWorker", '(x.get("pid"), x.get("start")) == (tr.target.pid, tr.target.start)', 'x.get("pid") == tr.target.pid', "TrustTest.test_another_claude_gets_its_own_keys"),
        "no-record": (R, "RestartWorker", " if isinstance(v, dict)}", "}", "TrustTest.test_an_entry_that_is_no_record_is_dropped"),
        "one-set-forgotten": (R, "RestartWorker", """
                  and not (t.get("pid") and self.env.proc_start(t["pid"]) == t.get("start"))]:""", "]:", "TrustTest.test_one_dialog_gets_one_set_of_keys"),
        "one-set-forever": (R, "RestartWorker", 'self.env.proc_start(t["pid"]) == t.get("start")', "True", "TrustTest.test_one_dialog_gets_one_set_of_keys"),
        "one-set-start": (R, "RestartWorker", 'self.env.proc_start(t["pid"]) == t.get("start")', 'self.env.proc_start(t["pid"])', "TrustTest.test_one_dialog_gets_one_set_of_keys"),
        "one-set-crash": (R, "RestartWorker", "            self.persist()  # before the keys", "            pass  # before the keys", "TrustTest.test_a_run_that_dies_over_the_keys_sends_no_second_set"),
        "sent-unknown": (JAP, "execute_trust", "touched=touched) is False:", "touched=touched) is not True:", "TrustTest.test_tmux_that_does_not_say_whether_the_keys_went_counts_as_sent"),
        "sent": (JAP, "execute_trust", 'sent.add(item["name"])', "pass", "TrustTest.test_one_dialog_gets_one_set_of_keys"),
        "no-key-again": (R, "RestartWorker", "if not sent:", "if False:", "TrustTest.test_a_try_without_a_key_comes_again_and_is_logged_once"),
        "no-key-log": (R, "RestartWorker", 'if msg != t.get("why"):', "if True:", "TrustTest.test_a_try_without_a_key_comes_again_and_is_logged_once"),
        "no-key-why": (R, "RestartWorker", 'if msg != t.get("why"):', "if sent:", "TrustTest.test_a_try_without_a_key_comes_again_and_is_logged_once"),
        "other-claude": (R, "RestartWorker", 'if t.get("fp") != tr.fp:', "if not t:", "TrustTest.test_another_claude_gets_its_own_keys"),
        "order": (R, "RestartWorker", 'for k in ("n", "at")', 'for k in ("at",)', "TrustTest.test_a_dialog_that_got_its_keys_goes_after_the_others"),
        "repo-hand": (JAP, "read_trust", "os.path.realpath(cwd), on_yes)", "os.path.realpath(cwd))", "TrustTest.test_a_session_below_the_top_of_its_repository"),
        "young-owner": (J, "screen_state", "if hit and not young and hit[1] != res:", 'if hit and (not young or str(res).startswith("owner")) and hit[1] != res:',
                        "TrustTest.test_the_next_dialog_of_a_young_claude_is_said_at_once"),
        "look-time": (D, "Daemon", "self.look_s = time.monotonic() - t0", "self.look_s = 0", "SlowTest.test_a_slow_box_or_a_late_run_takes_no_last_look"),
        "off-in-between": (R, "RestartWorker", "or os.path.exists(self.env.path(TRUST_OFF)):\n                return\n            t, now", "or False:\n                return\n            t, now",
                           "TrustTest.test_the_switch_stops_the_sessions_that_are_left"),
        "tick-limit": (R, "RestartWorker", " or time.monotonic() >= end", "", "TrustTest.test_dialogs_that_hang_leave_the_mail_its_time"),
        "tick-room": (R, "RestartWorker", "min(end - time.monotonic(), ", "min(99, ", "TrustTest.test_dialogs_that_hang_leave_the_mail_its_time"),
        "run-room": (R, "RestartWorker", "time_left() + TRUST_OVER_S", "99", "SlowTest.test_no_confirmation_runs_into_the_next_minute"),
        "slow-look": (D, "Daemon", "self.look_s > 1 or ", "", "SlowTest.test_a_slow_box_or_a_late_run_takes_no_last_look"),
        "late-look": (D, "Daemon", " or self.time_left() < 1:", ":", "SlowTest.test_a_slow_box_or_a_late_run_takes_no_last_look"),
        "own-session": (R, "RestartWorker", ' and not s.get("self")', "", "TrustTest.test_neither_a_session_outside_the_manifest_nor_his_own"),
        "not-in-manifest": (R, "RestartWorker", "not own or os.path.realpath(tr.folder) != os.path.realpath(own)",
                            "own and os.path.realpath(tr.folder) != os.path.realpath(own)", "TrustTest.test_neither_a_session_outside_the_manifest_nor_his_own"),
    }

    def test_every_rule_fails_its_test_without_it(self):
        TM.run_mutants(self, sys.modules[__name__], self.MUTANTS)


# only the new cases: the inherited ones run in test_jarvisapprove
for _n in [n for n in dir(TP.TrustTest) if n.startswith("test_")]:
    setattr(TrustTest, _n, None)
    setattr(MinuteTest, _n, None)
for _n in [n for n in dir(MinuteTest) if n.startswith("test_")]:
    if _n not in SlowTest.__dict__:
        setattr(SlowTest, _n, None)

if __name__ == "__main__":
    unittest.main()
