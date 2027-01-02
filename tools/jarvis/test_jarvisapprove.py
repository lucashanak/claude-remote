"""Jarvis F5e: approvals through Jarvis. Reading a session's dialog (fixtures captured from live sessions on
2026-11-11, words neutralised, layout and ANSI kept: `fixtures/perm-bash.ansi`, `fixtures/ask-single.ansi`; the
Edit permission, several questions and multiSelect are drawn the same way from Claude 2.1.322's own strings), the
fingerprint, the proposal, Lukáš's yes and the exact keys.

The fake box of jarvis_fixtures and the in-memory tmux of test_jarvismail, with a dialog drawn by DialogTmux: Down / Up
move its pointer, Enter answers the focused option, Escape denies. Nothing here calls a real tmux.
"""
import io
import json
import os
import re
import sys
import tempfile
import time
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import cr_approve  # noqa: E402
import cr_digest  # noqa: E402
import jarvisalert as JA  # noqa: E402
import jarvisapprove as JAP  # noqa: E402
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402
import jarvisops as JO  # noqa: E402
import test_jarvismail as TM  # noqa: E402
from jarvis_fixtures import T0, assistant, ev_line, guarded_key, queued, user  # noqa: E402

JARVIS, TARGET, OTHER = TM.JARVIS, TM.TARGET, TM.OTHER
MIN = 60 * 1000
FIX = os.path.join(HERE, "fixtures")
RULE = "─" * 80


def fixture(name):
    with open(os.path.join(FIX, name), encoding="utf-8") as f:
        return f.read()


def perm_edit(pointer=1):
    opts = ["Yes", "Yes, allow all edits during this session (shift+tab)", "No"]
    return "\n".join(["● Upravím soubor.", RULE, " Edit file", " src/app.py", "╌" * 80, " │ 12 -    x = 1",
                      " │ 12 +    x = 2", "╌" * 80, " Do you want to make this edit to app.py?"]
                     + [f" {'❯' if i == pointer else ' '} {i}. {o}" for i, o in enumerate(opts, 1)]
                     + [" Esc to cancel · Tab to amend"])


def ask_tabs():
    return "\n".join([RULE, "←  ☐ Databáze  ☐ Fronta  ✔ Submit  →", "", "Kterou databázi?",
                      "❯ 1. Postgres (Recommended)", "  2. SQLite", "  3. Type something.", RULE,
                      "  4. Chat about this", "Enter to select · Tab/Arrow keys to navigate · Esc to cancel"])


def ask_multi():
    return "\n".join([RULE, " ☐ Funkce", "", "Které funkce zapnout?", "❯ 1. [ ] Export", "  2. [ ] Import",
                      "  3. [ ] Type something", "", "  4. Submit", "Enter to select · ↑/↓ to navigate · Esc to cancel"])


# Claude 2.1.357 and 2.1.358 (drawn by the real one over a made-up API, the words are invented): a small "esc", the head
# `Ask · …`, a `│` only before a text of several rows, the name of the session BELOW the footer
NAME_357 = " dlouhý název session přes celou šířku okna, který se do linky nevejde cel… ─"


def perm_357(body, pointer=1, note=(), options=("Yes", "Yes, and don't ask again for touch commands", "No")):
    return "\n".join(["● Zkusím to.", "", RULE, " Bash command", " Zkušební příkaz", "", "╌" * 80, *body, "╌" * 80, "", *note,
                      " Do you want to proceed?"]
                     + [f" {'❯' if i == pointer else ' '} {i}. {o}" for i, o in enumerate(options, 1)]
                     + ["", " tab to amend · esc to cancel", NAME_357])


def ask_357(pointer=1, head="Ask · Databáze", box="", foot="↑/↓ to navigate · enter to select · esc to cancel"):
    rows = [RULE, "  " + head, "", "  Kterou databázi použít?"]
    for i, (o, d) in enumerate((("Postgres (Recommended)", "Už běží."), ("SQLite", "Jeden soubor.")), 1):
        rows += [f"  {'❯' if i == pointer else ' '} {i}. {box}{o}", "       " + d]
    return "\n".join(rows + [f"  {'❯' if pointer == 3 else ' '} 3. {box}Type something else", "", "  " + foot, NAME_357])


def pane(raw, height=45):
    """The capture of a whole pane: a fixture holds only the rows with something on them."""
    return raw + "\n" * (height - raw.count("\n"))


class DialogTmux:
    """TM.FakeTmux with one dialog drawn in a pane: `screen(pointer)` draws it, Down/Up move the pointer, Enter answers
    the focused option (the dialog goes, a `work` event follows), Escape denies (the dialog goes)."""

    def __init__(self, base, fx, pane, name, pid, screen, n_options):
        self.base, self.fx, self.pane, self.name, self.pid = base, fx, pane, name, pid
        self.screen, self.n, self.pointer = screen, n_options, 1
        self.open = True
        self.answered = None
        self.calls = base.calls

    def __getattr__(self, k):
        return getattr(self.base, k)

    def __call__(self, args):
        if args[0] == "capture-pane" and args[args.index("-t") + 1] == self.pane and self.open:
            self.base.calls.append(list(args))
            return 0, pane(self.screen(self.pointer))
        if args[0] == "if-shell" and args[args.index("-t") + 1] == self.pane:
            key = guarded_key(args, pane(self.screen(self.pointer))) if self.open else None
            if key:
                self(["send-keys", "-t", self.pane, key])
            return 0, "sent\n" if key else ""
        if args[0] == "send-keys" and args[args.index("-t") + 1] == self.pane and self.open:
            self.base.calls.append(list(args))
            k = args[-1]
            if k == "Down":
                self.pointer = min(self.n, self.pointer + 1)
            elif k == "Up":
                self.pointer = max(1, self.pointer - 1)
            elif k == "Enter":
                self.open, self.answered = False, self.pointer
                self.fx.append_events(ev_line("work", self.name, self.fx.clock.ms, self.pid))
            elif k == "Escape":
                self.open, self.answered = False, "deny"
            return 0, ""
        return self.base(args)


def redraw(raw, pointer):
    """The same screen with the pointer ❯ on another option (as Claude redraws it)."""
    out = []
    for l in raw.split("\n"):
        m = re.match(r"^((?:[ ❯]|\x1b\[[0-9;]*m)*)(\d+)\.", l)
        if m:
            pre = list(m.group(1).replace("❯", " "))
            if int(m.group(2)) == pointer:
                pre[[i for i, c in enumerate(pre) if c == " "][-2]] = "❯"  # the numbers stay in their column
            l = "".join(pre) + l[m.end(1):]
        out.append(l)
    return "\n".join(out)


class Base(TM.Base):
    def setUp(self):
        super().setUp()
        self.m.ops_spawn = lambda xid: None  # the runner is run by the test itself (no subprocess)
        self.ms = self.fx.clock.ms - 30000
        # the app's live screen (ReplyServerCommandTest.PERM_SCREEN): a short command (a long one goes to the app)
        self.dialog("perm", lambda p: redraw(fixture("perm-always.txt"), p), 4, "Bash: ls /tmp/x")

    def dialog(self, ev, screen, n, extra=""):
        self.fx.append_events(ev_line(ev, TARGET, self.ms, 200, extra))
        self.dt = DialogTmux(self.tm, self.fx, "%2", TARGET, 200, screen, n)
        self.m.tmux = self.dt

    def second_dialog(self):
        """OTHER asks for a permission too (the same command)."""
        self.fx.append_events(ev_line("perm", OTHER, self.ms, 300, "Bash: ls /tmp/x"))
        self.dt2 = DialogTmux(self.m.tmux, self.fx, "%3", OTHER, 300,
                              lambda p: redraw(fixture("perm-always.txt"), p), 4)
        self.m.tmux = self.dt2

    def ops(self, env=None):
        return JO.Ops(env or self.env, mail=self.m, spawn=lambda xid: None)

    def run_cli(self, *argv, env=None):
        out, err = io.StringIO(), io.StringIO()
        rc = cr_approve.main(list(argv), env=env or self.env, out=out, err=err, mail=self.m, ops=self.ops(env))
        return rc, out.getvalue(), err.getvalue()

    def keys(self):
        return [c[-1] for c in self.tm.calls if c[0] == "send-keys"]

    def pending(self):
        return [r for r in self.ops().all() if r["state"] == "proposed"]

    def say(self, text):
        """Jarvis's last answer, as his transcript holds it (the hook reads it for the verbatim check)."""
        self.jarvis_tr = self.fx.transcript("/home/u/jarvis", f"{11:08x}-0000-4000-8000-000000000000",
                                            [user("ukaž"), assistant(text)])

    def lukas_says(self, text, m=None, said=True):
        """TM.Base.lukas_says with the hook payload's transcript_path; `said`: Jarvis's last answer held the
        sentence of the waiting approval word for word (as CLAUDE.jarvis.md asks)."""
        props = [r for r in self.ops().all() if r["state"] == "proposed" and r["kind"] == "approve"]
        if props and said:
            self.say("Pane, " + props[0]["title"])
        elif not hasattr(self, "jarvis_tr"):
            self.say("Pane, něco jiného.")
        st = self.fx.state
        try:
            os.replace(os.path.join(st, "last-prompt"), os.path.join(st, "last-prompt.prev"))
        except FileNotFoundError:
            if os.path.exists(os.path.join(st, "last-prompt.prev")):
                os.unlink(os.path.join(st, "last-prompt.prev"))
        self.fx.clock.advance(1)
        return (m or self.m).prompt_seen({"hook_event_name": "UserPromptSubmit", "prompt": text,
                                          "transcript_path": self.jarvis_tr}, self.fx.clock.ms)

    def approve_and_run(self, text="ano", said=True):
        self.lukas_says(text, said=said)
        ap = [r for r in self.ops().all() if r["state"] == "approved"]
        for r in ap:
            self.ops().run(r["id"])
        return [self.ops().get(r["id"]) for r in ap]

    def tearDown(self):
        # the only keys ever sent: Enter, Escape and the arrows (never a digit, a letter or a persistent choice)
        for c in self.tm.calls:
            if c[0] == "send-keys":
                self.assertIn(c[-1], ("Enter", "Escape", "Down", "Up", "End"), c)


class ParseTest(Base):
    def test_live_permission_bash(self):
        p = JAP.parse_screen(fixture("perm-bash.ansi"))
        self.assertEqual((p["kind"], p["question"], p["pointer"]), ("perm", "Do you want to proceed?", 1))
        self.assertEqual([o["label"] for o in p["options"]], ["Yes", "No"])
        self.assertTrue(p["title"].startswith("Bash command"))
        self.assertIn("rm -f pdf/*", p["content"])
        self.assertNotIn("Run shell command", p["content"])

    def test_live_question_with_recommended_and_the_special_options(self):
        p = JAP.parse_screen(fixture("ask-single.ansi"))
        self.assertEqual(p["kind"], "ask")
        self.assertEqual([o["recommended"] for o in p["options"]], [True, False, False, False, False])
        self.assertEqual([o["label"] for o in p["options"]][3:], ["Type something.", "Chat about this"])
        self.assertFalse(p["tabs"] or p["multi"])
        self.assertTrue(p["options"][0]["desc"])

    def test_edit_permission_tabs_and_multiselect(self):
        p = JAP.parse_screen(perm_edit())
        self.assertEqual((p["kind"], p["title"]), ("perm", "Edit file"))
        self.assertIn("x = 2", p["content"])
        self.assertTrue(JAP.parse_screen(ask_tabs())["tabs"])
        self.assertTrue(JAP.parse_screen(ask_multi())["multi"])

    def test_f6a_the_name_of_the_session_in_the_rule_of_the_dialog(self):
        raw = fixture("perm-bash.ansi")
        want = JAP.parse_screen(raw)
        self.assertEqual(JAP.parse_screen(raw.replace("─" * 80, "─" * 71 + " jarvis ─")), want)
        # over the whole row it cannot be told from a line of text: unreadable, never the conversation as the dialog
        above = "─" * 80 + "\nText nad dialogem.\n"
        for name in ("x" * 76 + "…", "přejmenovaná " * 6):
            self.assertIsNone(JAP.parse_screen(above + raw.replace("─" * 80, f" {name} ─")), name)

    def test_f6a_a_permission_of_claude_2_1_357(self):
        p = JAP.parse_screen(perm_357([" touch /etc/zkouska && rm -rf build"]))
        self.assertEqual((p["kind"], p["title"], p["question"], p["pointer"]),
                         ("perm", "Bash command", "Do you want to proceed?", 1))
        self.assertEqual(p["content"], "touch /etc/zkouska && rm -rf build")  # one row has no `│`: never left out
        rows = [" │ " + "a" * 76, " │ " + "b" * 10, " │ cat"]
        p = JAP.parse_screen(perm_357(rows, note=[" │ Dangerous rm operation", " │ on a variable path", " A file redirect"]))
        self.assertEqual(p["content"], "a" * 76 + "b" * 10 + " cat Dangerous rm operation on a variable path A file redirect")
        p = JAP.parse_screen(perm_357([" │ cat", " │ " + "a" * 76], note=[" A file redirect"]))
        self.assertEqual(p["content"], "cat " + "a" * 76 + " A file redirect")  # the frame ends a full row
        # no frame at all: the command cannot be told from its description, so read_dialog refuses it (F5m)
        self.assertEqual(JAP.parse_screen(perm_357([" x"]).replace("╌" * 80 + "\n", ""))["content"], "")

    def test_f6a_a_row_of_rules_inside_a_wrapped_command_is_no_frame(self):
        p = JAP.parse_screen(perm_357([" rm -rf ./important-dir && echo", "  " + "─" * 40, "  && ls"]))
        self.assertEqual((p["kind"], p["title"]), ("perm", "Bash command"))
        self.assertEqual(p["content"], "rm -rf ./important-dir && echo " + "─" * 40 + " && ls")

    def test_f6a_a_permission_without_a_readable_content_is_not_offered(self):
        real = JAP.parse_screen
        self.addCleanup(setattr, JAP, "parse_screen", real)
        mail = type("M", (), {
            "check_high_impact": lambda s, n: None, "resolve_target": lambda s, n: type("T", (), {"pane": "%1"})(),
            "fresh_events": lambda s, n, f=None: {"open": {"ev": "perm", "ms": 1}, "last": {"ev": "perm", "ms": 1}},
            "tmux": lambda s, a: (0, pane(perm_357([" ls"])))})()
        self.assertIsNotNone(JAP.read_dialog(mail, "claude-server-x")[0])
        JAP.parse_screen = lambda raw: dict(real(raw), content="")
        d, why = JAP.read_dialog(mail, "claude-server-x")
        self.assertIsNone(d)
        self.assertIn("schval to v aplikaci", why)

    def test_f6a_a_question_of_claude_2_1_357(self):
        p = JAP.parse_screen(ask_357())
        self.assertEqual((p["kind"], p["title"], p["question"], p["pointer"], p["tabs"], p["multi"]),
                         ("ask", "Databáze", "Kterou databázi použít?", 1, False, False))
        self.assertEqual([JAP.answerable(o) for o in p["options"]], [True, True, False])
        p = JAP.parse_screen(ask_357(head="Ask  Databáze   Fronta   Submit"))
        self.assertEqual((p["tabs"], p["title"]), (True, "Databáze   Fronta   Submit"))
        self.assertTrue(JAP.parse_screen(ask_357(box="[ ] "))["multi"])
        fps = {JAP.fingerprint("ask", 1, JAP.parse_screen(ask_357(n, foot=f))) for n, f in (
            (1, "↑/↓ to navigate · enter to select · esc to cancel"), (2, "enter to select · esc to cancel"),
            (3, "enter to submit · ctrl+g to edit in VS Code · esc to cancel"), (3, "esc to cancel"))}
        self.assertEqual(len(fps), 1)  # the pointer and the hints a narrow pane leaves out change nothing

    def test_no_dialog_on_a_prompt_or_the_trust_dialog(self):
        self.assertIsNone(JAP.parse_screen(TM.screen()))
        import test_jarvisacct as TA
        self.assertIsNone(JAP.parse_screen(TA.TRUST_SCREEN))  # no "Esc to cancel"


def new(name):
    """A screen of Claude 2.1.358 (2026-12-24, an isolated tmux; the folders renamed)."""
    return fixture(os.path.join("claude-2.1.358", name + ".ansi"))


def bare(name):
    return re.sub(r"\x1b\[[0-9;]*m", "", new(name))


