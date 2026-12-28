"""F9 C: what Jarvis clears up after a crash: the dialog of another account and the turns a restart interrupted.
Every login and text here is invented; the shape of the first dialog is that of Claude 2.1.358."""
import json
import os
import re
import sys
import unittest
from unittest import mock

import cr_approve
import cr_digest
import jarvisalert as JA
import jarvisapprove as JAP
import jarvislib as J
import jarvismail as M
import test_jarvisapprove as TA
import test_jarvismail as TM
from jarvis_fixtures import T0, assistant, ev_line, guarded_key, user

NBSP = "\u00a0"
EM = "eva@priklad.cz"
LABEL = f"{EM} (Spolek)"
BOX = TM.RULE + f"\n❯{NBSP}\n" + TM.RULE
H = 3600 * 1000


def dialog1(focus=0, label=LABEL, copy=None, above="", foot="  \x1b[38;5;248menter to confirm · esc to exit\x1b[39m\n"):
    opts = ["Exit Claude Code", "Change login", f"Copy to {copy or label} and continue"]
    return (above + "\x1b[38;5;220m" + "▔" * 100 + "\n  \x1b[1mThis session belongs to another account\x1b[0m\n\n"
            f"  \x1b[38;5;248mStarted as    \x1b[39manother account\n  Logged in as  {label}\n\n"
            + "".join(f"  {'❯' if i == focus else ' '} {o}\n" for i, o in enumerate(opts)) + "\n\n" + foot)


def dialog2(focus=1, label=LABEL):
    return ("❯ an older prompt\n● ok\n" + "▔" * 100 + f"\n  Copy this session to {label}?\n\n"
            "  Continuing this conversation in a new account shares its history.\n\n"
            + "".join(f"  {'❯' if i == focus else ' '} {o}\n" for i, o in enumerate(["Continue", "Go Back"])))


class ScreenTest(unittest.TestCase):
    def look(self, raw):
        s = J.owner_screen(raw)
        return s and (s["stage"], s["focus"], s["label"])

    def test_both_dialogs(self):
        for i, f in enumerate(("exit", "login", "copy")):
            self.assertEqual(self.look(dialog1(i)), (1, f, LABEL))
        self.assertEqual(self.look(dialog2(1)), (2, "back", LABEL))
        self.assertEqual(self.look(dialog2(0)), (2, "go", LABEL))
        self.assertEqual(J.owner_screen(dialog1(0))["text"], J.owner_screen(dialog1(2))["text"])

    def test_rows_wrapped_by_a_narrow_pane(self):
        raw = (f"  This session belongs to\n  another account\n\n  Started as    another\n                account\n  Logged in as  {EM}\n"
               f"                (Spolek)\n\n    Exit Claude Code\n    Change login\n  ❯ Copy to {EM}\n    (Spolek) and continue\n\n"
               "  Enter to confirm ·\n  Esc to exit")
        self.assertEqual(self.look(raw), (1, "copy", LABEL))

    def test_the_last_title_decides(self):
        self.assertEqual(self.look(dialog1(2, label="jina@priklad.cz (X)") + dialog1(0)), (1, "exit", LABEL))
        self.assertIsNone(self.look(dialog1(0) + "  This session belongs to another account\n"))

    def test_anything_else_is_no_dialog(self):
        for what, raw in {
            "the input box below": dialog1() + BOX,
            "a box row in it": dialog1().replace("  ❯ Exit", f"❯{NBSP}Exit"),
            "two pointers": dialog1().replace("    Change", "  ❯ Change"),
            "no pointer": dialog1(9),
            "another login in the copy": dialog1(copy=EM + ".evil (Spolek)"),
            "another option": dialog1().replace("Change login", "Delete it"),
            "one option more": dialog1().replace("    Change login\n", "    Change login\n    Delete it\n"),
            "no footer": dialog1(foot=""),
            "a prompt": TM.screen(),
        }.items():
            self.assertIsNone(J.owner_screen(raw), what)
        self.assertIsNone(J.owner_screen(None))


class OwnerTmux:
    """Panes on the first dialog; after Copy the second one, after Continue the input box. `dead`: panes whose claude ended."""

    def __init__(self, base, fx, panes):
        self.base, self.fx = base, fx
        self.at = {p: [1, 0] for p in panes}
        self.pids = panes
        self.answers, self.stuck, self.second, self.one = {p: [] for p in panes}, set(), {}, set()
        self.on_enter = None
        self.wraps = set()  # panes whose menu goes from Change login back to Exit

    def __getattr__(self, k):
        return getattr(self.base, k)

    def screen(self, p):
        stage, f = self.at[p]
        return {1: lambda: dialog1(f), 2: lambda: dialog2(f, self.second.get(p, LABEL)), 3: lambda: "● ok\n" + BOX,
                0: lambda: "$ "}[stage]()

    def __call__(self, args):
        p = args[args.index("-t") + 1] if "-t" in args else None
        if p not in self.at or args[0] not in ("capture-pane", "if-shell", "send-keys"):
            return self.base(args)
        if args[0] == "capture-pane":
            return 0, self.screen(p)
        if args[0] == "if-shell":
            key = guarded_key(args, self.screen(p))
            if key:
                self(["send-keys", "-t", p, key])
            return 0, "sent\n" if key else ""
        self.base.calls.append(list(args))
        stage, f = self.at[p]
        k = args[-1]
        if k in ("Down", "Up"):
            if p in self.wraps and (stage, f, k) == (1, 1, "Down"):
                self.at[p][1] = 0
            elif p not in self.stuck:
                self.at[p][1] = max(0, min(2 if stage == 1 else 1, f + (1 if k == "Down" else -1)))
        elif k == "Enter":
            opt = (["exit", "login", "copy"] if stage == 1 else ["go", "back"])[f]
            self.answers[p].append(opt)
            self.at[p] = {"copy": [3, 0] if p in self.one else [2, 1], "go": [3, 0]}.get(opt, [0, 0])
            if self.on_enter:
                self.on_enter(p, opt)
        return 0, ""


