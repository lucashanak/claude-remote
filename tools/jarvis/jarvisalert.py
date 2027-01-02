"""Jarvis F3: Jarvis speaks up by himself. Alerts for the app, modes, "nehlas" rules, reminders, waking Jarvis.

Shared by `jarvis_d.py` (AlertWorker: the only writer of the alerts file and the only waker), `cr_rules.py`,
`cr_jarvis.py`, `cr_task.py` (reminders) and `cr_digest.py` (briefing). Design: `JARVIS-navrh.md` §3 (binding),
`f3/00-brief.md` (the contract between the server and the app).

The contract, `~/.cache/claude-remote/jarvis-alerts` (append, one line per alert, read by the app's `tail -F`):
  claude-remote-jarvis <id> <block|done|info|incident> <ms> <b64(text)> <b64(tmux name) | ->
  claude-remote-jarvis <id> <jsay|jblock|jask|jblockask> <ms> <b64(Jarvis's own text, ≤ 400)> <b64(tmux name) | ->
      F5c: jsay = news; jblock = the batch blocks Lukáš (high priority); jask = exactly one proposal waits (action
      Ano); jblockask = both (high priority AND Ano). Old apps ignore these kinds.
  claude-remote-jarvis hb <ms>                                     every ~60 s while jarvis-d runs (the app's lease)
`text` is one Czech sentence (a batch: "N věcí: …"), no paths. A session's own words are in it only as the question at
the end of its answer (F5g V1: "X se ptá: «…»", escaped by `clean`, at most QUESTION_SAY_MAX). The last field is the
one session the line is about, or a literal `-` (a batch of several, an incident, a reminder). Only jarvis-d writes
it, under `<state>/alerts.lock`, each line with ONE os.write on an O_APPEND descriptor, and only jarvis-d rotates it:
over 2 MB the last 2000 lines go to a tmp file that is renamed over it (a new inode, which `tail -F` follows).

What makes an alert (§3 point 1) and nothing else:
- block     perm / ask / registry waiting / a Stop whose reply ends with a question, once it has waited its grace:
            a dialog (perm / ask / waiting) 1 min (F11); a limit or a stuck mail 3 min in a session working on a task
            from Jarvis, 15 min elsewhere, 1 min while Lukáš is present (some tmux client had input in the last 2 min). One episode = one alert; the same session blocked again
            on the same thing within 10 min is the same item (dedup); a block that ended before its grace, or one
            older than 6 h when first seen, is never told (expiry).
            F5g V1, a question at the end of an answer (not a dialog): its grace is 2 min (F11), 10 min
            in a session Lukáš is in himself (`is_open`; 3 min there when it works on a task), one session's questions
            come 30 min apart until he answers (a later one waits, it is not dropped),
            the same words come again only after a message of Lukáš's in that session, and a question, a limit or a
            stuck mail that ended while its batch waited is not told at all.
- done      what Lukáš asked to hear (HNED, §3 point 1): results of tasks given through Jarvis (a reply to a task's
            mail, told with the task's state; a session whose Stop had background tasks still runs, so it waits; a
            task's evidence `proof`; a task closed or failed by Jarvis; a task's mail that could not be delivered),
            a watch fired ("dej vědět, až…"), a reminder he set.
- info      news that is no reason to disturb him: F5c's stuck / crashed / usage, only as the fallback of a wake.
- incident  more than INCIDENT_N session starts/ends within a minute: one line at once, outside the batching.
Batching (§3 point 4): at most one line per 5 minutes, per 1 minute for a dialog or a question (F11), all due items in it. Modes (§3 point 7, `<state>/mode`):
normal; blocking = blocks, task results, reminders and incidents (watches wait); dnd[:<until ms>] = incidents only.
What a mode holds back stays pending until it expires. Rules "nehlas" (`<state>/rules`, cr-rules) drop matching
items, never perm/ask/waiting, incidents or reminders.

Waking Jarvis (F5c, Lukáš 2026-11-10 "je hrozně pasivní"): the batch above first wakes Jarvis instead of going out as
a template, when the wake route is open (Jarvis known, mail on, not the saver, under 60 wakes a day, no `wake-off`
switch) and the mode lets it (`wake_allowed`: dnd = incidents and perm/ask; blocking = blocks, his tasks, incidents).
The sources: blocks after their grace (perm/ask/waiting/question/limit/stuck mail), task results, fired watches and
reminders, incidents, and three new ones: a session busy without any sign of life for 30 min (`stuck`), a session
that vanished or lost its claude in the middle of work or with Jarvis's task (`crashed`), an account crossing 80/90 %
of its 5 h or 7 d window (`usage`); plus a round every 30 min when something Jarvis has not seen changed (`round`),
unless all of it is new and closed sessions (F6a A5, `_no_news`).
One wake at a time, ≤ 1 per 5 min (1 min with a dialog or a question in it), ≤ 60 a day (a session with over
4 dialogs an hour wakes him no more, its lines go out every 5 min; a dialog waits for an open wake 1 min at most); never while Lukáš talks to Jarvis (his prompt or a client's input on
Jarvis < 2 min, or Jarvis not idle), never while a proposal waits, never with mail off. The line is FIXED:
`[jarvis wake w-…] N událostí · cr-digest wake w-…` (the batch is `<state>/wakes/<w-id>.json`), pasted through the
mail's own checks (I1 live claude, I2 idle + settled + empty box + no selector, I3 Enter only over exactly our line,
I5 no client input in 20 s / copy-mode / hold). His FINAL text of that turn (stop_reason end_turn, read 1.5 s after
his Stop) becomes one j-line; an answer starting `[ticho]` says nothing (perm/ask/waiting and his own steps are told
anyway); a lost Enter gets two more over exactly our line (a deliberate deviation from the mail's I4 "≤ 2 Enters per
message": a wake may get up to 4 Enters, each only while the box holds exactly our line, see `_recover_enter`); no
paste within 3 min (a little longer when only the end of jarvis-d's run holds it, F6a A4) or no answer within 3 min
of the Enter that took = the batch's template lines. Jarvis's own account at ≥ 95 % 7 d or ≥ 85 % 5 h = the saver: no wakes,
templates only, said once in the delta.
"""
import base64
import datetime
import fcntl
import json
import os
import re
import secrets
import time
import unicodedata

import jarvislib as J

PREFIX = "claude-remote-jarvis"
# F5c: Jarvis's own words (jsay|jblock|jask) next to the templates; an old app ignores the kinds it does not know
# rev-f5c L1: `jblockask` = a blocking batch AND exactly one proposal: high priority like jblock, the Ano action like
# jask (one kind, so the six fields of the contract stay as they are)
J_KINDS = ("jsay", "jblock", "jask", "jblockask")
KINDS = ("block", "done", "info", "incident") + J_KINDS
SEVERITY = {"incident": 3, "block": 2, "done": 1, "info": 0}
ALERT_RE = re.compile(r"a-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}")
RULE_RE = re.compile(r"n-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}")
REMIND_RE = re.compile(r"r-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}")

ROTATE_BYTES = 2 * 1024 * 1024
ROTATE_KEEP = 2000
HB_EVERY_MS = 60 * 1000

# F11 (Lukáš 2027-01-01: "a jarvis mi hlásí věci s hrozným zpožděním"; measured: 10 to 14 min, all but 15 s of it this
# waiting): a dialog is told after a minute, a question after two. Only in a session he is in himself it waits 10 min, as
# F5g V1 wanted for all (he answers 128 of 186 himself by then)
GRACE_TASK_MS = 3 * 60 * 1000
GRACE_OTHER_MS = 15 * 60 * 1000
GRACE_PRESENT_MS = 60 * 1000
GRACE_DIALOG_MS = 60 * 1000
QUESTION_GRACE_MS = 2 * 60 * 1000
QUESTION_OPEN_GRACE_MS = 10 * 60 * 1000
# he is in a session this long after his last key in its window or his last message there. A client that has only attached
# proves nothing: the app attaches to all of them at once, and that moves client_activity too
OPEN_MS = 5 * 60 * 1000
ATTACH_MS = 30 * 1000  # as in jarvisdecide
QUESTION_GAP_MS = 30 * 60 * 1000
QTOLD_KEEP_MS = 24 * 3600 * 1000
QUESTION_SAY_MAX = 160
QUESTION_SIZES = (QUESTION_SAY_MAX, 80, 40, 0)  # of each question's words in a line with other things
PRESENT_MS = 2 * 60 * 1000
PRESENCE_EVERY_MS = 15 * 1000
BATCH_GAP_MS = 5 * 60 * 1000
FAST_GAP_MS = 60 * 1000  # F11: between two lines, and two wakes, when the next one is a dialog or a question
# F11: a dialog stands at most this long behind a wake that is still open, then its line goes out without Jarvis
DIALOG_WAIT_MS = GRACE_DIALOG_MS + FAST_GAP_MS
# F11: a session that asked for permission this often within an hour is in a loop: its further dialogs take the 5-minute
# pause and no wake, so it cannot use up the day's wakes of all the others
LOOP_N = 4
LOOP_MS = 3600 * 1000
BLOCK_STALE_MS = 6 * 3600 * 1000
REPEAT_MS = 10 * 60 * 1000
# live 2026-11-12 (moje-prace-1b): one dialog told twice, "chce povolení" (the hook's perm) and "čeká na tebe" (the
# registry's waiting). A waiting within this long of a perm / ask of the session, with no stop / work / askdone in
# between, is that same dialog under another name. Every new perm / ask (another event ms) is a new item: a perm
# approved in the app leaves no event behind (PreToolUse is not hooked), so the next one 3 min later is a new dialog.
DIALOG_KINDS = ("perm", "ask", "waiting")
FAST_KINDS = DIALOG_KINDS + ("question",)
EPISODE_MS = 10 * 60 * 1000
EXPIRE_MS = {"task": 2 * 3600 * 1000, "watch": 3600 * 1000, "reminder": 2 * 3600 * 1000, "incident": 10 * 60 * 1000,
             "closed": 2 * 3600 * 1000, "goal": 12 * 3600 * 1000}
OWNER_SIG = "waiting|" + J.OWNER_CZ
INCIDENT_N = 8
INCIDENT_WINDOW_MS = 60 * 1000
INCIDENT_COOLDOWN_MS = 10 * 60 * 1000
# F5c (Lukáš 2026-11-10: "events + a round"): one wake per 5 minutes at most (F11: see wake_gap), 60 a day
WAKE_GAP_MS = 5 * 60 * 1000
WAKE_DAY_MAX = 60
TEXT_MAX = 400
WAKE_PREFIX = "[jarvis wake "
MIN_TIME_LEFT_S = 25
# the wake must be in Jarvis's box this long after its batch formed, and his answer must follow this long after the
# paste; otherwise the batch goes out as today's template lines (the fallback)
PASTE_WAIT_MS = 3 * 60 * 1000
# F6a A4: a wake that only the end of jarvis-d's run holds waits for the next run (cron, every minute) past its 3 minutes
NEXT_RUN_MS = 90 * 1000
REPLY_WAIT_MS = 3 * 60 * 1000
# F5g R4: a batch that blocks nobody waits for the question Lukáš is about to answer at most this long past its deadline,
# also when nobody can tell whether one is open (Mail._pending counts an error as a question)
QUESTION_WAIT_MS = 10 * 60 * 1000
# "never during Lukáš's conversation": his prompt to Jarvis, or input of a client attached to Jarvis, this fresh
CONVERSATION_MS = 2 * 60 * 1000
ROUND_MS = 30 * 60 * 1000
# F6a A5: a round is no news when all of it is sessions Lukáš or the app closed and new ones, except on an account at
# ROUND_USAGE % or more, and except within ROUND_TALK_MS of Lukáš's words to Jarvis (he may wait for the end of them)
ROUND_TALK_MS = 6 * 3600 * 1000
ROUND_USAGE = 80
STUCK_MS = 30 * 60 * 1000
# live 2026-11-12: one session waiting for its workflow agents was "stuck" 4x in a day; one episode is told at most
# once in 3 h per session, even when an event comes in between and the silence starts again
STUCK_COOLDOWN_MS = 3 * 3600 * 1000
# r1125 P2 (live night 22./23. 11.: PR-reviews on its weekly limit woke Jarvis every 20 min for 12 h, ~40 times, each
# answered [ticho]): a block or a stuck session Jarvis answered after a wake (wake-said) wakes him again only when it
# changed. "Unchanged" = the same kind and the same since; a limit or a stuck mail also by the same sig (their since
# is not the episode's: a limit's first hit drops out of the transcript tail). Kept this long after it last applied.
ANSWERED_KEEP_MS = 24 * 3600 * 1000
# r1125 kolo 2 (HIGH): the sig stands for the state only while the block stands, or came back within this gap; a limit
# with the same text after a longer pause ("resets 3pm" again the next day) is a new limit
ANSWERED_SIG_GAP_MS = 60 * 60 * 1000
SIG_SAME_KINDS = ("limit", "mail")
CRASH_FRESH_MS = 10 * 60 * 1000
CRASH_CLOSED_MS = 15 * 60 * 1000
# F9: Jarvis's own goal proposal: Prague hours, and Lukáš wrote somewhere this recently (his "ano" lives 10 minutes)
IDEA_FROM_H, IDEA_TO_H = 10, 18
IDEA_HERE_MS = 30 * 60 * 1000
IDEA_CHECK_MS = 60 * 1000
USAGE_LEVELS = (80, 90)
# r1125 P3 (a week of "Účet X je na 80/90 % …, Nic jsem nedělal." ≈ 15×, every account and window): a crossing is told
# only for Jarvis's own account, when no other account has room (5 h < 80 and 7 d < 90), or at 7 d ≥ 95; at most once
# per account and day. 95 is a level of the week only (the 5 h window at 95 is the saver's business on his account).
USAGE_LEVELS_7D = (80, 90, 95)
USAGE_ROOM_5H, USAGE_ROOM_7D, USAGE_ALWAYS_7D = 80, 90, 95
USAGE_FRESH_S = 900
USAGE_EVERY_MS = 30 * 1000
# the saver: Jarvis's own account this spent stops the wakes (templates go on); said once in the delta
SAVER_7D, SAVER_5H = 95, 85
WAKES_KEEP_MS = 2 * 86400 * 1000
WAKES_KEEP_N = 200
# Lukáš's (and the lead's) instant switch back to the F3 behaviour: no wake at all, templates only
WAKE_OFF = "wake-off"
# rev-f5c L2: an answer that STARTS with [ticho] is silence; whatever follows it is dropped
SILENT_RE = re.compile(r"\s*\[ticho\]", re.IGNORECASE)
# rev-f5c H1: Claude writes the transcript a moment after the Stop hook: the final text is read this long after it
REPLY_SETTLE_MS = 1500
# rev-f5c L6: a wake line left in Jarvis's box by a lost Enter gets this many more Enters (only over exactly it)
RECOVER_ENTERS = 2
_ID_WORD = re.compile(r"\b[amnrtwx]-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}\b")
_MD = re.compile(r"[*`#>|]+|(?<!\w)_+|_+(?!\w)")  # markdown marks; an underscore inside a name stays