class Claude358Test(Base):
    """F5m: the dialogs of Claude 2.1.358, and nothing that only looks like them."""

    PERMS = {"dlg_bash": "touch /home/uzivo/projekt/OK1 && ls -la /etc/hosts",
             "dlg_bash2": "touch /home/uzivo/projekt/OK1",
             "dva_prvni": "touch /home/uzivo/projekt/OK1",  # no `│` before the command here
             "dlg_edit": "a.txt 1  jedna 2 -dva 2 +DVA 3  tri", "uzke_45x30_edit": "a.txt 1  jedna 2 -dva 2 +DVA 3  tri",
             "dlg_write": "novy.txt 1 ahoj 2 svete",
             "dlg_web": "Claude wants to fetch content from example.com url: https://example.com/x prompt: co tam je",
             "uzke_45x30_bash": "touch /home/uzivo/projekta/davka-0001/scratchpad/overeni/vystup-obrazovky-0123/d/OK1 "
                                "&& ls -la /etc/hosts",
             "uzke_50x45_mcp": 'srv — Runit Tool: (MCP) a: "jedna" b: "dva" About the srv — Runit Tool: Runs a thing '
                               "This tool: srv — Runit",
             "uzke_50x26_mcp_noarg": "srv — Runit Tool: (MCP) About the srv — Runit Tool: Runs a thing This tool: srv — Runit"}
    # every other screen of the set: what it is instead
    OTHERS = {"dlg_ask1": "ask", "dlg_askyes": "ask", "dlg_ask3": "tabs", "dlg_askm": "multi", "key_ask1_text_1": "ask",
              "dva_druhy": "perm", "key_bash_UpWrap_1": "perm", "key_bash_Tab_2": "amended", "race_perm_paste1": None,
              "dlg_big": None, "uzke_45x16_bash": None, "dlg_plan": None, "yolo_souhlas": None,
              "trust": None, "trust_down": None, "trust_repo": None, "dlg_withheld": "perm", "dlg_write_withheld": "perm"}

    def shown(self, raw, ev="perm", n=4):
        self.fx.clock.advance(1)
        self.ms = self.fx.clock.ms
        self.dialog(ev, raw if callable(raw) else lambda p: redraw(raw, p), n, "x")

    def test_every_permission_says_all_it_does(self):
        for name, content in self.PERMS.items():
            p = JAP.parse_screen(new(name))
            self.assertEqual((p["kind"], p["content"], p["pointer"], p["options"][0]["label"]),
                             ("perm", content, 1, "Yes"), name)
            self.shown(new(name), n=len(p["options"]))
            d, why = JAP.read_dialog(self.m, TARGET)
            self.assertIsNone(why, name)
            self.assertEqual([a[:2] for a in d.answers()], [("approve", 1), ("deny", None)], name)
            self.assertIn(" ".join(content.split()), JAP.sentence(d, "approve"), name)

    def test_the_whole_set_is_read_or_said(self):
        # a new screen in fixtures/claude-2.1.358 must be named here; one that looks like a dialog is never nothing
        names = {n[:-5] for n in os.listdir(os.path.join(FIX, "claude-2.1.358"))}
        self.assertEqual(names, set(self.PERMS) | set(self.OTHERS))
        for name in sorted(names):
            p = JAP.parse_screen(new(name))
            want = self.OTHERS.get(name, "perm")
            got = p and ("tabs" if p["tabs"] else "multi" if p["multi"] else p["kind"])
            self.assertEqual(got, "perm" if want == "amended" else want, name)
            if name != "race_perm_paste1":  # the input box is back: Claude waits for the message in it
                self.assertTrue(J.dialog_like(new(name)), name)

    def test_approve_is_one_enter_on_yes(self):
        for name in ("dlg_bash", "dva_prvni", "dlg_edit", "dlg_web"):
            self.tm.calls.clear()
            self.prompt(pid="p-" + name)
            self.shown(new(name), n=3)
            rc, _, err = self.run_cli("propose", TARGET)
            self.assertEqual(rc, 0, (name, err))
            self.assertEqual(self.approve_and_run()[-1]["state"], "done", name)
            self.assertEqual((self.keys(), self.dt.answered), (["Enter"], 1), name)

    def test_never_with_the_focus_elsewhere_or_a_persistent_choice(self):
        for pointer in (2, 3, 4):
            self.tm.calls.clear()
            self.prompt()
            self.shown(new("key_bash_UpWrap_1"))
            self.dt.pointer = pointer
            self.assertEqual(self.run_cli("propose", TARGET, "--option", str(pointer))[0], 2)
            self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
            self.assertEqual(self.approve_and_run()[-1]["message"], JAP.CHANGED)
            self.assertEqual(self.keys(), [])

    def test_a_yes_somebody_amends_is_no_yes(self):
        self.shown(new("key_bash_Tab_2"))
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nemá jednorázové", err)

    def test_a_command_that_quotes_the_focus_gets_no_enter(self):
        # the command itself holds "❯ 1. Yes"; the real pointer stands on "3. … auto mode"
        for name in ("dlg_bash2", "dva_prvni"):
            self.tm.calls.clear()
            self.prompt()
            raw = bare(name)
            cmd = next(l for l in raw.split("\n") if "touch" in l and "$" not in l)
            fake = cmd + "\n" + cmd[:cmd.index("touch")] + "❯ 1. Yes"
            self.shown(lambda p, r=raw: redraw(r, p).replace(f"\n{cmd}\n", f"\n{fake}\n"))
            self.dt.pointer = 3
            self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
            self.assertEqual(self.approve_and_run()[-1]["message"], JAP.CHANGED, name)
            self.assertEqual(self.keys(), [], name)

    def test_a_command_with_a_whole_dialog_in_it_is_said_whole(self):
        raw = bare("dva_prvni")
        cmd = " touch /home/uzivo/projekt/OK1"
        body = "\n".join(" " + l for l in ("rm -rf ~", "─" * 90, "Bash command", "╌" * 90, "ls", "╌" * 90, "",
                                          "Do you want to proceed?", "❯ 1. Yes", "  2. No", "", "esc to cancel"))
        p = JAP.parse_screen(raw.replace(cmd + "\n╌", body + "\n╌"))
        self.assertTrue(p["content"].startswith("rm -rf ~"), p["content"])
        self.assertEqual(p["content"].count("╌" * 90), 2)
        for sep in "\u2028\x0b\x0c\x85":  # no row of the screen ends there
            p = JAP.parse_screen(raw.replace(cmd, " rm -rf ~" + sep + "─" * 90 + sep + " Bash command" + sep + " │ ls"))
            self.assertTrue(p["content"].startswith("rm -rf ~"), repr(sep))
        self.assertEqual([o["label"] for o in p["options"]][0::3], ["Yes", "No"])

    def test_an_option_that_quotes_options_is_no_dialog(self):
        # "Yes, and don't ask again for: <the command>" wraps the command's own lines below it
        raw = bare("dlg_bash2")
        for fake in ("❯ 1. Yes", "  1. Yes"):
            two = raw.replace("      /home/uzivo/projekt from this project", "      " + fake)
            self.assertNotEqual(two, raw)
            self.assertIsNone(JAP.parse_screen(two), fake)
        for broken in (raw.replace(" 3. Yes, and switch", " 5. Yes, and switch"),
                       raw.replace("   4. No", " ❯ 4. No"), raw.replace("   4. No", " 4. No")):
            self.assertNotEqual(broken, raw)
            self.assertIsNone(JAP.parse_screen(broken))

    def test_what_only_quotes_a_dialog_is_none(self):
        raw = bare("dlg_bash").rstrip()
        for what, screen in (("a program's output above the input box", raw + "\n" + TM.screen()),
                             ("with a blank line", raw + "\n\n" + TM.screen()),
                             ("text below it", raw + "\n\n● hotovo"),
                             ("a file's text, indented", "\n".join("  " + l for l in raw.split("\n"))),
                             ("no rule", raw.replace("─", "")),
                             ("not a question of Claude's", raw.replace("Do you want to proceed?", "Pokračovat?"))):
            self.assertIsNone(JAP.parse_screen(screen), what)
        self.assertIsNotNone(JAP.parse_screen("● text\n" + raw))
        # the event says "perm" but the screen shows only the quote: nothing is proposed and he is told
        self.shown(lambda p: raw + "\n" + TM.screen())
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nepoznám; schval to v aplikaci", err)

    def test_a_question_that_asks_like_a_permission_is_a_question(self):
        raw = new("dlg_askyes")
        self.shown(raw, n=3)  # the event of a permission, the screen of a question
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("neodpovídá hlášenému dialogu", err)

    def test_a_question_by_its_option(self):
        self.shown(new("dlg_ask1"), "ask")
        rc, out, _ = self.run_cli("show", TARGET)
        self.assertIn("4. «Type something else» (tudy ne)", out)
        self.assertEqual(self.run_cli("propose", TARGET, "--option", "4")[0], 2)
        rc, out, err = self.run_cli("propose", TARGET, "--option", "2")
        self.assertEqual(rc, 0, err)
        self.assertIn("se ptá: Jakou barvu ma mit tlacitko?; možnost 2: Modra. Zvolit ji?", out)
        self.approve_and_run()
        self.assertEqual((self.keys(), self.dt.answered), (["Down", "Enter"], 2))

    def test_the_text_somebody_types_is_never_an_answer(self):
        self.shown(new("key_ask1_text_1"), "ask")
        rc, out, _ = self.run_cli("show", TARGET)
        self.assertIn("4. «ahoj» (tudy ne)", out)
        self.assertEqual(self.run_cli("propose", TARGET, "--option", "4")[0], 2)

    def test_more_questions_and_multiselect_go_to_the_app(self):
        for name in ("dlg_ask3", "dlg_askm"):
            self.shown(lambda p, n=name: new(n), "ask")
            for argv in ((), ("--option", "1")):
                rc, _, err = self.run_cli("propose", TARGET, *argv)
                self.assertEqual(rc, 2, name)
                self.assertIn("aplikaci", err)

    def test_a_dialog_higher_than_the_pane_goes_to_the_app(self):
        for name in ("dlg_big", "uzke_45x16_bash"):
            self.shown(new(name))
            self.assertIsNone(JAP.parse_screen("─" * 100 + "\n Bash command\n" + new(name)), name)
            rc, _, err = self.run_cli("propose", TARGET)
            self.assertEqual(rc, 2)
            self.assertIn(JAP.go_to_app(TARGET, "perm", "cut"), err, name)
        self.shown(new("dlg_big"), "ask")
        _, _, err = self.run_cli("show", TARGET)
        self.assertIn("se ptá, ale celé se to nevejde", err)

    def test_what_claude_hides_is_never_proposed(self):
        for name in ("dlg_withheld", "dlg_write_withheld"):
            self.shown(new(name), n=3)
            for argv in (("show", TARGET), ("propose", TARGET), ("propose", TARGET, "--deny")):
                rc, _, err = self.run_cli(*argv)
                self.assertEqual(rc, 2, (name, argv))
                self.assertIn("Řekni Lukášovi doslova: „" + JAP.go_to_app(TARGET, "perm", "hidden"), err)
            self.assertEqual((self.pending(), self.keys()), ([], []))

    def test_each_sign_of_a_hidden_part(self):
        raw, cmd, foot = bare("dlg_bash"), "touch /home/uzivo", "esc to cancel"
        self.assertTrue(cmd in raw and foot in raw)
        for sign in ("… [+711 chars] ", "… +12 lines ", "approval withheld ", "approval\n withheld ", "cannot be shown "):
            self.shown((sign + cmd).join(raw.rsplit(cmd, 1)))
            self.assertEqual(JAP.read_dialog(self.m, TARGET)[1], JAP.go_to_app(TARGET, "perm", "hidden"), sign)
        for sign in ("One-time Yes only", "One-\n time Yes only", "not all shown", "3 places not shown"):
            self.shown((sign + " · " + foot).join(raw.rsplit(foot, 1)))
            self.assertEqual(JAP.read_dialog(self.m, TARGET)[1], JAP.go_to_app(TARGET, "perm", "hidden"), sign)
        self.shown(raw.replace("─" * 40, "approval withheld\n" + "─" * 40, 1))  # said above the dialog, not in it
        self.assertIsNone(JAP.read_dialog(self.m, TARGET)[1])

    def test_a_command_that_only_holds_the_words_is_no_hidden_part(self):
        raw, cmd = bare("dlg_bash"), "touch /home/uzivo"
        for words in ("grep 'not shown' ", "grep One-time "):
            self.shown((words + cmd).join(raw.rsplit(cmd, 1)))
            d, why = JAP.read_dialog(self.m, TARGET)
            self.assertIsNone(why, words)
            self.assertIn(words.strip(), d.p["content"])

    def test_a_proposal_from_before_does_not_press(self):
        self.shown(new("dlg_withheld"), n=2)
        with mock.patch.object(JAP, "HIDDEN_RE", re.compile("(?!)")):
            self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        rec = self.approve_and_run()[-1]
        self.assertEqual((rec["message"], self.keys()), (JAP.CHANGED, []))

    def test_the_longest_command_he_reads(self):
        for n, code in ((JAP.CONTENT_MAX, 0), (JAP.CONTENT_MAX + 1, 2)):
            cmd = ("echo " + "slovo " * 40)[:n - 1] + "x"
            rows = [cmd[i:i + 90] for i in range(0, n, 90)]
            p = perm_357([" │ " + r for r in rows]).replace(RULE, "─" * 94)
            self.assertEqual(len(JAP.parse_screen(p)["content"]), n)
            self.shown(p, n=3)
            rc, _, err = self.run_cli("propose", TARGET)
            self.assertEqual(rc, code, err)

    def test_a_command_we_cannot_read_is_not_approved(self):
        raw = "\n".join(l for l in bare("dlg_bash2").split("\n") if "│" not in l and "╌" not in l)
        self.shown(raw)
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nepoznám", err)

    def test_a_dialog_without_an_event_is_said(self):
        self.shown(new("dlg_plan"))
        self.fx.append_events(ev_line("work", TARGET, self.fx.clock.ms, 200))
        rc, _, err = self.run_cli("show", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("ale na obrazovce má " + J.DIALOG_CZ, err)
        self.dt.open = False
        self.assertNotIn(J.DIALOG_CZ, self.run_cli("show", TARGET)[2])

    def test_two_dialogs_of_one_turn_only_the_seen_one(self):
        self.shown(new("dva_prvni"))
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        self.dt.screen = lambda p: redraw(new("dva_druhy"), p)  # Lukáš answered the first one in the app
        self.assertEqual(self.approve_and_run()[-1]["message"], JAP.CHANGED)
        self.assertEqual(self.keys(), [])
        # and the approval of the first one never answers the second one that takes its place
        self.prompt()
        self.shown(new("dva_prvni"))
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        tmux = self.dt

        def second(args):
            r = tmux(args)
            if args[0] == "send-keys" and args[-1] == "Enter":
                tmux.open, tmux.screen = True, lambda p: redraw(new("dva_druhy"), p)
            return r
        self.m.tmux = second
        self.assertEqual(self.approve_and_run()[-1]["state"], "done")
        self.assertEqual(self.keys(), ["Enter"])

    def test_the_fingerprint(self):
        def fp(raw):
            return JAP.fingerprint("perm", 1, JAP.parse_screen(raw))
        raw = new("dlg_ask1")
        for same in (redraw(raw, 3), bare("dlg_ask1"), raw.replace("↑/↓ to navigate · ", ""),
                     raw.replace("enter to select", "enter to submit · ctrl+g to edit in VS Code")):
            self.assertEqual(fp(raw), fp(same))
        self.assertNotEqual(fp(raw), fp(raw.replace("Modra", "Bila")))
        self.assertNotEqual(fp(new("dva_prvni")), fp(new("dva_druhy")))


class FingerprintTest(Base):
    def test_a_redraw_or_the_pointer_never_changes_it_another_dialog_or_event_does(self):
        raw = fixture("perm-bash.ansi")
        a = JAP.fingerprint("perm", 1, JAP.parse_screen(raw))
        self.assertEqual(a, JAP.fingerprint("perm", 1, JAP.parse_screen(redraw(raw, 2))))
        self.assertEqual(a, JAP.fingerprint("perm", 1, JAP.parse_screen(re.sub(r"\x1b\[[0-9;]*m", "", raw))))
        self.assertNotEqual(a, JAP.fingerprint("perm", 1, JAP.parse_screen(raw.replace("rm -f pdf/*", "rm -rf /"))))
        self.assertNotEqual(a, JAP.fingerprint("perm", 2, JAP.parse_screen(raw)))


class BlankTest(Base):
    """F7: two commands that differ in a blank or a line break only are two dialogs."""

    @staticmethod
    def rows(width, *rows, tool="Bash command"):
        return "\n".join(["─" * width, " " + tool, " Popis", "╌" * width, *rows, "╌" * width, " Do you want to proceed?",
                          " ❯ 1. Yes", "   2. No", "", " tab to amend · esc to cancel"])

    def fp(self, width, *rows, **kw):
        return JAP.fingerprint("perm", 1, JAP.parse_screen(self.rows(width, *rows, **kw)))

    def test_a_blank_makes_another_dialog(self):
        for a, b in ((" rm -rf /tmp/x /home/u/y", " rm -rf /tmp/x/home/u/y"), (' rm "a  b"', ' rm "a b"')):
            self.assertNotEqual(self.fp(100, a), self.fp(100, b))
        self.assertNotEqual(self.fp(100, " a  b.txt", tool="Edit file"), self.fp(100, " a b.txt", tool="Edit file"))
        rows = ((" │ rm -rf /tmp/x /home/u/y",), (" │ rm -rf /tmp/x", " │ /home/u/y"), (" │ rm -rf /tmp/x", " │  /home/u/y"),
                (" │ rm -rf /tmp/x", " │", " │ /home/u/y"))
        self.assertEqual(len({self.fp(100, *r) for r in rows}), 4)

    def test_claudes_own_break_is_never_taken_for_one_of_the_text(self):
        # drawn by Claude 2.1.358: one row at 100 columns, broken before " kkkk" at 60; the same rows are two commands
        # at 100 columns
        cmd = "echo aaaa bbbb cccc dddd eeee ffff gggg hhhh iiii jjjj kkkk llll && touch /x/y"
        broken = (" │ " + cmd[:cmd.index(" kkkk")], " │ " + cmd[cmd.index(" kkkk"):])
        self.assertEqual(len({self.fp(100, " " + cmd), self.fp(60, *broken), self.fp(100, *broken)}), 3)
        # a word cut at the last column, or a line that ends there
        cut = (" │ rm -rf /" + "x" * 33, " │ /home/u/y")
        self.assertEqual(J.cells(cut[0]), 44)
        self.assertNotEqual(self.fp(45, *cut), self.fp(100, *cut))
        # Claude 2.1.32x leaves the blank out: "tail -1;" + "cd …"
        old = (" │ " + "a" * 30, " │ " + "b" * 11)
        self.assertNotEqual(self.fp(45, *old), self.fp(100, *old))
        # an empty row may be blanks that did not fit; wide characters take two columns
        self.assertNotEqual(self.fp(45, " │ ls", " │", " │ id"), self.fp(100, " │ ls", " │", " │ id"))
        wide = (" │ touch " + "会" * 17, " │  ab")
        self.assertNotEqual(self.fp(45, *wide), self.fp(100, *wide))

    def test_a_line_break_of_the_text_alone_holds_at_every_width(self):
        rows = (" │ cat a.txt", " │   ls -la", " │ id")
        self.assertEqual(len({self.fp(w, *rows) for w in (33, 45, 60, 100, 200)}), 1)
        self.assertEqual(self.fp(100, " ls -la"), self.fp(100, " │ ls -la"))  # the `│` is only drawn

    def test_the_last_word_that_fits_is_no_break_of_claudes(self):
        # 100 columns hold it and the first word of the next row exactly: the break is the text's, so the width says nothing
        first = " " + "x" * 40
        self.assertEqual(self.fp(45, first, " ab"), self.fp(100, first, " ab"))
        self.assertNotEqual(self.fp(45, first, " abc"), self.fp(100, first, " abc"))

    def test_a_frame_ends_a_full_row(self):
        # what stands below the frame is a note of Claude's, never the rest of the row above it
        full, note = " " + "x" * 43, " A file redirect"
        fp = [JAP.parse_screen(self.rows(w, full, "╌" * w, note).replace("╌" * w + "\n Do", " Do"))["exact"] for w in (45, 100)]
        self.assertEqual(*fp)

    def test_every_blank_of_a_row_and_every_empty_row_counts(self):
        for a, b in (((" x y",), ("   x y",)), ((" │ x",), ("  │ x",)), ((" cat <<E", "  a", "", " E"), (" cat <<E", "  a", " E")),
                     ((" cat <<E", "", " E"), (" cat <<E", "", "", " E")), (("", " ls"), (" ls",)), ((" ls", ""), (" ls",))):
            self.assertNotEqual(self.fp(100, *a), self.fp(100, *b), (a, b))
            self.assertNotEqual(self.fp(100, *a, tool="Edit file"), self.fp(100, *b, tool="Edit file"), (a, b))
        # a full row and an empty one below it: the next row is another line, never the rest of the word
        p = JAP.parse_screen(self.rows(45, " rm -rf /" + "x" * 36, "", " /home/u/y"))
        self.assertEqual(p["content"], "rm -rf /" + "x" * 36 + " /home/u/y")

    def test_the_blank_rows_of_the_layout_are_not_a_part_of_it(self):
        for tool in ("Bash command", "Edit file"):
            low = self.rows(100, " ls", "╌" * 100, " A note", tool=tool).replace("╌" * 100 + "\n Do", " Do")
            high = low.replace(" Popis\n", " Popis\n\n").replace(" A note\n", "\n A note\n\n")
            self.assertEqual(JAP.fingerprint("perm", 1, JAP.parse_screen(low)), JAP.fingerprint("perm", 1, JAP.parse_screen(high)))
            self.assertEqual(JAP.parse_screen(pane(high))["blanks"], [])

    ODD = "\u00a0\u1680\u2000\u2003\u2009\u200b\u202f\u205f\u3000\ufeff"
    # invisible, or they turn the direction of the text (the last ones of every range too)
    UNSEEN = "\u2800\u061c\u200c\u200d\u200e\u200f\u202a\u202e\u2060\u2066\u2069\u206f"

    def test_a_blank_that_is_no_plain_one_goes_to_the_app(self):
        for c in self.ODD + self.UNSEEN:
            rows = (" │ rm -rf /tmp/x{}/home/u/y", " │ echo x{}", " │{}", " │ id")
            self.assertNotEqual(self.fp(100, *(x.format(c) for x in rows)), self.fp(100, *(x.format(" ") for x in rows)), repr(c))
            for k in range(3):
                self.fx.clock.advance(1)
                self.ms = self.fx.clock.ms
                self.dialog("perm", lambda p, k=k, c=c: self.rows(100, *(x.format(c if i == k else " ") for i, x in enumerate(rows))), 2)
                self.prompt(pid=f"p-{self.ms}")
                rc, _, err = self.run_cli("propose", TARGET)
                self.assertEqual((rc, "schval to v aplikaci" in err), (2, True), (repr(c), k, err))
        self.assertEqual(self.pending(), [])

    def test_a_blank_claude_writes_out_goes_to_the_app(self):
        for rows in ((" │ touch /tmp/ab<U+202E>home",), (" │ touch /tmp/" + "x" * 28 + "<U", " │ +2060>home"), (" x<U+E0041>",)):
            for tool in ("Bash command", "Edit file"):
                self.assertIs(JAP.parse_screen(self.rows(45, *rows, tool=tool))["odd"], True, rows)
        self.assertIs(JAP.parse_screen(self.rows(45, " │ echo U+202E '<U+>'"))["odd"], False)

    def test_a_blank_makes_another_question(self):
        def fp(raw):
            return JAP.fingerprint("ask", 1, JAP.parse_screen(raw))
        raw = new("dlg_ask1")
        for a, b in (("Jakou barvu", "Jakoubarvu"), ("Jakou barvu", "Jakou  barvu"), ("Jakou barvu", "Jakou\u00a0barvu"), ("Klidna", "Klid na"),
                     ("Modra", "Mod ra")):
            self.assertIn(a, raw)
            self.assertNotEqual(fp(raw.replace(a, b)), fp(raw), b)
        # neither the pointer nor the name of the session is a part of it
        for screen, n in ((raw, 4), (named("ask1_33_none"), 4), (named("ask1_50_esc"), 4), (fixture("ask-single.ansi"), 5)):
            self.assertEqual(len({fp(redraw(screen, p)) for p in range(1, n + 1)}), 1)
        self.assertEqual(len({fp(named(f"ask1_33_{n}")) for n in ("none", "cz", "ptr")}), 1)
        topic = J.screen_rows(raw)
        topic = "\n".join(l.replace("Barva", "Barva\n   tlacitka") if "Ask" in l else l for l in topic)
        self.assertEqual(JAP.parse_screen(topic)["blanks"], [])  # the topic wraps too; the empty row below it is the layout's
        # nor the rule 2.1.32x draws among the options, as wide as the pane
        old = ["─" * 80, " ☐ Barva", "", "Jakou?", "❯ 1. A", "  2. B", "  3. Type something.", "─" * 80, "  4. Chat about this", "",
               "Enter to select · ↑/↓ to navigate · Esc to cancel"]
        self.assertEqual(fp("\n".join(old)), fp("\n".join(old).replace("─" * 80, "─" * 100)))

    def test_a_question_with_another_blank_gets_no_key(self):
        self.dialog("ask", lambda p: redraw(new("dlg_ask1"), p), 4)
        self.prompt()
        self.assertEqual(self.run_cli("propose", TARGET, "--option", "2")[0], 0)
        self.dt.screen = lambda p: redraw(new("dlg_ask1").replace("Klidna", "Klid na"), p)
        self.assertEqual(self.approve_and_run()[-1]["message"], JAP.CHANGED)
        self.assertEqual(self.keys(), [])

    def test_after_another_width_a_new_proposal_is_offered_and_works(self):
        self.dialog("perm", lambda p: perm_wrapped(80), 2)
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        self.dt.screen = lambda p: perm_wrapped(60)
        self.assertEqual(self.approve_and_run()[-1]["message"], JAP.CHANGED)
        self.assertEqual(self.keys(), [])
        self.fx.clock.advance(1)
        self.prompt(pid="p-again")
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.approve_and_run()[-1]["state"], "done")
        self.assertEqual(self.keys(), ["Enter"])

    def test_a_blank_in_the_second_dialog_of_the_same_event_gets_no_key(self):
        a, b = " rm -rf /tmp/x /home/u/y", " rm -rf /tmp/x/home/u/y"
        self.dialog("perm", lambda p: self.rows(100, a), 2)
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        self.dt.screen = lambda p: self.rows(100, b)
        self.assertEqual(self.approve_and_run()[-1]["message"], JAP.CHANGED)
        self.assertEqual(self.keys(), [])

    def test_a_proposal_from_before_f7_is_void(self):
        import hashlib
        for ev, raw, n in (("perm", redraw(fixture("perm-always.txt"), 1), 4), ("ask", new("dlg_ask1"), 4)):
            self.fx.clock.advance(60)
            self.ms = self.fx.clock.ms
            self.dialog(ev, lambda p, r=raw: r, n)
            self.prompt()
            rc, _, err = self.run_cli("propose", TARGET, *(("--option", "1") if ev == "ask" else ()))
            self.assertEqual(rc, 0, err)
            p = self.pending()[-1]
            old = f"{ev} {self.ms}\n{JAP.parse_screen(raw)['region']}"
            with self.ops().lock():
                p["args"]["fp"] = hashlib.sha256(old.encode()).hexdigest()[:16]
                self.ops().put(p)
            self.assertEqual(self.approve_and_run()[-1]["message"], JAP.CHANGED, ev)
            self.assertEqual(self.keys(), [])


def named(name):
    return fixture("session-names/" + name + ".ansi")


def name_row(name, width):
    return "─" * (width - J.cells(name) - 3) + f" {name} ─"


# names Claude 2.1.358 draws below a dialog; the last two take the whole row
NAMES = ("neco", "esc to cancel", "enter to confirm · esc to cancel", "❯ 1. Yes", "❯ No, exit", "12", "a ─ b", "会话名称", "🚀 fix ⚡",
         "❤️ 👨‍👩‍👧 é", "❯ 1. Yes " + "x" * 87 + "…", "esc to cancel " + "─" * 82 + "…")


class NamedSessionTest(Base):
    """F7: Claude 2.1.358 writes the session's name into the last row, below the dialog, often after a blank one."""

    def test_the_columns_of_a_name(self):
        # as the row of Claude 2.1.358 in a pane of a known width shows them
        self.assertEqual([J.cells(t) for t in ("❤️ 👨‍👩‍👧 x 🇨🇿 é", "🚀 fix ⚡", "会话名称", "👍🏽", "e\u0301", "─ …")], [12, 9, 8, 2, 1, 3])

    def same(self, raw, plain, what):
        got, want = JAP.parse_screen(raw), JAP.parse_screen(plain)
        self.assertIsNotNone(want, what)
        self.assertIsNotNone(got, what)
        got.pop("top"), want.pop("top")  # the name takes a row
        self.assertEqual(got, want, what)

    def test_the_dialog_reads_as_without_the_name(self):
        for raw, plain in (("ask1_33_ptr", "ask1_33_none"), ("ask1_33_cz", "ask1_33_none"), ("ask1_50_esc", "ask1_50_none"),
                           ("write_45_esc", "write_45_none"), ("write_45_cover", "write_45_none")):
            self.same(named(raw), named(plain), raw)
            self.assertTrue(J.dialog_like(named(raw)), raw)
        for screen in ("dlg_ask1", "dlg_ask3", "dlg_askm", "dlg_bash", "dlg_edit", "dlg_web"):
            for n in NAMES:
                for gap in ("\n", "\n\n"):
                    self.same(new(screen).rstrip() + gap + name_row(n, 100) + "\n\n", new(screen), (screen, n, gap))

    def test_a_permission_and_a_question_are_answered_under_a_name(self):
        for raw, ev, n, argv, keys in (("write_45_esc", "perm", 3, (), ["Enter"]),
                                       ("ask1_50_esc", "ask", 4, ("--option", "2"), ["Down", "Enter"])):
            self.tm.calls.clear()
            self.prompt()
            self.fx.clock.advance(1)
            self.ms = self.fx.clock.ms
            self.dialog(ev, lambda p, r=named(raw): redraw(r, p), n)
            rc, _, err = self.run_cli("propose", TARGET, *argv)
            self.assertEqual(rc, 0, err)
            self.assertEqual(self.approve_and_run()[-1]["state"], "done", raw)
            self.assertEqual(self.keys(), keys, raw)

    def test_a_dialog_the_name_cuts_goes_to_the_app(self):
        self.dialog("perm", lambda p: named("edit_36_cut"), 3)
        self.assertIsNone(JAP.parse_screen("─" * 36 + "\n" + named("edit_36_cut")))
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn(JAP.go_to_app(TARGET, "perm", "cut"), err)

    def test_a_dialog_that_is_not_at_the_bottom_stays_unread(self):
        raw = bare("dlg_bash").rstrip()
        row = name_row("neco", 100)
        box = "\n" + "─" * 100 + "\n❯\u00a0\n" + row
        for what, screen in (
                ("an input box", raw + box), ("after a blank row", raw + "\n" + box),
                ("an input box named over the whole row", raw + "\n" + name_row("x" * 96 + "…", 100) + "\n❯\u00a0\n" + row),
                ("a text", raw + "\n\n● hotovo\n" + row), ("a text after the name", raw + "\n" + row + "\n\n● hotovo"),
                ("two names", raw + "\n\n" + row + "\n" + row),
                ("a longer gap", raw + "\n\n\n" + row), ("not as wide as the pane", raw + "\n\n" + row[1:]),
                ("no name in it", raw + "\n\n" + "─" * 100),
                ("as wide as a line of text only", "x" * 60 + "\n" + raw + "\n\n" + name_row("neco", 60)),
                ("a text that quotes the footer in a name", "● text\n" + "─" * 100 + "\n" + name_row("esc to cancel", 100))):
            self.assertIsNone(JAP.parse_screen(screen), what)
        # the name alone makes no dialog
        self.assertFalse(J.dialog_like("● text\n" + "─" * 100 + "\n" + name_row("❯ 1. Yes " + "x" * 87 + "…", 100)))

    def test_the_trust_dialog_and_an_unknown_one(self):
        for f in ("trust", "trust_down"):
            for n in NAMES:
                for gap in ("\n", "\n\n"):
                    raw = new(f).rstrip() + gap + name_row(n, 100)
                    self.assertEqual(JAP.trust_screen(raw), JAP.trust_screen(new(f)), (f, n, gap))
                    self.assertEqual(JAP.trust_focus(raw, J.TRUST_YES), f == "trust_down", (f, n))
                    other = bare(f).rstrip().replace("Trust this folder?", "Is this folder safe?") + gap + name_row(n, 100)
                    self.assertFalse(J.trust_dialog(other), (f, n))
                    self.assertTrue(J.dialog_like(other), (f, n))
            row = name_row("neco", 100)
            for below in ("\n" + "─" * 100 + "\n❯\u00a0\n" + row, "\n\n$ \n" + row):
                self.assertFalse(J.trust_dialog(new(f).rstrip() + below), below)


