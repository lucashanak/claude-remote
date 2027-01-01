"""F9 C: what Jarvis clears up after a crash: the dialog of another account (the turns a restart interrupted go on by
jarvisrestart, test_jarvisrestart).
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
import jarviswatch
import test_jarvisapprove as TA
import test_jarvismail as TM
from jarvis_fixtures import T0, guarded_key

NBSP = "\u00a0"
EM = "eva@priklad.test"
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
        self.assertEqual(self.look(dialog1(2, label="jina@priklad.test (X)") + dialog1(0)), (1, "exit", LABEL))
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
        self.login("old-petr", "petr@priklad.test", "u-petr")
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
        self.login("petruv", "petr@priklad.test", "u-petr2")
        self.on(1, "petruv")
        self.fx.write_manifest([{"tmuxSessionName": x, "accountSlug": "petruv" if i == 1 else "acc-klub"}
                                for i, x in enumerate(self.NAMES)])
        base = self.ot.screen
        self.ot.screen = lambda p: dialog1(self.ot.at[p][1], "petr@priklad.test (Spolek)") if p == "%51" and self.ot.at[p][0] == 1 \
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


class AlertCrashTest(TA.Base):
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

    def owner(self, text):
        since = T0 - 9 * H
        return {TM.OTHER: {"name": TM.OTHER, "state": "waiting", "waitingFor": text, "stateSince": since,
                           "attention": {"kind": "waiting", "text": text, "since": since}}}

    def test_c1_a_dialog_told_as_unknown_is_told_once_more_when_known(self):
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
        self.assertEqual(len(self.tick(self.worker(), self.owner(J.OWNER_CZ))), 1)


    def test_the_dialog_he_is_just_asked_about_is_not_told(self):
        w = self.worker()
        w.s["blocks"][TM.OTHER] = {"kind": "waiting", "sig": JA.OWNER_SIG, "since": T0}
        hot = {TM.OTHER: {"args": {"owner": True}}}
        self.assertTrue(w._asked_now(hot, TM.OTHER))
        w.s["blocks"][TM.OTHER]["sig"] = "waiting|dialog open"
        self.assertFalse(w._asked_now(hot, TM.OTHER))


    def test_state_of_the_removed_word_to_go_on_still_loads(self):
        """An earlier build of F9 C asked for a yes before interrupted sessions went on; what it left behind is harmless."""
        item = {"src": "incident", "sub": "cut", "kind": "incident", "at": self.fx.clock.ms, "name": None, "text": "Restart."}
        w = self.worker({"cutBoot": T0, "items": [item], "later": [dict(item, orig=item)]})
        self.assertNotIn("cutBoot", w.state)
        self.assertEqual(self.tick(w, {}), ["Restart."])
        args = {"cut": True, "boot": T0, "items": [{"name": TM.TARGET, "pid": 200}], "rest": [TM.OTHER]}
        w._put_rest(args)
        self.assertEqual(w.s["items"], [])
        os.unlink(self.env.alerts_path)  # a line after the sentence would put his "ano" off
        now = self.fx.clock.ms
        p = self.ops().propose("approve", TM.TARGET, "Poslat jí pokyn, ať pokračuje?", "", args, None, now, targets=[TM.TARGET])
        self.prompt()
        done, = self.approve_and_run()
        self.assertEqual((done["id"], done["state"]), (p["id"], "failed"))
        self.assertEqual(self.keys(), [])
        rec = {"v": 1, "id": M.now_id("m", now), "to": TM.TARGET, "state": "queued", "auto": "cut", "boot": T0, "cutPid": 200,
               "created": now, "expires": now + H}
        self.m.put(rec)
        self.m.log("cut", id=rec["id"], to=TM.TARGET, boot=T0)
        self.assertFalse(self.m._gone(rec))
        self.assertTrue(M.digest_items(self.env, 0, now) is not None)
        self.assertTrue(jarviswatch.audit(self.env, 0) is not None)


class OfferTest(TM.Base):
    OWNER = {"src": "block", "sub": "waiting", "name": TM.OTHER, "data": J.OWNER_CZ}

    def test_the_order(self):
        def of(*e):
            return cr_digest.wake_offers(self.m, list(e), [None] * len(e), [])
        self.assertEqual(of(self.OWNER), ("owner", [0], []))
        self.assertEqual(of(dict(self.OWNER, name="claude-server-PROD-x")), (None, [], []))

    def test_the_wake_names_the_command(self):
        wid = M.now_id("w", T0)
        os.makedirs(self.env.path("wakes"), exist_ok=True)
        J.atomic_write(os.path.join(self.env.path("wakes"), wid + ".json"),
                       json.dumps({"id": wid, "at": T0, "entries": [self.OWNER]}))
        out = cr_digest.cmd_wake(self.env, mock.Mock(which=wid, json=False, max_chars=0), T0)
        self.assertIn("cr-approve propose --owner-all", out)


class MutationTest(unittest.TestCase):
    """(module, class or function, code, mutant, the test)."""
    O = "OwnerTest.test_"
    MUTANTS = {
        "one-account": (cr_approve, "owner_proposal", "if o.slot == found[0].slot]", "]", O + "two_accounts_never_share_a_sentence"),
        "focus": (JAP, "_copy_one", 'if ow.scr["focus"] != "copy" or', "if", O + "no_enter_when_the_menu_ends_elsewhere"),
        "pane2": (JAP, "_copy_one", "or not _same_pane(mail, item) or", "or", O + "the_second_dialog_of_another_claude_gets_no_key"),
        "hands2": (JAP, "_copy_one", "not _same_pane(mail, item) or mail.check_hands(ow.target, mail.env.now_ms())",
                   "not _same_pane(mail, item)", O + "nor_when_he_types_there"),
        "stage": (JAP, "read_owner", 'if scr and scr["stage"] == 2:', "if False:", O + "the_second_dialog_alone_is_for_the_app"),
        "once": (JA, "AlertWorker", '\n                    and not b.get("owner"):', "\n                    and True:",
                 "AlertCrashTest.test_c1_a_dialog_told_as_unknown_is_told_once_more_when_known"),
    }

    def test_every_rule_fails_its_test_without_it(self):
        TM.run_mutants(self, sys.modules[__name__], self.MUTANTS)


if __name__ == "__main__":
    unittest.main()
