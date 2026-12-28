"""Jarvis F6b (R1): what only Lukáš can decide, and the one morning line about it. Reads; decides and sends nothing.

`decisions()` is the ONE list behind `cr-digest decisions|waiting`, the delta, the brief, the briefing and the morning
line. It needs no goal and no model. Sources, the surest first:
- need      a lead session wrote that it needs him (`needs`, filled in by cr-goal), at most 7 days old;
- perm / ask / waiting   an open dialog;
- question  the answer a session stands on ends with a question, at most 7 days old. (`status.json.inbox` and the alerts
            keep their 12 hours: an old question is on the list, it wakes nobody.)
- maybe     that answer asks somewhere else, or says it waits for his word (jarvislib.ask_of): shown as "asi";
- limit     a session stands on its account's limit and the reset is still ahead.
Gone from the list: a session that took another prompt since, a limit whose reset has passed or that Claude continues
after by itself. A question about nothing but a push whose commits are all on origin is only a guess, so it stays, last
and marked as probably settled; so does a need after which Lukáš's word came to its lead. The morning line counts them.

F9: Lukáš may put off what is older than OLD_MS (one yes to the question that ends the morning line). `<state>/later.json`
holds the keys; the morning line and the morning briefing leave them out, this list only marks them (`later`). A new answer
of the session is another key, so it comes back by itself.

The order comes from structure and from Lukáš's own ★ list (`~/.claude-remote/favorites`), never from a session's words
(H12): dialogs, needs that block something, then ★, certain before "asi", the oldest first. At most PER_SESSION each, and
besides them every need an approved goal stands on (`holds`, E2): nobody else would say why it stands.

git is only asked whether a commit is on origin: `for-each-ref --contains` in the session's folder, no fetch (a partial
clone's lazy one is off too), under a timeout, capped, cached in `<state>/pushed.json`. jarvis-d never waits for it: its
tick reads the cache and a thread fills it.
"""
import datetime
import hashlib
import json
import os
import threading
import time

import jarvislib as J

MAX_AGE_MS = 7 * 86400 * 1000
PER_SESSION = 3
DIALOGS = ("perm", "ask", "waiting")
KINDS = DIALOGS + ("need", "question", "maybe", "limit")
FAVORITES_MAX = 500
OLD_MS = 3 * 86400 * 1000
LATER_KEEP_MS = 30 * 86400 * 1000


# ---------------------------------------------------------------------------------------------------------- on origin?

class Pushed:
    """Is a commit on origin. `known()` answers from the cache only; `look()` asks git for what is missing."""
    GIT_S = 2           # one git call
    BUDGET_S = 3.0      # all calls of one look()
    CALLS = 12
    NO_TTL_MS = 5 * 60 * 1000       # "not there" may change any minute; "there" stays
    KEEP_MS = 8 * 86400 * 1000

    def __init__(self, env, run=None):
        import jarviswatch as JW
        self.env = env
        self.run = run or JW.run
        self.git_bin = env.environ.get("JARVIS_GIT", "git")
        d = J.read_json(env.path("pushed.json"))
        self.c = {k: v for k, v in d.items() if isinstance(v, dict)} if isinstance(d, dict) else {}

    @staticmethod
    def _key(cwd, sha):
        return f"{sha}@{cwd}"

    def known(self, cwd, shas, now):
        """True = all of them are on origin, False = one is not (or git does not know it), None = not asked yet."""
        got = []
        for sha in shas:
            e = self.c.get(self._key(cwd, sha)) or {}
            on = e.get("on")
            if on is True or (on is False and 0 <= now - (J._int(e.get("at")) or 0) < self.NO_TTL_MS):
                got.append(on)
            else:
                got.append(None)
        return False if False in got else None if None in got else True

    def look(self, wanted, now):
        """Asks git about [(cwd, shas)], as far as the budget goes, and keeps the answers."""
        end, calls, new = time.monotonic() + self.BUDGET_S, 0, {}
        for cwd, shas in wanted:
            for sha in shas:
                if self.known(cwd, [sha], now) is not None or self._key(cwd, sha) in new:
                    continue
                if calls >= self.CALLS or time.monotonic() >= end:
                    break
                calls += 1
                new[self._key(cwd, sha)] = {"at": now, "on": self._on_origin(cwd, sha)}
        if not new:
            return
        self.c.update(new)
        self.c = {k: v for k, v in self.c.items() if now - (J._int(v.get("at")) or 0) < self.KEEP_MS}
        try:
            J.atomic_write(self.env.path("pushed.json"), json.dumps(self.c))
        except OSError:
            pass  # asked again next time

    def _on_origin(self, cwd, sha):
        if not os.path.isdir(cwd):
            return False
        rc, out = self.run([self.git_bin, "--no-optional-locks", "-C", cwd, "for-each-ref", "--count=1",
                            "--format=%(refname)", "--contains=" + sha, "refs/remotes/origin"], self.GIT_S,
                           env_extra={"GIT_NO_LAZY_FETCH": "1"})
        return rc == 0 and bool(out.strip())


