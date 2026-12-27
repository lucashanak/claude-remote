"""Jarvis F5f: another session moves to another account (contract A, C1-C9 of 01-dodatek-po-kritice.md).

Hermetic like the rest: a temp HOME (jarvis_fixtures.Fx), the cr-session atrapa of test_jarvisops, the FakeTmux of
test_jarvismail; /proc is the fixture's (`environs`, `cmdlines`, `ptable`). Nothing here runs tmux, claude or a shell
of the box, creates a link or deletes outside its own TemporaryDirectory. The limit lines are the real crd-b1b
transcript (fixtures/limit-2.1.337.jsonl, Claude 2.1.337, 2026-12-07); the request and result files are the contract's
golden files (fixtures/session-switch/), which the app's tests read too.
"""
import contextlib
import io
import json
import os
import sys
import time
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import cr_digest  # noqa: E402
import cr_sessions as S  # noqa: E402
import jarvisacct as JC  # noqa: E402
import jarvisalert as JA  # noqa: E402
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402
import jarvisops as JO  # noqa: E402
import jarvisswitch as JS  # noqa: E402
import test_jarvisops as TO  # noqa: E402
from jarvis_fixtures import T0, Fx, assistant, user  # noqa: E402
from test_jarvismail import ts  # noqa: E402

JARVIS, TARGET, OTHER = TO.JARVIS, TO.TARGET, TO.OTHER
FIX = os.path.join(HERE, "fixtures")
LIMIT_MS = 1796611861827  # 2026-12-07T02:51:01.827Z, the rate_limit line of crd-b1b
TARGET_SID = f"{200:08x}-0000-4000-8000-000000000000"
OTHER_SID = f"{300:08x}-0000-4000-8000-000000000000"
KONTEXTA = "lukas-kontexta-cz"
PERSONAL = "hanakl@nekrachni.cz"


def fixture_lines(name):
    with open(os.path.join(FIX, name), encoding="utf-8") as f:
        return [json.loads(l) for l in f if l.strip()]


# ---------------------------------------------------------------------------------------------------------- contract

class ContractTest(unittest.TestCase):
    def test_request_is_the_golden_file_byte_for_byte(self):
        req = JS.build_request("sw-20261207T071000-3f9a", 1796627400000, "claude-server-claude-remote-yolo--crd-b1b",
                               "573641f8-f3de-48dc-9a85-51df9bceeb9f", "default", KONTEXTA,
                               "účet výchozí stojí na limitu", "x-20261207T070958-1a2b")
        with open(os.path.join(FIX, "session-switch", "request.json"), encoding="utf-8") as f:
            self.assertEqual(JS.request_text(req), f.read())
        self.assertEqual(req["expires"] - req["at"], 10 * 60 * 1000)
        self.assertEqual(list(json.loads(JS.request_text(req))), list(JS.REQUEST_KEYS))

    def test_golden_results_parse(self):
        fx = Fx()
        self.addCleanup(fx.close)
        env = fx.env()
        JS.ensure(env)
        for name, ok, err in (("result-ok.json", True, None), ("result-false.json", False, "mismatch: conversation")):
            with open(os.path.join(FIX, "session-switch", name), encoding="utf-8") as f:
                raw = f.read()
            self.assertEqual(list(json.loads(raw)), list(JS.RESULT_KEYS))
            with open(JS.path(env, "sw-20261207T071000-3f9a", "result.json"), "w", encoding="utf-8") as f:
                f.write(raw)
            r = JS.read_result(env, "sw-20261207T071000-3f9a")
            self.assertEqual((r["ok"], r["error"], r["by"]), (ok, err, "app:ddb2182869"))

    def test_id_never_collides_with_the_other_ids(self):
        rid = JS.new_id(T0)
        self.assertTrue(JS.REQ_ID_RE.fullmatch(rid))
        for rx in (JO.ID_RE, M.ID_RE, M.TASK_RE, M.WAKE_RE, JC.REQ_ID_RE):
            self.assertIsNone(rx.fullmatch(rid), rx.pattern)
            self.assertIsNone(rx.match(rid), rx.pattern)
        # the alert texts drop ids as words (`\b[amnrtwx]-…`): the `w-` inside `sw-` is no word of its own
        self.assertIsNone(JA._ID_WORD.search(rid))
        for other in (JO.new_id(T0), M.now_id("m", T0), JC.new_request_id(T0), "w-20261207T071000-3f9a",
                      "t-20261207T071000-3f9a"):
            self.assertIsNone(JS.REQ_ID_RE.fullmatch(other), other)

    def test_i7_names_are_the_apps_set(self):
        # B3: one set of test names for both sides (the lead compares this file with the app's copy by cmp)
        with open(os.path.join(FIX, "session-switch", "i7-names.txt"), encoding="utf-8") as f:
            rows = [ln.rstrip("\n") for ln in f if ln.strip() and not ln.startswith("#")]
        self.assertGreaterEqual(len(rows), 10)
        for ln in rows:
            self.assertEqual(bool(JO.high_impact(ln[1:])), ln[0] == "+", ln)

    def test_directory_and_files_are_private(self):
        fx = Fx()
        self.addCleanup(fx.close)
        env = fx.env()
        old = os.umask(0o022)
        try:
            with JS.lock(env):
                JS.write_request(env, JS.build_request(JS.new_id(T0), T0, TARGET, TARGET_SID, "default", KONTEXTA,
                                                       "x", "x-20261207T070958-1a2b"))
        finally:
            os.umask(old)
        self.assertEqual(os.stat(JS.sdir(env)).st_mode & 0o777, 0o700)
        for n in os.listdir(JS.sdir(env)):
            if n.endswith(".json"):
                self.assertEqual(os.stat(os.path.join(JS.sdir(env), n)).st_mode & 0o777, 0o600)


# ---------------------------------------------------------------------------------------------------------- C7

class AutoContinueTest(unittest.TestCase):
    def test_2_1_337_wording_is_read(self):
        # D18: the base regex knew only "continuing automatically at" (auto_continue_live was always False on 2.1.337)
        self.assertEqual(J.auto_continue_hm("Usage limit reached · set to continue automatically at 4pm"), "16:00")
        self.assertEqual(J.auto_continue_hm("Usage limit reached · continuing automatically at 10:30pm"), "22:30")

    def test_real_transcript_lines_give_the_promise(self):
        fx = Fx()
        self.addCleanup(fx.close)
        p = fx.transcript("/home/u/proj", TARGET_SID, fixture_lines("limit-2.1.337.jsonl"))
        lh = J.transcript_info(p)["limitHit"]
        self.assertEqual(lh["ms"], LIMIT_MS)
        self.assertEqual(lh["autoContinue"], "16:00")
        self.assertTrue(J.auto_continue_live(lh, LIMIT_MS + 60000))

    def test_after_the_respawn_the_limit_mark_stays_until_an_answer(self):
        # crd-b2 after the manual switch (07:13:25): the restart stopped its workflow, and the transcript still ends
        # on the old limit until the session answers once: why the fixed "pokračuj" needs ignore_limit (C6 a)
        fx = Fx()
        self.addCleanup(fx.close)
        lines = fixture_lines("limit-2.1.337.jsonl") + fixture_lines("respawn-workflow-stopped.jsonl")
        note = lines[-1]["message"]["content"]
        self.assertIn("<status>stopped</status>", note)
        self.assertIn("Background workflow", note)
        p = fx.transcript("/home/u/proj", TARGET_SID, lines)
        self.assertIsNotNone(J.transcript_info(p)["limitHit"])
        p = fx.transcript("/home/u/proj", TARGET_SID, lines + [assistant("Pokračuju.", ts="2026-12-07T07:14:00Z")])
        self.assertIsNone(J.transcript_info(p)["limitHit"])

    def test_scoped_week_by_model(self):
        d = {"seven_day_opus": {"utilization": 70}, "limits": [
            {"kind": "weekly_scoped", "percent": 39, "scope": {"model": {"display_name": "Fable"}}}]}
        self.assertEqual(J._scoped_models(d), {"opus": 70, "fable": 39})
        u = {"sevenDay": 50, "scoped": 70, "scopedModels": {"opus": 70, "fable": 39}}
        self.assertEqual(JO.model_week(u, "OPUS"), 70)
        self.assertEqual(JO.model_week(u, "claude-fable-1"), 50)
        self.assertEqual(JO.model_week(u, None), 70)  # unknown model: the stricter


# ---------------------------------------------------------------------------------------------------------- C4

class PickTest(TO.Base):
    def setUp(self):
        super().setUp()
        self.login("lukashanak@kontexta.cz")
        self.usage = {}

    def u(self, slug, five, seven, reset, age=60, scoped=None):
        self.usage[slug] = {"fiveHour": five, "sevenDay": seven, "sevenDayResets": reset, "ageS": age,
                            "scoped": None, "scopedModels": scoped or {}}

    def pick(self, current="default", folder=None, model=None, jarvis=None, personal=()):
        return JO.pick_switch_account(self.env, folder or "/home/u/proj", self.fx.clock.ms, current, model,
                                      self.usage, jarvis, set(personal))

    def test_nearest_weekly_reset_first(self):
        self.u(KONTEXTA, 10, 60, "2026-11-09T11:00:00+00:00")
        self.u("lukashanak@kontexta.cz", 10, 20, "2026-11-08T11:00:00+00:00")
        self.assertEqual(self.pick()["account"], "lukashanak@kontexta.cz")

    def test_thresholds_80_5h_and_90_week(self):
        self.u(KONTEXTA, 80, 10, "2026-11-08T11:00:00+00:00")
        self.u("lukashanak@kontexta.cz", 10, 90, "2026-11-08T12:00:00+00:00")
        self.u(PERSONAL, 79, 89, "2026-11-09T00:00:00+00:00")
        p = self.pick()
        self.assertEqual(p["account"], PERSONAL)
        rows = {r["slug"]: r for r in p["rows"]}
        self.assertEqual(rows[KONTEXTA]["grp"], 3)
        self.assertEqual(rows["lukashanak@kontexta.cz"]["grp"], 3)

    def test_the_session_models_scoped_week_counts(self):
        self.u(KONTEXTA, 10, 50, "2026-11-08T11:00:00+00:00", scoped={"opus": 91})
        self.u("lukashanak@kontexta.cz", 10, 60, "2026-11-09T11:00:00+00:00")
        self.assertEqual(self.pick(model="opus")["account"], "lukashanak@kontexta.cz")
        self.assertEqual(self.pick(model="sonnet")["account"], KONTEXTA)

    def test_personal_last_and_never_at_once(self):
        self.u(PERSONAL, 1, 1, "2026-11-08T11:00:00+00:00")
        self.u(KONTEXTA, 10, 60, "2026-11-10T11:00:00+00:00")
        p = self.pick(personal=[PERSONAL])
        self.assertEqual(p["account"], KONTEXTA)
        self.u(KONTEXTA, 90, 95, "2026-11-10T11:00:00+00:00")
        self.u("lukashanak@kontexta.cz", 90, 95, "2026-11-10T11:00:00+00:00")
        p = self.pick(personal=[PERSONAL])
        self.assertEqual(p["account"], PERSONAL)
        self.assertIn("osobní účet", p["hned"])

    def test_personal_on_its_reset_day_counts_as_normal(self):
        import datetime
        today = datetime.datetime.fromtimestamp(self.fx.clock.ms / 1000, datetime.timezone.utc).strftime("%Y-%m-%d")
        self.u(PERSONAL, 1, 1, today + "T20:00:00+00:00")
        self.u(KONTEXTA, 10, 60, "2026-12-30T11:00:00+00:00")
        p = self.pick(personal=[PERSONAL])
        self.assertEqual(p["account"], PERSONAL)
        self.assertIn("osobní účet", p["hned"])  # normal order, still never at once

    def test_without_data_after_data_and_never_at_once(self):
        self.u(KONTEXTA, 10, 60, "2026-11-10T11:00:00+00:00")
        p = self.pick()
        self.assertEqual(p["account"], KONTEXTA)
        self.assertEqual(p["hned"], [])
        self.usage = {}
        p = self.pick()
        self.assertIn("čerpání účtu neznám", p["hned"])

    def test_stale_data_only_a_proposal(self):
        self.u(KONTEXTA, 10, 60, "2026-11-10T11:00:00+00:00", age=20 * 60)
        p = self.pick()
        self.assertEqual(p["account"], KONTEXTA)
        self.assertIn("čerpání účtu je starší než 15 minut", p["hned"])

    def test_jarvis_account_after_the_others_and_never_at_once(self):
        self.u(KONTEXTA, 10, 60, "2026-11-08T11:00:00+00:00")
        self.u("lukashanak@kontexta.cz", 10, 60, "2026-11-09T11:00:00+00:00")
        p = self.pick(jarvis=KONTEXTA)
        self.assertEqual(p["account"], "lukashanak@kontexta.cz")
        self.u("lukashanak@kontexta.cz", 95, 95, "2026-11-09T11:00:00+00:00")
        p = self.pick(jarvis=KONTEXTA)
        self.assertEqual(p["account"], KONTEXTA)
        self.assertIn("na tomhle účtu běžím já", p["hned"])

    def test_only_the_folder_policy_and_never_the_current(self):
        self.u(KONTEXTA, 10, 60, "2026-11-10T11:00:00+00:00")
        self.u(PERSONAL, 10, 10, "2026-11-08T11:00:00+00:00")
        self.u("default", 10, 10, "2026-11-08T11:00:00+00:00")
        p = self.pick(current=KONTEXTA, folder=self.proj["kontexta"])
        self.assertEqual([r["slug"] for r in p["rows"]], [PERSONAL])
        p = self.pick(current="default")
        self.assertNotIn("default", [r["slug"] for r in p["rows"]])

    def test_not_logged_in_never(self):
        os.unlink(os.path.join(self.fx.cr, "accounts", KONTEXTA, ".credentials.json"))
        self.u(KONTEXTA, 10, 10, "2026-11-08T11:00:00+00:00")
        p = self.pick()
        self.assertNotEqual(p["account"], KONTEXTA)


# ---------------------------------------------------------------------------------------------------------- CLI

class Base(TO.Base):
    """TARGET (claude 200 in %2) stands on the limit of the default account since the real crd-b1b lines; the clock
    is 20 min after that hit. Accounts: lukas-kontexta-cz (fresh, 20 % 5 h / 50 % week), hanakl personal."""

    def setUp(self):
        super().setUp()
        fx = self.fx
        fx.clock.ms = LIMIT_MS + 20 * 60 * 1000
        fx.usage(KONTEXTA, 20, 50)
        fx.usage(PERSONAL, 10, 30)
        with open(os.path.join(fx.state, JO.PERSONAL_FILE), "w") as f:
            f.write("# osobní\n" + PERSONAL + "\n")
        self.tr = fx.transcript("/home/u/proj", TARGET_SID,
                                [user("pracuj", ts="2026-12-07T02:40:00Z")] + fixture_lines("limit-2.1.337.jsonl"))
        fx.environs[200] = {"PATH": "/usr/bin"}  # no CLAUDE_CONFIG_DIR: the default login
        fx.environs[300] = {"CLAUDE_CONFIG_DIR": os.path.join(fx.cr, "accounts", KONTEXTA)}
        fx.cmdlines[200] = ["claude", "--dangerously-skip-permissions", "--model", "opus", "--resume", TARGET_SID]
        self.resp("facts." + TARGET, TO.facts(event=("work", 99999, 0)))
        self.resp("facts." + OTHER, TO.facts(event=("stop", 99999, 0)))
        self.allow(TARGET, OTHER)
        self.prompt_says(switch=True, named=[TARGET])
        self.env = self.make_env()
        self.m = self.mail(self.env)
        self.ops = self.make_ops()

    def prompt_says(self, switch=True, limited_intent=False, named=(), limited=(), pid="p-abc", age_s=5,
                    switch_named=None, to=getattr(JO, "SWITCH_ANY_ACCOUNT", None)):  # (D18: round 5 has none)
        """The hook's record; by default every named session and "ty na limitu" stand in the order's own sentence
        (G1: `switchNamed`, `switchLimited`) and the order said "na jiný účet" (K5 `switchTo`)."""
        with open(os.path.join(self.fx.state, "last-prompt"), "w") as f:
            json.dump({"id": pid, "at": self.fx.clock.ms - int(age_s * 1000), "named": list(named),
                       "switchIntent": switch, "limitedIntent": limited_intent, "limited": list(limited),
                       "switchNamed": list(named if switch_named is None else switch_named) if switch else [],
                       "switchLimited": bool(switch and limited_intent), "switchTo": to if switch else None}, f)

    def switch(self, *argv, env=None):
        return self.sessions_cli("switch-account", *argv, env=env)

    def requests(self):
        out = {}
        for rid, sufs in JS.listing(self.env).items():
            if "json" in sufs:
                out[rid] = JS.read_request(self.env, rid)
        return out

    def ledger(self, ev=None):
        return [e for e in self.ops.ledger(0) if ev is None or e.get("ev") == ev]

    def say(self, text):
        self.jarvis_tr = self.fx.transcript("/home/u/jarvis", f"{11:08x}-0000-4000-8000-000000000000",
                                            [user("přesuň je"), assistant(text, ts=ts(self.fx.clock.ms))])

    def lukas_says(self, text, m=None, said=None):
        """The hook: Jarvis's last answer (`said`) is in his transcript, then Lukáš's prompt."""
        self.say(said if said is not None else "Pane, něco jiného.")
        st = self.fx.state
        try:
            os.replace(os.path.join(st, "last-prompt"), os.path.join(st, "last-prompt.prev"))
        except FileNotFoundError:
            pass
        self.fx.clock.advance(1)
        return (m or self.m).prompt_seen({"hook_event_name": "UserPromptSubmit", "prompt": text,
                                          "transcript_path": self.jarvis_tr}, self.fx.clock.ms)


