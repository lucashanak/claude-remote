"""Jarvis F4: Jarvis opens, closes and restores sessions, and the general proposals (mail + actions).

Shared by `cr_sessions.py` (open / check-close / close / closed / reopen / stale / pick-account), `cr_jarvis.py`
(proposals / approve / reject / run), `jarvismail.py` (Lukáš's next prompt decides the proposals), `jarvis_d.py` (the
sweep) and `cr_digest.py` (the delta, the weekly "staré sessions"). Design: `20-architektura.md` §15, `f4/00-brief.md`.

The server path is `~/.claude-remote/bin/cr-session` (F0, generated from the app's own builders, I9): this module never
runs tmux or touches a manifest or a tombstone itself. It only decides WHETHER and WHEN, and calls cr-session:
- the version must be at least `CR_SESSION_MIN`, else it refuses ("connect the app so it reinstalls cr-session");
- close always with the token of `cr-session facts`, never `--force` (that is Lukáš's own, from his shell);
- PROD/DB-/deploy/Proxmox names (I7) and Jarvis himself are never closed;
- at most 5 closes on one confirmation and 20 a day (counted in the ops ledger, by Jarvis only).

F5f adds `switch` (cr-sessions switch-account): another session moves to another account WITH its conversation. Only
the app switches (contract A in `jarvisswitch.py`: this module checks, picks the account and writes the request;
jarvis-d reads the app's result, checks the process and only then queues the session's fixed "pokračuj"). At once only
when Lukáš's fresh prompt was the order "Přesuň X na Y" (`switch_order`, K1) and named the session, or said "ty na
limitu" there and the session stood on its limit when he said it (the hook's `limited` snapshot); the account `pick_switch_account`
chose is fit for that (fresh usage, not personal, not Jarvis's own, inside the folder's policy) and the facts hold no
BLOK. Everything else is a proposal; its "ano" counts only after Jarvis said its sentence word for word (as F5e).

When does it act at once (Lukáš 2026-11-08, the same rule as the mail): he NAMED the session (close, reopen) or the
project (open) in his fresh prompt himself, the facts report no BLOK, and the account is the folder's default by the
policy. Anything else (Jarvis chose, BLOK, another account, a bulk close, outside the policy) is a PROPOSAL `x-…`,
approved by his next short "ano" (`prompt_seen`) or by the app's card (`cr-jarvis approve`), dropped otherwise, gone
after 10 minutes. F6b (H8): that "ano" counts only when Jarvis's last turn ended with the proposal's sentence, at most 10
minutes ago, whatever the kind; `goal` (jarvisgoal.py) stands for a day by the rules of `approve`. F5g B1: an `approve` stands as long as its dialog does (at most 12 h, `sweep`), a prompt about
something else does not drop it, and his "ano" counts only right after Jarvis said its sentence (`_decide_approve`).

Files (under `<state>/ops/`, mode 600 / dirs 700):
  proposals.json   every action record (proposed -> approved -> running -> done | failed; dropped, rejected, expired)
  ledger.jsonl     append-only: proposals, decisions, results, refusals (the delta's and the alert's source)
  ops.lock         flock for both
  stale-told       when the morning briefing last offered to close the stale sessions (once a week)
"""
import contextlib
import datetime
import fcntl
import json
import os
import re
import secrets
import subprocess
import sys
import time
import unicodedata

import jarvislib as J

ID_RE = re.compile(r"x-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}")
KINDS = ("open", "close", "restore", "approve", "switch", "goal", "later")
# F6b (H8): the sentences of a proposal Lukáš's bare "ano" may answer, by its kind; Jarvis's last turn must end with one.
# A kind without its rule here is never proposed and never approved by voice (test_jarvisops)
SENTENCES = {
    "open": lambda r: [r.get("say"), r.get("title")],
    "close": lambda r: [r.get("say"), r.get("title")],
    "restore": lambda r: [r.get("say"), r.get("title")],
    "switch": lambda r: [(r.get("args") or {}).get("ask"), r.get("title")],
    "approve": lambda r: [r.get("title")],
    "goal": lambda r: [r.get("title")],
    "later": lambda r: [r.get("title")],
}
STATES = ("proposed", "approved", "running", "done", "failed", "dropped", "rejected", "expired")
FINAL = ("done", "failed", "dropped", "rejected", "expired")

# the oldest cr-session these tools work with (v6 sees a draft under a long session name); a newer one is fine, the app
# only adds to its options and output (SessionOpsScript.VERSION). An exact match shut Jarvis out from v3 on (2026-12-01).
CR_SESSION_MIN = 6
PROPOSAL_MS = 10 * 60 * 1000
# F5g B1: an `approve` stands as long as its dialog does, at most this long; for HOT_MS after it was made (or until
# Lukáš says something else) it is the question he is about to answer and holds the wakes and the account switch
APPROVE_STAND_MS = 12 * 3600 * 1000
HOT_MS = 10 * 60 * 1000
# F6b: a `goal` waits a day
GOAL_STAND_MS = 24 * 3600 * 1000
# F9: `later` = the old decisions put off for the mornings (jarvisdecide), asked by the morning line
STANDS = {"approve": APPROVE_STAND_MS, "goal": GOAL_STAND_MS, "later": 12 * 3600 * 1000}
# his "ano" counts for a sentence Jarvis said at most this long ago (F6b; the app's button lives by its own ASK_MAX_AGE_MS)
YES_MAX_MS = 10 * 60 * 1000
YES_MS = {"later": 30 * 60 * 1000}  # as long as the app's button: a mistake costs only a shorter morning line
YES_MESSAGES = 3  # F10 B: so many messages at most go out on one "ano"
STAND_CHECK_MS = 30 * 1000
STAND_MAX = 10
GONE_READS = 2
# one sweep looks at dialogs at most this long (a tmux that does not answer costs 2 s a call)
STAND_SWEEP_S = 5.0
PROMPT_FRESH_MS = 10 * 60 * 1000
CLOSE_PER_CONFIRM = 5
CLOSE_PER_DAY = 20
# actions (open / close / reopen commands, a bulk close counts once) on one prompt of Lukáš's: a loop guard
PER_PROMPT = 3
# an account is unsuitable for a new session from this much on (Lukáš 2026-11-08)
FIVE_HOUR_MAX = 85
SEVEN_DAY_MAX = 95
USAGE_STALE_S = 15 * 60
# cr-session facts: an event this young still counts (cr_blocks' `busy=1800`)
EVENT_YOUNG_S = 1800
RECENT_ACTIVITY_S = 10 * 60
CLOSED_UNDO_MS = 24 * 3600 * 1000
OPEN_WAIT_S = 15
# an approved action runs in the app's exec or in a process the prompt hook started: a shorter wait for the registry
APPROVED_WAIT_S = 8
RUN_STALE_MS = 30 * 1000
# a run whose process died (the app's exec cut at its 35 s timeout, a kill) never ends its record itself
RUNNING_DEAD_MS = 5 * 60 * 1000
LEDGER_MAX = 2 * 1024 * 1024
KEEP_FINAL_MS = 7 * 86400 * 1000
STALE_DAYS = 7
STALE_TELL_MS = int(6.5 * 86400 * 1000)
SERVER = "server"
ALIAS_RE = re.compile(r"[\w][\w -]{0,39}")
MODELS = ("DEFAULT", "OPUS", "FABLE", "SONNET", "HAIKU")

# rev-f4 H1: naming a session or a project is not asking to act on it ("kolik tokenů žere rag?" closed RAG). An
# action runs at once only when the prompt both names its target AND asks for that act; the hook keeps the flags only.
INTENT = {
    "closeIntent": re.compile(r"(?<!\w)(?:zavři(?:te)?|zavřít|zavřeš|ukonči(?:te)?|ukončit|close|kill)(?!\w)",
                              re.IGNORECASE),
    "openIntent": re.compile(r"(?<!\w)(?:otevři(?:te)?|otevřít|spusť(?:te)?|spustit|založ(?:te)?|založit|open)(?!\w)"
                             r"|(?<!\w)nov(?:ou|á)\s+session", re.IGNORECASE),
    "reopenIntent": re.compile(r"(?<!\w)(?:vrať(?:te)?|vrátit|obnov(?:te)?|obnovit)(?!\w)", re.IGNORECASE),
    # "ty na limitu" / "ty sessions, co stojí" / "vyčerpané" name the limited ones ("co stojí" alone is a price)
    "limitedIntent": re.compile(r"(?<!\w)na\s+limit(?:u|ech)(?!\w)"
                                r"|(?<!\w)(?:ty(?:\s+sessions?)?|sessions?),?\s+co\s+stoj(?:í|ej)(?!\w)"
                                r"|(?<!\w)vyčerpan\w*", re.IGNORECASE),
}
# F5f K1 (Lukáš 2026-12-07): a switch goes at once only for a short, whole order of one fixed shape,
# "[Jarvisi,] <verb> <targets> na <account>[.!]" with "prosím" anywhere between the words (`switch_order`); anything
# else, a question, a doubt, an exception, a quote, is a proposal he says yes to. Three rounds of a list of negative
# words each found new ones ("kromě", "až", "storno", quotes), so the gate lists what is allowed, not what is not.
# The imperatives only (S14, V2: "presun" without diacritics is the noun "přesun" too).
SWITCH_VERBS = frozenset(("přesuň", "přesuňte", "presunte", "přepni", "přepněte", "prepni", "prepnete", "převeď",
                          "převeďte", "preved", "prevedte"))
# the targets "the sessions on their limit" (the hook's `limited` snapshot) and the accounts said without a name
SWITCH_LIMITED = frozenset(("ty na limitu", "všechny na limitu"))
SWITCH_ACCOUNT_WORDS = frozenset(("jiný účet", "volný účet"))
# F5f L2: words of the sentence, never taken as a session's name ("Přesuň ne na X" with a session "ne" is a proposal);
# in a list of two or more names the rule of M1 (`SWITCH_LISTED`) lists what is allowed
SWITCH_NOT_NAMES = frozenset(("ne", "stop", "az", "až", "kromě", "krome", "zruš", "zrus", "nic", "hned", "pak", "teď",
                              "ted", "jo", "taky", "ani", "jen", "potom"))
# F5f K5: the hook's `switchTo` for SWITCH_ACCOUNT_WORDS (the code's rotation picks; ":" is in no order's account)
SWITCH_ANY_ACCOUNT = ":jiný účet"
# F5f M1: in a list of two or more names a name of letters only ("rag", "storno", "infra") may be a word of the
# sentence; it goes at once only as a session's whole tmux name, any other needs one of these characters
SWITCH_LISTED = re.compile(r"[0-9._-]")
# the order's only characters: Czech letters, digits, blanks and .,!@_- (no quote, ">", "?", "(", ")", ";", ":",
# emoji, another script)
SWITCH_CHARS = re.compile(r"[0-9A-Za-záčďéěíňóřšťúůýžÁČĎÉĚÍŇÓŘŠŤÚŮÝŽ .,!@_-]+")
# F5e: the option numbers Lukáš's prompt names ("zvol dvojku", "dvě", "2"): only to SAY a mismatch in the code's
# sentence, never to approve anything
_NUM_WORDS = {"jedna": 1, "jedničk": 1, "první": 1, "dvě": 2, "dva": 2, "dvojk": 2, "druh": 2, "tři": 3, "trojk": 3,
              "třetí": 3, "čtyři": 4, "čtyřk": 4, "čtvrt": 4, "pět": 5, "pětk": 5, "pát": 5}


def option_numbers(prompt):
    if not isinstance(prompt, str):
        return []
    out = {int(x) for x in re.findall(r"(?<!\d)([1-9])(?!\d)", prompt)}
    for w in re.findall(r"\w+", prompt.lower()):
        for stem, n in _NUM_WORDS.items():
            if w.startswith(stem):
                out.add(n)
    return sorted(out)[:5]
# rev-f4 M1: the targets of every close proposed or run on one prompt of Lukáš's, together
CLOSE_TARGETS_PER_PROMPT = 5
# rev-f4 L4: a runner or cr-session must not run as Jarvis's pane / claude / account
SCRUB_ENV = ("TMUX", "TMUX_PANE", "CLAUDECODE", "CLAUDE_CONFIG_DIR")

# cr-session's REFUSED_BLOCKED codes (cr_blocks) and ours (a task or mail of Jarvis's waits on the session)
BLOCK_CZ = {"BUSY": "pracuje (běží tah)", "WAITING": "čeká na odpověď nebo povolení",
            "BACKGROUND": "běží jí úloha na pozadí", "DRAFT": "má rozepsaný vstup",
            "VIEWER": "někdo se na ni právě dívá", "PROCESSES": "běží v ní další procesy",
            "TASK": "má otevřený úkol od Jarvise", "MAIL": "čeká na ni zpráva od Jarvise"}
CR_BLOCKS = ("BUSY", "WAITING", "BACKGROUND", "DRAFT", "VIEWER", "PROCESSES")


class Refused(Exception):
    pass


def _norm(s):
    return " ".join(s.split()) if isinstance(s, str) else ""


def last_turn(path, current=None, max_bytes=2 * 1024 * 1024, woken=True):
    """(text, ms of the last text or 0) of Jarvis's turn right BEFORE Lukáš's current prompt (kolo 5: only what he said
    after the prompt before it; a turn without any text is "", never an older answer). The current prompt may already
    stand in the transcript when the hook runs: a last prompt equal to `current` (the app's `[hlas] ` cut) is
    skipped. `woken` False: a turn jarvis-d started is ("", 0), Lukáš need not have seen it."""
    if not isinstance(path, str) or not path:
        return "", 0
    import jarvismail as M
    turns = [[None, [], 0]]  # [prompt text, assistant texts, ms of the last one]
    for line in J.read_tail(path, max_bytes):
        if not line.startswith("{"):
            continue
        try:
            d = json.loads(line)
        except ValueError:
            continue
        if not isinstance(d, dict) or d.get("isSidechain"):
            continue
        d = J.unqueued(d)
        if d.get("type") == "user" and J._is_prompt(d):
            c = (d.get("message") or {}).get("content")
            text = c if isinstance(c, str) else " ".join(b.get("text", "") for b in c or [] if isinstance(b, dict))
            turns.append([text, [], 0])
        elif d.get("type") == "assistant":
            t = J._assistant_text(d)
            if t:
                turns[-1][1].append(t)
                turns[-1][2] = J._ts_ms(d.get("timestamp")) or 0
    if current is not None and len(turns) > 1 and not turns[-1][1] and \
            _norm(M.strip_voice(turns[-1][0])) == _norm(M.strip_voice(current)):
        turns.pop()  # the "ano" itself is already written
    if not woken and (turns[-1][0] or "").lstrip().startswith("[jarvis"):
        line = M.WAKE_FULL_RE.match(turns[-1][0].lstrip())
        if not line or not turns[-1][0].lstrip()[line.end():].strip():  # what he typed behind a stuck wake line is his
            return "", 0
    return " ".join(turns[-1][1]), turns[-1][2]


