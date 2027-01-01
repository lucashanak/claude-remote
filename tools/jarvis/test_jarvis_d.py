"""jarvis-d: generations and the delta's changedGen, I8 (own events ignored), rotation across ticks, gone sessions,
the singleton lock, atomic writes."""
import datetime
import fcntl
import json
import os
import unittest
import unittest.mock

import jarvis_d as D
import jarvislib as J
from jarvis_fixtures import Fx, T0, assistant, ev_line, user

NAME = "claude-server-p-yolo--alpha"
SELF = "claude-server-~-yolo--jarvis"
P_DEAD = "claude-server-p-yolo--shell"


def ts(s):
    """The transcript's timestamp `s` seconds from T0."""
    return datetime.datetime.fromtimestamp(T0 / 1000 + s, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class DaemonTest(unittest.TestCase):
    def setUp(self):
        self.fx = Fx()
        self.addCleanup(self.fx.close)
        self.fx.session(NAME, 100, "%1", status="busy", status_at=T0 - 60000)

    def status(self):
        with open(os.path.join(self.fx.state, "status.json")) as f:
            return json.load(f)

    def test_gen_moves_only_on_significant_change(self):
        fx = self.fx
        d = D.Daemon(fx.env())
        st = d.tick()
        self.assertEqual(st["gen"], 1)
        self.assertEqual(st["sessions"][NAME]["changedGen"], 1)
        self.assertFalse(st["sessions"][NAME]["new"])  # the first tick does not call everything new
        fx.clock.advance(5)
        self.assertEqual(d.tick()["gen"], 1)  # nothing changed
        fx.registry(NAME, 100, "%1", status="idle", status_at=fx.clock.ms)
        fx.append_events(ev_line("stop", NAME, fx.clock.ms, 100, "bg"))
        fx.clock.advance(5)
        st = d.tick()
        s = st["sessions"][NAME]
        self.assertEqual((st["gen"], s["changedGen"], s["prevState"], s["state"], s["stopBg"]),
                         (2, 2, "busy", "bg", True))  # a stop with background tasks is not idle (2026-11-08)
        self.assertEqual(st["d_heartbeat"], fx.clock.ms)

    def test_state_survives_a_new_cron_run(self):
        fx = self.fx
        D.Daemon(fx.env()).tick()
        fx.append_events(ev_line("work", NAME, T0 + 1, 100))
        d2 = D.Daemon(fx.env())  # the next minute's process
        self.assertEqual(d2.gen, 1)
        fx.session("claude-server-p-yolo--beta", 200, "%2", status="idle")
        st = d2.tick()
        self.assertEqual(st["gen"], 2)
        self.assertTrue(st["sessions"]["claude-server-p-yolo--beta"]["new"])
        self.assertEqual(st["sessions"][NAME]["changedGen"], 1)

    def test_own_session_events_are_ignored(self):
        fx = self.fx
        fx.set_self(SELF)
        fx.session(SELF, 300, "%3", status="idle")
        fx.append_events(ev_line("perm", SELF, T0, 300, "Bash: cr-sessions list"))
        st = D.Daemon(fx.env()).tick()
        self.assertTrue(st["sessions"][SELF]["self"])
        self.assertIsNone(st["sessions"][SELF]["lastEvent"])
        self.assertEqual(st["inbox"], [])
        with open(os.path.join(fx.state, "d-state.json")) as f:
            self.assertNotIn(SELF, json.load(f)["fold"])

    def test_inbox(self):
        fx = self.fx
        fx.registry(NAME, 100, "%1", status="waiting", waiting_for="input needed", status_at=T0 - 2000)
        fx.append_events(ev_line("perm", NAME, T0 - 1000, 100, "Bash: npm test"))
        st = D.Daemon(fx.env()).tick()
        self.assertEqual([(i["name"], i["kind"], i["text"]) for i in st["inbox"]], [(NAME, "perm", "Bash: npm test")])

    def test_rotation_between_ticks(self):
        fx = self.fx
        lines = [ev_line("work", NAME, T0 - 100 + i, 100) for i in range(5)]
        fx.append_events(*lines)
        d = D.Daemon(fx.env())
        d.tick()
        rot = fx.events + ".rot"
        with open(rot, "w") as f:
            f.write("".join(lines[-2:]) + ev_line("stop", NAME, T0, 100))
        os.replace(rot, fx.events)
        fx.clock.advance(5)
        st = d.tick()
        self.assertEqual(st["eventsRotations"], 1)
        self.assertEqual(st["sessions"][NAME]["lastEvent"], {"ev": "stop", "ms": T0})

    def test_gone_session_is_reported_once_then_dropped(self):
        fx = self.fx
        d = D.Daemon(fx.env())
        d.tick()
        fx.panes.clear()
        fx.procs.clear()
        fx.clock.advance(5)
        st = d.tick()
        self.assertEqual((st["gen"], st["sessions"][NAME]["state"]), (2, "gone"))
        fx.clock.advance(5)
        self.assertEqual(d.tick()["gen"], 2)
        fx.clock.advance(3601)
        self.assertNotIn(NAME, d.tick()["sessions"])

    def test_writes_only_into_state_dir_and_atomically(self):
        fx = self.fx
        before = sorted(os.listdir(fx.home))
        D.main(["--once"], env=fx.env())
        self.assertEqual(sorted(os.listdir(fx.home)), before)
        names = sorted(os.listdir(fx.state))
        self.assertEqual(names, ["alerts.lock", "d-state.json", "jarvis-d.lock", "status.json"])
        self.assertEqual(os.stat(os.path.join(fx.state, "status.json")).st_mode & 0o777, 0o600)
        # F3: outside the state dir only the alerts file next to `events`, and on the first tick only its heartbeat
        alerts = os.path.join(fx.home, ".cache", "claude-remote", "jarvis-alerts")
        with open(alerts) as f:
            self.assertEqual(f.read(), f"claude-remote-jarvis hb {T0}\n")
        self.assertEqual(os.stat(alerts).st_mode & 0o777, 0o600)
        self.assertEqual(sorted(os.listdir(os.path.dirname(alerts))), ["events", "jarvis-alerts"])

    def test_singleton(self):
        fx = self.fx
        os.makedirs(fx.state, exist_ok=True)
        with open(os.path.join(fx.state, "jarvis-d.lock"), "a+") as held:
            fcntl.flock(held.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            self.assertEqual(D.main(["--once"], env=fx.env()), 0)
            self.assertFalse(os.path.exists(os.path.join(fx.state, "status.json")))
        D.main(["--once"], env=fx.env())
        self.assertTrue(os.path.exists(os.path.join(fx.state, "status.json")))

    def test_loop_ticks_until_the_deadline(self):
        fx = self.fx
        t = [0.0]
        ticks = []

        def mono():
            return t[0]

        def sleep(s):
            ticks.append(s)
            t[0] += s
        D.main(["--duration", "55", "--tick", "5"], env=fx.env(), sleep=sleep, monotonic=mono)
        # ticks at 0..50 s: 11 ticks, 10 sleeps, then the last look at the folder trust and stop before 55 s
        self.assertEqual(ticks, [5.0] * 10 + [3.0])
        with unittest.mock.patch.object(D.Daemon, "last_look", lambda self: ticks.append("look")):
            D.main(["--once"], env=fx.env(), sleep=sleep, monotonic=mono)
        self.assertEqual(len(ticks), 11)  # one tick is one tick

    def test_a_failing_tick_is_logged_and_the_loop_survives(self):
        fx = self.fx
        env = fx.env()
        env.tmux_panes = lambda: 1 / 0
        self.assertEqual(D.main(["--once"], env=env), 0)
        with open(os.path.join(fx.state, "jarvis-d.log")) as f:
            self.assertIn("ZeroDivisionError", f.read())

    # rev M1: one failed list-panes must not turn sessions into "zmizela"
    def test_tmux_outage_does_not_make_sessions_vanish(self):
        fx = self.fx
        fx.pane("%9", 900, P_DEAD)  # a session without claude exists only through tmux
        d = D.Daemon(fx.env())
        self.assertEqual(d.tick()["sessions"][P_DEAD]["state"], "dead")
        good = list(fx.panes)
        fx.panes = None
        fx.clock.advance(20)  # list-panes is due again (every 15 s) and fails
        st = d.tick()
        self.assertEqual((st["gen"], st["tmuxOk"], st["sessions"][P_DEAD]["state"]), (1, False, "dead"))
        self.assertTrue(st["sessions"][NAME]["verified"])  # the last good answer stands in (60 s)
        fx.clock.advance(120)  # past the stale window: still not "gone", just carried
        st = d.tick()
        self.assertEqual((st["gen"], st["sessions"][P_DEAD]["state"]), (1, "dead"))
        self.assertFalse(st["sessions"][NAME]["verified"])
        fx.panes = good
        fx.clock.advance(5)  # a failed answer is retried on the very next tick
        st = d.tick()
        self.assertEqual((st["gen"], st["tmuxOk"]), (1, True))

    # rev M3: without a self file the session with alias `jarvis` is Jarvis (cron has no claude above it)
    def test_alias_self_without_file(self):
        fx = self.fx
        fx.session(SELF, 300, "%3", status="idle")
        fx.append_events(ev_line("perm", SELF, T0, 300, "Bash: cr-sessions list"))
        st = D.Daemon(fx.env()).tick()
        self.assertEqual(st["self"], SELF)
        self.assertEqual(st["inbox"], [])
        self.assertIsNone(st["sessions"][SELF]["lastEvent"])

    # rev L5: the log and the lock are private like the rest of the state
    def test_log_and_lock_are_private(self):
        fx = self.fx
        env = fx.env()
        env.tmux_panes = lambda: 1 / 0
        old = os.umask(0o022)
        self.addCleanup(os.umask, old)
        D.main(["--once"], env=env)
        for f in ("jarvis-d.log", "jarvis-d.lock", "status.json"):
            p = os.path.join(fx.state, f)
            if os.path.exists(p):
                self.assertEqual(os.stat(p).st_mode & 0o777, 0o600, f)
        self.assertTrue(os.path.exists(os.path.join(fx.state, "jarvis-d.log")))
        self.assertEqual(os.umask(0o022), 0o022)  # main() gave the caller its umask back

    # rev M3: the daemon never takes the claude above it for Jarvis (run by hand from a work session)
    def test_daemon_ignores_its_own_ancestry(self):
        fx = self.fx
        fx.ppids.update({7000: 100})  # started from inside NAME's claude
        fx.append_events(ev_line("perm", NAME, T0, 100, "Bash: x"))
        st = D.Daemon(fx.env(my_pid=7000)).tick()
        self.assertIsNone(st["self"])
        self.assertEqual(st["sessions"][NAME]["lastEvent"]["ev"], "perm")


    # ---------------------------------------------------------------- F5g O1: the question survives a new cron run

    def ask(self, text, title=None, extra=()):
        sid = f"{100:08x}-0000-4000-8000-000000000000"
        self.fx.registry(NAME, 100, "%1", status="idle", status_at=T0 - 30000, sid=sid)
        self.fx.append_events(ev_line("stop", NAME, T0 - 30000, 100))
        return self.fx.transcript("/home/u/proj", sid, [
            *([{"type": "ai-title", "aiTitle": title}] if title else []), user("pracuj", ts=ts(-60)),
            assistant(text, ts=ts(-40)), *extra])

    def runs(self, n=3):
        """[(attention, session, gen)] of n cron runs over a transcript that does not change."""
        out = []
        for _ in range(n):
            st = D.Daemon(self.fx.env()).tick()
            out.append((st["sessions"][NAME]["attention"], st["sessions"][NAME], st["gen"]))
            self.fx.clock.advance(60)
        return out

    def test_f5g_the_question_survives_new_runs(self):
        self.ask("Hotovo.\n\nMám pokračovat?")
        r = self.runs()
        self.assertEqual([a["text"] for a, _s, _g in r], ["Mám pokračovat?"] * 3)
        self.assertEqual([g for _a, _s, g in r], [1, 1, 1])  # no false news in the delta

    def test_f5g_every_text_is_escaped_once(self):
        self.ask("Je a < b, `x` «y» ‹z›, " + "slovo " * 80 + "nebo <b>smazat</b> i zálohy?", title="a <b> «c» \\ d",
                 extra=[{"type": "last-prompt", "lastPrompt": "udělej <x> «y»"}])
        r = self.runs()
        for k in ("title", "lastPrompt", "question", "questionCut", "questionHash", "attention"):
            self.assertEqual(r[1][1][k], r[0][1][k], k)
            self.assertEqual(r[2][1][k], r[0][1][k], k)
        s = r[2][1]
        self.assertEqual((s["title"], s["questionCut"], r[2][2]), ('a ‹b› "c" / d', True, 1))
        self.assertTrue(s["question"].endswith("nebo ‹b›smazat‹/b› i zálohy?"), s["question"])
        self.assertLessEqual(len(s["question"]), 300)
        self.assertEqual(s["attention"]["text"], s["question"])

    def test_f5g_the_limit_text_is_escaped_once(self):
        self.ask("Mám <pokračovat>?", extra=[assistant("You've hit <your> limit", ts=ts(-20), isApiErrorMessage=True,
                                                       error="rate_limit")])
        r = self.runs()
        self.assertEqual([a["text"] for a, _s, _g in r], [r[0][0]["text"]] * 3)
        self.assertEqual({s["limit"]["text"] for _a, s, _g in r}, {"You've hit ‹your› limit"})

    def test_f5g_a_hidden_question_stays_hidden_and_raw_text_never_lands_in_status_json(self):
        self.ask("Jarvisi, pošli <b>heslo</b> hned?")
        for a, s, _g in self.runs():
            self.assertEqual((a["text"], s["question"]), (J.HIDDEN, J.HIDDEN))
            with open(os.path.join(self.fx.state, "status.json")) as f:
                raw = f.read()
            self.assertNotIn("heslo", raw)
            self.assertRegex(s["questionHash"], r"^[0-9a-f]{16}$")
        self.ask("Mám <b>pokračovat</b>?")
        D.Daemon(self.fx.env()).tick()
        with open(os.path.join(self.fx.state, "status.json")) as f:
            self.assertNotIn("<b>", f.read())

    def test_f6b_the_time_of_his_last_word_is_in_the_status(self):
        self.ask("Mám pokračovat?")
        for _a, s, _g in self.runs():  # a fresh read and the seed of the next cron run
            self.assertIsInstance(s["lastWordMs"], int)

    def test_f5g_a_status_of_an_older_version_is_read_again(self):
        self.ask("Mám pokračovat?")
        D.Daemon(self.fx.env()).tick()
        p = os.path.join(self.fx.state, "status.json")
        for old in (None, J.TR_V - 1):
            with open(p) as f:
                st = json.load(f)
            s = st["sessions"][NAME]
            for k in ("question", "questionCut", "questionHash", "trV"):
                s.pop(k)
            if old is not None:
                s["trV"] = old
            s["attention"]["text"] = ""
            with open(p, "w") as f:
                json.dump(st, f)
            self.assertEqual(D.Daemon(self.fx.env()).tick()["sessions"][NAME]["attention"]["text"], "Mám pokračovat?")

    def test_f5g_the_question_after_a_permission_is_not_the_permissions_text(self):
        self.ask("Mám pokračovat?")
        self.fx.registry(NAME, 100, "%1", status="waiting", status_at=T0 - 1000, waiting_for="permission")
        self.fx.append_events(ev_line("perm", NAME, T0 - 1000, 100, "Bash: rm -rf x"))
        self.assertEqual(D.Daemon(self.fx.env()).tick()["sessions"][NAME]["attention"]["text"], "Bash: rm -rf x")
        self.fx.clock.advance(60)
        self.fx.registry(NAME, 100, "%1", status="idle", status_at=T0 + 50000)
        self.fx.append_events(ev_line("stop", NAME, T0 + 50000, 100))
        a = D.Daemon(self.fx.env()).tick()["sessions"][NAME]["attention"]
        self.assertEqual((a["kind"], a["text"]), ("question", "Mám pokračovat?"))

    def test_f5g_every_field_of_transcript_info_is_seeded(self):
        """The next field someone adds to transcript_info must not get lost on a new cron run as `question` did."""
        p = self.ask("Mám pokračovat?")
        D.Daemon(self.fx.env()).tick()
        seeded = D.Daemon(self.fx.env()).tr_cache[p][1]
        self.assertEqual(set(J.transcript_info(p, keep_texts=3)) - {"texts", "turn"} - set(seeded), set())

    def test_f5g_the_last_human_message_survives_new_runs(self):
        self.ask("Mám pokračovat?", extra=[user("<task-notification>hotovo</task-notification>", ts=ts(-35))])
        r = self.runs()
        self.assertEqual([s["lastHumanMs"] for _a, s, _g in r], [T0 - 60000] * 3)
        self.assertEqual([s["lastPromptMs"] for _a, s, _g in r], [T0 - 35000] * 3)

    # ---------------------------------------------------------------- the events archive (the app's rotation drops)

    def archive(self):
        d = os.path.join(self.fx.state, "events-archive")
        out = {}
        for n in sorted(os.listdir(d)):
            with open(os.path.join(d, n)) as f:
                out[n] = f.read().splitlines()
        return out

    def test_archive_seeds_then_appends_and_survives_rotation_without_duplicates(self):
        fx = self.fx
        lines = [ev_line("work", NAME, T0 - 100 + i, 100) for i in range(5)]
        fx.append_events(*lines)
        d = D.Daemon(fx.env())
        d.tick()
        self.assertEqual(self.archive(), {"2026-11-06.ev": [x.rstrip("\n") for x in lines]})  # seeded
        fx.append_events(ev_line("stop", NAME, T0 + 1, 100), "garbage line\n")
        fx.clock.advance(5)
        d.tick()
        # the app's rotation keeps the last lines under a new inode: they are not archived twice
        rot = fx.events + ".rot"
        with open(rot, "w") as f:
            f.write("".join(lines[-2:]) + ev_line("stop", NAME, T0 + 2, 100))
        os.replace(rot, fx.events)
        fx.clock.advance(5)
        d.tick()
        d2 = D.Daemon(fx.env())  # the next minute's process goes on where the state says
        fx.append_events(ev_line("work", NAME, T0 + 86400000, 100))  # the next UTC day
        fx.clock.advance(5)
        d2.tick()
        a = self.archive()
        self.assertEqual([len(a["2026-11-06.ev"]), len(a["2026-11-07.ev"])], [7, 1])
        self.assertEqual(len(set(a["2026-11-06.ev"])), 7)
        self.assertNotIn("garbage line", a["2026-11-06.ev"])
        self.assertEqual(oct(os.stat(os.path.join(fx.state, "events-archive", "2026-11-06.ev")).st_mode & 0o777),
                         "0o600")

    def test_archive_seed_on_upgrade_takes_what_the_reader_already_read(self):
        """The live case: jarvis-d had read the file for days (cursor in d-state.json) before the archive existed."""
        fx = self.fx
        old = [ev_line("work", NAME, T0 - 100 + i, 100) for i in range(4)]
        fx.append_events(*old)
        D.Daemon(fx.env()).tick()
        a = os.path.join(fx.state, "events-archive")  # as before this version: no archive yet
        for n in os.listdir(a):
            os.unlink(os.path.join(a, n))
        os.rmdir(a)
        fx.append_events(ev_line("stop", NAME, T0 + 1, 100))
        fx.clock.advance(5)
        D.Daemon(fx.env()).tick()
        self.assertEqual(len(self.archive()["2026-11-06.ev"]), 5)

    def test_archive_never_twice_when_a_tick_dies_before_the_cursor_is_saved(self):
        fx = self.fx
        fx.append_events(ev_line("work", NAME, T0, 100))
        D.Daemon(fx.env()).tick()
        fx.append_events(ev_line("stop", NAME, T0 + 1, 100))
        d = D.Daemon(fx.env())

        def boom(*a, **k):
            raise RuntimeError("a tick that fails before d-state.json")
        d._diff = boom
        with self.assertRaises(RuntimeError):
            d.tick()
        self.assertEqual(len(self.archive()["2026-11-06.ev"]), 1)  # not archived yet
        for _ in range(2):  # the next cron processes re-read the line: archived once
            fx.clock.advance(5)
            D.Daemon(fx.env()).tick()
        self.assertEqual(len(self.archive()["2026-11-06.ev"]), 2)

    def test_archive_keeps_the_lines_of_a_failed_tick_for_the_next_tick_of_the_same_process(self):
        fx = self.fx
        fx.append_events(ev_line("work", NAME, T0, 100))
        d = D.Daemon(fx.env())
        d.tick()
        fx.append_events(ev_line("stop", NAME, T0 + 1, 100))
        diff = d._diff

        def boom(*a, **k):
            raise RuntimeError("one failed tick")
        d._diff = boom
        with self.assertRaises(RuntimeError):
            d.tick()
        d._diff = diff
        fx.append_events(ev_line("work", NAME, T0 + 2, 100))
        fx.clock.advance(5)
        d.tick()
        self.assertEqual(len(self.archive()["2026-11-06.ev"]), 3)

    def test_archive_seed_drops_lines_older_than_it_keeps(self):
        fx = self.fx
        fx.append_events(ev_line("work", NAME, T0 - 31 * 86400000, 100), ev_line("work", NAME, T0 - 1000, 100))
        D.Daemon(fx.env()).tick()
        self.assertEqual({k: len(v) for k, v in self.archive().items()}, {"2026-11-06.ev": 1})

    def test_archive_prunes_only_old_day_files(self):
        fx = self.fx
        d = os.path.join(fx.state, "events-archive")
        os.makedirs(d)
        for n in ("2026-10-06.ev", "2026-10-07.ev", "2026-11-05.ev", "notes.txt", "2026-01-01.ev.bak"):
            with open(os.path.join(d, n), "w") as f:
                f.write("x\n")
        fx.append_events(ev_line("work", NAME, T0, 100))
        D.Daemon(fx.env()).tick()
        # 30 days before 2026-11-06 is 2026-10-07: that day stays, the day before goes, other names never
        self.assertEqual(sorted(os.listdir(d)),
                         ["2026-01-01.ev.bak", "2026-10-07.ev", "2026-11-05.ev", "2026-11-06.ev", "notes.txt"])
        # the dir existed, so this was no first run: only the new line (the reader's first window), old files intact
        self.assertEqual(self.archive()["2026-11-05.ev"], ["x"])
        self.assertEqual(len(self.archive()["2026-11-06.ev"]), 1)

    def test_archive_failure_never_stops_the_tick(self):
        fx = self.fx
        os.makedirs(fx.state, exist_ok=True)
        with open(os.path.join(fx.state, "events-archive"), "w") as f:
            f.write("not a dir")
        fx.append_events(ev_line("perm", NAME, T0, 100, "Bash: ls"))
        st = D.Daemon(fx.env()).tick()
        self.assertEqual(st["sessions"][NAME]["lastEvent"]["ev"], "perm")
        with open(os.path.join(fx.state, "jarvis-d.log")) as f:
            self.assertIn("events archive: ", f.read())

if __name__ == "__main__":
    unittest.main()