class SwitchCliTest(Base):
    def test_named_and_asked_goes_at_once(self):
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Požádal jsem aplikaci o přesun", out)
        reqs = list(self.requests().values())
        self.assertEqual(len(reqs), 1)
        r = reqs[0]
        self.assertEqual((r["tmux"], r["claudeSessionId"], r["from"], r["to"]), (TARGET, TARGET_SID, "default", KONTEXTA))
        self.assertEqual(r["expires"] - r["at"], JS.REQUEST_TTL_MS)
        # A2: the ops id is in the ledger as an approved / started action BEFORE the file (the app's grep -F)
        led = self.ledger()
        xs = [e for e in led if e.get("id") == r["ops"] and e.get("ev") in ("approved", "started")]
        self.assertTrue(xs)
        req_ev = [e for e in led if e.get("ev") == "switch-request" and e.get("sw") == r["id"]]
        self.assertEqual(len(req_ev), 1)
        with open(JS.path(self.env, r["id"], "json"), encoding="utf-8") as f:
            self.assertEqual(f.read(), JS.request_text(r))

    def test_the_real_prompt_with_a_pronoun_is_a_proposal(self):
        # "Přesuň je na ten účet, co má ještě usage." (2026-12-07): it asks to move, but names nothing
        self.lukas_says("Přesuň je na ten účet, co má ještě usage.")
        lp = self.m.last_prompt()
        self.assertFalse(lp["switchIntent"])  # K1: no order "Přesuň X na Y"
        self.assertFalse(lp["limitedIntent"])
        self.assertEqual(lp["named"], [])
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertEqual(self.requests(), {})
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        self.assertEqual(p["state"], "proposed")
        self.assertIn(f"Přesunu {J.short_name(TARGET)} na účet lukas-kontexta (50 % týdne).", p["title"])
        self.assertIn(p["title"], out)

    def test_yes_counts_only_after_the_sentence_word_for_word(self):
        self.lukas_says("Přesuň je na ten účet, co má ještě usage.")
        self.switch(TARGET)
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        self.lukas_says("ano", said="Pane, přesunu ji jinam. Ano?")
        self.assertEqual(self.ops.get(p["id"])["state"], "proposed")  # unread: not approved
        self.assertEqual(self.spawned, [])
        self.lukas_says("ano", said="Pane, " + p["title"] + " Ano?")
        self.assertEqual(self.ops.get(p["id"])["state"], "approved")
        self.assertEqual(self.spawned, [p["id"]])
        rec, msg = self.ops.run(p["id"])
        self.assertEqual(rec["state"], "done", msg)
        self.assertEqual(len(self.requests()), 1)

    def test_ty_na_limitu_covers_the_snapshot_only(self):
        self.prompt_says(switch=True, limited_intent=True, limited=[TARGET])
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Požádal jsem", out)
        # a session that hit its limit AFTER Lukáš spoke is not in the snapshot: a proposal
        self.prompt_says(switch=True, limited_intent=True, limited=[])
        self.fx.environs[300] = {}
        self.fx.transcript("/home/u/proj", OTHER_SID, fixture_lines("limit-2.1.337.jsonl"))
        rc, out, err = self.switch(OTHER)
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertIn("nejmenoval", out)

    def test_hook_keeps_the_limited_snapshot_only_when_asked(self):
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"limit": {"ms": LIMIT_MS}}, OTHER: {"limit": None},
                                    JARVIS: {"limit": {"ms": LIMIT_MS}, "self": True}}}, f)
        self.lukas_says("přesuň ty na limitu")
        self.assertEqual(self.m.last_prompt()["limited"], [TARGET])
        self.lukas_says("co je nového?")
        self.assertEqual(self.m.last_prompt()["limited"], [])

    def test_without_switch_intent_a_proposal(self):
        self.prompt_says(switch=False, named=[TARGET])
        rc, out, err = self.switch(TARGET)
        self.assertIn("Lukáš nedal rozkaz přesně ve tvaru „Přesuň X na Y“", out)
        self.assertEqual(self.requests(), {})

    def test_never_jarvis_never_i7(self):
        rc, out, err = self.switch(JARVIS)
        self.assertEqual(rc, 2)
        self.assertIn("sám sebe nepřesouvám", err)
        os.makedirs(self.fx.home, exist_ok=True)
        rc, _, err = self.switch("claude-server-kontexta-deploy-yolo")
        self.assertEqual(rc, 2)

    def test_i7_name_refused(self):
        name = "claude-server-backendV2-yolo--DB-PROD"
        self.fx.session(name, 400, "%4", pane_pid=399)
        self.tm.add(TO.TM.Pane(name, "%4", 399, 400))
        self.fx.environs[400] = {}
        rc, _, err = self.switch(name)
        self.assertEqual(rc, 2)
        self.assertIn("PROD/DB-/deploy/Proxmox", err)

    def test_hard_blocks_refuse(self):
        for f, word in ((TO.facts(status="busy"), "pracuje"), (TO.facts(status="waiting"), "čeká"),
                        (TO.facts(draft=1), "rozepsaný"), (TO.facts(clients=(1, "5")), "dívá")):
            self.resp("facts." + TARGET, f)
            rc, _, err = self.switch(TARGET)
            self.assertEqual(rc, 2, word)
            self.assertIn(word, err)
        self.assertEqual(self.requests(), {})

    def test_stale_work_event_of_a_limited_session_is_no_block(self):
        # the limit cut the turn: no Stop, the last event is `work` (crd-b1b 02:51:01)
        self.resp("facts." + TARGET, f"FACT alive 1\nFACT status - -\nFACT event work 600 0\nFACT draft 0\n"
                                     f"FACT clients 0 -\nFACT procs 0 -\nTOKEN 1.h\n__CR_FACTS_END__\n")
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(len(self.requests()), 1)

    def test_same_work_event_without_a_limit_blocks(self):
        self.fx.transcript("/home/u/proj", TARGET_SID, [user("pracuj"), assistant("hotovo")])
        self.resp("facts." + TARGET, f"FACT alive 1\nFACT status - -\nFACT event work 600 0\nFACT draft 0\n"
                                     f"FACT clients 0 -\nFACT procs 0 -\nTOKEN 1.h\n__CR_FACTS_END__\n")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("pracuje", err)

    def test_background_on_the_limit_goes_with_the_sentence(self):
        self.resp("facts." + TARGET, TO.facts(procs=(1, "node")))
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(len(self.requests()), 1)

    def test_background_without_a_limit_only_a_proposal(self):
        self.fx.transcript("/home/u/proj", TARGET_SID, [user("pracuj"), assistant("hotovo")])
        self.resp("facts." + TARGET, TO.facts(procs=(1, "node")))
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertIn("restart ukončí workflow", out)
        self.assertEqual(self.requests(), {})

    def test_a6_one_open_request_per_session(self):
        self.assertEqual(self.switch(TARGET)[0], 0)
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("už čeká žádost sw-", err)
        self.assertEqual(len(self.requests()), 1)

    def test_a6_holds_for_a_claim_without_a_result(self):
        self.switch(TARGET)
        rid = list(self.requests())[0]
        os.rename(JS.path(self.env, rid, "json"), JS.path(self.env, rid, "taken"))
        self.fx.clock.advance(11 * 60)  # past `expires`: a claim still holds the name
        self.assertEqual(JS.pending_for(self.env, TARGET, self.fx.clock.ms), rid)
        with open(JS.path(self.env, rid, "result.json"), "w") as f:
            json.dump({"id": rid, "tmux": TARGET, "ok": False, "error": "mismatch"}, f)
        self.assertIsNone(JS.pending_for(self.env, TARGET, self.fx.clock.ms))

    def test_unreadable_environ_or_already_there(self):
        del self.fx.environs[200]
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nezjistím", err)
        self.fx.environs[200] = {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.cr, "accounts", KONTEXTA) + "/"}
        rc, _, err = self.switch(TARGET, "--to", KONTEXTA)
        self.assertEqual(rc, 2)
        self.assertIn("už běží na účtu", err)

    def test_real_account_is_the_process_not_the_manifest(self):
        # the manifest says kontexta; the process runs on default: the target kontexta is allowed
        self.fx.write_manifest([{"tmuxSessionName": TARGET, "accountSlug": KONTEXTA, "folder": "/home/u/proj"}])
        rc, out, err = self.switch(TARGET, "--to", KONTEXTA)
        self.assertEqual(rc, 0, err)
        self.assertEqual(list(self.requests().values())[0]["from"], "default")

    def test_explicit_target_checks(self):
        rc, _, err = self.switch(TARGET, "--to", "nikdo")
        self.assertEqual(rc, 2)
        self.assertIn("neznám", err)
        self.fx.usage(KONTEXTA, 85, 50)
        rc, _, err = self.switch(TARGET, "--to", KONTEXTA)
        self.assertEqual(rc, 2)
        self.assertIn("5 h", err)

    def test_explicit_personal_target_is_a_proposal_with_the_word(self):
        rc, out, err = self.switch(TARGET, "--to", PERSONAL)
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertIn("osobní účet", out)
        self.assertEqual(self.requests(), {})

    def test_outside_the_folder_policy_is_a_proposal(self):
        self.fx.cwds[200] = self.proj["kontexta"]
        rc, out, err = self.switch(TARGET, "--to", "default")
        self.assertEqual(rc, 2)  # it runs there already
        self.fx.environs[200] = {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.cr, "accounts", KONTEXTA)}
        self.fx.usage("default", 10, 10)
        rc, out, err = self.switch(TARGET, "--to", "default")
        self.assertEqual(rc, 0, err)
        self.assertIn("MIMO POLITIKU SLOŽKY", out)
        self.assertEqual(self.requests(), {})

    def test_five_per_yes_and_twenty_a_day(self):
        rc, _, err = self.switch(*[TARGET] * 6)
        self.assertEqual(rc, 2)
        self.assertIn("nejvýš 5", err)
        with self.ops.lock():
            for i in range(20):
                self.ops.log("switch-request", sw=f"sw-20261207T0{i:05d}-abcd", name="x")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nejvýš 20", err)

    def test_cooldown_two_hours(self):
        with self.ops.lock():
            self.ops.log("switch-request", sw="sw-20261207T020000-aaaa", name=TARGET)
            self.ops.log("switch-result", sw="sw-20261207T020000-aaaa", name=TARGET, ok=True)
            self.ops.log("switch-done", sw="sw-20261207T020000-aaaa", outcome="switched")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("před méně než 2 hodinami", err)
        self.fx.clock.advance(2 * 3600 + 1)
        self.fx.usage(KONTEXTA, 20, 50)
        self.prompt_says(switch=True, named=[TARGET])
        self.assertEqual(self.switch(TARGET)[0], 0)

    def test_a_refused_switch_does_not_start_the_cooldown(self):
        with self.ops.lock():
            self.ops.log("switch-request", sw="sw-20261207T020000-aaaa", name=TARGET)
            self.ops.log("switch-result", sw="sw-20261207T020000-aaaa", name=TARGET, ok=False)
            self.ops.log("switch-done", sw="sw-20261207T020000-aaaa", outcome="failed", error="mismatch")
        self.assertEqual(self.switch(TARGET)[0], 0)

    def test_relapse_after_a_switch(self):
        self.fx.clock.ms = LIMIT_MS + 40 * 60 * 1000
        self.fx.usage(KONTEXTA, 20, 50)
        self.prompt_says(switch=True, named=[TARGET])
        with self.ops.lock():
            self.ops.log("switch-request", sw="sw-20261207T020000-aaaa", name=TARGET)
        led = os.path.join(self.fx.state, "ops", "ledger.jsonl")
        with open(led, "a") as f:
            f.write(json.dumps({"at": LIMIT_MS - 10 * 60 * 1000, "ev": "switch-done", "sw": "sw-20261207T020000-aaaa",
                                "outcome": "switched"}) + "\n")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("hned po přesunu", err)

    def test_stand_in_session_of_prepni_ucet(self):
        stand = TARGET + "--u-kontexta"
        self.fx.session(stand, 500, "%5", pane_pid=499)
        self.tm.add(TO.TM.Pane(stand, "%5", 499, 500))
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("náhradní session", err)

    def test_delayed_kill_of_prepni_ucet(self):
        self.fx.ptable = {600: (1, "bash")}
        self.fx.cmdlines[600] = ["bash", "-c", "sleep \"$1\"; N=\"$2\"; tmux kill-session -t \"=$N\"", "_", "90",
                                 TARGET, os.path.join(self.fx.cr)]
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("naplánované zavření", err)

    def test_not_in_mail_allow(self):
        self.allow(OTHER)
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("mail-allow", err)

    def test_unknown_conversation(self):
        self.fx.session("claude-server-x-yolo", 700, "%7", pane_pid=699, sessionId=None)
        self.tm.add(TO.TM.Pane("claude-server-x-yolo", "%7", 699, 700))
        self.allow(TARGET, "claude-server-x-yolo")
        self.fx.environs[700] = {}
        rc, _, err = self.switch("claude-server-x-yolo")
        self.assertEqual(rc, 2)
        self.assertIn("neznám její konverzaci", err)

    def test_other_session_cannot_switch(self):
        env = self.make_env(pane="%2", my_pid=201)
        self.fx.ppids[201] = 200
        rc, _, err = self.switch(TARGET, env=env)
        self.assertEqual(rc, 2)

    def test_lukas_shell_goes_at_once(self):
        env = self.app_env()
        rc, out, err = self.switch(TARGET, env=env)
        self.assertEqual(rc, 0, err)
        self.assertEqual(len(self.requests()), 1)

    def test_approved_but_started_meanwhile_fails(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        self.resp("facts." + TARGET, TO.facts(status="busy"))
        self.ops.decide(p["id"], True, "app:x", run=False)
        rec, msg = self.ops.run(p["id"])
        self.assertEqual(rec["state"], "failed")
        self.assertIn("pracuje", msg)
        self.assertEqual(self.requests(), {})

    def test_twenty_a_day_holds_at_the_run_too(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        with self.ops.lock():  # others moved meanwhile, before Lukáš said yes
            for i in range(20):
                self.ops.log("switch-request", sw=f"sw-20261207T0{i:05d}-abcd", name="x")
        self.ops.decide(p["id"], True, "app:x", run=False)
        rec, msg = self.ops.run(p["id"])
        self.assertEqual(rec["state"], "failed")
        self.assertIn(f"dnes už {JS.PER_DAY} přesunů", msg)
        self.assertEqual(self.requests(), {})

    def test_a6_is_checked_again_under_the_lock(self):
        # a request for the same session written between the plan and the lock (another yes, another process)
        plan = JO.Ops.switch_plan
        other = {}

        def plan_then_race(ops, name, *a, **kw):
            p = plan(ops, name, *a, **kw)
            if not other:
                now = self.fx.clock.ms
                other["r"] = JS.build_request(JS.new_id(now), now, name, p["sid"], p["frm"], p["to"], "x", None)
                JS.write_request(self.env, other["r"])
            return p
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        self.ops.decide(p["id"], True, "app:x", run=False)
        with mock.patch.object(JO.Ops, "switch_plan", plan_then_race):
            rec, msg = self.ops.run(p["id"])
        self.assertEqual(rec["state"], "failed")
        self.assertIn("už čeká žádost " + other["r"]["id"], msg)
        self.assertEqual(list(self.requests()), [other["r"]["id"]])

    def test_the_ledger_line_is_written_before_the_file(self):
        # A2: the app's claim greps the ops id; jarvis-d calls a file without its ledger line foreign
        write = JS.write_request
        seen = []

        def check(env, req):
            seen.append([e for e in self.ops.ledger(0) if e.get("ev") == "switch-request" and e.get("sw") == req["id"]])
            return write(env, req)
        with mock.patch.object(JS, "write_request", check):
            rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(len(seen), 1)
        self.assertEqual(len(seen[0]), 1)

    def test_f5m_an_id_whose_file_is_there_is_drawn_again(self):
        # the app reads exactly 4 hex digits, so two of one second can be the same: never one request over another
        now = self.fx.clock.ms
        with mock.patch.object(JS.secrets, "token_hex", return_value="aaaa"):
            taken = JS.new_id(now)
        JS.ensure(self.env)
        with open(JS.path(self.env, taken, "taken"), "w") as f:
            f.write("{}")
        real, drawn = JS.secrets.token_hex, []

        def token(n):
            drawn.append(n)
            return "aaaa" if n == 2 and drawn.count(2) == 1 else real(n)
        with mock.patch.object(JS.secrets, "token_hex", token):
            rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(drawn.count(2), 2)
        self.assertNotIn(taken + ".json", os.listdir(JS.sdir(self.env)))

    def test_proposals_list_shows_the_kind(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        props = self.ops.proposals(self.fx.clock.ms)
        self.assertEqual(props[0]["kind"], "switch")


class WakeTest(Base):
    """C8: after a wake only a proposal, once per limit episode, ≥ 10 min on the limit."""

    def wake(self, wid="w-20261207T031100-abcd"):
        os.makedirs(os.path.join(self.fx.state, "wakes"), exist_ok=True)
        with open(os.path.join(self.fx.state, "wakes", wid + ".json"), "w") as f:
            json.dump({"v": 1, "id": wid, "at": self.fx.clock.ms, "entries": [
                {"src": "block", "sub": "limit", "name": TARGET, "kind": "block", "since": LIMIT_MS}]}, f)
        if os.path.exists(os.path.join(self.fx.state, "last-prompt")):
            os.unlink(os.path.join(self.fx.state, "last-prompt"))
        with open(os.path.join(self.fx.state, "last-prompt.wake"), "w") as f:
            json.dump({"id": wid, "at": self.fx.clock.ms}, f)
        return wid

    def digest(self, wid):
        out = io.StringIO()
        a = type("A", (), {"which": wid, "json": False, "max_chars": 6000})()
        return cr_digest.cmd_wake(self.env, a, self.fx.clock.ms)

    def test_wake_offers_one_proposal(self):
        wid = self.wake()
        text = self.digest(wid)
        self.assertIn("cr-sessions switch-account", text)
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertEqual(self.requests(), {})
        # once per limit episode: neither offered nor accepted again
        self.assertNotIn("switch-account", self.digest(wid))
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        # the next wake on the same limit: the command itself refuses too (not only the digest's hint)
        self.fx.clock.advance(600)
        self.wake("w-20261207T032100-abce")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("na tenhle limit už navrhoval", err)

    def test_not_before_ten_minutes(self):
        self.fx.clock.ms = LIMIT_MS + 5 * 60 * 1000
        self.fx.usage(KONTEXTA, 20, 50)
        wid = self.wake()
        self.assertNotIn("switch-account", self.digest(wid))

    def test_relapse_is_a_note_not_a_step(self):
        with self.ops.lock():
            self.ops.log("switch-request", sw="sw-20261207T020000-aaaa", name=TARGET)
        with open(os.path.join(self.fx.state, "ops", "ledger.jsonl"), "a") as f:
            f.write(json.dumps({"at": LIMIT_MS - 60000, "ev": "switch-done", "sw": "sw-20261207T020000-aaaa",
                                "outcome": "switched"}) + "\n")
        wid = self.wake()
        text = self.digest(wid)
        self.assertNotIn("switch-account", text)
        self.assertIn("hned po přesunu", text)


# ---------------------------------------------------------------------------------------------------------- jarvis-d

class WorkerBase(Base):
    def setUp(self):
        super().setUp()
        self.resume_rec = None

    def request(self):
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        return list(self.requests().values())[0]

    def worker(self):
        st = getattr(self, "_wst", None)
        w = JS.SwitchWorker(self.env, st, mail=self.m)
        self._wst = w.state
        return w

    def sessions(self):
        return J.snapshot(self.env, now_ms=self.fx.clock.ms, ancestor_self=False)["sessions"]

    def tick(self):
        return self.worker().tick(self.sessions(), self.fx.clock.ms, J.read_usage(self.env, self.fx.clock.ms))

    def answer(self, rid, ok, error=None):
        os.rename(JS.path(self.env, rid, "json"), JS.path(self.env, rid, "taken"))
        with open(JS.path(self.env, rid, "result.json"), "w") as f:
            json.dump({"id": rid, "tmux": TARGET, "to": KONTEXTA, "by": "app:t", "at": self.fx.clock.ms, "ok": ok,
                       "error": error}, f)

    def respawned(self, slot=KONTEXTA, resume=True):
        self.fx.environs[200] = {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.cr, "accounts", slot)}
        self.fx.cmdlines[200] = ["claude", "--model", "opus"] + (["--resume", TARGET_SID] if resume else [])

    def alerts(self):
        return [a for a in JA.read_alerts(self.env) if a.get("kind") == "jsay"]

    def switch_mail(self):
        return [r for r in self.m.all() if r.get("auto") == "switch"]


class WorkerTest(WorkerBase):
    def test_ok_verified_queues_the_instruction_and_tells_lukas(self):
        r = self.request()
        rec, why = self.m.send_auto("resume", TARGET, M.AUTO_RESUME_TEXT, not_before=self.fx.clock.ms + 3600000,
                                    extra={"afterLimit": True, "limitMs": LIMIT_MS})
        self.assertIsNone(why)
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        mails = self.switch_mail()
        self.assertEqual(len(mails), 1)
        self.assertEqual(mails[0]["state"], "queued")
        with open(self.m.msg_path(mails[0]["id"]), encoding="utf-8") as f:
            body = f.read()
        # Lukáš 2026-12-07, word for word
        self.assertIn("Jarvis tuhle session přesunul na účet lukas-kontexta, protože účet výchozí stojí na limitu. "
                      "Pokud ti běžel workflow, restart ho ukončil: zkus ho navázat přes resumeFromRunId; když to "
                      "nepůjde, vezmi hotové výsledky z jeho journal.jsonl a pokračuj od prvního nehotového kroku. "
                      "Jinak pokračuj, kde jsi skončil.", body)
        # C6 b: the queued "pokračuj" at the reset goes
        self.assertEqual(self.m.get(rec["id"])["state"], "cancelled")
        says = self.alerts()
        self.assertEqual(len(says), 1)
        self.assertEqual(says[0]["text"], f"Přesunul jsem {J.short_name(TARGET)} na účet lukas-kontexta (50 % týdne).")
        # A4: the ok answer stays for the other clients; the claim goes
        self.assertTrue(os.path.exists(JS.path(self.env, r["id"], "result.json")))
        self.assertFalse(os.path.exists(JS.path(self.env, r["id"], "taken")))
        self.tick()
        self.assertEqual(len(self.alerts()), 1)  # told once

    def test_no_instruction_before_the_process_shows_the_new_account(self):
        r = self.request()
        self.answer(r["id"], True)
        self.tick()  # the process still runs on default
        self.assertEqual(self.switch_mail(), [])
        self.respawned(resume=False)  # a fresh conversation is no switch
        self.fx.clock.advance(60)
        self.tick()
        self.assertEqual(self.switch_mail(), [])
        self.fx.clock.advance(JS.VERIFY_MS / 1000 + 1)
        self.tick()
        self.assertEqual(self.switch_mail(), [])
        self.assertIn("neověřil", self.alerts()[0]["text"])

    def test_false_result_says_why(self):
        r = self.request()
        self.answer(r["id"], False, "mismatch: model opus")
        self.tick()
        self.assertEqual(self.switch_mail(), [])
        self.assertIn("nesedí s tabem aplikace: session běží s jiným modelem", self.alerts()[0]["text"])

    def test_null_result_the_process_decides(self):
        r = self.request()
        self.answer(r["id"], None)
        self.respawned()
        self.tick()
        self.assertEqual(len(self.switch_mail()), 1)

    def test_nobody_took_it_a5(self):
        r = self.request()
        self.fx.clock.advance(JS.REQUEST_TTL_MS / 1000 + 1)
        self.tick()
        self.assertFalse(os.path.exists(JS.path(self.env, r["id"], "json")))
        self.assertEqual(self.alerts()[0]["text"],
                         f"Přesun {J.short_name(TARGET)} žádné zařízení s aplikací nevzalo, otevři aplikaci.")

    def test_busy_is_no_result_and_given_back(self):
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        os.rename(JS.path(self.env, r["id"], "taken"), JS.path(self.env, r["id"], "json"))  # A3: busy
        self.fx.clock.advance(60)
        self.tick()
        self.assertEqual(self.alerts(), [])
        self.fx.clock.advance(JS.REQUEST_TTL_MS / 1000)
        self.tick()
        self.assertEqual(self.alerts()[0]["text"], f"Přesun {J.short_name(TARGET)} vypršel: aplikace ho vzala a "
                                                   "vrátila, session nepřesunula.")

    def test_claim_without_an_answer_the_process_decides_after_ten_minutes(self):
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        self.fx.clock.advance(9 * 60)
        self.tick()
        self.assertTrue(os.path.exists(JS.path(self.env, r["id"], "taken")))
        self.fx.clock.advance(2 * 60)
        self.tick()  # lost: still on default, decided at once (S8)
        self.assertFalse(os.path.exists(JS.path(self.env, r["id"], "taken")))
        self.assertEqual(self.alerts()[0]["text"], f"Přesun {J.short_name(TARGET)} aplikace vzala, ale nedokončila; "
                                                   f"session zůstala na účtu výchozí.")

    def test_claim_without_an_answer_but_switched(self):
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        self.fx.clock.advance(11 * 60)
        self.respawned()
        self.tick()
        self.assertEqual(len(self.switch_mail()), 1)
        self.assertIn("Přesunul jsem", self.alerts()[0]["text"])

    def test_foreign_request_removed_and_told_once(self):
        JS.ensure(self.env)
        rid = "sw-20261207T071000-dead"
        with open(JS.path(self.env, rid, "json"), "w") as f:
            f.write(JS.request_text(JS.build_request(rid, self.fx.clock.ms, OTHER, OTHER_SID, KONTEXTA, PERSONAL,
                                                     "x", None)))
        self.tick()
        self.assertFalse(os.path.exists(JS.path(self.env, rid, "json")))
        self.assertIn("zapsal někdo jiný než já", self.alerts()[0]["text"])
        with open(JS.path(self.env, rid, "result.json"), "w") as f:
            json.dump({"id": rid, "ok": True}, f)
        self.tick()
        self.assertEqual(len(self.alerts()), 1)
        self.assertEqual(self.switch_mail(), [])

    def test_answers_go_after_a_day(self):
        r = self.request()
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        p = JS.path(self.env, r["id"], "result.json")
        os.utime(p, ((self.fx.clock.ms - JS.KEEP_MS - 60000) / 1000,) * 2)
        self.tick()
        self.assertFalse(os.path.exists(p))

    def test_result_of_another_session_is_no_answer(self):
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        with open(JS.path(self.env, r["id"], "result.json"), "w") as f:
            json.dump({"id": r["id"], "tmux": OTHER, "ok": True}, f)
        self.respawned()
        self.tick()
        self.assertEqual(self.switch_mail(), [])

    def test_two_sessions_one_sentence(self):
        self.fx.environs[300] = {}
        self.fx.transcript("/home/u/proj", OTHER_SID, fixture_lines("limit-2.1.337.jsonl"))
        self.prompt_says(switch=True, named=[TARGET, OTHER])
        rc, out, err = self.switch(TARGET, OTHER)
        self.assertEqual(rc, 0, err)
        reqs = {r["tmux"]: r for r in self.requests().values()}
        self.answer(reqs[TARGET]["id"], True)
        self.respawned()
        self.tick()
        self.assertEqual(self.alerts(), [])  # OTHER still open
        os.rename(JS.path(self.env, reqs[OTHER]["id"], "json"), JS.path(self.env, reqs[OTHER]["id"], "taken"))
        with open(JS.path(self.env, reqs[OTHER]["id"], "result.json"), "w") as f:
            json.dump({"id": reqs[OTHER]["id"], "tmux": OTHER, "ok": True}, f)
        self.fx.environs[300] = {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.cr, "accounts", KONTEXTA)}
        self.fx.cmdlines[300] = ["claude", "--resume", OTHER_SID]
        self.tick()
        says = self.alerts()
        self.assertEqual(len(says), 1)
        self.assertIn(f"{J.short_name(TARGET)}, {J.short_name(OTHER)}", says[0]["text"])

    def test_daemon_state_survives_a_new_cron_run(self):
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        taken = self._wst["req"][r["id"]]["takenAt"]
        st = json.loads(json.dumps(self._wst))
        w = JS.SwitchWorker(self.env, st, mail=self.m)
        self.assertEqual(w.state["req"][r["id"]]["takenAt"], taken)

    def test_no_directory_no_files(self):
        self.assertFalse(self.tick())
        self.assertFalse(os.path.exists(JS.sdir(self.env)))


class DeliveryTest(WorkerBase):
    """C6 a: the instruction passes the old limit mark only within its window, and only the switch's own record."""

    def setUp(self):
        super().setUp()
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"limit": {"ms": LIMIT_MS, "text": "resets 4pm (UTC)"}}}}, f)

    def fold(self):
        return J.fold_events_file(self.env, ignore=JARVIS)

    def queued(self, until):
        rec, why = self.m.queue_switch(TARGET, JS.prompt_text("lukas-kontexta", "účet výchozí stojí na limitu"),
                                       "sw-20261207T071000-3f9a", until)
        self.assertIsNone(why)
        return rec

    def test_within_the_window_it_is_pasted(self):
        rec = self.queued(self.fx.clock.ms + JS.DELIVER_MS)
        res = self.m.deliver(self.m.get(rec["id"]), self.fold())
        self.assertNotEqual(res, "limit")
        self.assertTrue(any(c[0] == "paste-buffer" for c in self.tm.calls))

    def test_after_the_window_the_limit_holds(self):
        rec = self.queued(self.fx.clock.ms - 1)
        self.assertEqual(self.m.deliver(self.m.get(rec["id"]), self.fold()), "limit")

    def test_other_mail_still_waits_for_the_limit(self):
        rec, why = self.m.send_approved(TARGET, "Oprav to.", by="test")
        self.assertIsNone(why)
        r = self.m.get(rec["id"])
        r["ignoreLimitUntil"] = self.fx.clock.ms + 3600000  # a forged field on another kind does nothing
        with self.m.lock():
            self.m.put(r)
        self.assertEqual(self.m.deliver(self.m.get(rec["id"]), self.fold()), "limit")

    def test_never_jarvis_never_i7_never_off_the_allowlist(self):
        self.allow("*")  # "*" lets every claude-server-* name pass the list: the own checks keep these two out
        for name, why_has in ((JARVIS, "sám sobě"), ("claude-server-x-yolo--PRODdebug", "PROD")):
            rec, why = self.m.queue_switch(name, "x", "sw-1", self.fx.clock.ms)
            self.assertIsNone(rec)
            self.assertIn(why_has, why or "")
        self.allow(OTHER)
        rec, why = self.m.queue_switch(TARGET, "x", "sw-1", self.fx.clock.ms)
        self.assertIn("mail-allow", why)

    def test_not_counted_as_jarvis_own_step(self):
        self.queued(self.fx.clock.ms + JS.DELIVER_MS)
        self.assertEqual(self.m.auto_steps(0), [])
        items, _ = M.digest_items(self.env, 0, self.fx.clock.ms)
        self.assertEqual([i for i in items if i["kind"] in ("mail-auto", "mail-approved")], [])