def said_verbatim(sentence, transcript, current=None):
    """F5e: did Jarvis's last turn before this prompt hold the proposal's sentence word for word (only blanks
    normalised)?"""
    s = _norm(sentence)
    return bool(s) and s in _norm(last_turn(transcript, current)[0])


_QUOTES = str.maketrans(dict.fromkeys("„“”«»", '"'))
_ENDING = ' "*_`'


def _spoken(s):
    """A sentence as it is compared with what Jarvis said: blanks joined, one kind of quotes, the final "Ano?" cut."""
    s = unicodedata.normalize("NFC", _norm(s)).translate(_QUOTES).rstrip(_ENDING)
    return s[:-len("Ano?")].rstrip(_ENDING) if s.endswith("Ano?") else s


def before_sentence(text, sentence):
    """What `text` holds before the proposal's sentence when it ENDS with it (word for word, "Ano?" may follow), else
    None."""
    t, s = _spoken(text), _spoken(sentence)
    if not s or not t.endswith(s):
        return None
    head = t[:-len(s)]
    # "rag chce …" is not said by "new-rag chce …"
    return None if head and (head[-1].isalnum() or head[-1] in "-_.~/") else head


def said_last(sentence, transcript, current=None):
    """F5g B1/B3: did Jarvis's last turn before this prompt END with the sentence? Then Lukáš's "ano" answers it and
    not another question behind it. Returns (said, ms of that turn's last text or 0)."""
    text, ms = last_turn(transcript, current)
    return before_sentence(text, sentence) is not None, ms


def said_within(sentence, transcript, current=None):
    """Did that turn hold the sentence anywhere, compared as `said_last` does? Then "he did not say it" is not true."""
    s = _spoken(sentence)
    return bool(s) and s in _spoken(last_turn(transcript, current)[0])


def heard(rec, sentence, transcript, current=None):
    """(how, ms): did Lukáš get the sentence as the last thing before this prompt? "said" = Jarvis's last turn ended with
    it; "asked" (F5g R5) = jarvis-d wrote it as the `jask` over that turn (`askedAt`), so the Ano stood under exactly
    these words whatever Jarvis said. A turn after the `jask` ends that. `later` (F9) is asked by jarvis-d alone, so Jarvis need
    not have said anything yet (the morning after his daily `/clear`). Else None."""
    said, ms = said_last(sentence, transcript, current)
    if said:
        return "said", ms
    at = J._int(rec.get("askedAt")) or 0
    return ("asked", at) if at and (0 if rec.get("kind") == "later" else 1) <= ms <= at else (None, ms)


def last_heard(rec, sentences, transcript, current=None):
    """F10 B: when Lukáš last got one of the sentences (ms, 0 = never): Jarvis's last turn held it, or a `jask` did.
    After a wake only the `jask` counts: what Jarvis wrote there alone he may never have seen."""
    text, ms = last_turn(transcript, current, woken=False)
    ms = ms if any(s and _spoken(s) in _spoken(text) for s in sentences) else 0
    return max(ms, J._int(rec.get("askedAt")) or 0)


class Hearing:
    """F10 B: what a bare "ano" may mean. `ended`: the proposals whose sentence Lukáš got last; `spoken`: these and the
    others whose sentence stood whole in that turn; `batch`: they are two or three messages, none high-impact, that very turn held them all and
    nothing else was asked between them, so one yes sends them all. `waiting` = 1: the yes is clear."""

    def __init__(self, mails, ops, M, prompt, transcript):
        text = unicodedata.normalize("NFC", _norm(last_turn(transcript, prompt)[0])).translate(_QUOTES)
        self.ended, by = set(), {}
        for r, sentences in [(r, [r.get("ask")]) for r in mails] + [(r, SENTENCES[r["kind"]](r)) for r in ops]:
            for s in {x for x in sentences if isinstance(x, str) and x}:
                by.setdefault(_spoken(s), set()).add(r["id"])
                if heard(r, s, transcript, prompt)[0]:
                    self.ended.add(r["id"])
        found, first = set(), len(text)
        for s in sorted(by, key=len, reverse=True):  # a sentence inside a longer one is not said by it
            at = re.search(r"(?<![\w./~-])" + re.escape(s), text) if s else None
            if at:
                found |= by[s]
                first = min(first, at.start())
                text = text[:at.start()] + "\0" * len(s) + text[at.end():]
        self.spoken = self.ended | found
        sends = {r["id"] for r in mails if not any(r.get(k) for k in ("answer", "askLong", "sensitive"))}
        self.batch = 1 < len(self.spoken) <= YES_MESSAGES and self.spoken <= sends and bool(self.ended) and \
            self.spoken == found and \
            all(len(ids) == 1 for ids in by.values() if ids & self.spoken) and \
            "?" not in text[first:].replace("Ano?", "")
        loose = [r for r in ops if not standing_kind(r)] + [r for r in mails if not M.answer_stands(r)]
        self.lone = len(loose) == 1
        # nothing was said whole: a proposal he has just been offered may still be what he means, so he hears why not
        self.fresh = {r["id"] for r in loose if not r.get("waits")}
        self.waiting = (1 if self.batch else len(self.spoken)) if self.ended else len(self.fresh)

    def refuses(self, rid, words):
        """Does his whole "ne" (`words`, folded) end this proposal?"""
        no = words.replace(rid.lower(), " ")
        if no != words:
            return is_no(no)
        if self.ended:
            return rid in self.spoken and is_no(no, True)
        return is_no(no) and (rid in self.fresh or self.lone and not re.fullmatch(r"ne\s*[.!]*", no.strip()))


# F5g B1: a whole "no" (on M.yes_fold), the id of the proposal may stand next to it
NO_RE = re.compile(r"(?:ne(?:\s*,?\s+(?:dekuj[iu]|diky|nechci|pockej))?|(?:ne\s*,?\s+)?"
                   r"(?:zahod|zrus|nech|neposilej|neschvaluj|zamitni|odmitni)(?:\s+(?:to|je|ji))?)\s*[.!]*")
NO_WORDS = frozenset("ne nech stop nechci neposilej neodesilej neposilat nedelej zapomen zrus zrusit zahod".split())
NO_BESIDE = frozenset("to toho tu ten ty je ji na nic byt radsi radeji zatim ted jeste uz vlastne jo tak prosim dekuju dekuji diky obe "
                      "vsechno vsechny navrh navrhy zpravu zpravy jarvisi".split())


def is_no(words, heard=False):
    """Is the whole prompt (on M.yes_fold, without the id) a no? `heard`: he got the sentence last, so any short refusal is
    meant for it ("ne, nech to být", "radši ne"): a refusal only drops a proposal, it is read more widely than a yes."""
    no = words.strip(" ,:\t\n")
    if NO_RE.fullmatch(no):
        return True
    said = re.findall(r"\w+", no)
    if not heard or not said or "?" in no or len(said) > 12 or re.search(r"(?<!\w)[mx]-\d{8}t", no):
        return False
    if said[0] == "ne":
        return not re.search(r"(?<!\w)(?:(?:po|ode)sl(?:i|ete|e)|schval|zadej|vyrid)(?!\w)", no)  # "ne, ale pošli to"
    return not NO_WORDS.isdisjoint(said) and NO_WORDS | NO_BESIDE >= set(said)


def heard_any(rec, transcript, current=None):
    """`heard` for the sentences of the proposal's kind (SENTENCES): (the sentence, how, ms), (None, None, 0) for none."""
    for s in SENTENCES.get(rec["kind"], lambda r: [])(rec):
        how, ms = heard(rec, s, transcript, current) if isinstance(s, str) and s else (None, 0)
        if how:
            return s, how, ms
    return None, None, 0


def standing_kind(rec):
    """An `approve` of F5g B1 (it stands with its dialog) or a `goal`; an `approve` written before F5g has no `hotUntil`
    and lives as the other proposals do."""
    return rec["kind"] in STANDS and rec.get("hotUntil") is not None


def is_hot(rec, now):
    return not standing_kind(rec) or now < J._int(rec["hotUntil"])


def switch_order(prompt, sessions=None, accounts=None):
    """F5f K1: {"names": [the sessions], "limited": bool, "to": the account} when the WHOLE prompt (stripped, NFC,
    blanks joined) is one order "[Jarvisi,] <verb> <targets> na <account>[.!]", "prosím" allowed anywhere between the
    words, else None (a proposal). <verb> is one of SWITCH_VERBS; <targets> is exactly one of SWITCH_LIMITED, or names
    joined by "," or " a " (any case), none of them one of SWITCH_NOT_NAMES, each the exact name, alias or short name
    (any case) of exactly one session of `sessions` (jarvis-d's status), and in a list of two or more each a whole
    tmux name or one holding a character of SWITCH_LISTED (M1); <account> is an account of `accounts` (slug
    or e-mail, any case) or one of SWITCH_ACCOUNT_WORDS. One line of SWITCH_CHARS only. K5: "to" is the account as
    `accounts` spells it, or SWITCH_ANY_ACCOUNT."""
    if not isinstance(prompt, str):
        return None
    s = unicodedata.normalize("NFC", prompt).strip()
    if len(s.splitlines()) != 1:
        return None
    s = " ".join(s.split())
    if not SWITCH_CHARS.fullmatch(s):
        return None
    s = re.sub(r"[.!]$", "", s)
    s = re.sub(r"^jarvisi, ", "", s, flags=re.IGNORECASE)
    s = " ".join(re.sub(r",?\s*(?<![^\s,])prosím(?![^\s,]),?", " ", s, flags=re.IGNORECASE).split())
    m = re.fullmatch(r"(\S+) (.+) na (.+)", s, flags=re.IGNORECASE)  # the last " na " starts the account
    if not m or m.group(1).lower() not in SWITCH_VERBS:
        return None
    targets, account = m.group(2), m.group(3)
    if account.lower() in SWITCH_ACCOUNT_WORDS:
        to = SWITCH_ANY_ACCOUNT
    else:
        hits = [a for a in accounts or () if isinstance(a, str) and a.lower() == account.lower()]
        if len(hits) != 1:
            return None  # no account of this box (or two that differ only in case): a proposal
        to = hits[0]
    if targets.lower() in SWITCH_LIMITED:
        return {"names": [], "limited": True, "to": to}
    sessions = sessions if isinstance(sessions, dict) else {}
    names = []
    parts = re.split(r"\s*,\s*|\s+a\s+", targets, flags=re.IGNORECASE)
    for t in parts:
        if t.lower() in SWITCH_NOT_NAMES:
            return None  # L2: a word of the sentence, not surely a name: a proposal
        if len(parts) > 1 and not SWITCH_LISTED.search(t) and t.lower() not in {n.lower() for n in sessions}:
            return None  # M1: a listed name of letters only, not surely a name: a proposal
        hits = [n for n, v in sessions.items() if t and isinstance(v, dict) and t.lower() in
                {k.lower() for k in (n, v.get("alias"), v.get("short")) if isinstance(k, str)}]
        if len(hits) != 1:
            return None  # an unknown, ambiguous or empty name: a proposal
        if hits[0] not in names:
            names.append(hits[0])
    return {"names": sorted(names), "limited": False, "to": to}


def intents(prompt, sessions=None, accounts=None):
    """{closeIntent, openIntent, reopenIntent, limitedIntent, switchIntent, switchLimited}: booleans for the hook's
    last-prompt record (never the text), with `switchNamed` (the order's sessions, names only), `switchTo` (its
    account, K5) and `optionNumbers`.
    `sessions` and `accounts` are what a switch order may name (K1)."""
    d = {k: bool(r.search(prompt)) for k, r in INTENT.items()} if isinstance(prompt, str) else \
        {k: False for k in INTENT}
    order = switch_order(prompt, sessions, accounts)
    d["switchIntent"] = order is not None
    d["switchNamed"] = order["names"] if order else []
    d["switchLimited"] = bool(order and order["limited"])
    d["switchTo"] = order["to"] if order else None
    d["optionNumbers"] = option_numbers(prompt)
    return d


def daemon_fold(env):
    """jarvis-d's fold of the events as it last wrote it (read only): the event of a dialog that stands for hours may
    be rotated out of the events file."""
    d = J.read_json(env.path("d-state.json"))
    return J.Fold(d.get("fold") if isinstance(d, dict) else None)


def scrubbed_env(environ):
    e = {k: v for k, v in environ.items() if k not in SCRUB_ENV}
    e.setdefault("PATH", os.environ.get("PATH", "/usr/bin:/bin"))
    return e


def new_id(ms):
    t = datetime.datetime.fromtimestamp(ms / 1000, datetime.timezone.utc).strftime("%Y%m%dT%H%M%S")
    return f"x-{t}-{secrets.token_hex(4)}"


def plural_cz(n, one, few, many):
    return J.plural(n, one, few, many)


# ---------------------------------------------------------------------------------------------------------- names

def sanitize(name):
    """TmuxNameParser.sanitize: tmux rewrites `.` and `:` itself, so the name we keep is the one tmux will hold."""
    return name.replace(".", "_").replace(":", "_")


def new_name(name):
    """TmuxNameParser.newName: a name we make up holds no `#` that tmux takes as a format when restore.sh starts it."""
    return re.sub(r"#(?=[(#,{}DFHIPSTWh])", "_", sanitize(name))


def build_name(folder, alias="", yolo=True, server=SERVER):
    """TmuxNameParser.build: claude-<server>-<folder basename>[-yolo][--<alias>], only the folder part is ever cut."""
    part = folder.rstrip("/").rsplit("/", 1)[-1] or folder
    suffix = ("-yolo" if yolo else "") + (("--" + alias.replace(" ", "-")) if alias.strip() else "")
    prefix = f"claude-{server}-"
    budget = 64 - len(prefix) - len(suffix)
    if 1 <= budget < len(part):
        part = part[:budget]
    return new_name(prefix + part + suffix)