# ---------------------------------------------------------------------------------------------------------- the list

def needs(env, sessions, now):
    """THE place for `cr-goal need`: [{"name", "text", "since", "blocks", "id", "settled", "holds"}], the open needs of the
    leads' goals and the approved goals that stand and may not be pushed. `holds` = an approved goal stands on it; `text` and
    `blocks` are raw, they are escaped below."""
    import jarvisgoal as G
    return G.need_rows(env, sessions, now)


def favorites(env):
    """Lukáš's ★ sessions, for the order only: a ★ is no consent to anything."""
    try:
        with open(os.path.join(env.cr, "favorites"), encoding="utf-8", errors="replace") as f:
            return {ln.strip() for ln in f.read(256 * 1024).splitlines()[:FAVORITES_MAX] if ln.strip()}
    except OSError:
        return set()


def limit_reset(lim):
    """ms of the reset Claude wrote into the limit message, or None."""
    import cr_mail
    hit = J._int(lim.get("lastHitMs")) or J._int(lim.get("ms"))
    return cr_mail.reset_from_text(lim.get("text"), hit) if hit else None


def _limit(s, now):
    """The limit a session stands on, while its reset is ahead: (since, reset or None), else None."""
    lim = s.get("limit")
    if not isinstance(lim, dict) or J.auto_continue_live(lim, now):
        return None
    since = J._int(lim.get("lastHitMs")) or J._int(lim.get("ms")) or 0
    reset = limit_reset(lim)
    return (since, reset) if (reset > now if reset else now - since < MAX_AGE_MS) else None


def _of_session(s, now):
    a = s.get("attention") or {}
    lim = _limit(s, now)
    if a.get("kind") in DIALOGS:
        return [{"kind": a["kind"], "text": a.get("text") or "", "since": J._int(a.get("since"))}]
    if lim:
        return [{"kind": "limit", "text": (s.get("limit") or {}).get("text") or "", "since": lim[0], "reset": lim[1]}]
    if s.get("state") == "waiting":  # its dialog was hidden behind a limit that is over
        return [{"kind": "waiting", "text": s.get("waitingFor") or "", "since": J._int(s.get("stateSince"))}]
    ask = s.get("ask")
    if not isinstance(ask, dict) or not s.get("turnOver"):
        return []
    ms = J._int(ask.get("ms"))
    if not ms or now - ms > MAX_AGE_MS:
        return []
    return [{"kind": "question" if ask.get("sure") else "maybe", "text": ask.get("text") or "", "since": ms,
             "commits": [c for c in ask.get("commits") or [] if isinstance(c, str)],
             "q": J.question_id(s) if ask.get("sure") and s.get("endsWithQuestion") else None}]


def _key(d):
    """What makes a decision the same one for the delta: a dialog by its moment, a text by its words."""
    since = d["since"] if d["kind"] in DIALOGS + ("question", "maybe") else 0
    raw = "|".join([d["name"], d["kind"], str(d.get("id") or since), d["text"]])
    return hashlib.sha256(raw.encode("utf-8", "replace")).hexdigest()[:12]