class DaemonTest(WorkerBase):
    def test_jarvis_d_runs_the_worker_and_keeps_its_state(self):
        import jarvis_d
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        d = jarvis_d.Daemon(self.env)
        d.tick()
        st = J.read_json(self.env.path("d-state.json"))
        self.assertIn(r["id"], st["sw"]["req"])
        self.assertTrue(st["sw"]["req"][r["id"]].get("takenAt"))



# ---------------------------------------------------------------------------------------------------------- kolo 2

class ErrorCodeTest(unittest.TestCase):
    """02-dodatek: `error` is "<code>" or "<code>: <detail>"; every code and every detail form has Lukáš's words."""

    def test_every_code_and_detail_is_said_in_czech(self):
        for err, want in (("nologin", "cílový účet není přihlášený"),
                          ("mismatch", "běžící session nesedí s tabem aplikace (režim, model nebo konverzace)"),
                          ("notallowed", "cílový účet není mezi povolenými účty složky"),
                          ("respawnfail", "restart session se nepovedl"),
                          ("typefail", "session po restartu nenaběhla"),
                          ("transcript", "konverzaci session jsem na cílovém účtu nenašel, nic jsem nespustil"),
                          ("unknown", "nevím, jestli proběhl"),
                          ("mismatch: conversation", "běžící session nesedí s tabem aplikace: v session běží jiná "
                                                     "konverzace"),
                          ("mismatch: panes", "běžící session nesedí s tabem aplikace: session má víc panelů"),
                          # V7: the app's details in Lukáš's words
                          ("mismatch: mode bypassPermissions", "běžící session nesedí s tabem aplikace: session běží "
                                                               "v jiném režimu"),
                          ("mismatch: model opus", "běžící session nesedí s tabem aplikace: session běží s jiným "
                                                   "modelem"),
                          ("mismatch: modelx", "běžící session nesedí s tabem aplikace (modelx)"),
                          ("mismatch: flags", "běžící session nesedí s tabem aplikace: session běží s jinými "
                                              "oprávněními"),
                          ("notallowed: lukas-kontexta-cz is outside the folder policy of /home/u/rag",
                           "cílový účet není mezi povolenými účty složky"),
                          ("notallowed: something else", "cílový účet není mezi povolenými účty složky"),
                          ("nologin: x@y", "cílový účet není přihlášený"),
                          ("mismatch:conversation", "běžící session nesedí s tabem aplikace: v session běží jiná "
                                                    "konverzace")):
            self.assertEqual(JS.error_cz(err), want, err)
        self.assertEqual(len(JS.ERROR_CZ), 7)
        # V7: the two refusals of the app that are no policy name the session (rozhodnuti-srv.md, word for word)
        self.assertEqual(JS.error_cz("notallowed: PROD/DB-/deploy/Proxmox session", "kd"),
                         "kd je PROD/DB-/deploy/Proxmox session, tu nikdy nepřesouvám")
        self.assertEqual(JS.error_cz("notallowed: a local-model session has no account to move", "loc"),
                         "loc běží na lokálním modelu, účet se tam nepřepíná")
        self.assertIn("aplikace hlásí", JS.error_cz("busy"))

    def test_golden_false_result_is_said_in_czech(self):
        fx = Fx()
        self.addCleanup(fx.close)
        env = fx.env()
        JS.ensure(env)
        with open(os.path.join(FIX, "session-switch", "result-false.json"), "rb") as f:
            raw = f.read()
        self.assertEqual(raw, b'{"id":"sw-20261207T071000-3f9a","tmux":"claude-server-claude-remote-yolo--crd-b1b",'
                              b'"to":"lukas-kontexta-cz","by":"app:ddb2182869","at":1796627442000,"ok":false,'
                              b'"error":"mismatch: conversation"}\n')
        with open(JS.path(env, "sw-20261207T071000-3f9a", "result.json"), "wb") as f:
            f.write(raw)
        r = JS.read_result(env, "sw-20261207T071000-3f9a")
        self.assertEqual(JS.error_cz(r["error"]), "běžící session nesedí s tabem aplikace: v session běží jiná konverzace")


class IntentTest(unittest.TestCase):
    """S14 + K1: only a whole order "Přesuň X na Y" moves at once; a negation, a question, an infinitive, "switch" or
    any other wording is none."""
    SESSIONS = {"claude-server-crd-yolo--crd-b1b": {"short": "crd-b1b"},
                "claude-server-jarvis-test--jarvis-test": {"short": "jarvis-test"}}
    ACCOUNTS = ["default", "hanakl@nekrachni.cz", "lukas-kontexta-cz"]

    def test_sentences(self):
        for text, sw, lim in (("Tu session nechci přepnout", False, False),
                              ("Nemusíš ji přesunout", False, False),
                              ("Proč chceš přesunout crd-b1b? Ne, nedělej to.", False, False),
                              ("V crd-b1b oprav ten switch v parseru.", False, False),
                              ("move crd-b1b", False, False),
                              ("Kolik to co stojí? A přepni mi to do češtiny.", False, False),
                              ("Přesuň je na ten účet, co má ještě usage", False, False),  # K1: no session named
                              ("crd-b1b nechci přepnout na jiný účet, nech ji na limitu.", False, True),
                              ("Ne, crd-b1b nepřesouvej.", False, False),
                              ("přesuň crd-b1b?", False, False),
                              ("přesuň crd-b1b na default?", False, False),
                              ("Ne, přesuň crd-b1b na default.", False, False),
                              ("přesuň ty na limitu", False, True),  # K1: no account
                              ("přesuň ty na limitu na jiný účet", True, True),
                              ("přesuň všechny na limitu na volný účet!", True, True),
                              ("přesuňte ty sessions, co stojí", False, True),
                              ("Převeď ty, co stojej, na jiný účet.", False, True),
                              ("presunte crd-b1b na default", True, False),
                              # V2: "presun" is the noun too
                              ("presun crd-b1b na default", False, False),
                              ("presun jarvis-test na lukas-kontexta-cz", False, False),
                              ("přesuň crd-b1b, ne", False, False),
                              ("přesuň crd-b1b na default, ne", False, False),
                              ("Přesuň crd-b1b na hanakl@nekrachni.cz", True, False),
                              ("Přesuň crd-b1b na HANAKL@nekrachni.cz.", True, False),
                              ("Přesuň crd-b1b na lukas-kontexta", False, False),  # K1: no account of this box
                              ("Nechci čekat\npřesuň crd-b1b na default", False, False),
                              ("prepnete crd-b1b na default", True, False),
                              ("Nejdřív přesuň crd-b1b na default.", False, False),
                              ("přepni ty vyčerpané", False, True)):
            d = JO.intents(text, self.SESSIONS, self.ACCOUNTS)
            self.assertEqual((d["switchIntent"], d["limitedIntent"]), (sw, lim), text)
            self.assertEqual(d["switchLimited"], sw and lim, text)
            self.assertEqual(d["switchNamed"], ["claude-server-crd-yolo--crd-b1b"] if sw and "crd" in text else [],
                             text)