def fresh_name(folder, alias, taken, yolo=True, server=SERVER):
    """ClaudeConfig.freshTmuxSessionName: the usual name, else the first free `-2`, `-3`, … before the tail, so the
    app's parser still reads the mode and the alias back."""
    base = build_name(folder, alias, yolo, server)
    if base not in taken:
        return base
    tail = build_name("x", alias, yolo, server)[len(build_name("x", "", False, server)):]
    stem = base[:-len(tail)] if tail and base.endswith(tail) else base
    i = 2
    while f"{stem}-{i}{tail}" in taken:
        i += 1
    return f"{stem}-{i}{tail}"


def high_impact(name):
    import jarvismail as M
    return bool(M.HIGH_IMPACT.search(name or ""))


# ---------------------------------------------------------------------------------------------------------- policy

def normalize(p):
    """RemotePath.normalize: trim, collapse `//`, drop a trailing `/` (blank = `~`)."""
    t = (p or "").strip()
    if not t:
        return "~"
    t = re.sub(r"/{2,}", "/", t).rstrip("/")
    return t or "/"


def canonical_folder(folder, home):
    """canonicalPolicyFolder: `~` or `~/rel` under home, an absolute path otherwise, relative = home-relative."""
    p = normalize(folder)
    while p.startswith("./"):
        p = p[2:]
    if p == ".":
        return "~"
    h = normalize(home) if home else None
    h = h if h and h.startswith("/") and h != "/" else None
    if p.startswith("~"):
        return p
    if h and p == h:
        return "~"
    if h and p.startswith(h + "/"):
        return "~" + p[len(h):]
    if p.startswith("/"):
        return p
    return "~/" + p


def covers(key, folder):
    """policyCoversFolder: the folder itself and everything under it, never a sibling with the same prefix; a rule on
    `~` or `/` covers only that folder."""
    return key == folder or (key not in ("~", "/") and folder.startswith(key + "/"))


def policy_for(env, folder):
    """(stored key, {defaultAccountSlug, allowedAccountSlugs}) of the most specific rule covering `folder` (an absolute
    path), or (None, {}). FolderPolicyStorage.get with ROW_ORDER: longest canonical key, the canonical spelling first,
    then the stored text."""
    d = J.read_json(os.path.join(env.cr, "folder-policies.json"), {}) or {}
    if not isinstance(d, dict):
        return None, {}
    target = canonical_folder(folder, env.home)
    rows = []
    for key, pol in d.items():
        if not isinstance(key, str) or not isinstance(pol, dict):
            continue
        # the server file is keyed by folder alone (the app writes this server's rules); an app-side `<id>::` prefix
        # is dropped the same way
        k = key.split("::", 1)[1] if "::" in key else key
        can = canonical_folder(k, env.home)
        if covers(can, target):
            rows.append((k, can, pol))
    if not rows:
        return None, {}
    rows.sort(key=lambda r: (-len(r[1]), 0 if r[0] == r[1] else 1, r[0]))
    k, _, pol = rows[0]
    allowed = [a for a in pol.get("allowedAccountSlugs") or [] if isinstance(a, str)]
    dflt = pol.get("defaultAccountSlug") if isinstance(pol.get("defaultAccountSlug"), str) else None
    return k, {"defaultAccountSlug": dflt, "allowedAccountSlugs": allowed}


def accounts(env):
    """Every account, in the app's order: `default` (~/.claude) first, then ~/.claude-remote/accounts/*."""
    out = ["default"]
    try:
        out += sorted(n for n in os.listdir(os.path.join(env.cr, "accounts"))
                      if not n.startswith(".") and os.path.isdir(os.path.join(env.cr, "accounts", n)))
    except OSError:
        pass
    return out


def account_dir(env, slug):
    return os.path.join(env.home, ".claude") if slug in (None, "", "default") else os.path.join(env.cr, "accounts", slug)


def logged_in(env, slug):
    """Whether the account has a credentials file. Only its size is looked at (`test -s`), never its content."""
    try:
        return os.path.getsize(os.path.join(account_dir(env, slug), ".credentials.json")) > 0
    except OSError:
        return False


def usage_of(env, slug, now, usage=None):
    """{fiveHour, sevenDay, known, ok, why}: unknown (no cache or older than 15 min) counts as usable, said aloud."""
    u = (usage if usage is not None else J.read_usage(env, now)).get(slug or "default") or {}
    age = u.get("ageS")
    known = bool(u) and age is not None and age <= USAGE_STALE_S
    five, seven = u.get("fiveHour"), u.get("sevenDay")
    why = None
    if known:
        if isinstance(seven, (int, float)) and seven >= SEVEN_DAY_MAX:
            why = f"má vyčerpaný týden ({round(seven)} %)"
        elif isinstance(five, (int, float)) and five >= FIVE_HOUR_MAX:
            why = f"má vyčerpaných 5 hodin ({round(five)} %)"
    return {"fiveHour": five if known else None, "sevenDay": seven if known else None, "known": known,
            "ok": why is None, "why": why}


def usage_cz(u):
    if not u["known"]:
        return "čerpání neznámé"
    f = "?" if u["fiveHour"] is None else f"{round(u['fiveHour'])} %"
    s = "?" if u["sevenDay"] is None else f"{round(u['sevenDay'])} %"
    return f"5 h {f}, týden {s}"


def pick_account(env, folder, now, usage=None):
    """The account a new session in `folder` starts on (ClaudeAccount: allowedAccountsFor / defaultAccountFor):
    {account, policyDefault, allowed, policyKey, usage, ok, alternative, why}.
    `account` is the candidate (the policy's default when offerable, else the first offerable); `ok` = it is logged in
    and under the limits; else `alternative` = the allowed one with the lowest load (week weight 2, 5 h weight 1), or
    None: then Lukáš is asked, the policy is never crossed silently."""
    usage = usage if usage is not None else J.read_usage(env, now)
    every = accounts(env)
    key, pol = policy_for(env, folder)
    allow = [a for a in every if a in pol.get("allowedAccountSlugs", [])]
    offer = allow or every
    dflt = pol.get("defaultAccountSlug")
    cand = dflt if dflt in offer else offer[0]

    def suit(a):
        if not logged_in(env, a):
            return {"ok": False, "why": "není přihlášený", "known": False, "fiveHour": None, "sevenDay": None}
        return usage_of(env, a, now, usage)
    cu = suit(cand)
    alt = None
    if not cu["ok"]:
        best = None
        for a in offer:
            if a == cand:
                continue
            u = suit(a)
            if not u["ok"]:
                continue
            load = 2 * (u["sevenDay"] or 0) + (u["fiveHour"] or 0)
            if best is None or load < best[0]:
                best = (load, a)
        alt = best[1] if best else None
    return {"account": cand, "policyDefault": dflt, "allowed": allow, "policyKey": key, "usage": cu,
            "ok": cu["ok"], "alternative": alt, "why": cu.get("why")}


# ---------------------------------------------------------------------------------------------------------- switch (F5f C4)

# the rotation rule of `vyber-ucet.py` (Lukáš 2026-11-19): an account at or over these is never a target. One pair for
# the whole switch (Lukáš's 93 % weekly stop is looser; the stricter one holds)
SWITCH_5H_MAX = 80
SWITCH_7D_MAX = 90
# usage younger than this may move a session at once; older (up to SWITCH_DATA_S) only as a proposal; older still
# counts as no data (vyber-ucet's 2 h)
SWITCH_FRESH_S = USAGE_STALE_S
SWITCH_DATA_S = 2 * 3600
PERSONAL_FILE = "personal-accounts"


def personal_accounts(env):
    """`<state>/personal-accounts`: one slug per line (`#` comments). Missing = nobody is personal (the lead creates
    it on the live box with Lukáš's consent)."""
    try:
        with open(env.path(PERSONAL_FILE), encoding="utf-8") as f:
            raw = f.read(16384)
    except OSError:
        return set()
    return {l.strip() for l in raw.splitlines() if l.strip() and not l.lstrip().startswith("#")}


def model_week(u, model):
    """The weekly use a session of `model` sees on an account: the account's week, or its model's scoped week when
    that is higher. An unknown model counts the highest scoped week (the stricter)."""
    seven = u.get("sevenDay")
    scoped = u.get("scopedModels") if isinstance(u.get("scopedModels"), dict) else {}
    m = (model or "").lower()
    hits = [v for k, v in scoped.items() if isinstance(v, (int, float)) and k and k in m] if m and m != "default" else []
    sc = max(hits) if hits else (u.get("scoped") if not m or m == "default" else None)
    vals = [v for v in (seven, sc) if isinstance(v, (int, float))]
    return max(vals) if vals else None


def account_row(env, slug, now, usage, model, personal, jarvis_slot, allowed):
    """{slug, grp, reset, fresh, data, five, week, personal, jarvis, inPolicy, why}: grp 0 = data under the limits,
    1 = no data, 2 = personal (outside its reset day), 3 = over a limit or not logged in (never a target)."""
    u = (usage or {}).get(slug) or {}
    age = u.get("ageS")
    data = bool(u) and age is not None and age <= SWITCH_DATA_S and isinstance(u.get("sevenDay"), (int, float))
    fresh = data and age <= SWITCH_FRESH_S
    five, week = (u.get("fiveHour"), model_week(u, model)) if data else (None, None)
    reset = (u.get("sevenDayResets") or "") if data else ""
    row = {"slug": slug, "fresh": fresh, "data": data, "five": five, "week": week, "reset": reset,
           "personal": slug in personal, "jarvis": slug == jarvis_slot,
           "inPolicy": not allowed or slug in allowed, "why": None}
    if not logged_in(env, slug):
        row.update(grp=3, why="není přihlášený")
    elif data and isinstance(five, (int, float)) and five >= SWITCH_5H_MAX:
        row.update(grp=3, why=f"má {round(five)} % za 5 h")
    elif data and isinstance(week, (int, float)) and week >= SWITCH_7D_MAX:
        row.update(grp=3, why=f"má {round(week)} % týdne")
    else:
        today = datetime.datetime.fromtimestamp(now / 1000, datetime.timezone.utc).strftime("%Y-%m-%d")
        row["grp"] = 2 if (row["personal"] and not (data and reset[:10] == today)) else (0 if data else 1)
    return row


def hned_why(row):
    """Why this target needs Lukáš's yes even when he asked (C4), or [] when it may move a session at once."""
    out = []
    if row["personal"]:
        out.append("osobní účet")
    if row["jarvis"]:
        out.append("na tomhle účtu běžím já")
    if not row["inPolicy"]:
        out.append("MIMO POLITIKU SLOŽKY")
    if not row["data"]:
        out.append("čerpání účtu neznám")
    elif not row["fresh"]:
        out.append("čerpání účtu je starší než 15 minut")
    return out


def pick_switch_account(env, folder, now, current, model=None, usage=None, jarvis_slot=None, personal=None):
    """F5f C4, the one place that picks the account a running session moves to. Candidates = the folder policy's
    allowed accounts (all accounts without a policy), never `current`; ordered like `vyber-ucet.py`: accounts with data
    under 80 % 5 h / 90 % 7 d (the session's model's scoped week counted) first, the nearest weekly reset first, then
    accounts without data, personal ones last (on their reset day they count as normal); over a limit = never.
    Among equals Jarvis's own account goes after the others. {account, row, rows, policyKey, allowed, hned: [why not]}."""
    usage = usage if usage is not None else J.read_usage(env, now)
    personal = personal_accounts(env) if personal is None else personal
    key, pol = policy_for(env, folder) if folder else (None, {})
    every = accounts(env)
    allowed = [a for a in every if a in pol.get("allowedAccountSlugs", [])]
    rows = [account_row(env, a, now, usage, model, personal, jarvis_slot, allowed)
            for a in (allowed or every) if a != current]
    rows.sort(key=lambda r: (r["grp"], r["jarvis"], r["reset"] or "~", r["slug"]))
    best = next((r for r in rows if r["grp"] < 3), None)
    return {"account": best["slug"] if best else None, "row": best, "rows": rows, "policyKey": key,
            "allowed": allowed, "hned": hned_why(best) if best else None}


def switch_policy(env, folder):
    """F5f S15, the same rule as the app's (A10): the folder policy for a switch, fail-closed. (key, allowed, None),
    `allowed` [] = no rule or a rule that allows every account; (None, None, why) when the file exists but is not read
    whole (unreadable, empty, no JSON object, a value that is no object, allowed accounts that are no list) or when
    none of the rule's allowed accounts exists on this box. A missing file = no policy."""
    try:
        with open(os.path.join(env.cr, "folder-policies.json"), "rb") as f:
            raw = f.read(1024 * 1024 + 1)
    except FileNotFoundError:
        return None, [], None
    except OSError:
        return None, None, "politiku složek nepřečtu"
    try:
        d = json.loads(raw.decode("utf-8")) if len(raw) <= 1024 * 1024 else None
    except ValueError:
        d = None
    if not isinstance(d, dict) or any(not isinstance(v, dict) or not isinstance(v.get("allowedAccountSlugs", []), list)
                                      for v in d.values()):
        return None, None, "politiku složek nepřečtu celou"
    key, pol = policy_for(env, folder) if folder else (None, {})
    want = pol.get("allowedAccountSlugs") or []
    allowed = [a for a in accounts(env) if a in want]
    if want and not allowed:
        return None, None, "žádný z povolených účtů složky na tomhle serveru není"
    return key, allowed, None


def slot_from_environ(env, environ):
    """The account a claude RUNS on, from its CLAUDE_CONFIG_DIR (C3): unset = `default`; a dir under accounts/ = its
    slug; ~/.claude = `default`; anything else (claude-local) = None. `environ` None = unknown = None too."""
    if not isinstance(environ, dict):
        return None
    cfg = (environ.get("CLAUDE_CONFIG_DIR") or "").strip()
    if not cfg:
        return "default"
    rp = os.path.realpath(cfg.rstrip("/"))
    if rp == os.path.realpath(os.path.join(env.home, ".claude")):
        return "default"
    if os.path.dirname(rp) == os.path.realpath(os.path.join(env.cr, "accounts")):
        return os.path.basename(rp)
    return None


def acct_say(slug):
    return J.account_short(None if slug in (None, "", "default") else slug)


def week_say(row):
    if not row or not isinstance(row.get("week"), (int, float)):
        return "čerpání neznámé"
    return f"{round(row['week'])} % týdne"


# ---------------------------------------------------------------------------------------------------------- projects

def _folders_in_json_list(path):
    d = J.read_json(path, [])
    out = []
    if isinstance(d, list):
        for x in d:
            if isinstance(x, dict) and isinstance(x.get("folder"), str):
                out.append(x["folder"])
    return out


