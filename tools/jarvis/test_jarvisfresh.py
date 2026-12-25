"""Jarvis F5g V3: the daily `/clear` (jarvisfresh) and the brief a fresh conversation starts from. Fake box of
jarvis_fixtures + the in-memory tmux of test_jarvismail; no real tmux, no real claude."""
import json
import os
import sys
import time
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import cr_digest  # noqa: E402
import cr_task  # noqa: E402
import jarvis_d  # noqa: E402
import jarvisacct as JC  # noqa: E402
import jarvisalert as JA  # noqa: E402
import jarvisfresh as JF  # noqa: E402
import jarvisguard as JG  # noqa: E402
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402
import test_jarvismail as TM  # noqa: E402
from jarvis_fixtures import assistant, ev_line, user  # noqa: E402

JARVIS, TARGET, OTHER = TM.JARVIS, TM.TARGET, TM.OTHER
MIN = 60 * 1000
SID, NEW = "0000000b-0000-4000-8000-000000000000", "000000cc-0000-4000-8000-000000000000"


class Tmux(TM.FakeTmux):
    """`/clear` as measured on 2.1.355: a new sessionId under the same pid, `start source=clear`, no `work`."""

    clears = True   # Enter over "/clear" runs it
    event = True    # … and the SessionStart hook speaks
    stuck = False   # C-e C-u do nothing
    renames = True  # Enter over "/rename jarvis" gives the name: no event, no turn, `name` in the registry (2.1.357)
    named = None
    collides = False  # another live conversation holds the name (2.1.358)

    def __call__(self, args):
        if args[0] == "send-keys":
            p = self.panes[args[args.index("-t") + 1]]
            if args[-2:] == ["C-e", "C-u"]:
                self.calls.append(list(args))
                p.box = p.box if self.stuck else ""
                return 0, ""
            if args[-1] == "Enter" and p.box == JF.COMMAND:
                self.calls.append(list(args))
                if self.clears:
                    p.box = ""
                    self.fx.registry(JARVIS, 11, "%1", sid=NEW, status_at=self.fx.clock.ms)
                    if self.event:
                        self.fx.append_events(ev_line("start", JARVIS, self.fx.clock.ms, 11, "source=clear exe=2.1.355"))
                return 0, ""
            if args[-1] == "Enter" and p.box == JF.RENAME:
                self.calls.append(list(args))
                if self.renames:
                    p.box, self.named = "", "jarvis"
                    self.fx.registry(JARVIS, 11, "%1", sid=NEW, status_at=self.fx.clock.ms, nameSource=(
                        "collision" if self.collides else "user"), title="jarvis" + "-tichy-potok" * self.collides)
                return 0, ""
        return super().__call__(args)


class Base(TM.Base):
    def setUp(self):
        super().setUp()
        old, self.tm = self.tm, Tmux(self.fx)
        self.tm.panes = old.panes
        self.m.tmux = self.tm
        self.prompt(age_s=3600)
        self.talk()
        self.alerts, self.acct, self.tmux_ok, self.left = {}, {}, True, 60.0
        self.guard = JG.Guard(self.env, {"okSince": self.fx.clock.ms - 5 * MIN, "pid": 11, "sid": SID}, mail=self.m)
        self.saved = []
        self.w = self.worker()

    def tearDown(self):
        for c in self.tm.keys():
            self.assertIn(c[3:], (["Enter"], ["C-e", "C-u"]), c)  # never C-c, never Escape

    def worker(self, state=None):
        def persist():
            self.saved.append((len(self.tm.writes()), dict(self.w.state)))
        return JF.FreshWorker(self.env, state, mail=self.m, guard=self.guard, persist=persist)

    def talk(self, text="Klid, pane.", tokens=90000):
        a = assistant(text)
        a["message"]["usage"] = {"input_tokens": 5, "cache_read_input_tokens": tokens, "cache_creation_input_tokens": 0}
        self.tr = self.fx.transcript("/home/u/proj", SID, [user("ahoj"), a])
        self.me = {"name": JARVIS, "self": True, "state": "idle", "transcript": self.tr, "endsWithQuestion": "?" in text}

    def tick(self, seconds=5):
        self.fx.clock.advance(seconds)
        return self.w.tick({JARVIS: self.me}, JARVIS, self.fold(), self.fx.clock.ms, self.alerts, self.acct,
                           self.tmux_ok, lambda: self.left)

    def pane(self):
        return self.tm.panes["%1"]

    def enters(self):
        return [c for c in self.tm.keys() if c[-1] == "Enter"]