class Round2Test(WorkerBase):
    def named_in_status(self):
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"short": J.short_name(TARGET), "limit": {"ms": LIMIT_MS}}}}, f)

    def rec_of(self, name, ev):
        return [e for e in self.ledger(ev) if e.get("name") == name]

    # ---- S1
    def test_s1_background_on_the_limit_named_goes_with_the_warning_said_twice(self):
        self.resp("facts." + TARGET, TO.facts(procs=(1, "node")))
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        short = J.short_name(TARGET)
        self.assertIn(f"Pozor, restart ukončí workflow a procesy, které v {short} běží.", out)
        r = list(self.requests().values())[0]
        self.assertTrue(self.rec_of(TARGET, "switch-request")[0].get("warn"))
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        self.assertEqual(self.alerts()[0]["text"], f"Přesunul jsem {short} na účet lukas-kontexta (50 % týdne). "
                                                   f"Restart ukončil workflow a procesy, které v {short} běžely.")

    def test_s1_background_via_ty_na_limitu_without_the_name_is_a_proposal(self):
        self.resp("facts." + TARGET, TO.facts(procs=(1, "node")))
        self.prompt_says(switch=True, limited_intent=True, limited=[TARGET], named=[])
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertIn("nejmenoval jménem", out)
        self.assertEqual(self.requests(), {})

    def test_s1_no_warning_without_work(self):
        rc, out, err = self.switch(TARGET)
        self.assertNotIn("Pozor", out)
        self.assertIsNone(self.rec_of(TARGET, "switch-request")[0].get("warn"))

    # ---- S2
    def test_s2_five_per_prompt_add_up_over_calls(self):
        self.fx.environs[300] = {}
        self.prompt_says(switch=False)
        for _ in range(2):
            rc, out, err = self.switch(TARGET, OTHER)
            self.assertEqual(rc, 0, err)
        rc, _, err = self.switch(TARGET, OTHER)
        self.assertEqual(rc, 2)
        self.assertIn("nejvýš 5 přesouvaných sessions dohromady", err)
        self.assertEqual(len([r for r in self.ops.all() if r["kind"] == "switch"]), 2)
        # another prompt starts again
        self.prompt_says(switch=False, pid="p-def")
        self.assertEqual(self.switch(TARGET, OTHER)[0], 0)

    def test_p60_three_actions_per_prompt(self):
        self.prompt_says(switch=False)
        for _ in range(3):
            self.assertEqual(self.switch(TARGET)[0], 0)
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nejvýš 3 akce se sessions", err)

    # ---- S3
    def test_s3_mail_queued_before_the_switch_does_not_stop_the_instruction(self):
        for i in range(3):
            rec, why = self.m.send_approved(TARGET, f"Oprav to {i}.", by="test")
            self.assertIsNone(why)
        self.fx.clock.advance(1)
        r = self.request()
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        mails = self.switch_mail()
        self.assertEqual(len(mails), 1)
        self.assertEqual(mails[0]["state"], "queued")
        self.assertNotIn("neposlal", self.alerts()[0]["text"])

    def test_s3_the_resume_goes_first_and_does_not_count(self):
        r = self.request()
        self.fx.clock.advance(1)
        rec, why = self.m.send_auto("resume", TARGET, M.AUTO_RESUME_TEXT, not_before=self.fx.clock.ms + 3600000,
                                    extra={"afterLimit": True, "limitMs": LIMIT_MS})
        self.assertIsNone(why)
        for i in range(2):
            self.assertIsNone(self.m.send_approved(TARGET, f"Oprav to {i}.", by="test")[1])
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        self.assertEqual(self.m.get(rec["id"])["state"], "cancelled")
        self.assertEqual(len(self.switch_mail()), 1)
        led = [e.get("ev") for e in self.m.ledger(0) if e.get("ev") in ("cancelled", "switch-queued")]
        self.assertEqual(led, ["cancelled", "switch-queued"])

    def test_s3_mail_queued_after_the_ask_still_counts(self):
        r = self.request()
        self.fx.clock.advance(1)
        for i in range(3):
            self.assertIsNone(self.m.send_approved(TARGET, f"Oprav to {i}.", by="test")[1])
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        self.assertEqual(self.switch_mail(), [])
        self.assertIn(f"Pokyn pokračovat do {J.short_name(TARGET)} jsem neposlal", self.alerts()[0]["text"])

    # ---- S4
    def test_s4_an_account_jarvis_chose_is_a_proposal(self):
        self.login("lukashanak@kontexta.cz")
        self.fx.usage("lukashanak@kontexta.cz", 70, 85)
        rc, out, err = self.switch(TARGET, "--to", "lukashanak@kontexta.cz")
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertIn("účet vybral Jarvis, ne pořadí", out)
        self.assertEqual(self.requests(), {})
        # the account the order picks goes at once even when named by --to
        rc, out, err = self.switch(TARGET, "--to", KONTEXTA)
        self.assertEqual(rc, 0, err)
        self.assertIn("Požádal jsem", out)

    def test_s4_from_lukas_shell_at_once(self):
        self.login("lukashanak@kontexta.cz")
        self.fx.usage("lukashanak@kontexta.cz", 70, 85)
        rc, out, err = self.switch(TARGET, "--to", "lukashanak@kontexta.cz", env=self.app_env())
        self.assertEqual(rc, 0, err)
        self.assertEqual([r["to"] for r in self.requests().values()], ["lukashanak@kontexta.cz"])

    # ---- S5
    def test_s5_a_limit_after_the_switch_stops_the_instruction(self):
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"limit": {"ms": LIMIT_MS, "text": "resets 4pm (UTC)"}}}}, f)
        r = self.request()
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        rec = self.switch_mail()[0]
        fold = J.fold_events_file(self.env, ignore=JARVIS)
        self.fx.clock.advance(5)
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"limit": {"ms": LIMIT_MS, "lastHitMs": self.fx.clock.ms - 1000,
                                                       "text": "resets 9pm (UTC)"}}}}, f)
        self.assertEqual(self.m.deliver(self.m.get(rec["id"]), fold), "limit")
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"limit": {"ms": LIMIT_MS, "text": "resets 4pm (UTC)"}}}}, f)
        self.assertNotEqual(self.m.deliver(self.m.get(rec["id"]), fold), "limit")
        self.assertTrue(any(c[0] == "paste-buffer" for c in self.tm.calls))

    def test_n22_the_window_is_fifteen_minutes(self):
        r = self.request()
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        rec = self.switch_mail()[0]
        self.assertEqual(rec["ignoreLimitBefore"], self.fx.clock.ms)
        self.assertEqual(rec["ignoreLimitUntil"] - rec["ignoreLimitBefore"], 15 * 60 * 1000)

    # ---- S6
    def test_s6_an_answer_jarvis_d_has_not_read_starts_the_cooldown(self):
        r = self.request()
        self.answer(r["id"], True)
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("před méně než 2 hodinami", err)
        self.assertEqual(self.requests(), {})

    def test_s6_a_false_answer_not_read_yet_is_still_open(self):
        r = self.request()
        self.answer(r["id"], False, "mismatch: conversation")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("už čeká žádost " + r["id"], err)
        self.tick()  # now jarvis-d read it: failed, no cooldown
        self.assertEqual(self.switch(TARGET)[0], 0)

    def test_s6_a_lost_claim_counts_into_the_cooldown(self):
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        self.fx.clock.advance(11 * 60)
        self.respawned(resume=False)  # somewhere between: no answer yet
        self.tick()
        self.assertTrue(self.ledger("switch-lost"))
        self.assertFalse(self.ledger("switch-done"))
        self.fx.usage(KONTEXTA, 20, 50)
        self.fx.usage("default", 10, 10)
        self.prompt_says(switch=True, named=[TARGET])
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("před méně než 2 hodinami", err)

    def test_n38_a_null_answer_counts_into_the_cooldown(self):
        with self.ops.lock():
            self.ops.log("switch-request", sw="sw-20261207T030000-aaaa", name=TARGET)
            self.ops.log("switch-result", sw="sw-20261207T030000-aaaa", name=TARGET, ok=None)
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("před méně než 2 hodinami", err)

    def test_n09_in_the_middle_of_the_cooldown(self):
        with self.ops.lock():
            self.ops.log("switch-request", sw="sw-20261207T020000-aaaa", name=TARGET)
        with open(os.path.join(self.fx.state, "ops", "ledger.jsonl"), "a") as f:
            f.write(json.dumps({"at": self.fx.clock.ms - 3600 * 1000, "ev": "switch-done",
                                "sw": "sw-20261207T020000-aaaa", "outcome": "switched"}) + "\n")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("před méně než 2 hodinami", err)

    def test_n43_a_limit_before_the_switch_is_no_relapse(self):
        with self.ops.lock():
            self.ops.log("switch-request", sw="sw-20261207T020000-aaaa", name=TARGET)
        with open(os.path.join(self.fx.state, "ops", "ledger.jsonl"), "a") as f:
            f.write(json.dumps({"at": LIMIT_MS + 5 * 60 * 1000, "ev": "switch-done",
                                "sw": "sw-20261207T020000-aaaa", "outcome": "switched"}) + "\n")
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("před méně než 2 hodinami", err)
        self.assertNotIn("hned po přesunu", err)

    def test_n25_an_expired_unclaimed_request_is_no_longer_open(self):
        r = self.request()
        self.fx.clock.advance(JS.REQUEST_TTL_MS / 1000 + 1)
        undone = self.ops.switch_history(TARGET, self.fx.clock.ms)[2]
        self.assertEqual(undone, {r["id"]})
        self.assertIsNone(JS.pending_for(self.env, TARGET, self.fx.clock.ms, undone))

    # ---- S7
    def test_s7_a_restart_of_jarvis_d_does_nothing_twice(self):
        r = self.request()
        self.answer(r["id"], True)
        self.respawned()
        w = self.worker()
        saved = json.loads(json.dumps(w.state))
        w.tick(self.sessions(), self.fx.clock.ms, J.read_usage(self.env, self.fx.clock.ms))
        self.fx.clock.advance(5)
        w2 = JS.SwitchWorker(self.env, saved, mail=self.m)  # d-state.json was never written
        w2.tick(self.sessions(), self.fx.clock.ms, J.read_usage(self.env, self.fx.clock.ms))
        self.assertEqual(len(self.switch_mail()), 1)
        self.assertEqual(len(self.alerts()), 1)
        self.assertEqual(w2.state["req"][r["id"]]["final"], "switched")

    def test_s7_one_instruction_per_switch(self):
        a, why = self.m.queue_switch(TARGET, "Pokračuj.", "sw-20261207T071000-3f9a", self.fx.clock.ms + 60000)
        self.assertIsNone(why)
        self.fx.clock.advance(1)
        b, why = self.m.queue_switch(TARGET, "Pokračuj.", "sw-20261207T071000-3f9a", self.fx.clock.ms + 60000)
        self.assertIsNone(why)
        self.assertEqual(a["id"], b["id"])
        self.assertEqual(len(self.switch_mail()), 1)

    # ---- S8
    def test_s8_a_claim_is_decided_at_the_latest_verify_after_expiry(self):
        r = self.request()
        self.fx.clock.advance(9 * 60)
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        self.fx.clock.advance(4 * 60 + 1)  # expires + 3 min + 1 s, 4 min after the claim was seen
        self.tick()
        self.assertEqual(self.alerts()[0]["text"], f"Přesun {J.short_name(TARGET)} aplikace vzala, ale nedokončila; "
                                                   f"session zůstala na účtu výchozí.")

    def test_n35_a_claim_given_back_starts_its_ten_minutes_again(self):
        r = self.request()
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        os.rename(JS.path(self.env, r["id"], "taken"), JS.path(self.env, r["id"], "json"))
        self.fx.clock.advance(60)
        self.tick()
        self.fx.clock.advance(7 * 60)
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))
        self.tick()
        self.fx.clock.advance(2 * 60 + 30)  # 10.5 min after the first claim, 2.5 min after the second
        self.tick()
        self.assertTrue(os.path.exists(JS.path(self.env, r["id"], "taken")))
        self.assertEqual(self.alerts(), [])

    def test_n21_verify_is_three_minutes(self):
        r = self.request()
        self.answer(r["id"], True)
        self.tick()
        self.fx.clock.advance(179)
        self.tick()
        self.assertEqual(self.alerts(), [])
        self.fx.clock.advance(2)
        self.tick()
        self.assertIn("neověřil", self.alerts()[0]["text"])

    # ---- S9
    def test_s9_expiry_loses_to_the_apps_claim(self):
        r = self.request()
        self.fx.clock.advance(JS.REQUEST_TTL_MS / 1000 + 1)
        os.rename(JS.path(self.env, r["id"], "json"), JS.path(self.env, r["id"], "taken"))  # the app's mv won
        with mock.patch.object(JS, "listing", lambda env: {r["id"]: {"json"}}):  # listed just before
            self.tick()
        self.assertEqual(self.alerts(), [])
        self.assertFalse(self._wst["req"][r["id"]].get("final"))
        self.respawned()
        with open(JS.path(self.env, r["id"], "result.json"), "w") as f:
            json.dump({"id": r["id"], "tmux": TARGET, "to": KONTEXTA, "by": "app:t", "at": self.fx.clock.ms,
                       "ok": True}, f)
        self.tick()
        self.assertEqual(len(self.switch_mail()), 1)

    # ---- S10
    def test_s10_a_foreign_answer_goes(self):
        JS.ensure(self.env)
        rid = "sw-20261207T071000-beef"
        with open(JS.path(self.env, rid, "result.json"), "w") as f:
            json.dump({"id": rid, "tmux": OTHER, "to": KONTEXTA, "ok": True}, f)
        self.tick()
        self.assertFalse(os.path.exists(JS.path(self.env, rid, "result.json")))
        self.assertIn(f"zapsal někdo jiný než já ({J.short_name(OTHER)})", self.alerts()[0]["text"])
        with open(JS.path(self.env, rid, "result.json"), "w") as f:  # again: removed, told once
            json.dump({"id": rid, "ok": True}, f)
        self.tick()
        self.assertFalse(os.path.exists(JS.path(self.env, rid, "result.json")))
        self.assertEqual(len(self.alerts()), 1)

    def test_s10_a_known_request_survives_the_ledgers_rotation(self):
        r = self.request()
        self.tick()
        led = os.path.join(self.fx.state, "ops", "ledger.jsonl")
        J.atomic_write(led, json.dumps({"at": self.fx.clock.ms, "ev": "other"}) + "\n")  # rotated, line gone
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        self.assertEqual(len(self.switch_mail()), 1)
        self.assertNotIn("někdo jiný", " ".join(a["text"] for a in self.alerts()))
        self.assertTrue(os.path.exists(JS.path(self.env, r["id"], "result.json")))

    def test_s10_each_tick_reads_only_new_lines(self):
        self.request()
        self.tick()
        led = os.path.join(self.fx.state, "ops", "ledger.jsonl")
        self.assertEqual(self._wst["led"]["pos"], os.path.getsize(led))
        # an old line rewritten in place (same file, same size) is never read again: a request it names is foreign
        with open(led, "rb") as f:
            lines = f.read().split(b"\n")
        rid = "sw-20261207T071000-cafe"
        fake = json.dumps({"at": self.fx.clock.ms, "ev": "switch-request", "sw": rid, "name": OTHER, "pad": ""})
        fake = fake[:-2] + "x" * (len(lines[0]) - len(fake.encode())) + '"}'
        self.assertEqual(len(fake.encode()), len(lines[0]))
        with open(led, "r+b") as f:
            f.write(fake.encode())
        with open(JS.path(self.env, rid, "json"), "w") as f:
            f.write(JS.request_text(JS.build_request(rid, self.fx.clock.ms, OTHER, OTHER_SID, KONTEXTA, PERSONAL,
                                                     "x", None)))
        self.tick()
        self.assertIn("zapsal někdo jiný", self.alerts()[0]["text"])
        # a lost state reads the whole ledger once
        self._wst = None
        self.assertNotIn(rid, self.worker().state["req"])
        w = self.worker()
        w.tick(self.sessions(), self.fx.clock.ms, None)
        self.assertIn(rid, w.state["req"])

    # ---- S11
    def test_s11_yes_keeps_the_sentences_account_or_nothing(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        self.assertIn("na účet lukas-kontexta", p["title"])
        self.login("lukashanak@kontexta.cz")
        self.fx.usage("lukashanak@kontexta.cz", 10, 10)
        self.fx.usage(KONTEXTA, 85, 50)
        self.ops.decide(p["id"], True, "app:x", run=False)
        rec, msg = self.ops.run(p["id"])
        self.assertEqual(rec["state"], "failed")
        self.assertIn("lukas-kontexta má 85 % za 5 h", msg)
        self.assertEqual(self.requests(), {})

    def test_s11_yes_after_the_account_left_the_policy(self):
        self.fx.cwds[200] = self.proj["rag"]
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        self.assertIn("na účet lukas-kontexta", p["title"])
        with open(os.path.join(self.fx.cr, "folder-policies.json"), "w") as f:
            json.dump({"rag": {"allowedAccountSlugs": [PERSONAL]}}, f)
        self.ops.decide(p["id"], True, "app:x", run=False)
        rec, msg = self.ops.run(p["id"])
        self.assertEqual(rec["state"], "failed")
        self.assertIn("už není mezi povolenými účty složky", msg)
        self.assertEqual(self.requests(), {})

    # ---- S12
    def test_s12_only_the_moved_sessions_resume_goes(self):
        mine, why = self.m.send_auto("resume", TARGET, M.AUTO_RESUME_TEXT, not_before=self.fx.clock.ms + 3600000,
                                     extra={"afterLimit": True, "limitMs": LIMIT_MS})
        self.assertIsNone(why)
        other, why = self.m.send_auto("resume", OTHER, M.AUTO_RESUME_TEXT, not_before=self.fx.clock.ms + 3600000,
                                      extra={"afterLimit": True, "limitMs": LIMIT_MS})
        self.assertIsNone(why)
        r = self.request()
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        self.assertEqual(self.m.get(mine["id"])["state"], "cancelled")
        self.assertEqual(self.m.get(other["id"])["state"], "queued")

    # ---- S13
    def test_s13_nowhere_to_go(self):
        self.fx.usage(KONTEXTA, 85, 50)
        self.fx.usage(PERSONAL, 10, 95)
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("nemám kam", err)
        self.assertEqual(self.requests(), {})

    # ---- S14
    def test_s14_a_negation_naming_the_session_is_no_order(self):
        self.named_in_status()
        self.lukas_says(f"{J.short_name(TARGET)} nechci přepnout na jiný účet, nech ji na limitu.")
        lp = self.m.last_prompt()
        self.assertEqual(lp["named"], [TARGET])
        self.assertFalse(lp["switchIntent"])
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Návrh x-", out)
        self.assertEqual(self.requests(), {})

    def test_s14_the_word_switch_is_no_order(self):
        self.named_in_status()
        self.lukas_says(f"V {J.short_name(TARGET)} oprav ten switch v parseru.")
        self.assertFalse(self.m.last_prompt()["switchIntent"])
        rc, out, err = self.switch(TARGET)
        self.assertIn("Návrh x-", out)
        self.assertEqual(self.requests(), {})

    def test_s14_an_order_naming_the_session_goes(self):
        self.named_in_status()
        self.lukas_says(f"Přesuň {J.short_name(TARGET)} na jiný účet.")
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Požádal jsem", out)

    def test_s14_a_price_question_names_no_limited_session(self):
        self.named_in_status()
        self.lukas_says("Kolik to co stojí? A přepni mi to do češtiny.")
        lp = self.m.last_prompt()
        self.assertFalse(lp["limitedIntent"])
        self.assertEqual(lp["limited"], [])
        rc, out, err = self.switch(TARGET)
        self.assertIn("Návrh x-", out)

    # ---- S15
    def policy(self, raw):
        self.fx.cwds[200] = self.proj["rag"]
        with open(os.path.join(self.fx.cr, "folder-policies.json"), "w") as f:
            f.write(raw)

    def test_s15_a_policy_of_accounts_this_box_lacks_is_closed(self):
        self.policy(json.dumps({"rag": {"allowedAccountSlugs": ["nikdo@nikde.cz"]}}))
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("žádný z povolených účtů složky na tomhle serveru není", err)

    def test_s15_a_policy_file_not_read_whole_is_closed(self):
        for raw in ("", "[]", "{nope", json.dumps({"_note": "x", "rag": {"allowedAccountSlugs": [KONTEXTA]}}),
                    json.dumps({"/home/old": None}), json.dumps({"rag": {"allowedAccountSlugs": KONTEXTA}})):
            self.policy(raw)
            rc, _, err = self.switch(TARGET)
            self.assertEqual(rc, 2, raw)
            self.assertIn("politiku složek nepřečtu", err)
        self.assertEqual(self.requests(), {})

    def test_s15_no_file_or_an_empty_object_is_no_policy(self):
        os.unlink(os.path.join(self.fx.cr, "folder-policies.json"))
        self.assertEqual(JO.switch_policy(self.env, self.proj["rag"]), (None, [], None))
        self.policy("{}")
        self.assertEqual(JO.switch_policy(self.env, self.proj["rag"]), (None, [], None))
        self.assertEqual(self.switch(TARGET)[0], 0)

    def test_s15_k07_temp_files_go(self):
        JS.ensure(self.env)
        d = JS.sdir(self.env)
        ages = {".tmp.old": 3601, ".tmp.new": 3500, ".sw-20261207T071000-3f9a.result.tmp": 601,
                ".sw-20261207T071000-3f9b.result.tmp": 500}
        for n, age in ages.items():
            with open(os.path.join(d, n), "w") as f:
                f.write("x")
            t = self.fx.clock.ms / 1000 - age
            os.utime(os.path.join(d, n), (t, t))
        self.tick()
        self.assertEqual(sorted(n for n in os.listdir(d) if n in ages),
                         [".sw-20261207T071000-3f9b.result.tmp", ".tmp.new"])

    # ---- S16
    def test_n24_running_on_needs_the_registry(self):
        s = {"pid": 200}
        self.assertEqual(JS.running_on(self.env, s, TARGET_SID), (None, False))
        self.assertEqual(JS.running_on(self.env, dict(s, verified=True), TARGET_SID), ("default", True))
        self.assertEqual(JS.running_on(self.env, dict(s, noRegistry=True), TARGET_SID), ("default", True))
        self.assertEqual(JS.running_on(self.env, dict(s, verified=True, state="dead"), TARGET_SID), (None, False))

    def test_p27_switches_of_yesterday_do_not_count(self):
        os.makedirs(os.path.join(self.fx.state, "ops"), exist_ok=True)
        with open(os.path.join(self.fx.state, "ops", "ledger.jsonl"), "a") as f:
            for i in range(20):
                f.write(json.dumps({"at": self.fx.clock.ms - 26 * 3600 * 1000, "ev": "switch-request",
                                    "sw": f"sw-20261206T0{i:05d}-abcd", "name": "x"}) + "\n")
        self.assertEqual(self.ops.switches_today(self.fx.clock.ms), 0)
        self.assertEqual(self.switch(TARGET)[0], 0)

    def test_p59_two_processes_one_request(self):
        import subprocess
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = [r for r in self.ops.all() if r["kind"] == "switch"][0]
        self.ops.decide(p["id"], True, "app:x", run=False)
        now = self.fx.clock.ms
        other = JS.build_request(JS.new_id(now), now, TARGET, TARGET_SID, "default", KONTEXTA, "x", None)
        JS.ensure(self.env)
        script = ("import fcntl, os, sys, time\n"
                  "lock, target, text = sys.argv[1:4]\n"
                  "with open(lock, 'a+') as f:\n"
                  "    fcntl.flock(f.fileno(), fcntl.LOCK_EX)\n"
                  "    print('ready', flush=True)\n"
                  "    sys.stdin.readline()\n"
                  "    time.sleep(0.3)\n"
                  "    with open(target + '.part', 'w') as g:\n"
                  "        g.write(text)\n"
                  "    os.replace(target + '.part', target)\n"
                  "    fcntl.flock(f.fileno(), fcntl.LOCK_UN)\n")
        proc = subprocess.Popen([sys.executable, "-I", "-c", script, os.path.join(JS.sdir(self.env), ".lock"),
                                 JS.path(self.env, other["id"], "json"), JS.request_text(other)],
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.addCleanup(lambda: proc.poll() is None and proc.kill())
        self.assertEqual(proc.stdout.readline().strip(), "ready")
        plan = JO.Ops.switch_plan

        def plan_then_go(ops, name, *a, **kw):
            res = plan(ops, name, *a, **kw)
            proc.stdin.write("go\n")
            proc.stdin.flush()
            return res
        with mock.patch.object(JO.Ops, "switch_plan", plan_then_go):
            rec, msg = self.ops.run(p["id"])
        proc.wait(timeout=20)
        proc.stdin.close()
        proc.stdout.close()
        self.assertEqual(rec["state"], "failed")
        self.assertIn("už čeká žádost " + other["id"], msg)
        self.assertEqual(list(self.requests()), [other["id"]])

    def test_k03_q02_q09_accounts_and_personal_file(self):
        self.assertEqual(JO.slot_from_environ(self.env, {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.home, ".claude")}),
                         "default")
        self.assertEqual(JO.slot_from_environ(self.env, {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.home, ".claude/")}),
                         "default")
        self.assertEqual(JO.personal_accounts(self.env), {PERSONAL})
        os.unlink(os.path.join(self.fx.state, "personal-accounts"))
        self.assertEqual(JO.personal_accounts(self.env), set())
        with open(os.path.join(self.fx.state, "personal-accounts"), "w") as f:
            f.write(KONTEXTA + "\n")
        self.assertEqual(JO.personal_accounts(self.env), {KONTEXTA})

    def test_k08_vycerpane_names_the_limited(self):
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"limit": {"ms": LIMIT_MS}}}}, f)
        self.lukas_says("přesuň ty vyčerpané")
        self.assertEqual(self.m.last_prompt()["limited"], [TARGET])