def _expand(env, f):
    f = normalize(f)
    if f == "~":
        return env.home
    if f.startswith("~/"):
        return os.path.join(env.home, f[2:])
    if f.startswith("/"):
        return f
    return os.path.join(env.home, f)


def known_projects(env):
    """{absolute folder: name} where a session has been (R5 = 5b): the manifest, closed.jsonl and the folder
    policies. Only existing directories strictly under $HOME, never Jarvis's own folder; $HOME itself (named `~`, as
    the app names it: `claude-server-~-yolo…`) only when a session ran exactly there by the manifest or closed.jsonl
    (lead 2026-11-08), never by a policy key alone."""
    sess = _folders_in_json_list(os.path.join(env.cr, "sessions.json"))
    sess += _folders_in_json_list(os.path.join(env.cr, "sessions.restore.json"))
    for line in J.read_tail(os.path.join(env.cr, "closed.jsonl"), 256 * 1024):
        try:
            d = json.loads(line)
        except ValueError:
            continue
        if isinstance(d, dict):
            for k in ("cwd", "folder"):
                if isinstance(d.get(k), str):
                    sess.append(d[k])
    pol = J.read_json(os.path.join(env.cr, "folder-policies.json"), {}) or {}
    raw = [(f, True) for f in sess]
    if isinstance(pol, dict):
        raw += [(k.split("::", 1)[1] if "::" in k else k, False) for k in pol if isinstance(k, str)]
    home = os.path.realpath(env.home)
    banned = {os.path.join(home, "jarvis")}
    out = {}
    for f, from_session in raw:
        p = _expand(env, f)
        try:
            rp = os.path.realpath(p)
        except (OSError, ValueError):
            continue
        if rp == home and from_session:
            out[rp] = "~"
            continue
        if not rp.startswith(home + "/") or banned_folder(rp, banned) or not os.path.isdir(rp):
            continue
        out[rp] = os.path.basename(rp)
    return out


def banned_folder(rp, banned):
    """rev-f4 L6: Jarvis's own project and everything under it (a session there would load his CLAUDE.md and gate)."""
    return any(rp == b or rp.startswith(b + "/") for b in banned)


def project_label(env, folder):
    """`~` for $HOME, else the folder's name: what the app puts in the tmux name and what Jarvis says."""
    return "~" if os.path.realpath(folder) == os.path.realpath(env.home) else os.path.basename(folder)


def resolve_project(env, q):
    """(absolute folder, None) or (None, reason). A path (with `/` or `~`) must be a known project exactly; a word
    matches a known project's folder name (any case, `.` = `_`)."""
    known = known_projects(env)
    q = (q or "").strip()
    if not q:
        return None, "chybí projekt"
    if "/" in q or q.startswith("~"):
        rp = os.path.realpath(_expand(env, q))
        if rp in known:
            return rp, None
        return None, f"„{J.safe_name(q, 80)}“ není známý projekt (otevírám jen složky, kde už nějaká session byla; nový projekt založí --new)"
    if q == "~":
        rp = os.path.realpath(env.home)
        return (rp, None) if rp in known else (None, "domovská složka ~ není známý projekt (žádná session tam neběžela)")
    want = sanitize(q).lower()
    hits = sorted(f for f, b in known.items() if sanitize(b).lower() == want)
    if len(hits) == 1:
        return hits[0], None
    if len(hits) > 1:
        return None, f"„{J.safe_name(q)}“ je víc složek: " + ", ".join("~/" + os.path.relpath(h, os.path.realpath(env.home)) for h in hits) + "; řekni cestu"
    near = sorted({b for b in known.values() if want in b.lower()})[:8]
    return None, (f"„{J.safe_name(q)}“ není známý projekt" + (f" (myslíš: {', '.join(near)}?)" if near else "")
                  + "; otevírám jen složky, kde už nějaká session byla; nový projekt založí --new")


NEW_PROJECT_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,39}")


def new_project(env, q):
    """(absolute folder, None) or (None, reason) for `open --new`: a folder directly in $HOME that is not there yet, or
    is there and empty (an open that failed after the mkdir). Anything with files in it, a link, a path deeper or
    elsewhere is refused: this way in never reaches a folder no session has been in (R5 = 5b). Creates nothing."""
    q = normalize(q)
    home = os.path.realpath(env.home)
    for pre in ("~/", home + "/", env.home.rstrip("/") + "/"):
        if q.startswith(pre):
            q = q[len(pre):]
            break
    if not NEW_PROJECT_RE.fullmatch(q):
        return None, (f"nová složka „{J.safe_name(q, 80)}“ nejde: zakládám ji jen přímo v domovské složce a jméno má "
                      "písmena bez háčků, číslice, - a _, nejvýš 40 znaků")
    try:
        entries = os.listdir(home)
    except OSError:
        return None, "domovskou složku nejde přečíst"
    # any case: ~/Rag next to ~/rag would be two projects one word names
    same = next((e for e in entries if sanitize(e).lower() == q.lower()), None)
    if q.lower() == "jarvis":
        return None, "složka jarvis je moje, tam session neotevírám"
    if same is None:
        return os.path.join(home, q), None
    path = os.path.join(home, same)
    if path in known_projects(env):
        return None, f"projekt {J.safe_name(same)} už existuje, otevři ho bez --new"
    if same == q and _empty_dir(path):
        return path, None
    return None, f"~/{J.safe_name(same)} už existuje a session v ní ještě nebyla; první session v ní otevři v aplikaci"


def _empty_dir(path):
    try:
        return not os.path.islink(path) and os.path.isdir(path) and not os.listdir(path)
    except OSError:
        return False


def make_project(env, folder):
    """Create the folder of an approved `open --new`; checked again, the yes may be minutes old.
    True = made now, False = an empty one was there. Raises Refused."""
    path, why = new_project(env, folder)
    if why:
        raise Refused(why)
    try:
        if os.path.isdir(path):
            return False
        os.mkdir(path)
        os.chmod(path, 0o755)  # the CLI runs with umask 077, a project folder is an ordinary one
        return True
    except OSError as e:
        raise Refused(f"složku ~/{os.path.basename(path)} se nepodařilo založit ({type(e).__name__})")


def named_projects(env, prompt):
    """Known projects whose folder name the prompt names as a whole word (any case). Folders, never the text."""
    low = prompt.lower()
    out = []
    for f, b in known_projects(env).items():
        if len(b) >= 3 and re.search(r"(?<![\w-])" + re.escape(b.lower()) + r"(?![\w-])", low):
            out.append(f)
    return sorted(out)[:20]


def named_closed(env, prompt):
    """Names in closed.jsonl (the last 50) the prompt names by their exact name, alias or short name."""
    low = prompt.lower()
    out = set()
    for c in J.read_closed(env, 50):
        n = c["name"]
        _, alias, _ = J.parse_name(n)
        for key in {n, alias, J.short_name(n)}:
            if key and len(key) >= 3 and re.search(r"(?<![\w-])" + re.escape(key.lower()) + r"(?![\w-])", low):
                out.add(n)
                break
    return sorted(out)[:20]


# ---------------------------------------------------------------------------------------------------------- facts

def parse_facts(out):
    """`cr-session facts` -> ({key: [values]}, token, complete)."""
    facts, token, end = {}, None, False
    for line in (out or "").splitlines():
        p = line.split()
        if not p:
            continue
        if p[0] == "FACT" and len(p) >= 3:
            facts[p[1]] = p[2:]
        elif p[0] == "TOKEN" and len(p) == 2:
            token = p[1]
        elif p[0] == "__CR_FACTS_END__":
            end = True
    return facts, token, end


def _f(facts, key, i, default="-"):
    v = facts.get(key) or []
    return v[i] if len(v) > i else default


def cr_blocks(facts):
    """The same verdict as cr-session's own `cr_blocks` awk: what `close` refuses without --force."""
    if _f(facts, "alive", 0, "0") == "0":
        return []
    out = []
    st, ev, age, bg = _f(facts, "status", 0), _f(facts, "event", 0), _f(facts, "event", 1), _f(facts, "event", 2, "0")
    young = age.isdigit() and int(age) < EVENT_YOUNG_S

    def add(c):
        if c not in out:
            out.append(c)
    if st == "busy":
        add("BUSY")
    if st == "waiting":
        add("WAITING")
    if st in ("", "-") and young:
        if ev == "work":
            add("BUSY")
        if ev in ("ask", "perm"):
            add("WAITING")
    if ev == "stop" and bg == "1" and young:
        add("BACKGROUND")
    if _f(facts, "draft", 0) == "1":
        add("DRAFT")
    c0 = _f(facts, "clients", 0, "0")
    if c0.isdigit() and int(c0) > 0 and _f(facts, "clients", 1) != "0":
        add("VIEWER")
    p0 = _f(facts, "procs", 0, "0")
    if p0.isdigit() and int(p0) > 0:
        add("PROCESSES")
    return out


def _n(v):
    return int(v) if isinstance(v, str) and v.isdigit() else None


def facts_report(facts, extra_blocks=()):
    """{alive, blocks: [code], block: [cz], warn: [cz], info: [cz], restorable, dirty, sentence_bits} in Czech."""
    alive = _f(facts, "alive", 0, "0") == "1"
    blocks = cr_blocks(facts) + [b for b in extra_blocks if b]
    block_cz = []
    for b in blocks:
        t = BLOCK_CZ.get(b, b)
        if b == "PROCESSES":
            names = _f(facts, "procs", 1)
            if names not in ("-", ""):
                t += f" ({J.safe_name(names, 60)})"
        block_cz.append(t)
    warn, info = [], []
    dirty, ahead, stash = _n(_f(facts, "git", 0)), _n(_f(facts, "git", 1)), _n(_f(facts, "git", 2))
    if dirty:
        warn.append(f"{dirty} {plural_cz(dirty, 'necommitnutý soubor', 'necommitnuté soubory', 'necommitnutých souborů')}")
    if ahead:
        warn.append(f"{ahead} {plural_cz(ahead, 'nepushnutý commit', 'nepushnuté commity', 'nepushnutých commitů')}")
    if stash:
        warn.append(f"{stash} {plural_cz(stash, 'stash', 'stashe', 'stashů')}")
    age = _n(_f(facts, "event", 1))
    if age is not None and age < RECENT_ACTIVITY_S:
        warn.append(f"naposledy aktivní před {J.minutes_cz(age * 1000)}")
    tr = _f(facts, "transcript", 0)
    if tr == "1":
        info.append("konverzace se neztratí, jde vrátit")
    elif tr == "0":
        warn.append("konverzaci nenacházím, nepůjde vrátit")
    elif alive:
        info.append("claude v ní neběží")
    return {"alive": alive, "blocks": blocks, "block": block_cz, "warn": warn, "info": info,
            "restorable": tr == "1", "dirty": dirty}


def close_question(short, rep):
    """The one sentence Jarvis asks with (§15.6): „Zavřít pdf-sloupce? Má 3 necommitnuté soubory, konverzaci si
    pamatuju.“"""
    bits = []
    if rep["block"]:
        bits.append("pozor, " + " a ".join(rep["block"]))
    if rep["warn"]:
        bits.append("má " + ", ".join(rep["warn"]) if not rep["warn"][0].startswith(("naposledy", "konverzaci"))
                    else ", ".join(rep["warn"]))
    bits.append("konverzaci si pamatuju" if rep["restorable"] else "konverzaci si nepamatuju")
    s = ", ".join(bits)
    return f"Zavřít {short}? {s[0].upper() + s[1:]}."


# ---------------------------------------------------------------------------------------------------------- cr-session

class CrSession:
    """The one door to the server path. `run` is a seam for tests (an atrapa script in a temp HOME is the default
    there too: it is the real subprocess path, only the script is fake)."""

    def __init__(self, env, run=None):
        self.env = env
        self.path = env.environ.get("JARVIS_CR_SESSION") or os.path.join(env.cr, "bin", "cr-session")
        self._run = run

    def call(self, *args, timeout=60):
        if self._run is not None:
            return self._run(list(args))
        e = scrubbed_env(self.env.environ)
        e.setdefault("HOME", self.env.home)
        try:
            p = subprocess.run([self.path, *args], capture_output=True, text=True, timeout=timeout, env=e,
                               stdin=subprocess.DEVNULL)
        except subprocess.TimeoutExpired:
            return 124, ""
        except OSError as ex:
            return 127, str(ex)
        return p.returncode, p.stdout

    def check(self):
        """None, or why cr-session cannot be used (missing, or older than CR_SESSION_MIN)."""
        if self._run is None and not os.access(self.path, os.X_OK):
            return "chybí ~/.claude-remote/bin/cr-session: připoj aplikaci k serveru, ať ho doinstaluje"
        rc, out = self.call("version", timeout=5)
        v = (out or "").strip().splitlines()[0].strip() if (out or "").strip() else ""
        m = re.fullmatch(r"cr-session v([0-9]{1,6})", v)
        if rc != 0 or not m or int(m.group(1)) < CR_SESSION_MIN:
            return (f"cr-session má jinou verzi ({J.safe_name(v, 30) or 'neznámou'}), potřebuji aspoň v{CR_SESSION_MIN}: "
                    f"aktualizuj aplikaci a připoj ji k serveru")
        return None

    def facts(self, name):
        rc, out = self.call("facts", name, timeout=12)
        f, tok, end = parse_facts(out)
        return f, tok, end


# ---------------------------------------------------------------------------------------------------------- store