MODES = ("normal", "blocking", "dnd")
MODE_CZ = {"normal": "normální", "blocking": "jen blokující", "dnd": "nerušit"}
# never silenced by a rule: what blocks Lukáš outright
NEVER_SILENCED = ("perm", "ask", "waiting")
RULE_KINDS = ("question", "task", "watch", "*")
RULE_KIND_CZ = {"question": "odpovědi končící otázkou", "task": "výsledky úkolů", "watch": "splněné hlídky",
                "*": "všechno kromě povolení, dotazů a dialogů"}
RULE_TTL_MS = 7 * 86400 * 1000
RULES_MAX = 50
REMIND_MAX_MS = 7 * 86400 * 1000
REMIND_TEXT_MAX = 200
# Lukáš's own ones, by cr-task or by voice (jarvisvoice)
REMIND_LUKAS_MAX_MS = 400 * 86400 * 1000
REMIND_LUKAS_OPEN = 200
REMIND_LUKAS_TEXT_MAX = 380  # told whole: with "Připomínka: " it fits one alert (TEXT_MAX)
# a prompt of Lukáš's that asks for silence; cr-rules from Jarvis's pane needs one (see cr_rules.py). Imperatives
# only (rev-f3 MED2): "Proč jsi mi to nehlásil?" or "nechci teď nic měnit" are not a request to be silent.
SILENCE_WORDS = re.compile(r"\bnehl[aá]s(?:te)?\b|\bnehlásit\b|přesta[nň]\w*\s+(?:to\s+|mi\s+)?hl[aá]sit"
                           r"|\bneozývej|\bneotravuj|\bnechci\s+(?:to\s+|už\s+)?(?:slyšet|hlásit|to\s+vědět)",
                           re.IGNORECASE)
# a prompt that asks for a quiet mode; cr-jarvis mode dnd|blocking from Jarvis's pane needs one (rev-f3 MED1)
QUIET_WORDS = re.compile(r"\bneruš|\bnerušit\b|\bdnd\b|jen\s+blokující|jen\s+důležit", re.IGNORECASE)
PROMPT_FRESH_MS = 10 * 60 * 1000
PER_PROMPT = 3


def _i(v):
    r = J._int(v)
    return 0 if r is None else r


def b64(s):
    return base64.b64encode(s.encode("utf-8")).decode("ascii")


def new_id(prefix, ms):
    t = datetime.datetime.fromtimestamp(ms / 1000, datetime.timezone.utc).strftime("%Y%m%dT%H%M%S")
    return f"{prefix}-{t}-{secrets.token_hex(4)}"


hm = J.hm


def when_cz(ms, now):
    """'15:30', 'zítra 7:00', '14. 11. 9:00', with the year when it is nearly a year away (Prague time)."""
    d, n = J.local(ms), J.local(now)
    t = f"{d.hour}:{d.minute:02d}"
    if d.date() == n.date():
        return t
    if d.date() == (n + datetime.timedelta(days=1)).date():
        return "zítra " + t
    return f"{d.day}. {d.month}. {f'{d.year} ' if abs((d - n).days) > 300 else ''}{t}"


# ---------------------------------------------------------------------------------------------------------- time

AT_RE = re.compile(r"(?:(\d{4}-\d{2}-\d{2})[ T])?([01]?\d|2[0-3])[:.]([0-5]\d)")
IN_RE = re.compile(r"(?:(\d{1,3})d)?(?:(\d{1,3})h)?(?:(\d{1,4})m)?")


def parse_at(s, now, dated=False):
    """HH:MM -> ms of its next occurrence in Prague time (today, or tomorrow when it has passed); with
    `dated` also YYYY-MM-DD HH:MM -> that very moment, only ahead of now. An hour the spring skips moves on by it. ValueError."""
    m = AT_RE.fullmatch((s or "").strip())
    if not m or m.group(1) and not dated:
        raise ValueError("čas je HH:MM, např. 15:30" + (", nebo YYYY-MM-DD HH:MM" if dated else ""))
    n = J.local(now)
    t = datetime.datetime(n.year, n.month, n.day, int(m.group(2)), int(m.group(3)))
    if m.group(1):
        try:
            y, mo, d = map(int, m.group(1).split("-"))
            t = t.replace(year=y, month=mo, day=d)
        except ValueError:
            raise ValueError(f"datum {m.group(1)} neexistuje") from None
        if J.to_ms(t, now) <= now:
            raise ValueError("tenhle čas už minul")
        return J.to_ms(t, now)
    ms = J.to_ms(t, now)
    return ms if ms > now else J.to_ms(t + datetime.timedelta(days=1), now)


def parse_in(s):
    """'90m', '2h', '1h30m', '1d' -> ms. ValueError."""
    m = IN_RE.fullmatch((s or "").strip())
    if not m or not any(m.groups()):
        raise ValueError("doba je např. 30m, 2h, 1h30m nebo 1d")
    d, h, mi = (int(x or 0) for x in m.groups())
    ms = ((d * 24 + h) * 60 + mi) * 60000
    if ms <= 0:
        raise ValueError("doba musí být kladná")
    return ms


# ---------------------------------------------------------------------------------------------------------- mode

def read_mode(env, now):
    """(mode, until_ms or None). Anything unreadable or expired is `normal`: a broken file must make Jarvis louder,
    never silent."""
    try:
        with open(env.path("mode"), encoding="utf-8") as f:
            raw = f.read(200).strip()
    except OSError:
        return "normal", None
    mode, _, until = raw.partition(":")
    if mode not in MODES:
        return "normal", None
    if mode != "dnd" or not until:
        return mode, None
    try:
        u = int(until)
    except ValueError:
        return "normal", None
    return ("dnd", u) if u > now else ("normal", None)


def write_mode(env, mode, until=None):
    os.makedirs(env.state_dir, mode=0o700, exist_ok=True)
    J.atomic_write(env.path("mode"), (f"{mode}:{until}" if until else mode) + "\n")


def mode_say(mode, until, now):
    if mode == "dnd":
        return "Nerušit" + (f" do {when_cz(until, now)}" if until else " do odvolání") + ", ozvu se jen při incidentu."
    if mode == "blocking":
        return "Jen blokující: hlásím povolení, dotazy, výsledky úkolů, připomínky a incidenty."
    return "Normální režim."


# F5c sources that are news, not a reason to break a quiet mode (and none of them had a template before F5c)
INFO_SRC = ("stuck", "crashed", "usage", "round")


def allowed_by_mode(item, mode):
    """May a TEMPLATE line carry it now (F3, unchanged; the F5c sources only in the normal mode)."""
    if mode == "dnd":
        return item["src"] == "incident"
    if mode == "blocking":
        return item["src"] not in ("watch",) + INFO_SRC
    return True


def wake_allowed(item, mode):
    """May it wake Jarvis now (F5c): dnd = an incident or a permission / question of a session; blocking = blocks
    (perm/ask/waiting/question/limit/stuck mail), his own tasks' results, incidents; normal = everything."""
    if mode == "dnd":
        return item["src"] == "incident" or always_told(item)
    if mode == "blocking":
        return item["src"] in ("block", "task", "incident", "goal")
    return True


def always_told(item):
    """rev-f5c M1: what no rule silences (perm, ask, waiting) is told in every mode and after [ticho] too."""
    return item.get("src") == "block" and item.get("sub") in NEVER_SILENCED


def blocking_item(item):
    """jblock: the batch holds something that blocks Lukáš (perm/ask/waiting, a limit, an incident …)."""
    return item["src"] in ("block", "incident", "goal")


def jarvis_text(raw):
    """Jarvis's answer as one notification / TTS text: no markdown, no ids, no paths, one line, ≤ 400 characters
    (cut at a sentence end when it can be). It is still DATA for the app (shown and spoken, never executed)."""
    t = J.safe_text(_MD.sub("", raw or ""), TEXT_MAX * 3) or ""
    if t == J.HIDDEN:
        return ""
    t = _ID_WORD.sub("", t)
    t = " ".join(w for w in t.split() if "/" not in w and not w.startswith("~") and w not in ("-", "•"))
    if len(t) > TEXT_MAX:
        cut = t[:TEXT_MAX]
        end = max(cut.rfind(". "), cut.rfind("? "), cut.rfind("! "))
        t = cut[:end + 1] if end > TEXT_MAX // 2 else cut[:TEXT_MAX - 1].rstrip() + "…"
    return t.strip()


# ---------------------------------------------------------------------------------------------------------- stores

