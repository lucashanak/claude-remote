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
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402
import jarvisrestart as R  # noqa: E402
import test_jarvisapprove as TP  # noqa: E402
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
        self.w.tick(self.sessions, self.fx.clock.ms, **kw)

    def test_restart_confirms_only_the_sessions_own_folder(self):
        self.go()
        # /etc is no folder of his, ~/sub is not the folder the app started that session in
        self.assertEqual([self.tt.state[p] for p in ("%20", "%21", "%22", "%23")], ["trusted", "trusted", "open", "open"])
        self.assertEqual(self.keys(), ["Down", "Enter"] * 2)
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
        self.tt.stuck_down.add("%20")
        for _ in range(R.TRUST_TRIES + 5):
            self.fx.clock.advance(20)
            self.go()
        self.assertLessEqual(self.keys().count("Down"), 2 + R.TRUST_TRIES)
        self.assertEqual(self.tt.state["%20"], "open")

    def test_restart_trust_switches(self):
        for f in (R.TRUST_OFF, "off"):
            open(self.env.path(f), "w").close()
            self.go()
            os.unlink(self.env.path(f))
        self.go(time_left=lambda: 5.0)
        self.assertEqual(self.keys(), [])


# only the new cases: the inherited ones run in test_jarvisapprove
for _n in [n for n in dir(TP.TrustTest) if n.startswith("test_")]:
    setattr(TrustTest, _n, None)

if __name__ == "__main__":
    unittest.main()