def read_later(env):
    """{key: ms} of the decisions Lukáš put off; a file nobody can read puts nothing off."""
    d = J.read_json(env.path("later.json"))
    return {k: v for k, v in d.items() if J._int(v)} if isinstance(d, dict) else {}


def put_later(env, keys, now):
    """The executor of an approved `later` proposal (jarvisops)."""
    keep = {k: v for k, v in read_later(env).items() if now - v < LATER_KEEP_MS}
    J.atomic_write(env.path("later.json"), json.dumps(dict(keep, **{k: now for k in keys})))


def _order(d):
    group = 0 if d["kind"] in DIALOGS else 1 if d["kind"] == "need" and d["blocks"] else 3 if d["kind"] == "limit" else 2
    return (bool(d["settled"]), group, not d["fav"], d["kind"] == "maybe", d["since"] or 0, d["name"])


def decisions(env, now, sessions, git=True):
    """[{name, short, kind, text, since, ageMs, title, bg, q, blocks, reset, fav, sure, settled, key}] in the order Lukáš
    should take them. `settled`: True = probably done already, None = git was not asked yet (git=False, the daemon's
    tick), False. Session texts are escaped, still DATA."""
    favs = favorites(env)
    rows = []
    for name, s in sessions.items():
        if not isinstance(s, dict) or s.get("self") or s.get("state") in ("gone", "missing", "dead"):
            continue
        rows += [dict(d, name=name) for d in _of_session(s, now)]
    try:
        for n in needs(env, sessions, now):
            rows.append(dict(n, kind="need", text=J.safe_text(n.get("text"), J.QUESTION_MAX),
                             blocks=J.safe_text(n.get("blocks"), 80)))
    except Exception:  # noqa: BLE001  a broken goal ledger must not hide the dialogs and the questions
        pass
    pushed = Pushed(env)
    ask = [(sessions[d["name"]].get("cwd"), d["commits"]) for d in rows if d.get("commits")]
    if git and ask:
        pushed.look([(c, x) for c, x in ask if c], now)
    out, later = [], read_later(env)
    for d in rows:
        s = sessions.get(d["name"]) or {}
        settled = pushed.known(s.get("cwd"), d["commits"], now) if d.get("commits") and s.get("cwd") \
            else bool(d.get("settled"))
        since = J._int(d.get("since"))
        d = {"name": d["name"], "short": s.get("short") or J.short_name(d["name"]), "kind": d["kind"], "text": d["text"],
             "since": since, "ageMs": now - since if since else None, "title": s.get("title"), "bg": False,
             "q": d.get("q"), "blocks": d.get("blocks") or "", "reset": d.get("reset"), "id": d.get("id"),
             "fav": d["name"] in favs, "sure": d["kind"] != "maybe", "settled": settled, "holds": bool(d.get("holds"))}
        d["key"] = _key(d)
        d["later"] = d["key"] in later
        out.append(d)
    out.sort(key=_order)
    count, kept = {}, []
    for d in out:
        free = d["holds"] or d["later"]  # what he put off must not hide what the session asks now
        count[d["name"]] = count.get(d["name"], 0) + (not free)
        if free or count[d["name"]] <= PER_SESSION:
            kept.append(d)
    return kept


def wanted(sessions):
    """[(cwd, commits)] the settled check needs, for the daemon's thread."""
    return [(s["cwd"], s["ask"]["commits"]) for s in sessions.values()
            if isinstance(s, dict) and s.get("cwd") and isinstance(s.get("ask"), dict) and s["ask"].get("commits")]


# ---------------------------------------------------------------------------------------------------------- the morning

TZ = "Europe/Prague"        # the box runs in UTC, Lukáš does not; $JARVIS_TZ for a test
FROM_H, LATEST_H, TO_H = 5, 9, 20
QUIET_MS = 5 * 3600 * 1000
POLL_MS = 60 * 1000
# a client that only (re)connected answers the terminal's questions at once: that is no hand on the keyboard
ATTACH_MS = 30 * 1000
NIGHT_MS = 12 * 3600 * 1000
GIT_WAIT_MS = 30 * 1000
SAY_N = 3
SIZES = (110, 70, 40, 0)