class Store:
    """A small JSON-lines file under its own flock: append (reminders, events) or rewrite (rules)."""

    def __init__(self, env, name):
        self.env = env
        self.path = env.path(name)
        self.lock_path = env.path(name + ".lock")

    TAIL = 1024 * 1024

    def lines(self):
        out = []
        for line in J.read_tail(self.path, self.TAIL):
            try:
                d = json.loads(line)
            except ValueError:
                continue  # a torn or foreign line never breaks the fold
            if isinstance(d, dict):
                out.append(d)
        return out

    def locked(self, fn):
        os.makedirs(self.env.state_dir, mode=0o700, exist_ok=True)
        with open(self.lock_path, "a+") as lk:
            fcntl.flock(lk.fileno(), fcntl.LOCK_EX)
            try:
                return fn()
            finally:
                fcntl.flock(lk.fileno(), fcntl.LOCK_UN)

    def append_raw(self, d):
        fd = os.open(self.path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
        try:
            os.write(fd, (json.dumps(d, ensure_ascii=False, separators=(",", ":")) + "\n").encode())
            os.fsync(fd)
        finally:
            os.close(fd)

    def rewrite_raw(self, rows):
        J.atomic_write(self.path, "".join(json.dumps(r, ensure_ascii=False, separators=(",", ":")) + "\n"
                                          for r in rows))


class Rules(Store):
    """`<state>/rules`: one rule per line `{id, match:{session?, kind?}, until_ms, created, by, note?, prompt?}`.
    Rewritten (tmp + rename) by cr-rules only; jarvis-d reads it. Expired rules are dropped on the next write."""

    def __init__(self, env):
        super().__init__(env, "rules")

    def all(self, now=None):
        out = []
        for d in self.lines():
            m = d.get("match")
            if not (RULE_RE.fullmatch(str(d.get("id"))) and isinstance(m, dict) and isinstance(d.get("until_ms"), int)
                    and isinstance(d.get("created"), int)):
                continue
            # rev-f3 LOW8: a hand-written rule cannot outlive the 7 days nor date itself into the future
            if d["until_ms"] > d["created"] + RULE_TTL_MS or (now is not None and d["created"] > now + 60000):
                continue
            if m.get("kind") in NEVER_SILENCED:
                continue  # hand-edited: such a rule never counts
            if now is None or d["until_ms"] > now:
                out.append(d)
        return out

    @staticmethod
    def matches(rule, item, sessions=None):
        """Whole-name match against the session's tmux name, short name, alias or folder: no globs, so a rule says
        exactly which sessions it covers (and the gate needs no `*` in an argument)."""
        # F4 "Zavřel jsem X." is the receipt of an act with its undo ("Vrátit"), not news: no rule silences it
        if item.get("sub") in NEVER_SILENCED or item["src"] in ("incident", "reminder", "closed", "approve"):
            return False
        m = rule.get("match") or {}
        kind = m.get("kind") or "*"
        src_kind = "question" if item["src"] == "block" else item["src"]
        if kind != "*" and kind != src_kind:
            return False
        pat = m.get("session")
        if not pat:
            return True
        name = item.get("name")
        if not name:
            return False
        return pat in session_keys(name, (sessions or {}).get(name))

    def silenced(self, item, now, sessions=None, rules=None):
        for r in (self.all(now) if rules is None else rules):
            if self.matches(r, item, sessions):
                return r
        return None


def session_keys(name, s=None):
    folder, alias, _ = J.parse_name(name)
    keys = {name, J.short_name(name), folder, alias}
    if isinstance(s, dict):
        keys |= {s.get("short"), s.get("alias"), s.get("folder")}
    return {k for k in keys if k}


class Reminders(Store):
    """`<state>/reminders.jsonl`: events add (cr-task remind), cancelled (cr-task unremind), fired (jarvis-d).
    A reminder's state is the fold of its events, as in tasks.jsonl. Lukáš's may lie 400 days ahead, so more of it is read."""
    TAIL = 16 * 1024 * 1024

    def __init__(self, env):
        super().__init__(env, "reminders.jsonl")

    def fold(self, events=None):
        rs = {}
        for e in self.lines() if events is None else events:
            rid, ev = e.get("id"), e.get("ev")
            if not REMIND_RE.fullmatch(str(rid)):
                continue
            if ev == "add" and rid not in rs and isinstance(e.get("due"), int):
                rs[rid] = {"id": rid, "text": e.get("text"), "due": e["due"], "created": e.get("at"),
                           "by": e.get("by"), "state": "open", "closedAt": None}
            elif ev in ("fired", "cancelled") and rid in rs and rs[rid]["state"] == "open":
                rs[rid].update(state=ev, closedAt=e.get("at"))
        return rs

    def append(self, ev, guard=None):
        def go():
            if guard:
                why = guard(self.fold())
                if why:
                    return why
            self.append_raw(ev)
            return None
        return self.locked(go)


# ---------------------------------------------------------------------------------------------------------- the file

def alert_line(aid, kind, ms, text, name=None):
    return f"{PREFIX} {aid} {kind} {ms} {b64(text)} {b64(name) if name else '-'}\n"


def parse_alert(line):
    """{id, kind, ms, text, name} | {hb: ms} | None."""
    f = line.split()
    if len(f) < 3 or f[0] != PREFIX:
        return None
    if f[1] == "hb":
        return {"hb": _i(f[2])} if f[2].isdigit() else None
    if len(f) != 6 or not ALERT_RE.fullmatch(f[1]) or f[2] not in KINDS or not f[3].isdigit():
        return None
    try:
        text = base64.b64decode(f[4], validate=True).decode("utf-8")
        name = None if f[5] == "-" else base64.b64decode(f[5], validate=True).decode("utf-8")
    except (ValueError, UnicodeDecodeError):
        return None
    return {"id": f[1], "kind": f[2], "ms": int(f[3]), "text": text, "name": name}


def read_alerts(env, since_ms=0):
    out = []
    for line in J.read_tail(env.alerts_path, 1024 * 1024):
        a = parse_alert(line)
        if a and "id" in a and a["ms"] > since_ms:
            out.append(a)
    return out


class AlertFile:
    def __init__(self, env):
        self.env = env
        self.path = env.alerts_path
        self.lock_path = env.path("alerts.lock")

    def write(self, line):
        """One line, one write(2) on O_APPEND, under the lock; rotation under the same lock."""
        os.makedirs(os.path.dirname(self.path), exist_ok=True)
        os.makedirs(self.env.state_dir, mode=0o700, exist_ok=True)
        with open(self.lock_path, "a+") as lk:
            fcntl.flock(lk.fileno(), fcntl.LOCK_EX)
            try:
                self._rotate()
                fd = os.open(self.path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
                try:
                    os.write(fd, line.encode("utf-8"))
                finally:
                    os.close(fd)
            finally:
                fcntl.flock(lk.fileno(), fcntl.LOCK_UN)

    def _rotate(self):
        try:
            if os.path.getsize(self.path) <= ROTATE_BYTES:
                return
        except OSError:
            return
        keep = J.read_tail(self.path, ROTATE_BYTES)[-ROTATE_KEEP:]
        J.atomic_write(self.path, "".join(l + "\n" for l in keep))


# ---------------------------------------------------------------------------------------------------------- words

def clean(s, n):
    """A short text for an alert: escaped like every session text, and without anything that looks like a path."""
    t = J.safe_text(s, n * 2) or ""
    t = " ".join(w for w in t.split() if "/" not in w and not w.startswith("~"))
    if len(t) > n:
        t = t[:n - 1].rstrip() + "…"
    return t


def own_words(s, n):
    """Lukáš's own text for his eyes and ears, as he said it: control characters and the length only. Never for Jarvis."""
    s = unicodedata.normalize("NFC", s) if isinstance(s, str) else ""
    s = " ".join("".join(" " if unicodedata.category(c) in ("Cc", "Cf", "Cs", "Co", "Zl", "Zp") else c for c in s).split())
    return s if len(s) <= n else s[:n - 1].rstrip() + "…"


BLOCK_CZ = {"perm": "chce povolení", "ask": "se ptá", "waiting": "čeká na tebe", "question": "se v odpovědi ptá",
            "limit": "narazila na limit účtu a stojí", "mail": "zatím nedostala zprávu od Jarvise"}
# F5g R6: why Lukáš's "ano" was not taken (the `reason` of an `unread`). "přečtu" is said only where the delta of that very
# prompt tells Jarvis to read the sentence again (jarvisops OPS_LINE, jarvismail MAIL_LINE)
UNREAD_TEXT = {
    "unsaid": "Jarvis návrh neřekl doslova, nic jsem neprovedl. Zeptejte se ho znovu.",
    "not-last": "Jarvis po návrhu zprávy řekl ještě něco dalšího, proto jsem ji neposlal. Zeptejte se ho znovu.",
    "late": "Od návrhu uplynulo moc času, pro jistotu ho přečtu znovu.",
    "newer-alert": "Mezitím přišlo jiné hlášení, pro jistotu návrh přečtu znovu.",
    "several": "Čeká víc návrhů, řekněte prosím, který.",
    "long": "Dlouhou zprávu po samotném ano neposílám. Schvalte ji v aplikaci, pane.",
}
TEMPLATE_KIND = {"task": "done", "watch": "done", "reminder": "done", "incident": "incident", "closed": "done",
                 "stuck": "info", "crashed": "info", "usage": "info", "round": "info", "auto": "done", "approve": "jsay",
                 "goal": "block"}
# A message approved but stuck in the queue this long is told (2026-11-09: one waited 16 h, nobody knew).
MAIL_STUCK_MS = 10 * 60 * 1000


def unread_text(e):
    return UNREAD_TEXT.get(e.get("reason")) or UNREAD_TEXT["unsaid"]


def question_text(text, n=QUESTION_SAY_MAX):
    """A session's question for a sentence (F5g V1), "" when there is none to show. A long one keeps its END, where the
    thing asked stands."""
    t = clean(text, TEXT_MAX)
    return "" if t == J.HIDDEN else tail_of(t, n)


def tail_of(t, n):
    """At most the last `n` characters, from a whole word on, "…" before them."""
    if len(t) > n:
        tail = t[-(n - 1):]
        t = "…" + (tail.partition(" ")[2] or tail)
    return t


def block_sentence(name, kind, text=None, n=QUESTION_SAY_MAX):
    """`n` = the most characters of a question's words, 0 = without them."""
    q = question_text(text, n) if kind == "question" and n else ""
    if q:
        return f"{J.short_name(name)} se ptá: «{q}»"
    return f"{J.short_name(name)} {BLOCK_CZ.get(kind, 'čeká na tebe')}"


def questions_text(entries, k=None):
    """Several questions as one line (F5g V1): how many sessions ask, the oldest one's words, the names of the rest, at
    most `k` sessions by name."""
    n = len(entries)
    q = question_text(entries[0].get("data"))
    first = J.short_name(entries[0]["name"]) + (f" «{q}»" if q else "")
    k = n if k is None else k
    rest = ", ".join(J.short_name(e["name"]) for e in entries[1:k])
    return (f"{'Ptají' if n < 5 else 'Ptá'} se {J.num_f(n)} {J.plural(n, 'session', 'sessions', 'sessions')}: "
            f"{first}" + (f"; dále {rest}" if rest else "") + (f" {_more(n - k)}" if k < n else "") + ".")


# F5g V5: an answer that sends Lukáš to look for the question it could have said, or says only that there is one
# (on jarvismail.yes_fold). "Tohle schvalte v aplikaci" is no such answer.
# U6: "jestli má opravit text v aplikaci" tells what is asked, so a sentence with such a clause is no link
EMPTY_LINK = re.compile(r"(?:^|[.!?])(?![^.!?]*\b(?:jestli|zda(?:li)?)\b)[^.!?]*"
                        r"\b(?:zneni|otazk\w*|text\w*|podrobnost\w*|najdete|uvidite|prectete|podivejte se)\b"
                        r"[^.!?]*\b(?:aplikac\w*|app(?:ce|ku|ky|ka)?)\b"
                        r"|\bkonci (?:\w+ )?otazkou\s*(?:[.!]|$)")


def _more(n):
    return f"a {n} {J.plural(n, 'další', 'další', 'dalších')}"


def is_question(e):
    return e.get("src") == "block" and e.get("sub") == "question"


def batch_line(entries):
    """(text, said, left): one entry as it is, several as "N věcí: a; b; c.". U1: the dialogs come first and whole, the
    words of the questions are shortened before anything is left out. `left` = what is only counted in "a N další", or
    dialogs that would be there: not told yet (_template writes those at once on a line of their own). `said` = the shown ones, without the questions named but not quoted."""
    n = len(entries)
    if n == 1:
        return _cap(entries[0]["text"] + "."), entries, []
    if all(is_question(e) for e in entries):
        k = next((k for k in range(n, 1, -1) if len(questions_text(entries, k)) <= TEXT_MAX), 1)
        return (_cap(questions_text(entries, k)),
                entries[:1] + [e for e in entries[1:k] if not question_text(e.get("data"))], entries[k:])
    entries = sorted(entries, key=lambda e: not always_told(e))
    dialogs = sum(always_told(e) for e in entries)

    def line(k, size):
        s = [block_sentence(e["name"], "question", e.get("data"), size) if is_question(e) else e["text"]
             for e in entries[:k]]
        whole = k >= dialogs  # "a N další" never stands for a dialog
        m = n if whole else k
        head = f"{m} {J.plural(m, 'věc', 'věci', 'věcí')}: " if m > 1 else ""
        return head + "; ".join(s + ([_more(n - k)] if whole and k < n else [])) + "."
    k, size = next(((k, size) for k, size in [(n, x) for x in QUESTION_SIZES] + [(k, 0) for k in range(n - 1, 1, -1)]
                    if len(line(k, size)) <= TEXT_MAX), (1, 0))
    return (_cap(line(k, size)),
            [e for e in entries[:k] if size or not is_question(e) or not question_text(e.get("data"))], entries[k:])


def _cap(t):
    return t if len(t) <= TEXT_MAX else t[:TEXT_MAX - 1].rstrip() + "…"


# ---------------------------------------------------------------------------------------------------------- daemon

class AlertWorker:
    """jarvis-d's half. `state` is JSON-able and lives in d-state.json (a file the live-file canary already
    tolerates), so no new file is rewritten every few seconds. `presence()` -> ms of the latest tmux client input or
    None; `mail` is a jarvismail.Mail (its checks and its tmux seam are reused for the wake).

    F5c (active Jarvis): what used to go straight to the alerts file as a template now first WAKES Jarvis when it may
    (`wake_route` is None and the mode lets it, `wake_allowed`): the batch becomes `<state>/wakes/<w-id>.json`, one
    fixed line `[jarvis wake w-…] N událostí · cr-digest wake w-…` goes into his pane through the mail's checks, and
    his answer to that turn becomes ONE `jsay|jblock|jask` line in his own words. The templates of the batch are the
    fallback: no paste within 3 min, no answer within 3 min of the paste, an unreadable answer; and after `[ticho]` the
    permissions and questions (and every step he took by himself) are told anyway."""

    fresh_open = staticmethod(lambda: False)  # jarvisfresh.FreshWorker.open, set by jarvis-d

    def __init__(self, env, state=None, mail=None, log=None, presence=None, persist=None):
        import jarvismail as M
        self.env = env
        self.M = M
        self.mail = mail or M.Mail(env)
        self.log = log or (lambda msg: None)
        self.file = AlertFile(env)
        self.rules = Rules(env)
        self.reminders = Reminders(env)
        st = state if isinstance(state, dict) else {}

        def d(k):
            return st.get(k) if isinstance(st.get(k), dict) else {}
        wb = st.get("wb")
        self.s = {
            "cur": st.get("cur") if isinstance(st.get("cur"), dict) else None,
            "blocks": d("blocks"),
            "recent": d("recent"),
            "items": [i for i in st.get("items") or [] if isinstance(i, dict) and i.get("src")],
            "lastEmit": _i(st.get("lastEmit")) or 0,
            "inc": [x for x in st.get("inc") or [] if isinstance(x, list) and len(x) == 2],
            "lastIncident": _i(st.get("lastIncident")) or 0,
            "wakes": [x for x in st.get("wakes") or [] if isinstance(x, int)],
            "day": d("day"),
            # F5c
            "wb": wb if isinstance(wb, dict) and self.M.WAKE_RE.fullmatch(str(wb.get("id"))) else None,
            "roundAt": _i(st.get("roundAt")),
            "stuck": d("stuck"),
            "stuckTold": d("stuckTold"),
            "lastWork": d("lastWork"),
            "crashed": d("crashed"),
            "usageLvl": d("usageLvl"),
            "saver": _i(st.get("saver")),
            "autoAt": _i(st.get("autoAt")),
            "answered": d("answered"),
            "usageDay": d("usageDay"),
            # F5g V1: {session: {at, since, seen: [hashes], over}} = the last question told; `over` = answered since
            "qtold": d("qtold"),
            "fast": {k: [x for x in v if type(x) is int] for k, v in d("fast").items() if isinstance(v, list)},
            # F9 S1: entries whose proposal had to give way to another one; they come back once that is decided
            "later": [e for e in st.get("later") or [] if isinstance(e, dict) and e.get("src")],
        }
        self.presence_fn = presence or self._tmux_presence
        # rev-f3 LOW5: jarvis-d's d-state writer. Called BEFORE an alert line or a wake paste goes out, with the
        # state that already counts it as done: a crash in between loses at most that one line, never repeats it.
        self.persist = persist or (lambda: None)
        self.present_at, self.presence_checked = None, 0
        self.keys_at, self.keys_checked = {}, 0
        self.idea_checked = 0
        self.hb_at = 0
        self.summary = {}
        self.usage, self.usage_at = {}, 0
        # rollout (lead 2026-11-10): the first run of F5c has no `stuck` in its state yet. Sessions busy past the
        # threshold at that moment are the baseline, not news: they are told only after a new sign of life and
        # another 30 min without one. A state from an F5c run (even an empty dict) has no baseline to take.
        self.stuck_baseline = not isinstance(st.get("stuck"), dict)

    @property
    def state(self):
        return self.s

    # ------------------------------------------------------------------ helpers

    def _tmux_presence(self):
        rc, out = self.M.run_tmux(self.env.tmux_bin, ["list-clients", "-F", "#{client_activity}"])
        if rc != 0:
            return None
        acts = [int(x) * 1000 for x in out.split() if x.isdigit()]
        return max(acts) if acts else None

    def present(self, now):
        if now - self.presence_checked >= PRESENCE_EVERY_MS:
            self.presence_checked = now
            try:
                self.present_at = self.presence_fn()
            except Exception:  # noqa: BLE001
                self.present_at = None
        return self.present_at is not None and now - self.present_at < PRESENT_MS

    def _session_keys(self):
        """{session: ms of the last key in one of its windows}, the input that comes with an attach left out."""
        rc, out = self.mail.tmux(["list-clients", "-F", "#{client_activity} #{client_created} #{client_session}"])
        keys = {}
        for ln in out.splitlines() if rc == 0 else ():
            f = ln.split(" ", 2)
            if len(f) == 3 and f[0].isdigit() and f[1].isdigit() and (int(f[0]) - int(f[1])) * 1000 >= ATTACH_MS:
                keys[f[2]] = max(keys.get(f[2], 0), int(f[0]) * 1000)
        return keys

    def is_open(self, name, sessions, now):
        """F11: is Lukáš in this session himself? Unknown = no, so its question is told."""
        if now - self.keys_checked >= PRESENCE_EVERY_MS:
            self.keys_checked = now
            self.keys_at = self._safe("keys", self._session_keys) or {}
        return now - max(self.keys_at.get(name, 0), _i(((sessions or {}).get(name) or {}).get("lastHumanMs"))) < OPEN_MS

    def _count(self, now, key):
        day = time.strftime("%Y-%m-%d", time.localtime(now / 1000))
        if self.s["day"].get("d") != day:
            self.s["day"] = {"d": day}
        self.s["day"][key] = _i(self.s["day"].get(key)) + 1

    def _today(self, now, key):
        day = time.strftime("%Y-%m-%d", time.localtime(now / 1000))
        return _i(self.s["day"].get(key)) if self.s["day"].get("d") == day else 0

    def task_sessions(self, tasks, mails):
        """Sessions that work on a task given through Jarvis (a shorter grace for its limit or stuck mail)."""
        names = {t["to"] for t in tasks.values() if t["state"] == "open" and t.get("to")}
        for m in mails:
            t = tasks.get(m.get("task") or "")
            if t and t["state"] == "open" and m["state"] in ("queued", "delivering", "delivered", "replied",
                                                              "uncertain"):
                names.add(m["to"])
        return names

    # ------------------------------------------------------------------ the tick

    def tick(self, new_events, sessions, fold, now, self_name=None, time_left=lambda: 60.0):
        """One pass: heartbeat, sources, emit, wake. Returns True when the state changed (d-state.json to write)."""
        before = json.dumps(self.s, sort_keys=True)
        if now - self.hb_at >= HB_EVERY_MS:
            self.hb_at = now
            self._safe("hb", self.file.write, f"{PREFIX} hb {now}\n")
        import cr_task
        tasks = self._safe("tasks", lambda: cr_task.fold(cr_task.read_events(self.env))) or {}
        mails = self._safe("mails", self.mail.all) or []
        mode, until = read_mode(self.env, now)
        sessions = sessions or {}
        if now - self.usage_at >= USAGE_EVERY_MS:
            self.usage, self.usage_at = self._safe("usage", J.read_usage, self.env, now) or {}, now
        self._safe("incident", self._incidents, new_events or (), now, self_name)
        self._safe("work", self._note_work, new_events or (), now)
        self._safe("blocks", self._blocks, sessions, now, tasks, mails)
        self._safe("sources", self._sources, now, tasks, mails, sessions)
        self._safe("sources-f5c", self._sources_f5c, now, tasks, mails, sessions)
        saver = self._safe("saver", self._saver, now, sessions, self_name)
        route = self.wake_route(now, self_name, bool(saver))
        self._safe("emit", self._emit, now, mode, sessions, tasks, mails, route is None)
        self._safe("round", self._round, now, mode, sessions, route is None, tasks, mails)
        self._safe("idea", self._idea, now, mode, sessions, self_name, route is None)
        self._safe("wake", self._wake, now, mode, fold, self_name, time_left, sessions, new_events or (), route)
        self._safe("auto", self._auto_orphans, now)
        self.summary = {"mode": mode, "until": until, "pending": len(self.s["items"]) + sum(
            1 for b in self.s["blocks"].values() if not b.get("told")), "lastEmit": self.s["lastEmit"] or None,
            "today": {k: v for k, v in self.s["day"].items() if k != "d"}, "wakePending": 1 if self.s["wb"] else 0,
            "present": self.present_at is not None and now - self.present_at < PRESENT_MS,
            "wake": route or "on", "saver": self.s["saver"] or None}
        return json.dumps(self.s, sort_keys=True) != before

    def _safe(self, what, fn, *a):
        try:
            return fn(*a)
        except Exception as e:  # noqa: BLE001  one bad source must not silence the others
            self.log(f"alerts {what}: {type(e).__name__}: {e}"[:300])
            return None

    # ------------------------------------------------------------------ incidents

    def _incidents(self, events, now, self_name):
        inc = [x for x in self.s["inc"] if now - x[0] < INCIDENT_WINDOW_MS]
        for e in events:
            # only fresh ones: the first read of the events file brings up to 2 MB of history
            if e.ev in ("start", "end") and e.name != self_name and now - e.ms < INCIDENT_WINDOW_MS:
                inc.append([e.ms, 1 if e.ev == "start" else 0])
        self.s["inc"] = inc[-500:]
        if len(inc) > INCIDENT_N and now - self.s["lastIncident"] >= INCIDENT_COOLDOWN_MS:
            starts = sum(x[1] for x in inc)
            ends = len(inc) - starts
            parts = []
            if starts:
                parts.append(f"{starts} {J.plural(starts, 'start', 'starty', 'startů')}")
            if ends:
                parts.append(f"{ends} {J.plural(ends, 'konec', 'konce', 'konců')}")
            self.s["lastIncident"] = now
            self.s["items"].append({"src": "incident", "kind": "incident", "at": now, "name": None,
                                    "text": "Hromadná událost: za minutu " + " a ".join(parts) + " sessions."})

    def _put_rest(self, args):
        """F9 C: the sessions on another account's dialog that did not fit into a decided proposal (`args.rest`) are told
        again, so a wake offers them next."""
        for n in args.get("rest") or () if args.get("owner") else ():
            b = (self.s["blocks"].get(n) or {}) if isinstance(n, str) else {}
            if b.get("sig") == OWNER_SIG:
                b["told"] = False
                self.s["recent"].pop(n, None)
                self.s["answered"].pop(f"{b['kind']}|{n}", None)

    # ------------------------------------------------------------------ blocks

    def _note_work(self, events, now):
        """The newest stop / work / askdone / start / end of each session: it ends a dialog episode (a later one is
        another; a restarted claude's dialog is never the one told before the restart)."""
        lw = self.s["lastWork"]
        for e in events:
            if e.ev in ("stop", "work", "askdone", "start", "end") and e.ms > _i(lw.get(e.name)):
                lw[e.name] = e.ms
        self.s["lastWork"] = {k: v for k, v in lw.items() if now - _i(v) < 86400 * 1000}

    def same_dialog(self, name, kind, since, prev_kind, prev_since, s=None):
        """The dialog block `kind`/`since` seen now is the dialog `prev_kind`/`prev_since` seen before (one item):
        - a waiting after a perm / ask: within EPISODE_MS and no stop / work / askdone of the session in between
          (the registry's name for the dialog the hook named; its stateSince may be a moment before the hook's ms);
        - a perm / ask after a waiting: only while the registry has not moved since that waiting (still waiting,
          the same stateSince), so it is provably the dialog that waiting was; anything else is told.
        Never two perm / ask: each new one is a new dialog."""
        if not prev_since:
            return False
        if kind == "waiting" and prev_kind in ("perm", "ask"):
            lo, hi = min(since, prev_since), max(since, prev_since)
            w = _i(self.s["lastWork"].get(name))
            return hi - lo <= EPISODE_MS and not (lo < w <= hi)
        if kind in ("perm", "ask") and prev_kind == "waiting" and isinstance(s, dict):
            return (s.get("state") == "waiting" and _i(s.get("stateSince")) == prev_since
                    and prev_since <= since <= prev_since + EPISODE_MS)
        return False

    def _blocks(self, sessions, now, tasks, mails):
        task_names = None
        seen = set()
        self._qtold_over(sessions, now, mails)
        for name, s in sessions.items():
            if not isinstance(s, dict) or s.get("self"):
                continue
            a = s.get("attention") or {}
            kind = a.get("kind")
            if kind not in BLOCK_CZ:
                continue
            seen.add(name)
            since = _i(a.get("since")) or now
            question = kind == "question"
            # F5g V1: the hash names the question also when its text is hidden or lost
            sig = f"{kind}|{(s.get('questionHash') if question else None) or a.get('text') or ''}"
            # rev-f5c N1 / rev-dbg2: a limit right after Jarvis's own "pokračuj" is a relapse Lukáš must hear, even
            # when the episode kept its first hit (the "pokračuj" came in through the queue): judged on the LAST hit
            last = max(since, _i((s.get("limit") or {}).get("lastHitMs"))) if kind == "limit" else since
            relapse = (self.mail.resume_relapse(name, last) if kind == "limit" else None) or None
            b = self.s["blocks"].get(name)
            if sig == OWNER_SIG and b and b.get("kind") == kind and b.get("since") == since and b.get("sig") != sig \
                    and not b.get("owner"):
                # F9 C1: the dialog told as an unknown one is now known, and Jarvis can offer to answer it: told once more
                b.update(sig=sig, told=False, owner=True)
                self.s["recent"].pop(name, None)
                self.s["answered"].pop(f"{kind}|{name}", None)
                continue
            # one relapse (= one delivered resume) is told ONCE (rev-dbg3): a teammate's message hitting the limit
            # again moves `last`, but the relapse it belongs to has its id stored with the block already
            if b and b.get("kind") == kind and b.get("since") == since and not (
                    relapse and b.get("relapse") != relapse):
                continue
            if (b and kind == "limit" and b.get("kind") == "limit" and b.get("sig") == sig
                    and since > _i(b.get("since")) and not (relapse and b.get("relapse") != relapse)):
                # r1125 P2, the cause of the night 22./23. 11.: a session on its weekly limit whose cron prompts hit
                # it again every 10 min. Its episode's first hit drops out of the transcript tail (256 KB, ~2.5 h
                # there), so the limit's `since` slid forward on every hit and each slide was a new block, told
                # again once REPEAT_MS was over. The same block still standing on the same limit text is one
                # episode; only a relapse after Jarvis's resume (above) is news.
                b["last"] = last
                continue
            new_dialog = kind in ("perm", "ask")  # another event ms = another dialog (rev jarvis-blocks)
            if b and b.get("kind") == kind and b.get("sig") == sig and not b.get("told") and not new_dialog:
                continue  # the same thing, re-stamped (the registry moved, still blocked): one item
            if b and b.get("kind") != kind and self.same_dialog(name, kind, since, b.get("kind"), _i(b.get("since")),
                                                                s):
                # the same dialog seen through another signal: one episode, told or not as it was
                b.update(kind=kind, sig=sig, since=since, last=last)
                continue
            # F5g V1: one question = (session, since), whatever its text; when it is told again is decided when it is
            # due (_question_due), never by `recent`, which would drop it
            r = {} if question else self.s["recent"].get(name) or {}
            told = question and _i((self.s["qtold"].get(name) or {}).get("since")) == since
            if r.get("kind") and r.get("kind") != kind and self.same_dialog(name, kind, since, r.get("kind"),
                                                                            _i(r.get("since")), s):
                told = True  # told a moment ago as another kind of the same dialog
            if r.get("sig") == sig and now - _i(r.get("at")) < REPEAT_MS and (not relapse
                                                                               or r.get("relapse") == relapse) and (
                    not new_dialog or _i(r.get("since")) == since):
                told = True  # blocked again on the same thing right after it was told: the same item
            if now - last > BLOCK_STALE_MS and sig != OWNER_SIG:  # that one waits for ever
                told = True  # old news when first seen (a daemon that was down for hours)
            if task_names is None:
                task_names = self.task_sessions(tasks, mails)
            self.s["blocks"][name] = {"kind": kind, "since": since, "sig": sig, "told": told,
                                      "task": name in task_names, "last": last, "relapse": relapse, "owner": sig == OWNER_SIG}
        for m in mails or ():
            name = m.get("to") or ""
            first = _i(m.get("firstBlockedAt"))
            if m.get("state") != "queued" or not first or name in seen or now - first < MAIL_STUCK_MS:
                continue
            seen.add(name)
            b = self.s["blocks"].get(name)
            if b and b.get("kind") == "mail" and b.get("since") == first:
                continue
            self.s["blocks"][name] = {"kind": "mail", "since": first, "sig": f"mail|{m.get('id')}", "told": False,
                                      "task": True}
        for name in [n for n in self.s["blocks"] if n not in seen]:
            del self.s["blocks"][name]  # unblocked before or after its alert: nothing more to say (expiry)
        self.s["recent"] = {k: v for k, v in self.s["recent"].items() if now - _i(v.get("at")) < REPEAT_MS}

    def block_data(self, name, kind, sessions):
        """The block's text as DATA for the wake (escaped): an AskUserQuestion's question read from its dialog
        (jarvisapprove, falling back to the hook's text), the question of an answer (r1125 P4: its last paragraph
        with a "?", ≤ 300), the perm / waiting text (≤ 120)."""
        text = ((sessions.get(name) or {}).get("attention") or {}).get("text")
        if kind == "ask":
            try:
                import jarvisapprove as JAP
                text = JAP.ask_question(self.mail, name) or text
            except Exception:  # noqa: BLE001
                pass
        return J.safe_text(text, J.QUESTION_MAX if kind in ("ask", "question") else 120)

    def _qtold_over(self, sessions, now, mails):
        """F5g V1: an episode of a session's questions ends with a message of Lukáš's there, or with any mail Jarvis
        delivered there (U3). Other machines' prompts (a background task, a teammate) end none."""
        for name, q in self.s["qtold"].items():
            answered = [_i(m.get("deliveredAt")) for m in mails or () if m.get("to") == name]
            if max([_i((sessions.get(name) or {}).get("lastHumanMs")), *answered]) > _i(q.get("since")):
                q["over"] = True
        self.s["qtold"] = {k: q for k, q in self.s["qtold"].items() if now - _i(q.get("at")) < QTOLD_KEEP_MS}

    def _question_due(self, name, b, now):
        """F5g V1: may this question be told now? Its words were told in this episode already = never; under
        QUESTION_GAP_MS after the session's last one = later, while it still stands; F11: not once he answered that one."""
        q = self.s["qtold"].get(name)
        if not q:
            return True
        if not q.get("over") and b["sig"] in (q.get("seen") or ()):
            b["told"] = True
            return False
        return bool(q.get("over")) or now - _i(q.get("at")) >= QUESTION_GAP_MS

    def _note_questions(self, entries, now):
        """Lukáš is just being told (or Jarvis kept silent about) these questions. Before the persist."""
        for e in entries:
            if e.get("src") != "block" or e.get("sub") != "question":
                continue
            q = self.s["qtold"].get(e["name"]) or {}
            seen = [] if q.get("over") else list(q.get("seen") or ())
            self.s["qtold"][e["name"]] = {"at": now, "since": _i(e.get("since")), "seen": (seen + [e.get("sig")])[-20:]}

    def _still_current(self, e):
        """F5g V1: 12 of 43 questions were told after Lukáš had answered them. A question, a limit or a stuck mail counts
        only while it stands as it did when its batch was made; dialogs are always told."""
        if e.get("src") != "block" or e.get("sub") not in ("question", "limit", "mail"):
            return True
        b = self.s["blocks"].get(e.get("name") or "") or {}
        return b.get("kind") == e["sub"] and _i(b.get("since")) == _i(e.get("since"))

    def grace(self, b, now, is_open=False):
        if b.get("kind") == "question":
            return (GRACE_TASK_MS if b.get("task") else QUESTION_OPEN_GRACE_MS) if is_open else QUESTION_GRACE_MS
        if b.get("kind") in DIALOG_KINDS:
            return GRACE_DIALOG_MS
        if self.present(now):
            return GRACE_PRESENT_MS
        return GRACE_TASK_MS if b.get("task") else GRACE_OTHER_MS

    # ------------------------------------------------------------------ task results, watches, reminders

    def _sources(self, now, tasks, mails, sessions):
        cur = self.s["cur"]
        if cur is None:
            # first run: nothing from before the alerts existed is news
            self.s["cur"] = {"mail": now, "watch": now, "task": now, "ops": now}
            cur = self.s["cur"]
        by_id = {m["id"]: m for m in mails}
        # mail: replies and final failures of a task's mail
        mx = _i(cur.get("mail"))
        for e in self.mail.ledger(_i(cur.get("mail"))):
            mx = max(mx, e["at"])
            ev = e.get("ev")
            if ev == "unread":  # F5g R5: his "ano" to a message was not taken; once per message, as an approval's
                self._add(now, src="approve", sub="unread", name=e.get("to"), at=e["at"], text=unread_text(e))
            rec = by_id.get(e.get("id") or "") or {}
            if rec.get("answer") and (not rec.get("pasteAt") or rec.get("inBox")) and ev in ("question-gone", "expired"):
                # F5g V2: Lukáš said yes, so he thinks his answer went out
                short = J.short_name(rec.get("to") or "?")
                box = " Můj řádek zůstal v jejím poli, smažte ho, prosím." if rec.get("inBox") else ""
                self._add(now, src="approve", sub="answer", name=rec.get("to"), at=e["at"],
                          text=f"Otázka od {short} mezitím přestala platit, vaši odpověď jsem neposlal.{box}"
                          if ev == "question-gone" else
                          f"Vaši odpověď pro {short} se do půl hodiny nepodařilo doručit, neposlal jsem ji.{box}")
            if rec.get("sensitive") and (ev == "sensitive-gone" or ev == "expired" and not rec.get("deliveredAt")):
                # F10 C: he said yes, so he thinks it went out
                self._add(now, src="approve", sub="push", name=rec.get("to"), at=e["at"],
                          text=f"Zprávu pro {J.short_name(rec.get('to') or '?')} jsem neposlal: "
                               f"{rec.get('reason') if ev == 'sensitive-gone' else 'do dne se nepodařilo ji doručit'}."
                               + (" Můj řádek zůstal v jejím poli, smažte ho, prosím." if rec.get("inBox") else ""))
            if rec.get("auto") in ("push", "restart", "goal") and rec.get("inBox") and \
                    ev in ("push-gone", "restart-gone", "goal-gone", "expired"):
                self._add(now, src="approve", sub="push", name=rec.get("to"), at=e["at"],
                          text=f"{'Zprávu o cíli pro' if rec['auto'] == 'goal' else 'Popohnání'} "
                               f"{J.short_name(rec.get('to') or '?')} jsem zastavil, ale můj řádek zůstal v jejím "
                               f"poli. Smažte ho, prosím.")
            if ev not in ("reply", "give-up", "expired"):
                continue
            t = tasks.get(rec.get("task") or "")
            if not t:
                continue
            self._add(now, src="task", sub="reply" if ev == "reply" else "mail-fail", task=t["id"],
                      name=rec.get("to"), at=e["at"], mail=rec.get("id"))
        cur["mail"] = mx
        # watches: fired, and the evidence of a task
        import jarviswatch as JW
        W = JW.Watches(self.env)
        evs = W.events()
        ws = None
        wx = _i(cur.get("watch"))
        for e in evs:
            if e["at"] <= _i(cur.get("watch")):
                continue
            wx = max(wx, e["at"])
            if e.get("ev") == "proof":
                t = tasks.get(e.get("task") or "")
                if t:
                    self._add(now, src="task", sub="proof", task=t["id"], name=t.get("to"), at=e["at"])
            elif e.get("ev") == "fired":
                ws = ws if ws is not None else W.fold(evs)
                w = ws.get(e.get("id"))
                if w:
                    w = dict(w, result=e.get("result"), detail=e.get("detail"))
                    self._add(now, src="watch", sub=w["kind"], name=w.get("target"), at=e["at"],
                              text="Splněno: " + JW.fired_text(w))
        cur["watch"] = wx
        # tasks closed by Jarvis (Lukáš's own close is not news to him)
        import cr_task
        tx = _i(cur.get("task"))
        for e in cr_task.read_events(self.env):
            at = _i(e.get("at"))
            if at <= _i(cur.get("task")):
                continue
            tx = max(tx, at)
            if e.get("ev") in ("done", "fail") and e.get("by") == "jarvis":
                t = tasks.get(e["id"]) or {}
                self._add(now, src="task", sub=e["ev"], task=e["id"], name=t.get("to"), at=at)
        cur["task"] = tx
        # F4: sessions Jarvis closed. One line each, with the tmux name in the last field: the app offers "Vrátit"
        # when closed.jsonl has that name's newest record by "jarvis" younger than 24 h (the contract: no new field)
        if cur.get("ops") is None:
            cur["ops"] = now
        ox = _i(cur.get("ops"))
        try:
            import jarvisops as JO
            ops = JO.Ops(self.env, mail=self.mail)
            evs = ops.ledger(_i(cur.get("ops")))
        except Exception:  # noqa: BLE001
            evs = []
        for e in evs:
            ox = max(ox, e["at"])
            # only when the offered ones are off the list: after a "no" the next proposal would name the same ones again
            if e.get("kind") == "approve" and (e.get("ev") == "done" or e.get("ev") == "expired" and e.get("reason") == "gone"):
                self._put_rest((ops.get(e.get("id")) or {}).get("args") or {})
            if e.get("ev") == "closed" and e.get("by") == "jarvis" and isinstance(e.get("name"), str):
                self._add(now, src="closed", sub="closed", name=e["name"], at=e["at"],
                          text=f"Zavřel jsem {J.short_name(e['name'])}.")
            elif e.get("ev") == "unread":
                # kolo 5: Lukáš's "ano" (the jask Ano too) was not taken: never silently; once per proposal (the ops
                # ledger writes `unread` only the first time)
                self._add(now, src="approve", sub="unread", name=e.get("target"), at=e["at"], text=unread_text(e))
            elif e.get("ev") == "failed" and e.get("kind") in ("goal", "later"):  # the approval itself jarvis-d tells (GoalWorker)
                self._add(now, src="approve", sub="failed", name=None, at=e["at"],
                          text=clean(e.get("message"), 300) or "Nepovedlo se to, nic se nezměnilo.")
            elif e.get("ev") in ("done", "failed") and e.get("kind") == "approve" and isinstance(e.get("target"), str):
                # F5e: the outcome of an approval Lukáš gave through Jarvis, in the code's words ("Schváleno: …" or
                # "Dialog se mezitím změnil, nic jsem neschválil.")
                self._add(now, src="approve", sub=e["ev"], name=e["target"], at=e["at"],
                          text=clean(e.get("message"), 300) or "Hotovo.")
        cur["ops"] = ox
        # F6b: what the lead of an APPROVED goal left to Lukáš; a draft's need, or one it can take back, disturbs nobody
        import jarvisgoal as G
        since = _i(cur.setdefault("goal", now))
        for g in (G.Goals(self.env).all().values() if G.Goals(self.env).exists() else ()):
            for n in G.open_needs(g):
                if n["at"] > since:
                    cur["goal"] = max(_i(cur["goal"]), n["at"])
                    if G.approved(g, now) and not n["reversible"]:
                        self._add(now, src="goal", sub="need", name=g["lead"], at=n["at"], since=n["at"],
                                  text=f"{J.short_name(g['lead'])} potřebuje rozhodnout: «{question_text(n['text'])}»")
        # reminders that are due: fired under the store's lock, so one is never told twice
        for r in self.reminders.fold().values():
            if r["state"] != "open" or r["due"] > now:
                continue

            def guard(rs, rid=r["id"]):
                return None if (rs.get(rid) or {}).get("state") == "open" else "closed"
            if self.reminders.append({"v": 1, "at": now, "ev": "fired", "id": r["id"]}, guard) is None:
                mine = r.get("by") == "lukas"
                text = clean(r.get("text"), REMIND_LUKAS_TEXT_MAX if mine else REMIND_TEXT_MAX)
                own = own_words(r.get("text"), REMIND_LUKAS_TEXT_MAX) if mine else text
                # what the filter for Jarvis would hide or shorten goes to Lukáš straight, in his own words (`say`)
                self._add(now, src="reminder", sub="reminder", rid=r["id"], at=r["due"], text="Připomínka: " + (text or "bez textu"),
                          **({"say": "Připomínka: " + own} if own and own != text else {}))

    # ------------------------------------------------------------------ F5c sources: stuck, crashed, usage

    def _sources_f5c(self, now, tasks, mails, sessions):
        task_names = None
        stuck = {}
        for name, s in sessions.items():
            if not isinstance(s, dict) or s.get("self"):
                continue
            st = s.get("state")
            short = J.short_name(name)
            # bgq: a session whose turn ended with a question (its agents still run) waits for Lukáš, it is not stuck
            open_dialog = (s.get("attention") or {}).get("kind") in DIALOG_KINDS + ("question",) or (
                self.s["blocks"].get(name) or {}).get("kind") in DIALOG_KINDS
            if st == "busy" and not open_dialog:
                # (a session that waits on its dialog is told as a block, never as stuck as well)
                # busy without any sign of life: no hook event, no registry change, no write to its transcript or to
                # any transcript of its subagents / workflow agents for 30 min (the agents' files are read only for
                # a session whose own signals are already that old)
                since = max(_i((s.get("lastEvent") or {}).get("ms")), _i(s.get("stateSince")), _tr_ms(s.get("trKey")))
                if since and now - since >= STUCK_MS:
                    since = max(since, J.transcript_activity_ms(s.get("transcript")))
                if since and now - since >= STUCK_MS:
                    stuck[name] = since
                    # rev-stuck MED: the TOLD episodes are kept apart ({since, at}); an episode found during the 3-h
                    # cooldown is not dropped, it is told once the cooldown is over if it still lasts
                    told = self.s["stuckTold"].get(name)
                    told = told if isinstance(told, dict) else {"at": _i(told)}
                    if self.stuck_baseline:
                        self.s["stuckTold"][name] = {"since": since, "at": 0}  # the rollout's baseline: not news
                    elif _i(told.get("since")) != since and now - _i(told.get("at")) >= STUCK_COOLDOWN_MS:
                        self.s["stuckTold"][name] = {"since": since, "at": now}
                        # `at` = when it was found (the expiry counts from there; `since` may be hours old)
                        self._add(now, src="stuck", sub="stuck", name=name, at=now, since=since,
                                  text=f"{short} pracuje {J.minutes_cz(now - since)} bez známky života")
            elif st in ("gone", "dead"):
                ch = _i(s.get("changedAt"))
                if not ch or now - ch > CRASH_FRESH_MS or _i(self.s["crashed"].get(name)) == ch:
                    continue
                if task_names is None:
                    task_names = self.task_sessions(tasks, mails)
                work = s.get("prevState") in ("busy", "bg", "waiting")
                if not (work or name in task_names):
                    continue
                self.s["crashed"][name] = ch
                if self._closed_on_purpose(name, ch):
                    continue  # Lukáš, Jarvis or the app closed it: no crash
                self._add(now, src="crashed", sub=st, name=name, at=ch,
                          text=f"{short} {'zmizela' if st == 'gone' else 'už nemá běžící claude'}"
                          + (" uprostřed práce" if work else " a měla rozdělaný úkol od Jarvise"))
        self.s["stuck"] = stuck
        self.s["stuckTold"] = {k: v for k, v in self.s["stuckTold"].items() if k in stuck or (
            isinstance(v, dict) and now - _i(v.get("at")) < STUCK_COOLDOWN_MS)}
        self.stuck_baseline = False
        self.s["crashed"] = {k: v for k, v in self.s["crashed"].items() if now - _i(v) < 2 * 3600 * 1000}
        fresh = {a: u for a, u in (self.usage or {}).items()
                 if isinstance(u, dict) and (u.get("ageS") or 0) <= USAGE_FRESH_S}
        me = next((s for s in sessions.values() if isinstance(s, dict) and s.get("self")), None) or {}
        import jarvisacct as JC
        own = JC.slot_of(me, self.env)  # as the saver reads it
        day = time.strftime("%Y-%m-%d", time.localtime(now / 1000))
        self.s["usageDay"] = {k: v for k, v in self.s["usageDay"].items() if v == day}
        for acct, u in sorted(fresh.items()):
            for win, cz, levels in (("fiveHour", "za pět hodin", USAGE_LEVELS),
                                    ("sevenDay", "za týden", USAGE_LEVELS_7D)):
                v = u.get(win)
                if not isinstance(v, (int, float)):
                    continue
                lvl = max([x for x in levels if v >= x], default=0)
                k = f"{acct}|{win}"
                old = self.s["usageLvl"].get(k)
                if old is None or lvl <= _i(old):  # the first sight is a baseline, not news
                    self.s["usageLvl"][k] = lvl
                    continue
                if not usage_worth(acct, u, fresh, own):
                    continue  # kolo 2: the level stays, so the crossing is told once another account runs out too
                self.s["usageLvl"][k] = lvl
                # kolo 2: the week at 95 % has a day slot of its own; an 80/90 told earlier today never hides it
                dk = f"{acct}|95" if win == "sevenDay" and lvl >= USAGE_ALWAYS_7D else acct
                if self.s["usageDay"].get(dk) == day:
                    continue
                self.s["usageDay"][dk] = day
                self._add(now, src="usage", sub=win, name=None, at=now, acct=acct,
                          text=f"Účet {J.account_short(u.get('account'))} je na {v:.0f} % {cz}")

    def _closed_on_purpose(self, name, ch):
        for c in J.read_closed(self.env, 100):
            if c.get("name") == name and ch - CRASH_CLOSED_MS <= _i(c.get("atMs")) <= ch + 60000:
                return True
        return False

    def _saver(self, now, sessions, self_name):
        """Jarvis's own account at ≥ 95 % a week or ≥ 85 % in 5 h: no wakes (templates only) until it drops. The
        slot his PROCESS runs on (F5g): `account` falls back to the manifest, which on the default login named another
        account."""
        import jarvisacct as JC
        s = (sessions.get(self_name) if self_name else None) or {}
        u = (self.usage or {}).get(JC.slot_of(s, self.env)) or {}
        on = bool(u) and (u.get("ageS") or 0) <= 3 * 3600 and (
            (u.get("sevenDay") or 0) >= SAVER_7D or (u.get("fiveHour") or 0) >= SAVER_5H)
        if on and not self.s["saver"]:
            self.s["saver"] = now
            self.log("úsporný režim: Jarvisův účet je vyčerpaný, probouzení stojí, jdou šablony")
        elif not on:
            self.s["saver"] = 0
        return on

    def _add(self, now, **it):
        it.setdefault("name", None)
        # §3 point 1: a fired watch and a reminder are things Lukáš asked to hear (HNED), like a task's result; `info`
        # stays for news that is no reason to disturb him (the watch vibrates on block|done|incident)
        it["kind"] = TEMPLATE_KIND[it["src"]]
        keys = ("src", "sub", "task", "name", "at", "acct", "rid")  # `rid`: two reminders may be due at the same moment
        key = tuple(it.get(k) for k in keys)
        if any(tuple(i.get(k) for k in keys) == key for i in self.s["items"]):
            return
        self.s["items"].append(it)

    # ------------------------------------------------------------------ emit

    def _task_text(self, it, tasks, mails, sessions):
        """(sentence, hold): hold=True keeps the item back (the session still runs: `stop bg` is not done)."""
        import cr_task
        import jarviswatch as JW
        t = tasks.get(it.get("task") or "") or {}
        title = clean(t.get("title"), 60) or it.get("task") or "?"
        short = J.short_name(it["name"]) if it.get("name") else "session"
        sub = it.get("sub")
        if sub == "reply":
            label, detail = JW.task_status(t, mails, sessions, cr_task.repo_for(self.env)) if t else ("?", None)
            if label == "běží":
                return None, True
            if label == "čeká na tebe":
                return f"Úkol «{title}»: {short} odpověděla a čeká na tebe", False
            d = clean(detail, 120) if isinstance(detail, str) else ""
            return f"Úkol «{title}»: {short} odpověděla, {label}" + (f" ({d})" if d else ""), False
        if sub == "proof":
            return f"Úkol «{title}» má důkaz (commit, push, CI), stačí ho uzavřít", False
        if sub == "done":
            return f"Úkol «{title}» je hotový", False
        if sub == "fail":
            return f"Úkol «{title}» selhal", False
        return f"Úkol «{title}»: zprávu pro {short} se nepodařilo doručit", False

    def _emit(self, now, mode, sessions, tasks, mails, wake_on=False):
        rules = self.rules.all(now)
        self._prune_answered(now)
        if self.s["later"] and wake_on and not self._question_open():
            for e in self.s["later"]:
                self._requeue(e)
            self.s["later"] = []
        keep = []
        for it in self.s["items"]:
            if now - _i(it.get("at")) > EXPIRE_MS.get(it["src"], 3600 * 1000):
                continue  # stale: never told late
            if self.rules.silenced(it, now, sessions, rules):
                continue
            keep.append(it)
        self.s["items"] = keep
        # F4: each close on its own line at once (outside the 5-minute batch, which would replace the name with `-`
        # and so lose the app's "Vrátit"); a mode that holds `done` back holds these too (dnd). Never a wake: it is
        # Jarvis's own act, he knows it.
        closed = [it for it in self.s["items"] if (it["src"] == "closed" and allowed_by_mode(it, mode))
                  or it["src"] == "approve"]  # F5e: Lukáš just said yes; its outcome is told in every mode
        if closed:
            ids = {id(it) for it in closed}
            self.s["items"] = [i for i in self.s["items"] if id(i) not in ids]
            for _ in closed:
                self._count(now, "alerts")
            self._persist()
            for it in closed:
                self._write(now, "jsay" if it["src"] == "approve" else "done", it["text"], it["name"])
        # an incident never waits for the 5-minute batch (F3); the rest only when the batch is due
        wb = self.s["wb"]
        busy = wb is not None  # one wake at a time: what may wake waits for the next one
        # F5g R3: a batch put off by the question Lukáš is about to answer must not hold back what blocks him, neither
        # by being there nor by the gap it started without a line
        put_off = busy and wb["phase"] == "pending" and not (wb.get("urgent") or wb.get("blocking")) \
            and self._question_open()
        last = _i(wb.get("lastEmit")) if put_off and self.s["lastEmit"] == wb["at"] else self.s["lastEmit"]
        gap_ok = now - last >= BATCH_GAP_MS
        fast_ok = now - last >= FAST_GAP_MS
        self.s["fast"] = {k: v for k, v in ((k, [x for x in v if now - x < LOOP_MS]) for k, v in self.s["fast"].items()) if v}
        loops = {k for k, v in self.s["fast"].items() if len(v) >= LOOP_N}

        def way(e, ref):
            """Where a due entry goes: "quiet" | "wake" | "tpl", or None while it waits."""
            dialog = e["src"] == "block" and e.get("sub") in DIALOG_KINDS
            if wake_on and wake_allowed(e, mode) and self._answered(e, ref, now):
                return "quiet"  # r1125 P2: Jarvis answered exactly this already; neither a wake nor a line
            if dialog and e["name"] in loops:
                return "tpl" if wake_on and wake_allowed(e, mode) or allowed_by_mode(e, mode) else None
            if wake_on and wake_allowed(e, mode) and e["src"] != "auto" and not e.get("say"):  # his own step is no news to him
                if not busy:
                    return "wake"
                # an incident never waits behind a wake, a dialog not for long
                return "tpl" if e["src"] == "incident" or (put_off and blocking_item(e)) or (
                    dialog and now - _i(e.get("since")) >= DIALOG_WAIT_MS) else None
            return "tpl" if allowed_by_mode(e, mode) else None  # held back by the mode; told later while still current (F3)
        due, slow, hot = [], [], None
        if fast_ok:
            for name, b in sorted(self.s["blocks"].items(), key=lambda kv: kv[1]["since"]):
                if b.get("told") or now - b["since"] < self.grace(
                        b, now, b["kind"] == "question" and self.is_open(name, sessions, now)):
                    continue
                if b["kind"] == "question" and not self._question_due(name, b, now):
                    continue
                hot = self._hot_approvals(now) if hot is None else hot
                if self._asked_now(hot, name):
                    continue  # F5g R2: Lukáš is just being asked about this very dialog
                data = self.block_data(name, b["kind"], sessions)
                it = {"src": "block", "sub": b["kind"], "name": name, "kind": "block",
                      "text": block_sentence(name, b["kind"], data), "since": b["since"], "data": data}
                if b["kind"] == "question":
                    it.update(sig=b["sig"], q=J.question_id(sessions.get(name)))
                if self.rules.silenced(it, now, sessions, rules):
                    continue
                fast = b["kind"] in FAST_KINDS and name not in loops
                (due if fast or gap_ok else slow).append((it, ("block", name)))
        # what waits for its 5 minutes goes along with a dialog or a question: no interruption of its own, and a row of
        # those cannot put it off for ever
        if not gap_ok and any(way(e, ref) in ("wake", "tpl") for e, ref in due):
            gap_ok = True
            due += slow
        for it in self.s["items"]:
            if it["src"] in ("closed", "approve") or (not gap_ok and it["src"] != "incident"):
                continue
            if it["src"] == "task":
                text, hold = self._task_text(it, tasks, mails, sessions)
                if hold:
                    continue
            else:
                text = it.get("text") or ""
            e = {"src": it["src"], "sub": it.get("sub"), "name": it.get("name"), "kind": it["kind"], "text": text,
                 "orig": dict(it)}  # the item itself, so a fallback the mode holds back can put it back
            e.update({k: it[k] for k in ("task", "say") if it.get(k)})
            due.append((e, ("item", id(it))))
        to_wake, to_tpl, quiet = [], [], []
        for e, ref in due:
            to = {"quiet": quiet, "wake": to_wake, "tpl": to_tpl}.get(way(e, ref))
            if to is not None:
                to.append((e, ref))
        self._quiet(now, quiet)
        chosen = to_wake + to_tpl
        if not chosen:
            return
        for e, ref in chosen:
            if ref[0] == "block":
                b = self.s["blocks"][ref[1]]
                b["told"] = True
                self.s["recent"][ref[1]] = {"sig": b["sig"], "at": now, "relapse": b.get("relapse"),
                                            "kind": b.get("kind"), "since": b.get("since")}
                if b.get("kind") in DIALOG_KINDS and _i(b.get("since")) not in self.s["fast"].get(ref[1], ()):
                    self.s["fast"].setdefault(ref[1], []).append(_i(b.get("since")))  # one dialog told again is no loop
        done_ids = {ref[1] for e, ref in chosen if ref[0] == "item"}
        self.s["items"] = [i for i in self.s["items"] if id(i) not in done_ids]
        before = self.s["lastEmit"]
        if any(e["src"] != "incident" for e, _ in chosen):
            self.s["lastEmit"] = now
        if to_wake:
            self._new_batch(now, [e for e, _ in to_wake], urgent=any(e["src"] == "incident" for e, _ in to_wake),
                            last_emit=before)
        self._template(now, [e for e, _ in to_tpl])

    # ------------------------------------------------------------------ F5g R2: the dialog Lukáš is being asked about

    def _hot_approvals(self, now):
        """{session: its approval Lukáš is about to answer}. Unknown = none: the line goes out."""
        try:
            import jarvisops as JO
            return {n: r for r in JO.Ops(self.env, mail=self.mail).all() if r["state"] == "proposed"
                    and r["kind"] == "approve" and JO.standing_kind(r) and JO.is_hot(r, now) for n in r.get("targets") or ()}
        except Exception:  # noqa: BLE001
            return {}

    def _asked_now(self, hot, name):
        """Is the block `name` stands on the very dialog of its hot approval (the hook's event, the registry's `waiting`
        for it, or the folder trust)?"""
        r, b = hot.get(name), self.s["blocks"].get(name)
        if not r or not b:
            return False
        a = r.get("args") or {}
        if a.get("trust"):
            return b.get("sig") == "waiting|" + J.TRUST_CZ
        if a.get("owner"):
            return b.get("sig") == OWNER_SIG
        ev, ms = a.get("ev"), _i(a.get("ms"))
        return (b.get("kind"), _i(b.get("since"))) == (ev, ms) or self.same_dialog(
            name, b.get("kind"), _i(b.get("since")), ev, ms)

    # ------------------------------------------------------------------ r1125 P2: what Jarvis already answered

    def answered_match(self, name, kind, since, sig=None, relapse=None):
        """Did Jarvis answer (wake-said) this very state of `name`: the same kind and since, or for a limit / stuck
        mail the same sig? A limit that relapsed after his resume since then (another relapse id) is a change."""
        a = self.s["answered"].get(f"{kind}|{name}")
        if not isinstance(a, dict) or not name or (a.get("relapse") or None) != (relapse or None):
            return False
        if _i(a.get("since")) and _i(a.get("since")) == _i(since):
            return True
        return kind in SIG_SAME_KINDS and bool(sig) and not a.get("sigOff") and a.get("sig") == sig

    def _entry_key(self, e):
        """(kind, since, sig, relapse) of a wake entry Jarvis can answer for good: a block or a stuck session."""
        name = e.get("name")
        if not name:
            return None
        if e.get("src") == "block":
            b = self.s["blocks"].get(name) or {}
            same = b.get("kind") == e.get("sub")
            return e.get("sub"), _i(e.get("since")), b.get("sig") if same else None, b.get("relapse") if same else None
        if e.get("src") == "stuck":
            return "stuck", _i((e.get("orig") or {}).get("since") or e.get("since")), None, None
        return None

    def _answered(self, e, ref, now):
        k = self._entry_key(e)
        if not k or not self.answered_match(e["name"], *k):
            return False
        a = self.s["answered"][f"{k[0]}|{e['name']}"]
        a.update(at=now, since=k[1])  # still standing (its since may have slid): the memory follows it
        return True

    def _quiet(self, now, quiet):
        """Due items Jarvis already answered: told (no wake, no line), so they never come back as due."""
        if not quiet:
            return
        for e, ref in quiet:
            if ref[0] == "block":
                b = self.s["blocks"][ref[1]]
                b["told"] = True
                self.s["recent"][ref[1]] = {"sig": b["sig"], "at": now, "relapse": b.get("relapse"),
                                            "kind": b.get("kind"), "since": b.get("since")}
        done_ids = {ref[1] for e, ref in quiet if ref[0] == "item"}
        self.s["items"] = [i for i in self.s["items"] if id(i) not in done_ids]
        self.log("probuzení vynecháno, Jarvis už odpověděl: " + ", ".join(
            f"{e.get('sub') or e['src']} {J.short_name(e['name'])}" for e, _ in quiet)[:300])

    def _note_answered(self, now, wb):
        """wake-said: every block / stuck entry of the batch is answered in the state it had then."""
        for e in wb.get("entries") or ():
            k = self._entry_key(e)
            if k and k[1]:
                self.s["answered"][f"{k[0]}|{e['name']}"] = {"since": k[1], "sig": k[2], "relapse": k[3], "at": now}
        self._prune_answered(now)

    def _prune_answered(self, now):
        """An answered state is remembered while its block still stands as it was, and ANSWERED_KEEP_MS after. The
        sig match ends once the block was gone for ANSWERED_SIG_GAP_MS or more (kolo 2): only the same since then."""
        keep = {}
        for k, v in self.s["answered"].items():
            if not isinstance(v, dict):
                continue
            kind, _, name = k.partition("|")
            b = self.s["blocks"].get(name) or {}
            if b.get("kind") == kind:
                gone = _i(v.pop("goneAt", 0))
                if gone and now - gone >= ANSWERED_SIG_GAP_MS:
                    v["sigOff"] = True
                if _i(b.get("since")) == _i(v.get("since")):
                    v["at"] = now  # still standing
            elif not v.get("goneAt"):
                v["goneAt"] = now
            if now - _i(v.get("at")) < ANSWERED_KEEP_MS:
                keep[k] = v
        self.s["answered"] = keep

    def _template(self, now, entries):
        """Today's (F3) lines: every incident on its own, the rest in one batch line (U1: more when
        the dialogs do not fit). Persisted before the write. F5g R2: a block Lukáš is just being asked
        about goes back to wait, and is told when it still stands after that question."""
        hot = self._hot_approvals(now) if any(e["src"] == "block" for e in entries) else {}
        back = [e for e in entries if e["src"] == "block" and self._asked_now(hot, e["name"])]
        for e in back:
            b = self.s["blocks"][e["name"]]
            b["told"] = False
            self.s["recent"].pop(e["name"], None)
            self.s["answered"].pop(f"{b['kind']}|{e['name']}", None)
        entries = [e for e in entries if e not in back]
        if not entries:
            if back:
                self._persist()
            return
        entries = [dict(e, text=e["say"]) if e.get("say") else e for e in entries]
        incidents = [e for e in entries if e["src"] == "incident"]
        rest = [e for e in entries if e["src"] != "incident"]
        lines = []
        while rest:
            self._count(now, "alerts")
            text, said, left = batch_line(rest)
            self._note_questions(said, now)
            lines.append((max((e["kind"] for e in rest if e not in left), key=lambda k: SEVERITY.get(k, 0)), text,
                          rest[0].get("name") if len(rest) == 1 else None))
            rest = left
            if not any(always_told(e) for e in left):  # a dialog never waits for another line's turn
                for e in left:
                    self._put_off(e, now)
                break
        self._persist()
        for e in incidents:
            self._write(now, "incident", e["text"], None)
        for kind, text, name in lines:
            self._write(now, kind, text, name)

    def _put_off(self, e, now):
        """U1: an entry its line had no room for waits for the next one."""
        self._requeue(e if e.get("orig") or e["src"] == "block" else dict(e, orig=dict(e, at=now)))

    def _write(self, now, kind, text, name):
        if kind == "incident":
            self._count(now, "alerts")
        self.file.write(alert_line(new_id("a", now), kind, now, text, name))

    def _persist(self):
        try:
            self.persist()
        except Exception as e:  # noqa: BLE001  a full disk must not stop the alert itself
            self.log(f"alerts persist: {type(e).__name__}: {e}"[:300])

    # ------------------------------------------------------------------ F5c: the wake batch

    def wake_route(self, now, self_name, saver=False):
        """None when news may wake Jarvis at all, else why not; then the templates go out at once, as in F3."""
        if os.path.exists(self.env.path(WAKE_OFF)):
            return "wake-off"
        if not self_name:
            return "no-self"
        if self.mail.off():
            return "mail-off"
        if saver:
            return "saver"
        if self._today(now, "wakes") >= WAKE_DAY_MAX:
            return "day-cap"
        return None

    def _new_batch(self, now, entries, urgent=False, last_emit=0):
        wid = new_id("w", now)
        for e in entries:
            if e.get("name"):
                e["short"] = J.short_name(e["name"])
        self.s["wb"] = {"id": wid, "at": now, "phase": "pending", "urgent": bool(urgent),
                        "blocking": any(blocking_item(e) for e in entries), "entries": entries,
                        "lastEmit": last_emit}  # the last line before it
        self._write_batch(self.s["wb"])

    def _write_batch(self, wb):
        """`<state>/wakes/<id>.json`, the data `cr-digest wake` shows; the old ones are pruned here."""
        d = self.env.path("wakes")
        os.makedirs(d, mode=0o700, exist_ok=True)
        J.atomic_write(os.path.join(d, wb["id"] + ".json"), json.dumps(
            {"v": 1, "id": wb["id"], "at": wb["at"], "blocking": wb["blocking"],
             "entries": [{k: v for k, v in e.items() if k != "orig"} for e in wb["entries"]]},
            ensure_ascii=False, separators=(",", ":")))
        try:
            listing = os.listdir(d)
        except OSError:
            return
        names = sorted(n for n in listing if n.endswith(".json") and self.M.WAKE_RE.fullmatch(n[:-5]))
        # rev-f5c N2: a wake's proposal claim goes with its batch (or after the same 2 days); F9: so does its `.later`
        for n in listing:
            if n.endswith((".claimed", ".later")) and self.M.WAKE_RE.fullmatch(n.rpartition(".")[0]):
                p = os.path.join(d, n)
                try:
                    if n.rpartition(".")[0] + ".json" not in listing or wb["at"] - os.stat(p).st_mtime * 1000 > WAKES_KEEP_MS:
                        os.unlink(p)
                except OSError:
                    pass
        for i, n in enumerate(names):
            p = os.path.join(d, n)
            try:
                if i < len(names) - WAKES_KEEP_N or wb["at"] - os.stat(p).st_mtime * 1000 > WAKES_KEEP_MS:
                    os.unlink(p)
            except OSError:
                pass

    def wake_line(self, wb):
        """A FIXED line (rev-f3 LOW6, as mail's I13): the batch id, a count and a command, never any text of a
        session or of a task, so nothing typed by anyone reaches Jarvis's prompt through a wake."""
        n = sum(len(e.get("items") or ()) or 1 for e in wb["entries"])
        return (f"{WAKE_PREFIX}{wb['id']}] {n} {J.plural(n, 'událost', 'události', 'událostí')} · "
                f"cr-digest wake {wb['id']}")[:self.M.LINE_MAX]

    def wake_gap(self):
        """The pause before the waiting batch may wake him: short when a dialog or a question is in it (F11)."""
        return FAST_GAP_MS if any(e.get("src") == "block" and e.get("sub") in FAST_KINDS
                                  for e in (self.s["wb"] or {}).get("entries") or ()) else WAKE_GAP_MS

    def wake_hold(self, now, self_name, sessions=None):
        """None, or why the wake may not go in NOW (it waits; after 3 min the templates go instead). The screen
        checks (idle, empty box, nobody typing …) come after, in the mail's probe."""
        if not self_name:
            return "no-self"
        if self.fresh_open():
            return "fresh"  # F5g V3: his `/clear` is under way
        if self.s["wakes"] and now - self.s["wakes"][-1] < self.wake_gap():
            return "gap"
        if self._today(now, "wakes") >= WAKE_DAY_MAX:
            return "day-cap"
        # never into Lukáš's conversation with Jarvis: his prompt (typed or spoken) or a client's input on Jarvis
        lp = self._lukas_at()
        if lp and now - lp < CONVERSATION_MS:
            return "conversation"
        rc, out = self.mail.tmux(["list-clients", "-t", "=" + self_name, "-F", "#{client_activity}"])
        if rc != 0:
            return "clients-unknown"
        if any(x.isdigit() and now // 1000 - int(x) < CONVERSATION_MS // 1000 for x in out.split()):
            return "conversation"
        if self.mail._pending():
            return "proposal"  # a wake would bury the question Lukáš is about to answer
        try:
            import jarvisacct as JC
            if JC.switch_pending(self.env, now):
                return "switch"  # F5d: the app is about to restart Jarvis on another account (rev-f5d LOW)
        except Exception:  # noqa: BLE001  a broken F5d module never stops the wakes
            pass
        # rev-f5c M3: Jarvis's last answer is a question (no proposal behind it): Lukáš's "ano" belongs to it, and a
        # proposal made in a wake in between would take that "ano" for itself
        me = ((sessions or {}).get(self_name) or {})
        if me.get("endsWithQuestion") and now - _i(me.get("lastAssistantMs")) < self.M.PROMPT_FRESH_MS:
            return "question"
        return None

    def _wake(self, now, mode, fold, self_name, time_left, sessions, new_events, route):
        wb = self.s["wb"]
        if not wb:
            return
        if wb["phase"] == "pending":
            if not self._drop_ended(wb):
                return
            if route is not None:
                self._fallback(now, mode, wb, route)  # mail off, saver, the switch: the templates, now
                return
            # live 2026-11-10: a batch made within 2 min of the last wake waited out the 5-min gap and then had no
            # paste time left, so it always went out as templates; its 3 minutes start when the gap ends
            gap_end = (max(self.s["wakes"]) + self.wake_gap()) if self.s["wakes"] else 0
            deadline = wb["at"] if wb.get("urgent") else max(wb["at"], gap_end) + PASTE_WAIT_MS
            if any(e.get("src") == "block" and e.get("sub") in DIALOG_KINDS for e in wb["entries"]):
                deadline = min(deadline, wb["at"] + FAST_GAP_MS)  # F11: a dialog waits for nobody, not for its own wake either
            why = self.wake_hold(now, self_name, sessions)
            t = None
            if not why:
                t = self.mail.probe(self_name, fold, self.mail.env.now_ms())
                why = t if isinstance(t, str) else None
            # F6a A4: the run's end is asked about last. It used to come before the probe, and in the second half of every
            # minute it hid what really held the wake (250 of 666 fallbacks said "time", nearly all in an outage)
            late = not why and time_left() < MIN_TIME_LEFT_S
            if late:
                wb.setdefault("lateAt", now)
            else:
                wb.pop("lateAt", None)
            if why or late:
                # F5g B1: Lukáš is about to answer a proposal; a template now would make its Ano stale in the app, and
                # nothing in this batch blocks him. It waits until the question cools
                if not (wb.get("urgent") or wb.get("blocking")) and now < deadline + QUESTION_WAIT_MS \
                        and self._question_open():
                    return
                if late and not wb.get("urgent") and now < wb["lateAt"] + NEXT_RUN_MS:
                    return  # F6a A4: nothing holds it but the end of this run: the next one wakes him within a minute
                if now >= deadline:
                    self._fallback(now, mode, wb, "hold:" + (why or "time"))
                return
            line = self.wake_line(wb)
            if self.M.bad_chars(line) is not None:
                self._fallback(now, mode, wb, "line")
                return
            wb.update(phase="pasting", pasteAt=now)
            self.s["wakes"] = [x for x in self.s["wakes"] if now - x < 86400 * 1000] + [now]
            self._count(now, "wakes")
            self._persist()  # LOW5: counted before the paste, so a crash inside it never pastes a second wake
            res = self.paste(t, line)
            with self.mail.lock():
                self.mail.log("wake", to=self_name, result=res, wake=wb["id"], n=len(wb["entries"]))
            if res in ("load-buffer", "paste-failed"):
                self._fallback(now, mode, wb, res)
                return
            wb.update(phase="pasted", paste=res, line=line)
            if res == "delivered":
                wb["enterAt"] = self.env.now_ms()  # rev-f5c N4: his 3 minutes run from the Enter that took
            return
        # pasted (or a crash while pasting): his answer to exactly this turn, or the templates after 3 min
        for e in new_events:
            if e.name == self_name and e.ev == "stop" and e.ms >= _i(wb.get("pasteAt")):
                wb["stopMs"] = e.ms
        s = (sessions.get(self_name) if self_name else None) or {}
        if str(wb.get("paste") or "").startswith("uncertain") and time_left() >= MIN_TIME_LEFT_S:
            self._recover_enter(wb, self_name)
        # rev-f5c H1: the turn is over (his Stop, or the registry idle since after the paste) for 1.5 s, and the
        # transcript's last entry after our line is a FINAL text (stop_reason end_turn, nothing after it); a text in
        # the middle of the turn ("Podívám se.") is never his answer
        ended = _i(wb.get("stopMs")) or (_i(s.get("stateSince")) if s.get("state") == "idle"
                                         and _i(s.get("stateSince")) > _i(wb.get("pasteAt")) else 0)
        if ended and now - ended >= REPLY_SETTLE_MS:
            # rev-f5c N3: our line stuck in his box and Lukáš typed after it: that turn answered LUKÁŠ (he reads it
            # in the session), never a j-line; the batch goes out as its templates
            mp = self.M.marker_prompt(s.get("transcript"), "wake " + wb["id"])
            if mp is not None and wb.get("line") and mp.strip() != wb["line"]:
                self._fallback(now, mode, wb, "lukas-took-over")
                return
            reply = self.M.find_final_reply(s.get("transcript"), "wake " + wb["id"])
            if reply is not None:
                self._relay(now, mode, wb, reply)
                return
        if now - (_i(wb.get("enterAt")) or _i(wb.get("pasteAt"))) >= REPLY_WAIT_MS:
            self._fallback(now, mode, wb, "no-reply")

    def _drop_ended(self, wb):
        """F5g V1: what ended while the batch waited goes out of it. False = nothing is left: no wake and no line."""
        entries = [e for e in wb["entries"] if self._still_current(e)]
        if len(entries) == len(wb["entries"]):
            return True
        wb.update(entries=entries, blocking=any(blocking_item(e) for e in entries))
        if entries:
            self._write_batch(wb)
            return True
        self.s["wb"] = None
        if self.s["lastEmit"] == wb["at"]:
            self.s["lastEmit"] = _i(wb.get("lastEmit"))  # nothing was said, so the 5 minutes do not run
        with self.mail.lock():
            self.mail.log("wake-dropped", wake=wb["id"])
        self._persist()
        return False

    def _recover_enter(self, wb, self_name):
        """rev-f5c L6: a wake whose Enter got lost leaves its line in Jarvis's box: the next wake would wait on the
        "draft" for ever, and Lukáš's next words would start with `[jarvis`. One Enter per tick, at most
        RECOVER_ENTERS, only while every Enter condition holds and the box holds EXACTLY our line (I3)."""
        if _i(wb.get("recovered")) >= RECOVER_ENTERS or not wb.get("line"):
            return
        t = self.mail.resolve_target(self_name)
        if isinstance(t, str) or self.mail.ready_for_enter(t, wb["line"]) is not None:
            return
        wb["recovered"] = _i(wb.get("recovered")) + 1
        self._persist()  # counted before the key, as every Enter
        since = self.env.now_ms()
        self.mail.tmux(["send-keys", "-t", t.pane, "Enter"])
        ok = self.mail.wait_confirm(t, since)
        if ok:
            wb["paste"] = "delivered:recovered"
            wb["enterAt"] = self.env.now_ms()
        with self.mail.lock():
            self.mail.log("wake-enter", wake=wb["id"], result="delivered" if ok else "no-confirm")

    def _put_later(self, wb):
        """F9 S1: `cr-digest wake` offers one kind of proposal and names the entries of the others in `<id>.later`. They
        are not answered yet: the batch without them is returned, they wait in `later`."""
        idx = J.read_json(os.path.join(self.env.path("wakes"), wb["id"] + ".later"))
        idx = {i for i in idx if isinstance(i, int)} if isinstance(idx, list) else set()
        self.s["later"] += [e for i, e in enumerate(wb["entries"]) if i in idx]
        return dict(wb, entries=[e for i, e in enumerate(wb["entries"]) if i not in idx])

    def _relay(self, now, mode, wb, reply):
        """His last text of the wake turn -> one j-line. `[ticho]` -> nothing, except permissions and questions and
        the steps he took by himself, which are told anyway (as templates)."""
        self.s["wb"] = None
        auto = self.auto_entries(max(_i(wb.get("pasteAt")), self.s["autoAt"]), now)
        if SILENT_RE.match(reply or ""):
            over = self._put_later(wb)
            self._note_answered(now, over)
            self._note_questions(over["entries"], now)
            self.s["autoAt"] = now
            must = [e for e in wb["entries"] if always_told(e)] + auto
            with self.mail.lock():
                self.mail.log("wake-said", wake=wb["id"], kind="silent", told=len(must))
            self._template(now, must)
            if not must:
                self._persist()
            return
        text = jarvis_text(reply)
        if not text:
            self.s["wb"] = wb
            self._fallback(now, mode, wb, "unreadable")
            return
        prop, block = self._pending_one(wb), bool(wb.get("blocking"))
        ask1 = wb["entries"][0] if len(wb["entries"]) == 1 else {}
        if prop is None and ask1.get("sub") == "question" and question_text(ask1.get("data")) \
                and EMPTY_LINK.search(self.M.yes_fold(text)):
            # F5g V5: he had the question's words and sent Lukáš to look for them: the code's sentence says them
            self.s["autoAt"] = now
            self._note_answered(now, wb)
            with self.mail.lock():
                self.mail.log("wake-said", wake=wb["id"], kind="template", why="phrase")
            self._template(now, [ask1] + auto)
            return
        # F5g B3: a message too long to be heard is approved in the app only, so its line has no Ano
        ask = prop is not None and not prop.get("askLong")
        kind = "jblockask" if ask and block else "jask" if ask else "jblock" if block else "jsay"
        if prop:
            # rev-f5e MED: an approval's Ano shows the CODE's sentence, never Jarvis's words about it (a dialog's text
            # could make him describe another command, and Lukáš taps Ano on what he reads)
            text = self._approve_sentence(prop, reply) or text
        self.s["autoAt"] = now  # his own words cover the steps of his turn
        over = self._put_later(wb)
        self._note_answered(now, over)
        self._note_questions(over["entries"], now)
        names = {e.get("name") for e in wb["entries"]}
        one = next(iter(names)) if len(names) == 1 else None
        self._count(now, "alerts")
        self._count(now, "said")
        self._persist()
        self._write(now, kind, text, one)
        with self.mail.lock():
            self.mail.log("wake-said", wake=wb["id"], kind=kind)
        if ask:
            self._note_asked(prop, text, now)

    def _note_asked(self, prop, text, now):
        """F5g R5: the `jask` carried the code's sentence whole, so an "ano" to it counts (jarvisops.heard) even when
        Jarvis said it in other words. After the line went out: a crash in between only asks once more."""
        import jarvisops as JO
        is_mail = isinstance(prop.get("ask"), str)
        said = [prop["ask"]] if is_mail else JO.SENTENCES[prop["kind"]](prop)
        if all(JO.before_sentence(text, x) is None for x in said if x):
            return
        store = self.mail if is_mail else JO.Ops(self.env, mail=self.mail)
        with store.lock():
            rec = store.get(prop["id"])
            if rec and rec["state"] == "proposed":
                rec["askedAt"] = now
                store.put(rec)

    def _approve_sentence(self, prop, reply=""):
        """The code's sentence of an action proposal (jarvisops.SENTENCES; F5f G2: whole, never Jarvis's retelling cut at
        400) or for a message (F5g B3: its exact text; what Jarvis said
        before it stays in front, as far as it fits), or None."""
        ask = prop.get("ask")
        if isinstance(ask, str):
            import jarvisops as JO
            lead = jarvis_text(JO.before_sentence(reply, ask) or "")
            room = TEXT_MAX - len(ask) - 1
            if len(lead) > room:
                lead = lead[:room - 1].rstrip() + "…" if room > 40 else ""
            return _cap(f"{lead} {ask}".strip())
        if not isinstance(prop.get("title"), str):
            return None
        import jarvisops as JO
        ask = next((x for x in JO.SENTENCES.get(prop.get("kind"), lambda r: [])(prop) if isinstance(x, str) and x), None)
        if ask is None:
            return None
        return _cap(ask if prop.get("kind") == "approve" or ask.endswith("Ano?") else ask + " Ano?")

    def _pending_one(self, wb):
        """The one proposal Jarvis made on THIS wake, or None (F5g K2: an older one that still stands is not what he
        talks about, and its question must never go out under his words)."""
        try:
            import jarvisops as JO
            props = [r for r in self.mail.all() + JO.Ops(self.env, mail=self.mail).all()
                     if r["state"] == "proposed" and r.get("prompt") == wb["id"]]
        except Exception:  # noqa: BLE001
            return None
        return props[0] if len(props) == 1 else None

    def _question_open(self):
        try:
            return self.mail._pending() > 0
        except Exception:  # noqa: BLE001
            return False

    def _fallback(self, now, mode, wb, why):
        """Today's template lines of the batch (a round has none), plus every step he took by himself. What the mode
        of THIS moment holds back (Lukáš switched to dnd while the batch waited) is never dropped: it goes back to
        the pending items and blocks and is told later, as F3 holds things in a mode; perm/ask and incidents go out
        in every mode."""
        self.s["wb"] = None
        entries, held = [], 0
        if wb.get("pasteAt"):
            wb = self._put_later(wb)  # F9 S1: he read the wake, what it did not offer comes back
        for e in wb["entries"]:
            if e["src"] == "round" or not self._still_current(e):
                continue
            r = self.s["recent"].get(e.get("name") or "") or {}
            if e["src"] == "block" and e.get("sub") in DIALOG_KINDS and r.get("kind") in DIALOG_KINDS \
                    and _i(r.get("since")) > _i(e.get("since")):
                continue  # a newer dialog of that session was told meanwhile
            if allowed_by_mode(e, mode) or always_told(e):
                entries.append(e)
            else:
                held += self._requeue(e)
        if wb.get("pasteAt"):
            entries += self.auto_entries(max(_i(wb["pasteAt"]), self.s["autoAt"]), now)
            self.s["autoAt"] = now
        self.log(f"wake {wb['id']}: šablona místo Jarvise ({why})")
        with self.mail.lock():
            self.mail.log("wake-fallback", wake=wb["id"], why=str(why)[:60], told=len(entries), held=held)
        if entries:
            self.s["lastEmit"] = now  # the pause runs from the line he hears, not from the batch
        self._template(now, entries)
        if not entries:
            self._persist()

    def _requeue(self, e):
        """Put one entry of a batch back to wait (1), or nothing when it is no longer current (0): a block only while
        the session is still blocked on the same thing, an item with its own expiry (`at` kept)."""
        if e["src"] == "block":
            b = self.s["blocks"].get(e.get("name") or "")
            if b and b.get("kind") == e.get("sub") and _i(b.get("since")) == _i(e.get("since")):
                b["told"] = False
                self.s["recent"].pop(e["name"], None)
                return 1
            return 0
        it = e.get("orig")
        if isinstance(it, dict) and it.get("src"):
            self.s["items"].append(dict(it))
            return 1
        return 0

    def _auto_orphans(self, now):
        """rev-f5c M5: a step Jarvis took that no answer of his covered (after a fallback his wake turn may go on)
        goes out as a template. A step in Lukáš's own turn needs nothing: he reads that answer himself. `autoAt` is
        the cursor: everything up to it is told."""
        if self.s["wb"] is not None:
            return
        if not self.s["autoAt"]:
            self.s["autoAt"] = now
            return
        steps = self.auto_entries(self.s["autoAt"], now)
        if not steps:
            return
        lukas = self._lukas_at()
        last_wake = max(self.s["wakes"]) if self.s["wakes"] else 0
        self.s["autoAt"] = now
        if last_wake > lukas:
            self._template(now, steps)
        else:
            self._persist()

    def auto_entries(self, since, until):
        """The steps Jarvis took by himself in (since, until], as template entries: each is told to Lukáš even when
        Jarvis said nothing about it (Lukáš: "každý takový krok hned oznámí")."""
        out = []
        try:
            for e in self.mail.auto_steps(since, until):
                if e.get("kind") in self.M.SHORT_AUTO or e.get("kind") == "goal":
                    continue  # a restart has its own line (jarvisrestart); F6b: Lukáš approved the goal with this rule (F9: and its message to the lead); the delta, the morning line and the audit show it
                short = J.short_name(e.get("to") or "") if e.get("to") else "session"
                text = (f"Poslal jsem {short} pokyn pokračovat po obnově limitu" if e.get("kind") == "resume"
                        else f"Popohnal jsem {short} k dokončení úkolu")
                out.append({"src": "auto", "sub": e.get("kind"), "name": e.get("to"), "kind": "done", "text": text})
            import jarviswatch as JW
            ws = JW.Watches(self.env)
            for e in ws.events():
                if e.get("ev") == "add" and e.get("by") == self.M.AUTO_BY and since < e["at"] <= until:
                    out.append({"src": "auto", "sub": "watch", "name": e.get("target"), "kind": "done",
                                "text": "Založil jsem hlídku: " + JW.describe(dict(e, state="open"))})
            for e in self.reminders.lines():
                if e.get("ev") == "add" and e.get("by") == self.M.AUTO_BY and since < _i(e.get("at")) <= until:
                    out.append({"src": "auto", "sub": "reminder", "name": None, "kind": "done",
                                "text": f"Nastavil jsem připomínku na {when_cz(_i(e.get('due')), until)}"})
        except Exception as e:  # noqa: BLE001
            self.log(f"alerts auto: {type(e).__name__}: {e}"[:300])
        return out

    def _round(self, now, mode, sessions, wake_on, tasks=None, mails=None):
        """F5c: every 30 min a round, only when something Jarvis has not seen yet (since his delta cursor) changed
        since the last round. Normal mode only; never a template (it is not alert-worthy on its own). A session that
        merely finished (`done`) and works on no task of Jarvis's is no reason (live 2026-11-10: 12 of 26 wakes ended
        in [ticho], nearly all such rounds); it stays in the delta. F6a A5: neither are closed and new sessions alone
        (`_no_news`)."""
        if not wake_on or mode != "normal" or self.s["wb"] is not None:
            return
        if not self.s["roundAt"]:
            self.s["roundAt"] = now  # the first run starts the clock
            return
        if now - self.s["roundAt"] < ROUND_MS:
            return
        since, self.s["roundAt"] = self.s["roundAt"], now
        import cr_digest as CD
        gen = _i((CD.read_cursor(self.env) or {}).get("gen"))
        items = []
        own = None
        for name, s in sorted(sessions.items()):
            if not isinstance(s, dict) or s.get("self"):
                continue
            if _i(s.get("changedGen")) <= gen or _i(s.get("changedAt")) <= since:
                continue
            k = CD.classify(s)
            if k in ("busy", "cleared", "idle", "question"):
                continue  # F5g V1: a question has its own way here, with its grace and its gap
            b = self.s["blocks"].get(name) or {}
            if k == b.get("kind") and self.answered_match(name, k, b.get("since"), b.get("sig"), b.get("relapse")):
                continue  # r1125 P2: a block Jarvis answered and that did not change since is no news for a round
            if k == "done":
                if own is None:
                    own = self.task_sessions(tasks or {}, mails or [])
                if name not in own:
                    continue
            items.append({"name": name, "short": J.short_name(name), "kind": k})
        if not items:
            return
        if own is None:
            own = self.task_sessions(tasks or {}, mails or [])
        if all(i["name"] not in own and self._no_news(sessions[i["name"]], i["kind"]) for i in items) \
                and now - self._lukas_at() >= ROUND_TALK_MS:
            with self.mail.lock():
                self.mail.log("round-quiet", n=len(items))
            return  # it stays in his delta
        n = len(items)
        self._new_batch(now, [{"src": "round", "sub": "round", "name": None, "kind": "info",
                               "text": f"Obchůzka: {n} {J.plural(n, 'změna', 'změny', 'změn')} od minula",
                               "items": items[:20]}])
        self._persist()

    def _idea(self, now, mode, sessions, self_name, wake_on):
        """F9: once a day, while Lukáš is at work and nothing else waits for his yes, Jarvis may propose one goal
        (jarvisgoal.ideas picks the sessions). A batch of `round`: never a template, held by the modes, blocks nobody."""
        if not wake_on or mode != "normal" or self.s["wb"] is not None or self.s["later"] or self._today(now, "ideas") \
                or now - self.idea_checked < IDEA_CHECK_MS:
            return
        self.idea_checked = now
        import jarvisdecide as JD
        import jarvisgoal as G
        import jarvisops as JO
        if not IDEA_FROM_H <= JD.local(self.env, now).hour < IDEA_TO_H or self._question_open() or not any(
                isinstance(s, dict) and not s.get("self") and now - _i(s.get("lastWordMs")) < IDEA_HERE_MS
                for s in sessions.values()):
            return
        items = G.ideas(self.env, self.mail, sessions, now, JO.Ops(self.env, mail=self.mail))
        if not items or self.wake_hold(now, self_name, sessions) is not None:
            return
        self._count(now, "ideas")
        self._new_batch(now, [{"src": "round", "sub": "idea", "name": None, "kind": "info", "text": "Dnešní návrh cíle",
                               "items": items}])
        self._persist()

    def _no_news(self, s, kind):
        """F6a A5: a change of a round Jarvis answered with `[ticho]` every time (rozhodnuti-F6a.md). Not sure = news."""
        if kind == "gone":
            return self._closed_on_purpose(s["name"], _i(s.get("changedAt")))
        if kind != "new":
            return False
        import jarvisacct as JC
        u = (self.usage or {}).get(JC.slot_of(s, self.env)) or {}
        v = [u.get(k) for k in ("fiveHour", "sevenDay")]
        return all(isinstance(x, (int, float)) and x < ROUND_USAGE for x in v) \
            and (u.get("ageS") or 0) * 1000 <= ROUND_TALK_MS

    def _lukas_at(self):
        """When Lukáš last spoke to Jarvis (a wake's own prompt is not among these files), 0 = not known."""
        ds = [J.read_json(self.env.path(p)) for p in ("last-prompt", "last-prompt.prev", "last-prompt.held")]
        return max(_i(d.get("at")) if isinstance(d, dict) else 0 for d in ds)

    def paste(self, t, line):
        """The mail's sequence without a record: load-buffer, paste-buffer -d, Enter only over exactly our line
        (ready_for_enter), at most two Enters, confirmation = `work` or registry busy. Returns the outcome."""
        m = self.M
        mail = self.mail
        mail.ensure()
        lp = os.path.join(mail.odir, new_id("wake", self.env.now_ms()) + ".line")
        J.atomic_write(lp, line)
        buf = "crwake-" + os.path.basename(lp)[:-5]
        try:
            rc, _ = mail.tmux(["load-buffer", "-b", buf, lp])
            if rc != 0:
                return "load-buffer"
            since = self.env.now_ms()
            rc, _ = mail.tmux(["paste-buffer", "-d", "-b", buf, "-t", t.pane])
            if rc != 0:
                mail.tmux(["delete-buffer", "-b", buf])
                return "paste-failed"
            mail.sleep(mail.paste_check_s)
            for _ in range(m.MAX_ENTERS):
                why = mail.ready_for_enter(t, line)
                if why:
                    return "uncertain:" + why
                mail.tmux(["send-keys", "-t", t.pane, "Enter"])
                if mail.wait_confirm(t, since):
                    return "delivered"
            return "uncertain:no-confirm"
        finally:
            try:
                os.unlink(lp)
            except OSError:
                pass


def has_room(u):
    """r1125 P3: an account with room to work on: both windows known and under 80 % (5 h) and 90 % (7 d)."""
    fh, sd = (u or {}).get("fiveHour"), (u or {}).get("sevenDay")
    return isinstance(fh, (int, float)) and isinstance(sd, (int, float)) and fh < USAGE_ROOM_5H and sd < USAGE_ROOM_7D


def usage_worth(acct, u, fresh, own):
    """r1125 P3: is an account's crossing worth Jarvis's and Lukáš's attention: (a) it is Jarvis's own account, (b) no
    OTHER account (fresh data) has room, or (c) its week is at 95 % or more."""
    if acct == own:
        return True
    if not any(has_room(o) for a, o in fresh.items() if a != acct):
        return True
    sd = (u or {}).get("sevenDay")
    return isinstance(sd, (int, float)) and sd >= USAGE_ALWAYS_7D


def _tr_ms(key):
    """The transcript's mtime in ms from jarvislib's cache key `size:mtime_ns` (0 when unknown)."""
    try:
        return int(str(key).split(":", 1)[1]) // 1000000
    except (IndexError, ValueError):
        return 0