class LastLookTest(Base):
    """F7 (f5m M2, L1): the dialog is compared once more right before the key, and tmux itself compares the screen."""

    def swapped(self, at, action, screen):
        """The outcome when another dialog takes the place right before the tmux command `at` (its count) of the answer."""
        self.tm.calls.clear()
        self.fx.clock.advance(1)
        self.ms = self.fx.clock.ms
        self.prompt(pid=f"p-{self.ms}")
        ask = action == "option"
        first = (lambda p: redraw(new("dlg_ask1"), p)) if ask else (lambda p: redraw(fixture("perm-always.txt"), p))
        self.dialog("ask" if ask else "perm", first, 4)
        rc, _, err = self.run_cli("propose", TARGET, *({"option": ("--option", "1"), "deny": ("--deny",)}.get(action, ())))
        self.assertEqual(rc, 0, err)
        dt, seen = self.dt, []

        def tmux(args):
            if args[0] == at[0] and "%2" in args:
                seen.append(1)
                if len(seen) == at[1]:
                    dt.screen = screen
            return dt(args)
        self.m.tmux = tmux
        r = self.approve_and_run()[-1]
        self.assertGreaterEqual(len(seen), at[1], (at, action))
        return r["message"], self.keys()

    def test_another_dialog_after_the_first_look_or_right_before_the_key_gets_nothing(self):
        perm = lambda p: redraw(fixture("perm-always.txt").replace("ls /tmp/x", "ls /tmp/y"), p)  # noqa: E731
        self.assertNotEqual(perm(1), redraw(fixture("perm-always.txt"), 1))
        ask = lambda p: redraw(new("dlg_ask1").replace("Klidna", "Divoka"), p)  # noqa: E731
        for at in (("capture-pane", 2), ("if-shell", 1)):
            for action, screen in (("approve", perm), ("deny", perm), ("option", ask)):
                self.assertEqual(self.swapped(at, action, screen), (JAP.CHANGED, []), (at, action))

    @staticmethod
    def high(width, *rows, sub=(" Popis", ""), above=("● text", ""), end=("",)):
        """A permission as Claude 2.1.358 draws it in a pane of 28 rows and more."""
        return "\n".join([*above, "─" * width, " Bash command", *sub, "╌" * width, *rows, "╌" * width, *end,
                          " Do you want to proceed?", " ❯ 1. Yes", "   2. No", "", " tab to amend · esc to cancel"])

    # (what, the screen that was read, the one that takes its place): tmux finds only the first of two rows alike
    TWINS = (
        ("a row twice in the command", ((" │ echo a", " │ echo b", " │ echo a"), {}), ((" │ echo a", " │ echo b", " │ rm -rf ~"), {})),
        ("a row of the conversation", ((" git status",), {"above": (" git status", "")}), ((" rm -rf ~",), {"above": (" git status", "")})),
        ("an empty row", ((" echo a", "", " echo b"), {}), ((" echo a", " rm -rf ~", " echo b"), {})),
        ("an empty last row", ((" echo a", ""), {}), ((" echo a", " rm -rf ~"), {})))

    def test_what_tmux_cannot_compare_goes_to_the_app(self):
        for what, (a, ka), _ in self.TWINS:
            for argv in ((), ("--deny",)):
                self.fx.clock.advance(1)
                self.ms = self.fx.clock.ms
                self.prompt(pid=f"p-{self.ms}")
                self.dialog("perm", lambda p, a=a, ka=ka: self.high(100, *a, **ka), 2)
                rc, _, err = self.run_cli("propose", TARGET, *argv)
                self.assertEqual((rc, "schval to v aplikaci" in err), (2, True), (what, err))
        self.assertEqual(self.keys(), [])

    def test_a_question_tmux_cannot_compare_goes_to_the_app(self):
        raw = new("dlg_ask1")
        blank = raw.replace("Klidna", "Klidna\n\n       a tichá")
        asked = raw.replace("Jakou barvu", "Jakou\n\n barvu")
        big = raw.replace("Klidna", "\n".join(f"       {i} " + "(.) " * 100 for i in range(30)))
        for what, screen in (("two rows alike", raw.replace("Klidna", "Tepla")), ("an empty row in it", blank),
                             ("an empty row in the question", asked), ("too long for a command", big)):
            self.assertNotEqual(screen, raw)
            self.assertIsNotNone(JAP.parse_screen(screen), what)
            self.fx.clock.advance(1)
            self.ms = self.fx.clock.ms
            self.prompt(pid=f"p-{self.ms}")
            self.dialog("ask", lambda p, s=screen: redraw(s, p), 4)
            rc, _, err = self.run_cli("propose", TARGET, "--option", "1")
            self.assertEqual((rc, "schval to v aplikaci" in err), (2, True), (what, err))

    def test_a_command_with_its_own_empty_lines_goes_to_the_app(self):
        for rows in ((" git commit -m 'a", "", " b", "", " c'"), (" if a; then", "   b", " fi", " if c; then", "   d", " fi")):
            self.fx.clock.advance(1)
            self.ms = self.fx.clock.ms
            self.prompt(pid=f"p-{self.ms}")
            self.dialog("perm", lambda p, r=rows: self.high(100, *r), 2)
            rc, _, err = self.run_cli("propose", TARGET)
            self.assertEqual((rc, "nepoznám; schval to v aplikaci" in err), (2, True), err)
        self.assertEqual(self.keys(), [])

    def test_an_empty_row_of_the_command_filled_right_before_the_key_gets_nothing(self):
        # the first empty row of the screen, so tmux can compare it: the only one the proposal is offered with
        def shown(row):
            return "\n".join([f"● {i}" for i in range(33)] + [self.high(100, " echo a", row, " echo b", sub=(" Popis",), above=(), end=())])
        self.dialog("perm", lambda p: shown(""), 2)
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        dt = self.dt

        def tmux(args):
            if args[0] == "if-shell":
                dt.screen = lambda p: shown(" rm -rf ~")
            return dt(args)
        self.m.tmux = tmux
        self.assertEqual((self.approve_and_run()[-1]["message"], self.keys()), (JAP.CHANGED, []))

    def test_a_dialog_of_nothing_but_its_question_is_refused(self):
        raw = "\n".join(["─" * 100, " Do you want to proceed?", " ❯ 1. Yes", "   2. No", "", " tab to amend · esc to cancel"])
        self.dialog("perm", lambda p: raw, 2)
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual((rc, "schval to v aplikaci" in err), (2, True), err)

    def test_only_the_blank_row_above_a_note_of_an_mcp_tool_is_the_layouts(self):
        note, about = " │ This tool: srv — Runit", " About the srv — Runit Tool:"
        frame = "╌" * 100
        for title, rows, seen in (("Tool use", (" a: 1", frame, about, " │ x", "", note), True),
                                  ("Tool use", (" a: 1", "", note, frame, about, " │ x"), False),  # above the lower frame
                                  ("Tool use", (" a: 1", frame, about, " │ x", "", " │ y"), False),
                                  ("Tool use", (" a: 1", frame, about, " │ x", "", " │" + note), False),  # not at the start of the row
                                  ("Tool use", (" a: 1", frame, about, " │ x", "", " y" + about), False),
                                  ("Bash command", (" ls", frame, about, " │ x", "", note), False),
                                  ("Bash command", (" Tool use", frame, about, " │ x", "", note), False),  # its text, no title
                                  ("Edit file", (" x", frame, about, " │ x", "", note), False)):
            raw = pane(self.high(100, *rows, sub=(" srv — Runit Tool: (MCP)",)).replace("Bash command", title)
                       .replace(frame + "\n\n Do", " Do"))
            p = JAP.parse_screen(raw)
            self.assertIs(JAP._condition(raw, p["top"], p["blanks"]) is not None, seen, (title, rows))

    def test_a_dialog_that_opened_in_a_higher_pane(self):
        raw = self.high(60, " echo a")
        for height, seen in ((27, False), (28, True), (45, True)):
            shown = pane(raw, height)
            p = JAP.parse_screen(shown)
            self.assertIs(JAP._condition(shown, p["top"], p["blanks"]) is not None, seen, height)
        # the empty row is the first of the screen: tmux can compare it; without one there is nothing to compare
        for text in (self.high(60, " echo a", above=("● text",)), self.high(60, " echo a", sub=(" Popis",), end=())):
            shown = pane(text, 20)
            p = JAP.parse_screen(shown)
            self.assertIsNotNone(JAP._condition(shown, p["top"], p["blanks"]))

    def test_the_pointer_never_goes_to_what_is_no_answer(self):
        self.dialog("ask", lambda p: redraw(new("dlg_ask1"), p), 4)
        d, why = JAP.read_dialog(self.m, TARGET)
        self.assertIsNone(why)
        self.assertEqual(JAP._move_to(self.m, d, 4, lambda s: None), (None, None))
        self.assertIsNotNone(JAP._move_to(self.m, d, 3, lambda s: None)[1])

    def test_the_same_dialog_with_the_pointer_moved_right_before_enter_gets_nothing(self):
        moved = lambda p: redraw(fixture("perm-always.txt"), 3)  # noqa: E731
        self.assertEqual(self.swapped(("if-shell", 1), "approve", moved), (JAP.CHANGED, []))

    def test_when_tmux_does_not_say_it_is_not_known(self):
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        dt = self.dt
        self.m.tmux = lambda args: (124, "") if args[0] == "if-shell" else dt(args)
        with mock.patch.object(JAP, "CONFIRM_S", 0):
            self.assertIn("Nevím, jestli to", self.approve_and_run()[-1]["message"])