def local(env, ms):
    """The wall clock Lukáš lives by."""
    try:
        import zoneinfo
        return datetime.datetime.fromtimestamp(ms / 1000, zoneinfo.ZoneInfo(env.environ.get("JARVIS_TZ") or TZ))
    except Exception:  # noqa: BLE001  no tz data: the box's own time
        return datetime.datetime.fromtimestamp(ms / 1000)


def _said(d, size):
    import jarvisalert as JA
    q = JA.question_text(d["text"], size) if size and d["kind"] in ("question", "maybe", "need") else ""
    what = {"perm": "chce povolení", "ask": "se ptá", "waiting": "čeká na dialog", "question": "se ptá",
            "maybe": "asi čeká na vás", "need": "potřebuje rozhodnout"}[d["kind"]]
    return f"{J.safe_name(d['short'])} {what}" + (f": «{q}»" if q else "")


def _aged(d):
    return d["ageMs"] is not None and d["ageMs"] > OLD_MS


def _stays(d):
    """An old one that something waits for is never put off: the question about the old ones says only their count."""
    return d["kind"] not in DIALOGS and bool(d["holds"] or d["blocks"])


def split(rows):
    """(fresh, stuck, old) of what is still to decide: the fresh ones certain before "asi"; `stuck` = dialogs older than
    OLD_MS, never offered for later (the session stands until he answers); `old` = the rest of that age. An old one that
    blocks something or holds a goal stays among the fresh."""
    todo = [d for d in rows if not d["settled"] and d["kind"] != "limit" and not d.get("later")]
    return (sorted((d for d in todo if not _aged(d) or _stays(d)), key=lambda d: not d["sure"]),
            [d for d in todo if _aged(d) and d["kind"] in DIALOGS],
            [d for d in todo if _aged(d) and d["kind"] not in DIALOGS and not _stays(d)])


def later_sentence(n):
    """The sentence Lukáš says yes to; it ends the morning line."""
    import jarviswatch as JW
    what = "jedno rozhodnutí starší" if n == 1 else f"{JW._num(n, 'n')} rozhodnutí {J.plural(n, '', 'starší', 'starších')}"
    return f"Mám {what} než tři dny odložit, dokud v {'něm' if n == 1 else 'nich'} nebude něco nového? Ano?"