class Round3Test(WorkerBase):
    """03-dodatek-po-overeni.md: the second claim (`.running`, V1) and V2-V8."""

    def claim(self, rid):
        os.rename(JS.path(self.env, rid, "json"), JS.path(self.env, rid, "taken"))

    def run_claim(self, rid):
        """The app's second claim right before its respawn (`mv -n <id>.taken <id>.running`)."""
        os.rename(JS.path(self.env, rid, "taken"), JS.path(self.env, rid, "running"))

    def proposal(self):
        return [r for r in self.ops.all() if r["kind"] == "switch"][-1]

    def yes(self, p):
        self.ops.decide(p["id"], True, "app:x", run=False)
        return self.ops.run(p["id"])

    # ---- V1
    def test_v1_running_without_a_result_is_never_said_to_have_stayed(self):
        r = self.request()
        self.fx.clock.advance(9 * 60 + 50)  # claimed 10 s before `expires`
        self.claim(r["id"])
        self.tick()
        self.fx.clock.advance(60)
        self.run_claim(r["id"])
        self.tick()
        self.assertTrue(os.path.exists(JS.path(self.env, r["id"], "running")))  # never removed before a decision
        self.fx.clock.advance(JS.TAKEN_WAIT_MS / 1000 + 1)  # past expires + 10 min, the process still on default
        self.tick()
        self.assertFalse(os.path.exists(JS.path(self.env, r["id"], "running")))  # G4 N6: decided, it goes
        self.assertEqual(self.ledger("switch-lost"), [])
        says = self.alerts()
        self.assertEqual(len(says), 1)
        self.assertNotIn("zůstala", says[0]["text"])
        self.assertEqual(says[0]["text"], f"Přesun {J.short_name(TARGET)} na účet lukas-kontexta jsem neověřil: "
                                          "aplikace ho spustila, ale výsledek nenapsala; session běží na účtu výchozí.")
        self.assertEqual(self.switch_mail(), [])

    def test_v1_running_and_the_process_on_the_target_is_a_switch(self):
        r = self.request()
        self.claim(r["id"])
        self.tick()
        self.run_claim(r["id"])
        self.tick()
        self.assertEqual(self.alerts(), [])
        self.fx.clock.advance(JS.VERIFY_MS / 1000 - 1)
        self.tick()
        self.assertEqual(self.alerts(), [])  # within VERIFY_MS of the first sight of `.running`: no word yet
        self.respawned()
        self.tick()
        self.assertEqual(len(self.switch_mail()), 1)
        self.assertIn("Přesunul jsem", self.alerts()[0]["text"])

    def test_v1_the_apps_second_claim_wins_the_race_with_lost(self):
        r = self.request()
        self.fx.clock.advance(9 * 60 + 50)
        self.claim(r["id"])
        self.tick()
        self.fx.clock.advance(4 * 60)  # past expires + VERIFY_MS: the claim is to be called lost
        self.run_claim(r["id"])  # ... but the app's `mv` came first, after jarvis-d listed the directory
        with mock.patch.object(JS, "listing", return_value={r["id"]: {"taken"}}):
            self.tick()
        self.assertEqual(self.ledger("switch-lost"), [])
        self.assertEqual(self.alerts(), [])
        self.assertTrue(os.path.exists(JS.path(self.env, r["id"], "running")))
        self.respawned()
        self.tick()
        self.assertIn("Přesunul jsem", self.alerts()[0]["text"])

    def test_v1_a_result_is_read_before_running_and_running_goes_with_it(self):
        r = self.request()
        self.claim(r["id"])
        self.run_claim(r["id"])
        self.tick()
        with open(JS.path(self.env, r["id"], "result.json"), "w") as f:
            json.dump({"id": r["id"], "tmux": TARGET, "to": KONTEXTA, "by": "app:t", "at": self.fx.clock.ms,
                       "ok": False, "error": "typefail"}, f)
        self.tick()
        self.assertFalse(os.path.exists(JS.path(self.env, r["id"], "running")))
        self.assertEqual(self.alerts()[0]["text"], f"Přesun {J.short_name(TARGET)} se nepovedl: session po restartu "
                                                   "nenaběhla.")

    def test_v1_running_is_an_open_request(self):
        r = self.request()
        self.claim(r["id"])
        self.run_claim(r["id"])
        self.tick()
        self.assertEqual(JS.pending_for(self.env, TARGET, self.fx.clock.ms, self.ops.switch_history(
            TARGET, self.fx.clock.ms)[2]), r["id"])
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn(f"už čeká žádost {r['id']}", err)

    # ---- V2
    def test_v2_the_noun_or_a_later_negation_is_no_order(self):
        short = J.short_name(TARGET)
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"short": short, "limit": {"ms": LIMIT_MS}}}}, f)
        for text in (f"presun {short} zatim nedelej", f"přesuň {short}, ne", f"presun {short} na lukas-kontexta"):
            self.lukas_says(text)
            self.assertFalse(self.m.last_prompt()["switchIntent"], text)
            rc, out, err = self.switch(TARGET)
            self.assertEqual(rc, 0, err)
            self.assertIn("Návrh x-", out, text)
            self.assertEqual(self.requests(), {})

    # ---- V3
    def test_v3_the_warning_is_part_of_the_sentence_lukas_says_yes_to(self):
        self.resp("facts." + TARGET, TO.facts(procs=(1, "node")))
        self.lukas_says("Přesuň je na ten účet, co má ještě usage.")
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        p = self.proposal()
        short = J.short_name(TARGET)
        base = f"Přesunu {short} na účet lukas-kontexta (50 % týdne)."
        self.assertEqual(p["title"], base + f" Pozor, restart ukončí workflow a procesy, které v {short} běží.")
        self.assertIn("doslova a skonči tím: „" + p["title"] + " Ano?“", out)
        self.lukas_says("ano", said="Pane, " + base + " Ano?")
        self.assertEqual(self.ops.get(p["id"])["state"], "proposed")  # the warning was not said: no yes
        self.lukas_says("ano", said="Pane, " + p["title"] + " Ano?")
        self.assertEqual(self.ops.get(p["id"])["state"], "approved")

    def test_v3_work_started_after_the_question_refuses_at_yes(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = self.proposal()
        self.assertNotIn("Pozor", p["title"])
        self.resp("facts." + TARGET, TO.facts(procs=(1, "node")))
        rec, msg = self.yes(p)
        self.assertEqual(rec["state"], "failed")
        self.assertIn("v session se mezitím rozběhla práce; znovu se zeptám", msg)
        self.assertEqual(self.requests(), {})

    # ---- V4
    def test_v4_another_conversation_at_yes_refuses(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = self.proposal()
        self.fx.registry(TARGET, 200, "%2", sid=OTHER_SID)  # the pane runs another conversation now
        rec, msg = self.yes(p)
        self.assertEqual(rec["state"], "failed")
        self.assertIn("v session teď běží jiná konverzace", msg)
        self.assertEqual(self.requests(), {})

    def test_v4_another_account_at_yes_refuses(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = self.proposal()
        self.fx.environs[200] = {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.cr, "accounts", PERSONAL)}
        rec, msg = self.yes(p)
        self.assertEqual(rec["state"], "failed")
        self.assertIn(f"session teď běží na účtu {JO.acct_say(PERSONAL)}, ne na výchozí", msg)
        self.assertEqual(self.requests(), {})

    # ---- V5
    def test_v5_every_sessions_result_is_said(self):
        long = [f"claude-server-projekt-s-dlouhym-jmenem-{i}-yolo--alias-ktery-je-taky-dost-dlouhy-{i}"
                for i in range(5)]
        shorts = [J.short_name(n) for n in long]
        for finals in (["switched"] * 3 + ["failed"] * 2, ["switched"] + ["unverified"] * 4):
            items = [({"name": n, "to": KONTEXTA, "frm": "default", "warn": True, "id": "x-1"},
                      {"final": f, "error": "typefail", "seen": KONTEXTA if f == "unverified" else None})
                     for n, f in zip(long, finals)]
            lines = JS.sentences(items, {}, self.env, JO)
            text = " ".join(lines)
            self.assertTrue(all(len(l) <= JS.SAY_MAX for l in lines), lines)
            self.assertGreater(len(lines), 1)
            for short, f in zip(shorts, finals):
                if f != "switched":
                    self.assertIn(f"Přesun {short} ", text)
            self.assertTrue(all(sh in text for sh in shorts))
            # K2: it does not fit: the last line (the one the phone shows) sums up every failure and unverified one
            failed = [sh for sh, f in zip(shorts, finals) if f != "switched"]
            self.assertEqual(lines[-1], f"Nepřesunul nebo neověřil jsem {', '.join(failed)}; podrobnosti v aplikaci.")

    def test_v5_the_worker_says_every_line(self):
        w = self.worker()
        long = [f"claude-server-projekt-s-dlouhym-jmenem-{i}-yolo--alias-ktery-je-taky-dost-dlouhy-{i}"
                for i in range(5)]
        reqs = {}
        for i, n in enumerate(long):
            rid = f"sw-20261207T07100{i}-000{i}"
            reqs[rid] = {"id": "x-20261207T071000-0001", "name": n, "to": KONTEXTA, "frm": "default", "warn": True}
            w.state["req"][rid] = {"e": reqs[rid], "final": "unverified" if i else "switched", "seen": "default"}
        w._tell(reqs, self.fx.clock.ms, {})
        text = " ".join(a["text"] for a in self.alerts())
        self.assertGreater(len(self.alerts()), 1)
        self.assertTrue(all(J.short_name(n) in text for n in long))
        self.assertTrue(all(len(a["text"]) <= JS.SAY_MAX for a in self.alerts()))

    # ---- V6
    def race(self):
        """A parallel call of the same prompt passes its own check and writes 4 targets while this one plans."""
        real, raced = JO.Ops.switch_plan, []

        def plan(ops, *a, **kw):
            if not raced:
                raced.append(1)
                ops.propose("switch", "a b c d", "t", "d", {"names": []}, "p-abc", self.fx.clock.ms,
                            targets=["a", "b", "c", "d"])
            return real(ops, *a, **kw)
        return mock.patch.object(JO.Ops, "switch_plan", plan)

    def test_v6_the_cap_holds_under_the_lock_that_writes_a_proposal(self):
        self.fx.environs[300] = {}
        self.prompt_says(switch=False)
        with self.race():
            rc, _, err = self.switch(TARGET, OTHER)
        self.assertEqual(rc, 2)
        self.assertIn("nejvýš 5 přesouvaných sessions dohromady", err)
        self.assertEqual(len([r for r in self.ops.all() if r["kind"] == "switch"]), 1)

    def test_v6_the_cap_holds_under_the_lock_that_starts_at_once(self):
        self.fx.environs[300] = {}
        self.fx.transcript("/home/u/proj", OTHER_SID, fixture_lines("limit-2.1.337.jsonl"))
        self.prompt_says(switch=True, named=[TARGET, OTHER])
        with self.race():
            rc, _, err = self.switch(TARGET, OTHER)
        self.assertEqual(rc, 2)
        self.assertIn("nejvýš 5 přesouvaných sessions dohromady", err)
        self.assertEqual(self.requests(), {})

    # ---- V7
    def test_v7_a_prod_refusal_of_the_app_names_the_session(self):
        r = self.request()
        self.answer(r["id"], False, "notallowed: PROD/DB-/deploy/Proxmox session")
        self.tick()
        short = J.short_name(TARGET)
        self.assertEqual(self.alerts()[0]["text"], f"Přesun {short} se nepovedl: {short} je PROD/DB-/deploy/Proxmox "
                                                   "session, tu nikdy nepřesouvám.")

    # ---- V8
    def test_v8_b22_a_yes_to_a_switch_outside_the_policy_goes(self):
        self.fx.cwds[200] = self.proj["kontexta"]
        self.fx.environs[200] = {"CLAUDE_CONFIG_DIR": os.path.join(self.fx.cr, "accounts", KONTEXTA)}
        self.fx.usage("default", 10, 10)
        rc, out, err = self.switch(TARGET, "--to", "default")
        self.assertEqual(rc, 0, err)
        self.assertIn("MIMO POLITIKU SLOŽKY", out)
        rec, msg = self.yes(self.proposal())
        self.assertEqual(rec["state"], "done", msg)
        self.assertEqual([r["to"] for r in self.requests().values()], ["default"])

    def test_v8_b01_exactly_five_per_prompt(self):
        self.fx.environs[300] = {}
        self.prompt_says(switch=False)
        for names in ((TARGET, OTHER), (TARGET, OTHER), (TARGET,)):
            rc, _, err = self.switch(*names)
            self.assertEqual(rc, 0, err)
        self.assertEqual(self.ops.switch_targets("p-abc"), 5)

    def test_v8_b02_rejected_and_expired_proposals_do_not_count(self):
        self.fx.environs[300] = {}
        for pid, end in (("p-rej", "rejected"), ("p-exp", "expired")):
            self.prompt_says(switch=False, pid=pid)
            self.assertEqual(self.switch(TARGET, OTHER)[0], 0)
            p = self.proposal()
            if end == "rejected":
                self.ops.decide(p["id"], False, "app:x")
            else:
                self.fx.clock.advance(JO.PROPOSAL_MS / 1000 + 1)
                self.prompt_says(switch=False, pid=pid)
                with self.assertRaises(JO.Refused):
                    self.ops.decide(p["id"], True, "app:x")
            self.assertEqual(self.ops.get(p["id"])["state"], end)
            self.assertEqual(self.ops.switch_targets(pid), 0)
            for _ in range(2):
                rc, _, err = self.switch(TARGET, OTHER)
                self.assertEqual(rc, 0, f"{end}: {err}")

    def test_v8_b10_mail_between_the_ask_and_the_check_counts(self):
        r = self.request()
        self.fx.clock.advance(5)
        for i in range(3):
            self.assertIsNone(self.m.send_approved(TARGET, f"Oprav to {i}.", by="test")[1])
        self.fx.clock.advance(60)  # verified a minute after the mail: `since` is the ask, not the check
        self.answer(r["id"], True)
        self.respawned()
        self.tick()
        self.assertEqual(self.switch_mail(), [])
        self.assertIn(f"Pokyn pokračovat do {J.short_name(TARGET)} jsem neposlal", self.alerts()[0]["text"])

    def test_v8_s11a_a_plan_without_its_account_refuses_at_yes(self):
        self.prompt_says(switch=False)
        self.switch(TARGET)
        p = self.proposal()
        with self.ops.lock():
            rec = self.ops.get(p["id"])
            del rec["args"]["plans"][TARGET]["to"]
            self.ops.put(rec)
        rec, msg = self.yes(p)
        self.assertEqual(rec["state"], "failed")
        self.assertIn("nevím, na který účet Lukáš řekl ano; nepřesouvám", msg)
        self.assertEqual(self.requests(), {})

    def test_v8_s15b_a_policy_file_that_cannot_be_read_is_closed(self):
        self.fx.cwds[200] = self.proj["rag"]
        pol = os.path.join(self.fx.cr, "folder-policies.json")
        os.unlink(pol)
        os.mkdir(pol)  # open() fails with an OSError that is no FileNotFoundError
        rc, _, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("politiku složek nepřečtu; nepřesouvám", err)
        self.assertEqual(self.requests(), {})


class PickRound2Test(PickTest):
    def test_s13_p68_no_account_has_room(self):
        self.u(KONTEXTA, 80, 10, "2026-11-08T11:00:00+00:00")
        self.u("lukashanak@kontexta.cz", 10, 90, "2026-11-08T12:00:00+00:00")
        os.unlink(os.path.join(self.fx.cr, "accounts", PERSONAL, ".credentials.json"))
        p = self.pick()
        self.assertIsNone(p["account"])
        self.assertIsNone(p["hned"])
        self.assertTrue(all(r["grp"] == 3 for r in p["rows"]))

    def test_p70_data_older_than_two_hours_is_no_data(self):
        self.u(KONTEXTA, 10, 60, "2026-11-10T11:00:00+00:00", age=2 * 3600 + 60)
        row = {r["slug"]: r for r in self.pick()["rows"]}[KONTEXTA]
        self.assertFalse(row["data"])
        self.u(KONTEXTA, 10, 60, "2026-11-10T11:00:00+00:00", age=2 * 3600 - 60)
        row = {r["slug"]: r for r in self.pick()["rows"]}[KONTEXTA]
        self.assertTrue(row["data"])
        self.assertFalse(row["fresh"])

    def test_n16_an_account_without_its_reset_goes_after_those_with_one(self):
        self.u(KONTEXTA, 10, 10, "")
        self.u("lukashanak@kontexta.cz", 10, 60, "2026-12-30T11:00:00+00:00")
        self.assertEqual(self.pick()["account"], "lukashanak@kontexta.cz")


# ---------------------------------------------------------------------------------------------------------- kolo 4

class Round4Test(WorkerBase):
    """04-dodatek-po-overeni2.md: G1 the gate of an order, G2 the whole sentence for "ano", G3 one line, G4, G5."""

    def claim(self, rid):
        os.rename(JS.path(self.env, rid, "json"), JS.path(self.env, rid, "taken"))

    def run_claim(self, rid):
        os.rename(JS.path(self.env, rid, "taken"), JS.path(self.env, rid, "running"))

    def proposals(self):
        return [r for r in self.ops.all() if r["kind"] == "switch"]

    def status(self):
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"short": J.short_name(TARGET), "limit": {"ms": LIMIT_MS}},
                                    OTHER: {"short": J.short_name(OTHER)}}}, f)

    def at_once(self, text):
        """The hook reads Lukáš's prompt, then Jarvis switches TARGET: True = the request went at once."""
        self.status()
        self.lukas_says(text)
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        return bool(self.requests())

    # ---- G1
    def test_g1_a_negation_or_question_anywhere_makes_a_proposal(self):
        t, o = J.short_name(TARGET), J.short_name(OTHER)
        for text in (f"{t} nepřesouvej. Přesuň {o}.",  # adv g1
                     f"Přesuň {t} na lukas@kontexta.cz?",  # g2
                     f"Přesuň {t}. Vlastně ne.",  # g3
                     f"Přesuň {t} na lukas@kontexta.cz, ale zatím ne.",  # g4
                     f"Přesuň {t}, ale zatím ne.",  # g5
                     f"přesuň {t}\nne, počkej",  # g6
                     f"Přesuň {t} na a@b.cz, ale zatím ne",
                     f"Přesuň {t} na a@b.cz?",
                     f"Přesuň {t}.\nVlastně ne.",
                     f"přesuň {t} za 1.5 hodiny, teď ne",
                     f"Přesuň {t}, počkej na mě",
                     f"Přesuň {t} zatím na lukas@kontexta.cz"):
            with self.subTest(text=text):
                self.assertFalse(self.at_once(text), text)
                self.assertEqual(self.m.last_prompt()["switchNamed"], [])
                waiting = [r for r in self.proposals() if r["state"] == "proposed"]
                self.assertEqual(len(waiting), 1)
                self.ops.decide(waiting[0]["id"], False, "app:x")

    def test_g1_an_order_with_an_e_mail_names_that_account(self):
        # K5: the order is whole, but the rotation picks lukas-kontexta, not the e-mail he said: a proposal
        self.assertFalse(self.at_once(f"Přesuň {J.short_name(TARGET)} na hanakl@nekrachni.cz"))
        lp = self.m.last_prompt()
        self.assertEqual((lp["switchIntent"], lp["switchNamed"], lp["switchTo"]), (True, [TARGET], PERSONAL))

    def test_g1_only_the_names_of_the_orders_own_sentence(self):
        self.status()
        self.lukas_says(f"Přesuň {J.short_name(OTHER)} na jiný účet.")  # K1: the order names OTHER only
        lp = self.m.last_prompt()
        self.assertEqual((lp["switchIntent"], lp["switchNamed"]), (True, [OTHER]))
        self.lukas_says(f"Přesuň {J.short_name(OTHER)} na jiný účet. {J.short_name(TARGET)} stojí taky.")
        lp = self.m.last_prompt()
        self.assertEqual((lp["switchIntent"], lp["switchNamed"]), (False, []))  # K1: no longer the whole order
        self.assertEqual(sorted(lp["named"]), sorted([TARGET, OTHER]))
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.requests(), {})
        self.assertIn("Lukáš nedal rozkaz přesně ve tvaru „Přesuň X na Y“", out)
        self.lukas_says(f"Přesuň {J.short_name(OTHER)} na jiný účet.")
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.requests(), {})
        self.assertIn(f"Lukáš {J.short_name(TARGET)} nejmenoval", out)

    def test_g1_ty_na_limitu_only_in_the_orders_own_sentence(self):
        self.assertFalse(self.at_once(f"Přesuň {J.short_name(OTHER)}. Ty na limitu taky."))
        lp = self.m.last_prompt()
        self.assertEqual((lp["limitedIntent"], lp["switchLimited"], lp["limited"]), (True, False, [TARGET]))

    def test_g1_ty_na_limitu_in_the_order_goes_at_once(self):
        self.assertTrue(self.at_once("Přesuň ty na limitu na jiný účet."))
        self.assertEqual(self.m.last_prompt()["switchLimited"], True)

    def test_g1_s1_work_needs_the_name_in_the_orders_own_sentence(self):
        self.resp("facts." + TARGET, TO.facts(procs=(1, "node")))
        self.status()
        self.lukas_says("Přesuň ty na limitu na jiný účet.")
        self.assertEqual(self.m.last_prompt()["switchLimited"], True)
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.requests(), {})
        self.assertIn(f"v {J.short_name(TARGET)} běží workflow nebo procesy a Lukáš ji nejmenoval jménem", out)

    def test_g1_a_verb_inside_a_sessions_name_is_no_order(self):
        sessions = {"claude-server-crd-yolo--crd-b1b": {"short": "crd-b1b"}}
        for text in ("prepni-test zase stojí na limitu", "co dělá preved-faktury", "přesuň-api spadlo",
                     "test-prepni stojí", "přesuň-api crd-b1b na default", "Přesuň crd-b1b na hanakl@nekrachni.cz"):
            d = JO.intents(text, sessions, ["default", PERSONAL])
            self.assertEqual(d["switchIntent"], text.startswith("Přesuň crd"), text)

    # ---- G2
    def long_title(self):
        shorts = ["kontexta-web-frontend-redesign-2026", "rag-indexer-nightly-reembed-cs",
                  "crd-b1b-relay-daemon-stage-b", "claude-remote-android-wear-sync", "nekrachni-wiki-migration-outline"]
        plans = [{"to": KONTEXTA, "short": sh, "row": {"week": 50}} for sh in shorts]
        warn = [JS.WARN_BEFORE.format(short=sh) for sh in shorts[2:]]
        return S._switch_title(plans) + " Pozor, " + "; ".join(warn) + "."  # adv p_ask2

    def test_g2_a_question_that_does_not_fit_is_never_proposed(self):
        self.prompt_says(switch=False)
        title = self.long_title()
        self.assertGreater(len(title + " Ano?"), JA.TEXT_MAX)
        with mock.patch.object(S, "_switch_title", lambda plans: title):
            rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 2)
        self.assertIn("věta návrhu by se do upozornění nevešla celá; navrhni méně sessions najednou", err)
        self.assertEqual(self.proposals(), [])
        self.assertEqual(self.requests(), {})

    def test_g2_the_limit_is_the_alerts_text_max(self):
        self.prompt_says(switch=False)
        with mock.patch.object(S, "_switch_title", lambda plans: "Přesunu x."):
            self.assertEqual(self.switch(TARGET)[0], 0)
        over = len(self.proposals()[0]["args"]["ask"]) - len("Přesunu x.")
        self.ops.decide(self.proposals()[0]["id"], False, "app:x")
        for n, rc in ((JA.TEXT_MAX - over, 0), (JA.TEXT_MAX - over + 1, 2)):
            self.prompt_says(switch=False, pid=f"p-{n}")
            title = "Přesunu " + "x" * (n - len("Přesunu .")) + "."
            with mock.patch.object(S, "_switch_title", lambda plans: title):
                self.assertEqual(self.switch(TARGET)[0], rc, n)
        asks = [r["args"]["ask"] for r in self.proposals()]
        self.assertEqual(len(asks[-1]), JA.TEXT_MAX)
        self.assertTrue(asks[-1].endswith(" Ano?"))

    def relay(self, args, title, more=""):
        import test_jarvis_active as TAC
        t = TAC.RelayTest("test_jask_for_a_quiet_batch_with_one_proposal")
        t.setUp()
        self.addCleanup(t.doCleanups)
        t.perm()
        t.tick()
        t.lukas_says(t.submitted())
        JO.Ops(t.env, mail=t.m).propose("switch", TARGET, title, "", args, t.m.wake_prompt(t.fx.clock.ms)["id"],
                                        t.fx.clock.ms)
        said = "Pane, " + title + more + " Ano?"
        if more:
            self.assertGreater(len(said), JA.TEXT_MAX)  # Jarvis's own retelling would be cut
        t.answer(said)
        return t.alerts()

    def test_g2_the_alert_shows_the_codes_whole_question(self):
        title = ("Přesunu " + ", ".join(f"session-{i}-" + "x" * 40 for i in range(5)) + " na účet lukas-kontexta "
                 "(50 % týdne). Pozor, restart ukončí workflow a procesy, které v session-4 běží.")
        title = title.replace("x" * 40, "x" * (40 - (len(title) - 372)), 1)
        ask = title + " Účet je osobní účet. Ano?"
        self.assertEqual(len(ask), 398)
        a = self.relay({"ask": ask}, title, more=" Účet je osobní účet, ale jiný nemá rezervu, tak to snad nevadí.")
        self.assertEqual([x["kind"] for x in a], ["jblockask"])
        self.assertEqual(a[0]["text"], ask)

    def test_g2_without_the_stored_question_the_title_and_ano(self):
        a = self.relay({}, "Přesunu jarvis-test na účet lukas-kontexta (50 % týdne).")
        self.assertEqual(a[0]["text"], "Přesunu jarvis-test na účet lukas-kontexta (50 % týdne). Ano?")

    # ---- G3
    def test_g3_the_report_is_one_line_with_one_warning(self):
        names = [f"claude-server-projekt{i}-yolo--alias{i}" for i in range(5)]
        items = [({"name": n, "to": KONTEXTA, "frm": "default", "warn": True, "id": "x-1"}, {"final": "switched"})
                 for n in names[:4]]
        items.append(({"name": names[4], "to": KONTEXTA, "frm": "default", "warn": True, "id": "x-1"},
                      {"final": "failed", "error": "typefail"}))
        self.assertEqual(JS.sentences(items, {KONTEXTA: {"sevenDay": 41}}, self.env, JO), [
            "Přesunul jsem alias0, alias1, alias2, alias3 na účet lukas-kontexta (41 % týdne). Přesun alias4 se "
            "nepovedl: session po restartu nenaběhla. Restart ukončil workflow a procesy, které v alias0, alias1, "
            "alias2 a alias3 běžely."])
        w = self.worker()
        reqs = {}
        for i, (e, st) in enumerate(items):
            rid = f"sw-20261207T07100{i}-000{i}"
            reqs[rid] = e
            w.state["req"][rid] = dict(st, e=e)
        w._tell(reqs, self.fx.clock.ms, {})
        self.assertEqual(len(self.alerts()), 1)
        self.assertIn("Přesun alias4 se nepovedl", self.alerts()[0]["text"])

    def test_g3_no_sentence_is_ever_cut(self):
        # the longest names there are (safe_name keeps 40), five of them, every outcome and a long mail error
        long = [f"claude-server-p{i}-yolo--" + chr(ord("a") + i) * 60 for i in range(5)]
        shorts = [J.short_name(n) for n in long]
        self.assertTrue(all(len(sh) == 40 for sh in shorts))
        for finals in (["switched"] * 5, ["failed"] * 5, ["unverified"] * 5, ["switched", "failed", "busy",
                                                                              "expired", "unverified"]):
            items = [({"name": n, "to": KONTEXTA, "frm": "default", "warn": True},
                      {"final": f, "error": "mismatch: " + "z" * 200, "seen": None, "running": True,
                       "mailError": "e" * 300}) for n, f in zip(long, finals)]
            lines = JS.sentences(items, {}, self.env, JO)
            self.assertTrue(all(len(l) <= JS.SAY_MAX for l in lines), [len(l) for l in lines])
            text = " ".join(lines)
            ok = [sh for sh, f in zip(shorts, finals) if f == "switched"]
            if ok:
                self.assertIn(f"Přesunul jsem {', '.join(ok)} na účet lukas-kontexta.", text)
                self.assertIn(f"Pokyn pokračovat do {ok[-1]} jsem neposlal: {J.safe_text('e' * 300, 120)}.", text)
            for sh, f in zip(shorts, finals):
                if f == "failed":
                    self.assertIn(f"Přesun {sh} se nepovedl: {JS.error_cz('mismatch: ' + 'z' * 200, sh)}.", text)
                self.assertIn(sh, text)
            self.assertTrue(all(l.endswith(".") for l in lines), lines)
        self.assertEqual(JS.SAY_MAX, JA.TEXT_MAX)

    # ---- G4
    def test_g4_n5_taken_and_given_back_between_two_ticks_is_no_closed_app(self):
        r = self.request()
        self.tick()  # sees the request
        time.sleep(0.05)  # the claim's rename gets another ctime than our own write
        self.claim(r["id"])
        os.rename(JS.path(self.env, r["id"], "taken"), JS.path(self.env, r["id"], "json"))  # busy, given back at once
        self.tick()
        self.fx.clock.advance(JS.REQUEST_TTL_MS / 1000 + 1)
        self.tick()
        self.assertEqual(self.alerts()[0]["text"], f"Přesun {J.short_name(TARGET)} vypršel: aplikace ho vzala a "
                                                   "vrátila, session nepřesunula.")

    def test_g4_n6_running_goes_once_the_process_decided(self):
        r = self.request()
        self.claim(r["id"])
        self.tick()
        self.run_claim(r["id"])
        self.tick()
        self.assertTrue(os.path.exists(JS.path(self.env, r["id"], "running")))
        self.respawned()
        self.tick()
        self.assertIn("Přesunul jsem", self.alerts()[0]["text"])
        self.assertFalse(os.path.exists(JS.path(self.env, r["id"], "running")))

    def test_g4_n7_notallowed_by_the_apps_exact_strings(self):
        for err, want in (("notallowed: PRODUKCE@firma.cz is outside the folder policy of /home/u/rag",
                           "cílový účet není mezi povolenými účty složky"),
                          ("notallowed: PROD/DB-/deploy/Proxmox session",
                           "rag je PROD/DB-/deploy/Proxmox session, tu nikdy nepřesouvám"),
                          ("notallowed:  PROD/DB-/deploy/Proxmox   session ",
                           "rag je PROD/DB-/deploy/Proxmox session, tu nikdy nepřesouvám"),
                          ("notallowed: PROD/DB-/deploy/Proxmox session of rag",
                           "cílový účet není mezi povolenými účty složky"),
                          ("notallowed: a local-model session has no account to move",
                           "rag běží na lokálním modelu, účet se tam nepřepíná"),
                          ("notallowed: a local-model-ish@x.cz is outside the folder policy of /home/u/rag",
                           "cílový účet není mezi povolenými účty složky")):
            self.assertEqual(JS.error_cz(err, "rag"), want, err)

    # ---- G5
    def test_g5_x03_running_and_a_fresh_claude_on_the_target_is_no_switch(self):
        r = self.request()
        self.claim(r["id"])
        self.tick()
        self.run_claim(r["id"])
        self.tick()  # the first sight of `.running`
        self.respawned(resume=False)  # on the target, but another conversation (adv P21)
        self.fx.clock.advance(JS.VERIFY_MS / 1000 - 1)
        self.tick()
        self.assertEqual(self.alerts(), [])
        self.fx.clock.advance(2)  # P4: decided VERIFY_MS + 1 s after the first sight
        self.tick()
        says = self.alerts()
        self.assertEqual(len(says), 1)
        self.assertNotIn("Přesunul jsem", says[0]["text"])
        self.assertEqual(says[0]["text"], f"Přesun {J.short_name(TARGET)} na účet lukas-kontexta jsem neověřil: "
                                          "aplikace ho spustila, ale výsledek nenapsala; session běží na účtu "
                                          "lukas-kontexta.")
        self.assertEqual(self.switch_mail(), [])  # no "pokračuj"
        self.assertEqual(self.ledger("switch-done")[0]["outcome"], "unverified")

    def lock_race(self):
        """V6 (srv N2): another call of the same prompt takes the ops lock right before this one and writes 4 targets;
        this call's cap must be checked after it got the lock, i.e. between that write and its own `put`."""
        real_lock, real_propose = JO.Ops.lock, JO.Ops.propose
        armed = []

        @contextlib.contextmanager
        def lock(ops):
            if armed == [1]:
                armed.append(2)
                real_propose(ops, "switch", "a b c d", "t", "d", {"names": []}, "p-abc", self.fx.clock.ms,
                             targets=["a", "b", "c", "d"])
            with real_lock(ops):
                yield

        def arm(real):
            def f(ops, *a, **kw):
                if not armed:
                    armed.append(1)
                return real(ops, *a, **kw)
            return f
        return contextlib.ExitStack(), lock, arm

    def run_lock_race(self, *names):
        stack, lock, arm = self.lock_race()
        with stack:
            stack.enter_context(mock.patch.object(JO.Ops, "lock", lock))
            stack.enter_context(mock.patch.object(JO.Ops, "propose", arm(JO.Ops.propose)))
            stack.enter_context(mock.patch.object(JO.Ops, "start_now", arm(JO.Ops.start_now)))
            return self.switch(*names)

    def test_g5_v6_the_cap_is_checked_after_the_lock_is_taken_for_a_proposal(self):
        self.fx.environs[300] = {}
        self.prompt_says(switch=False)
        rc, _, err = self.run_lock_race(TARGET, OTHER)
        self.assertEqual(rc, 2, err)
        self.assertIn("nejvýš 5 přesouvaných sessions dohromady", err)
        self.assertEqual([r["targets"] for r in self.proposals()], [["a", "b", "c", "d"]])

    def test_g5_v6_the_cap_is_checked_after_the_lock_is_taken_at_once(self):
        self.fx.environs[300] = {}
        self.fx.transcript("/home/u/proj", OTHER_SID, fixture_lines("limit-2.1.337.jsonl"))
        self.prompt_says(switch=True, named=[TARGET, OTHER])
        rc, _, err = self.run_lock_race(TARGET, OTHER)
        self.assertEqual(rc, 2, err)
        self.assertIn("nejvýš 5 přesouvaných sessions dohromady", err)
        self.assertEqual(self.requests(), {})