class OwnerTest(TA.Base):
    NAMES = [f"claude-server-pr{i}-yolo" for i in range(7)]

    def setUp(self):
        super().setUp()
        fx = self.fx
        self.login("acc-klub", EM, "u-eva")
        self.login("old-petr", "petr@priklad.cz", "u-petr")
        self.panes = {}
        for i in range(7):
            self.add(i)
        self.ot = OwnerTmux(self.tm, fx, dict(self.panes))
        self.m.tmux = self.ot
        self.waiting(2)
        p = mock.patch.object(JAP, "COPY_WAIT_S", 5.0)
        p.start()
        self.addCleanup(p.stop)

    def login(self, slug, email, uuid):
        with open(os.path.join(self.fx.account_dir(slug), ".claude.json"), "w") as f:
            json.dump({"oauthAccount": {"emailAddress": email, "accountUuid": uuid}}, f)

    def add(self, i):
        fx, pp, pid, pane = self.fx, 500 + 10 * i, 501 + 10 * i, f"%{50 + i}"
        self.panes[pane] = pid
        fx.pane(pane, pp, self.NAMES[i])
        self.tm.add(TM.Pane(self.NAMES[i], pane, pp, pid))
        fx.ptable.update({pp: (1, "bash"), pid: (pp, "claude")})
        fx.procs[pid] = str(8000 + i)
        fx.cwds[pid] = os.path.join(fx.home, "pr")
        self.on(i, "acc-klub")

    def on(self, i, slug):
        self.fx.environs[501 + 10 * i] = {"CLAUDE_CONFIG_DIR": self.fx.account_dir(slug)}

    def waiting(self, n, account="acc-klub", **kw):
        names = self.NAMES[:n]
        self.fx.write_manifest([{"tmuxSessionName": x, "accountSlug": account} for x in self.NAMES])
        tp = self.fx.transcript("/p", "aa", [{"type": "session-owner", "accountUuid": "u-petr"}])
        J.atomic_write(self.env.path("status.json"), json.dumps({
            "v": 1, "gen": 1, "at": self.fx.clock.ms, "d_heartbeat": self.fx.clock.ms, "sessions": {
                x: dict({"name": x, "short": J.short_name(x), "state": "waiting", "waitingFor": J.OWNER_CZ,
                         "transcript": tp}, **kw) for x in names}}))

    def run1(self, *argv):
        rc, out, err = self.run_cli("propose", *(argv or ("--owner-all",)))
        self.assertEqual(rc, 0, err)
        with mock.patch.object(JAP.time, "sleep", lambda s: None), \
                mock.patch.object(JAP.execute_owner, "__defaults__", (lambda s: None,)):
            return out, self.approve_and_run()[0]

    def refused(self, i=0):
        ow, why = JAP.read_owner(self.m, self.NAMES[i])
        self.assertIsNone(ow)
        return why

    def test_the_sentence_says_both_accounts_and_the_keys_are_exact(self):
        out, rec = self.run1(self.NAMES[0])
        self.assertIn("pr0 čeká na dialogu cizího účtu: konverzace patří účtu old-petr, session teď běží pod účtem acc-klub. Účet "
                      "acc-klub uvidí celou její historii. Zkopírovat ji a pokračovat?", out)
        self.assertEqual(self.keys(), ["Down", "Down", "Enter", "Up", "Enter"])
        self.assertEqual(self.ot.answers["%50"], ["copy", "go"])
        self.assertEqual((rec["state"], rec["message"]), ("done", "Konverzace zkopírována pod účet acc-klub: pr0."))

    def test_one_yes_for_two_and_the_personal_account_is_marked(self):
        J.atomic_write(self.env.path("personal-accounts"), "acc-klub\n")
        out, rec = self.run1()
        self.assertIn("2 sessions čekají na dialogu cizího účtu: pr0 (patří účtu old-petr), pr1 (patří účtu old-petr). Teď běží "
                      "pod účtem acc-klub (osobní).", out)
        self.assertEqual([self.ot.answers[p] for p in ("%50", "%51", "%52")], [["copy", "go"]] * 2 + [[]])

    def test_an_older_claude_asks_once(self):
        self.ot.one.add("%50")
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual((self.ot.answers["%50"], rec["state"]), (["copy"], "done"))

    def test_a_menu_that_does_not_move_gets_no_enter(self):
        self.ot.stuck.add("%50")
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual((self.keys(), rec["state"]), (["Down"], "failed"))

    def test_another_login_in_the_second_dialog(self):
        self.ot.second["%50"] = EM + ".evil (Spolek)"
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual(self.ot.answers["%50"], ["copy"])
        self.assertIn("dokončete to v aplikaci", rec["message"])

    def test_a_second_dialog_that_does_not_move_is_left_on_go_back(self):
        self.ot.on_enter = lambda p, opt: self.ot.stuck.add(p)
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual((self.ot.answers["%50"], rec["state"]), (["copy"], "failed"))

    def test_a_claude_that_ended_is_not_done(self):
        self.ot.on_enter = lambda p, opt: opt == "go" and self.fx.ptable.pop(self.panes[p])
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual(rec["state"], "failed")
        self.assertNotIn("zkopírována", rec["message"])

    def test_a_restarted_claude_or_his_hands_get_no_key(self):
        self.run_cli("propose", "--owner-all")
        self.fx.procs[501] = "9999"  # the same dialog, another claude
        self.tm.panes["%51"].activity.append(self.fx.clock.ms // 1000)
        rec = self.approve_and_run()[0]
        self.assertEqual(self.keys(), [])
        self.assertIn("pr0 (dialog se změnil), pr1 (někdo do ní píše)", rec["message"])

    def test_what_is_never_offered(self):
        self.on(0, "old-petr")
        self.assertIn("pod jiným účtem, než má zapsaný", self.refused())
        self.waiting(1, account="old-petr")
        self.assertIn("jmenuje jiný účet", self.refused())
        self.waiting(1)
        self.fx.environs[501] = {"CLAUDE_CONFIG_DIR": "/jinam"}
        self.assertIn("nepoznám, pod jakým účtem", self.refused())
        self.on(0, "acc-klub")
        self.login("acc-klub", EM + ".evil", "u-eva")
        self.assertIn("jmenuje jiný účet", self.refused())
        self.login("acc-klub", EM[:-1], "u-eva")
        self.assertIn("jmenuje jiný účet", self.refused())
        J._EMAIL_CACHE.clear()
        self.login("acc-klub", EM, "u-eva")
        J.atomic_write(os.path.join(self.fx.cr, "folder-policies.json"), json.dumps(
            {self.fx.cwds[501]: {"allowedAccountSlugs": ["old-petr"]}}))
        self.assertIn("není pro složku", self.refused())
        os.unlink(os.path.join(self.fx.cr, "folder-policies.json"))
        self.assertIsNotNone(JAP.read_owner(self.m, self.NAMES[0])[0])
        self.fx.cwds[501] = "/srv/deploy"
        self.assertIn("PROD", self.refused())

    def test_at_most_five_of_one_account_and_the_rest_is_named(self):
        self.waiting(7)
        self.on(1, "old-petr")  # its manifest says another one: never joins
        out, rec = self.run1()
        self.assertEqual(len(rec["args"]["items"]), 5)
        self.assertEqual(rec["args"]["rest"], [self.NAMES[6]])
        self.assertIn("Čekají ještě: pr6.", rec["message"])

    def test_two_accounts_never_share_a_sentence(self):
        self.login("petruv", "petr@priklad.cz", "u-petr2")
        self.on(1, "petruv")
        self.fx.write_manifest([{"tmuxSessionName": x, "accountSlug": "petruv" if i == 1 else "acc-klub"}
                                for i, x in enumerate(self.NAMES)])
        base = self.ot.screen
        self.ot.screen = lambda p: dialog1(self.ot.at[p][1], "petr@priklad.cz (Spolek)") if p == "%51" and self.ot.at[p][0] == 1 \
            else base(p)
        self.assertEqual(JAP.read_owner(self.m, self.NAMES[1])[0].slot, "petruv")
        out, rec = self.run1()
        self.assertEqual([(i["name"], i["slot"]) for i in rec["args"]["items"]], [(self.NAMES[0], "acc-klub")])
        self.assertEqual(rec["args"]["rest"], [self.NAMES[1]])
        self.assertNotIn("pr1", out)
        self.assertEqual(self.ot.answers["%51"], [])

    def test_no_enter_when_the_menu_ends_elsewhere(self):
        self.ot.wraps.add("%50")
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual((self.keys(), rec["state"]), (["Down", "Down"], "failed"))

    def test_the_second_dialog_of_another_claude_gets_no_key(self):
        self.ot.on_enter = lambda p, opt: self.fx.procs.update({501: "9999"})
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual((self.ot.answers["%50"], self.keys()[-1]), (["copy"], "Enter"))
        self.assertIn("dokončete to v aplikaci", rec["message"])

    def test_nor_when_he_types_there(self):
        self.ot.on_enter = lambda p, opt: self.tm.panes[p].activity.append(self.fx.clock.ms // 1000)
        _, rec = self.run1(self.NAMES[0])
        self.assertEqual((self.ot.answers["%50"], self.keys()[-1]), (["copy"], "Enter"))
        self.assertIn("dokončete to v aplikaci", rec["message"])

    def test_the_second_dialog_alone_is_for_the_app(self):
        self.ot.at["%50"] = [2, 1]
        why = self.refused()
        self.assertNotIsInstance(why, JAP.NotTrust)
        self.assertIn("dokončete to v aplikaci", why)
        rc, _, err = self.run_cli("propose", self.NAMES[0])
        self.assertEqual((rc, "dokončete to v aplikaci" in err), (2, True), err)

    def test_a_no_never_becomes_a_copy(self):
        for argv in ((self.NAMES[0], "--deny"), (self.NAMES[0], "--option", "1"), ("--owner-all", "--deny")):
            rc, _, err = self.run_cli("propose", *argv)
            self.assertEqual((rc, "jen potvrdit" in err), (2, True), argv)
        self.assertEqual(self.ops().all(), [])

    def test_what_did_not_fit_is_told_again_after_the_yes(self):
        w = JA.AlertWorker(self.env, None, mail=self.m, presence=lambda: None)
        w._sources(self.fx.clock.ms, {}, [], {})
        self.waiting(7)
        for word, want in (("ne", []), ("ano", self.NAMES[5:])):
            for n in self.NAMES:
                w.s["blocks"][n] = {"kind": "waiting", "sig": JA.OWNER_SIG, "since": T0, "told": True}
                w.s["answered"][f"waiting|{n}"] = {"since": T0, "sig": JA.OWNER_SIG, "at": T0}
            self.fx.clock.advance(1)
            self.prompt()
            if word == "ano":
                self.run1()
            else:
                self.assertEqual(self.run_cli("propose", "--owner-all")[0], 0)
                self.lukas_says("ne")
            self.fx.clock.advance(1)
            w._sources(self.fx.clock.ms, {}, [], {})
            self.assertEqual([n for n in self.NAMES if not w.s["blocks"][n]["told"]], want, word)
            self.assertEqual([n for n in self.NAMES if f"waiting|{n}" not in w.s["answered"]], want, word)

    def test_c3_the_sentence_is_whole_and_only_the_named_are_approved(self):
        items = list(range(9))
        self.assertEqual(JAP.fitting(items, lambda x: "s" * 100 * len(x)), [0, 1, 2, 3])
        self.assertEqual(JAP.fitting(items, lambda x: "s" * 401), [])
        self.waiting(5)
        with mock.patch.object(JA, "TEXT_MAX", 260):
            rc, out, err = self.run_cli("propose", "--owner-all")
        rec = self.ops().all()[0]
        named = re.findall(r"pr\d", rec["title"])
        self.assertLessEqual(len(rec["title"]), 260)
        self.assertEqual([J.short_name(i["name"]) for i in rec["args"]["items"]], named)
        self.assertEqual(len(rec["args"]["rest"]) + len(named), 5)

    def test_it_stands_with_its_dialog(self):
        self.run_cli("propose", self.NAMES[0])
        args = self.ops().all()[0]["args"]
        self.assertIs(JAP.stands(self.m, args), True)
        self.ot.at["%50"][1] = 2
        self.assertIs(JAP.stands(self.m, args), True)
        self.tm.fail.add("list-panes")
        self.assertIsNone(JAP.stands(self.m, args))
        self.tm.fail.clear()
        self.ot.at["%50"] = [3, 0]
        self.assertIs(JAP.stands(self.m, args), False)

    def test_show(self):
        rc, out, err = self.run_cli("show", self.NAMES[0])
        self.assertEqual(rc, 0, err)
        self.assertIn(J.OWNER_CZ, out)


class RegistryTest(TM.Base):
    def state(self, raw, waiting="dialog open"):
        self.fx.registry(TM.TARGET, 200, "%2", status="waiting", waiting_for=waiting)
        self.fx.screens["%2"] = raw
        return J.snapshot(self.env, ancestor_self=False)["sessions"][TM.TARGET]

    def test_the_registry_says_dialog_open_and_the_screen_which(self):
        self.assertEqual(self.state(dialog1())["waitingFor"], J.OWNER_CZ)
        self.assertEqual(self.state(dialog1())["attention"]["text"], J.OWNER_CZ)
        self.assertEqual(self.state(dialog2())["waitingFor"], J.OWNER2_CZ)
        self.assertEqual(self.state(TM.screen(selector=True))["waitingFor"], "dialog open")
        self.assertEqual(self.state(dialog1(), "permission prompt")["waitingFor"], "permission prompt")

    def test_without_a_record_too(self):
        self.assertEqual(J.screen_state(self.fx.env(capture_pane=lambda p: dialog1()), "%2", {}, T0), "owner")


class CutBase(TA.Base):
    """The server started an hour ago; TARGET came back half a minute later and stands idle."""

    def setUp(self):
        super().setUp()
        self.boot = T0 - H
        self.tm.start = self.boot
        self.m.tmux = self.tm
        open(self.fx.events, "w").close()
        self.born = {200: self.boot + 30000}
        p = mock.patch.object(J, "_proc_start_ms", lambda env, pid: self.born.get(pid))
        p.start()
        self.addCleanup(p.stop)
        self.ev("work", -60)
        self.ev("start", 31)
        self.talk()

    def ev(self, ev, s, name=TM.TARGET):
        self.fx.append_events(ev_line(ev, name, self.boot + s * 1000, 200))

    def ts(self, s):
        import datetime
        return datetime.datetime.fromtimestamp((self.boot + s * 1000) / 1000, datetime.timezone.utc).isoformat()

    def talk(self, *entries):
        self.entries = entries or (user("Uprav čtečku.", self.ts(-90)),)
        self.fx.transcript("/home/u/proj", "000000c8-0000-4000-8000-000000000000", self.entries)

    def said(self, s, stop="tool_use", model="m", **kw):
        d = assistant("x", self.ts(s), **kw)
        d["message"].update(stop_reason=stop, model=model)
        return d

    def cut(self, now=None, boot=None):
        now = now or self.fx.clock.ms
        ss = J.snapshot(self.env, ancestor_self=False)["sessions"]
        items, asked = JAP.cut_sessions(self.env, self.m, ss, now, None, boot or self.boot)
        return [i["name"] for i in items], asked


class CutTest(CutBase):
    YES, NO = ([TM.TARGET], []), ([], [])

    def test_interrupted_in_the_middle_of_a_turn(self):
        self.assertEqual(self.cut(), self.YES)
        self.ev("askdone", -50)
        self.ev("end", -1)  # an orderly shutdown
        self.assertEqual(self.cut(), self.YES)

    def test_the_events_decide_too(self):
        self.ev("stop", -10)
        self.assertEqual(self.cut(), self.NO)

    def test_the_archive_holds_what_the_live_file_lost(self):
        with open(self.fx.events) as f:
            lines = f.read().splitlines()
        J.archive_events(self.env, [(J.parse_event(l).ms, l) for l in lines], T0)
        open(self.fx.events, "w").close()
        self.assertEqual(self.cut(), self.YES)

    def test_the_transcript_decides_too(self):
        u = user("Uprav čtečku.", self.ts(-90))
        for last, want in ((self.said(-70), self.YES), (self.said(-70, "end_turn"), self.NO),
                           (user("[Request interrupted by user]", self.ts(-70)), self.NO),
                           (self.said(-70, None, isApiErrorMessage=True), self.NO),
                           (self.said(-70, "end_turn", isSidechain=True), self.YES)):
            self.talk(u, last)
            self.assertEqual(self.cut(), want, last)
        self.talk(u, self.said(-70, "end_turn"), user("Caveat", self.ts(-60), isMeta=True))
        self.assertEqual(self.cut(), self.NO)

    def test_claudes_own_pair_after_a_resume_is_no_going_on(self):
        u = user("Uprav čtečku.", self.ts(-90))
        self.talk(u, user("Continue.", self.ts(40)), self.said(41, "stop_sequence", "<synthetic>"))
        self.assertEqual(self.cut(), self.YES)
        self.talk(u, self.said(41, "end_turn"))
        self.assertEqual(self.cut(), self.NO)

    def test_a_sign_of_work_since(self):
        self.ev("work", 300)
        self.assertEqual(self.cut(), self.NO)

    def test_c2_one_that_waited_for_him_is_only_named(self):
        self.ev("perm", -20)
        self.assertEqual(self.cut(), ([], [TM.TARGET]))
        self.assertEqual(JAP.cut_text([], [TM.TARGET]), f"Před restartem serveru čekala na vaši odpověď: {J.short_name(TM.TARGET)}.")
        self.assertIn("není souhlas s ničím, na co ses ptal", JAP.CUT_TEXT)

    def test_c2_nor_one_that_stood_on_a_question(self):
        self.talk(user("Uprav čtečku.", self.ts(-90)), self.said(-20))
        self.ev("ask", -20)
        self.assertEqual(self.cut(), ([], [TM.TARGET]))

    def test_who_is_never_told_to_go_on(self):
        real = J.snapshot(self.env, ancestor_self=False)["sessions"]

        def cut(**kw):
            ss = {TM.TARGET: dict(real[TM.TARGET], **kw)}
            return tuple([i["name"] for i in x] if x and isinstance(x[0], dict) else x for x in JAP.cut_sessions(
                self.env, self.m, ss, self.fx.clock.ms, None, self.boot))
        for ev in ("work", "perm"):  # neither told nor named
            if ev == "perm":
                self.ev("perm", -20)
            self.assertNotEqual(cut(), self.NO)
            for kw in ({"state": "busy"}, {"limit": {"ms": 1}}, {"waitingFor": "dialog open"}, {"self": True}):
                self.assertEqual(cut(**kw), self.NO, (ev, kw))
            with mock.patch.object(self.m, "check_high_impact", lambda *a: "PROD"):
                self.assertEqual(cut(), self.NO, ev)

    def test_the_process_the_picture_shows(self):
        t = self.m.probe(TM.TARGET, None, self.fx.clock.ms)
        t.pid = 999
        with mock.patch.object(self.m, "probe", lambda *a: t):
            self.assertEqual(self.cut(), self.NO)

    def test_an_event_of_the_day_before_says_nothing(self):
        open(self.fx.events, "w").close()
        self.ev("work", -25 * 3600)
        self.assertEqual(self.cut(), self.NO)

    def test_the_windows(self):
        self.born[200] = self.boot - 60000  # older than the restart
        self.assertEqual(self.cut(), self.NO)
        self.born[200] = self.boot + H // 2
        self.assertEqual(self.cut(), self.NO)
        self.born[200] = self.boot + 30000
        self.assertEqual(self.cut(now=self.boot + 25 * H), self.NO)

    def test_never_with_a_draft_nor_outside_the_list(self):
        self.tp.box = "rozepsané"
        self.assertEqual(self.cut(), self.NO)
        self.tp.box = ""
        self.allow()
        self.assertEqual(self.cut(), self.NO)


class CutFlowTest(CutBase):
    def propose(self):
        rc, out, err = self.run_cli("propose", "--cut-all")
        return out if rc == 0 else err

    def queued(self):
        self.propose()
        rec = self.approve_and_run()[0]
        return rec, next((r for r in self.m.all() if r.get("auto") == "cut"), None)

    def test_one_yes_queues_the_fixed_text_once_per_restart(self):
        self.assertIn(f"Restart přerušil uprostřed práce: {J.short_name(TM.TARGET)}. Poslat jí pokyn, ať pokračuje?", self.propose())
        rec, mail = self.approve_and_run()[0], self.m.all()[0]
        self.assertEqual((rec["state"], mail["state"], mail["to"]), ("done", "queued", TM.TARGET))
        self.assertEqual(self.m.text_of(mail["id"]), JAP.CUT_TEXT)
        self.assertEqual(mail["expires"], mail["notBefore"] + 2 * H)
        self.assertIn("nestojí", self.propose())
        # and again under the lock of the mail, for two runs at once
        with mock.patch.object(JAP, "cut_sessions", lambda *a: (rec["args"]["items"], [])):
            ok, msg = JAP.queue_cut(self.m, rec["args"], "prompt")
        self.assertFalse(ok)
        self.assertIn("už dostala", msg)

    def test_a_new_restart_is_a_new_case(self):
        self.queued()
        self.tm.start = self.boot = T0 - H // 2
        self.born[200] = self.boot + 30000
        for r in self.m.all():
            self.m.cancel(r["id"])
        self.ev("work", -60)
        self.assertEqual(self.cut()[0], [TM.TARGET])

    def test_a_restart_between_the_sentence_and_the_yes(self):
        self.propose()
        self.tm.start = T0 - 60000
        rec = self.approve_and_run()[0]
        self.assertEqual((rec["state"], self.m.all()), ("failed", []))

    def test_the_queue_lets_go_when_it_went_on(self):
        _, mail = self.queued()
        self.assertFalse(self.m._gone(mail))
        self.ev("work", 3000)
        self.assertEqual(self.m.deliver(mail, None), "cancelled")
        self.assertEqual([e["reason"] for e in self.m.ledger() if e["ev"] == "cut-gone"], ["went-on"])
        self.assertFalse([c for c in self.tm.calls if c[0] == "paste-buffer"])

    def test_the_transcript_says_it_when_the_events_were_rotated_away(self):
        _, mail = self.queued()
        self.assertIsNone(JAP.cut_gone(self.m, mail))
        self.talk(*self.entries, self.said(300, "end_turn"))
        self.assertEqual(JAP.cut_gone(self.m, mail), "went-on")

    def test_nor_after_another_restart_or_in_another_claude(self):
        _, mail = self.queued()
        self.tm.start += 1000
        self.assertEqual(JAP.cut_gone(self.m, mail), "restart")
        self.tm.start = None
        self.assertIsNone(JAP.cut_gone(self.m, mail))
        self.assertEqual(JAP.cut_gone(self.m, dict(mail, cutPid=1)), "went-on")

    def recovered(self, now):
        """The state of the record whose line lies in the box without its Enter, after jarvis-d looked at it at `now`."""
        mail = next(r for r in self.m.all() if r.get("auto") == "cut")
        with self.m.lock():
            r = self.m.get(mail["id"])
            r["pasteAt"] = T0 + 9 * H  # no `work` counts as ours
            self.m.transition(r, "uncertain")
        none = {k: lambda *a: None for k in ("ready_for_enter", "check_events", "check_registry")}
        with mock.patch.multiple(self.m, **none):
            self.m.recover({}, None, now)
        self.assertNotIn("Enter", self.keys())
        return self.m.get(mail["id"])

    def test_recover_sends_no_enter_after_another_restart(self):
        self.queued()
        self.tm.start += 1000
        r = self.recovered(T0 + 5 * 60000)
        self.assertEqual((r["state"], r["inBox"]), ("cancelled", True))

    def test_nor_after_its_two_hours(self):
        self.queued()
        self.assertEqual(self.recovered(T0 + 2 * H + 600000)["state"], "expired")

    def test_a_minute_between_two(self):
        self.allow(TM.TARGET, TM.OTHER)
        both = [{"name": TM.TARGET, "pid": 200}, {"name": TM.OTHER, "pid": 300}]
        with mock.patch.object(JAP, "cut_sessions", lambda *a: (both, [])):
            ok, msg = JAP.queue_cut(self.m, {"cut": True, "boot": self.boot, "items": both}, "prompt")
        self.assertTrue(ok, msg)
        self.assertEqual(sorted(r["notBefore"] - T0 for r in self.m.all()), [0, 60000])

    def test_it_stands_by_cheap_facts(self):
        a = {"cut": True, "boot": self.boot, "items": [{"name": TM.TARGET, "pid": 200}]}
        s = {TM.TARGET: {"state": "idle", "pid": 200, "lastEvent": {"ev": "start", "ms": self.boot + 31000}}}
        self.assertIs(JAP.stands(self.m, a, s), True)
        self.assertIs(JAP.stands(self.m, a, {TM.TARGET: dict(s[TM.TARGET], state="busy")}), False)
        self.assertIs(JAP.stands(self.m, a, {TM.TARGET: dict(s[TM.TARGET], lastEvent={"ev": "stop", "ms": T0})}), False)
        self.assertIs(JAP.stands(self.m, dict(a, boot=1), s), False)
        self.assertIsNone(JAP.stands(self.m, a, {}))


class AlertCrashTest(CutBase):
    def worker(self, state=None):
        open(os.path.join(self.fx.state, JA.WAKE_OFF), "w").close()
        return JA.AlertWorker(self.env, state, mail=self.m, presence=lambda: None)

    def tick(self, w, sessions):
        w.tick([], sessions, J.fold_events_file(self.env), self.fx.clock.ms, TM.JARVIS, lambda: 60.0)
        try:
            with open(self.env.alerts_path) as f:
                return [a["text"] for a in map(JA.parse_alert, f) if a and "id" in a]
        except FileNotFoundError:
            return []

    def test_the_restart_is_told_once_even_over_a_new_jarvis_d(self):
        ss = J.snapshot(self.env, ancestor_self=False)["sessions"]
        w = self.worker()
        want = [f"Restart serveru přerušil 1 session uprostřed práce a od té doby stojí: {J.short_name(TM.TARGET)}."]
        self.assertEqual(self.tick(w, ss), want)
        self.fx.clock.advance(120)
        self.assertEqual(self.tick(self.worker(json.loads(json.dumps(w.state))), ss), want)

    def test_an_error_or_no_picture_does_not_lose_the_note(self):
        ss = J.snapshot(self.env, ancestor_self=False)["sessions"]
        w = self.worker()
        with mock.patch.object(JAP, "cut_sessions", side_effect=OSError):
            self.assertEqual(self.tick(w, ss), [])
        self.fx.clock.advance(61)
        self.assertEqual(self.tick(w, {}), [])
        self.fx.clock.advance(61)
        self.assertEqual(len(self.tick(w, ss)), 1)

    def test_the_interrupted_that_did_not_fit_are_a_new_item(self):
        w = self.worker()
        args = {"cut": True, "boot": self.boot, "rest": [TM.TARGET]}
        ss = {TM.TARGET: {"state": "idle", "pid": 200}}
        # told once, so what only stands in the way of a paste right now (typing, copy-mode) loses nothing
        with mock.patch.object(self.m, "probe", return_value="client-active"):
            w._put_rest(args, T0, ss)
        it, = w.s["items"]
        self.assertEqual((it["sub"], it["at"]), ("cut", T0))
        self.assertIn(f"stojí: {J.short_name(TM.TARGET)}.", it["text"])
        w.s["items"] = []
        w._put_rest(dict(args, boot=1), T0, ss)
        w._put_rest(dict(args, rest=[]), T0, ss)
        w._put_rest(args, T0, {TM.TARGET: {"state": "busy", "pid": 200}})
        w._put_rest(args, self.boot + JAP.CUT_FRESH_MS, ss)
        self.ev("stop", 600)  # it went on by itself and finished
        w._put_rest(args, T0, ss)
        self.assertEqual(w.s["items"], [])

    def test_not_before_the_sessions_are_back(self):
        self.tm.start = T0 - 60000
        w = self.worker()
        self.tick(w, {})
        self.assertEqual(w.s["cutBoot"], 0)

    def owner(self, text):
        since = T0 - 9 * H
        return {TM.OTHER: {"name": TM.OTHER, "state": "waiting", "waitingFor": text, "stateSince": since,
                           "attention": {"kind": "waiting", "text": text, "since": since}}}

    def test_c1_a_dialog_told_as_unknown_is_told_once_more_when_known(self):
        self.tm.start = None
        w = self.worker()
        key = f"waiting|{TM.OTHER}"
        self.tick(w, self.owner("dialog open"))
        self.assertTrue(w.s["blocks"][TM.OTHER]["told"])
        w.s["answered"][key] = {"since": T0 - 9 * H, "sig": "waiting|dialog open", "at": T0}
        with mock.patch.object(w, "_emit"):
            self.tick(w, self.owner(J.OWNER_CZ))
        self.assertFalse(w.s["blocks"][TM.OTHER]["told"])
        self.assertNotIn(key, w.s["answered"])
        self.assertEqual(len(self.tick(w, self.owner(J.OWNER_CZ))), 1)
        for text in ("dialog open", J.OWNER_CZ):
            self.fx.clock.advance(1200)
            self.assertEqual(len(self.tick(w, self.owner(text))), 1)
        # the block went through another signal of the same dialog (same_dialog keeps `owner`, not the sig)
        w.s["blocks"][TM.OTHER]["sig"] = "waiting|dialog open"
        self.fx.clock.advance(1200)
        self.assertEqual(len(self.tick(w, self.owner(J.OWNER_CZ))), 1)

    def test_an_owner_dialog_is_never_too_old(self):
        self.tm.start = None
        self.assertEqual(len(self.tick(self.worker(), self.owner(J.OWNER_CZ))), 1)


    def test_it_waits_behind_another_wake_and_outlives_the_ten_minutes_of_an_incident(self):
        """Told by a template meanwhile, its offer would be lost."""
        w = self.worker()
        os.unlink(os.path.join(self.fx.state, JA.WAKE_OFF))
        it = {"src": "incident", "sub": "cut", "kind": "incident", "at": self.fx.clock.ms, "name": None, "text": "Restart."}
        w.s["items"] = [it]
        w.s["wb"] = {"id": "w-20261106T212000-aaaa0000", "phase": "pasted", "at": self.fx.clock.ms, "entries": []}
        with mock.patch.object(w, "_template") as tpl, mock.patch.object(w, "_new_batch") as wake:
            self.fx.clock.advance(1800)
            w._emit(self.fx.clock.ms, "normal", {}, {}, [], wake_on=True)
            self.assertEqual((w.s["items"], tpl.called), ([it], False))
            w.s["wb"] = None
            w._emit(self.fx.clock.ms, "normal", {}, {}, [], wake_on=True)
            self.assertEqual([e["sub"] for e in wake.call_args[0][1]], ["cut"])

    def test_the_dialog_he_is_just_asked_about_is_not_told(self):
        w = self.worker()
        w.s["blocks"][TM.OTHER] = {"kind": "waiting", "sig": JA.OWNER_SIG, "since": T0}
        hot = {TM.OTHER: {"args": {"owner": True}}}
        self.assertTrue(w._asked_now(hot, TM.OTHER))
        w.s["blocks"][TM.OTHER]["sig"] = "waiting|dialog open"
        self.assertFalse(w._asked_now(hot, TM.OTHER))


class OfferTest(TM.Base):
    OWNER = {"src": "block", "sub": "waiting", "name": TM.OTHER, "data": J.OWNER_CZ}
    CUT = {"src": "incident", "sub": "cut", "name": None, "text": "Restart."}

    def test_the_order(self):
        def of(*e):
            return cr_digest.wake_offers(self.m, list(e), [None] * len(e), [])
        self.assertEqual(of(self.CUT, self.OWNER), ("owner", [1], [0]))
        self.assertEqual(of(self.CUT), ("cut", [0], []))
        self.assertEqual(of(dict(self.CUT, sub="cut-asked")), (None, [], []))
        self.assertEqual(of(dict(self.OWNER, name="claude-server-PROD-x")), (None, [], []))

    def test_the_wake_names_the_command(self):
        wid = M.now_id("w", T0)
        os.makedirs(self.env.path("wakes"), exist_ok=True)
        for e, cmd in ((self.OWNER, "--owner-all"), (self.CUT, "--cut-all")):
            J.atomic_write(os.path.join(self.env.path("wakes"), wid + ".json"), json.dumps({"id": wid, "at": T0, "entries": [e]}))
            out = cr_digest.cmd_wake(self.env, mock.Mock(which=wid, json=False, max_chars=0), T0)
            self.assertIn("cr-approve propose " + cmd, out)


class MutationTest(unittest.TestCase):
    """(module, class or function, code, mutant, the test)."""
    O, C = "OwnerTest.test_", "CutTest.test_"
    WHO = C + "who_is_never_told_to_go_on"
    MUTANTS = {
        "one-account": (cr_approve, "owner_proposal", "if o.slot == found[0].slot]", "]", O + "two_accounts_never_share_a_sentence"),
        "ask": (JAP, "cut_sessions", 'if b.ev in ("ask", "perm")', 'if b.ev in ("perm",)', C + "c2_nor_one_that_stood_on_a_question"),
        "focus": (JAP, "_copy_one", 'if ow.scr["focus"] != "copy" or', "if", O + "no_enter_when_the_menu_ends_elsewhere"),
        "pane2": (JAP, "_copy_one", "or not _same_pane(mail, item) or", "or", O + "the_second_dialog_of_another_claude_gets_no_key"),
        "hands2": (JAP, "_copy_one", "not _same_pane(mail, item) or mail.check_hands(ow.target, mail.env.now_ms())",
                   "not _same_pane(mail, item)", O + "nor_when_he_types_there"),
        "idle": (JAP, "cut_sessions", 's.get("state") != "idle" or s.get("limit")', 's.get("limit")', WHO),
        "limit": (JAP, "cut_sessions", 'or s.get("limit") or', "or", WHO),
        "waiting": (JAP, "cut_sessions", 'or s.get("waitingFor") or', "or", WHO),
        "impact": (JAP, "cut_sessions", "or mail.check_high_impact(name) \\\n                or not", "or not", WHO),
        "self": (JAP, "cut_sessions", 'or s.get("self") or not b or', "or not b or", WHO),
        "meta": (JAP, "_turn_open", ' or d.get("isMeta")', "", C + "the_transcript_decides_too"),
        "born": (JAP, "cut_sessions", "not -2000 <= born - boot <= CUT_BORN_MS", "not born - boot <= CUT_BORN_MS", C + "the_windows"),
        "event-age": (JAP, "_events_around", "elif e.ms >= boot - CUT_FRESH_MS and", "elif", C + "an_event_of_the_day_before_says_nothing"),
        "pid": (JAP, "cut_sessions", ' and t.pid == s.get("pid")', "", C + "the_process_the_picture_shows"),
        "stage": (JAP, "read_owner", 'if scr and scr["stage"] == 2:', "if False:", O + "the_second_dialog_alone_is_for_the_app"),
        "once": (JA, "AlertWorker", '\n                    and not b.get("owner"):', "\n                    and True:",
                 "AlertCrashTest.test_c1_a_dialog_told_as_unknown_is_told_once_more_when_known"),
    }

    def test_every_rule_fails_its_test_without_it(self):
        TM.run_mutants(self, sys.modules[__name__], self.MUTANTS)


if __name__ == "__main__":
    unittest.main()