def morning_text(env, rows, now, proofs=(), stopped=(), goals=(), ask=""):
    """The one line, or None when there is nothing to decide and nothing new. Never longer than an alert may be. `ask`: the
    question about the old ones; the line ends with it whole, only what is before it is ever cut."""
    import jarvisalert as JA
    import jarviswatch as JW
    todo, stuck, old = split(rows)
    rows = [d for d in rows if not d.get("later")]
    limits = [d for d in rows if d["kind"] == "limit"]
    # a commit on origin proves the push, not that nothing else was asked: said, by names only
    settled = [d for d in rows if d["settled"] and (d["holds"] or not _aged(d))]
    held = [d for d in settled if d["holds"]]  # D4: only its lead can close it, and the goal stands until then
    guessed = held or any(d["kind"] != "need" for d in settled)  # another need he wrote after is no reason for a line
    if not (todo or stuck or old or guessed or limits or proofs or stopped or goals):
        return None
    n, unsure = len(todo), sum(1 for d in todo if not d["sure"])
    head = "Dobré ráno, pane." if local(env, now).hour < 11 else "Dobrý den, pane."
    tail = []
    if stuck:
        tail.append("Déle než tři dny stojí na dialogu: " + _first3(J.safe_name(d["short"]) for d in stuck) + ".")
    if proofs:
        tail.append("Přes noc hotovo s důkazem: " + _first3(proofs) + ".")
    # a goal's end is the lead's word, never a proof
    for what, cz in (("done", "Podle vedení hotové cíle: "), ("stands", "Cíle, které stojí: "), ("moved", "Cíle s posunem: ")):
        names = [f"„{g['title']}“" for g in goals if g["what"] == what]
        if names:
            tail.append(cz + _first3(names) + ".")
    pushes = sum(g["pushes"] for g in goals)
    if pushes:
        tail.append(f"Popohnal jsem {pushes}×.")
    for ds, cz in ((held, "Zřejmě vyřízené, ale cíl na tom dál stojí: "), ([d for d in settled if not d["holds"]], "Zřejmě vyřízené: ")):
        if ds:
            tail.append(cz + _first3(J.safe_name(d["short"]) for d in ds) + ".")
    if limits:
        tail.append("Na limitu stojí: " + _first3(d["short"] for d in limits) + ".")
    if stopped:
        tail.append("Přes noc skončil Claude v: " + _first3(stopped) + ".")

    def line(size, k):
        parts = [head]
        if n:
            guess = f", z toho {JW._num(unsure, 'n')} jen asi" if 0 < unsure < n else ""  # each of them says "asi" itself
            more = f"; a {n - k} {J.plural(n - k, 'další', 'další', 'dalších')}" if n > k else ""
            parts.append(f"{J.plural(n, 'Čeká', 'Čekají', 'Čeká')} {JW._num(n, 'n')} "
                         f"rozhodnutí{guess}: "
                         + "; ".join(_said(d, size) for d in todo[:k]) + more + ".")
        return " ".join(parts + tail)
    k = min(n, SAY_N)
    end = ask or (f"Rozhodnutí starších než tři dny: {JW._num(len(old), 'n')}." if old else "")
    room = JA.TEXT_MAX - (len(end) + 1 if end else 0)
    text = next((t for t in (line(size, k) for size in SIZES) if len(t) <= room), line(0, min(k, 1)))
    if len(text) > room:
        text = text[:room - 1].rstrip() + "…"
    return f"{text} {end}".strip()


def _first3(names):
    names = list(dict.fromkeys(names))
    k = len(names) - 3
    return ", ".join(names[:3]) + (f" a {k} {J.plural(k, 'další', 'další', 'dalších')}" if k > 0 else "")