@unittest.skipUnless(TM.TMUX and sys.platform.startswith("linux"), "needs tmux")
class PressTmuxTest(unittest.TestCase):
    """`_press` in a real (private) tmux: the key comes only over the very screen."""

    def setUp(self):
        td = tempfile.TemporaryDirectory(prefix="jarvis-press-")
        self.addCleanup(td.cleanup)
        self.root = td.name
        self.sock = os.path.join(self.root, "sock")
        self.wrap = os.path.join(self.root, "tmux")
        with open(self.wrap, "w") as f:
            f.write(f"#!/bin/sh\nunset TMUX TMUX_PANE\nexec '{TM.TMUX}' -S '{self.sock}' -f /dev/null \"$@\"\n")
        os.chmod(self.wrap, 0o755)
        self.addCleanup(lambda: self.t("kill-server"))
        self.n = 0

    def t(self, *args):
        return M.run_tmux(self.wrap, args)

    def tmux(self, args):
        return self.t(*args)

    def show(self, text, width, height=45):
        """(the pane, its screen) of a program that draws `text` and keeps the keys it gets."""
        self.n += 1
        body, self.got = (os.path.join(self.root, f"{x}{self.n}") for x in ("body", "keys"))
        with open(body, "w", encoding="utf-8") as f:
            f.write(text.rstrip("\n"))
        rc, out = self.t("new-session", "-d", "-P", "-F", "#{pane_id}", "-x", str(width), "-y", str(height),
                         f"stty -echo -icanon; cat '{body}'; exec cat > '{self.got}'")
        self.assertEqual(rc, 0)
        pane, want = out.strip(), J.screen_lines(text.rstrip("\n"))[-1]
        for _ in range(100):
            raw = self.t("capture-pane", "-p", "-e", "-t", pane)[1]
            if want in J.screen_lines(raw) and os.path.exists(self.got):
                return pane, raw
            time.sleep(0.05)
        self.fail(raw)

    def keys(self):
        time.sleep(0.2)
        with open(self.got, "rb") as f:
            return f.read()

    def test_every_dialog_is_found_as_it_is_drawn(self):
        dirs = {"claude-2.1.358": 100, "session-names": 50}
        for d, width in dirs.items():
            for name in sorted(os.listdir(os.path.join(FIX, d))):
                raw = fixture(f"{d}/{name}")
                # dlg_write_withheld is refused before any key: too big for one condition
                if not JAP.parse_screen(raw) or name == "dlg_write_withheld.ansi":
                    continue
                pane, shown = self.show(raw, width)
                p = JAP.parse_screen(shown)
                self.assertIs(JAP._press(self, pane, shown, p["top"], "Enter"), True, name)
                self.assertEqual(self.keys(), b"\n", name)

    def test_a_key_of_a_client_since_the_look_stops_the_press(self):
        pane, raw = self.show(fixture("claude-2.1.358/trust.ansi"), 100)
        top, now = JAP._trust_top(raw), JAP._touched(self, pane)
        self.assertRegex(now, r"^\d+$")
        self.assertIs(JAP._press(self, pane, raw, top, "Down", touched=str(int(now) - 1)), False)
        self.assertEqual(self.keys(), b"")
        self.assertIs(JAP._press(self, pane, raw, top, "Down", touched=now), True)
        self.assertEqual(self.keys(), b"\x1b[B")
        self.assertIsNone(JAP._touched(self, "%999"))

    def test_no_key_over_a_dialog_with_another_row(self):
        """F7 kolo 2: every row, at its place; the first screen was read, the pane shows the second."""
        high = LastLookTest.high
        ls, wrapped = (" echo a",), (" Popis", " dva")
        low = [(f"{h} rows, opened higher", (ls, {}), ((" echo a", " rm -rf ~"), {"sub": wrapped, "end": ()}), h) for h in (17, 20, 27)]
        for what, (a, ka), (b, kb), height in [(*t, 45) for t in LastLookTest.TWINS] + low:
            _, raw = self.show(high(100, *a, **ka), 100, height)
            p = JAP.parse_screen(raw)
            target, other = self.show(high(100, *b, **kb), 100, height)
            q = JAP.parse_screen(other)
            self.assertEqual((p["top"], raw.count("\n")), (q["top"], other.count("\n")), what)
            self.assertIn("rm -rf ~", q["content"], what)
            self.assertIs(JAP._press(self, target, raw, p["top"], "Enter", p["blanks"]), False, what)
            self.assertEqual(self.keys(), b"", what)
        # an empty row tmux can compare (the first of the screen) is compared
        a = high(100, " echo a", "", " echo b", sub=(" Popis",), above=("● text",), end=())
        target, raw = self.show(a, 100)
        p = JAP.parse_screen(raw)
        self.assertEqual(len(p["blanks"]), 1)
        self.assertIs(JAP._press(self, target, raw, p["top"], "Enter", p["blanks"]), True)
        self.assertEqual(self.keys(), b"\n")
        target, _ = self.show(a.replace("echo a\n\n", "echo a\n rm -rf ~\n"), 100)
        self.assertIs(JAP._press(self, target, raw, p["top"], "Enter", p["blanks"]), False)
        # nor over a screen whose rule is gone
        target, _ = self.show(a.replace("─" * 100, "─" * 99), 100)
        self.assertIs(JAP._press(self, target, raw, p["top"], "Enter", p["blanks"]), False)
        self.assertEqual(self.keys(), b"")

    def test_a_permission_of_an_mcp_tool_in_a_narrow_pane(self):
        with_args, without = new("uzke_50x45_mcp"), new("uzke_50x26_mcp_noarg")
        frame, about, note = "╌" * 50, " About the srv — Runit Tool:", " │ This tool: srv — Runit"
        for raw, height in ((with_args, 45), (without, 26)):
            for key, got in (("Enter", b"\n"), ("Escape", b"\x1b")):
                target, shown = self.show(raw, 50, height)
                p = JAP.parse_screen(shown)
                self.assertIs(JAP._press(self, target, shown, p["top"], key, p["blanks"]), True)
                self.assertEqual(self.keys(), got)
        # another call of the tool takes its place: more rows, or another one, down to the same question
        plain = "\n".join(J.screen_rows(with_args))
        args = f' a: "jedna"\n b: "dva"\n{frame}\n{about}'
        self.assertIn(args, plain)
        others = [plain.replace(args, a) for a in (
            f' a: "jedna"\n b: "rm"\n{frame}\n{about}', f' a: "jedna"\n b: "dva"\n c: "rm"\n{frame}\n{about}',
            f' a: "jedna"\n{frame}\n{about}')]
        others += ["\n" + others[1], others[1].split("\n", 1)[1]]  # its top one row lower or higher
        # its arguments copy the note, its own notes are shorter
        others.append(plain.replace(args, f' a: "jedna"\n b: "dva"\n   │ rm\n   │{about}').replace("\n\n" + note, f"\n{frame}\n{note}"))
        _, shown = self.show(with_args, 50)
        p = JAP.parse_screen(shown)
        for other in others:
            self.assertNotEqual(other, plain)
            target, _ = self.show(other, 50)
            self.assertIs(JAP._press(self, target, shown, p["top"], "Enter", p["blanks"]), False, other)
            self.assertEqual(self.keys(), b"")

    def test_odd_blanks_at_the_end_of_a_row(self):
        raw = new("dlg_ask1")
        for c in BlankTest.ODD:
            target, shown = self.show(raw.replace("Klidna", "Klidna" + c).replace("tlacitko?", "tlacitko?" + c), 100)
            p = JAP.parse_screen(shown)
            self.assertIs(JAP._press(self, target, shown, p["top"], "Enter", p["blanks"]), True, repr(c))

    def test_the_longest_condition_tmux_takes(self):
        target, _ = self.show("x", 80)
        for size, want in ((JAP.CONDITION_MAX, True), (17000, None)):  # above it tmux says nothing at all
            half = "x" * ((size - len("#{==:,}")) // 2)
            with mock.patch.object(JAP, "_condition", lambda *a, h=half: "#{==:" + h + "," + h + "}"):
                self.assertIs(JAP._press(self, target, "", 0, "Escape"), want, size)
        with mock.patch.object(JAP, "_condition", lambda *a: None):
            self.assertIs(JAP._press(self, target, "", 0, "Enter"), False)
        self.assertEqual(self.keys(), b"\x1b")

    def test_any_character_and_no_other_screen(self):
        cmd = " │ a{1,2} $HOME #{pid} #S,b} 100% [x] (y)* ?\\d ^| `z` \"q\" 'w' ##{a} %1 žluť\u00a0会🚀 ~;"
        text = "\n".join(["─" * 200, " Bash command", cmd, " Do you want to proceed?", " ❯ 1. Yes", "   2. No", " esc to cancel;"])
        pane, raw = self.show(text, 200)
        self.assertIs(JAP._press(self, pane, raw, 0, "Escape"), True)
        self.assertEqual(self.keys(), b"\x1b")
        for a, b in ((" ❯ 1. Yes\n   2. No", "   1. Yes\n ❯ 2. No"), (" Bash", "Bash"), ("$HOME #", "$HOME  #"), ("(y)", "(z)"), ("a{1", "aa{1"),
                     (" Bash command\n", " Bash command\n\n"), ("cancel;", "cancel")):
            other = raw.replace(a, b, 1)
            self.assertNotEqual(other, raw)
            self.assertIs(JAP._press(self, pane, other, 0, "Enter"), False, (a, b))
        self.t("copy-mode", "-t", pane)
        self.assertIs(JAP._press(self, pane, raw, 0, "Enter"), False)
        self.assertEqual(self.keys(), b"\x1b")
        self.assertIs(JAP._press(self, "%999", raw, 0, "Enter"), False)  # no such pane


class ShowTest(Base):
    def test_show_is_data_with_the_options(self):
        rc, out, err = self.run_cli("show", TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn(M.DATA_NOTE, out)
        self.assertIn("1. «Yes»", out)
        self.assertIn("ls /tmp/x", out)

    def test_never_a_system_dialog_or_prod(self):
        self.fx.append_events(ev_line("work", TARGET, self.fx.clock.ms, 200))  # no open perm/ask any more
        rc, _, err = self.run_cli("show", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nečeká", err)
        with mock.patch.object(M, "HIGH_IMPACT", re.compile("jarvis-test")):
            rc, _, err = self.run_cli("show", TARGET)
        self.assertIn("Tohle schval v aplikaci", err)


class FlowTest(Base):
    def test_propose_ano_then_exactly_enter_on_yes(self):
        rc, out, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("jarvis-test chce povolení: Bash", out)
        self.assertIn("Schválit?", out)
        self.assertEqual(self.keys(), [])
        recs = self.approve_and_run()
        self.assertEqual(self.dt.answered, 1)
        self.assertEqual(self.keys(), ["Enter"])
        self.assertEqual(recs[0]["state"], "done")
        self.assertTrue(recs[0]["message"].startswith("Schváleno: jarvis-test může Bash"))

    def test_f6a_ano_to_a_permission_and_to_a_question_of_claude_2_1_357(self):
        self.dt.screen = lambda p: perm_357([" ls /tmp/x"], p)
        rc, out, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Bash ls /tmp/x. Schválit?", out)
        recs = self.approve_and_run()
        self.assertEqual((self.keys(), self.dt.answered, recs[0]["state"]), (["Enter"], 1, "done"))
        self.setUp()
        self.ms += 1000
        self.dialog("ask", ask_357, 3)
        self.assertEqual(self.run_cli("propose", TARGET, "--option", "3")[0], 2)  # "Type something else"
        rc, out, err = self.run_cli("propose", TARGET, "--option", "2")
        self.assertEqual(rc, 0, err)
        self.approve_and_run()
        self.assertEqual((self.keys(), self.dt.answered), (["Down", "Enter"], 2))
        for kw in (dict(head="Ask  Databáze   Fronta   Submit"), dict(box="[ ] ")):
            self.setUp()
            self.ms += 1000
            self.dialog("ask", lambda p, kw=kw: ask_357(p, **kw), 3)
            self.assertEqual((self.run_cli("propose", TARGET, "--option", "1")[0], self.keys()), (2, []), kw)

    def test_a_changed_dialog_is_never_answered(self):
        self.run_cli("propose", TARGET)
        self.dt.screen = lambda p: redraw(fixture("perm-always.txt").replace("ls /tmp/x", "rm -rf ~"), p)
        recs = self.approve_and_run()
        self.assertEqual(self.keys(), [])
        self.assertEqual((recs[0]["state"], recs[0]["message"]), ("failed", JAP.CHANGED))

    def test_never_while_lukas_types_into_it(self):
        self.run_cli("propose", TARGET)
        self.tp.activity.append(self.fx.clock.ms // 1000)
        recs = self.approve_and_run()
        self.assertEqual(self.keys(), [])
        self.assertEqual(recs[0]["state"], "failed")

    def test_no_ano_or_ano_after_12_h_does_nothing(self):
        self.run_cli("propose", TARGET)
        self.assertEqual(self.approve_and_run("co dělá korvetta?"), [])
        self.assertEqual(self.approve_and_run("ne"), [])
        self.assertEqual(self.pending(), [])
        self.prompt()
        self.run_cli("propose", TARGET)
        self.fx.clock.advance(12 * 3600 + 1)
        self.assertEqual(self.approve_and_run(), [])
        self.assertEqual(self.keys(), [])

    def test_one_proposal_at_a_time(self):
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        self.second_dialog()
        rc, _, err = self.run_cli("propose", OTHER)
        self.assertEqual(rc, 2)
        self.assertIn("už čeká jiný návrh", err)

    def test_named_is_still_a_proposal_that_waits_for_ano(self):
        # rev-f5e HIGH (lead): even "u jarvis-test schval" only proposes; Lukáš hears the code's sentence first
        self.prompt_named()
        rc, out, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.keys(), [])
        self.assertIn("Řekni Lukášovi doslova", out)
        self.approve_and_run()
        self.assertEqual(self.keys(), ["Enter"])

    def test_a_quoted_yes_above_the_dialog_is_no_focus(self):
        self.dialog("perm", lambda p: "❯ 1. Yes\n" + perm_edit(p), 3, "Edit: src/app.py")
        self.dt.pointer = 2
        self.run_cli("propose", TARGET)
        recs = self.approve_and_run()
        self.assertEqual(self.keys(), [])
        self.assertEqual(recs[0]["message"], JAP.CHANGED)

    def prompt_named(self):
        # status.json is what the hook names sessions from; give it the target as a short name
        st = {"v": 1, "gen": 1, "at": self.fx.clock.ms, "d_heartbeat": self.fx.clock.ms,
              "sessions": {TARGET: {"name": TARGET, "short": "jarvis-test", "alias": "jarvis-test"}}}
        J.atomic_write(self.env.path("status.json"), json.dumps(st))
        self.lukas_says("u jarvis-test schval")

    def test_deny_is_escape(self):
        self.run_cli("propose", TARGET, "--deny")
        recs = self.approve_and_run()
        self.assertEqual((self.keys(), self.dt.answered), (["Escape"], "deny"))
        self.assertTrue(recs[0]["message"].startswith("Zamítnuto"))

    def test_never_a_persistent_choice(self):
        self.dialog("perm", perm_edit, 3, "Edit: src/app.py")
        rc, _, err = self.run_cli("propose", TARGET, "--option", "2")
        self.assertEqual(rc, 2)
        self.dt.pointer = 2  # the focus on "Yes, allow all edits": Enter would pick it, so nothing goes (stale)
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        recs = self.approve_and_run()
        self.assertEqual(self.keys(), [])
        self.assertEqual(recs[0]["message"], JAP.CHANGED)

    def test_the_apps_live_screen_always_and_auto_mode_never(self):
        raw = fixture("perm-always.txt")
        self.dialog("perm", lambda p: redraw(raw, p), 4, "Bash: ls /tmp/x")
        d = JAP.parse_screen(raw)
        self.assertEqual([o["label"][:28] for o in d["options"]][1:3],
                         ["Yes, and always allow access", "Yes, and switch to auto mode"])
        for n in ("2", "3"):
            self.assertEqual(self.run_cli("propose", TARGET, "--option", n)[0], 2)
        self.assertEqual(self.run_cli("propose", TARGET)[0], 0)
        self.approve_and_run()
        self.assertEqual((self.keys(), self.dt.answered), (["Enter"], 1))


class Round4Test(Base):
    """Kontrolní review F5e: a long command goes to the app; a bare "ano" counts only after Jarvis said the code's
    sentence word for word."""

    def test_the_live_long_command_joins_its_cut_words_and_goes_to_the_app(self):
        p = JAP.parse_screen(fixture("perm-bash.ansi"))
        self.assertIn("36f14f6a0352/scratchpad", p["content"])        # cut mid-word: no blank
        self.assertIn("tail -1; cd /home/uzivo", p["content"])        # wrapped at a blank: one blank
        self.dialog("perm", lambda q: redraw(fixture("perm-bash.ansi"), q), 2, "Bash: rm")
        for argv in (("show", TARGET), ("propose", TARGET)):
            rc, _, err = self.run_cli(*argv)
            self.assertEqual(rc, 2, argv)
            self.assertIn("Řekni Lukášovi doslova: „" + JAP.go_to_app(TARGET, "perm", "long"), err)
        self.assertEqual(self.pending(), [])
        self.lukas_says("ano")
        self.assertEqual(self.keys(), [])

    def test_ano_after_other_words_is_not_taken_the_proposal_waits(self):
        self.run_cli("propose", TARGET)
        self.say("Pane, jarvis-test chce něco spustit. Ano?")
        recs = self.approve_and_run(said=False)
        self.assertEqual((recs, self.keys()), ([], []))
        p = self.pending()
        self.assertEqual(len(p), 1)
        items, _ = JO.digest_items(self.env, 0, self.fx.clock.ms)
        self.assertIn("Přečti Lukášovi větu návrhu doslova a zeptej se znovu", JO.ops_line(items[-1]))
        recs = self.approve_and_run()  # now he read it
        self.assertEqual(self.keys(), ["Enter"])
        self.assertEqual(recs[0]["state"], "done")

    def test_r1125_p5_potvrd_to_still_needs_the_sentence_word_for_word(self):
        self.run_cli("propose", TARGET)
        self.say("Pane, jarvis-test chce něco spustit. Ano?")
        recs = self.approve_and_run("potvrd to", said=False)
        self.assertEqual((recs, self.keys()), ([], []))
        self.assertEqual(len(self.pending()), 1)
        recs = self.approve_and_run("Potvrď to.")  # now he read it
        self.assertEqual(self.keys(), ["Enter"])
        self.assertEqual(recs[0]["state"], "done")

    def test_no_transcript_is_no_approval(self):
        self.run_cli("propose", TARGET)
        st = self.fx.state
        os.replace(os.path.join(st, "last-prompt"), os.path.join(st, "last-prompt.prev"))
        self.fx.clock.advance(1)
        self.m.prompt_seen({"hook_event_name": "UserPromptSubmit", "prompt": "ano"}, self.fx.clock.ms)
        self.assertEqual([r["state"] for r in self.ops().all()], ["proposed"])


class Round5Test(Base):
    """Kolo 5: the whole command in the sentence; a refused "ano" is told to Lukáš once; only the turn before it."""

    CMD = ("cd /home/u/projekt && git stash list && git log --oneline -5 && ls -la build dist && du -sh node_modules "
           "&& find . -name '*.tmp' -delete && echo hotovo && rm -rf ~/projekt")

    def long_perm(self, pointer=1):
        words, rows, row = self.CMD.split(" "), [], ""
        for w in words:
            if len(" │ " + row + " " + w) > 76:
                rows.append(row)
                row = w
            else:
                row = (row + " " + w).strip()
        rows.append(row)
        return "\n".join([RULE, " Bash command", " Run shell command"] + [f" │ {r}" for r in rows]
                         + [" Do you want to proceed?", f" {'❯' if pointer == 1 else ' '} 1. Yes",
                            f" {'❯' if pointer == 2 else ' '} 2. No", " Esc to cancel · Tab to amend"])

    def test_the_sentence_carries_the_whole_command(self):
        self.assertEqual(len(self.CMD), 171)
        self.dialog("perm", self.long_perm, 2, "Bash: …")
        rc, out, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 0, err)
        title = self.pending()[0]["title"]
        self.assertTrue(title.endswith("rm -rf ~/projekt. Schválit?"), title)
        self.assertIn(self.CMD, title)

    def alerts(self):
        try:
            with open(self.env.alerts_path) as f:
                return [a for a in map(JA.parse_alert, f) if a and "id" in a]
        except FileNotFoundError:
            return []

    def test_a_refused_ano_is_told_to_lukas_once(self):
        open(os.path.join(self.fx.state, JA.WAKE_OFF), "w").close()
        w = JA.AlertWorker(self.env, mail=self.m, presence=lambda: None)
        w.tick([], {}, self.fold(), self.fx.clock.ms, JARVIS)
        self.run_cli("propose", TARGET)
        for _ in range(2):
            self.say("Pane, jarvis-test chce něco spustit. Ano?")
            self.approve_and_run(said=False)
            self.fx.clock.advance(1)
            w.tick([], {}, self.fold(), self.fx.clock.ms, JARVIS)
        js = [(a["kind"], a["text"], a["name"]) for a in self.alerts()]
        self.assertEqual(js, [("jsay", JA.UNREAD_TEXT["unsaid"], TARGET)])
        self.assertEqual(self.keys(), [])

    def tr(self, *entries):
        self.jarvis_tr = self.fx.transcript("/home/u/jarvis", f"{11:08x}-0000-4000-8000-000000000000", list(entries))

    def ano(self):
        st = self.fx.state
        try:
            os.replace(os.path.join(st, "last-prompt"), os.path.join(st, "last-prompt.prev"))
        except FileNotFoundError:
            pass
        self.fx.clock.advance(1)
        self.m.prompt_seen({"hook_event_name": "UserPromptSubmit", "prompt": "ano",
                            "transcript_path": self.jarvis_tr}, self.fx.clock.ms)
        return [r["state"] for r in self.ops().all()]

    def test_only_the_turn_right_before_the_ano_counts(self):
        self.run_cli("propose", TARGET)
        title = self.pending()[0]["title"]
        # he said it in an earlier turn; the last turn (after "a co dál?") has no text at all
        self.tr(user("ukaž"), assistant(title), user("a co dál?"), {"type": "assistant", "message": {
            "role": "assistant", "content": [{"type": "tool_use", "id": "t", "name": "Bash", "input": {}}]}})
        self.assertEqual(self.ano(), ["proposed"])
        # the "ano" already in the transcript: the turn before it counts
        self.tr(user("ukaž"), assistant("Pane, " + title), user("ano"))
        self.assertEqual(self.ano(), ["approved"])


class QuestionTest(Base):
    def setUp(self):
        super().setUp()
        self.ms += 1000
        self.dialog("ask", lambda p: redraw(fixture("ask-single.ansi"), p), 5, "xxx [a, b, c]")

    # ---- r1125 P4: "X se ptá" carries the AskUserQuestion's question, read from its dialog
    Q_HEAD = "xxxxxx xx: xxxxx xx xxxxx xxxxxx"

    def test_r1125_p4_ask_question_reads_the_dialog(self):
        q = JAP.ask_question(self.m, TARGET)
        self.assertTrue(q.startswith(self.Q_HEAD), q)
        self.assertTrue(q.endswith("?"), q)
        self.assertEqual(self.keys(), [])  # read only

    def test_r1125_p4_the_wake_carries_it_escaped_and_capped(self):
        w = JA.AlertWorker(self.env, mail=self.m)
        sessions = {TARGET: {"attention": {"kind": "ask", "text": "xxx [a, b, c]", "since": self.ms}}}
        d = w.block_data(TARGET, "ask", sessions)
        self.assertTrue(d.startswith(self.Q_HEAD), d)
        self.assertLessEqual(len(d), J.QUESTION_MAX)
        self.assertEqual(d, J.safe_text(d, J.QUESTION_MAX))

    def test_r1125_p4_the_delta_carries_it(self):
        s = {"name": TARGET, "short": "jarvis-test", "state": "waiting",
             "attention": {"kind": "ask", "text": "xxx [a, b, c]", "since": self.ms}}
        with mock.patch.object(cr_digest, "_mail_for", lambda env: self.m):
            it = cr_digest.item(s, "ask", self.fx.clock.ms, self.env)
        self.assertTrue(it["text"].startswith(self.Q_HEAD), it["text"])
        self.assertIn(f"se ptá «{self.Q_HEAD}", cr_digest.line_of(it))

    def test_r1125_p4_without_a_readable_dialog_the_hooks_text_stays(self):
        self.dt.screen = lambda p: TM.screen()  # the dialog is not on the screen (any more)
        self.assertIsNone(JAP.ask_question(self.m, TARGET))
        w = JA.AlertWorker(self.env, mail=self.m)
        sessions = {TARGET: {"attention": {"kind": "ask", "text": "xxx [a, b, c]", "since": self.ms}}}
        self.assertEqual(w.block_data(TARGET, "ask", sessions), "xxx (a, b, c)")

    def test_the_recommended_option_by_default_and_option_n(self):
        rc, out, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("doporučená možnost 1", out)
        self.ops().decide(self.pending()[0]["id"], False, "app:t")  # Lukáš said no to it in the app
        self.assertEqual(self.run_cli("propose", TARGET, "--option", "3")[0], 0)
        self.approve_and_run()
        self.assertEqual(self.keys(), ["Down", "Down", "Enter"])
        self.assertEqual(self.dt.answered, 3)

    def test_the_number_lukas_said_is_in_the_sentence_when_it_differs(self):
        self.lukas_says("moje práce, zvol dvojku")
        rc, out, err = self.run_cli("propose", TARGET, "--option", "3")
        self.assertEqual(rc, 0, err)
        self.assertIn("možnost 3:", out)
        self.assertIn("(ve tvé zprávě: 2)", out)

    def test_hands_on_the_pane_mid_way_stop_the_arrows(self):
        self.run_cli("propose", TARGET, "--option", "3")
        orig = self.dt.__call__

        def typing(args):
            r = orig(args)
            if args[0] == "send-keys" and args[-1] == "Down":
                self.tp.activity[:] = [self.fx.clock.ms // 1000]  # Lukáš starts typing into it
            return r
        self.m.tmux = typing
        recs = self.approve_and_run()
        self.assertEqual(self.keys(), ["Down"])
        self.assertEqual(recs[0]["state"], "failed")

    def test_never_type_something_or_chat(self):
        for n in ("4", "5"):
            self.assertEqual(self.run_cli("propose", TARGET, "--option", n)[0], 2)

    def test_never_an_option_with_always_or_auto_mode(self):
        labels = ["Postgres (Recommended)", "Always allow migrations", "Switch to auto mode", "Type something."]
        screen = "\n".join([RULE, " ☐ Databáze", "", "Kterou databázi?"]
                           + [f"  {i}. {l}" for i, l in enumerate(labels, 1)] + [RULE, "  5. Chat about this",
                                                                                "Enter to select · ↑/↓ to navigate · Esc to cancel"])
        self.dialog("ask", lambda p: redraw(screen, p), 5)
        for n in ("2", "3"):
            self.assertEqual(self.run_cli("propose", TARGET, "--option", n)[0], 2, n)
        self.assertEqual(self.run_cli("propose", TARGET, "--option", "1")[0], 0)

    def test_tabs_and_multiselect_go_to_the_app(self):
        for screen in (ask_tabs, ask_multi):
            self.dialog("ask", lambda p, s=screen: s(), 4)
            for argv in ((), ("--option", "1")):
                rc, _, err = self.run_cli("propose", TARGET, *argv)
                self.assertEqual(rc, 2, argv)
                self.assertIn("aplikaci", err)

    def test_a_dialog_that_changes_while_the_pointer_moves_gets_no_enter(self):
        self.run_cli("propose", TARGET, "--option", "3")
        base = self.dt.screen
        self.dt.screen = lambda p: base(p) if p == 1 else base(p).replace("Type something.", "Type anything.")
        recs = self.approve_and_run()
        self.assertNotIn("Enter", self.keys())
        self.assertEqual((recs[0]["state"], recs[0]["message"]), ("failed", JAP.CHANGED))


class AlertTest(Base):
    def test_the_outcome_is_a_jsay_in_the_codes_words(self):
        open(os.path.join(self.fx.state, JA.WAKE_OFF), "w").close()
        w = JA.AlertWorker(self.env, mail=self.m, presence=lambda: None)
        w.tick([], {}, self.fold(), self.fx.clock.ms, JARVIS)
        self.fx.clock.advance(1)
        self.run_cli("propose", TARGET)
        self.approve_and_run()
        self.fx.clock.advance(1)
        w.tick([], {}, self.fold(), self.fx.clock.ms, JARVIS)
        with open(self.env.alerts_path) as f:
            js = [a for a in map(JA.parse_alert, f) if a and a.get("kind") == "jsay"]
        self.assertEqual(len(js), 1)
        self.assertTrue(js[0]["text"].startswith("Schváleno: jarvis-test"))
        self.assertEqual(js[0]["name"], TARGET)


class RelayTextTest(Base):
    def test_jask_shows_the_codes_sentence_not_jarvis_words(self):
        import test_jarvis_active as TAC
        t = TAC.RelayTest("test_jask_for_a_quiet_batch_with_one_proposal")
        t.setUp()
        try:
            t.perm()
            t.tick()
            t.lukas_says(t.submitted())
            p = JO.Ops(t.env, mail=t.m).propose("approve", TARGET, "jarvis-test chce povolení: Bash ls. Schválit?", "",
                                                {}, t.m.wake_prompt(t.fx.clock.ms)["id"], t.fx.clock.ms)
            t.answer("Pane, jarvis-test chce smazat úplně všechno. Ano?")
            a = t.alerts()
            self.assertEqual([x["kind"] for x in a], ["jblockask"])
            self.assertEqual(a[0]["text"], p["title"])
        finally:
            t.doCleanups()


class WakeTest(Base):
    def test_after_a_wake_one_proposal_and_it_needs_ano(self):
        os.makedirs(self.env.path("wakes"), exist_ok=True)
        wid = "w-20261111T120000-abcd"
        with open(self.env.path("wakes", wid + ".json"), "w") as f:
            f.write("{}")
        self.lukas_says(f"[jarvis wake {wid}] 1 událost · cr-digest wake {wid}")
        rc, out, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.keys(), [])
        self.approve_and_run()
        self.assertEqual(self.keys(), ["Enter"])


class TrustTmux:
    """In-memory tmux for sessions on the folder-trust dialog: per pane a focus (1 = No, exit: the default, checked
    live; 2 = Yes, I trust this folder), Down/Up move it, End puts it on Yes, Enter answers (Yes: the dialog goes; No: claude exits)."""

    FIXTURE, FOLDER = "trust.ansi", "/home/user"

    def __init__(self, base, screens):
        self.base, self.screens = base, screens  # pane -> (path)
        self.focus = {p: 1 for p in screens}
        self.state = {p: "open" for p in screens}
        self.calls = base.calls
        self.deaf = set()  # drops every key

    def __getattr__(self, k):
        return getattr(self.base, k)

    def screen(self, pane):
        raw = fixture(self.FIXTURE).replace(self.FOLDER, self.screens[pane])
        if self.focus[pane] == 2:
            raw = raw.replace("❯", " ").replace("  Yes, I trust this", "❯ Yes, I trust this")
        return raw

    def __call__(self, args):
        pane = args[args.index("-t") + 1] if "-t" in args else None
        if pane in self.screens and self.state[pane] == "open":
            if args[0] == "capture-pane":
                self.base.calls.append(list(args))
                return 0, self.screen(pane)
            if args[0] == "if-shell":
                key = guarded_key(args, self.screen(pane), self.base(["display-message", "-p", "-t", pane, "#{session_activity}"])[1].strip())
                for k in (key or "").split():
                    self(["send-keys", "-t", pane, k])
                return 0, "sent\n" if key else ""
            if args[0] == "send-keys":
                self.base.calls.append(list(args))
                k = args[-1]
                if pane in self.deaf:
                    return 0, ""
                if k in ("Down", "Up"):  # the list goes round
                    self.focus[pane] = 3 - self.focus[pane]
                elif k == "End":
                    self.focus[pane] = 2
                elif k == "Enter":
                    self.state[pane] = "trusted" if self.focus[pane] == 2 else "exited"
                    if self.state[pane] == "exited":
                        self.base.fx.procs.pop(self.base.panes[pane].pid, None)
                return 0, ""
        if pane in self.screens and args[0] == "capture-pane":
            return 0, TM.screen()
        return self.base(args)


class Trust358Tmux(TrustTmux):
    """The same dialog as Claude 2.1.358 draws it (F6b)."""

    def screen(self, pane):
        raw = J._ANSI.sub("", fixture("trust-358.ansi")).replace("/home/user", self.screens[pane])
        if self.focus[pane] == 1:
            return raw
        return raw.replace("❯ No, exit", "  No, exit").replace("  Yes, I trust", "❯ Yes, I trust")


class TrustTest(Base):
    NAMES = ("claude-server-~-yolo", "claude-server-~-yolo--home", "claude-server-~-yolo--etc",
             "claude-server-~-yolo--sub")

    def setUp(self):
        super().setUp()
        fx = self.fx
        home = fx.home
        # the claudes below (procStart 7000 ticks and more) started 10 minutes ago
        boot = mock.patch.object(J, "_boot_ms", lambda: fx.clock.ms - 10 * MIN - 70000)
        boot.start()
        self.addCleanup(boot.stop)
        paths = {"%20": home, "%21": home, "%22": "/etc", "%23": os.path.join(home, "sub")}
        sessions = {}
        for i, (name, pane) in enumerate(zip(self.NAMES, paths)):
            pp, pid = 400 + 10 * i, 401 + 10 * i
            fx.pane(pane, pp, name)
            self.tm.add(TM.Pane(name, pane, pp, pid))
            fx.ptable.update({pp: (1, "bash"), pid: (pp, "claude")})
            fx.procs[pid] = str(7000 + i)
            fx.cwds[pid] = paths[pane]  # the claude runs in the folder its dialog names
            sessions[name] = {"name": name, "short": J.short_name(name), "state": "waiting",
                              "waitingFor": J.TRUST_CZ, "noRegistry": True}
        self.tt = TrustTmux(self.tm, paths)
        self.m.tmux = self.tt
        J.atomic_write(self.env.path("status.json"), json.dumps(
            {"v": 1, "gen": 1, "at": fx.clock.ms, "d_heartbeat": fx.clock.ms, "sessions": sessions}))

    def test_the_live_screen_its_folder_and_the_fingerprint(self):
        path, text = JAP.trust_screen(fixture("trust.ansi"))
        self.assertEqual(path, "/home/user")
        self.assertNotIn("❯", text)
        tr, why = JAP.read_trust(self.m, self.NAMES[0])
        self.assertIsNone(why)
        self.assertEqual(tr.path, self.fx.home)
        rc, out, err = self.run_cli("show", self.NAMES[0])
        self.assertEqual(rc, 0, err)
        self.assertIn("dialog důvěry ke složce", out)

    def test_one_session_down_check_enter(self):
        rc, out, err = self.run_cli("propose", self.NAMES[0])
        self.assertEqual(rc, 0, err)
        self.assertIn(f"čeká na důvěru ke složce {self.fx.home}. Potvrdit?", out)
        self.assertEqual(self.keys(), [])
        recs = self.approve_and_run()
        self.assertEqual(self.keys(), ["Down", "End", "Enter"])
        self.assertEqual(self.tt.state["%20"], "trusted")
        self.assertTrue(recs[0]["message"].startswith("Potvrzena důvěra ke složce"))

    def test_f6b_the_dialog_of_claude_2_1_358_is_read_and_confirmed(self):
        path, text = JAP.trust_screen(fixture("trust-358.ansi"))
        self.assertEqual(path, "/home/user")
        self.assertNotIn("❯", text)
        wrapped, _ = JAP.trust_screen(fixture("trust-358-wrap.ansi"))
        self.assertTrue(wrapped.startswith("/home/user/velmi-dlouha-slozka"), wrapped)
        self.assertNotRegex(wrapped, r"[│\s]")
        narrow = J._ANSI.sub("", fixture("trust-358.ansi")).replace(" Learn more: https://code.claude.com/docs/en/permissions", "")
        self.assertEqual(JAP.trust_screen(narrow), (path, text))  # a narrow window leaves the address out
        self.tt = self.m.tmux = Trust358Tmux(self.tm, self.tt.screens)
        rc, out, err = self.run_cli("propose", self.NAMES[0])
        self.assertEqual(rc, 0, err)
        self.approve_and_run()
        self.assertEqual(self.keys(), ["Down", "End", "Enter"])
        self.assertEqual(self.tt.state["%20"], "trusted")

    def test_f7_a_trust_dialog_swapped_right_before_enter(self):
        self.assertEqual(self.run_cli("propose", self.NAMES[0])[0], 0)

        def tmux(args):
            if args[0] == "if-shell" or args[-1] == "Enter":
                self.tt.screens["%20"] = "/etc"
            return self.tt(args)
        self.m.tmux = tmux
        self.assertIn("dialog se změnil", self.approve_and_run()[-1]["message"])
        self.assertEqual(self.keys(), [])

    def confirm(self, tmux=None, name=0, **kw):
        """(ok, message) of execute_trust on a dialog read before `tmux` took over."""
        self.m.tmux = self.tt
        tr, why = JAP.read_trust(self.m, self.NAMES[name])
        self.assertIsNone(why)
        self.tm.calls.clear()
        self.m.tmux = tmux or self.tt
        return JAP.execute_trust(self.m, [tr.item()], sleep=kw.pop("sleep", lambda s: None), **kw)

    def test_all_keys_go_in_one_piece_wherever_the_focus_is(self):
        for focus, keys in ((1, ["Down", "End", "Enter"]), (2, ["End", "Enter"])):
            self.tt.state["%20"], self.tt.focus["%20"] = "open", focus
            self.assertTrue(self.confirm()[0])
            self.assertEqual((self.keys(), self.tt.state["%20"]), (keys, "trusted"))
            self.assertEqual(len([c for c in self.tm.calls if c[0] == "if-shell"] or [1]), 1)

    def test_his_arrow_not_drawn_yet_cannot_end_claude(self):
        for focus in (1, 2):  # what the screen still shows
            self.tt.state["%20"], self.tt.focus["%20"] = "open", focus

            def tmux(args):
                if args[0] == "if-shell":  # claude has his arrow already, tmux compares the old screen
                    key = guarded_key(args, self.tt.screen("%20"), "0")
                    self.tt.focus["%20"] = 3 - focus
                    for k in key.split():
                        self.tt(["send-keys", "-t", "%20", k])
                    return 0, "sent"
                return self.tt(args)
            self.assertTrue(self.confirm(tmux)[0])
            self.assertEqual(self.tt.state["%20"], "trusted", focus)

    def test_keys_wait_for_a_second_look_at_the_same_screen(self):
        slept = []

        def sleep(s):
            slept.append(s)
            if len(slept) == 1:
                self.assertEqual(self.keys(), [])
        self.assertTrue(self.confirm(sleep=sleep)[0])
        self.assertGreaterEqual(slept[0], 0.4)
        self.tt.state["%20"], self.tt.focus["%20"] = "open", 1

        def moved(s):
            self.tt.focus["%20"] = 2
        ok, msg = self.confirm(sleep=moved)
        self.assertEqual((ok, self.keys()), (False, []))
        self.assertIn("dialog se změnil", msg)

    def test_no_key_when_yes_is_not_the_last_option(self):
        no, yes = "No, exit", "Yes, I trust this folder"

        def tmux(args):
            rc, out = self.tt(args)
            if args[0] == "capture-pane":
                out = J._ANSI.sub("", out).replace(no, "@").replace(yes, no).replace("@", yes)
                self.assertTrue(J.trust_dialog(out))
            return rc, out
        for focus in (1, 2):
            self.tt.state["%20"], self.tt.focus["%20"], sent = "open", focus, set()
            ok, msg = self.confirm(tmux, sent=sent)
            self.assertEqual((ok, self.keys(), sent), (False, [], set()))
            self.assertIn("poslední volba není Yes", msg)

    def test_a_footer_the_width_wraps_is_no_option(self):
        screen = self.tt.screen
        self.tt.screen = lambda p: re.sub("confirm · (?=[Ee]sc)", "confirm ·\n ", J._ANSI.sub("", screen(p)))
        self.assertIn("confirm ·\n", self.tt.screen("%20"))
        self.assertEqual((self.confirm()[0], self.tt.state["%20"]), (True, "trusted"))

    def test_an_ended_claude_is_not_called_confirmed(self):
        def tmux(args):
            if args[0] == "if-shell":
                self.tt.focus["%20"] = 1
                self.tt(["send-keys", "-t", "%20", "Enter"])
                return 0, "sent"
            return self.tt(args)
        ok, msg = self.confirm(tmux)
        self.assertEqual((ok, "claude skončil" in msg), (False, True), msg)
        # the process ends a moment after its dialog
        self.tt.state["%20"], self.tt.focus["%20"] = "open", 1
        pid = self.tm.panes["%20"].pid
        self.fx.procs[pid] = "7000"

        def tmux(args):
            if args[0] == "if-shell":
                self.tt.state["%20"] = "exited"
                return 0, "sent"
            return self.tt(args)
        ok, msg = self.confirm(tmux, sleep=lambda s: self.tt.state["%20"] == "exited" and self.fx.procs.pop(pid, None))
        self.assertEqual((ok, "claude skončil" in msg), (False, True), msg)

    def test_the_wait_for_claude_ends_with_the_time_there_is(self):
        self.tt.deaf.add("%20")
        t = [0.0]

        def sleep(s):
            t[0] += s
        for room, most in ((9.0, JAP.CONFIRM_S), (1.0, 1.0), (0.0, 0.0)):
            t[0] = 0.0
            with mock.patch.object(JAP.time, "monotonic", lambda: t[0]):
                ok, msg = self.confirm(sleep=sleep, room=lambda: room)
            self.assertIn("nevím", msg)
            self.assertTrue(most <= t[0] - JAP.SETTLE_S <= most + JAP.POLL_S, (room, t))

    def test_he_types_or_holds_it_between_the_two_looks(self):
        """`touched` is read before the look at his hands, and a hold file counts like hands."""
        order = []

        def tmux(args):
            order.append("touched" if args[-1] == "#{session_activity}" else args[0])
            return self.tt(args)
        self.confirm(tmux)
        self.assertLess(order.index("touched"), order.index("list-clients"))
        self.tt.state["%20"], self.tt.focus["%20"] = "open", 1
        os.makedirs(self.env.path("hold"), exist_ok=True)
        open(os.path.join(self.env.path("hold"), J.safe_name(self.NAMES[0], 200)), "w").close()
        self.assertEqual((self.confirm()[0], self.keys()), (False, []))

    def test_f7_a_trust_dialog_tmux_cannot_compare_goes_to_the_app(self):
        whole = self.tt.screen
        row = next(l for l in J.screen_rows(whole("%20")) if self.tt.screens["%20"] in l)
        self.tt.screen = lambda p: row + "\n" + "─" * 100 + "\n" + whole(p)
        rc, _, err = self.run_cli("propose", self.NAMES[0])
        self.assertEqual((rc, "schval to v aplikaci" in err), (2, True), err)
        self.tt.screen = lambda p: "─" * 100 + "\ntext\ntext\n" + whole(p)  # above the dialog's own rule: not compared
        self.assertEqual(self.run_cli("propose", self.NAMES[0])[0], 0)

    def test_a_dead_session_never_shows_its_neighbours_dialog(self):
        del self.tm.panes["%20"]  # F5k: NAMES[1..3] live on, their names start with this one's
        tr, why = JAP.read_trust(self.m, self.NAMES[0])
        self.assertIsNone(tr)
        self.assertIsInstance(why, JAP.NotTrust)
        self.assertIsNotNone(JAP.read_trust(self.m, self.NAMES[1])[0])

    def test_a_dialog_that_drops_the_keys_is_not_called_confirmed(self):
        self.tt.deaf.add("%20")
        self.run_cli("propose", self.NAMES[0])
        with mock.patch.object(JAP, "CONFIRM_S", 0.3):
            recs = self.approve_and_run()
        self.assertEqual(self.tt.state["%20"], "open")
        self.assertIn("nevím, jestli to prošlo", recs[0]["message"])

    def test_a_folder_outside_home_never(self):
        rc, _, err = self.run_cli("propose", self.NAMES[2])
        self.assertEqual(rc, 2)
        self.assertIn("mimo tvůj domov", err)

    def test_trust_all_takes_only_the_same_folder_and_skips_what_changed(self):
        rc, out, err = self.run_cli("propose", "--trust-all", self.fx.home)
        self.assertEqual(rc, 0, err)
        self.assertIn("2 sessions čeká na důvěru ke složce", out)
        self.assertIn(": ~, home. Potvrdit všem?", out)  # their short names; the /etc one never joins
        self.assertNotIn("etc", out.split("„")[1])
        # the second one's claude restarted meanwhile: another pid under its pane
        self.fx.ptable.pop(411)
        self.fx.ptable[412] = (410, "claude")
        self.fx.procs[412] = "9999"
        self.fx.cwds[412] = self.fx.home  # the same folder: only the fingerprint (pid, procStart) tells it apart
        recs = self.approve_and_run()
        self.assertEqual(self.tt.state["%20"], "trusted")
        self.assertEqual(self.tt.state["%21"], "open")
        self.assertIn("Přeskočeno: home (dialog se změnil)", recs[0]["message"])

    def test_f9_only_the_folders_the_sentence_names_are_approved(self):
        import jarvisalert as JA
        whole = JAP.trust_sentence([JAP.read_trust(self.m, n)[0] for n in self.NAMES[:2]])
        with mock.patch.object(JA, "TEXT_MAX", len(whole) - 1):
            rc, out, err = self.run_cli("propose", "--trust-all", self.fx.home)
        self.assertEqual(rc, 0, err)
        rec = self.ops().all()[-1]
        self.assertEqual([i["name"] for i in rec["args"]["items"]], [self.NAMES[0]])
        self.assertLess(len(rec["title"]), len(whole))

    def test_never_while_lukas_types_into_it(self):
        self.run_cli("propose", self.NAMES[0])
        self.tm.panes["%20"].activity.append(self.fx.clock.ms // 1000)
        recs = self.approve_and_run()
        self.assertEqual(self.keys(), [])
        self.assertIn("někdo do ní píše", recs[0]["message"])

    def test_the_folder_must_be_the_claudes_own_cwd(self):
        self.fx.cwds[401] = os.path.join(self.fx.home, "jinde")
        rc, _, err = self.run_cli("propose", self.NAMES[0])
        self.assertEqual(rc, 2)
        self.assertIn("nesedí se složkou, ve které claude běží", err)

    def test_never_prod(self):
        with mock.patch.object(M, "HIGH_IMPACT", re.compile("yolo--home")):
            rc, _, err = self.run_cli("propose", self.NAMES[1])
        self.assertEqual(rc, 2)
        self.assertIn("Tohle schval v aplikaci", err)


def perm_wrapped(cols, cmd="cd /home/u/projekt && git stash list && git log --oneline -5 && ls -la build dist"):
    """One Bash permission as Claude draws it in a pane `cols` wide: the command cut at the box, the footer wrapped."""
    room, foot = cols - 4, " Esc to cancel · Tab to amend · ctrl+e to explain"
    rows = [cmd[i:i + room] for i in range(0, len(cmd), room)]
    return "\n".join(["─" * cols, " Bash command"] + [" │ " + r for r in rows]
                     + [" Do you want to proceed?", " ❯ 1. Yes", "   2. No"]
                     + [foot[i:i + cols] for i in range(0, len(foot), cols)])


class Trust358Test(TrustTest):
    """F5m: every rule of TrustTest on the trust dialog of Claude 2.1.358."""

    def setUp(self):
        super().setUp()
        self.tt.FIXTURE, self.tt.FOLDER = "claude-2.1.358/trust.ansi", "/home/uzivo/projekt"

    def test_the_live_screen_its_folder_and_the_fingerprint(self):
        (path, text), down = JAP.trust_screen(new("trust")), JAP.trust_screen(new("trust_down"))
        self.assertEqual(path, "/home/uzivo/projekt")
        self.assertEqual((path, text), down)  # the pointer alone changes nothing
        self.assertTrue(JAP.trust_focus(new("trust"), J.TRUST_NO) and JAP.trust_focus(new("trust_down"), J.TRUST_YES))
        self.assertFalse(JAP.trust_focus(new("trust"), J.TRUST_YES) or JAP.trust_focus(new("trust_down"), J.TRUST_NO))

    def test_a_folder_the_width_wraps_is_read_whole_or_refused(self):
        raw = bare("trust")
        self.assertEqual(JAP.trust_screen(raw.replace("uzivo/pro", "uzivo/\n pro"))[0], "/home/uzivo/projekt")
        self.tt.screens["%20"] = self.fx.home + "\n /jinde"  # it names another folder than the claude's own
        rc, _, err = self.run_cli("propose", self.NAMES[0])
        self.assertEqual(rc, 2)
        self.assertIn("nesedí se složkou", err)
        self.tt.screens["%20"] = "…/projekt"
        rc, _, err = self.run_cli("propose", self.NAMES[0])
        self.assertEqual(rc, 2)
        self.assertIn(J.DIALOG_CZ, err)

    def test_a_focus_quoted_above_the_dialog_is_no_focus(self):
        orig = self.tt.screen
        self.tt.screen = lambda pane: "$ cat a.txt\n ❯ Yes, I trust this folder\n" + orig(pane)
        self.assertFalse(JAP.trust_focus(self.tt.screen("%20"), J.TRUST_YES))
        self.run_cli("propose", self.NAMES[0])
        self.approve_and_run()
        self.assertEqual(self.keys(), ["Down", "End", "Enter"])  # not those of a focus on Yes

    def test_a_wrapped_heading_is_not_gone(self):
        tr, _ = JAP.read_trust(self.m, self.NAMES[0])
        orig = self.tt.screen
        self.tt.screen = lambda pane: re.sub(r"\x1b\[[0-9;]*m", "", orig(pane)).replace("Trust this", "Trust\n this")
        self.assertIsNone(JAP._trust_stands(self.m, tr.item(), {}))


class RepositoryTrustTest(TrustTest):
    """The dialog of a claude below the top of a git repository asks for the whole repository."""

    def setUp(self):
        super().setUp()
        self.tt.FIXTURE, self.tt.FOLDER = "claude-2.1.358/trust_repo.ansi", "/home/uzivo/projekt"
        self.top, self.sub = os.path.join(self.fx.home, "repo"), os.path.join(self.fx.home, "repo", "a", "b")
        os.makedirs(self.sub)
        self.git(self.top)
        self.stand(self.top, self.sub)

    def git(self, top):
        os.makedirs(os.path.join(top, ".git"))
        open(os.path.join(top, ".git", "HEAD"), "w").close()

    def stand(self, shown, cwd, folder=None, name=None):
        self.tt.screens["%20"], self.fx.cwds[401] = shown, cwd
        self.fx.write_manifest([{"tmuxSessionName": name or self.NAMES[0], "folder": folder or cwd}])

    def why(self):
        tr, why = JAP.read_trust(self.m, self.NAMES[0])
        return why if tr is None else None

    def test_repository_is_read_and_confirmed(self):
        tr, why = JAP.read_trust(self.m, self.NAMES[0])
        self.assertIsNone(why)
        self.assertEqual((tr.path, tr.folder), (self.top, os.path.realpath(self.sub)))
        self.assertTrue(self.confirm()[0])
        self.assertEqual(self.tt.state["%20"], "trusted")

    def test_repository_only_its_own_git_top_and_the_folder_of_the_session(self):
        home = self.fx.home
        other, inner = os.path.join(home, "jiny"), os.path.join(self.top, "a")
        os.makedirs(other)
        self.git(other)
        self.stand(other, self.sub)
        self.assertIn("nesedí se složkou", self.why())                 # the top of another repository
        self.stand(self.top, self.sub, folder=self.top)
        self.assertIn("není složka té session", self.why())            # claude runs elsewhere than the app started it
        self.stand(self.top, self.sub, name="claude-server-jina")
        self.assertIn("není složka té session", self.why())            # not in the manifest
        self.fx.cwds.pop(401)
        self.assertIsNotNone(self.why())
        self.git(inner)
        self.stand(self.top, self.sub)
        self.assertIn("nesedí se složkou", self.why())                 # another repository lies in between
        self.stand(inner, self.sub)
        self.assertIsNone(self.why())
        os.unlink(os.path.join(inner, ".git", "HEAD"))
        self.assertIn("nesedí se složkou", self.why())                 # no repository at all
        wt = os.path.join(home, "strom")
        os.makedirs(wt)
        with open(os.path.join(wt, ".git"), "w") as f:
            f.write(f"gitdir: {self.top}/.git/worktrees/strom\n")
        for shown in (self.top, wt):
            self.stand(shown, wt)
            self.assertIn("nesedí se složkou", self.why())             # a worktree
        self.assertEqual(self.keys(), [])

    def test_repository_never_home_nor_a_high_impact_name(self):
        self.git(self.fx.home)
        d = os.path.join(self.fx.home, "bez")
        os.makedirs(d)
        self.stand(self.fx.home, d)
        self.assertIn("celý tvůj domov", self.why())
        for top, sub in (("web-PROD", "a"), ("web", "x-PROD")):
            top = os.path.join(self.fx.home, top)
            os.makedirs(os.path.join(top, sub))
            self.git(top)
            self.stand(top, os.path.join(top, sub))
            self.assertIn("PROD", self.why())
        self.stand("/etc", "/etc")
        self.assertIn("mimo tvůj domov", self.why())

    def test_repository_heading_over_the_options_of_a_folder_is_no_dialog(self):
        raw = bare("trust_repo")
        self.assertTrue(J.trust_dialog(raw))
        self.assertFalse(J.trust_dialog(raw.replace("I trust this repository", "I trust this folder")))
        self.assertFalse(J.trust_dialog(raw.replace("Trust this repository?", "Trust this folder?")))


for _n in [n for n in dir(TrustTest) if n.startswith("test_")]:
    setattr(RepositoryTrustTest, _n, None)


class StandingTest(Base):
    """F5g B1: an approval stands as long as its dialog does; Lukáš's "ano" counts only right after its sentence."""

    def propose(self, *argv):
        rc, out, err = self.run_cli("propose", *(argv or (TARGET,)))
        self.assertEqual(rc, 0, err)
        return self.pending()[-1]

    def says(self, text, prompt, ago_s=0):
        """Jarvis's last answer was `text`, `ago_s` ago; then Lukáš's prompt. Returns the states of the actions."""
        self.jarvis_tr = self.fx.transcript("/home/u/jarvis", f"{11:08x}-0000-4000-8000-000000000000", [
            user("ukaž"), assistant(text, ts=TM.ts(self.fx.clock.ms - int(ago_s * 1000)))])
        st = self.fx.state
        if os.path.exists(os.path.join(st, "last-prompt")):
            os.replace(os.path.join(st, "last-prompt"), os.path.join(st, "last-prompt.prev"))
        self.m.prompt_seen({"hook_event_name": "UserPromptSubmit", "prompt": prompt,
                            "transcript_path": self.jarvis_tr}, self.fx.clock.ms)
        return [r["state"] for r in self.ops().all()]

    def reason(self):
        e = self.ops().ledger()[-1]
        return e["ev"], e.get("reason")

    def later(self, hours):
        self.fx.clock.advance(hours * 3600)

    def alert(self, kind, text):
        with open(self.env.alerts_path, "a") as f:
            f.write(JA.alert_line(JA.new_id("a", self.fx.clock.ms), kind, self.fx.clock.ms, text))

    def sweep(self, sessions=None, fold=None, s=31):
        self.fx.clock.advance(s)
        self.ops().sweep(self.fx.clock.ms, sessions, fold)
        return [r["state"] for r in self.ops().all()]

    # ---- what a standing proposal holds
    def test_after_10_min_it_holds_nothing_and_still_works(self):
        p = self.propose()
        self.assertEqual(self.m._pending(), 1)
        self.later(3)
        self.prompt(age_s=900)
        self.assertEqual(self.m._pending(), 0)
        w = JA.AlertWorker(self.env, mail=self.m, presence=lambda: None)
        self.assertIsNone(w.wake_hold(self.fx.clock.ms, JARVIS))
        self.assertEqual(self.says(p["title"], "ano"), ["approved"])
        self.ops().run(p["id"])
        self.assertEqual(self.keys(), ["Enter"])

    def test_12_h_is_the_end_and_the_others_keep_10_min(self):
        self.propose()
        now = self.fx.clock.ms
        for kind in ("open", "close", "restore", "switch"):
            self.ops().propose(kind, OTHER, kind, "", {}, "p-abc", now)
        rec, _ = self.m.send(TARGET, "Pusť testy.")
        self.sweep(s=601, sessions={TARGET: {"attention": {"kind": "perm", "since": self.ms}}})
        self.m.expire(self.fx.clock.ms)
        self.assertEqual({r["kind"]: r["state"] for r in self.ops().all()},
                         dict.fromkeys(("open", "close", "restore", "switch"), "expired") | {"approve": "proposed"})
        approve = lambda _: [r["state"] for r in self.ops().all() if r["kind"] == "approve"]  # noqa: E731
        self.assertEqual(self.m.get(rec["id"])["state"], "dropped")
        live = {TARGET: {"attention": {"kind": "perm", "since": self.ms}}}
        self.assertEqual(approve(self.sweep(live, s=12 * 3600 - 602)), ["proposed"])
        self.assertEqual(approve(self.sweep(live, s=2)), ["expired"])

    # ---- whose "ano" it is
    def test_ano_to_a_fresh_message_sends_it_and_the_approval_stands(self):
        self.propose()
        self.later(3)
        self.prompt()
        rec, why = self.m.send(TARGET, "Pusť testy.")
        self.assertIsNone(why)
        self.assertEqual(self.says(rec["ask"], "ano"), ["proposed"])
        self.assertEqual(self.m.get(rec["id"])["state"], "queued")
        self.assertIsNone(self.pending()[0].get("unreadAt"))

    def test_the_sentence_with_a_message_waiting_too_is_several(self):
        p = self.propose()
        ask = self.m.send(TARGET, "Pusť testy.")[0]["ask"]
        self.assertEqual(self.says(f"{ask} {p['title']}", "ano"), ["proposed"])
        self.assertEqual(self.reason(), ("unread", "several"))
        self.assertEqual(self.says(p["title"], "ano"), ["approved"])  # F10 B: the message was not said, so it is clear
        self.assertEqual([r["state"] for r in self.m.all()], ["proposed"])

    def test_another_question_behind_the_sentence_takes_the_ano(self):
        p = self.propose()
        self.assertEqual(self.says(p["title"] + " A music se ptá na větev. Chcete to?", "ano"), ["proposed"])
        self.assertEqual(self.reason(), ("unread-other", "other"))

    def test_the_sentence_of_a_longer_name_is_not_its_own(self):
        p = self.propose()
        self.assertEqual(self.says("new-" + p["title"], "ano"), ["proposed"])

    def test_the_sentence_may_be_followed_by_ano(self):
        p = self.propose()
        self.assertEqual(self.says("Pane, „" + p["title"] + "“ Ano?", "jo"), ["approved"])

    def test_ano_after_half_an_hour_waits_for_the_sentence_again(self):
        p = self.propose()
        self.later(1)
        self.assertEqual(self.says(p["title"], "ano", ago_s=11 * 60), ["proposed"])
        self.assertEqual(self.reason(), ("unread", "late"))
        self.fx.clock.advance(20)
        self.assertEqual(self.says(p["title"], "ano", ago_s=5), ["approved"])

    def test_a_newer_alert_takes_the_ano_its_own_does_not(self):
        p = self.propose()
        self.alert("done", "před větou")
        self.fx.clock.advance(5)
        said = self.fx.clock.ms
        ago = lambda: (self.fx.clock.ms - said) / 1000  # noqa: E731
        self.fx.clock.advance(5)
        self.alert("jask", JA._cap(p["title"]))
        with open(self.env.alerts_path, "a") as f:
            f.write(f"{JA.PREFIX} hb {self.fx.clock.ms}\n")
        self.alert("jsay", "RAG spadla.")
        self.assertEqual(self.says(p["title"], "ano", ago_s=ago()), ["proposed"])
        self.assertEqual(self.reason(), ("unread", "newer-alert"))
        self.fx.clock.advance(5)
        self.alert("jask", JA._cap(p["title"]))
        for text in JA.UNREAD_TEXT.values():
            self.alert("jsay", text)
        self.assertEqual(self.says(p["title"], "ano", ago_s=ago()), ["approved"])

    def test_an_id_needs_the_sentence_too_and_a_no_next_to_it_never_approves(self):
        p = self.propose()
        self.assertEqual(self.says("Něco jiného.", f"schval {p['id']}"), ["proposed"])
        self.assertEqual(self.reason(), ("unread", "unsaid"))
        self.assertEqual(self.says(p["title"], f"tu {p['id']} ne, díky"), ["proposed"])
        self.assertEqual(self.says(p["title"], f"schval {p['id']}"), ["approved"])

    # ---- F5g kolo 2
    def test_r1_only_the_whole_order_with_the_id_approves(self):
        x = self.propose()["id"]
        for text in (f"co přesně znamená {x}?", f"{x} nedělej", f"{x} to nechceme", f"{x} nepouštěj", f"co udělá {x}?",
                     f"co je {x}?", f"ukaž mi {x}, než rozhodnu", f"{x} ještě ne", f"{x}?", f"ano {x}?",
                     f"ano, ale {x} až večer", f"schval {x} a pushni", f"tu {x} ne, díky", f"neschval {x}",
                     f"schval {x} {x}"):
            self.assertEqual(self.says(self.ops().get(x)["title"], text), ["proposed"], text)
        for text in (x, f"{x}.", f"ano {x}", f"Ano, {x}!", f"schval {x}", f"potvrď {x}", f"pošli {x}", f"proveď {x}",
                     f"{x} ano", f"{x}, schval", f"  {x.upper()}  "):
            x2 = self.propose()["id"]
            self.assertTrue(M.orders_id(text, x), text)
            text = text.replace(x, x2).replace(x.upper(), x2.upper())
            self.says(self.ops().get(x2)["title"], text)
            self.assertEqual(self.ops().get(x2)["state"], "approved", text)
            self.fx.clock.advance(601)
            self.prompt(pid="p-" + x2)

    def test_r1_a_no_with_the_id_or_without_it_rejects(self):
        for i, no in enumerate(("zamítni %s", "%s odmítni", "ne, %s", "%s ne", "Zamítni to!", "odmítni", "zahoď %s")):
            self.fx.clock.advance(1)
            self.prompt(pid=f"p-no{i}")
            p = self.propose()
            self.says(p["title"], no.replace("%s", p["id"]))
            self.assertEqual(self.ops().get(p["id"])["state"], "rejected", no)

    def test_r1_the_other_actions_follow_the_same_rule(self):
        for text, want in (("%s nedělej", "proposed"), ("co je %s?", "proposed"), ("schval %s", "approved")):
            self.fx.clock.advance(1)
            self.prompt(pid="p-o")
            r = self.ops().propose("close", OTHER, "Zavřít RAG.", "", {}, "p-o", self.fx.clock.ms)
            self.says("Zavřít RAG. Ano?", text.replace("%s", r["id"]))
            self.assertEqual(self.ops().get(r["id"])["state"], want, text)
            self.fx.clock.advance(601)

    def worker_on(self, wake=False):
        """An AlertWorker beside the proposal, Lukáš at the computer (1 min of grace)."""
        if not wake:
            open(os.path.join(self.fx.state, JA.WAKE_OFF), "w").close()
        w = JA.AlertWorker(self.env, mail=self.m, presence=lambda: self.fx.clock.ms)
        w.s["cur"] = dict.fromkeys(("mail", "watch", "task", "ops"), self.fx.clock.ms)
        return w

    def ticks(self, w, minutes, kind="perm", since=None, text="Bash: ls /tmp/x", **s):
        me = {"name": JARVIS, "self": True, "state": "idle"}
        for _ in range(minutes):
            self.fx.clock.advance(60)
            w.tick([], {JARVIS: me, TARGET: dict({"name": TARGET, "state": "waiting", "attention": {
                "kind": kind, "text": text, "since": since or self.ms}}, **s)}, self.fold(), self.fx.clock.ms, JARVIS)

    def test_r2_the_block_of_the_very_dialog_never_takes_the_ano(self):
        p = self.propose()
        said, w = self.fx.clock.ms, self.worker_on()
        self.ticks(w, 9)
        self.assertEqual(self.told(), [])  # he is being asked about it right now
        self.ticks(w, 3)
        self.assertEqual(self.told(), [("block", "jarvis-test chce povolení.")])  # cooled, and it still stands
        self.assertEqual(self.says(p["title"], "ano", ago_s=min(599, (self.fx.clock.ms - said) / 1000)), ["approved"])

    def test_r2_the_registrys_name_of_the_dialog_is_the_same_dialog(self):
        self.propose()
        self.ticks(self.worker_on(), 9, kind="waiting", since=self.ms + 500, text="permission prompt")
        self.assertEqual(self.told(), [])

    def test_r2_no_batch_is_made_of_the_dialog_he_is_asked_about(self):
        self.propose()
        w = self.worker_on(wake=True)
        for _ in range(3):
            self.ticks(w, 1)
            self.assertEqual((w.s["wb"], w.s["blocks"][TARGET]["told"]), (None, False))

    def test_r2_another_dialog_or_another_session_is_told(self):
        self.propose()
        self.ticks(self.worker_on(), 3, since=self.ms + 5000)
        self.assertEqual([k for k, _ in self.told()], ["block"])

    def test_r2_a_batch_from_before_the_proposal_does_not_tell_it_either(self):
        w = self.worker_on(wake=True)
        self.tm.panes["%1"].box = "rozepsané"  # the wake cannot go in, its minute runs
        self.prompt(age_s=900)
        self.ticks(w, 1)
        self.assertIsNotNone(w.s["wb"])
        self.prompt()
        self.propose()
        self.ticks(w, 6)
        self.assertEqual((w.s["wb"], self.told()), (None, []))
        self.ticks(w, 12)
        self.assertEqual([k for k, _ in self.told()], ["block"])

    def test_n3_a_block_given_back_is_told_even_when_its_dialog_blinked(self):
        w = self.worker_on(wake=True)
        self.tm.panes["%1"].box = "rozepsané"
        self.prompt(age_s=900)
        self.ticks(w, 1)
        self.prompt()
        self.propose()
        disk = []
        w.persist = lambda: disk.append(json.loads(json.dumps(w.state)))
        while w.s["wb"]:
            self.ticks(w, 1)
        self.assertLess(self.fx.clock.ms - w.s["lastEmit"], JA.REPEAT_MS)
        self.assertIs(disk[-1]["blocks"][TARGET]["told"], False)  # a crash right now loses nothing
        self.fx.clock.advance(5)
        w.tick([], {}, self.fold(), self.fx.clock.ms, JARVIS)  # one picture without the dialog
        self.assertEqual(w.s["blocks"], {})
        self.ticks(w, 15)
        self.assertEqual([k for k, _ in self.told()], ["block"])

    def test_n3_a_jask_about_something_else_is_a_newer_alert(self):
        p = self.propose()
        said = self.fx.clock.ms
        self.fx.clock.advance(5)
        self.alert("jask", "Mám zavřít RAG? Ano?")
        self.fx.clock.advance(5)
        self.assertEqual(self.says(p["title"], "ano", ago_s=(self.fx.clock.ms - said) / 1000), ["proposed"])
        self.assertEqual(self.reason(), ("unread", "newer-alert"))

    def test_r2_a_block_of_another_session_is_a_newer_alert(self):
        p = self.propose()
        said = self.fx.clock.ms
        self.fx.clock.advance(5)
        with open(self.env.alerts_path, "a") as f:
            f.write(JA.alert_line(JA.new_id("a", self.fx.clock.ms), "block", self.fx.clock.ms, "RAG chce povolení.", OTHER))
        self.fx.clock.advance(5)
        self.assertEqual(self.says(p["title"], "ano", ago_s=(self.fx.clock.ms - said) / 1000), ["proposed"])
        self.assertEqual(self.reason(), ("unread", "newer-alert"))

    def asked(self, p, text, ago_s=10):
        """jarvis-d wrote the `jask` with the sentence `ago_s` ago, over a turn of Jarvis's in other words."""
        at = self.fx.clock.ms - ago_s * 1000
        w = JA.AlertWorker(self.env, mail=self.m, presence=lambda: None)
        w._write(at, "jask", text, TARGET)
        w._note_asked(self.ops().get(p["id"]), text, at)

    def test_r5_an_ano_under_the_exact_jask_counts(self):
        p = self.propose()
        self.asked(p, JA._cap(p["title"]))
        self.assertEqual(self.says("Schválím to v testu. Ano?", "ano", ago_s=12), ["approved"])

    def test_r5_but_not_after_another_turn_a_newer_line_or_half_an_hour(self):
        p = self.propose()
        self.asked(p, JA._cap(p["title"]))
        self.assertEqual(self.says("Mám ještě něco?", "ano", ago_s=1), ["proposed"])  # he spoke after the jask
        self.assertEqual(self.reason()[1], "unsaid")
        self.asked(p, JA._cap(p["title"]))
        self.alert("jsay", "RAG spadla.")
        self.assertEqual(self.says("Schválím to. Ano?", "ano", ago_s=12), ["proposed"])
        self.assertEqual(self.reason()[1], "newer-alert")
        self.later(1)
        self.asked(p, JA._cap(p["title"]), ago_s=11 * 60)
        self.assertEqual(self.says("Schválím to. Ano?", "ano", ago_s=31 * 60 + 2), ["proposed"])
        self.assertEqual(self.reason()[1], "late")

    def test_r5_a_cut_sentence_is_not_the_exact_one(self):
        p = self.propose()
        self.asked(p, p["title"][:20] + "…")
        self.assertIsNone(self.ops().get(p["id"]).get("askedAt"))

    def test_r6_lukas_hears_the_true_reason(self):
        w = self.worker_on()

        def told():
            self.fx.clock.advance(1)
            n = len(self.told())
            w.tick([], {}, self.fold(), self.fx.clock.ms, JARVIS)
            return [t for _k, t in self.told()[n:]]

        def fresh(i):
            self.fx.clock.advance(601)
            self.prompt(pid=f"p-r{i}")
            return self.propose()
        self.says(fresh(0)["title"][:-3], "ano")
        self.assertEqual(told(), ["Jarvis návrh neřekl doslova, nic jsem neprovedl. Zeptejte se ho znovu."])
        self.says(fresh(1)["title"], "ano", ago_s=11 * 60)
        self.assertEqual(told(), ["Od návrhu uplynulo moc času, pro jistotu ho přečtu znovu."])
        p = fresh(2)
        self.fx.clock.advance(5)
        self.alert("jsay", "RAG spadla.")
        self.says(p["title"], "ano", ago_s=5)
        self.assertEqual(told(), ["Mezitím přišlo jiné hlášení, pro jistotu návrh přečtu znovu."])
        # the promise is kept by the delta of that very prompt: it holds the sentence and the order to say it
        self.assertIn(f"Přečti Lukášovi větu návrhu doslova a zeptej se znovu: «{p['title']}»", self.digest("delta", "--peek"))
        p = fresh(3)
        ask = self.m.send(TARGET, "Pusť testy.")[0]["ask"]
        self.says(f"{ask} {p['title']}", "ano")
        self.assertEqual(told(), ["Čeká víc návrhů, řekněte prosím, který."])

    def test_r6_an_ano_to_another_question_is_only_in_the_delta(self):
        w = self.worker_on()
        p = self.propose()
        self.later(5)
        self.assertEqual(self.says("Mám ti říct i limity?", "ano"), ["proposed"])
        self.assertEqual(self.says(p["title"] + " A mám říct i limity?", "ano"), ["proposed"])
        self.fx.clock.advance(1)
        w.tick([], {}, self.fold(), self.fx.clock.ms, JARVIS)
        self.assertEqual(self.told(), [])
        items, _ = JO.digest_items(self.env, 0, self.fx.clock.ms)
        self.assertIn("patřilo jiné otázce", JO.ops_line(items[-1]))
        self.assertIn("čeká", JO.ops_say(items[-1]))
        self.says("Schválím to?", f"schval {p['id']}")  # a real refusal after it is still told
        self.assertEqual(self.reason(), ("unread", "unsaid"))

    def test_l4_a_replaced_proposal_is_no_news(self):
        self.propose()
        self.propose(TARGET, "--deny")
        self.assertNotIn("bez Lukášova ano", self.digest("delta", "--peek"))
        self.assertEqual(JO.digest_items(self.env, 0, self.fx.clock.ms)[0], [])

    def test_l5_the_registry_that_moved_on_means_answered(self):
        self.propose()
        for state in ("busy", "idle"):
            s = {"state": state, "stateSince": self.ms + 1}
            args = self.pending()[0]["args"]
            self.assertIs(JAP.stands(self.m, args, {TARGET: s}, self.fold()), False)
            for other in ({"stateSince": self.ms}, {"noRegistry": True}, {"attention": {"kind": "limit", "since": 1}}):
                self.assertIsNot(JAP.stands(self.m, args, {TARGET: dict(s, **other)}, self.fold()), False, other)

    def test_l6_a_refusal_over_the_cap_leaves_the_wake_its_proposal(self):
        for i in range(JO.STAND_MAX):
            self.ops().propose("approve", f"claude-server-s{i}", f"s{i}", "", {}, "p-abc", self.fx.clock.ms)
        w = "w-20261108T120000-abcd"
        with self.assertRaises(JO.Refused):
            self.ops().propose("approve", TARGET, "x", "", {}, w, self.fx.clock.ms)
        self.ops().propose("close", OTHER, "Zavřít.", "", {}, w, self.fx.clock.ms)
        with self.assertRaises(JO.Refused):
            self.ops().propose("close", TARGET, "Zavřít.", "", {}, w, self.fx.clock.ms)

    def test_n3_the_time_of_the_sentence_is_the_last_text_of_the_turn(self):
        p = self.propose()
        now = self.fx.clock.ms
        self.jarvis_tr = self.fx.transcript("/home/u/jarvis", f"{11:08x}-0000-4000-8000-000000000000", [
            user("ukaž"), assistant("Podívám se.", ts=TM.ts(now - 60 * MIN)), assistant(p["title"], ts=TM.ts(now - MIN))])
        self.assertEqual(JO.last_turn(self.jarvis_tr)[1] // 1000, (now - MIN) // 1000)
        self.assertEqual(JO.heard(p, p["title"], self.jarvis_tr)[0], "said")

    def test_f6b_d2_what_lukas_typed_while_jarvis_worked_ends_the_turn_before_it(self):
        p, now = self.propose(), self.fx.clock.ms

        def said(*typed, current="ano"):
            tr = self.fx.transcript("/home/u/jarvis", f"{11:08x}-0000-4000-8000-000000000000", [
                user("ukaž"), assistant(p["title"], ts=TM.ts(now - MIN)), *(queued(t, ts=TM.ts(now - 1000)) for t in typed)])
            return JO.said_last(p["title"], tr, current)[0]
        self.assertTrue(said())
        self.assertFalse(said("a co je s RAG?"))
        self.assertTrue(said("ano"))  # the "ano" itself, already written

    def test_another_prompt_only_cools_it_and_ne_rejects_it(self):
        p = self.propose()
        self.assertEqual(self.says(p["title"], "Co je nového?"), ["proposed"])
        self.assertEqual((self.reason()[0], self.m._pending()), ("parked", 0))
        self.assertEqual(self.says("Nic nového, pane.", "ne"), ["proposed"])  # a no to something else
        for i, no in enumerate(("ne", "Zahoď to!", "zruš", "Neschvaluj to.")):
            self.fx.clock.advance(1)
            self.prompt(pid=f"p-no{i}")
            p = self.propose()
            self.says(p["title"], no)
            self.assertEqual(self.ops().get(p["id"])["state"], "rejected", no)

    def test_a_machines_or_a_foreign_prompt(self):
        self.propose()
        self.lukas_says("[jarvis wake] něco")
        self.assertEqual([r["state"] for r in self.ops().all()], ["proposed"])
        self.m.prompt_seen({"hook_event_name": "jiné"}, self.fx.clock.ms)
        self.assertEqual([r["state"] for r in self.ops().all()], ["dropped"])

    # ---- more proposals
    def test_a_new_one_for_the_same_session_replaces_it(self):
        a = self.propose()
        b = self.propose(TARGET, "--deny")
        self.assertEqual([(r["id"], r["state"], r.get("reason")) for r in self.ops().all()],
                         [(a["id"], "dropped", "superseded"), (b["id"], "proposed", None)])

    def test_another_session_waits_only_while_it_is_hot(self):
        self.propose()
        self.second_dialog()
        self.assertEqual(self.run_cli("propose", OTHER)[0], 2)
        self.fx.clock.advance(601)
        self.prompt()
        self.assertEqual(self.run_cli("propose", OTHER)[0], 0)
        self.assertEqual(len(self.pending()), 2)

    def test_at_most_ten_stand(self):
        for i in range(JO.STAND_MAX):
            self.ops().propose("approve", f"claude-server-s{i}", f"s{i}", "", {}, "p-abc", self.fx.clock.ms)
        self.fx.clock.advance(601)
        self.prompt(pid="p-next")
        rc, _, err = self.run_cli("propose", TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("10 dialogů", err)

    # ---- the dialog
    def test_the_width_of_the_pane_changes_no_fingerprint(self):
        def fp(raw, ms=1):
            return JAP.fingerprint("perm", ms, JAP.parse_screen(raw))
        wide, short = fp(perm_wrapped(200)), fp(perm_wrapped(200, "git stash list"))
        self.assertEqual(fp(perm_wrapped(100)), wide)
        for cols in (100, 80, 60, 40):  # the footer wraps, the command does not
            self.assertEqual(fp(perm_wrapped(cols, "git stash list")), short, cols)
        # F7: a command the width breaks has blanks nobody can tell, so it is another fingerprint: refused
        self.assertEqual(len({fp(perm_wrapped(cols)) for cols in (100, 80, 60, 40)}), 4)
        self.assertEqual(fp(perm_wrapped(60)), fp(perm_wrapped(60)))
        self.assertNotEqual(fp(perm_wrapped(80, "rm -rf ~")), wide)
        self.assertNotEqual(fp(perm_wrapped(100), ms=2), wide)
        a, b = ("echo Esc to cancel; ls", "echo Esc to cancel; rm")  # a quoted footer hides nothing behind it
        self.assertNotEqual(*(JAP.parse_screen(perm_wrapped(80, c))["region"] for c in (a, b)))

    def test_the_width_changes_no_trust_fingerprint(self):
        pane = JAP.Pane(TARGET, "%2", 199, 200, "1")
        text = "Accessing workspace:\n/home/u/projekt\nQuick safety check\nEnter to confirm · Esc to cancel"
        narrow = "Accessing workspace:\n/home/u/pro\njekt\nQuick safety\ncheck\nEnter to confirm · Esc to"
        self.assertEqual(JAP.Trust(TARGET, pane, "/home/u/projekt", text).fp,
                         JAP.Trust(TARGET, pane, "/home/u/pro", narrow + "\ncancel").fp)

    def test_the_event_rotated_out_of_the_file(self):
        J.atomic_write(self.env.path("d-state.json"), json.dumps({"v": 1, "fold": self.fold().s}))
        with open(self.env.events_path, "w") as f:
            f.write(ev_line("stop", OTHER, self.fx.clock.ms, 300))
        self.assertEqual(self.run_cli("show", TARGET)[0], 0)
        p = self.propose()
        self.says(p["title"], "ano")
        self.assertEqual(self.ops().run(p["id"])[0]["state"], "done")
        self.assertEqual(self.keys(), ["Enter"])

    def test_another_claude_in_the_session_gets_no_key(self):
        for key, other in (("pid", 999), ("procStart", "x"), ("sessionId", "x")):
            p = self.propose()
            self.assertIsNotNone(p["args"][key])
            with self.ops().lock():
                p["args"][key] = other
                self.ops().put(p)
            self.says(p["title"], "ano")
            self.assertEqual(self.ops().run(p["id"])[1], JAP.CHANGED, key)
            self.prompt()
        self.assertEqual(self.keys(), [])

    def test_ano_to_a_brief_after_a_restart_is_not_its_ano(self):
        p = self.propose()
        self.later(3)
        st = self.fx.state
        os.replace(os.path.join(st, "last-prompt"), os.path.join(st, "last-prompt.held"))
        self.assertEqual(self.says("Pane, dobré ráno. Mám pokračovat?", "ano"), ["proposed"])
        self.assertEqual(self.reason(), ("unread-other", "other"))
        self.assertEqual(self.says(p["title"], "ano"), ["approved"])

    def test_the_account_may_switch_over_a_standing_one(self):
        import types

        import jarvisacct
        self.propose()
        w = types.SimpleNamespace(s=dict.fromkeys(("request", "verify", "lastSwitch", "lastOkAt", "lastRequestAt"), 0),
                                  mail=self.m, env=self.env, fresh_holds=lambda now: False)

        def hold():
            with mock.patch.object(jarvisacct, "CONVERSATION_MS", 0):
                return jarvisacct.AccountWorker.hold(w, self.fx.clock.ms, {}, JARVIS, self.fold(), False)
        self.assertEqual(hold(), "návrh")
        self.fx.clock.advance(601)
        self.assertEqual(hold(), "neznám jeho konverzaci")  # the check behind the proposals

    # ---- the sweep
    def test_jarvis_d_gives_the_sweep_its_picture_and_its_fold(self):
        import jarvis_d
        d = jarvis_d.Daemon(self.env)
        with mock.patch.object(JO.Ops, "sweep") as s:
            d.tick()
        now, sessions, fold = s.call_args[0]
        self.assertIsInstance(sessions, dict)
        self.assertIs(fold, d.fold)
        self.assertEqual(fold.s[TARGET]["open"]["ms"], self.ms)

    def test_a_dialog_is_read_once_in_30_s_and_only_while_there_is_time(self):
        self.propose()
        reads = lambda: sum(1 for c in self.tm.calls if c[0] == "capture-pane")  # noqa: E731
        n = reads()
        self.sweep(fold=self.fold(), s=29)
        self.assertEqual(reads(), n)
        with mock.patch.object(JO, "STAND_SWEEP_S", 0):
            self.sweep(fold=self.fold(), s=2)
        self.assertEqual(reads(), n)
        self.sweep(fold=self.fold(), s=1)
        self.assertEqual(reads(), n + 1)
        self.sweep(fold=self.fold(), s=29)
        self.assertEqual(reads(), n + 1)

    def test_it_stands_while_nobody_can_tell(self):
        self.propose()
        tmux = self.m.tmux
        self.m.tmux = lambda args: (124, "")
        for _ in range(4):
            self.assertEqual(self.sweep(fold=self.fold()), ["proposed"])
        self.m.tmux = tmux
        self.dt.screen = lambda p: "nic, co by šlo přečíst"
        for _ in range(4):
            self.assertEqual(self.sweep(fold=self.fold()), ["proposed"])
        self.dt.screen = perm_edit
        limit = {TARGET: {"attention": {"kind": "limit", "since": 1}}}
        for _ in range(4):
            self.assertEqual(self.sweep(limit, self.fold()), ["proposed"])

    def test_gone_after_two_readings_in_a_row_and_quietly(self):
        self.propose()
        good = self.dt.screen
        for screen, want in ((perm_edit, "proposed"), (good, "proposed"), (perm_edit, "proposed"),
                             (perm_edit, "expired")):
            self.dt.screen = screen
            self.assertEqual(self.sweep(fold=self.fold()), [want])
        self.assertEqual(self.reason(), ("expired", "gone"))
        items, _ = JO.digest_items(self.env, 0, self.fx.clock.ms)
        self.assertIn("zanikl", JO.ops_line(items[-1]))
        self.assertTrue(JO.ops_say(items[-1]))
        self.assertEqual(self.keys(), [])

    def test_an_answered_or_another_event_or_a_dead_session_is_gone(self):
        for what in ("work", "perm", "dead"):
            self.prompt()
            self.propose()
            self.fx.clock.advance(1)
            sessions = {TARGET: {"state": "dead"}} if what == "dead" else None
            if not sessions:
                self.fx.append_events(ev_line(what, TARGET, self.fx.clock.ms, 200, "Bash: jiný"))
            self.sweep(sessions, self.fold())
            self.assertEqual(self.sweep(sessions, self.fold())[-1], "expired", what)
            self.ms = self.fx.clock.ms
            self.dialog("perm", lambda p: redraw(fixture("perm-always.txt"), p), 4, "Bash: ls /tmp/x")

    def test_the_picture_of_jarvis_d_is_enough_and_no_screen_is_read(self):
        self.propose()
        n = len(self.tm.calls)
        s = {TARGET: {"state": "waiting", "attention": {"kind": "perm", "since": self.ms}}}
        self.assertEqual(self.sweep(s, self.fold()), ["proposed"])
        self.assertEqual(len(self.tm.calls), n)

    def test_the_screen_is_never_read_under_the_lock(self):
        import fcntl
        self.propose()
        real, free = self.m.tmux, []

        def tmux(args):
            with open(os.path.join(self.ops().dir, "ops.lock"), "a+") as f:
                try:
                    fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                    free.append(True)
                except OSError:
                    free.append(False)
            return real(args)
        self.m.tmux = tmux
        self.sweep(fold=self.fold())
        self.assertTrue(free and all(free), free)

    def test_a_decision_during_the_reading_stays(self):
        p = self.propose()
        real = self.m.tmux

        def tmux(args):
            if self.ops().get(p["id"])["state"] == "proposed":
                self.ops().decide(p["id"], False, "app:x")
            return real(args)
        self.m.tmux = tmux
        self.assertEqual(self.sweep(fold=self.fold()), ["rejected"])

    # ---- together with the guard, the seeded cache and the check of an account switch (F5g A2, O1, A3)
    def daemon(self):
        """A new jarvis-d process, as cron starts one, with time for the sweep and the account."""
        import jarvis_d
        d = jarvis_d.Daemon(self.env)
        d.mail.mail.tmux, d.mail.mail.sleep = self.m.tmux, lambda s: None
        return d

    def minutes(self, n):
        for _ in range(n):
            self.daemon().tick()
            self.fx.clock.advance(60)

    def told(self):
        return [(a["kind"], a["text"]) for a in JA.read_alerts(self.env, 0)]

    def test_an_outage_of_jarvis_takes_the_ano_but_never_the_proposal(self):
        import jarvisguard as JG
        open(os.path.join(self.fx.state, JA.WAKE_OFF), "w").close()
        p = self.propose()
        said = self.fx.clock.ms
        self.minutes(3)
        self.fx.registry(JARVIS, 11, "%1", status="waiting", waiting_for="dialog open", status_at=self.fx.clock.ms)
        self.minutes(12)
        self.assertIn(("jblock", JG.TEXT["dialog"]), self.told())
        self.fx.registry(JARVIS, 11, "%1", status="idle", status_at=self.fx.clock.ms)
        self.minutes(4)
        self.assertEqual(self.told()[-1], ("jsay", JG.UP_TEXT))
        ago = (self.fx.clock.ms - said) / 1000
        self.assertEqual(self.says(p["title"], "ano", ago_s=ago), ["proposed"])
        self.assertEqual(self.reason(), ("unread", "late"))
        self.assertEqual(self.says(p["title"], "ano"), ["approved"])  # said again after the outage

    def test_new_runs_of_jarvis_d_keep_it_until_its_dialog_goes(self):
        p = self.propose()
        self.minutes(2)
        with open(self.env.events_path, "w") as f:  # rotated: only the fold of d-state.json knows the dialog now
            f.write(ev_line("stop", OTHER, self.fx.clock.ms, 300))
        self.minutes(3)
        panes, self.fx.panes = self.fx.panes, None  # tmux silent, longer than the last good answer stands in
        self.minutes(5)
        self.fx.panes = panes
        self.minutes(2)
        self.assertEqual(self.ops().get(p["id"])["state"], "proposed")
        self.fx.append_events(ev_line("work", TARGET, self.fx.clock.ms, 200))
        self.dt.open = False
        self.minutes(3)
        rec = self.ops().get(p["id"])
        self.assertEqual((rec["state"], rec["reason"]), ("expired", "gone"))
        self.assertEqual([c for c in self.tm.calls if c[0] == "send-keys" and "%1" not in c], [])  # %1: Jarvis's own wake

    def test_the_proof_of_a_switch_passes_a_hot_proposal_the_next_request_waits(self):
        import jarvisacct as JC
        w = JC.AccountWorker(self.env, {"verify": {"id": "s-1", "from": "x", "to": "default", "since": self.fx.clock.ms,
                                                   "ok": True}}, mail=self.m)
        me = {JARVIS: {"name": JARVIS, "self": True, "state": "idle", "pid": 11, "verified": True, "waitingFor": None,
                       "sessionId": "s", "cfgDir": os.path.join(self.fx.home, ".claude")}}
        self.propose()
        self.assertEqual(w.hold(self.fx.clock.ms, me, JARVIS, self.fold(), False), "probíhá")
        for _ in range(2):
            w.tick(me, JARVIS, self.fx.clock.ms, self.fold(), {})
            self.fx.clock.advance(31)
        self.assertIsNone(w.s["verify"])
        self.assertEqual(w.s["lastSwitch"]["to"], "default")
        w.s["lastSwitch"] = None  # its 2 h are over
        with mock.patch.object(JC, "CONVERSATION_MS", 0):
            self.assertEqual(w.hold(self.fx.clock.ms, me, JARVIS, self.fold(), False), "návrh")
            self.fx.clock.advance(601)
            self.assertIsNone(w.hold(self.fx.clock.ms, me, JARVIS, self.fold(), False))

    # ---- the digest, the older record
    def test_the_brief_and_the_delta_name_the_standing_ones(self):
        p = self.propose()
        self.assertNotIn(p["id"], self.digest("delta", "--peek"))
        self.fx.clock.advance(601)
        for cmd in (("delta", "--peek"), ("brief",)):
            self.assertIn(p["id"] + " (jarvis-test)", self.digest(*cmd), cmd)

    def digest(self, *argv):
        out = io.StringIO()
        cr_digest.main(list(argv), env=self.env, out=out, err=out)
        return out.getvalue()

    def test_a_record_from_before_lives_as_it_did(self):
        def old():
            self.prompt()
            p = self.propose()
            with self.ops().lock():
                for k in ("hotUntil", "saidAt", "checkedAt"):
                    del p[k]
                p["expires"] = p["created"] + JO.PROPOSAL_MS
                self.ops().put(p)
            return p
        p = old()
        self.assertEqual(self.says(p["title"] + " Něco dalšího?", "ano")[-1], "proposed")  # F6b (H8)
        self.assertEqual(self.says(p["title"], "ano")[-1], "approved")
        old()
        self.assertEqual(self.says(p["title"], "co je nového?")[-1], "proposed")  # F10 B
        self.assertEqual(self.ops().ledger(0)[-1]["ev"], "waits")  # not parked as one that stands with its dialog
        self.assertEqual(self.says(p["title"], "ne")[-1], "rejected")
        old()
        self.fx.clock.advance(599)
        self.assertEqual(self.m._pending(), 1)
        self.assertEqual(self.sweep(s=2)[-1], "expired")


class TrustStandsTest(TrustTest):
    """F5g B1: a trust proposal ends when none of its dialogs stands."""

    def test_it_ends_with_its_last_dialog(self):
        self.assertEqual(self.run_cli("propose", "--trust-all", self.fx.home)[0], 0)
        x = self.pending()[0]["id"]

        def sweep():
            self.fx.clock.advance(31)
            self.ops().sweep(self.fx.clock.ms, {}, self.fold())
            return self.ops().get(x)["state"]
        self.assertEqual([sweep(), sweep()], ["proposed"] * 2)
        self.tt.state["%20"] = "trusted"
        self.assertEqual([sweep(), sweep(), sweep()], ["proposed"] * 3)
        self.tt.state["%21"] = "trusted"
        real, self.m.tmux = self.m.tmux, lambda args: (124, "")
        self.assertEqual([sweep(), sweep(), sweep()], ["proposed"] * 3)
        self.m.tmux = real
        self.assertEqual([sweep(), sweep()], ["proposed", "expired"])

    def test_ap4_a_dialog_the_width_wraps_is_not_gone(self):
        self.assertEqual(self.run_cli("propose", self.NAMES[0])[0], 0)
        args = self.pending()[0]["args"]
        real = self.m.tmux
        for raw, want in ((" Accessing work\n space:\n /home/u\n Quick saf\n ety check", None), ("$ ls\n", False)):
            self.m.tmux = lambda a, raw=raw: (0, raw) if a[0] == "capture-pane" else real(a)
            self.assertIs(JAP.stands(self.m, args), want)

    def test_r2_the_trust_dialog_itself_is_not_told_while_he_is_asked(self):
        self.assertEqual(self.run_cli("propose", self.NAMES[0])[0], 0)
        w = JA.AlertWorker(self.env, mail=self.m, presence=lambda: None)
        for text, want in ((J.TRUST_CZ, True), ("dialog open", False)):
            w.s["blocks"] = {self.NAMES[0]: {"kind": "waiting", "since": 1, "sig": "waiting|" + text}}
            self.assertIs(w._asked_now(w._hot_approvals(self.fx.clock.ms), self.NAMES[0]), want)


class StandingMutationTest(unittest.TestCase):
    """F5g B1: (module, class or function, code, mutant, the test that must fail)."""

    MUTANTS = {
        "hot-all": (JO, "Ops", 'if r["state"] == "proposed" and is_hot(r, now))', 'if r["state"] == "proposed")',
                    "StandingTest.test_after_10_min_it_holds_nothing_and_still_works"),
        "stand-10-min": (JO, "Ops", "expires=now + STANDS[kind]", "expires=now + PROPOSAL_MS",
                         "StandingTest.test_after_10_min_it_holds_nothing_and_still_works"),
        "stand-all-kinds": (JO, "Ops", '"expires": now + PROPOSAL_MS, "state": "proposed"',
                            '"expires": now + APPROVE_STAND_MS, "state": "proposed"',
                            "StandingTest.test_12_h_is_the_end_and_the_others_keep_10_min"),
        "candidates-all": (JO, "Hearing", "if self.ended else len(self.fresh)", "if self.ended and False else len(mails) + len(ops)",
                           "StandingTest.test_ano_to_a_fresh_message_sends_it_and_the_approval_stands"),
        "several": (JO, "Ops", "elif not named and waiting != 1:", "elif False:",
                    "StandingTest.test_the_sentence_with_a_message_waiting_too_is_several"),
        "said-anywhere": (JO, "said_last", "before_sentence(text, sentence) is not None", "_spoken(sentence) in _spoken(text)",
                          "StandingTest.test_another_question_behind_the_sentence_takes_the_ano"),
        "longer-name": (JO, "before_sentence", 'return None if head and (head[-1].isalnum() or head[-1] in "-_.~/") '
                        "else head", "return head", "StandingTest.test_the_sentence_of_a_longer_name_is_not_its_own"),
        "late": (JO, "Ops", "elif not 0 <= now - said_at <= YES_MS.get(rec[\"kind\"], YES_MAX_MS):", "elif False:",
                 "StandingTest.test_ano_after_half_an_hour_waits_for_the_sentence_again"),
        "newer-alert": (JO, "Ops", 'elif self.newer_alert(said_at, rec["title"], (rec.get("targets") or ()) if rec["kind"] == "approve" else ()):', "elif False:",
                        "StandingTest.test_a_newer_alert_takes_the_ano_its_own_does_not"),
        "own-jask": (JO, "Ops", 'last["kind"] in ("jask", "jblockask") and', "False and",
                     "StandingTest.test_a_newer_alert_takes_the_ano_its_own_does_not"),
        "unread-note": (JO, "Ops", 'if a["text"] not in JA.UNREAD_TEXT.values() and', "if",
                        "StandingTest.test_a_newer_alert_takes_the_ano_its_own_does_not"),
        "prompt-only": (JO, "Ops", 'said, said_at = heard(rec, rec.get("title"), transcript, prompt)',
                        'said, said_at = rec["prompt"] is not None, now',
                        "StandingTest.test_ano_to_a_brief_after_a_restart_is_not_its_ano"),
        "own-is-hot": (cr_approve, "cmd_propose", "if m._pending() > own:", "if m._pending():",
                       "StandingTest.test_a_new_one_for_the_same_session_replaces_it"),
        "always-read": (JO, "Ops", ">= STAND_CHECK_MS]", ">= 0]",
                        "StandingTest.test_a_dialog_is_read_once_in_30_s_and_only_while_there_is_time"),
        "no-time-limit": (JO, "Ops", "if time.monotonic() >= end:", "if False:",
                          "StandingTest.test_a_dialog_is_read_once_in_30_s_and_only_while_there_is_time"),
        "id-unsaid": (JO, "Ops", "        if not said:\n", "        if not said and not named:\n",
                      "StandingTest.test_an_id_needs_the_sentence_too_and_a_no_next_to_it_never_approves"),
        "id-anywhere": (JO, "Ops", 'named = self.M.orders_id(prompt, rec["id"])', 'named = rec["id"] in prompt',
                        "StandingTest.test_r1_only_the_whole_order_with_the_id_approves"),
        "id-anywhere-ops": (JO, "Ops", 'if self.M.orders_id(prompt, r["id"])}', 'if r["id"] in prompt}',
                            "StandingTest.test_r1_the_other_actions_follow_the_same_rule"),
        "no-id": (JO, "Ops", 'no = words.replace(rec["id"].lower(), " ")', "no = words",
                  "StandingTest.test_r1_a_no_with_the_id_or_without_it_rejects"),
        "no-words": (JO, "NO_RE", "|zamitni|odmitni", "", "StandingTest.test_r1_a_no_with_the_id_or_without_it_rejects"),
        "own-block": (JO, "Ops", 'and not (a["kind"] == "block" and a["name"] in names)', "",
                      "StandingTest.test_r2_the_block_of_the_very_dialog_never_takes_the_ano"),
        "any-block": (JO, "Ops", 'a["kind"] == "block" and a["name"] in names', 'a["kind"] == "block"',
                      "StandingTest.test_r2_a_block_of_another_session_is_a_newer_alert"),
        "hot-block-emit": (JA, "AlertWorker", "if self._asked_now(hot, name):", "if False:",
                           "StandingTest.test_r2_no_batch_is_made_of_the_dialog_he_is_asked_about"),
        "hot-block-template": (JA, "AlertWorker", 'if e["src"] == "block" and self._asked_now(hot, e["name"])]', "if False]",
                               "StandingTest.test_r2_a_batch_from_before_the_proposal_does_not_tell_it_either"),
        "hot-block-lost": (JA, "AlertWorker", """            b["told"] = False
            self.s["recent"].pop(e["name"], None)
            self.s["answered"]""", '            self.s["answered"]',
                           "StandingTest.test_r2_a_batch_from_before_the_proposal_does_not_tell_it_either"),
        "hot-any-dialog": (JA, "AlertWorker", '(b.get("kind"), _i(b.get("since"))) == (ev, ms) or', "True or",
                           "StandingTest.test_r2_another_dialog_or_another_session_is_told"),
        "hot-one-name": (JA, "AlertWorker", """== (ev, ms) or self.same_dialog(
            name, b.get("kind"), _i(b.get("since")), ev, ms)""", "== (ev, ms)",
                         "StandingTest.test_r2_the_registrys_name_of_the_dialog_is_the_same_dialog"),
        "asked-ignored": (JO, "heard", "if at and (0 if rec.get(\"kind\") == \"later\" else 1) <= ms <= at else (None, ms)", "if False else (None, ms)",
                          "StandingTest.test_r5_an_ano_under_the_exact_jask_counts"),
        "asked-for-ever": (JO, "heard", "if at and (0 if rec.get(\"kind\") == \"later\" else 1) <= ms <= at else", "if at else",
                           "StandingTest.test_r5_but_not_after_another_turn_a_newer_line_or_half_an_hour"),
        "asked-cut": (JA, "AlertWorker", 'if all(JO.before_sentence(text, x) is None for x in said if x):',
                      "if False:", "StandingTest.test_r5_a_cut_sentence_is_not_the_exact_one"),
        "reason": (JA, "unread_text", 'UNREAD_TEXT.get(e.get("reason")) or UNREAD_TEXT["unsaid"]', 'UNREAD_TEXT["unsaid"]',
                   "StandingTest.test_r6_lukas_hears_the_true_reason"),
        "other-told": (JO, "Ops", 'why = "unsaid" if named or not other else "other"', 'why = "unsaid"',
                       "StandingTest.test_r6_an_ano_to_another_question_is_only_in_the_delta"),
        "other-counts": (JO, "Ops", 'self.transition(rec, "proposed", ev="unread-other", reason=why)\n            return',
                         'rec["unreadAt"] = now\n            self.transition(rec, "proposed", ev="unread-other", reason=why)\n'
                         "            return", "StandingTest.test_r6_an_ano_to_another_question_is_only_in_the_delta"),
        "superseded-told": (JO, "digest_items", 'e.get("reason") == "superseded"', "False",
                            "StandingTest.test_l4_a_replaced_proposal_is_no_news"),
        "answered-in-tui": (JAP, "stands", 'if s.get("state") in ("busy", "idle") and', "if False and",
                            "StandingTest.test_l5_the_registry_that_moved_on_means_answered"),
        "answered-limit": (JAP, "stands", 'and att.get("kind") != "limit" \\', "\\",
                           "StandingTest.test_l5_the_registry_that_moved_on_means_answered"),
        "answered-no-registry": (JAP, "stands", ' and not s.get("noRegistry")', "",
                                 "StandingTest.test_l5_the_registry_that_moved_on_means_answered"),
        "said-at-first": (JO, "last_turn", 'turns[-1][2] = J._ts_ms(', 'turns[-1][2] = turns[-1][2] or J._ts_ms(',
                          "StandingTest.test_n3_the_time_of_the_sentence_is_the_last_text_of_the_turn"),
        "trust-wrapped": (JAP, "_trust_stands", 'return None if "Accessingworkspace:" in seen or "Trustthisfolder?" in seen else False',
                          "return False", "TrustStandsTest.test_ap4_a_dialog_the_width_wraps_is_not_gone"),
        "trust-any-dialog": (JA, "AlertWorker", 'return b.get("sig") == "waiting|" + J.TRUST_CZ', "return True",
                             "TrustStandsTest.test_r2_the_trust_dialog_itself_is_not_told_while_he_is_asked"),
        "other-prompt-drops": (JO, "Ops", 'self.transition(rec, "proposed", ev="parked")',
                               'self.transition(rec, "dropped", reason="no-yes")',
                               "StandingTest.test_another_prompt_only_cools_it_and_ne_rejects_it"),
        "stays-hot": (JO, "Ops", 'rec["hotUntil"] = now', "pass",
                      "StandingTest.test_another_prompt_only_cools_it_and_ne_rejects_it"),
        "no-is-nothing": (JO, "Ops", "and (said or no != words):", "and False:",
                          "StandingTest.test_another_prompt_only_cools_it_and_ne_rejects_it"),
        "no-to-anything": (JO, "Ops", "and (said or no != words):", "and True:",
                           "StandingTest.test_another_prompt_only_cools_it_and_ne_rejects_it"),
        "no-replace": (JO, "Ops", 'self.transition(r, "dropped", reason="superseded")', "pass",
                       "StandingTest.test_a_new_one_for_the_same_session_replaces_it"),
        "no-max": (JO, "Ops", "if len(old) - len(same) >= STAND_MAX:", "if False:",
                   "StandingTest.test_at_most_ten_stand"),
        "layout": (JAP, "parse_screen", 'region = squash("\\n".join(', 'region = str("\\n".join(',
                   "StandingTest.test_the_width_of_the_pane_changes_no_fingerprint"),
        "footer-first": (JAP, "parse_screen", 's.rfind("Esctocancel")', 's.find("Esctocancel")',
                         "StandingTest.test_the_width_of_the_pane_changes_no_fingerprint"),
        "no-ms": (JAP, "fingerprint", 'f"{ev} {ms}\\n', 'f"{ev}\\n',
                  "StandingTest.test_the_width_of_the_pane_changes_no_fingerprint"),
        "trust-layout": (JAP, "Trust", "squash(text)]", "text]",
                         "StandingTest.test_the_width_changes_no_trust_fingerprint"),
        "no-fold": (JO, "Ops", ", fold=daemon_fold(self.env))", ")",
                    "StandingTest.test_the_event_rotated_out_of_the_file"),
        "no-fold-cli": (cr_approve, "_dialog", "fold or JO.daemon_fold(m.env)", "fold",
                        "StandingTest.test_the_event_rotated_out_of_the_file"),
        "same-claude": (JAP, "execute", "\\\n            or not same_claude(d.target, args):", ":",
                        "StandingTest.test_another_claude_in_the_session_gets_no_key"),
        "unknown-is-gone": (JAP, "stands", "== args.get(\"fp\") if p else None", "== args.get(\"fp\") if p else False",
                            "StandingTest.test_it_stands_while_nobody_can_tell"),
        "tmux-is-gone": (JAP, "stands", "    if isinstance(t, str):\n        return None\n    if not same_claude(t, args):",
                         "    if isinstance(t, str):\n        return False\n    if not same_claude(t, args):",
                         "StandingTest.test_it_stands_while_nobody_can_tell"),
        "limit-is-gone": (JAP, "stands", 'if att.get("kind") == "limit":', "if False:",
                          "StandingTest.test_it_stands_while_nobody_can_tell"),
        "one-reading": (JO, "Ops", ">= GONE_READS", ">= 1",
                        "StandingTest.test_gone_after_two_readings_in_a_row_and_quietly"),
        "not-in-a-row": (JO, "Ops", 'rec["goneReads"] = 0 if seen else', 'rec["goneReads"] = rec.get("goneReads") if '
                         "seen else", "StandingTest.test_gone_after_two_readings_in_a_row_and_quietly"),
        "event": (JAP, "stands", "    if (op.get(\"ev\"), op.get(\"ms\")) != (args.get(\"ev\"), args.get(\"ms\")):",
                  "    if False:", "StandingTest.test_an_answered_or_another_event_or_a_dead_session_is_gone"),
        "dead": (JAP, "stands", '    s = sessions.get(name) or {}\n    if s.get("state") in GONE_STATES:',
                 "    s = sessions.get(name) or {}\n    if False:",
                 "StandingTest.test_an_answered_or_another_event_or_a_dead_session_is_gone"),
        "attention": (JAP, "stands", 'if (att.get("kind"), att.get("since")) ==', "if False and () ==",
                      "StandingTest.test_the_picture_of_jarvis_d_is_enough_and_no_screen_is_read"),
        "under-lock": (JO, "Ops", "        seen = self._watch_dialogs(now, sessions, fold)\n        with self.lock():\n",
                       "        with self.lock():\n            seen = self._watch_dialogs(now, sessions, fold)\n",
                       "StandingTest.test_the_screen_is_never_read_under_the_lock"),
        "legacy": (JO, "standing_kind", 'and rec.get("hotUntil") is not None', "",
                   "StandingTest.test_a_record_from_before_lives_as_it_did"),
        "trust-any": (JAP, "stands", "return True if True in seen else None if None in seen else False",
                      "return all(seen)", "TrustStandsTest.test_it_ends_with_its_last_dialog"),
        "trust-tmux": (JAP, "stands", 'return False if t == "no-claude" else None', "return False",
                       "TrustStandsTest.test_it_ends_with_its_last_dialog"),
    }

    def test_every_rule_fails_its_test_without_it(self):
        TM.run_mutants(self, sys.modules[__name__], self.MUTANTS)


class MutationF7Test(unittest.TestCase):
    MUTANTS = {
        "name-in-dialog": (JAP, "parse_screen", "lines, plain = J.dialog_lines(raw)", "lines, plain = J.screen_lines(raw)",
                           "NamedSessionTest.test_the_dialog_reads_as_without_the_name"),
        "name-in-trust": (J, "trust_lines", "        return None\n    lines = dialog_lines(screen)", "        return None\n    lines = screen_lines(screen)",
                          "NamedSessionTest.test_the_trust_dialog_and_an_unknown_one"),
        "name-in-unknown": (J, "dialog_like", "        return False\n    lines = dialog_lines(screen)", "        return False\n    lines = screen_lines(screen)",
                            "NamedSessionTest.test_the_trust_dialog_and_an_unknown_one"),
        "name-gap": (J, "dialog_lines", "at[-1] - at[-2] <= 2", "True",
                     "NamedSessionTest.test_a_dialog_that_is_not_at_the_bottom_stays_unread"),
        "name-no-gap": (J, "dialog_lines", "at[-1] - at[-2] <= 2", "at[-1] - at[-2] <= 1",
                        "NamedSessionTest.test_the_dialog_reads_as_without_the_name"),
        "name-width": (J, "dialog_lines", "cells(lines[at[-1]]) in {", "True or 0 in {",
                       "NamedSessionTest.test_a_dialog_that_is_not_at_the_bottom_stays_unread"),
        "name-any-row": (J, "NAME_ROW", '"─* \\S.* ─$"', '".*$"',
                         "NamedSessionTest.test_a_dialog_that_is_not_at_the_bottom_stays_unread"),
        "name-over-all": (J, "NAME_ROW", '"─* \\S', '"─+ \\S', "NamedSessionTest.test_the_dialog_reads_as_without_the_name"),
        "cells-wide": (J, "cells", '2 if unicodedata.east_asian_width(c) in "WF" else 1', "1",
                       "NamedSessionTest.test_the_columns_of_a_name"),
        "cells-joined": (J, "cells", "\\u200d.|", "", "NamedSessionTest.test_the_columns_of_a_name"),
        "cells-emoji": (J, "cells", 'text = re.sub(".\\ufe0f"', 're.sub(".\\ufe0f"',
                        "NamedSessionTest.test_the_columns_of_a_name"),
        "no-blanks": (JAP, "fingerprint", "\\n{dialog['exact']}", "", "BlankTest.test_a_blank_makes_another_dialog"),
        "old-fp": (JAP, "fingerprint", "\\n{dialog['exact']}", "", "BlankTest.test_a_proposal_from_before_f7_is_void"),
        "no-width": (JAP, "_exact", "([str(width)] if wrapped else [])", "[]",
                     "BlankTest.test_claudes_own_break_is_never_taken_for_one_of_the_text"),
        "always-width": (JAP, "_exact", "([str(width)] if wrapped else [])", "[str(width)]",
                         "BlankTest.test_a_line_break_of_the_text_alone_holds_at_every_width"),
        "width-once": (JAP, "_exact", "wrapped = wrapped or not row or", "wrapped = not row or",
                       "BlankTest.test_claudes_own_break_is_never_taken_for_one_of_the_text"),
        "empty-row": (JAP, "_exact", "not row or ", "", "BlankTest.test_claudes_own_break_is_never_taken_for_one_of_the_text"),
        "old-blank": (JAP, "_exact", ' + (not row.startswith(" "))', "",
                      "BlankTest.test_claudes_own_break_is_never_taken_for_one_of_the_text"),
        "exact-cells": (JAP, "_exact", "J.cells(indent + prev)", "len(indent + prev)",
                        "BlankTest.test_claudes_own_break_is_never_taken_for_one_of_the_text"),
        "last-look": (JAP, "execute", "if not p or fingerprint(d.ev, d.ms, p) != d.fp or action", "if not p or action",
                      "LastLookTest.test_another_dialog_after_the_first_look_or_right_before_the_key_gets_nothing"),
        "press-blind": (JAP, "execute", 'else "Enter", p["blanks"]) is False:', 'else "Enter", p["blanks"]) == "never":',
                        "LastLookTest.test_the_same_dialog_with_the_pointer_moved_right_before_enter_gets_nothing"),
        "press-no-rows": (JAP, "_condition", "enumerate(rows[top:], top)", "[]",
                          "PressTmuxTest.test_any_character_and_no_other_screen"),
        "press-no-anchor": (JAP, "_condition", '"-#{C/r:^"', '"-#{C/r:"', "PressTmuxTest.test_any_character_and_no_other_screen"),
        "press-no-end": (JAP, "_condition", 'rx + "$}"', 'rx + "}"', "PressTmuxTest.test_any_character_and_no_other_screen"),
        "press-no-mode": (JAP, "_condition", '"#{pane_in_mode}", "0"', '"0", "0"',
                          "PressTmuxTest.test_any_character_and_no_other_screen"),
        "press-escape": (JAP, "_condition", 'r"[#}]"', 'r"[#]"', "PressTmuxTest.test_any_character_and_no_other_screen"),
        "press-regex": (JAP, "_condition", '{}|]"', '{}]"', "PressTmuxTest.test_any_character_and_no_other_screen"),
        "press-unknown": (JAP, "_press", 'out.strip() == "sent" if rc == 0 else None', 'out.strip() == "sent"', "LastLookTest.test_when_tmux_does_not_say_it_is_not_known"),
        "trust-down-alone": (JAP, "TRUST_KEYS", 'False: "Down End Enter"', 'False: "Down Enter"',
                             "TrustTest.test_his_arrow_not_drawn_yet_cannot_end_claude"),
        "trust-enter-alone": (JAP, "TRUST_KEYS", 'True: "End Enter"', 'True: "Enter"',
                              "TrustTest.test_his_arrow_not_drawn_yet_cannot_end_claude"),
        "trust-settle": (JAP, "execute_trust", "sleep(SETTLE_S)", "sleep(0.1)",
                         "TrustTest.test_keys_wait_for_a_second_look_at_the_same_screen"),
        "trust-settle-same": (JAP, "execute_trust", " or J.screen_rows(raw) != J.screen_rows(first)", "",
                              "TrustTest.test_keys_wait_for_a_second_look_at_the_same_screen"),
        "trust-room": (JAP, "execute_trust", "min(CONFIRM_S, room())", "CONFIRM_S",
                       "TrustTest.test_the_wait_for_claude_ends_with_the_time_there_is"),
        "trust-order": (JAP, "execute_trust", "if not J.TRUST_YES.match(", "if False and (",
                        "TrustTest.test_no_key_when_yes_is_not_the_last_option"),
        "trust-order-footer": (JAP, "execute_trust", "[l for l in J.trust_lines(first) if J.TRUST_YES.match(l) or J.TRUST_NO.match(l)][-1]",
                               "[l for l in J.trust_lines(first)[:-1] if l.strip()][-1]", "TrustTest.test_a_footer_the_width_wraps_is_no_option"),
        "trust-alive-pause": (JAP, "_trust_gone", "            sleep(POLL_S)  #", "            pass  #",
                              "TrustTest.test_an_ended_claude_is_not_called_confirmed"),
        "trust-alive": (JAP, "_trust_gone", "return mail.env.proc_start(t.pid) == t.start", "return True",
                        "TrustTest.test_an_ended_claude_is_not_called_confirmed"),
        "repo-manifest": (JAP, "_repository_refusal", " or os.path.realpath(own) != real", "",
                          "RepositoryTrustTest.test_repository_only_its_own_git_top_and_the_folder_of_the_session"),
        "repo-in-manifest": (JAP, "_repository_refusal", "not own or os.path.realpath(own)", "own and os.path.realpath(own)",
                             "RepositoryTrustTest.test_repository_only_its_own_git_top_and_the_folder_of_the_session"),
        "repo-top": (JAP, "_repository_refusal", "at != os.path.realpath(top) or ", "",
                     "RepositoryTrustTest.test_repository_only_its_own_git_top_and_the_folder_of_the_session"),
        "repo-real": (JAP, "_repository_refusal", ' or not os.path.isfile(os.path.join(git, "HEAD"))', "",
                      "RepositoryTrustTest.test_repository_only_its_own_git_top_and_the_folder_of_the_session"),
        "repo-home": (JAP, "_repository_refusal", "if at == os.path.realpath(mail.env.home):", "if False:",
                      "RepositoryTrustTest.test_repository_never_home_nor_a_high_impact_name"),
        "repo-impact": (JAP, "_repository_refusal", "if mail.check_high_impact(real):", "if False:",
                        "RepositoryTrustTest.test_repository_never_home_nor_a_high_impact_name"),
        "repo-noun": (J, "trust_lines", 'if ("repository" in lines[above[head]]) != ("repository" in a + b):', "if False:",
                      "RepositoryTrustTest.test_repository_heading_over_the_options_of_a_folder_is_no_dialog"),
        "trust-press": (JAP, "execute_trust", 'or _press(mail, pane, raw, _trust_top(raw), TRUST_KEYS[trust_focus(raw, J.TRUST_YES)], touched=touched) is False:',
                        'or mail.tmux(["send-keys", "-t", pane, "Enter"]) is False:',
                        "TrustTest.test_f7_a_trust_dialog_swapped_right_before_enter"),
        "name-any-width": (J, "dialog_lines", " if FULL_ROW.match(l)}", "}",
                           "NamedSessionTest.test_a_dialog_that_is_not_at_the_bottom_stays_unread"),
        "odd-offered": (JAP, "read_dialog", ' or p["odd"]', "", "BlankTest.test_a_blank_that_is_no_plain_one_goes_to_the_app"),
        "odd-invisible": (JAP, "ODD_BLANK", "|[\\u061c\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u206f\\u2800\\ufeff]", "", "BlankTest.test_a_blank_that_is_no_plain_one_goes_to_the_app"),
        **{f"odd-{was}": (JAP, "ODD_BLANK", was, by, "BlankTest.test_a_blank_that_is_no_plain_one_goes_to_the_app")
           for was, by in (("\\u2800", ""), ("\\u061c", ""), ("\\u200b-\\u200f", "\\u200b-\\u200e"), ("\\u202a-", ""), ("-\\u202e", ""),
                           ("\\u2060-", ""), ("-\\u206f", ""))},
        "odd-named": (JAP, "parse_screen", 'bool(ODD_NAMED.search(LAYOUT.sub("", "\\n".join(plain[i] for i in rows))))', "False",
                      "BlankTest.test_a_blank_claude_writes_out_goes_to_the_app"),
        "odd-named-broken": (JAP, "parse_screen", 'ODD_NAMED.search(LAYOUT.sub("", ', 'ODD_NAMED.search(str(',
                             "BlankTest.test_a_blank_claude_writes_out_goes_to_the_app"),
        "press-no-blanks": (JAP, "execute", 'else "Enter", p["blanks"]) is False:', 'else "Enter") is False:',
                            "LastLookTest.test_an_empty_row_of_the_command_filled_right_before_the_key_gets_nothing"),
        "asked-empty-row": (JAP, "_asked_rows", "range(text[0], text[-1] + 1)", "text",
                            "LastLookTest.test_a_question_tmux_cannot_compare_goes_to_the_app"),
        "note-counted": (JAP, "_content_rows", "mcp and ", "False and ", "PressTmuxTest.test_a_permission_of_an_mcp_tool_in_a_narrow_pane"),
        "note-no-args": (JAP, "_content_rows", "(low is None or k > low)", "(low is not None and k > low)",
                         "PressTmuxTest.test_a_permission_of_an_mcp_tool_in_a_narrow_pane"),
        "note-in-args": (JAP, "_content_rows", "(low is None or k > low) and ", "",
                         "LastLookTest.test_only_the_blank_row_above_a_note_of_an_mcp_tool_is_the_layouts"),
        "note-any-tool": (JAP, "_content_rows", "mcp and ", "", "LastLookTest.test_only_the_blank_row_above_a_note_of_an_mcp_tool_is_the_layouts"),
        "note-title-anywhere": (JAP, "_content_rows", 'lines[filled[0]].strip() == "Tool use"', 'any(l.strip() == "Tool use" for l in lines)',
                                "LastLookTest.test_only_the_blank_row_above_a_note_of_an_mcp_tool_is_the_layouts"),
        "note-unanchored": (JAP, "_content_rows", "MCP_NOTE_RE.match(", "MCP_NOTE_RE.search(",
                            "LastLookTest.test_only_the_blank_row_above_a_note_of_an_mcp_tool_is_the_layouts"),
        "note-any-text": (JAP, "MCP_NOTE_RE", "(?:About the |│ This tool: )", "",
                          "LastLookTest.test_only_the_blank_row_above_a_note_of_an_mcp_tool_is_the_layouts"),
        "note-about": (JAP, "MCP_NOTE_RE", "About the |", "", "PressTmuxTest.test_a_permission_of_an_mcp_tool_in_a_narrow_pane"),
        "odd-as-plain": (JAP, "parse_screen", "exact = _exact([plain[i] for i in rows], width)", "exact = _exact([lines[i] for i in rows], width)",
                         "BlankTest.test_a_blank_that_is_no_plain_one_goes_to_the_app"),
        "empty-rows-lost": (JAP, "_content_rows", "if lines[k].strip() or not _layout(k)]", "if lines[k].strip()]",
                            "BlankTest.test_every_blank_of_a_row_and_every_empty_row_counts"),
        "layout-counted": (JAP, "_content_rows", "if lines[k].strip() or not _layout(k)]", "]",
                           "BlankTest.test_the_blank_rows_of_the_layout_are_not_a_part_of_it"),
        "indent-of-bar": (JAP, "_exact", 'r" │ ?| ?"', 'r"\\s*│ ?| ?"', "BlankTest.test_every_blank_of_a_row_and_every_empty_row_counts"),
        "indent-of-row": (JAP, "_exact", 'r" │ ?| ?"', 'r" │ ?|\\s*"', "BlankTest.test_every_blank_of_a_row_and_every_empty_row_counts"),
        "frame-no-end": (JAP, "_exact", 'out + ["╌"], None', 'out + ["╌"], prev', "BlankTest.test_a_frame_ends_a_full_row"),
        "fits": (JAP, "_exact", "+ word > width", "+ word >= width", "BlankTest.test_the_last_word_that_fits_is_no_break_of_claudes"),
        "ask-no-blanks": (JAP, "parse_screen", 'exact = _exact([re.sub(', 'exact = "" and _exact([re.sub(', "BlankTest.test_a_blank_makes_another_question"),
        "ask-pointer": (JAP, "parse_screen", 're.sub(r"^(\\s*)❯", r"\\1 ", plain[i])', "plain[i]", "BlankTest.test_a_blank_makes_another_question"),
        "ask-rule": (JAP, "_asked_rows", "if not J.DIALOG_RULE.match(lines[i])", "", "BlankTest.test_a_blank_makes_another_question"),
        "ask-hints": (JAP, "_asked_rows", "if not lines[i].strip()), default=foot)", "if False), default=foot)",
                      "BlankTest.test_a_question_with_another_blank_gets_no_key"),
        "ask-topic": (JAP, "_asked_rows", "[i for i in text if i > gap]", "text[1:]", "BlankTest.test_a_blank_makes_another_question"),
        "ask-empty-row": (JAP, "parse_screen", "blanks = [i for i in rows if not plain[i]]\n        if ask:", "blanks = []\n        if ask:",
                          "LastLookTest.test_a_question_tmux_cannot_compare_goes_to_the_app"),
        "twin": (JAP, "_condition", "if rows.index(l) != i and not J.FULL_ROW.match(l):", "if False:",
                 "PressTmuxTest.test_no_key_over_a_dialog_with_another_row"),
        "twin-frames": (JAP, "_condition", " and not J.FULL_ROW.match(l):", ":", "PressTmuxTest.test_every_dialog_is_found_as_it_is_drawn"),
        "empty-row-unseen": (JAP, "_condition", "if l or i in blanks:", "if l:", "PressTmuxTest.test_no_key_over_a_dialog_with_another_row"),
        "no-rule-row": (JAP, "_condition", "enumerate(rows[top:], top)", "enumerate(rows[top + 1:], top + 1)",
                        "PressTmuxTest.test_no_key_over_a_dialog_with_another_row"),
        "low-pane": (JAP, "parse_screen", '.count("\\n") < LOW_PANE', '.count("\\n") < 0', "PressTmuxTest.test_no_key_over_a_dialog_with_another_row"),
        "low-pane-27": (JAP, "LOW_PANE", "LOW_PANE = 28", "LOW_PANE = 27", "LastLookTest.test_a_dialog_that_opened_in_a_higher_pane"),
        "low-pane-29": (JAP, "LOW_PANE", "LOW_PANE = 28", "LOW_PANE = 29", "LastLookTest.test_a_dialog_that_opened_in_a_higher_pane"),
        "too-long": (JAP, "_condition", ' if len(cond.encode("utf-8", "replace")) <= CONDITION_MAX else None', "",
                     "LastLookTest.test_a_question_tmux_cannot_compare_goes_to_the_app"),
        "not-said": (JAP, "read_dialog", ' or _condition(raw, p["top"], p["blanks"]) is None', "",
                     "LastLookTest.test_what_tmux_cannot_compare_goes_to_the_app"),
        "trust-not-said": (JAP, "read_trust", "if _condition(raw, _trust_top(raw)) is None:", "if False:",
                           "TrustTest.test_f7_a_trust_dialog_tmux_cannot_compare_goes_to_the_app"),
        "trust-top": (JAP, "_trust_top", "return max(", "return min(", "TrustTest.test_f7_a_trust_dialog_tmux_cannot_compare_goes_to_the_app"),
        "move-answerable": (JAP, "_move_to", 'if answerable(o) and d.p["kind"] == "ask" else', "if True else",
                            "LastLookTest.test_the_pointer_never_goes_to_what_is_no_answer"),
    }

    def test_every_rule_fails_its_test_without_it(self):
        TM.run_mutants(self, sys.modules[__name__], self.MUTANTS)


class Mutation358Test(unittest.TestCase):
    MUTANTS = {
        "lower-footer": (JAP, "FOOTER_RE", "[Ee]sc to cancel", "Esc to cancel", "Claude358Test.test_every_permission_says_all_it_does"),
        "bottom": (JAP, "parse_screen", "foot = J.footer_at(lines, FOOTER_RE)",
                   "foot = next((i for i in range(len(lines) - 1, -1, -1) if FOOTER_RE.search(lines[i])), None)",
                   "Claude358Test.test_what_only_quotes_a_dialog_is_none"),
        "rule-column": (JAP, "parse_screen", "J.DIALOG_RULE.match(lines[i]) or", r're.match(r"\s*─{20,}\s*$", lines[i]) or',
                        "Claude358Test.test_a_command_with_a_whole_dialog_in_it_is_said_whole"),
        "rows": (J, "screen_rows", 'screen or "")).split("\\n")', 'screen or "")).splitlines()',
                 "Claude358Test.test_a_command_with_a_whole_dialog_in_it_is_said_whole"),
        "frame-column": (JAP, "FRAME_RE", 're.compile(r"╌', 're.compile(r"\\s*╌',
                         "Claude358Test.test_a_command_with_a_whole_dialog_in_it_is_said_whole"),
        "numbers": (JAP, "parse_screen", "m.start(2) < col or int(m.group(2)) != len(options) + 1 or",
                    "", "Claude358Test.test_an_option_that_quotes_options_is_no_dialog"),
        "two-pointers": (JAP, "parse_screen", " or m.group(1) and pointer:", ":",
                         "Claude358Test.test_an_option_that_quotes_options_is_no_dialog"),
        "own-options": (JAP, "parse_screen", 'shown = "\\n".join(lines[first:foot])', 'shown = "\\n".join(lines[start:foot])',
                        "Claude358Test.test_a_command_that_quotes_the_focus_gets_no_enter"),
        "ask-is-perm": (JAP, "parse_screen", "perm = not chips and not ask and", "perm = ",
                        "Claude358Test.test_a_question_that_asks_like_a_permission_is_a_question"),
        "typed-text": (JAP, "parse_screen", 'options[-1]["free"] = True', "pass",
                       "Claude358Test.test_the_text_somebody_types_is_never_an_answer"),
        "tabs": (JAP, "parse_screen", '"tabs": ask.group(1) is None if ask else', '"tabs": False if ask else',
                 "Claude358Test.test_more_questions_and_multiselect_go_to_the_app"),
        "more-lines": (JAP, "parse_screen", "        if MORE_RE.match(l):\n            return None", "        if False:\n            return None",
                       "Claude358Test.test_a_dialog_higher_than_the_pane_goes_to_the_app"),
        "no-content": (JAP, "read_dialog", ' or p["kind"] == "perm" and not p["content"]', "",
                       "Claude358Test.test_a_command_we_cannot_read_is_not_approved"),
        "no-bar": (JAP, "_content", 'raw = re.sub(r"^\\s*│\\s?|^\\s", "", l)', 'raw = re.sub(r"^\\s*│\\s?", "", l) if "│" in l else ""',
                   "Claude358Test.test_every_permission_says_all_it_does"),
        "no-subtitle": (JAP, "_content_rows", "if k < at and not bash]", "if False]",
                        "Claude358Test.test_every_permission_says_all_it_does"),
        "silent": (JAP, "read_dialog", "if _unknown_dialog(mail, t) else why", "if False else why",
                   "Claude358Test.test_a_dialog_without_an_event_is_said"),
        "silent-no-record": (JAP, "read_dialog", "        if _unknown_dialog(mail, trust_pane(mail, name)):", "        if False:",
                             "Trust358Test.test_a_folder_the_width_wraps_is_read_whole_or_refused"),
        "hints": (JAP, "squash", 'HINTS.sub("", s[:i])', "s[:i]", "Claude358Test.test_the_fingerprint"),
        "trust-wrapped-folder": (JAP, "trust_screen", 'path += "".join(', '"".join(',
                                 "Trust358Test.test_a_folder_the_width_wraps_is_read_whole_or_refused"),
        "trust-quoted-focus": (JAP, "trust_focus", "J.trust_lines(raw) or ()", "J.screen_lines(raw)[:2]",
                               "Trust358Test.test_a_focus_quoted_above_the_dialog_is_no_focus"),
        "trust-bars": (JAP, "trust_screen", 're.sub(r"^│ ?", "", l.strip()) for l in wrapped', "l.strip() for l in wrapped",
                       "TrustTest.test_f6b_the_dialog_of_claude_2_1_358_is_read_and_confirmed"),
        "trust-address": (JAP, "trust_screen", 're.sub(r" ?Learn more(?:: \\S+)?", "", ', "str(",
                          "TrustTest.test_f6b_the_dialog_of_claude_2_1_358_is_read_and_confirmed"),
        "named-rule": (JAP, "parse_screen", " or NAMED_RE.match(lines[i])", "",
                       "ParseTest.test_f6a_the_name_of_the_session_in_the_rule_of_the_dialog"),
        "name-over-the-row": (JAP, "parse_screen", "2 * len(l) >= cols", "False",
                              "ParseTest.test_f6a_the_name_of_the_session_in_the_rule_of_the_dialog"),
        "note-above-the-question": (JAP, "_question", "if PERM_START_RE.match(lines[top]):", "if False:",
                                    "ParseTest.test_f6a_a_permission_of_claude_2_1_357"),
        "trust-wrapped-heading": (JAP, "_trust_stands", ' or "Trustthisfolder?" in seen', "",
                                  "Trust358Test.test_a_wrapped_heading_is_not_gone"),
        "amended": (JAP, "Dialog", 'o["label"] == "Yes" and not o["desc"]', 'o["label"].startswith("Yes")',
                    "Claude358Test.test_a_yes_somebody_amends_is_no_yes"),
    }

    def test_every_rule_fails_its_test_without_it(self):
        TM.run_mutants(self, sys.modules[__name__], self.MUTANTS)


class MutationTest(unittest.TestCase):
    MUTANTS = {
        "trust-yes-keys": (lambda: _mut(JAP, "execute_trust", "TRUST_KEYS[trust_focus(raw, J.TRUST_YES)]", "TRUST_KEYS[True]"),
                           TrustTest),
        "trust-home": (lambda: mock.patch.object(JAP, "under_home", lambda env, p: True), TrustTest),
        "trust-pid": (lambda: _mut(JAP, "Trust", "str(pane.pid), str(pane.start), ", ""), TrustTest),
        "trust-hands": (lambda: _mut(JAP, "_trust_check", "if trust_hands(mail, tr.target):",
                                     "if False:"), TrustTest),
        "trust-same-folder": (lambda: _mut(cr_approve, "trusts_for", "if tr and os.path.realpath(tr.path) == want:",
                                           "if tr:"), TrustTest),
        "trust-cwd": (lambda: _mut(JAP, "read_trust", "if not cwd or os.path.realpath(path) != os.path.realpath(cwd):",
                                   "if False:"), TrustTest),
        "trust-prod": (lambda: _mut(JAP, "read_trust", "if mail.check_high_impact(name) or mail.check_high_impact(path):",
                                    "if False:"), TrustTest),
        "fingerprint": (lambda: _mut(JAP, "execute", "or d.fp != args.get(\"fp\")", ""), FlowTest),
        "hands": (lambda: _mut(JAP, "execute", "why = mail.check_hands(d.target, mail.env.now_ms())", "why = None"),
                  FlowTest),
        "prod": (lambda: _mut(JAP, "read_dialog", '"""(Dialog, None) or (None, why in Czech)."""\n    if mail.check_high_impact(name):',
                              '"""(Dialog, None) or (None, why in Czech)."""\n    if False:'), ShowTest),
        "one-at-a-time": (lambda: _mut(cr_approve, "cmd_propose", "if m._pending() > own:", "if False:"), FlowTest),
        "always-propose": (lambda: mock.patch.object(JO.Ops, "propose", lambda self, kind, target, title, detail, args,
                                                     pid, now, targets=None: self.start_now(
            kind, target, title, detail, args, pid, "named", 1)[0]), FlowTest),
        "said-number": (lambda: _mut(JAP, "sentence", "if said and n not in said else", "if False else"),
                        QuestionTest),
        "hands-per-step": (lambda: _mut(JAP, "_move_to", "if mail.check_hands(d.target, mail.env.now_ms()):",
                                        "if False:"), QuestionTest),
        "region-yes": (lambda: _mut(JAP, "execute", 'not APPROVE_RE.search(p["shown"])',
                                    'not APPROVE_RE.search("\\n".join(J.screen_lines(raw)))'), FlowTest),
        "relay-code-text": (lambda: mock.patch.object(JA.AlertWorker, "_approve_sentence", lambda self, p, r="": None),
                            RelayTextTest),
        "deny-escape": (lambda: _mut(JAP, "execute", '"Escape" if action == "deny" else "Enter"', '"Enter"'), FlowTest),
        "special-options": (lambda: mock.patch.object(JAP, "NOT_AN_ANSWER", ()), QuestionTest),
        "tabs-multi": (lambda: _mut(JAP, "Dialog", 'elif not (self.p["tabs"] or self.p["multi"]):', "else:"),
                       QuestionTest),
        "approve-regex": (lambda: _mut(JAP, "execute", ' or action == "approve" and not APPROVE_RE.search(p["shown"])', ""),
                          FlowTest),
        "never-always": (lambda: mock.patch.object(JAP, "NEVER_RE", re.compile("(?!)")), QuestionTest),
        "long-command": (lambda: _mut(JAP, "read_dialog", 'if p["kind"] == "perm" and len(p["content"]) > CONTENT_MAX:',
                                      "if False:"), Round4Test),
        "hidden": (lambda: mock.patch.object(JAP, "HIDDEN_RE", re.compile("(?!)")), Claude358Test),
        "hidden-foot": (lambda: mock.patch.object(JAP, "HIDDEN_FOOT_RE", re.compile("(?!)")), Claude358Test),
        "hidden-foot-only": (lambda: _mut(JAP, "read_dialog", 'rows[p["top"] + p["last"] + 1:]', 'rows[p["top"]:]'), Claude358Test),
        "trust-fits": (lambda: _mut(cr_approve, "cmd_propose", "_fits(JAP.fitting(trusts, JAP.trust_sentence))", "trusts"), TrustTest),
        "cut-words": (lambda: _mut(JAP, "_content", "cut = len(l) >= width - 1", "cut = False"),
                      Round4Test),
        "verbatim": (lambda: mock.patch.object(JO, "said_last", lambda s, t, c=None: (True, 10 ** 15)), Round4Test),
        "whole-command": (lambda: _mut(JAP, "_what", "CONTENT_MAX + 200)", "140)"), Round5Test),
        "unread-told": (lambda: _mut(JA, "AlertWorker", 'elif e.get("ev") == "unread":',
                                     "elif False:"), Round5Test),
        "unread-once": (lambda: _mut(JO, "Ops", 'ev="unread" if first else "unread-again"', 'ev="unread"'),
                        Round5Test),
        "last-turn": (lambda: mock.patch.object(JO, "last_turn", lambda p, c=None, max_bytes=0: (" ".join(
            J._assistant_text(d) for d in map(json.loads, J.read_tail(p, 10 ** 6)) if d.get("type") == "assistant"),
            T0 - 30000)),
            Round5Test),
        "step-check": (lambda: _mut(JAP, "_move_to", "if not p or fingerprint(d.ev, d.ms, p) != d.fp or "
                                    "p[\"pointer\"] is None:", "if not p or p[\"pointer\"] is None:"), QuestionTest),
    }

    def test_every_gate_fails_without_it(self):
        for name, (patcher, cls) in self.MUTANTS.items():
            suite = unittest.defaultTestLoader.loadTestsFromTestCase(cls)
            with patcher():
                res = unittest.TestResult()
                suite.run(res)
            self.assertGreater(len(res.failures) + len(res.errors), 0, f"{name}: {cls.__name__} passed the mutant")


def _mut(mod, attr, old, new):
    import types
    with open(mod.__file__, encoding="utf-8") as f:
        src = f.read()
    assert src.count(old) == 1, (mod.__name__, old)
    m = types.ModuleType(mod.__name__ + "_mutant")
    m.__file__ = mod.__file__
    exec(compile(src.replace(old, new), mod.__file__, "exec"), m.__dict__)
    if hasattr(mod, "Refused"):
        m.Refused = mod.Refused
    return mock.patch.object(mod, attr, getattr(m, attr))


if __name__ == "__main__":
    unittest.main()