class Ops:
    def __init__(self, env, mail=None, cr=None, spawn=None):
        import jarvismail as M
        self.env = env
        self.M = M
        self.mail = mail or M.Mail(env)
        self.cr = cr or CrSession(env)
        self.spawn = spawn or self._spawn
        self.dir = env.path("ops")

    # ------------------------------------------------------------------ files

    def ensure(self):
        os.makedirs(self.dir, mode=0o700, exist_ok=True)

    @contextlib.contextmanager
    def lock(self):
        self.ensure()
        with open(os.path.join(self.dir, "ops.lock"), "a+") as f:
            fcntl.flock(f.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(f.fileno(), fcntl.LOCK_UN)

    def all(self):
        d = J.read_json(os.path.join(self.dir, "proposals.json"), [])
        return [r for r in d if isinstance(r, dict) and ID_RE.fullmatch(str(r.get("id"))) and r.get("kind") in KINDS
                and r.get("state") in STATES] if isinstance(d, list) else []

    def get(self, xid):
        return next((r for r in self.all() if r["id"] == xid), None)

    def _save(self, recs, now):
        keep = [r for r in recs if r["state"] not in FINAL or now - J._int(r.get("updatedAt") or 0) < KEEP_FINAL_MS]
        J.atomic_write(os.path.join(self.dir, "proposals.json"), json.dumps(keep, ensure_ascii=False))

    def put(self, rec):
        """Under lock()."""
        recs = [r for r in self.all() if r["id"] != rec["id"]] + [rec]
        self._save(recs, J._int(rec.get("updatedAt")) or self.env.now_ms())

    def log(self, ev, **kw):
        """Under lock()."""
        p = os.path.join(self.dir, "ledger.jsonl")
        try:
            if os.path.getsize(p) > LEDGER_MAX:
                keep = J.read_tail(p, LEDGER_MAX // 2)
                J.atomic_write(p, "".join(l + "\n" for l in keep))
        except OSError:
            pass
        d = dict({"at": self.env.now_ms(), "ev": ev}, **{k: v for k, v in kw.items() if v is not None})
        fd = os.open(p, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
        try:
            os.write(fd, (json.dumps(d, ensure_ascii=False) + "\n").encode("utf-8"))
        finally:
            os.close(fd)

    def ledger(self, since_ms=0, max_bytes=1024 * 1024):
        out = []
        for line in J.read_tail(os.path.join(self.dir, "ledger.jsonl"), max_bytes):
            try:
                d = json.loads(line)
            except ValueError:
                continue
            if isinstance(d, dict) and J._int(d.get("at")) and d["at"] > since_ms:
                out.append(d)
        return out

    def transition(self, rec, state, ev=None, **kw):
        """Under lock()."""
        rec.update(state=state, updatedAt=self.env.now_ms(), **{k: v for k, v in kw.items() if v is not None})
        self.put(rec)
        self.log(ev or state, id=rec["id"], kind=rec["kind"], target=rec.get("target"), **kw)

    # ------------------------------------------------------------------ who

    def caller(self, now):
        """'jarvis' (his own pane, a fresh prompt of Lukáš's), 'lukas' (his shell: no Claude session), else Refused."""
        me = J.read_self(self.env)
        name, why = self.mail.caller_session()
        if not why and me and name == me:
            lp = self.mail.last_prompt() or {}
            at = J._int(lp.get("at"))
            if not lp.get("id") or not at or not (-60000 <= now - at <= PROMPT_FRESH_MS):
                # F5c: after a wake Jarvis may PROPOSE (the wake record has no named project or session and no intent,
                # so cr-sessions turns everything into a proposal that waits for Lukáš's "ano")
                if not self.mail.wake_prompt(now):
                    raise Refused("chybí čerstvý Lukášův pokyn (do 10 minut); zeptej se ho")
            return "jarvis"
        if not self.env.environ.get("CLAUDECODE"):
            return "lukas"
        raise Refused("otevírat a zavírat sessions smí jen Jarvis na Lukášův pokyn, nebo Lukáš ze svého shellu")

    def off(self):
        return os.path.exists(self.env.path("off"))

    def precheck(self):
        if self.off():
            raise Refused("Jarvis je vypnutý (~/.claude-remote/jarvis/off); zapne ho Lukáš: cr-mail on")
        why = self.cr.check()
        if why:
            raise Refused(why)

    def per_prompt(self, prompt_id, now):
        if not prompt_id:
            return
        if self.M.WAKE_RE.fullmatch(prompt_id):
            if self.mail.wake_proposals(prompt_id, now) >= self.M.WAKE_PROPOSALS:
                raise Refused("po probuzení nejvýš jeden návrh; další až po Lukášově odpovědi")
            return
        n = len({e.get("id") for e in self.ledger(now - 2 * PROMPT_FRESH_MS) if e.get("prompt") == prompt_id
                 and e.get("ev") in ("proposed", "approved")})
        if n >= PER_PROMPT:
            raise Refused(f"na jeden Lukášův pokyn nejvýš {PER_PROMPT} akce se sessions")

    def close_targets(self, prompt_id):
        """How many sessions the closes of this prompt already cover (proposed, approved, run): M1."""
        if not prompt_id:
            return 0
        return sum(len(r.get("targets") or []) for r in self.all()
                   if r["kind"] == "close" and r.get("prompt") == prompt_id and r["state"] not in ("dropped", "rejected", "expired"))

    def switch_targets(self, prompt_id):
        """How many sessions the switches of this prompt already cover (proposed, approved, run): S2, like M1."""
        if not prompt_id:
            return 0
        return sum(len(r.get("targets") or []) for r in self.all()
                   if r["kind"] == "switch" and r.get("prompt") == prompt_id
                   and r["state"] not in ("dropped", "rejected", "expired"))

    def closes_today(self, now):
        lt = time.localtime(now / 1000)
        midnight = int(time.mktime((lt.tm_year, lt.tm_mon, lt.tm_mday, 0, 0, 0, 0, 0, -1)) * 1000)
        # a reservation (`closing`, written under the lock before cr-session runs) counts as a close: an attempt that
        # failed afterwards still used its slot (conservative), and two runners never both see 19
        return len({(e.get("id"), e.get("name")) for e in self.ledger(midnight, 4 * 1024 * 1024)
                    if e.get("ev") in ("closing", "closed") and e.get("by") == "jarvis"})

    # ------------------------------------------------------------------ sessions

    def sessions(self, now):
        import jarviswatch as JW
        return JW.sessions_now(self.env, now)

    def resolve(self, q, sessions):
        """(name, None) or (None, reason): an exact name, alias or short name; close misses are offered, never chosen."""
        hits = [q] if q in sessions else []
        for key in ("alias", "short"):
            if not hits:
                hits = [n for n, s in sessions.items() if isinstance(s, dict) and s.get(key) == q]
        if not hits:
            near = sorted(n for n in sessions if q and q in n)[:6]
            return None, f"žádná session přesně „{J.safe_name(q)}“" + (f" (myslíš: {', '.join(near)}?)" if near else "")
        if len(hits) > 1:
            return None, f"„{J.safe_name(q)}“ je nejednoznačné: " + ", ".join(sorted(hits)[:6])
        return hits[0], None

    def extra_blocks(self, name):
        """Our own BLOKs (§15.6): an open task of Jarvis's for the session, or mail to it without a reply."""
        out = []
        try:
            import cr_task
            if any(t["state"] == "open" and t.get("to") == name for t in cr_task.fold(cr_task.read_events(self.env)).values()):
                out.append("TASK")
        except Exception:  # noqa: BLE001  unreadable = unknown, and the cr-session facts still decide the rest
            pass
        if any(r.get("to") == name and r["state"] in ("queued", "delivering", "delivered", "uncertain")
               for r in self.mail.all()):
            out.append("MAIL")
        return out

    def check_close(self, name):
        """(report dict, facts, token). Raises Refused for names Jarvis never closes."""
        if not name.startswith(J.SERVER_PREFIX):
            raise Refused(f"{J.safe_name(name, 80)} není claude-server-* session")
        if name == J.read_self(self.env):
            raise Refused("sám sebe nezavírám")
        if high_impact(name):
            raise Refused(f"{J.short_name(name)} je PROD/DB-/deploy/Proxmox session, tu nikdy nezavírám")
        facts, token, end = self.cr.facts(name)
        if not end or not token:
            raise Refused("cr-session facts neodpověděl celý; zkus to za chvíli znovu")
        rep = facts_report(facts, self.extra_blocks(name))
        if not rep["alive"]:
            raise Refused(f"{J.short_name(name)} v tmux neběží")
        rep["name"], rep["short"] = name, J.short_name(name)
        rep["hash"] = token.split(".", 1)[1] if "." in token else token
        rep["question"] = close_question(rep["short"], rep)
        return rep, facts, token

    # ------------------------------------------------------------------ proposals

    def propose(self, kind, target, title, detail, args, prompt_id, now, targets=None, check=None, say=None):
        """`say`: the question Jarvis reads out, when it is not the title (his "ano" answers it, SENTENCES)."""
        if kind not in SENTENCES:
            raise Refused(f"pro návrh {kind} není určeno, kterou větu Lukáš schvaluje")
        rec = {"v": 1, "id": new_id(now), "kind": kind, "target": target, "targets": targets or [target],
               "title": title, "detail": detail, "created": now, "expires": now + PROPOSAL_MS, "state": "proposed",
               "prompt": prompt_id, "args": args, "updatedAt": now, "result": None}
        if say:
            rec["say"] = say
        if kind in STANDS:
            rec.update(expires=now + STANDS[kind], hotUntil=now + HOT_MS, saidAt=None, checkedAt=now)
        with self.lock():
            same = []
            if check:
                check()  # a cap that must hold under the lock that writes (F5f V6)
            if kind == "approve":
                old = [r for r in self.all() if r["kind"] == "approve" and r["state"] == "proposed"]
                same = [r for r in old if set(r.get("targets") or ()) & set(rec["targets"])]
                if len(old) - len(same) >= STAND_MAX:
                    raise Refused(f"na Lukášovo ano už čeká {len(old)} dialogů, víc ne; nejdřív ať rozhodne o nich")
            if kind == "goal":
                same = [r for r in self.all() if r["kind"] == "goal" and r["state"] == "proposed"
                        and set((r.get("args") or {}).get("goals") or ()) & set(args["goals"])]
            if kind == "later":
                same = [r for r in self.all() if r["kind"] == "later" and r["state"] == "proposed"]
            # after the caps: a refused proposal must not use up the only one of the wake (F5g L6)
            if prompt_id and self.M.WAKE_RE.fullmatch(prompt_id) and not self.mail.claim_wake_proposal(prompt_id):
                raise Refused("po probuzení nejvýš jeden návrh; další až po Lukášově odpovědi")  # rev-f5c L4
            for r in same:  # one session shows one dialog, a goal has one proposal: the new one is about what it is now
                self.transition(r, "dropped", reason="superseded")
            self.put(rec)
            self.log("proposed", id=rec["id"], kind=kind, target=target, prompt=prompt_id)
        return rec

    def asked(self, xid, now):
        """jarvis-d's `jask` carried the proposal's sentence whole (`heard`)."""
        with self.lock():
            rec = self.get(xid)
            if rec and rec["state"] == "proposed":
                rec["askedAt"] = now
                self.put(rec)

    def hot(self, now):
        """How many action proposals hold the wakes, the account switch and another cr-approve: all but the standing
        ones."""
        return sum(1 for r in self.all() if r["state"] == "proposed" and is_hot(r, now))

    def standing(self, now):
        return [r for r in self.all() if r["state"] == "proposed" and not is_hot(r, now)
                and now < J._int(r.get("expires"))]

    def _note_heard(self, rec, prompt, transcript):
        at = last_heard(rec, SENTENCES[rec["kind"]](rec), transcript, prompt)
        if at and not standing_kind(rec):
            rec["expires"] = max(J._int(rec["expires"]) or 0, at + PROPOSAL_MS)

    def until(self, rec):
        """F10 B: till when a proposal waits: ten minutes from the moment Lukáš last got its sentence; a standing one its
        own time."""
        end = J._int(rec.get("expires")) or 0
        if standing_kind(rec) or self.env.now_ms() < end:
            return end
        at = last_heard(rec, SENTENCES[rec["kind"]](rec), self.mail.jarvis_transcript())
        return max(end, at + PROPOSAL_MS) if at else end

    def proposals(self, now):
        """Pending proposals, mail and actions, in the contract shape (oldest first)."""
        out = []
        for r in self.mail.all():
            created = J._int(r.get("created")) or 0
            if r["state"] != "proposed":
                continue
            until = self.mail.until(r)
            if created <= now <= until:
                text = self.M.data_text(self.mail.text_of(r["id"]), self.M.TEXT_MAX)
                if r.get("question"):
                    text = f"Otázka: «{r['question']}» Odpověď: „{text}“"
                out.append({"id": r["id"], "kind": "mail", "target": r["to"],
                            "title": f"{'Odpovědět na otázku od' if r.get('answer') else 'Poslat zprávu do'} "
                                     f"{J.short_name(r['to'])}.", "detail": text or "",
                            "created": created, "expires": until})
        for r in self.all():
            if r["state"] == "proposed" and now < self.until(r):
                out.append({"id": r["id"], "kind": r["kind"], "target": r["target"], "targets": r.get("targets"),
                            "title": r["title"], "detail": r["detail"], "created": r["created"],
                            "expires": self.until(r)})
        out.sort(key=lambda p: p["created"])
        return out

    def decide(self, xid, ok, by, run=True):
        """Lukáš's yes or no (the app's card, or his next prompt). Returns (record, message) or raises Refused."""
        now = self.env.now_ms()
        with self.lock():
            rec = self.get(xid)
            if not rec:
                raise Refused(f"návrh {xid} neexistuje")
            if rec["state"] != "proposed":
                raise Refused(f"návrh {xid} je {rec['state']}, rozhodnout jde jen o čekající")
            if now >= self.until(rec):
                self.transition(rec, "expired")
                raise Refused(f"návrh {xid} je starší než {STANDS[rec['kind']] // 3600000 if standing_kind(rec) else 10} {'hodin' if standing_kind(rec) else 'minut'}, propadl")
            if not ok:
                self.transition(rec, "rejected", decidedBy=by)
                return rec, f"{xid} zahozen"
            self.transition(rec, "approved", decidedBy=by)
        if not run:
            return rec, f"{xid} schválen"
        return self.run(xid)

    def newer_alert(self, since, sentence, names=()):
        """Did Lukáš get another alert after Jarvis said the sentence? Its own `jask` (the same words) is not one, nor
        the note that his "ano" was not taken, nor (F5g R2) the `block` template about the very session (`names`) whose
        dialog the sentence is about. The app refuses the Ano of an older `jask` the same way."""
        import jarvisalert as JA
        last = None
        for a in JA.read_alerts(self.env, since - 1):
            if a["text"] not in JA.UNREAD_TEXT.values() and not (a["kind"] == "block" and a["name"] in names):
                last = a
        return last is not None and not (last["kind"] in ("jask", "jblockask") and (
            last["text"] == JA._cap(sentence) or before_sentence(last["text"], sentence) is not None))

    def _decide_approve(self, rec, prompt, now, waiting, lone, cur_id, transcript):
        """F5g B1, under lock(): Lukáš's prompt and one standing `approve` or `goal`. True = approved. It is never dropped by a
        prompt about something else. Approved only when his whole prompt is a yes (or the order with the id, M.orders_id),
        he got the sentence last (`heard`) at most YES_MAX_MS ago, nothing else waits for that yes and no newer alert
        came; a yes that misses one of these waits for the sentence to be said again."""
        named = self.M.orders_id(prompt, rec["id"])
        said, said_at = heard(rec, rec.get("title"), transcript, prompt)
        if not (self.M.is_yes(prompt) or named):
            words = self.M.yes_fold(prompt)
            no = words.replace(rec["id"].lower(), " ")
            if is_no(no, bool(said) and no == words) and (said or no != words):
                self.transition(rec, "rejected", decidedBy="prompt")
            elif is_hot(rec, now):
                rec["hotUntil"] = now
                self.transition(rec, "proposed", ev="parked")
            return False
        if now >= J._int(rec.get("expires")):
            self.transition(rec, "expired")
            return False
        why = None
        if not said:
            if not named and not lone:
                return False  # his yes belongs to something else, or to nothing we know
            # R6: while the proposal only stands, or Jarvis asked something behind its sentence, the yes was for that
            other = not is_hot(rec, now) or said_verbatim(rec.get("title"), transcript, prompt)
            why = "unsaid" if named or not other else "other"
        elif not named and waiting != 1:
            why = "several"
        elif not 0 <= now - said_at <= YES_MS.get(rec["kind"], YES_MAX_MS):
            why = "late"
        elif self.newer_alert(said_at, rec["title"], (rec.get("targets") or ()) if rec["kind"] == "approve" else ()):
            why = "newer-alert"
        if said:
            rec["saidAt"] = said_at
        if why:
            self._unread(rec, now, cur_id, why)
            return False
        self.transition(rec, "approved", decidedBy="prompt")
        return True

    def _not_heard(self, rec, prompt, transcript, now):
        """None, or why his yes cannot mean this proposal: its sentence was not the last thing he got, at most
        YES_MAX_MS ago, or another alert came after it."""
        sentence, how, at = heard_any(rec, transcript, prompt)
        if not how:
            return "unsaid"
        if not 0 <= now - at <= YES_MAX_MS:
            return "late"
        return "newer-alert" if self.newer_alert(at, sentence) else None

    def _unread(self, rec, now, cur_id, why):
        """His "ano" is not taken; the proposal waits (re-keyed to this prompt) and the delta tells Jarvis to say the
        sentence again. The first refusal is also told to Lukáš (jarvis-d, once per proposal); a yes that belonged to
        another question ("other") is not."""
        rec["prompt"] = cur_id
        if why == "other":
            self.transition(rec, "proposed", ev="unread-other", reason=why)
            return
        rec["waits"] = False
        first = not rec.get("unreadAt")
        rec["unreadAt"] = rec.get("unreadAt") or now
        self.transition(rec, "proposed", ev="unread" if first else "unread-again", reason=why)

    def decide_on_prompt(self, prompt, prev_id, now, waiting=0, cur_id=None, transcript=None, hear=None):
        """Lukáš's next prompt and the action proposals. Approved only when his whole prompt is a short yes or the order
        with the id, and he got the sentence (SENTENCES) last, at most ten minutes ago (F6b H8); a yes that misses it
        leaves the proposal to be said again. "ne" ends it. F10 B: any other prompt leaves it waiting (`until`). Approved
        ones run in a detached process, so the hook stays fast. A standing `approve` has its own rule (_decide_approve).
        `waiting`: how many proposals, mail and actions, the yes may mean (Mail._candidates)."""
        # M1: a bare yes (the whole prompt) approves only when exactly one proposal, mail or action, waits
        short_yes = waiting == 1 and self.M.is_yes(prompt)
        go = []
        if not os.path.exists(os.path.join(self.dir, "proposals.json")):
            return go  # nothing was ever proposed: every prompt of Lukáš's must not create files here
        hear = hear or self.mail.hearing(prompt, transcript)
        with self.lock():
            props = [r for r in self.all() if r["state"] == "proposed"]
            named = {r["id"] for r in props if self.M.orders_id(prompt, r["id"])}
            lone = waiting == 0 and len(props) == 1
            for rec in props:
                if standing_kind(rec) and isinstance(prompt, str):
                    if self._decide_approve(rec, prompt, now, waiting, lone, cur_id, transcript):
                        go.append(rec["id"])
                    continue
                if hear is None or now >= self.until(rec):
                    self.transition(rec, "dropped", reason="no-yes")
                    continue
                self._note_heard(rec, prompt, transcript)
                mine = rec["id"] in (hear.ended or hear.fresh)
                if hear.refuses(rec["id"], self.M.yes_fold(prompt)):
                    self.transition(rec, "rejected", decidedBy="prompt")
                elif prev_id is None or not (rec["id"] in named if named else mine and self.M.is_yes(prompt)):
                    # his message was about something else: it waits, the delta gives Jarvis its sentence
                    rec["waits"] = True
                    self.transition(rec, "proposed", ev="waits")
                else:
                    why = self._not_heard(rec, prompt, transcript, now)
                    if not why and not named and not short_yes:
                        why = "several"
                    if why:
                        # Lukáš answered what Jarvis SAID: it waits (re-keyed to this prompt), the delta tells Jarvis to
                        # read the sentence again
                        self._unread(rec, now, cur_id, why)
                    else:
                        self.transition(rec, "approved", decidedBy="prompt")
                        go.append(rec["id"])
        for xid in go:
            try:
                self.spawn(xid)
            except Exception as e:  # noqa: BLE001  jarvis-d's sweep runs it when the spawn failed
                with self.lock():
                    self.log("spawn-failed", id=xid, reason=f"{type(e).__name__}"[:80])
        return go

    def _spawn(self, xid):
        me = os.path.join(os.path.dirname(os.path.realpath(__file__)), "cr_jarvis.py")
        # the runner sees the same HOME / state dir as this process (env.environ, not os.environ: a test's temp HOME
        # must never send it to the live state)
        e = scrubbed_env(self.env.environ)
        self._popen([sys.executable, "-I", me, "run", xid], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                         stderr=subprocess.DEVNULL, start_new_session=True, close_fds=True, env=e)

    @staticmethod
    def _popen(*a, **kw):
        subprocess.Popen(*a, **kw)

    def _watch_dialogs(self, now, sessions, fold):
        """F5g B1: {id: stands} of the standing proposals not looked at for STAND_CHECK_MS, the longest first. Reads
        the screens, so never under lock() (the prompt hook waits for it)."""
        import jarvisapprove as JAP
        out, end = {}, time.monotonic() + STAND_SWEEP_S
        due = [r for r in self.all() if r["state"] == "proposed" and r["kind"] == "approve" and standing_kind(r)
               and now - (J._int(r.get("checkedAt")) or 0) >= STAND_CHECK_MS]
        for r in sorted(due, key=lambda r: J._int(r.get("checkedAt")) or 0):
            if time.monotonic() >= end:
                break
            out[r["id"]] = JAP.stands(self.mail, r.get("args") or {}, sessions, fold)
        return out

    def _dialog_seen(self, rec, seen, now):
        """Under lock(), on a fresh record: two readings in a row without the dialog end the proposal, quietly."""
        rec["checkedAt"] = now
        if seen is not None:
            rec["goneReads"] = 0 if seen else (J._int(rec.get("goneReads")) or 0) + 1
        if (J._int(rec.get("goneReads")) or 0) >= GONE_READS:
            self.transition(rec, "expired", reason="gone")
        else:
            self.put(rec)

    def sweep(self, now, sessions=None, fold=None):
        """jarvis-d: proposals past their time expire, an `approve` also when its dialog is gone; an approved one nobody
        started for 30 s gets the detached runner (rev-f4 M2: never run in the daemon's tick, an open waits seconds and
        the alerts and mail would wait with it), at most once per 30 s."""
        late = []
        if not os.path.exists(os.path.join(self.dir, "proposals.json")):
            return late  # nothing was ever proposed: no ops/ directory from the daemon's tick
        seen = self._watch_dialogs(now, sessions, fold)
        with self.lock():
            for rec in self.all():
                if rec["state"] == "proposed" and now >= self.until(rec):
                    self.transition(rec, "expired")
                elif rec["state"] == "proposed" and rec["id"] in seen:
                    self._dialog_seen(rec, seen[rec["id"]], now)
                elif rec["state"] == "approved" and now - J._int(rec.get("updatedAt")) > RUN_STALE_MS \
                        and now - J._int(rec.get("spawnedAt") or 0) > RUN_STALE_MS:
                    rec["spawnedAt"] = now
                    self.put(rec)
                    late.append(rec["id"])
                elif rec["state"] == "running" and now - J._int(rec.get("updatedAt")) > RUNNING_DEAD_MS:
                    self.transition(rec, "failed", message="přerušeno: proces, který akci prováděl, skončil; "
                                                           "ověř stav přes cr-sessions show nebo closed")
        for xid in late:
            try:
                self.spawn(xid)
            except Exception as e:  # noqa: BLE001
                with self.lock():
                    self.log("spawn-failed", id=xid, reason=f"{type(e).__name__}"[:80])
        return late

    # ------------------------------------------------------------------ running

    def run(self, xid, wait=APPROVED_WAIT_S):
        """Execute an APPROVED action once (approved -> running under the lock). Returns (record, message)."""
        with self.lock():
            rec = self.get(xid)
            if not rec:
                raise Refused(f"návrh {xid} neexistuje")
            if rec["state"] != "approved":
                raise Refused(f"návrh {xid} je {rec['state']}, provést jde jen schválený")
            self.transition(rec, "running", ev="started", prompt=rec.get("prompt"))
        try:
            if self.off():
                raise Refused("Jarvis je vypnutý (off)")
            why = None if rec["kind"] in STANDS else self.cr.check()  # a dialog's answer or a goal: no cr-session
            if why:
                raise Refused(why)
            ok, msg, result = {"open": self._do_open, "close": self._do_close_all, "restore": self._do_restore,
                               "approve": self._do_approve, "switch": self._do_switch, "goal": self._do_goal,
                               "later": self._do_later}[rec["kind"]](
                rec, wait, approved=True)
        except Refused as e:
            ok, msg, result = False, str(e), None
        except Exception as e:  # noqa: BLE001  a crash must end the record, never leave it running
            ok, msg, result = False, f"vnitřní chyba ({type(e).__name__})", None
        with self.lock():
            r = self.get(xid) or rec
            self.transition(r, "done" if ok else "failed", ev="done" if ok else "failed", result=result,
                            message=msg[:400])
        return r, msg

    def start_now(self, kind, target, title, detail, args, prompt_id, by, wait, check=None):
        """An action that needs no confirmation: recorded like an approved proposal and run at once."""
        now = self.env.now_ms()
        rec = {"v": 1, "id": new_id(now), "kind": kind, "target": target, "targets": args.get("names") or [target],
               "title": title, "detail": detail, "created": now, "expires": now, "state": "approved", "prompt": prompt_id,
               "args": args, "updatedAt": now, "decidedBy": by, "result": None}
        with self.lock():
            if check:
                check()
            self.put(rec)
            self.log("approved", id=rec["id"], kind=kind, target=target, decidedBy=by, prompt=prompt_id)
        return self.run(rec["id"], wait=wait)

    # ---- approve (F5e)

    def _do_approve(self, rec, wait, approved):
        """The approved answer of a session's dialog, by the code (jarvisapprove.execute: the same fingerprint, the
        exact keys, never a persistent choice). Runs in the detached runner, never in Jarvis's turn."""
        import jarvisapprove as JAP
        if rec["args"].get("trust"):
            ok, msg = JAP.execute_trust(self.mail, rec["args"].get("items") or [])
            return ok, msg, {"status": "answered" if ok else "not-answered"}
        if rec["args"].get("owner"):  # F9 C
            ok, msg = JAP.execute_owner(self.mail, rec["args"])
            return ok, msg, {"status": "answered" if ok else "not-answered"}
        ok, msg = JAP.execute(self.mail, rec["args"]["name"], rec["args"], fold=daemon_fold(self.env))
        return ok, msg, {"status": "answered" if ok else "not-answered"}

    # ---- goal (F6b)

    def _do_goal(self, rec, wait, approved):
        """Lukáš's yes to 1-3 goals: each is still what the sentence said, or none is approved (jarvisgoal.approve)."""
        import jarvisgoal as G
        try:
            titles = G.approve(self.env, (rec.get("args") or {}).get("goals"), rec["id"])
        except G.Refused as e:
            raise Refused(str(e))
        self._tell_leads(rec)
        return True, f"{'Cíl je schválený' if len(titles) == 1 else 'Cíle jsou schválené'}, nejdéle na týden.", {
            "status": "approved"}

    def _tell_leads(self, rec):
        """F9: a lead knows nothing of a goal Jarvis opened for it, so it gets one fixed message, as the approved sentence
        says (G.TOLD). The approval holds without it."""
        import jarvisgoal as G
        for gid in rec["args"]["goals"] if G.TOLD in rec["title"] else ():
            try:
                g = G.Goals(self.env).get(gid)
                if g["by"] != "jarvis":
                    continue
                why = self.mail.send_auto("goal", g["lead"], G.lead_text(g["title"]), daemon=True, extra={"goal": gid})[1]
            except Exception as e:  # noqa: BLE001
                why = type(e).__name__
            if why:
                with self.lock():
                    self.log("goal-untold", id=rec["id"], reason=why[:200])

    # ---- later (F9)

    def _do_later(self, rec, wait, approved):
        import jarvisdecide as JD
        keys = [k for k in rec["args"].get("keys") or [] if isinstance(k, str)]
        JD.put_later(self.env, keys, self.env.now_ms())
        return True, "Odloženo, ráno to vynechám. V seznamu rozhodnutí to zůstává.", {"status": "later"}

    # ---- open

    def _do_open(self, rec, wait, approved):
        a = rec["args"]
        made = make_project(self.env, a["folder"]) if a.get("new") else False
        args = ["open", "--name", a["name"], "--folder", a["folder"], "--account", a["account"], "--model",
                a.get("model") or "DEFAULT", "--mode", "yolo", "--by", "jarvis", "--wait", str(wait)]
        rc, out = self.cr.call(*args, timeout=wait + 12)
        first = (out or "").strip().splitlines()[0] if (out or "").strip() else ""
        word = first.split(" ", 1)[0]
        short = J.short_name(a["name"])
        if word not in ("OPENED", "OPENED_NO_REGISTRY", "OPENED_LOGIN_REQUIRED"):
            left = f" Složka ~/{os.path.basename(a['folder'])} zůstala založená." if made else ""
            return False, open_failure(word, first, short) + left, {"status": word or f"rc={rc}"}
        with self.lock():
            self.log("opened", id=rec["id"], name=a["name"], folder=a["folder"], account=a["account"], by="jarvis")
        msg = f"Založil jsem složku ~/{os.path.basename(a['folder'])}. " if made else ""
        msg += f"Otevřel jsem {short} v {project_label(self.env, a['folder'])} na účtu {J.account_short(None if a['account'] == 'default' else a['account'])}."
        if word == "OPENED_LOGIN_REQUIRED":
            msg += " Účet chce přihlásit (v aplikaci, Účty)."
        elif word == "OPENED_NO_REGISTRY":
            msg += " Claude ještě nenaběhl, nejspíš čeká na potvrzení důvěry ke složce."
        result = {"status": word, "name": a["name"]}
        if a.get("task"):
            mrec, why = self.mail.send_approved(a["name"], a["task"], by=f"op:{rec['id']}")
            if why:
                msg += f" Zadání se poslat nepodařilo: {why}."
            else:
                result["mail"] = mrec["id"]
                msg += (f" Zadání ({mrec['id']}) čeká ve frontě, doručí se, až session naběhne"
                        + (" a potvrdí se důvěra ke složce." if word != "OPENED" else "."))
        return True, msg, result

    # ---- close

    def _do_close_all(self, rec, wait, approved):
        names = rec["args"].get("names") or [rec["target"]]
        done, bad = [], []
        for n in names:
            ok, msg = self._do_close(n, rec, approved)
            (done if ok else bad).append((n, msg))
        msg = " ".join(m for _, m in done + bad)
        return (not bad), msg, {"closed": [n for n, _ in done], "failed": [n for n, _ in bad]}

    def _do_close(self, name, rec, approved):
        short = J.short_name(name)
        try:
            rep, facts, token = self.check_close(name)
        except Refused as e:
            return False, f"{short}: {e}."
        cr_now = [b for b in rep["blocks"] if b in CR_BLOCKS]
        at_ask = (rec["args"].get("facts") or {}).get(name) or {}
        if cr_now:
            # never --force: that one is Lukáš's own, from his shell
            return False, (f"{short} nezavřu, {' a '.join(BLOCK_CZ[b] for b in cr_now)}. Až to skončí, řekni znovu, "
                           f"nebo ji zavři sám: cr-session close {name} --token … --force")
        # our own BLOKs (a task, mail): Lukáš's yes covers the ones he was told about, never a new one
        new = [b for b in rep["blocks"] if b not in (at_ask.get("blocks") or [])]
        if new:
            return False, f"{short} nezavřu: {', '.join(BLOCK_CZ[b] for b in new)}."
        if not self.same_facts(at_ask, rep):
            # §15.6 (rev-f4 L2: always): something changed between the question and the yes (it started, someone
            # opened it, git moved), or the question's facts are unknown
            return False, f"{short} se od otázky změnila ({'; '.join(rep['warn'] + rep['info']) or 'stav'}), zeptej se znovu."
        # rev-f4 L3: the day's count and its reservation under one lock, so parallel runners never pass 20 together
        with self.lock():
            if self.closes_today(self.env.now_ms()) >= CLOSE_PER_DAY:
                return False, f"{short}: dnes už {CLOSE_PER_DAY} zavření, víc ne."
            self.log("closing", id=rec["id"], name=name, by="jarvis" if rec.get("decidedBy") != "lukas" else "lukas-shell")
        by = "jarvis" if rec.get("decidedBy") != "lukas" else "lukas-shell"
        rc, out = self.cr.call("close", name, "--token", token, "--by", by,
                               "--reason", f"{rec['id']} {rec.get('decidedBy') or ''}".strip()[:120], timeout=15)
        first = (out or "").strip().splitlines()[0] if (out or "").strip() else ""
        if first != "CLOSED":
            return False, f"{short}: {close_failure(first)}."
        with self.lock():
            self.log("closed", id=rec["id"], name=name, by=by, restorable=rep["restorable"])
        return True, f"Zavřel jsem {short}." + ("" if rep["restorable"] else " Konverzaci jsem nenašel, vrátit nepůjde.")

    # ---- restore

    # ---- switch (F5f)

    def switches_today(self, now):
        """Requests written today by anyone's yes (C5: 20 a day, counted apart from the closes)."""
        lt = time.localtime(now / 1000)
        midnight = int(time.mktime((lt.tm_year, lt.tm_mon, lt.tm_mday, 0, 0, 0, 0, 0, -1)) * 1000)
        return len({e.get("sw") for e in self.ledger(midnight, 4 * 1024 * 1024) if e.get("ev") == "switch-request"})

    def switch_history(self, name, now):
        """(last moved-or-maybe-moved ms, last verified switch ms, ids without `switch-done`) of `name` in the last
        day (C5, S6). Moved-or-maybe-moved: an answer that is not ok:false (in the ledger, or S6 still only on disk,
        before jarvis-d read it), a claim jarvis-d called lost, a switch it verified or could not."""
        import jarvisswitch as JS
        evs = self.ledger(now - JS.KEEP_MS - 3600 * 1000, 4 * 1024 * 1024)
        mine = {e.get("sw") for e in evs if e.get("ev") == "switch-request" and e.get("name") == name}
        done = {e.get("sw") for e in evs if e.get("ev") == "switch-done"}
        moved = verified = 0
        for e in evs:
            if e.get("sw") not in mine:
                continue
            if (e.get("ev") == "switch-result" and e.get("ok") is not False) or e.get("ev") == "switch-lost" or \
                    (e.get("ev") == "switch-done" and e.get("outcome") in ("switched", "unverified")):
                moved = max(moved, e["at"])
            if e.get("ev") == "switch-done" and e.get("outcome") == "switched":
                verified = max(verified, e["at"])
        for sw in mine - done:
            res = JS.read_result(self.env, sw) if JS.REQ_ID_RE.fullmatch(str(sw)) else None
            if res and res["ok"] is not False and res["tmux"] in (None, name):
                moved = max(moved, res["at"] or now)
        return moved, verified, mine - done

    def replacement_of(self, name, sessions):
        """prepni-ucet.sh: a stand-in session of the same batch (`<alias>--u-…`, or the original of a stand-in) in the
        same folder, or None."""
        folder, alias, _ = J.parse_name(name)
        if not alias:
            return None
        base = alias.split("--u-", 1)[0]
        for n in sorted(sessions):
            if n == name or not isinstance(sessions[n], dict) or sessions[n].get("state") in ("dead", "missing", "gone"):
                continue
            f2, a2, _ = J.parse_name(n)
            if f2 == folder and a2 and a2 != alias and (a2 == base or a2.startswith(base + "--u-")):
                return n
        return None

    def delayed_kill(self, name):
        """prepni-ucet.sh / session.sh `zavri`: a waiting `bash -c '… sleep …; tmux kill-session …' _ <s> <name>` for
        this exact name (its argv; read only)."""
        try:
            table = self.env.proc_table()
        except Exception:  # noqa: BLE001
            return False
        for pid, (_pp, comm) in table.items():
            if comm not in ("bash", "sh"):
                continue
            argv = self.env.proc_cmdline(pid) or []
            if name in argv and any("kill-session" in a for a in argv):
                return True
        return False

    def switch_plan(self, name, to, sessions, now, usage=None, me=None, ordered=None):
        """C3 for one session: the facts, the real account (its claude's CLAUDE_CONFIG_DIR), the target (C4 unless
        `to`), and what makes it a proposal. Raises Refused for what never moves. `ordered` = the account of Lukáš's
        order (K5): a `to` equal to it is his choice, not Jarvis's."""
        import jarvisacct as JC
        import jarvisswitch as JS
        short = J.short_name(name)
        me = J.read_self(self.env) if me is None else me
        if not name.startswith(J.SERVER_PREFIX):
            raise Refused(f"{J.safe_name(name, 80)} není claude-server-* session")
        if name == me:
            raise Refused("sám sebe nepřesouvám (svůj účet si hlídám sám)")
        if high_impact(name):
            raise Refused(f"{short} je PROD/DB-/deploy/Proxmox session, tu nikdy nepřesouvám")
        s = sessions.get(name) or {}
        if not s.get("pid") or s.get("state") in ("dead", "missing", "gone"):
            raise Refused(f"{short} neběží")
        sid = s.get("sessionId")
        if not sid:
            raise Refused(f"{short}: neznám její konverzaci, přesun by ji ztratil")
        if not self.mail.allowed(name):
            raise Refused(f"{short} není v mail-allow, pokyn pokračovat by po přesunu nedošel")
        frm = slot_from_environ(self.env, self.env.proc_environ(s["pid"]))
        if frm is None:
            raise Refused(f"{short}: nezjistím, na kterém účtu skutečně běží")
        lim = self.mail.limit_now(name, sessions) or {}
        on_limit = bool(J._int(lim.get("ms")))
        moved, verified, undone = self.switch_history(name, now)
        last_hit = J._int(lim.get("lastHitMs")) or J._int(lim.get("ms"))
        if on_limit and verified and 0 <= last_hit - verified <= JS.RELAPSE_MS:
            raise Refused(f"{short} narazila na limit hned po přesunu; znovu ji nepřesouvám, řekni to Lukášovi")
        if moved and now - moved < JS.COOLDOWN_MS:
            raise Refused(f"{short} jsem přesouval před méně než 2 hodinami; znovu až později")
        rid = JS.pending_for(self.env, name, now, undone)
        if rid:
            raise Refused(f"na přesun {short} už čeká žádost {rid}")
        rep = self.replacement_of(name, sessions)
        if rep:
            raise Refused(f"{short} má náhradní session {J.short_name(rep)} (přepnutí účtu dávky); nepřesouvám")
        if self.delayed_kill(name):
            raise Refused(f"{short} má naplánované zavření; nepřesouvám")
        facts, _token, end = self.cr.facts(name)
        if not end:
            raise Refused("cr-session facts neodpověděl celý; zkus to za chvíli znovu")
        blocks = cr_blocks(facts)
        if on_limit and _f(facts, "status", 0) != "busy":
            # a session on its limit never got its Stop: its last event is the `work` of the turn the limit cut
            blocks = [b for b in blocks if b != "BUSY"]
        hard = [b for b in blocks if b in ("BUSY", "WAITING", "DRAFT", "VIEWER")]
        if hard:
            raise Refused(f"{short} nepřesunu, {' a '.join(BLOCK_CZ[b] for b in hard)}")
        warn = []
        if any(b in blocks for b in ("BACKGROUND", "PROCESSES")):
            warn.append(JS.WARN_BEFORE.format(short=short))
        model = (s.get("model") or "")
        argv = self.env.proc_cmdline(s["pid"]) or []
        if "--model" in argv and argv.index("--model") + 1 < len(argv):
            model = argv[argv.index("--model") + 1]
        jslot = JC.slot_of((sessions.get(me) or {}), self.env) if me and sessions.get(me) else None
        folder = self.env.proc_cwd(s["pid"]) or s.get("cwd")
        _key, allowed, pwhy_bad = switch_policy(self.env, folder)
        if pwhy_bad:
            raise Refused(f"{short}: {pwhy_bad}; nepřesouvám")
        usage = usage if usage is not None else J.read_usage(self.env, now)
        c4 = pick_switch_account(self.env, folder, now, frm, model, usage, jslot)
        if to:
            if to not in accounts(self.env):
                raise Refused(f"účet {J.safe_name(to, 60)} neznám; jsou: " + ", ".join(accounts(self.env)))
            row = account_row(self.env, to, now, usage, model, personal_accounts(self.env), jslot, allowed)
            if row["grp"] == 3:
                raise Refused(f"účet {acct_say(to)} {row['why']}")
            pick = {"account": to, "row": row, "allowed": allowed, "hned": hned_why(row)}
            if to != c4["account"] and to != ordered:
                # S4: an account Jarvis chose himself is never one that moves a session at once
                pick["hned"] = pick["hned"] + ["účet vybral Jarvis, ne pořadí"]
        else:
            pick = c4
            if not pick["account"]:
                rows = "; ".join(f"{acct_say(r['slug'])} {r['why']}" for r in pick["rows"] if r.get("why"))
                raise Refused(f"pro {short} nemám kam: žádný povolený účet nemá místo" + (f" ({rows})" if rows else ""))
        if pick["account"] == frm:
            raise Refused(f"{short} už běží na účtu {acct_say(frm)}")
        fu = usage_of(self.env, frm, now, usage)
        pwhy = (f"účet {acct_say(frm)} stojí na limitu" if on_limit else
                f"účet {acct_say(frm)} {fu['why']}" if fu.get("why") else f"to chtěl Lukáš")
        reasons = list(pick["hned"])
        if warn and not on_limit:
            reasons.append("nestojí na limitu a běží v ní práce")
        return {"name": name, "short": short, "pid": s["pid"], "sid": sid, "frm": frm, "to": pick["account"],
                "row": pick["row"], "allowed": pick["allowed"], "onLimit": on_limit, "limitMs": J._int(lim.get("ms")),
                "warn": warn, "reasons": reasons, "pwhy": pwhy, "folder": folder}

    def _do_switch(self, rec, wait, approved):
        """Writes the requests (contract A); jarvis-d reads the answers. Every check runs again: between the question
        and the yes the session may have started, the account filled up, or another request appeared."""
        import jarvisswitch as JS
        a = rec["args"]
        names = a.get("names") or [rec["target"]]
        plans_at_ask = a.get("plans") or {}
        sessions = self.sessions(self.env.now_ms())
        done, bad = [], []
        for n in names:
            short = J.short_name(n)
            now = self.env.now_ms()
            at_ask = plans_at_ask.get(n) or {}
            to = at_ask.get("to")
            try:
                if not to:
                    raise Refused("nevím, na který účet Lukáš řekl ano; nepřesouvám")
                # S11: the account of the sentence Lukáš said yes to, or nothing (never another one picked now)
                p = self.switch_plan(n, to, sessions, now)
                # V4: the conversation and the account Lukáš said yes to
                if at_ask.get("sid") and p["sid"] != at_ask["sid"]:
                    raise Refused("v session teď běží jiná konverzace")
                if at_ask.get("frm") and p["frm"] != at_ask["frm"]:
                    raise Refused(f"session teď běží na účtu {acct_say(p['frm'])}, ne na {acct_say(at_ask['frm'])}")
                # V3: work that started after the question was in no sentence Lukáš said yes to
                if p["warn"] and not at_ask.get("warn"):
                    raise Refused("v session se mezitím rozběhla práce; znovu se zeptám")
                if at_ask.get("inPolicy", True) and not (p["row"] or {}).get("inPolicy", True):
                    raise Refused(f"účet {acct_say(to)} už není mezi povolenými účty složky")
            except Refused as e:
                bad.append((n, f"{short}: {e}."))
                continue
            with JS.lock(self.env):
                rid = JS.pending_for(self.env, n, now, self.switch_history(n, now)[2])
                if rid:
                    bad.append((n, f"{short}: na přesun už čeká žádost {rid}."))
                    continue
                with self.lock():
                    if self.switches_today(now) >= JS.PER_DAY:
                        bad.append((n, f"{short}: dnes už {JS.PER_DAY} přesunů, víc ne."))
                        continue
                    rid = JS.new_id(now, JS.listing(self.env))
                    req = JS.build_request(rid, now, n, p["sid"], p["frm"], p["to"],
                                           a.get("reason") or p["pwhy"], rec["id"])
                    # the ledger line first: a request file without one is foreign (jarvis-d, the app's grep)
                    self.log("switch-request", id=rec["id"], sw=rid, name=n, frm=p["frm"], to=p["to"], sid=p["sid"],
                             expires=req["expires"], pwhy=p["pwhy"], by=rec.get("decidedBy"),
                             warn=True if p["warn"] else None)
                JS.write_request(self.env, req)
            done.append((n, rid, p["to"], p["warn"]))
        msg = ""
        if done:
            by_to = {}
            for n, _, to, _w in done:
                by_to.setdefault(to, []).append(J.short_name(n))
            warns = [w for *_, ws in done for w in ws]
            msg = " ".join(f"Požádal jsem aplikaci o přesun {', '.join(v)} na účet {acct_say(k)}." for k, v in
                           by_to.items()) + (" Pozor, " + "; ".join(warns) + "." if warns else "") + \
                " Výsledek řeknu, až ho aplikace potvrdí."
        msg = " ".join([msg] + [m for _, m in bad]).strip()
        return (not bad), msg, {"requests": {n: rid for n, rid, *_ in done}, "failed": [n for n, _ in bad]}

    @staticmethod
    def same_facts(at_ask, rep):
        """The facts Lukáš said yes to are the facts now (the token's hash, no timestamps). Always checked (L2)."""
        return bool(at_ask.get("hash")) and at_ask["hash"] == rep["hash"]

    def _do_restore(self, rec, wait, approved):
        a = rec["args"]
        args = ["restore", a["key"], "--by", "jarvis", "--wait", str(wait)]
        if a.get("newName"):
            args[2:2] = ["--name", a["newName"]]
        rc, out = self.cr.call(*args, timeout=wait + 12)
        line = next((l for l in (out or "").splitlines() if l.startswith("CR_RESTORE ")), (out or "").strip())
        parts = line.split()
        if parts and parts[0] == "CR_RESTORE":
            parts = parts[1:]
        word = parts[0] if parts else ""
        name = a.get("newName") or a["name"]
        short = J.short_name(name)
        if word in ("RESTORED", "RESTORED_NO_REGISTRY", "OPENED_LOGIN_REQUIRED"):
            with self.lock():
                self.log("restored", id=rec["id"], name=name, key=a["key"], by="jarvis")
            msg = f"Vrátil jsem {short}."
            if word == "OPENED_LOGIN_REQUIRED":
                msg += " Účet chce přihlásit (v aplikaci, Účty)."
            elif word == "RESTORED_NO_REGISTRY":
                msg += " Claude ještě nenaběhl."
            return True, msg, {"status": word, "name": name}
        if word == "EXISTS" and len(parts) > 1 and not a.get("newName"):
            sug = new_name(parts[1])
            p = self.propose("restore", sug, f"Vrátit {J.short_name(a['name'])} jako {J.short_name(sug)}.",
                             f"Jméno {J.short_name(a['name'])} už nese jiná běžící session. "
                             + (a.get("detail") or ""), dict(a, newName=sug),
                             # rev-f4 L1: Lukáš has not seen it yet, so no "ano" may approve it; only its id or the card
                             None, self.env.now_ms())
            return False, (f"Jméno {J.short_name(a['name'])} je obsazené. Navrhuju {p['id']}: vrátit ji jako "
                           f"{J.short_name(sug)}. Zeptej se Lukáše: „Vrátit ji jako {J.short_name(sug)}? Ano?“"), \
                {"status": "EXISTS", "proposal": p["id"]}
        return False, restore_failure(word, parts, short), {"status": word or f"rc={rc}"}


def open_failure(word, line, short):
    return {
        "EXISTS": f"{short} už existuje, zkus to znovu (vyberu jiné jméno)",
        "PENDING_SELF_HEAL": f"jméno {short} čeká na obnovu driftem, zkus to za minutu",
        "RUNNING_ELSEWHERE": "ta konverzace už běží jinde",
        "REFUSED_OFF": "Jarvis je vypnutý (off)",
        "REFUSED_GUARD": "tmux socket guard odmítl start (viz ~/.claude-remote/sockheal.log)",
        "INVALID": f"cr-session odmítl zadání ({J.safe_text(line, 80)})",
        "FAILED": f"start se nepovedl ({J.safe_text(line, 80)})",
    }.get(word, f"cr-session odpověděl nečekaně ({J.safe_text(line, 80) or 'nic'})") + "."


def close_failure(line):
    word = line.split(" ", 1)[0]
    if word == "REFUSED_BLOCKED":
        codes = line.split(" ", 1)[1].split(",") if " " in line else []
        return "nezavřu, " + " a ".join(BLOCK_CZ.get(c, c) for c in codes)
    return {"REFUSED_STALE": "stav se mezitím změnil, zeptej se znovu", "REFUSED_SELF": "sám sebe nezavírám",
            "REFUSED_NAME": "tohle není claude-server-* session", "REFUSED_OFF": "Jarvis je vypnutý (off)"}.get(
        word, f"cr-session odpověděl nečekaně ({J.safe_text(line, 80) or 'nic'})")


def restore_failure(word, parts, short):
    arg = parts[1] if len(parts) > 1 else ""
    if word == "RUNNING_ELSEWHERE":
        where = J.short_name(arg) if arg.startswith(J.SERVER_PREFIX) else None
        return f"Ta konverzace už běží" + (f" v {where}." if where else " (mimo claude-server sessions).")
    return {
        "EXISTS": f"Jméno {short} je obsazené.",
        "PENDING_SELF_HEAL": f"{short} čeká na obnovu driftem, zkus to za minutu.",
        "NO_TRANSCRIPT": f"Konverzaci {short} nenacházím, vrátit ji nejde.",
        "LOGGED_OUT": f"Účet {J.account_short(None if arg in ('', 'default') else arg)} není přihlášený; přihlas ho v aplikaci (Účty).",
        "NOT_FOUND": "Takový záznam v closed.jsonl není.",
        "REFUSED_OFF": "Jarvis je vypnutý (off).",
        "REFUSED_GUARD": "tmux socket guard odmítl start.",
    }.get(word, f"Obnova se nepovedla ({J.safe_text(' '.join(parts), 80) or 'nic'}).")


# ---------------------------------------------------------------------------------------------------------- delta

OPS_LINE = {
    "done": "⚙ {message}",
    "failed": "⚠ {id} se nepovedlo: {message}",
    "dropped": "⚙ návrh {id} ({title}) bez Lukášova ano, zahozen",
    "rejected": "⚙ návrh {id} ({title}) Lukáš zamítl",
    "expired": "⚙ návrh {id} ({title}) propadl",
    # F5g B1: an `expired` whose dialog no longer stands
    "gone": "⚙ návrh {id} ({title}) zanikl, session už na to nečeká",
    "approved": "⚙ návrh {id} ({title}): Lukáš řekl ano, provádím",
    # F5e: a bare "ano" to an approval whose sentence Jarvis did not say word for word
    "unread": "⚠ návrh {id}: Lukášovo ano jsem nepřijal. Přečti Lukášovi větu návrhu doslova a zeptej se znovu: "
              "«{title}»",
    "unread-again": "⚠ návrh {id}: Lukášovo ano jsem znovu nepřijal. Přečti Lukášovi větu návrhu doslova: «{title}»",
    # F5g R6: the "ano" answered another question, so Lukáš hears nothing about it
    "unread-other": "⚠ návrh {id} dál stojí: Lukášovo ano patřilo jiné otázce. Chceš-li se na něj zeptat, řekni jeho "
                    "větu doslova a skonči jí: «{title}»",
    # F10 B: he wrote about something else
    "waits": "⏸ návrh {id} dál čeká na Lukášovo ano, nic se neprovedlo. Nezakládej ho znovu: jeho větu řekni doslova a "
             "skonči jí tah: «{title}»",
    # F5f: what jarvis-d told Lukáš after a switch (the result itself came from the app)
    "switch-told": "⚙ přesun {id}: {message}",
}


def digest_items(env, since_ms, now):
    """Action news since `since_ms` for cr-digest: results of approved actions (the hook ran them, Jarvis did not see
    them happen), drops and expiries. (items, max_at)."""
    try:
        ops = Ops(env)
        evs = ops.ledger(since_ms)
        recs = {r["id"]: r for r in ops.all()}
    except Exception:  # noqa: BLE001  the delta must never fail on this
        return [], since_ms
    items, max_at = [], since_ms
    for e in evs:
        max_at = max(max_at, e["at"])
        ev = e.get("ev")
        if ev not in OPS_LINE:
            continue
        r = recs.get(e.get("id") or "") or {}
        if ev == "approved" and e.get("decidedBy") not in ("prompt",) and not str(e.get("decidedBy") or "").startswith("app:"):
            continue  # an immediate action: Jarvis ran it himself and saw its result
        if ev in ("done", "failed") and r.get("decidedBy") not in ("prompt",) and not str(r.get("decidedBy") or "").startswith("app:"):
            continue
        if ev == "expired" and e.get("reason") == "gone":
            ev = "gone"
        if ev == "dropped" and e.get("reason") == "superseded":
            continue  # F5g L4: Jarvis has just made the one that replaced it
        if ev == "waits" and (r.get("state") != "proposed" or not r.get("waits") or any(
                i["id"] == e.get("id") and i["kind"] == "ops-waits" for i in items)):
            continue
        said = next((x for x in SENTENCES.get(r.get("kind"), lambda r: [])(r) if x), None) \
            if ev.startswith("unread") or ev == "waits" else None
        items.append({"kind": "ops-" + ev, "id": e.get("id"),
                      "title": J.safe_text(said.translate(_QUOTES) if said else r.get("title"), 300 if said else 120) or r.get("kind") or "?",
                      "message": J.safe_text(e.get("message") or r.get("message"), 300) or "", "at": e["at"]})
    return items, max_at


def standing_line(env, now):
    """F5g B1: the standing approvals for the brief and the delta (after a compaction Jarvis knows of them from here
    only), or None."""
    try:
        recs = Ops(env).standing(now)
    except Exception:  # noqa: BLE001  the digest must never fail on this
        return None
    if not recs:
        return None
    return ("⏸ Stojí návrhy, na které Lukáš neodpověděl: "
            + ", ".join(f"{r['id']} ({', '.join(J.short_name(n) for n in r.get('targets') or [r['target']])})" for r in recs)
            + ". Věty: cr-jarvis proposals. Jeho ano platí, až větu řekneš doslova a skončíš jí.")


def ops_line(it):
    return OPS_LINE[it["kind"][4:]].format(id=it["id"], title=it["title"], message=it["message"])


def ops_say(it):
    k = it["kind"][4:]
    if k == "done":
        return it["message"] or "Hotovo."
    if k == "failed":
        return "Nepovedlo se: " + (it["message"] or "nevím proč")
    if k == "approved":
        return "Provádím, co jste schválil."
    if k == "switch-told":
        return it["message"] or "Přesun je vyřízený."
    if k == "waits":
        return "Starší návrh dál čeká na Lukášovo ano."
    if k in ("unread", "unread-again"):
        return "Lukášovo ano jsem nepřijal: přečti mu větu návrhu doslova a zeptej se znovu."
    if k == "unread-other":
        return "Návrh dál čeká na Lukášovo ano."
    return "Návrh jsem zahodil." if k in ("dropped", "expired", "gone") else "Návrh jste zamítl."


# ---------------------------------------------------------------------------------------------------------- stale

def stale(env, now, days=STALE_DAYS, sessions=None, repo=None):
    """Sessions idle at least `days`, with no uncommitted changes (git status read, never locked), no open task and no
    unanswered mail of Jarvis's; never Jarvis himself or an I7 name. Oldest first. Unknown git = not stale (only
    what can surely go)."""
    import jarviswatch as JW
    sessions = sessions if sessions is not None else JW.sessions_now(env, now)
    repo = repo or JW.Repo(env)
    try:
        import cr_task
        busy_task = {t.get("to") for t in cr_task.fold(cr_task.read_events(env)).values() if t["state"] == "open"}
    except Exception:  # noqa: BLE001
        busy_task = None
    try:
        import jarvismail as M
        mailed = {r.get("to") for r in M.Mail(env).all() if r["state"] in M.UNANSWERED}
    except Exception:  # noqa: BLE001
        mailed = None
    if busy_task is None or mailed is None:
        return []
    out = []
    for name, s in sessions.items():
        if not isinstance(s, dict) or s.get("self") or s.get("state") != "idle" or high_impact(name):
            continue
        last = max(J._int(s.get(k)) or 0 for k in ("stateSince", "lastPromptMs", "lastAssistantMs"))
        if not last or now - last < days * 86400 * 1000:
            continue
        if name in busy_task or name in mailed:
            continue
        cwd = JW.target_cwd(env, name) or s.get("cwd")
        if not cwd:
            continue
        st = repo.git(cwd, "status", "--porcelain")
        if st is None:
            # not a repo at all is fine; a repo git could not read is not
            if repo.git(cwd, "rev-parse", "--is-inside-work-tree") is not None:
                continue
        elif st.strip():
            continue
        out.append({"name": name, "short": J.short_name(name), "idleMs": now - last, "folder": cwd,
                    "title": s.get("title")})
    out.sort(key=lambda r: -r["idleMs"])
    return out


def stale_due(env, now):
    """True when the morning briefing may offer the stale sessions again (once a week)."""
    d = J.read_json(os.path.join(env.path("ops"), "stale-told"))
    return not isinstance(d, dict) or now - (J._int(d.get("at")) or 0) >= STALE_TELL_MS


def stale_told(env, now, n):
    J.atomic_write(os.path.join(env.path("ops"), "stale-told"), json.dumps({"at": now, "n": n}))