class Morning:
    """jarvis-d's half: one line a day through the alerts file, a template of this file (no wake, no claude). It goes with
    Lukáš's first sign of life after QUIET_MS, from FROM_H on, at LATEST_H at the latest; quiet mode holds it until it
    ends (after TO_H the day is let go). `state` rides in d-state.json, the day is saved BEFORE the line goes out: a crash
    in between loses that line, it never says it twice."""

    def __init__(self, env, state=None, mail=None, log=None, persist=None, activity=None):
        import jarvismail as M
        self.env = env
        self.mail = mail or M.Mail(env)
        self.log = log or (lambda msg: None)
        self.persist = persist or (lambda: None)
        self.activity = activity or self._activity
        st = state if isinstance(state, dict) else {}
        self.s = {"day": st.get("day") if isinstance(st.get("day"), str) else None,
                  "seen": J._int(st.get("seen")) or 0, "due": J._int(st.get("due")) or 0}
        self.polled = 0
        self.thread = None

    @property
    def state(self):
        return self.s

    def _activity(self):
        """ms of Lukáš's last key in a tmux client or of his last prompt to Jarvis, 0 = unknown. (The prompts in other
        sessions prove nothing: a lead session writes them with the same mark.)"""
        rc, out = self.mail.tmux(["list-clients", "-F", "#{client_activity} #{client_created}"])
        best = 0
        for ln in out.splitlines() if rc == 0 else ():
            f = ln.split()
            if len(f) == 2 and all(x.isdigit() for x in f) and (int(f[0]) - int(f[1])) * 1000 >= ATTACH_MS:
                best = max(best, int(f[0]) * 1000)
        for p in ("last-prompt", "last-prompt.prev"):
            d = J.read_json(self.env.path(p))
            best = max(best, J._int(d.get("at")) or 0 if isinstance(d, dict) else 0)
        return best

    def tick(self, sessions, now):
        """True when the state changed."""
        before = dict(self.s)
        t = local(self.env, now)
        day, s = t.strftime("%Y-%m-%d"), self.s
        if s["day"] is None:
            # the first run ever: a day already past its hour is no news
            s["day"] = day if t.hour >= LATEST_H else ""
        if now - self.polled >= POLL_MS:
            self.polled = now
            act = min(self.activity(), now)
            woke = act > s["seen"] and s["seen"] and act - s["seen"] >= QUIET_MS and now - act < QUIET_MS
            s["seen"] = max(s["seen"], act)
            if woke and s["day"] != day and FROM_H <= local(self.env, act).hour < LATEST_H:
                s["due"] = s["due"] or now
        if s["day"] != day and not s["due"] and LATEST_H <= t.hour < TO_H:
            s["due"] = now
        if s["due"]:
            if local(self.env, s["due"]).strftime("%Y-%m-%d") != day or t.hour >= TO_H:
                s["due"] = 0
            elif not self._quiet(now) and self._git_ready(sessions, now):
                s.update(day=day, due=0)
                self._send(sessions, now)
        return self.s != before

    def _quiet(self, now):
        import jarvisalert as JA
        return JA.read_mode(self.env, now)[0] == "dnd"

    def _git_ready(self, sessions, now):
        """Whether the push questions have their answer from git; a thread asks, the tick never waits. After GIT_WAIT_MS
        the line goes without it."""
        want = wanted(sessions)
        p = Pushed(self.env)
        if all(p.known(c, x, now) is not None for c, x in want):
            return True
        if now - self.s["due"] >= GIT_WAIT_MS:
            return True
        if not (self.thread and self.thread.is_alive()):
            self.thread = threading.Thread(target=p.look, args=(want, now), daemon=True)
            self.thread.start()
        return False

    def _ask(self, ops, old, now):
        """The proposal to put the old ones off, or None: nothing old, another question waits for his yes, or he said no in
        the last week. Whatever fails here, the line goes without the question."""
        try:
            if not old or ops.off() or self.mail._pending() or any(
                    r["kind"] == "later" and r["state"] == "rejected" and now - r["updatedAt"] < MAX_AGE_MS for r in ops.all()):
                return None
            detail = "\n".join(_said(d, 80) for d in old)
            return ops.propose("later", "ranní přehled", later_sentence(len(old)), detail, {"keys": [d["key"] for d in old]},
                               None, now)
        except Exception as e:  # noqa: BLE001
            self.log(f"morning ask: {type(e).__name__}: {e}"[:300])
            return None

    def _send(self, sessions, now):
        import jarvisalert as JA
        import jarvisops as JO
        import jarviswatch as JW
        rows = decisions(self.env, now, sessions, git=False)
        try:
            items, _ = JW.notices(self.env, now - NIGHT_MS)
            titles = [JA.clean(i.get("title"), 40) for i in items if i["kind"] == "proof"]
            proofs = [t for t in titles if t and t != J.HIDDEN]
        except Exception:  # noqa: BLE001
            proofs = []
        stopped = [x.get("short") or J.short_name(n) for n, x in sessions.items()
                   if isinstance(x, dict) and not x.get("self") and x.get("state") == "dead"
                   and now - (J._int(x.get("changedAt")) or 0) < NIGHT_MS
                   and x.get("prevState") not in (None, "gone", "missing")]
        try:
            import jarvisgoal as G
            goals = G.news(self.env, now - NIGHT_MS, now)[0]
        except Exception:  # noqa: BLE001
            goals = []
        goals = [g for g in goals if g["what"] in ("done", "stands", "moved") or g["pushes"]]
        ops = JO.Ops(self.env, mail=self.mail)
        prop = self._ask(ops, split(rows)[2], now)
        text = morning_text(self.env, rows, now, proofs, stopped, goals, prop["title"] if prop else "")
        self.persist()
        if text:
            JA.AlertFile(self.env).write(JA.alert_line(JA.new_id("a", now), "jask" if prop else "jsay", now, text))
            self.log("morning: sent")
            if prop:
                ops.asked(prop["id"], now)  # after the line: only a sentence he got may be answered