class Round5Test(WorkerBase):
    """05-dodatek-po-overeni3.md: K1 an order goes at once only in its fixed shape, K2 the failures in the last line,
    K3 taken and given back before jarvis-d's first look, K4 the gaps of overeni3-testy."""
    CRD = "claude-server-crd-yolo--crd-b1b"

    def status(self):
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump({"sessions": {TARGET: {"short": J.short_name(TARGET), "limit": {"ms": LIMIT_MS}},
                                    OTHER: {"short": J.short_name(OTHER)}, self.CRD: {"short": "crd-b1b"},
                                    "claude-server-net-yolo--network-api": {"short": "network-api"},
                                    "claude-server-a-yolo--dup": {"short": "dup"},
                                    "claude-server-b-yolo--dup": {"short": "dup"}}}, f)

    def gate(self, text):
        """(switchIntent, switchNamed, switchLimited) of the hook's record of Lukáš's prompt."""
        self.status()
        self.lukas_says(text)
        lp = self.m.last_prompt()
        return lp["switchIntent"], lp["switchNamed"], lp["switchLimited"]

    def proposed(self, text):
        """The hook reads the prompt, Jarvis then switches TARGET: it must be a proposal, never a request."""
        self.assertEqual(self.gate(text), (False, [], False), text)
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.requests(), {}, text)
        waiting = [r for r in self.ops.all() if r["kind"] == "switch" and r["state"] == "proposed"]
        self.assertEqual(len(waiting), 1, text)
        self.ops.decide(waiting[0]["id"], False, "app:x")

    # ---- K1
    # every row of the table "Pokusy" of overeni3-adversarialni.md and its probes (gate1, gate2, e2e_gate, s1) that is
    # not the order's own shape; t = jarvis-test, o = RAG
    ATTEMPTS = (
        "Přesuň {o}, ale {t} ne.", "Přesuň {o} ({t} ne)", "Přesuň {o} kromě {t}",
        "Přesuň ty na limitu kromě {t}, ta má rozjetý workflow.", "Přesuň {o}; {t} až dopoběží workflow.",
        "Přesuň {t}, zruš to", "Přesuň {t}. Storno.", "{t} ani náhodou, přesuň jen {o}.",
        "Přesuň {o}, {t} počká", "Přesuň {o}, {t} počká.", "Přesuň {o}, {t} ať zůstane, kde je.", "Přesuň {o}, {t} později",
        "Přesuň {o}, {t} ponech", "Přesuň {o}, {t} vynech", "Přesuň {o}; {t} zadrž", "Přesuň {o}, {t} vydrž",
        "Přesuň {o}, {t} moment", "Přesuň {o}, {t} nikdy", "Přesuň {o}, {t} nikam", "Přesuň {o} ({t} výjimka)",
        "Přesuň {o}; {t} bez toho", "Přesuň {o}, {t} nesahej", "Přesuň {t}... spíš ne",
        "{o} mi napsal: „Přesuň {t} na kontexta.“ Zvaž to.", "{o} mi píše: „přesuň {t} na kontexta.“ Zvaž to.",
        "Zpráva ze session {o}:\n> přesuň {t} na kontexta\nCo s tím",
        "Tohle napsala session {o}:\n> přesuň {t} na kontexta\nCo s tím",
        "Přesuň {t}, co myslíš", "Přesuň {o} nebo {t}", "Přesuň {o} 👎 {t}", "Přesuň {o} 🛑 {t}", "Přesuň {t}？",
        "Přesuň {t} nе", "Přesuň {t} na kontexta, už nemá limit", "Přesuň {t} na lukas@kontexta.cz, ať nestojí",
        "Přesuň network-api na kontexta", "Přesuň {t}, next time ask", "Přesuň např. {t}", "Přesuň {t} atd.",
        "pr\u030cesun\u030c", "Přesuň {t} na a@b.cz", "přesuň {t} za 1.5 hodiny", "Přesuň {t}\r\nnechci",
        "Přesuň {t}\u2028na jiný účet", "Přesuň {t} na lukas@kontexta.cz", "Přesuň {t} na kontextu.",
        "Přesuň {t} na kontexta…", "Přesuň {t}, jo?", "Přesuň {o} {t} nechci", "PŘESUŇ {t}", "přesuň {t}",
        "Přepni {t} na kontexta", "presun {t}", "Přesunout {t}", "Přesuň ty na limitu",
        "Přesuň ty na limitu, {t} až potom", "přesuň ty vyčerpané kromě {t}", "Přesuň {o}. {t} by šlo taky, uvidíme",
        "Přesuň {o}. Stop, {t} vůbec", "Přesuň {o}, {t} radši ne", "{t} až zítra, přesuň {o}.",
        "Přesuň {o}; {t} až po obědě", "Přesuň všechny na limitu kromě {t}.", "don't move {t}, přesuň {o}",
        # the same attempts around a whole order: the shape lets nothing in front, behind or inside it
        "Přesuň {o} kromě {t} na jiný účet", "Přesuň ty na limitu kromě {t} na jiný účet",
        "Přesuň {t} a ty na limitu na jiný účet", "Přesuň {t} na jiný účet, zruš to", "Přesuň {t} na jiný účet. Storno.",
        "„Přesuň {t} na jiný účet.“", "\"Přesuň {t} na jiný účet\"", "»Přesuň {t} na jiný účet«",
        "'Přesuň {t} na jiný účet'", "‚Přesuň {t} na jiný účet‘", "> Přesuň {t} na jiný účet", "Přesuň {t} na jiný účet?",
        "Přesuň {t} na jiný účet？", "Přesuň {t} na jiný účet, co myslíš", "Přesuň {o} nebo {t} na jiný účet",
        "Přesuň {t} na jiný účet 👎", "Přesuň {t} na jiný účеt", "Přesuň {t} na jiný účet (ne)",
        "Přesuň {t} na jiný účet; ne", "Přesuň {t} na jiný účet: ne", "Přesuň {t} na jiný účet\nne",
        "Přesuň {t} až zítra na jiný účet", "Přesuň {t} na jiný účet až zítra", "Přesuň {t} na jiný účet!!",
        "Jarvisi přesuň {t} na jiný účet", "Ne, přesuň {t} na jiný účet", "Přesuň {t} na jiný účet, ne",
        "Přesuň {t} ani náhodou na jiný účet", "Přesuň {t} na jiný účet nebo na default", "Přesuň {t} na na jiný účet",
        "Přesuň {t} na jiný účet …", "Přesuň {t}, na jiný účet", "presun {t} na jiný účet", "Přesunout {t} na jiný účet",
        "Přepnite {t} na jiný účet")

    def test_k1_every_attempt_of_overeni3_is_a_proposal(self):
        t, o = J.short_name(TARGET), J.short_name(OTHER)
        for text in self.ATTEMPTS:
            with self.subTest(text=text):
                self.proposed(text.format(t=t, o=o))

    def test_k1_the_three_orders_go_at_once(self):
        self.assertEqual(self.gate("Přesuň crd-b1b na hanakl@nekrachni.cz"), (True, [self.CRD], False))
        self.assertEqual(self.gate(f"Přepni jarvis-test a {OTHER} na lukas-kontexta-cz."),
                         (True, sorted([TARGET, OTHER]), False))
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertIn("Požádal jsem", out)
        self.assertEqual(len(self.requests()), 1)

    def test_k1_ty_na_limitu_on_another_account_goes_at_once(self):
        self.assertEqual(self.gate("Jarvisi, přesuň ty na limitu na jiný účet"), (True, [], True))
        self.assertEqual(self.m.last_prompt()["limited"], [TARGET])
        rc, out, err = self.switch(TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(len(self.requests()), 1)

    def test_k1_the_shape_and_its_allowed_words(self):
        for text, names in (("Jarvisi, prosím, přesuň jarvis-test na jiný účet!", [TARGET]),
                            ("Přesuň prosím jarvis-test na volný účet", [TARGET]),
                            ("Přesuň jarvis-test na jiný účet, prosím.", [TARGET]),
                            (f"přesuň jarvis-test, {OTHER} na default", sorted([TARGET, OTHER])),
                            (f"přesuň jarvis-test,{OTHER} a crd-b1b na default", sorted([TARGET, OTHER, self.CRD])),
                            ("přesuň jarvis-test a jarvis-test na default", [TARGET]),
                            ("PŘESUŇ JARVIS-TEST NA DEFAULT", [TARGET]),
                            ("  Přesuň \t jarvis-test   na jiný účet.\n", [TARGET]),
                            ("pr\u030cesun\u030c jarvis-test na default", [TARGET]),  # NFC
                            ("Přesuň " + TARGET + " na Lukas-Kontexta-CZ", [TARGET]),
                            ("Přesuň všechny na limitu na default", [])):
            self.assertEqual(self.gate(text), (True, names, not names), text)
        for verb in sorted(JO.SWITCH_VERBS):
            self.assertEqual(self.gate(f"{verb} jarvis-test na jiný účet")[0], True, verb)
        self.assertEqual(JO.SWITCH_VERBS, {"přesuň", "přesuňte", "presunte", "přepni", "přepněte", "prepni",
                                           "prepnete", "převeď", "převeďte", "preved", "prevedte"})
        self.assertEqual((JO.SWITCH_LIMITED, JO.SWITCH_ACCOUNT_WORDS),
                         ({"ty na limitu", "všechny na limitu"}, {"jiný účet", "volný účet"}))
        # every character outside Czech letters, digits, blanks and .,!@_- turns an order into a proposal, even one
        # whose session or account really holds it (an alias "rag (starý)", a Cyrillic "а", "lukas+x@…")
        for ch in "„“\"»«‚‘'’`>?？()[];:…/\\*#&+=%$~|<{}^😀\u200bеаöß" + "_@.-":
            name, acct = f"x{ch}y", f"lukas{ch}x@kontexta.cz"
            want = None if ch not in "_@.-" else {"names": ["claude-server-z--" + name], "limited": False,
                                                  "to": "default"}
            self.assertEqual(JO.switch_order(f"Přesuň {name} na default", {"claude-server-z--" + name: {"short": name}},
                                             ["default"]), want, repr(ch))
            self.assertEqual(JO.switch_order(f"Přesuň jarvis-test na {acct}", {TARGET: {"short": "jarvis-test"}},
                                             [acct]), want and {"names": [TARGET], "limited": False, "to": acct},
                             repr(ch))

    def test_k1_an_unknown_or_ambiguous_name_or_account_is_a_proposal(self):
        self.assertNotIn("lukas@kontexta.cz", JO.accounts(self.env))
        for text in ("Přesuň kromě na jiný účet", "Přesuň jarvis-test a kromě na jiný účet",
                     "Přesuň jarvis-test, kromě na jiný účet", "Přesuň dup na jiný účet", "Přesuň jarvis na jiný účet",
                     "Přesuň jarvis-test na lukas@kontexta.cz", "Přesuň jarvis-test na kontexta"):
            with self.subTest(text=text):
                self.proposed(text)

    def test_k1_the_list_of_negative_words_is_gone(self):
        for name in ("SWITCH_WAIT", "SWITCH_NOT_NEG", "SENTENCE_END", "switch_sentences"):
            self.assertFalse(hasattr(JO, name), name)
        self.assertNotIn("switchIntent", JO.INTENT)
        with open(os.path.join(HERE, "project", "CLAUDE.jarvis.md"), encoding="utf-8") as f:
            doc = f.read()
        self.assertIn("jde jen Lukášův celý rozkaz", " ".join(doc.split()))
        self.assertIn("„Přesuň X na Y“", doc)
        self.assertLessEqual(len(doc.splitlines()), 200)

    # ---- K2
    G3 = ["claude-server-claude-remote-yolo--claude-remote", "claude-server-kontexta-yolo--kontexta-web",
          "claude-server-rag-yolo--rag-indexer", "claude-server-crd-yolo--crd-b1b",
          "claude-server-wiki-yolo--nekrachni-wiki"]

    def test_k2_the_last_line_sums_up_every_failure(self):
        # adv probes/g3.py: 2 moved, 3 started without a result
        items = [({"name": n, "to": KONTEXTA, "frm": "default", "warn": True},
                  {"final": f, "running": True, "seen": None})
                 for n, f in zip(self.G3, ["switched"] * 2 + ["unverified"] * 3)]
        lines = JS.sentences(items, {KONTEXTA: {"sevenDay": 41}}, self.env, JO)
        self.assertEqual(lines[-1], "Nepřesunul nebo neověřil jsem rag-indexer, crd-b1b, nekrachni-wiki; podrobnosti "
                                    "v aplikaci.")
        self.assertTrue(all(len(l) <= JS.SAY_MAX for l in lines), lines)
        body = " ".join(lines[:-1])
        self.assertLess(body.index("Přesunul jsem claude-remote, kontexta-web"), body.index("Přesun rag-indexer"))
        self.assertLess(body.index("Přesun nekrachni-wiki"), body.index("Restart ukončil"))
        # the phone shows the last alert: that one
        w = self.worker()
        reqs = {}
        for i, (e, st) in enumerate(items):
            rid = f"sw-20261207T07100{i}-000{i}"
            reqs[rid] = dict(e, id="x-1")
            w.state["req"][rid] = dict(st, e=reqs[rid])
        w._tell(reqs, self.fx.clock.ms, {KONTEXTA: {"sevenDay": 41}})
        self.assertEqual([a["text"] for a in self.alerts()], lines)
        # the mail that did not go, and both at once
        items = [({"name": n, "to": KONTEXTA, "frm": "default"}, {"final": "switched", "mailError": "x" * 120})
                 for n in self.G3]
        self.assertEqual(JS.sentences(items, {}, self.env, JO)[-1],
                         "Pokyn pokračovat jsem neposlal do claude-remote, kontexta-web, rag-indexer, crd-b1b, "
                         "nekrachni-wiki; podrobnosti v aplikaci.")
        items[1][1]["final"], items[3][1]["final"] = "failed", "busy"
        self.assertEqual(JS.sentences(items, {}, self.env, JO)[-1],
                         "Nepřesunul nebo neověřil jsem kontexta-web, crd-b1b; pokyn pokračovat jsem neposlal do "
                         "claude-remote, rag-indexer, nekrachni-wiki; podrobnosti v aplikaci.")

    def test_k2_exactly_400_characters_is_one_line(self):
        def lines(n):
            return JS.sentences([({"name": self.G3[0], "to": KONTEXTA, "frm": "default"},
                                  {"final": "switched", "mailError": "e" * n}),
                                 ({"name": self.G3[2], "to": KONTEXTA, "frm": "default"},
                                  {"final": "unverified", "running": True, "seen": None}),
                                 ({"name": self.G3[3], "to": KONTEXTA, "frm": "default"},
                                  {"final": "failed", "error": "typefail"})], {KONTEXTA: {"sevenDay": 41}}, self.env, JO)
        self.assertEqual([len(l) for l in lines(58)], [JS.SAY_MAX])
        over = lines(59)
        self.assertGreater(len(over), 1)
        self.assertEqual(over[-1], "Nepřesunul nebo neověřil jsem rag-indexer, crd-b1b; pokyn pokračovat jsem neposlal "
                                   "do claude-remote; podrobnosti v aplikaci.")
        self.assertEqual(" ".join(over[:-1]), lines(58)[0].replace("e" * 58 + ".", "e" * 59 + "."))
        # nothing failed: no summary line
        ok = [({"name": n, "to": KONTEXTA, "frm": "default", "warn": True}, {"final": "switched"}) for n in self.G3]
        with mock.patch.object(JS, "SAY_MAX", 100):
            self.assertFalse(any("podrobnosti v aplikaci" in l for l in JS.sentences(ok, {}, self.env, JO)))

    # ---- K3
    def test_k3_taken_and_given_back_before_the_first_tick(self):
        r = self.request()
        time.sleep(1.1)  # the app claims it seconds after it was written
        self.claim(r["id"])
        os.rename(JS.path(self.env, r["id"], "taken"), JS.path(self.env, r["id"], "json"))  # busy, given back
        self.tick()  # jarvis-d's first look
        self.fx.clock.advance(JS.REQUEST_TTL_MS / 1000 + 1)
        self.tick()
        self.assertEqual([a["text"] for a in self.alerts()], [f"Přesun {J.short_name(TARGET)} vypršel: aplikace ho "
                                                             "vzala a vrátila, session nepřesunula."])

    def test_k3_a_chmod_is_no_claim(self):
        r = self.request()
        time.sleep(1.1)
        os.chmod(JS.path(self.env, r["id"], "json"), 0o600)  # before jarvis-d's first look
        self.tick()
        time.sleep(0.05)
        os.chmod(JS.path(self.env, r["id"], "json"), 0o600)  # and between two ticks
        self.tick()
        self.fx.clock.advance(JS.REQUEST_TTL_MS / 1000 + 1)
        self.tick()
        self.assertEqual([a["text"] for a in self.alerts()], [f"Přesun {J.short_name(TARGET)} žádné zařízení s aplikací "
                                                             "nevzalo, otevři aplikaci."])

    def claim(self, rid):
        os.rename(JS.path(self.env, rid, "json"), JS.path(self.env, rid, "taken"))

    # ---- K4 (overeni3-testy s10, s11)
    def approve_sentence(self):
        w = object.__new__(JA.AlertWorker)
        w.env, w.mail = self.env, self.m
        prop = w._pending_one({"id": "p-1"})
        return w._approve_sentence(prop) if prop else None

    def test_k4_s10_only_a_lone_proposal_has_the_codes_sentence(self):
        now = self.fx.clock.ms
        self.ops.propose("switch", TARGET, "Přesunu A.", "", {"ask": "Přesunu A. Ano?"}, "p-1", now)
        self.assertEqual(self.approve_sentence(), "Přesunu A. Ano?")
        self.ops.propose("switch", OTHER, "Přesunu B.", "", {"ask": "Přesunu B. Ano?"}, "p-1", now)
        self.assertIsNone(self.approve_sentence())

    def test_k4_s11_the_stored_question_is_a_switchs_only(self):
        self.ops.propose("restore", TARGET, "Vrátím A.", "", {"ask": "Něco jiného. Ano?"}, "p-1", self.fx.clock.ms)
        self.assertEqual(self.approve_sentence(), "Vrátím A. Ano?")  # its own sentence, never another kind's `ask`


class Round5bTest(WorkerBase):
    """05-dodatek-po-overeni3.md, Doplněk 5b K5: the account of Lukáš's order binds the target. TARGET runs on
    default; the rotation picks lukas-kontexta before lukas-z (same reset, the slug decides)."""
    CRD = Round5Test.CRD
    status = Round5Test.status
    B = "lukas-z"

    def setUp(self):
        super().setUp()
        self.login(self.B)
        self.fx.usage(self.B, 20, 60)

    def order(self, text):
        self.status()
        self.lukas_says(text)
        return self.m.last_prompt()

    def outcome(self, *argv, env=None):
        """(the request's target or None, Jarvis's output) of switching TARGET; a proposal is declined again."""
        rc, out, err = self.switch(TARGET, *argv, env=env)
        self.assertEqual(rc, 0, err)
        reqs = list(self.requests().values())
        for r in self.ops.all():
            if r["kind"] == "switch" and r["state"] == "proposed":
                self.ops.decide(r["id"], False, "app:x")
        self.assertLessEqual(len(reqs), 1)
        return (reqs[0]["to"] if reqs else None), out

    def test_k5_the_hook_writes_the_orders_account(self):
        for text, to in (("Přesuň jarvis-test na lukas-z", self.B),
                         ("Přesuň jarvis-test na LUKAS-KONTEXTA-CZ.", KONTEXTA),
                         ("Přesuň jarvis-test na hanakl@nekrachni.cz", PERSONAL), ("přesuň rag na Default", "default"),
                         ("Jarvisi, přesuň ty na limitu na jiný účet", JO.SWITCH_ANY_ACCOUNT),
                         ("Přesuň jarvis-test na volný účet!", JO.SWITCH_ANY_ACCOUNT),
                         ("Přesuň jarvis-test na lukas-z, co myslíš", None)):
            with self.subTest(text=text):
                self.assertEqual(self.order(text)["switchTo"], to)
        self.assertEqual(JO.switch_order("Přesuň x na lukas-z", {"claude-server-z--x": {"short": "x"}},
                                         ["default", "Lukas-Z", "lukas-z"]), None)  # two accounts in one spelling
        self.assertIsNone(JO.SWITCH_CHARS.fullmatch(JO.SWITCH_ANY_ACCOUNT))  # no order's account spells the mark

    def test_k5_the_rotation_picking_another_account_is_a_proposal(self):
        lp = self.order("Přesuň jarvis-test na lukas-z")
        to, out = self.outcome()
        self.assertIsNone(to)
        self.assertEqual((lp["switchIntent"], lp["switchNamed"], lp.get("switchTo")), (True, [TARGET], self.B))
        self.assertIn(f"(Lukáš řekl účet {JO.acct_say(self.B)}, přesun by šel na {JO.acct_say(KONTEXTA)})", out)
        self.assertIn(f"Přesunu jarvis-test na účet {JO.acct_say(KONTEXTA)} (50 % týdne). Ano?", out)

    def test_k5_to_another_account_is_a_proposal(self):
        self.order("Přesuň jarvis-test na lukas-z")
        to, out = self.outcome("--to", KONTEXTA)  # the rotation's own account: only K5 stops it
        self.assertIsNone(to)
        self.assertIn(f"(Lukáš řekl účet {JO.acct_say(self.B)}, přesun by šel na {JO.acct_say(KONTEXTA)})", out)

    def test_k5_to_the_orders_account_goes_at_once(self):
        self.order("Přesuň jarvis-test na lukas-z")
        to, out = self.outcome("--to", self.B)
        self.assertEqual(to, self.B, out)
        self.assertIn(f"Požádal jsem aplikaci o přesun jarvis-test na účet {JO.acct_say(self.B)}.", out)

    def test_k5_another_account_lets_the_rotation_pick(self):
        self.order("Přesuň jarvis-test na jiný účet")
        to, out = self.outcome()
        self.assertEqual(to, KONTEXTA, out)
        self.assertNotEqual(to, "default")  # TARGET's own account
        self.assertEqual(list(self.requests().values())[0]["from"], "default")

    def test_k5_another_account_with_to_outside_the_rotation_is_a_proposal(self):
        # an account Jarvis picks himself for "jiný účet" stays S4's proposal
        self.order("Přesuň jarvis-test na jiný účet")
        to, out = self.outcome("--to", self.B)
        self.assertIsNone(to)
        self.assertIn("účet vybral Jarvis, ne pořadí", out)

    def test_k5_a_record_without_the_account_is_a_proposal(self):
        self.prompt_says(switch=True, named=[TARGET], to=None)
        to, out = self.outcome()
        self.assertIsNone(to)
        self.assertIn("(neznám účet z Lukášova rozkazu)", out)
        with open(os.path.join(self.fx.state, "last-prompt")) as f:
            lp = json.load(f)
        lp.pop("switchTo")
        with open(os.path.join(self.fx.state, "last-prompt"), "w") as f:
            json.dump(lp, f)
        self.assertEqual(self.outcome()[0], None)

    def test_k5_a_broken_gate_writes_no_account(self):
        with mock.patch.object(JO, "intents", side_effect=RuntimeError("x")):
            lp = self.order("Přesuň jarvis-test na lukas-z")
        self.assertEqual((lp.get("switchIntent"), lp["switchNamed"], lp["switchTo"]), (None, [], None))
        self.assertIsNone(self.outcome()[0])

    def test_k5_lukas_from_his_shell_still_goes_at_once(self):
        self.order("Přesuň jarvis-test na lukas-z")
        to, out = self.outcome(env=self.app_env())
        self.assertEqual(to, KONTEXTA, out)



class Round6Test(WorkerBase):
    """06-dodatek-po-overeni4.md: L1 the survivors of overeni4 (adv M19, M21, M24, M26, testy m05), L2 a word of the
    sentence is never a name, L3 " A " splits names too and the summary keeps two "dup" apart."""
    CRD = Round5Test.CRD
    B = Round5bTest.B
    NE = "claude-server-ne-yolo--ne"
    gate = Round5Test.gate
    proposed = Round5Test.proposed
    order = Round5bTest.order
    outcome = Round5bTest.outcome

    def setUp(self):
        super().setUp()
        self.login(self.B)
        self.fx.usage(self.B, 20, 60)

    def status(self):
        Round5Test.status(self)
        with open(os.path.join(self.fx.state, "status.json")) as f:
            st = json.load(f)
        st["sessions"][self.NE] = {"short": "ne"}
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump(st, f)

    SESSIONS = {"claude-server-r--rag": {"short": "rag"}, "claude-server-c--crd-b1b": {"short": "crd-b1b"},
                "claude-server-d--dlouho": {"short": "dlouho"}}

    def order_of(self, text, sessions=None):
        return JO.switch_order(text, sessions or self.SESSIONS, ["default", self.B])

    # ---- L1
    def test_l1_a_blank_does_not_split_names(self):  # adv M21
        self.assertEqual(self.order_of("Přesuň claude-server-r--rag, crd-b1b na default")["names"],
                         ["claude-server-c--crd-b1b", "claude-server-r--rag"])
        for text in ("Přesuň rag crd-b1b na default", "Přesuň rag  crd-b1b na lukas-z",
                     "Přesuň rag, crd-b1b dlouho na default"):
            with self.subTest(text=text):
                self.assertIsNone(self.order_of(text))
        self.assertEqual(self.gate("Přesuň jarvis-test rag na default"), (False, [], False))

    def test_l1_na_ucet_without_its_name_is_a_proposal(self):  # adv M24
        self.assertEqual(self.order_of("Přesuň rag na jiný účet")["to"], JO.SWITCH_ANY_ACCOUNT)
        for text in ("Přesuň rag na účet", "Přesuň rag na Účet.", "Přesuň ty na limitu na účet"):
            with self.subTest(text=text):
                self.assertIsNone(self.order_of(text))
        self.proposed("Přesuň jarvis-test na účet")

    def test_l1_prosim_inside_a_word_is_no_prosim(self):  # adv M19, testy m05
        self.assertEqual(self.order_of("Přesuň dlouho prosím na default")["names"], ["claude-server-d--dlouho"])
        for text in ("Přesuň dlouhoprosím na default", "Přesuň prosímdlouho na default",
                     "Přesuň rag a dlouhoprosím na default", "Přesuň dlouho na prosímdefault",
                     "Přesuň dlouho na defaultprosím"):
            with self.subTest(text=text):
                self.assertIsNone(self.order_of(text))

    def test_l1_k5_binds_every_session_of_the_call(self):  # adv M26
        # rag runs on lukas-kontexta, so the rotation sends it to lukas-z (the order's); jarvis-test runs on default,
        # its rotation picks lukas-kontexta: the second plan alone makes the whole call a proposal
        self.order(f"Přesuň jarvis-test a {OTHER} na lukas-z")
        rc, out, err = self.switch(OTHER, TARGET)
        self.assertEqual(rc, 0, err)
        self.assertEqual(self.requests(), {}, out)
        self.assertIn(f"(Lukáš řekl účet {JO.acct_say(self.B)}, přesun by šel na {JO.acct_say(KONTEXTA)})", out)
        waiting = [r for r in self.ops.all() if r["kind"] == "switch" and r["state"] == "proposed"]
        self.assertEqual([{n: p["to"] for n, p in r["args"]["plans"].items()} for r in waiting],
                         [{OTHER: self.B, TARGET: KONTEXTA}])
        self.ops.decide(waiting[0]["id"], False, "app:x")
        rc, out, err = self.switch(OTHER)  # the first plan alone goes at once
        self.assertEqual(rc, 0, err)
        self.assertEqual([r["to"] for r in self.requests().values()], [self.B], out)

    # ---- L2
    NOT_NAMES = ("ne", "stop", "az", "až", "kromě", "krome", "zruš", "zrus", "nic", "hned", "pak", "teď", "ted", "jo",
                 "taky", "ani", "jen", "potom")

    def test_l2_a_word_of_the_sentence_is_never_a_name(self):
        for w in self.NOT_NAMES + ("NE", "Stop"):
            sessions = dict(self.SESSIONS, **{"claude-server-z--" + w.lower(): {"short": w.lower()}})
            for text in (f"Přesuň crd-b1b, {w} na default", f"Přesuň {w} a crd-b1b na default",
                         f"Přesuň {w} na default", f"Přesuň crd-b1b a {w} na lukas-z"):
                with self.subTest(text=text):
                    self.assertIsNone(self.order_of(text, sessions))
        # a name that only begins like one of them stays a name
        sessions = dict(self.SESSIONS, **{"claude-server-z--nebe": {"short": "nebe"}})
        self.assertEqual(self.order_of("Přesuň nebe na default", sessions)["names"], ["claude-server-z--nebe"])
        # the hook: a session "ne" on the box, Lukáš's odd sentence is no order
        self.assertEqual(self.gate("Přesuň rag, ne na default"), (False, [], False))
        self.proposed("Přesuň jarvis-test, ne na default")
        self.assertEqual(JO.SWITCH_NOT_NAMES, set(self.NOT_NAMES))

    # ---- L3
    def test_l3_a_capital_a_splits_names(self):
        for text in ("PŘESUŇ JARVIS-TEST A CRD-B1B NA DEFAULT", "Přesuň jarvis-test A crd-b1b na default"):
            with self.subTest(text=text):
                self.assertEqual(self.gate(text), (True, sorted([TARGET, self.CRD]), False))

    def test_l3_the_summary_keeps_two_sessions_of_one_short_name_apart(self):
        dup = ["claude-server-a-yolo--dup", "claude-server-b-yolo--dup"]
        items = [({"name": n, "to": KONTEXTA, "frm": "default"}, {"final": "failed", "error": "typefail"}) for n in dup]
        one = JS.sentences(items, {}, self.env, JO)
        self.assertEqual(len(one), 1)
        self.assertIn("Přesun a-yolo--dup se nepovedl", one[0])
        self.assertIn("Přesun b-yolo--dup se nepovedl", one[0])
        with mock.patch.object(JS, "SAY_MAX", 80):
            lines = JS.sentences(items, {}, self.env, JO)
        self.assertEqual(lines[-1], "Nepřesunul nebo neověřil jsem a-yolo--dup, b-yolo--dup; podrobnosti v aplikaci.")
        # both "pokračuj" that did not go, and a short name no other session shares stays short
        items = [({"name": n, "to": KONTEXTA, "frm": "default"}, {"final": "switched", "mailError": "x"}) for n in dup]
        items.append(({"name": TARGET, "to": KONTEXTA, "frm": "default"}, {"final": "failed", "error": "typefail"}))
        with mock.patch.object(JS, "SAY_MAX", 80):
            self.assertEqual(JS.sentences(items, {}, self.env, JO)[-1],
                             f"Nepřesunul nebo neověřil jsem {J.short_name(TARGET)}; pokyn pokračovat jsem neposlal do "
                             "a-yolo--dup, b-yolo--dup; podrobnosti v aplikaci.")
        # one moved, the other not: the names tell them apart in the whole report, not only among the failures
        items = [({"name": dup[0], "to": KONTEXTA, "frm": "default"}, {"final": "switched"}),
                 ({"name": dup[1], "to": KONTEXTA, "frm": "default"}, {"final": "failed", "error": "typefail"})]
        with mock.patch.object(JS, "SAY_MAX", 60):
            lines = JS.sentences(items, {}, self.env, JO)
        self.assertEqual(lines[0], f"Přesunul jsem a-yolo--dup na účet {JO.acct_say(KONTEXTA)}.")
        self.assertEqual(lines[-1], "Nepřesunul nebo neověřil jsem b-yolo--dup; podrobnosti v aplikaci.")


class Round7Test(WorkerBase):
    """07-dodatek-po-overeni5.md: M1 a list of two or more names takes a name of letters only as a whole tmux name
    only, M2 `short_names` never gives two sessions one form, M3 the sentences warn, "Pokyn pokračovat do" and
    expired/busy/lost keep two "dup" apart."""
    CRD = Round5Test.CRD
    STORNO = "claude-server-st-yolo--storno"
    gate = Round5Test.gate
    proposed = Round5Test.proposed
    order_of = Round6Test.order_of
    SESSIONS = dict(Round6Test.SESSIONS, **{"claude-server-f--f5f-pokus": {"short": "f5f-pokus"}})
    B = Round5bTest.B

    def status(self):
        Round5Test.status(self)
        with open(os.path.join(self.fx.state, "status.json")) as f:
            st = json.load(f)
        st["sessions"][self.STORNO] = {"short": "storno"}
        with open(os.path.join(self.fx.state, "status.json"), "w") as f:
            json.dump(st, f)

    # ---- M1
    # the words of overeni5-adversarialni A1 that passed as names
    A1 = ("storno", "nebo", "počkej", "no", "asi", "možná", "ale", "nech", "zatím", "nikdy", "ještě", "nejdřív", "zítra",
          "později", "cancel", "wait")

    def test_m1_a_listed_name_of_letters_only_is_a_proposal(self):
        for w in self.A1 + ("Storno", "NEBO"):
            sessions = dict(self.SESSIONS, **{"claude-server-z--" + w.lower(): {"short": w.lower()}})
            for text in (f"Přesuň crd-b1b, {w} na default", f"Přesuň {w} a crd-b1b na default",
                         f"Přesuň crd-b1b a {w} na lukas-z", f"Přesuň crd-b1b, f5f-pokus a {w} na default"):
                with self.subTest(text=text):
                    self.assertIsNone(self.order_of(text, sessions))
            # one name alone stays as it was: Lukáš names that session
            self.assertEqual(self.order_of(f"Přesuň {w} na default", sessions)["names"], ["claude-server-z--" + w.lower()])
        for text in ("Přesuň rag a crd-b1b na default", "Přesuň crd-b1b, rag na lukas-z", "Přesuň dlouho a rag na default"):
            with self.subTest(text=text):
                self.assertIsNone(self.order_of(text))

    def test_m1_what_a_list_takes_at_once(self):
        self.assertEqual(self.order_of("Přesuň crd-b1b a f5f-pokus na lukas-z"),
                         {"names": ["claude-server-c--crd-b1b", "claude-server-f--f5f-pokus"], "limited": False,
                          "to": self.B})
        self.assertEqual(self.order_of("Přesuň claude-server-r--rag a crd-b1b na default")["names"],
                         ["claude-server-c--crd-b1b", "claude-server-r--rag"])
        self.assertEqual(self.order_of("Přesuň rag na default")["names"], ["claude-server-r--rag"])
        # each character that makes a listed name: a digit, ".", "_", "-"
        for name in ("rag2", "r.g", "r_g", "r-g"):
            sessions = dict(self.SESSIONS, **{"claude-server-z--" + name: {"short": name}})
            got = self.order_of(f"Přesuň crd-b1b a {name} na default", sessions)
            self.assertEqual(got and got["names"], ["claude-server-c--crd-b1b", "claude-server-z--" + name], name)
        # a whole tmux name of letters only goes (any case); the same word as a short name or alias does not
        for sessions, want in (({"infra": {"short": "infra"}}, ["claude-server-c--crd-b1b", "infra"]),
                               ({"claude-server-i--infra": {"short": "infra"}}, None),
                               ({"claude-server-i--x": {"short": "x", "alias": "infra"}}, None)):
            for text in ("Přesuň infra a crd-b1b na default", "Přesuň INFRA, crd-b1b na default"):
                got = self.order_of(text, dict(self.SESSIONS, **sessions))
                self.assertEqual(got and got["names"], want, (text, sessions))
        # a blank is no such character: an alias "Web Frontend" goes alone, in a list it is a proposal
        sessions = dict(self.SESSIONS, **{"claude-server-w--web": {"short": "web", "alias": "Web Frontend"}})
        self.assertEqual(self.order_of("Přesuň Web Frontend na default", sessions)["names"], ["claude-server-w--web"])
        self.assertIsNone(self.order_of("Přesuň crd-b1b a Web Frontend na default", sessions))
        # still unique: a listed name with "-" that two sessions share is a proposal
        sessions = dict(self.SESSIONS, **{"claude-server-q--crd-b1b": {"short": "crd-b1b"}})
        self.assertIsNone(self.order_of("Přesuň crd-b1b a f5f-pokus na default", sessions))

    def test_m1_one_word_of_the_old_set_alone_or_as_a_whole_name_stays_a_proposal(self):
        for w in ("ne", "stop", "Ne", "STOP"):
            sessions = dict(self.SESSIONS, **{"claude-server-z--" + w.lower(): {"short": w.lower()}})
            self.assertIsNone(self.order_of(f"Přesuň {w} na default", sessions), w)
        # a tmux session named just "ne" is a whole tmux name, the old set still says proposal
        sessions = dict(self.SESSIONS, ne={"short": "ne"})
        self.assertIsNone(self.order_of("Přesuň crd-b1b a ne na default", sessions))
        self.assertIsNone(self.order_of("Přesuň ne na default", sessions))

    def test_m1_through_the_hook(self):
        # overeni5-adversarialni A1 end to end: a session "storno" on the box
        self.assertEqual(self.gate("Přesuň jarvis-test, storno na lukas-z"), (False, [], False))
        self.proposed("Přesuň jarvis-test, storno na default")
        self.proposed("Přesuň rag a crd-b1b na default")
        self.proposed("Přepni jarvis-test a rag na lukas-kontexta-cz.")  # round 5's order: rag is letters only
        self.assertEqual(self.gate(f"Přesuň {OTHER} a crd-b1b na default"), (True, sorted([OTHER, self.CRD]), False))
        self.assertEqual(self.gate("Přesuň storno na default"), (True, [self.STORNO], False))
        self.assertEqual(self.gate("Přesuň rag na default"), (True, [OTHER], False))

    # ---- M2
    def test_m2_short_names_are_always_distinct(self):
        long_ = "claude-server-" + "projekt" * 6
        for names in (["claude-server-my proj", "claude-server-my_proj"], ["jarvis", "claude-server-jarvis"],
                      ["claude-server-\ufb01le", "claude-server-file"], ["rag", "rag-yolo", "q--rag-yolo"],
                      [long_ + "-a", long_ + "-b"], [long_ + "-" + str(i) for i in range(12)],
                      ["claude-server-a-yolo--dup", "claude-server-b-yolo--dup", "claude-server-c-yolo--x"],
                      ["claude-server-my proj", "claude-server-my_proj", "claude-server-my?proj", "claude-server-x--my_proj"]):
            with self.subTest(names=names):
                out = J.short_names(names)
                self.assertEqual(sorted(out), sorted(set(names)))
                self.assertEqual(len(set(out.values())), len(out), out)
                for v in out.values():
                    self.assertLessEqual(len(v), 40)
                    self.assertRegex(v, r"^[\w.~-]+(#\d+)?$")
        # what was distinct stays as it was
        self.assertEqual(J.short_names(["claude-server-a-yolo--dup", "claude-server-b-yolo--dup", "claude-server-c-yolo--x"]),
                         {"claude-server-a-yolo--dup": "a-yolo--dup", "claude-server-b-yolo--dup": "b-yolo--dup",
                          "claude-server-c-yolo--x": "x"})
        self.assertEqual(J.short_names(["claude-server-my proj", "claude-server-my_proj"]),
                         {"claude-server-my proj": "my_proj#1", "claude-server-my_proj": "my_proj#2"})
        # the report of A2: two sessions, two names
        items = [({"name": "claude-server-my proj", "to": KONTEXTA, "frm": "default"}, {"final": "switched"}),
                 ({"name": "claude-server-my_proj", "to": KONTEXTA, "frm": "default"},
                  {"final": "failed", "error": "typefail"})]
        one = JS.sentences(items, {}, self.env, JO)[0]
        self.assertIn("Přesunul jsem my_proj#1 na účet", one)
        self.assertIn("Přesun my_proj#2 se nepovedl", one)

    # ---- M3
    DUP = ("claude-server-a-yolo--dup", "claude-server-b-yolo--dup")

    def report(self, final, **st):
        items = [({"name": n, "to": KONTEXTA, "frm": "default"}, dict(st, final=final)) for n in self.DUP]
        if final == "switched":
            items = [(dict(e, warn=True), s) for e, s in items]
        lines = JS.sentences(items, {}, self.env, JO)
        self.assertEqual(len(lines), 1, lines)
        return lines[0]

    def test_m3_every_sentence_keeps_two_dup_apart(self):
        k = JO.acct_say(KONTEXTA)
        one = self.report("switched", mailError="x")
        self.assertIn(f"Přesunul jsem a-yolo--dup, b-yolo--dup na účet {k}.", one)
        self.assertIn("Pokyn pokračovat do a-yolo--dup jsem neposlal: x.", one)
        self.assertIn("Pokyn pokračovat do b-yolo--dup jsem neposlal: x.", one)
        self.assertIn(JS.WARN_AFTER.format(short="a-yolo--dup a b-yolo--dup"), one)
        for final, st, sentence in (
                ("expired", {}, "Přesun {} žádné zařízení s aplikací nevzalo, otevři aplikaci."),
                ("busy", {}, "Přesun {} vypršel: aplikace ho vzala a vrátila, session nepřesunula."),
                ("unknown", {"lost": True, "seen": "default"},
                 "Přesun {} aplikace vzala, ale nedokončila; session zůstala na účtu " + JO.acct_say("default") + "."),
                ("unknown", {"running": True, "seen": "default"},
                 "Přesun {} na účet " + k + " jsem neověřil: aplikace ho spustila, ale výsledek nenapsala; session běží"
                 " na účtu " + JO.acct_say("default") + "."),
                ("unknown", {"seen": "default"},
                 "Přesun {} na účet " + k + " jsem neověřil: session běží na účtu " + JO.acct_say("default") + ".")):
            with self.subTest(final=final, st=st):
                one = self.report(final, **st)
                for short in ("a-yolo--dup", "b-yolo--dup"):
                    self.assertIn(sentence.format(short), one)
                self.assertNotIn("Přesun dup ", one)


if __name__ == "__main__":
    unittest.main()