class ClearTest(Base):
    def test_a_quiet_moment_clears_once_a_day(self):
        self.tick()
        w = self.tm.writes()
        self.assertEqual([c[0] for c in w], ["load-buffer", "paste-buffer", "send-keys"])
        self.assertTrue(self.w.open())
        self.tick()
        self.assertEqual((self.w.s["result"], self.w.open()), ("ok", False))
        self.fx.clock.advance(3600)
        self.w = self.worker(json.loads(json.dumps(self.w.state)))
        self.tick()
        self.assertEqual(len(self.enters()), 1)
        self.fx.clock.advance(24 * 3600)
        self.guard.s["okSince"] = self.fx.clock.ms
        self.fx.registry(JARVIS, 11, "%1", sid=NEW)
        self.w.s["renameBy"] = 0
        self.tick()
        self.assertEqual(len(self.enters()), 2)

    # ------------------------------------------------------------- F6a A2: the name after it

    def cleared(self):
        self.tick()
        self.tick()
        self.assertEqual(self.w.s["result"], "ok")
        self.tm.calls.clear()

    def test_f6a_the_fresh_conversation_gets_a_short_name(self):
        self.cleared()
        self.tick()
        self.assertEqual([c[0] for c in self.tm.writes()], ["load-buffer", "paste-buffer", "send-keys"])
        self.assertTrue(self.w.open())  # no wake into it
        self.w = self.worker(json.loads(json.dumps(self.w.state)))
        self.tick()
        self.assertEqual((self.tm.named, self.w.s["renamed"], self.w.s["result"], self.w.open()),
                         ("jarvis", "ok", "ok", False))
        for _ in range(5):
            self.tick(60)
        self.assertEqual(len(self.enters()), 1)

    def test_f6a_only_after_a_clear_of_its_own_and_only_without_the_name(self):
        self.assertEqual(self.w.s["renameBy"], 0)
        self.w.s["day"] = time.strftime("%Y-%m-%d", time.localtime(self.fx.clock.ms / 1000))
        self.tick()
        self.assertEqual(self.tm.writes(), [])
        self.setUp()
        self.cleared()
        self.fx.registry(JARVIS, 11, "%1", sid=NEW, title="jarvis")
        self.tick()
        self.assertEqual((self.tm.writes(), self.w.s["renamed"]), ([], "ok"))

    def test_f6a_the_name_waits_for_an_empty_box_an_idle_jarvis_and_his_wake(self):
        for what in ("draft", "busy", "dialog", "client", "wake", "time", "off"):
            self.setUp()
            self.cleared()
            if what == "draft":
                self.pane().box = "rozepsané"
            elif what == "busy":
                self.fx.registry(JARVIS, 11, "%1", sid=NEW, status="busy")
            elif what == "dialog":
                self.pane().selector = True
            elif what == "client":
                self.pane().activity = [self.fx.clock.ms // 1000]
            elif what == "wake":
                self.alerts = {"wb": {"id": "w"}}
            elif what == "time":
                self.left = 20.0
            else:
                open(self.env.path(JF.FRESH_OFF), "w").close()
            self.tick()
            self.assertEqual((self.tm.writes(), self.w.open()), ([], False), what)
            self.tick(601)
            self.tick(5)
            self.assertEqual((self.tm.writes(), self.w.s["renamed"]), ([], "late"), what)

    def test_f6a_a_name_that_does_not_take_leaves_an_empty_box_and_nothing_else(self):
        self.tm.renames = False
        self.cleared()
        self.tick()
        self.tick(61)
        self.assertEqual([c[3:] for c in self.tm.keys()], [["Enter"], ["C-e", "C-u"]])
        self.assertEqual((self.pane().box, self.w.s["renamed"], self.w.s["result"], self.w.open()),
                         ("", "cleaned", "ok", False))
        for _ in range(5):
            self.tick(60)
        self.assertEqual(len(self.enters()), 1)

    def test_f6a_the_name_that_claude_gives_when_another_session_holds_it_will_do(self):
        self.tm.collides = True
        self.cleared()
        self.tick()
        self.tick()
        self.assertEqual((self.w.s["renamed"], self.w.open()), ("ok", False))
        for title, source in (("jarvis-na-telefonu", "user"), ("jarvisek", "collision")):  # not given by our command
            self.setUp()
            self.cleared()
            self.fx.registry(JARVIS, 11, "%1", sid=NEW, title=title, nameSource=source)
            self.tick()
            self.assertEqual(self.w.s["phase"], "rename", title)

    def test_f6a_no_name_into_another_process(self):
        for kw in (dict(pid=13), dict(proc_start="888")):
            self.setUp()
            self.cleared()
            pid = kw.pop("pid", 11)
            if pid != 11:
                self.fx.procs.pop(11)
                self.fx.ppids[pid] = 10
            self.fx.registry(JARVIS, pid, "%1", sid=NEW, **kw)
            self.tick()
            self.assertEqual((self.tm.writes(), self.w.s["renamed"]), ([], "process-gone"), pid)

    def test_f6a_a_name_whose_enter_did_not_go_is_cleaned_at_once(self):
        self.cleared()
        orig = self.m.tmux

        def tmux(args):
            rc = orig(args)
            if args[0] == "paste-buffer":
                self.pane().mode = "1"
            return rc
        self.m.tmux = tmux
        self.tick()
        self.assertEqual((self.tm.keys(), self.pane().box), ([], JF.RENAME))
        self.pane().mode = "0"
        self.tick()  # long before VERIFY_MS
        self.assertEqual((self.pane().box, self.w.open()), ("", True))

    def test_f6a_the_name_never_goes_out_over_other_words(self):
        self.cleared()
        orig = self.m.tmux

        def tmux(args):
            rc = orig(args)
            if args[0] == "paste-buffer":
                self.pane().box += " a ještě"
            return rc
        self.m.tmux = tmux
        self.tick()
        self.tick(61)
        self.assertEqual((self.tm.keys(), self.pane().box, self.w.s["renamed"]),
                         ([], "/rename jarvis a ještě", "failed"))

    def test_not_before_four_in_the_morning(self):
        lt = time.localtime(self.fx.clock.ms / 1000)
        four = int(time.mktime((lt.tm_year, lt.tm_mon, lt.tm_mday + 1, 4, 0, 0, 0, 0, -1)) * 1000)
        self.assertFalse(self.w._due(four - 1000))
        self.assertTrue(self.w._due(four))

    def held(self, why):
        self.assertEqual(self.w.hold({JARVIS: self.me}, JARVIS, self.fx.clock.ms, self.alerts, self.acct, self.tmux_ok,
                                     lambda: self.left), why)
        self.tick(0)
        self.assertEqual((self.tm.writes(), self.w.s["day"]), ([], None))  # no attempt spent

    def test_hold_fresh_off(self):
        open(self.env.path(JF.FRESH_OFF), "w").close()
        self.held("off")

    def test_hold_mail_off(self):
        open(self.env.path("off"), "w").close()
        self.held("off")

    def test_hold_no_time(self):
        self.left = 29.0
        self.held("time")

    def test_hold_no_tmux(self):
        self.tmux_ok = False
        self.held("time")

    def test_hold_guard(self):
        for k, v in (("okSince", 0), ("why", "dialog"), ("badSince", 5), ("toldAt", 5)):
            with mock.patch.dict(self.guard.s, {k: v}):
                self.held("guard")
        self.w.guard = None
        self.held("guard")

    def test_hold_open_wake(self):
        self.alerts = {"wb": {"id": "w"}}
        self.held("wake")

    def test_hold_pending_items(self):
        self.alerts = {"items": [{"src": "task"}]}
        self.held("wake")

    def test_hold_account_switch(self):
        for k in ("request", "verify"):
            self.acct = {k: {"id": "x"}}
            self.held("switch")
        self.acct = {}
        open(self.env.path(JC.REQUEST), "w").close()
        self.held("switch")

    def test_hold_proposal(self):
        self.m._pending = lambda: 1
        self.held("proposal")

    def test_hold_question(self):
        self.talk("Mám zavřít staré?")
        self.held("question")

    def test_hold_lukas_prompt(self):
        for p in ("last-prompt", "last-prompt.held"):
            J.atomic_write(self.env.path(p), json.dumps({"id": "p", "at": self.fx.clock.ms - 29 * MIN}))
            self.held("conversation")
            os.unlink(self.env.path(p))

    def test_hold_client_input(self):
        self.pane().activity = [self.fx.clock.ms // 1000 - 29 * 60]
        self.held("client")

    def test_u5_hold_client_just_connected_or_unknown(self):
        self.pane().activity = [self.fx.clock.ms // 1000 - 31 * 60]
        self.assertIsNone(self.w.hold({JARVIS: self.me}, JARVIS, self.fx.clock.ms, {}, {}, True, lambda: 60.0))
        self.pane().activity = [self.fx.clock.ms // 1000 - 60]
        self.assertEqual(self.w.hold({JARVIS: self.me}, JARVIS, self.fx.clock.ms, {}, {}, True, lambda: 60.0), "client")

    def test_hold_small_conversation(self):
        self.talk(tokens=30000)
        self.held("small")

    def test_a_draft_in_the_box_spends_no_attempt(self):
        self.pane().box = "rozepsané"
        self.tick()
        self.assertEqual((self.tm.writes(), self.w.s["day"], self.pane().box), ([], None, "rozepsané"))

    def test_saved_before_the_paste_and_never_pasted_twice(self):
        self.tick()
        writes, st = self.saved[0]
        self.assertEqual((writes, st["phase"], bool(st["day"])), (0, "paste", True))
        self.tm.calls.clear()
        self.w = self.worker(st)  # the daemon died right after the save
        self.fx.registry(JARVIS, 11, "%1", sid=SID)
        for _ in range(30):
            self.tick()
        self.assertEqual(self.tm.writes(), [])
        self.assertFalse(self.w.open())

    def test_enter_only_over_exactly_clear(self):
        self.pane().echo = False
        orig = self.tm.__call__

        def tmux(args):
            if args[0] == "paste-buffer":
                self.pane().box = "/clear tohle"
            return orig(args)
        self.m.tmux = tmux
        self.tick()
        for _ in range(14):
            self.tick()
        self.assertEqual((self.tm.keys(), self.pane().box, self.w.s["result"]), ([], "/clear tohle", "failed"))

    def test_a_lost_enter_ends_in_an_empty_box_and_no_second_enter(self):
        self.tm.clears = False
        self.tick()
        for _ in range(10):
            self.tick()
        self.assertEqual((len(self.tm.keys()), self.pane().box), (1, "/clear"))  # its 60 seconds
        self.tick(20)
        self.assertEqual([c[3:] for c in self.tm.keys()], [["Enter"], ["C-e", "C-u"]])
        self.assertEqual((self.pane().box, self.w.s["result"]), ("", "cleaned"))
        self.assertTrue(os.path.exists(self.env.path("last-prompt")))

    def test_a_box_that_stays_full_is_a_failure(self):
        self.tm.clears, self.tm.stuck = False, True
        self.tick()
        self.tick(61)
        self.assertEqual(self.w.s["result"], "failed")

    def test_someone_typing_is_left_alone(self):
        self.tm.clears = False
        self.tick()
        self.fx.clock.advance(61)
        self.pane().activity = [self.fx.clock.ms // 1000]
        self.tick(0)
        self.assertEqual((len(self.tm.keys()), self.w.s["result"]), (1, "failed"))

    def test_a_new_id_without_the_event_is_not_yet_success(self):
        self.tm.event = False
        self.tick()
        self.fx.append_events(ev_line("start", JARVIS, self.fx.clock.ms, 11, "source=resume exe=2.1.355"))
        self.tick()
        self.assertTrue(self.w.open())
        self.tick(61)
        self.assertEqual((self.w.s["result"], self.w.s["okAt"]), ("no-event", 0))

    def test_u5_an_older_clear_is_no_proof(self):
        self.tm.event = False
        self.fx.append_events(ev_line("start", JARVIS, self.fx.clock.ms - 3600 * 1000, 11, "source=clear exe=2.1.355"))
        self.tick()
        self.tick()
        self.assertTrue(self.w.open())
        self.tick(61)
        self.assertEqual(self.w.s["result"], "no-event")

    def test_another_process_is_no_success(self):
        self.tick()
        self.fx.registry(JARVIS, 11, "%1", sid=NEW, proc_start="999")
        self.tick()
        self.assertEqual(self.w.s["result"], "process-gone")

    def test_success_forgets_the_old_prompts(self):
        for p in JF.PROMPTS:
            J.atomic_write(self.env.path(p), json.dumps({"id": "p", "at": self.fx.clock.ms - 40 * MIN}))
        self.tick()
        self.tick()
        self.assertEqual([p for p in JF.PROMPTS if os.path.exists(self.env.path(p))], [])

    def test_no_wake_and_no_account_switch_meanwhile(self):
        a = JA.AlertWorker(self.env, mail=self.m, presence=lambda: None)
        a.fresh_open = self.w.open
        c = JC.AccountWorker(self.env, mail=self.m)
        c.fresh_holds = self.w.holds_switch
        me = {JARVIS: dict(self.me, sessionId=SID)}

        def holds():
            now = self.fx.clock.ms
            return a.wake_hold(now, JARVIS), c.hold(now, me, JARVIS, self.fold(), False)
        self.assertEqual(holds(), (None, None))
        self.tick()
        self.assertEqual(holds(), ("fresh", "nová konverzace"))
        self.tick()
        self.assertEqual(holds(), (None, "nová konverzace"))
        self.fx.clock.advance(5 * 60)
        self.assertEqual(holds(), (None, None))


class DaemonTest(Base):
    def daemon(self):
        d = jarvis_d.Daemon(self.env)
        d.mail.mail.tmux = self.tm
        d.mail.mail.sleep = lambda s: None
        return d

    def test_end_to_end_across_new_runs(self):
        self.fx.registry(TARGET, 200, "%2", status="busy", status_at=self.fx.clock.ms)
        self.fx.registry(OTHER, 300, "%3", status="busy", status_at=self.fx.clock.ms)
        for _ in range(8):
            d = self.daemon()
            d.tick()
            self.fx.clock.advance(60)
        self.assertEqual(len(self.enters()), 2, d.errors)  # the `/clear` and the name
        self.assertEqual(self.tm.named, "jarvis")
        st = J.read_json(self.env.path("d-state.json"))["fresh"]
        self.assertEqual((st["result"], st["phase"]), ("ok", None))
        self.assertIs(d.alerts.fresh_open.__self__, d.fresh)
        self.assertIs(d.acct.fresh_holds.__self__, d.fresh)
        self.assertEqual([a["text"] for a in JA.read_alerts(self.env)], [])

    def test_a_run_without_the_module_keeps_its_state(self):
        d = self.daemon()
        d.fresh.s["day"] = "2026-11-06"
        d._write_dstate()
        with mock.patch.dict(sys.modules, {"jarvisfresh": None}):
            d = self.daemon()
            d.tick()
        self.assertEqual(J.read_json(self.env.path("d-state.json"))["fresh"]["day"], "2026-11-06")


class BriefTest(Base):
    def brief(self, cap=8000):
        import io
        out = io.StringIO()
        self.assertEqual(cr_digest.main(["brief", "--max-chars", str(cap)], env=self.env, out=out, err=io.StringIO()), 0)
        return out.getvalue()

    def fill(self):
        now = self.fx.clock.ms
        for i in range(7):
            cr_task.append(self.env, {"v": 1, "at": now + i, "ev": "add", "id": M.now_id("t", now + i),
                                      "title": f"Úkol číslo {i}", "to": TARGET, "ac": None, "by": "jarvis"})
        JA.Reminders(self.env).append({"v": 1, "at": now, "ev": "add", "id": M.now_id("r", now), "text": "Zavolat Petrovi",
                                       "due": now + 3600000, "by": "lukas"})
        for i in range(6):
            JA.AlertFile(self.env).write(JA.alert_line(JA.new_id("a", now), "jsay", now + i, f"Věta číslo {i}."))
        self.prompt()
        self.m.send(TARGET, "Spusť testy.")

    def test_a_fresh_conversation_knows_what_stands(self):
        self.fill()
        b = self.brief()
        self.assertRegex(b, r"Návrhy čekající na Lukášovo ano:\n  m-\S+ Poslat zprávu do jarvis-test\n")
        self.assertIn("Otevřené úkoly (posledních 5 z 7):", b)
        self.assertNotIn("Úkol číslo 1»", b)
        self.assertRegex(b, r"  t-\S+ «Úkol číslo 6» → jarvis-test · ")
        self.assertRegex(b, r"Připomínky:\n  r-\S+ .*«Zavolat Petrovi»")
        self.assertIn("Naposledy Lukáš slyšel:", b)
        self.assertIn("«Věta číslo 5.»", b)
        self.assertNotIn("Věta číslo 0", b)

    def test_with_fifty_sessions_only_the_list_is_cut(self):
        self.fill()
        for i in range(50):
            self.fx.session(f"claude-server-projekt-{i}--dlouhy-alias-{i}", 1000 + i * 10, f"%{100 + i}", status="idle")
            self.fx.transcript("/home/u/proj", f"{1000 + i * 10:08x}-0000-4000-8000-000000000000", [
                {"type": "ai-title", "aiTitle": "Titulek " + "slovo " * 14}, user("x"), assistant("Hotovo.")])
        b = self.brief()  # the hook's cap
        self.assertLessEqual(len(b), 8000)
        self.assertIn("«Věta číslo 5.»", b)
        b = self.brief(3000)
        self.assertLessEqual(len(b), 3000)
        self.assertIn("«Věta číslo 5.»", b)
        self.assertLess(b.index("«Věta číslo 5.»"), b.index("\nSessions:"))
        self.assertRegex(b.splitlines()[-1], r"^… \+\d+ dalších$")

    def test_one_broken_source_costs_only_itself(self):
        self.fill()
        with mock.patch.object(cr_task, "fold", side_effect=ValueError):
            b = self.brief()
        self.assertNotIn("Otevřené úkoly", b)
        self.assertIn("Naposledy Lukáš slyšel:", b)


if __name__ == "__main__":
    unittest.main()
