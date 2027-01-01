"""Jarvis F6b (R2+R3): the goals of the lead sessions, and pushing an approved one on.

Shared by `cr_goal.py` (the CLI), `jarvisops.py` (the proposal kind `goal`), `jarvismail.py` (the last check before a
push is pasted), `jarvis_d.py` (GoalWorker), `jarvisdecide.py` and `cr_digest.py` (what they show). One goal = one lead
session; no steps, no members.

`<state>/goals.jsonl` holds EVENTS, appended under flock (`goals.lock`, 0600); a goal's state is their fold:
  open     title, ac, lead (tmux name), base (without `--u-<account>`), cwd (realpath), notes, by; again on the same id = an
           edit, and a changed title or ac ends the approval
  status   text, waits none|session|ci, on      need  n, text, blocks, reversible      met  n
  approve  scope (`scope_of`), until, via (x-…)   pause   take from, to   done / drop text   push m, kind, key
A line that cannot be read, or that names no goal, may have been anything: it PAUSES every goal approved before it.

Approval: only Lukáš's yes to an `x-…` proposal of kind `goal` (his "ano" in Jarvis's pane or the app's card), at most
APPROVE_MS. There is no other way in this code; a determined session of the same uid could still write the file itself, so
jarvis-d tells Lukáš about EVERY approval it finds here (GoalWorker._announce), and nobody pushes before it did (`told`).

A push is one fixed line of this file (`push_text`): the only foreign words in it are the approved title. It needs a sign the
lead gave itself: `mandate` an open `need --reversible`, `unblocked` a `status --waits` that is over, and given AFTER Lukáš's last
word to that session, whatever way it came (E1, `last_turn`): what he said may have answered it or stopped it. A lead that just
stopped gets nothing, its goal is shown as standing (D1): no reading of its free text is sure enough. `check` decides, the
same for jarvis-d and for `cr-goal push`, and once more right before the paste (jarvismail). Whatever is not sure is a no.
"""
import contextlib
import fcntl
import hashlib
import json
import os
import re
import time
import unicodedata

import jarvislib as J

ID_RE = re.compile(r"g-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}")
NEED_RE = re.compile(r"n-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}")
KINDS = ("mandate", "unblocked")
WAITS = ("none", "session", "ci")

TITLE_MAX = 60      # whole in the push line (LINE_MAX) and in the sentence Lukáš approves
AC_MAX = 500
TEXT_MAX = 300
BLOCKS_MAX = 120
NEED_KEEP_MS = 7 * 86400 * 1000     # among Lukáš's decisions, like a question
NOTES_MAX = 300
DRAFTS_MAX = 30
NEEDS_OPEN_MAX = 10
NEEDS_MAX = 50
APPROVE_MS = 7 * 86400 * 1000
PER_PROPOSAL = 3

COMPACT_BYTES = 1024 * 1024
FULL_BYTES = 2 * 1024 * 1024
READ_MAX = 8 * 1024 * 1024
CLOSED_KEEP_MS = 30 * 86400 * 1000

IDLE_MS = 30 * 60 * 1000        # the lead stands at least this long
GAP_MS = 30 * 60 * 1000         # between two automatic lines to one session, whatever their kind
HUMAN_MS = 30 * 60 * 1000       # Lukáš wrote there
CLIENT_MS = 10 * 60 * 1000      # his window there was opened or typed in
MOVE_MS = 5 * 60 * 1000         # a session that has just gone may come back under another account
SAME_MAX = 2                    # pushes without a change of the goal
GOAL_MAX = 6                    # pushes of one goal in all
DAY_MAX = 20
WEEK_MAX, FIVE_MAX = 90, 85
USAGE_FRESH_S = 15 * 60
TTL_MS = 10 * 60 * 1000


class Refused(Exception):
    def __init__(self, why, code="refused", kind=None):
        super().__init__(why)
        self.code, self.kind = code, kind


# ---------------------------------------------------------------------------------------------------------- small things

def base_of(name):
    """The name without the account `prepni-ucet.sh` puts at its end."""
    return name.split("--u-", 1)[0]


def lead_say(name):
    """The lead as Lukáš is told it, never cut (jarvislib.short_name stops at 40 characters)."""
    folder, alias, _ = J.parse_name(base_of(name))
    return J.safe_name(alias or folder, 200)


def scope_of(g):
    """What an approval is for: the title, the criteria, the lead's name without its account, its folder."""
    raw = json.dumps([g["title"], g["ac"], g["base"], g["cwd"]], ensure_ascii=False)
    return hashlib.sha256(raw.encode("utf-8", "surrogatepass")).hexdigest()


def claude_above(env):
    """Is a claude among the ancestors of this process? The variable CLAUDECODE is one `env -u` away, this is not."""
    table = env.proc_table()
    live = {r.pid for r in J.read_registry(env) if r.alive}
    q = env.ppid(env.my_pid)
    for _ in range(64):
        if q is None or q <= 1:
            return False
        if q in live or J.is_claude_comm((table.get(q) or (0, ""))[1]):
            return True
        q = env.ppid(q)
    return True  # an endless chain: not known


def who(env, m):
    """('jarvis' | 'session', tmux name, realpath of its cwd) of the claude this process runs UNDER (a pane somebody split
    off that session is not it), ('lukas', None, None) for a shell with no claude above, else Refused."""
    name, why = m.caller_session()
    if why is None:
        t = m.resolve_target(name)
        if not isinstance(t, str) and J.is_descendant(env, env.my_pid, t.pid):
            if name == J.read_self(env):
                return "jarvis", name, None
            if not name.startswith(J.SERVER_PREFIX) or not t.reg.cwd:
                raise Refused("cíl vede jen claude-server-* session se známou složkou")
            return "session", name, os.path.realpath(t.reg.cwd)
    if env.environ.get("CLAUDECODE") or claude_above(env):
        raise Refused("nepoznám, která session volá (příkaz musí běžet pod jejím claude)")
    return "lukas", None, None


# ---------------------------------------------------------------------------------------------------------- the ledger

def _str(e, *keys):
    return all(isinstance(e.get(k), str) and e[k] for k in keys)


def _valid(e):
    ev = e.get("ev")
    if not ID_RE.fullmatch(str(e.get("id"))) or not isinstance(e.get("at"), int):
        return False
    return {"open": lambda: _str(e, "title", "ac", "lead", "base", "cwd"),
            "status": lambda: _str(e, "text") and e.get("waits") in WAITS,
            "need": lambda: _str(e, "text") and NEED_RE.fullmatch(str(e.get("n"))) and isinstance(e.get("reversible"), bool),
            "met": lambda: _str(e, "n"),
            "approve": lambda: _str(e, "scope", "via") and isinstance(e.get("until"), int),
            "pause": lambda: True,
            "take": lambda: _str(e, "from", "to"),
            "done": lambda: True, "drop": lambda: True,
            "push": lambda: _str(e, "m", "kind", "key")}.get(ev, lambda: False)()


def fold(events):
    """{id: goal}. An event is a dict, or None for a line nobody could read."""
    goals = {}
    for e in events:
        ok = isinstance(e, dict) and _valid(e)
        g = goals.get(e["id"]) if ok else None
        if not ok or (g is None and e["ev"] != "open"):
            for x in goals.values():
                if x["approve"] and not x["paused"]:
                    x["paused"] = "broken"
            continue
        ev, at = e["ev"], e["at"]
        if g is None:
            goals[e["id"]] = {
                "id": e["id"], "title": e["title"], "ac": e["ac"], "lead": e["lead"], "base": e["base"], "cwd": e["cwd"],
                "notes": e.get("notes"), "by": e.get("by"), "state": "open", "created": at, "updated": at,
                "approve": None, "paused": None, "needs": [], "waits": "none", "on": None, "status": None, "statusAt": None,
                "pushes": [], "closedAt": None, "result": None}
            continue
        if g["state"] != "open":
            continue
        g["updated"] = at
        if ev == "open":
            old = scope_of(g)
            g.update(title=e["title"], ac=e["ac"], notes=e.get("notes") or g["notes"])
            if scope_of(g) != old:
                g["approve"] = None
        elif ev == "status":
            g.update(status=e["text"], statusAt=at, waits=e["waits"], on=e.get("on"))
        elif ev == "need":
            g["needs"].append({"n": e["n"], "text": e["text"], "blocks": e.get("blocks") or "",
                               "reversible": e["reversible"], "at": at, "met": None})
        elif ev == "met":
            for n in g["needs"]:
                if n["n"] == e["n"]:
                    n["met"] = n["met"] or at
        elif ev == "approve":
            if e["scope"] == scope_of(g):  # one of another revision approves nothing
                g["approve"] = {"at": at, "until": min(e["until"], at + APPROVE_MS), "via": e["via"], "scope": e["scope"]}
                g["paused"] = None
        elif ev == "pause":
            g["paused"] = str(e.get("by") or "?")
        elif ev == "take":
            g["lead"] = e["to"]
        elif ev == "push":
            g["pushes"].append({"at": at, "m": e["m"], "kind": e["kind"], "key": e["key"]})
        else:
            g.update(state="done" if ev == "done" else "dropped", closedAt=at, result=e.get("text"))
    return goals


def approved(g, now):
    a = g["approve"]
    return bool(g["state"] == "open" and not g["paused"] and a and a["at"] - 60000 <= now < a["until"])


def told_key(g):
    a = g["approve"]
    return f"{g['id']}|{a['at']}|{a['via']}|{a['scope']}"


UNTOLD = "schválení ještě neohlásil jarvis-d (udělá to do minuty)"


def told(env, g):
    """Did jarvis-d tell Lukáš about this approval? A line somebody wrote into the file by hand pushes nothing before."""
    d = J.read_json(env.path("d-state.json"), {})
    seen = ((d.get("goals") or {}).get("told") or []) if isinstance(d, dict) else []
    return bool(g["approve"]) and told_key(g) in seen


def open_needs(g):
    return [n for n in g["needs"] if not n["met"]] if g["state"] == "open" else []


def change_key(g):
    """What the lead wrote on its goal, so that a push after nothing new is known as one."""
    raw = json.dumps([sorted({(n["text"], bool(n["met"])) for n in g["needs"]}), g["status"], g["waits"], g["on"]],
                     ensure_ascii=False)
    return hashlib.sha256(raw.encode("utf-8", "surrogatepass")).hexdigest()[:16]


class Goals:
    def __init__(self, env):
        self.env = env
        self.file = env.path("goals.jsonl")

    @contextlib.contextmanager
    def lock(self):
        os.makedirs(self.env.state_dir, mode=0o700, exist_ok=True)
        fd = os.open(self.env.path("goals.lock"), os.O_RDWR | os.O_CREAT, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            yield
        finally:
            os.close(fd)

    def exists(self):
        return os.path.exists(self.file)

    def events(self):
        """Every line in order, None for one that is no JSON object. A file too big to be ours reads as nothing at all."""
        try:
            with open(self.file, "rb") as f:
                raw = f.read(READ_MAX + 1)
        except OSError:
            return []
        if len(raw) > READ_MAX:
            return []
        out = []
        for line in raw.decode("utf-8", "replace").split("\n"):
            if not line.strip():
                continue
            try:
                d = json.loads(line)
            except ValueError:
                d = None
            out.append(d if isinstance(d, dict) else None)
        return out

    def all(self):
        return fold(self.events())

    def get(self, gid):
        return self.all().get(gid)

    def append(self, build):
        """`build(goals)` -> the event(s) to write, or it raises Refused; all under one lock. Returns what was written."""
        with self.lock():
            now = self.env.now_ms()
            size = J._size(self.file) if self.exists() else 0
            if size > COMPACT_BYTES:
                self._compact(now)
                size = J._size(self.file)
            evs = build(self.all())
            evs = evs if isinstance(evs, list) else [evs]
            if size > FULL_BYTES and any(e["ev"] in ("open", "status", "need") for e in evs):
                raise Refused("kniha cílů je plná; hotové cíle uzavři (done, drop)")
            evs = [dict({"v": 1, "at": now}, **e) for e in evs]
            data = "".join(json.dumps(e, ensure_ascii=False, separators=(",", ":")) + "\n" for e in evs).encode()
            fd = os.open(self.file, os.O_RDWR | os.O_APPEND | os.O_CREAT, 0o600)
            try:
                end = os.fstat(fd).st_size
                if end and os.pread(fd, 1, end - 1) != b"\n":
                    data = b"\n" + data  # a torn last line must not swallow this one
                os.write(fd, data)
                os.fsync(fd)
            finally:
                os.close(fd)
        return evs

    def _compact(self, now):
        """Under lock(): the goals closed long ago and the statuses written over since go. What a broken line did stays."""
        evs = self.events()
        if not evs:
            return
        goals = fold(evs)
        keep = {i for i, g in goals.items() if g["state"] == "open" or now - (g["closedAt"] or 0) < CLOSED_KEEP_MS}
        last = {e["id"]: i for i, e in enumerate(evs) if isinstance(e, dict) and e.get("ev") == "status" and _valid(e)}
        out = [e for i, e in enumerate(evs) if isinstance(e, dict) and _valid(e) and e["id"] in keep
               and (e["ev"] != "status" or last[e["id"]] == i)]
        out += [{"v": 1, "at": now, "id": i, "ev": "pause", "by": goals[i]["paused"]} for i in sorted(keep)
                if goals[i]["paused"] and goals[i]["state"] == "open"]
        J.atomic_write(self.file, "".join(json.dumps(e, ensure_ascii=False, separators=(",", ":")) + "\n" for e in out))


def lead_goal(goals, name):
    return next((g for g in goals.values() if g["state"] == "open" and g["lead"] == name), None)


def off_file(env):
    return os.path.exists(env.path("push.off"))


# ---------------------------------------------------------------------------------------------------------- the proposal

# I13: more words the prompt hooks of the target take for a mode (jarvislib._OMC_WORDS has the rest)
MODES = re.compile(r"\bultra(?:goal|qa)|\b(?:ccg|tdd|deslop|anti-slop|deepsearch|e2e)\b|\bdeep[- ](?:interview|analy)|\bthink\b"
                   r"|\bfull auto", re.IGNORECASE)


def plain(title):
    """Is the title shown, said and pushed exactly as it was written? One jarvislib.safe_text would change (an order, a mode
    word of the prompt hooks, brackets, fancy quotes) is refused: Lukáš approves the words he gets."""
    return bool(title) and len(title) <= TITLE_MAX and J.safe_text(title, 10 ** 4) == title and not MODES.search(title)


def high_impact(g, alias=None):
    import jarvismail as M
    return any(M.HIGH_IMPACT.search(x or "") for x in (g["lead"], alias, g["cwd"], g["title"]))


TOLD = "dostane o tom zprávu"


def sentence(gs):
    """The one sentence Lukáš approves: every title and every lead whole, the rule that comes with it, and (F9) which lead
    gets a message about it: the one Jarvis opened the goal for."""
    def one(g):
        return f'"{g["title"]}" (vede {lead_say(g["lead"])}{", " + TOLD if g.get("by") == "jarvis" else ""})'
    names = [one(g) for g in gs]
    what = names[0] if len(names) == 1 else ", ".join(names[:-1]) + " a " + names[-1]
    return (f"Smím do hotova, nejdéle týden, hlídat a popohánět {what}? "
            f"Co je vratné, {'rozhodne sama' if len(gs) == 1 else 'rozhodnou samy'}. Ano?")


def proposal(gs):
    """(sentence, detail, {id: scope}) or Refused."""
    import jarvismail as M
    for g in gs:
        if not plain(g["title"]) or J.safe_text(g["ac"]) in ("", J.HIDDEN):
            raise Refused(f"cíl {g['id']} má v názvu nebo v kritériích text, který vypadá jako pokyn; Lukášovi ho nepředložím, "
                          f"ať ho vedení přepíše")
        if high_impact(g):
            raise Refused(f"cíl {g['id']} se týká PROD/DB-/deploy/Proxmox; popohánět ho nesmím, jen ho sleduj")
    say = sentence(gs)
    if len(say) > M.SAY_MAX:
        raise Refused(f"věta by měla {len(say)} znaků a celá by nešla říct; navrhni cílů méně")
    detail = "\n".join(f"Cíl: {J.safe_text(g['title'], 10 ** 4)}\nHotovo, když: {J.safe_text(g['ac'], AC_MAX)}\n"
                       f"Vede: {lead_say(g['lead'])} ({J.safe_text(g['cwd'], 200)})" for g in gs)
    return say, detail, {g["id"]: scope_of(g) for g in gs}


def lead_text(title):
    """F9: the fixed message to the lead of an approved goal Jarvis opened."""
    return (f"Lukáš schválil, že u tebe hlídám cíl «{J.safe_text(title, 10 ** 4)}». Není to nový úkol ani souhlas s čímkoli jiným. "
            "Až budeš potřebovat jeho rozhodnutí, zapiš ho: cr-goal need \"otázka\", u vratné věci přidej --reversible. "
            "Čekáš-li na jinou session nebo na CI: cr-goal status \"stav\" --waits session:jméno nebo ci. Až bude hotovo: "
            "cr-goal done \"důkaz\".")


IDEAS_MAX = 2
IDEA_WORD_MS = 24 * 3600 * 1000
IDEA_REST_MS = 7 * 86400 * 1000


def ideas(env, m, sessions, now, ops):
    """F9: whose goal Jarvis may propose today by himself: [{"name", "short", "goal": g-… or None, "kind"}], at most IDEAS_MAX.
    First a lead's own draft no proposal had yet, then a session without a goal where Lukáš spoke in the last day (★
    first). Never one that may not get mail, a high-impact one, one that stands on a dialog, or one Jarvis offered a goal in the
    last IDEA_REST_MS. A "no" to any goal gives a week without ideas."""
    import jarvisdecide as JD
    recs = [r for r in ops.all() if r["kind"] == "goal"]
    if any(r["state"] == "rejected" and now - r["updatedAt"] < IDEA_REST_MS for r in recs):
        return []
    goals = Goals(env).all()
    offered = {i for r in recs for i in (r.get("args") or {}).get("goals") or ()}

    def fit(name):
        s = sessions.get(name)
        return bool(isinstance(s, dict) and name.startswith(J.SERVER_PREFIX) and not s.get("self") and s.get("cwd")
                    and s.get("state") not in ("gone", "dead", "missing", "waiting") and m.allowed(name)
                    and not high_impact({"lead": name, "cwd": s["cwd"], "title": ""}, s.get("alias")))

    def row(name, gid=None):
        return {"name": name, "short": sessions[name].get("short") or J.short_name(name), "goal": gid, "kind": "idle"}
    out = []
    for g in goals.values():
        if g["state"] == "open" and g["by"] == "lead" and not g["approve"] and not g["paused"] and g["id"] not in offered \
                and fit(g["lead"]):
            try:
                proposal([g])
            except Refused:
                continue
            out.append(row(g["lead"], g["id"]))
    mine = [g for g in goals.values() if g["by"] == "jarvis"]
    if not any(g["created"] >= midnight(now) for g in mine):  # cr-goal open lets him make one a day
        taken = {g["base"] for g in goals.values() if g["state"] == "open"} | {
            g["base"] for g in mine if now - g["created"] < IDEA_REST_MS}
        favs = JD.favorites(env)
        free = [n for n in sessions if fit(n) and base_of(n) not in taken
                and now - (J._int(sessions[n].get("lastWordMs")) or 0) < IDEA_WORD_MS]
        out += [row(n) for n in sorted(free, key=lambda n: (n not in favs, -sessions[n]["lastWordMs"]))]
    return out[:IDEAS_MAX]


def close_drafts(env, now):
    """F9: a goal Jarvis opened and nobody touched since is closed once its proposal ended without a yes (or none came in a
    day): old drafts would fill DRAFTS_MAX and shut the leads out."""
    import jarvisops as JO
    state = {}
    for r in JO.Ops(env).all():
        if r["kind"] == "goal":
            state.update({i: r["state"] for i in (r.get("args") or {}).get("goals") or () if state.get(i) not in (
                "proposed", "approved", "running")})

    def over(g):
        s = state.get(g["id"])
        return g["state"] == "open" and g["by"] == "jarvis" and g["updated"] == g["created"] and (
            s in ("rejected", "expired") or s not in ("proposed", "approved", "running")
            and now - g["created"] > JO.GOAL_STAND_MS)
    if any(over(g) for g in Goals(env).all().values()):
        Goals(env).append(lambda goals: [{"ev": "drop", "id": i, "by": "jarvis-d"} for i, g in goals.items() if over(g)])


def approve(env, scopes, via):
    """The executor of an approved proposal: every goal is exactly what the sentence said, or nothing happens. Its titles."""
    def build(goals):
        now = env.now_ms()
        for gid, scope in scopes.items():
            g = goals.get(gid)
            if not g or g["state"] != "open" or scope_of(g) != scope:
                raise Refused("Cíl se od návrhu změnil nebo skončil, nic jsem neschválil.")
        titles.extend(goals[i]["title"] for i in scopes)
        return [{"id": i, "ev": "approve", "scope": s, "until": now + APPROVE_MS, "via": via} for i, s in scopes.items()]
    titles = []
    if not isinstance(scopes, dict) or not scopes or len(scopes) > PER_PROPOSAL:
        raise Refused("Návrh nemá cíle, nic jsem neschválil.")
    Goals(env).append(build)
    return titles


# ---------------------------------------------------------------------------------------------------------- may it be pushed

# What a push must never seem to allow, on jarvismail.yes_fold, by stems. Too wide on purpose: a needless no only puts the
# goal among Lukáš's decisions.
TOPIC = re.compile(
    r"nasad|nasaz|deploy|\bvyda|\bvydej|\bvydej|releas|\bship|\bven\b|\bpush|merg|slouc|sluc|slit|smaz|\bmaz[aeu]|vymaz|uklid|ukliz"
    r"|odstran|zahod|\bvyhod(?:i\w*|te|me)?\b|\bvyhaz|vyprazd|\bodeb[ei]r|\bdrop|truncat|\brm\b|delet|remov|wipe|purge|format(?:uj|ov)"
    r"|\bprod(?!ukt|ucts?\b|uce|ej|l)|\bostr|kubectl|proxmox|\bdb-|migrac|migrat|rollback|revert|reset|force"
    r"|restart|reboot|vypn|vypin|odstav|odpoj|vypad(?:ek|k|n)|zastav|\bstop|\bkill|plat(?:b|eb|it|im)|nakup|\bkoup|utrat|objedn"
    r"|predplat|faktur|kredit|hesl|passw|\bklic(?:e|i|u|em|ich|um)?\b|token|secret|tajem|credential|instal|zverejn|publik|publish"
    r"|\be?-?mail|odesl|odesil"
    r"|\bzrus|vycist|\bprepis(?!ovac)|\bprepsat|\bnahra(?!z|d)|\bo?tag(?:nu|uj)")
# the turn waits for somebody's word; H3's list, and whatever speaks TO him. No word here is said to a machine only.
CONSENT = re.compile(
    r"\bano\b|potvrd|potvrz|schval|souhlas|\bmam\b|\bchces|\bchcete|\bpockam|\brekni|\brekne|\bnapis|\bodpove|rozhodn|dej(?:te)?\s+(?:mi\s+)?vedet"
    r"|\bna\s+(?:tobe|tebe|vas|lukas)|should i|shall i|let me know|\bconfirm|approv|your (?:ok|go|call|decision)"
    r"|\bkyvn|odkyv|pozehn|svolen|\bdovol|\bpovol|pokyn|uvazen|\bozvi|\bdej(?:te)?\b|\bstaci\b|zelenou|\bsignal\b"
    r"|(?:bud\w*|nic) proti|\b(?:tebe|tebou|tobe|vas|vam|vami|vas(?:e|i|im|eho|emu|ich)|tv(?:uj|oj\w*|eho|emu|em|ym\w*|ych|e|ou|a|i))\b"
    r"|\bsign(?:ed)?[- ]?off|\bzelen\w* od\b|\b(?:mohu|muzu|muzeme|smim) pokracovat"
    r"|\blukas|\bpane\b|\byou(?:r|rs)?\b|\bthe word\b|\bhear from\b|\bholding\b|\bgo ahead\b|green ?light"
    r"|\b(?:na|bez|po|az|das|chce\w*|ceka\w*|potrebuj\w*)\b[^.!?\n]{0,30}\bok(?:ay|ej)?\b")
# a verb in the second person ("kývneš", "dáš"), read with its diacritics: without them "dnes" and "čas" would match, too
TO_HIM = re.compile(r"\b(?!(?:náš|spíš|tomáš|mikuláš)\b)\w+(?:eš|íš|áš)\b")
# only for `mandate`, which says "decide it yourself": an end with a condition, a step it is about to take, a shared place
OPEN = re.compile(
    r"\b(?:az|pokud|jestli\w*|kdyz|kdyby\w*|jakmile|dokud|ledaze|if|once|when|until|unless)\b"
    r"|\b(?:jdu|jedu|s?pustim|chystam|hodlam|commitn(?:u|eme|out))\b|\bi(?:['’]| wi)ll\b|\b(?:going|about|ready) to\b"
    r"|server|\bziv(?:y|a|e|ou|em|ych|ym|eho|emu)\b|\blive\b|\bmain\b|\bmaster\b|\btag\b|histori|github|\borigin\b"
    r"|\bposl(?:u|eme|at|i)\b|\bposil(?:am|ame|at|ej)\b")
WAITING = re.compile(r"\bceka(?:m|me|ji|t)?\b|\bwait|\bstoji(?:m|me)?\b|\bvyck|\bpending\b|\bblocked\b")
STOP_SAID = re.compile(r"\bstop|\bpocke|\bzastav|\bprestan|\bnepokrac|\bcekej|\bpauz|\bnech\s+(?:to|toho|byt)|\bkonec\b|\bhold\b|\bwait\b"
                       r"|\bdost\b|\bnedelej|\bstaci\b|\bodloz|\bnech(?:me|te|ej\w*)?\b|\bvydrz|\bdon['’]?t\b|\bdo not\b|\bleave it\b"
                       r"|\bzatim ne\b|\bneres|\bpockame\b|\b(?:s|u)konc(?:i|ete|it|eme)?\b|\bnedelat\b")
# for `unblocked`: a push or a merge that is behind the lead is what it waits after, not what it asks for
_DONE = re.compile(r"\b(?:push(?:nut\w*|nul\w*|ed)|merged|merg(?:nut|nul|ovan)\w*|slouc(?:en|il)\w*|odesla[nl]\w*)\b"
                   r"|\bpo (?:push|merg)\w*|\b(?:push|merge) (?:je |uz )*(?:hotov\w*|probehl\w*|prosel)\b")
_NOT_YET = re.compile(r"\b(?:bud\w*|by|bych\w*|byt|az|jakmile|pokud|kdyz|zbyva\w*|chybi|neni|nejsou|potreb\w*|be|not|needs?|will"
                      r"|once|when|if)\b")


def without_done(folded):
    """`folded` without the words that say a push or a merge is done, in every clause that says nothing else about it."""
    return "".join(c if _NOT_YET.search(c) else _DONE.sub(" ", c) for c in re.split(r"(?<=[.!?\n;,:])", folded))


def _sentences(text):
    import jarvismail as M
    return [(s, " ".join(re.findall(r"\w+", M.yes_fold(s)))) for s in J._SENTENCE_END.split(text)]


def without_needs(text, needs):
    """`text` without the sentences the lead wrote down word for word as a need: only that question is known to be one it
    can take back. Two words ("Můžu to?") name nothing."""
    known = {f for n in needs for _, f in _sentences(n["text"]) if f.count(" ") >= 2}
    return "".join(s for s, f in _sentences(text) if f not in known)


def holds(n):
    """Does the goal stand on this need: only Lukáš can decide it, or it speaks of something that is his alone."""
    import jarvismail as M
    return not n["reversible"] or bool(TOPIC.search(M.yes_fold(n["text"] + "\n" + n["blocks"])))


def mail_words(recs, name=None):
    """[(id, name without its account, ms)] of the mail Lukáš approved (`send` and `answer`, never an automatic line) that reached
    a session, may have (pasted, not confirmed) or is on its way: his yes is his word. ms None = nobody knows when it came."""
    out = []
    for r in recs:
        times = [t for t in (J._int(r.get("deliveredAt")), J._int(r.get("pasteAt"))) if t]
        if not r.get("auto") and (times or r["state"] in ("queued", "delivering", "delivered", "replied")) \
                and base_of(r["to"]) == base_of(name or r["to"]):
            out.append((r["id"], base_of(r["to"]), max(times, default=None)))
    return out


def _stops(text):
    """Does this word of Lukáš's stop the session? None = its text is gone, so nobody knows."""
    import jarvismail as M
    return None if text is None else text.lstrip().startswith(J.ESC) or bool(STOP_SAID.search(M.yes_fold(text)))


def last_turn(path, m=None, name=None):
    """{text, last, since, ends, ms, humanMs, stopped} of the session's last turn, or None when it is not read whole.
    `text` = all of it, `last` = its last block, `since` = everything said since Lukáš's last prompt and `ends` = how the turns
    before the last one ended: a finished task or a push starts a turn, but it answers nothing (U1).
    `humanMs` = the time of Lukáš's last word to it (E1): in the transcript (J.lukas_word) or in the mail he approved (`m`, `name`);
    None = there is none or its time is not known. `stopped` = that word was an Esc or a stop; when its text is gone, it might
    have been, so nothing is known then."""
    if not path:
        return None
    recs = {r["id"]: r for r in m.all()} if m else {}
    turns, seen, word, ms, mids = [], False, None, None, set()  # word = (its ms, _stops)
    whole, newest = J._size(path) <= J.TURN_TAIL_BYTES, 0  # not whole: his last prompt must be in reach
    for line in J.read_tail(path, J.TURN_TAIL_BYTES):
        if not line.startswith("{"):
            continue
        try:
            d = json.loads(line)
        except ValueError:
            continue
        if not isinstance(d, dict) or d.get("isSidechain"):
            continue
        d = J.unqueued(d)
        prompt = d.get("type") == "user" and J._is_prompt(d)
        mid = J.mail_id(d) if prompt else None
        said = J.lukas_word(d)
        his = said is not None
        if mid:
            mids.add(mid)
            his = not (recs.get(mid) or {}).get("auto")  # a line without a record may have been his
            said = m.text_of(mid) if m and his else None
        if his:
            word = (J.handed_ms(d, newest), _stops(said))
        newest = max(newest, J._ts_ms(d.get("timestamp")) or 0)
        if prompt and not (his and said and said.lstrip().startswith(J.ESC)):
            if his:
                turns, whole = [], True
            if not J._starts_no_turn(d):
                turns.append([])
                seen = True
        elif d.get("type") == "assistant" and not d.get("isApiErrorMessage"):
            t = J._assistant_text(d)
            if t:
                turns = turns or [[]]
                turns[-1].append(t)
                ms = J._ts_ms(d.get("timestamp"))
    for mid, _, at in mail_words(recs.values(), name) if name else ():
        # one the transcript does not show: it came into the conversation before this one, or as a queued line
        if mid not in mids and (not word or word[0] is not None and (at is None or at > word[0])):
            word = (at, _stops(m.text_of(mid)))
    human, stopped = word or (None, False)
    if not whole or stopped is None or not seen or not turns or not turns[-1] or not ms:
        return None
    return {"text": "\n\n".join(turns[-1]), "last": turns[-1][-1], "since": "\n\n".join(t for ts in turns for t in ts),
            "ends": [ts[-1] for ts in turns[:-1] if ts], "ms": ms, "humanMs": human, "stopped": stopped}


def turn_refusal(g, kind, turn):
    """None, or (code, why) what the lead's needs and its words since Lukáš's last one say against a push (H3). `mandate` needs
    an open need the lead wrote down as one it can take back (D1), and that covers only the very same question. The sign itself
    (every open need, or the status that waits) must be newer than Lukáš's last word (E1): the same moment or an unknown time is a
    no. `mandate` tells the lead to decide by itself, so any condition, wait or shared place in the end of a turn is a no;
    `unblocked` tells it that what it waited for is over, so a push that is done is none."""
    import jarvismail as M
    needs = open_needs(g)
    if any(not n["reversible"] for n in needs):
        return "need", "čeká na Lukášovo rozhodnutí"
    mandate = kind == "mandate"
    if mandate and not needs:
        return "standing", "vedení skončilo a nezapsalo, co potřebuje"
    word = turn["humanMs"]
    if not word or any((J._int(at) or 0) <= word for at in ([n.get("at") for n in needs] if mandate else [g["statusAt"]])):
        return "standing", "od Lukášova posledního slova vedení nezapsalo, co dál potřebuje"
    ends = "\n\n".join(turn["ends"] + [turn["text"]])
    if any(holds(n) for n in needs) \
            or TOPIC.search(M.yes_fold(ends) if mandate else without_done(M.yes_fold(turn["last"]))):
        return "topic", "mluví o něčem, co čeká na Lukáše (nasazení, push, mazání, produkce, útrata…)"
    since = turn["since"]
    if mandate:
        since, ends = without_needs(since, needs), without_needs(ends, needs)
    if "?" in J._real_questions(since) or J.ask_of(since) or CONSENT.search(M.yes_fold(since)) \
            or TO_HIM.search(unicodedata.normalize("NFC", since).lower()):
        return "question", "od Lukášovy poslední zprávy je v jejích odpovědích otázka nebo čekání na souhlas"
    if mandate and WAITING.search(M.yes_fold(ends)):
        return "question", "píše, že na něco čeká"
    if mandate and OPEN.search(M.yes_fold(ends)):
        return "question", "končí podmínkou nebo krokem, který sám schválit nemůžu"
    return None


def usage_refusal(env, s, usage, now):
    import jarvisacct as JC
    u = (usage or {}).get(JC.slot_of(s, env)) or {}
    age, five, week = u.get("ageS"), u.get("fiveHour"), u.get("sevenDay")
    if not isinstance(age, int) or age > USAGE_FRESH_S or not all(isinstance(v, (int, float)) for v in (five, week)):
        return "čerpání jejího účtu neznám"
    if week >= WEEK_MAX or five >= FIVE_MAX:
        return f"její účet má {week:.0f} % týdne a {five:.0f} % za 5 h"
    return None


def midnight(now):
    lt = time.localtime(now / 1000)
    return int(time.mktime((lt.tm_year, lt.tm_mon, lt.tm_mday, 0, 0, 0, 0, 0, -1)) * 1000)


def auto_gap(m, name, now):
    """None, or (code, why): one automatic line (push, nudge, resume, switch) to a session per GAP_MS, never two at once. It
    holds the push and the nudge, and moves a resume (`gap_end`). The line after an account switch does not wait: it finishes
    a move Lukáš himself ordered; it is only counted."""
    auto = [r for r in m.all() if r.get("auto") and base_of(r["to"]) == base_of(name)]
    if any(r["state"] in ("proposed", "queued", "delivering", "uncertain") for r in auto):
        return "active", "jeden automatický pokyn jí už jde nebo jeho doručení není jisté"
    last = max([J._int(r.get(k)) or 0 for r in auto for k in ("created", "deliveredAt", "pasteAt")], default=0)
    if now - last < GAP_MS:
        return "gap", "automatický pokyn dostala před méně než 30 minutami"
    return None


def gap_end(m, name):
    """When the next automatic line may go to the session: GAP_MS after the last one, or after the last moment a push that is
    still on its way may be pasted. 0 = there was none."""
    last = [J._int(r.get(k)) or 0 for r in m.all() if r.get("auto") and base_of(r["to"]) == base_of(name)
            for k in ("created", "deliveredAt", "pasteAt") + (
                ("expires",) if r["auto"] == "push" and r["state"] in ("queued", "delivering") else ())]
    return max(last) + GAP_MS if last else 0


def limits(m, goals, g, now):
    """None, or (code, why): the counts. A push that never reached the box is no push for the two caps of the goal."""
    gap = auto_gap(m, g["lead"], now)
    if gap:
        return gap
    recs = m.all()
    unsent = {r["id"] for r in recs if r["state"] in ("cancelled", "expired", "dropped") and r.get("pasteAt") is None}
    sent = [p for p in g["pushes"] if p["m"] not in unsent]
    if len(sent) >= GOAL_MAX:
        return "capped", f"popohnal jsem ji už {len(sent)}×, víc nesmím"
    key = change_key(g)
    if sum(1 for p in sent if p["key"] == key) >= SAME_MAX:
        return "capped", f"popohnal jsem ji {SAME_MAX}× a na cíli se nic nezměnilo"
    day = midnight(now)
    if sum(1 for x in goals.values() for p in x["pushes"] if p["at"] >= day) >= DAY_MAX:
        return "day", f"dnes už {DAY_MAX} popohnání, víc ne"
    return None


def wait_over(g, sessions, now, ci=None):
    """Is what the goal waits for over? `ci(goal)` -> 'green' | 'red' | None."""
    if g["waits"] == "ci":
        return bool(ci) and ci(g) in ("green", "red")
    if g["waits"] != "session":
        return False
    # by the name without its account: `prepni-ucet.sh` renames a session that goes on working
    same = [s for n, s in sessions.items() if isinstance(s, dict) and base_of(n) == base_of(g["on"] or "")]
    live = [s for s in same if s.get("state") not in ("gone", "dead", "missing")]
    if not live:
        return now - max([J._int(s.get("changedAt")) or 0 for s in same], default=0) >= MOVE_MS

    def over(s):
        since = J._int(s.get("stateSince")) or 0
        return s.get("state") == "idle" and not s.get("stopBg") and not s.get("attention") and bool(since) \
            and (since >= (g["statusAt"] or 0) or now - since >= IDLE_MS)
    return all(over(s) for s in live)


def ci_seen(env):
    """`ci` for a caller that may not ask GitHub: what jarvis-d last heard about the goal's branch."""
    d = J.read_json(env.path("d-state.json"), {})
    seen = ((d.get("goals") or {}).get("ci") or {}) if isinstance(d, dict) else {}
    return lambda g: (seen.get(g["id"]) or {}).get("res")


def check(env, m, g, now, kind=None, sessions=None, usage=None, fold=None, ci=None, own=None):
    """May the lead of `g` be pushed now? {"kind", "code", "why", "bind"}; `why` None = yes. `own` = the queued record whose
    push is checked again right before its paste or its Enter: the counts and the probe are not asked twice then."""
    def no(code, why):
        return {"kind": kind, "code": code, "why": why, "bind": None}
    import jarvisalert as JA
    import jarviswatch as JW
    if g["state"] != "open":
        return no("closed", "cíl už je uzavřený")
    if g["paused"]:
        return no("paused", "cíl je pozastavený")
    if not approved(g, now):
        return no("draft", "Lukáš ho neschválil nebo schválení vypršelo")
    if m.off():
        return no("off", "Jarvis je vypnutý")
    if off_file(env):
        return no("off", "popohánění je vypnuté (push.off)")
    if JA.read_mode(env, now)[0] == "dnd":
        return no("dnd", "je režim nerušit")
    sessions = JW.sessions_now(env, now) if sessions is None else sessions
    s = sessions.get(g["lead"])
    if not isinstance(s, dict) or s.get("state") in ("gone", "dead", "missing"):
        return no("gone", "vedení neběží")
    if s.get("self") or g["lead"] == J.read_self(env):
        return no("self", "sám sebe nepopoháním")
    if high_impact(g, s.get("alias")):
        return no("impact", "PROD/DB-/deploy/Proxmox")
    if not m.allowed(g["lead"]):
        return no("allow", "není v seznamu mail-allow, který píše Lukáš")
    if not own:
        lim = limits(m, Goals(env).all(), g, now)
        if lim:
            return no(*lim)
    kind_s = (s.get("attention") or {}).get("kind")
    if s.get("state") != "idle":
        return no("busy", "pracuje nebo má úlohu na pozadí" if s.get("state") in ("busy", "bg", "shell") else "není nečinná")
    if s.get("stopBg"):
        return no("busy", "běží jí úloha na pozadí")
    if kind_s not in (None, "question"):
        return no("dialog", "stojí na dialogu nebo na limitu")
    over = wait_over(g, sessions, now, ci)
    if g["waits"] != "none" and not over:
        return no("waits", "čeká na jinou session nebo na CI")
    kind = kind or ("unblocked" if over and not open_needs(g) else "mandate")
    if kind == "unblocked" and not over:
        return no("waits", "nic, na co by čekala, neskončilo")
    t = m.resolve_target(g["lead"])
    if isinstance(t, str):
        return no("gone", "vedení neběží")
    if not t.reg.cwd or os.path.realpath(t.reg.cwd) != g["cwd"]:
        return no("other", "pod tím jménem běží jiná session")
    if t.reg.status != "idle" or t.reg.waiting_for:
        return no("busy", "pracuje")
    turn = last_turn(J.transcript_path(env, t.reg.cfg, t.reg.cwd, t.reg.session_id), m, g["lead"])
    if turn is None:
        return no("unreadable", "její poslední tah nejde přečíst")
    if now - max(turn["ms"], J._int(s.get("stateSince")) or 0, J._int(t.reg.status_at) or 0) < IDLE_MS:
        return no("young", "stojí méně než půl hodiny")
    if turn["stopped"]:
        return no("stopped", "Lukáš ji zastavil")
    if turn["humanMs"] and now - turn["humanMs"] < HUMAN_MS:
        return no("human", "Lukáš jí psal před méně než půl hodinou")
    name = g["lead"]
    rc, out = m.tmux(["list-clients", "-t", "=" + name, "-F", "#{client_activity} #{client_created}"])
    if rc != 0 or any(now // 1000 - int(x) < CLIENT_MS // 1000 for x in out.split() if x.isdigit()):
        return no("window", "Lukáš u ní má otevřené okno")
    said = turn_refusal(g, kind, turn)
    if said:
        return no(*said)
    use = usage_refusal(env, s, usage if usage is not None else J.read_usage(env, now), now)
    if use:
        return no("usage", use)
    if not own:
        p = m.probe(g["lead"], fold, now)
        if isinstance(p, str):
            return no("screen", f"teď do ní nejde psát ({p})")
    return {"kind": kind, "code": None, "why": None, "bind": {
        "sid": t.reg.session_id, "pid": t.pid, "procStart": t.reg.proc_start, "said": turn["ms"]}}


# ---------------------------------------------------------------------------------------------------------- the push

PUSH_HEAD = "Tohle není odpověď na žádnou tvou otázku ani souhlas. "
PUSH_TAIL = (" Nasazení, vydání, push, merge, mazání, produkce, výpadek služby, útrata a dialogy čekají na Lukáše: zapiš je přes "
             "cr-goal need a dělej to, co na nich nestojí.")
PUSH_KIND = {"mandate": "Cíl «{title}» Lukáš schválil: co je vratné, rozhodni sama, vezmi doporučenou variantu a zapiš ji.",
             "unblocked": "U cíle «{title}» podle vedení skončilo to, na co čekal: ověř to a pokračuj."}


def push_text(kind, title):
    return PUSH_HEAD + PUSH_KIND[kind].format(title=J.safe_text(title, 10 ** 4)) + PUSH_TAIL


def push(env, m, gid, now, kind=None, daemon=False, **kw):
    """Queues the push of the goal, or raises Refused with the reason. The mail delivers it like any other line."""
    store = Goals(env)
    g = store.get(gid)
    if not g:
        raise Refused(f"cíl {gid} neexistuje")
    v = check(env, m, g, now, kind=kind, **kw)
    if v["why"]:
        raise Refused(f"{gid}: {v['why']}", v["code"], v["kind"])
    if not daemon and not told(env, g):  # jarvis-d announces in the same tick, before it pushes
        raise Refused(f"{gid}: {UNTOLD}", "untold", v["kind"])
    text = push_text(v["kind"], g["title"])

    def guard():
        goals = store.all()
        cur = goals.get(gid)
        if not cur or not approved(cur, now) or scope_of(cur) != scope_of(g) or cur["lead"] != g["lead"]:
            return "cíl se mezitím změnil"
        lim = limits(m, goals, cur, now)
        return lim[1] if lim else None
    rec, why = m.send_auto("push", g["lead"], text, guard=guard, line=True, daemon=daemon, extra={
        "goal": gid, "gkind": v["kind"], "scope": scope_of(g), "bind": v["bind"], "expires": now + TTL_MS})
    if why:
        raise Refused(f"{gid}: {why}")
    store.append(lambda goals: {"id": gid, "ev": "push", "m": rec["id"], "kind": v["kind"], "key": change_key(g)})
    return rec


def push_gone(env, m, rec, now):
    """None, or why the queued push `rec` must not go any more: everything `check` asks, and that it is still the same
    process standing on the same answer. Never "not sure": that is a reason, too."""
    if now >= (J._int(rec.get("expires")) or 0):
        return "expired"
    try:
        g = Goals(env).get(rec.get("goal"))
        if not g or scope_of(g) != rec.get("scope") or g["lead"] != rec["to"]:
            return "goal"
        v = check(env, m, g, now, kind=rec.get("gkind"), ci=lambda _: "green", own=rec["id"])
    except Exception:  # noqa: BLE001
        return "unknown"
    if v["why"]:
        return v["code"]
    return None if v["bind"] == rec.get("bind") else "moved"


# ---------------------------------------------------------------------------------------------------------- what is shown

VERDICTS = "goal-push.json"
# a push the code may not make for one of these is Lukáš's to decide
HIS = ("unreadable", "topic", "question", "capped", "need")
# and for these the goal is shown as standing; "standing" (the lead stopped and wrote down nothing) is only shown (D1)
STALLED = ("unreadable", "topic", "question", "capped", "standing")


def verdicts(env):
    d = J.read_json(env.path(VERDICTS), {})
    return {k: v for k, v in d.items() if isinstance(v, dict)} if isinstance(d, dict) else {}


def _words(env, sessions):
    """{name without its account: ms of Lukáš's last word there}, the same words `last_turn` counts. A need older than that is
    probably decided; only its lead knows (`cr-goal met`)."""
    import jarvismail as M
    out = {}
    rows = [(n, s.get("lastWordMs")) for n, s in sessions.items() if isinstance(s, dict)]
    rows += [(n, ms) for _, n, ms in mail_words(M.Mail(env).all())]
    for n, ms in rows:
        out[base_of(n)] = max(out.get(base_of(n), 0), J._int(ms) or 0)
    return out


def need_rows(env, sessions, now):
    """What the goals leave to Lukáš, for jarvisdecide.needs: the needs of the leads, and an approved goal that stands while
    the code may not push it (unless the lead's own question says so already)."""
    out, vs, word = [], verdicts(env), None
    for g in Goals(env).all().values():
        needs = [n for n in open_needs(g) if now - n["at"] < NEED_KEEP_MS]
        if needs and word is None:
            word = _words(env, sessions)
        out += [{"name": g["lead"], "text": n["text"], "since": n["at"], "blocks": n["blocks"], "id": n["n"],
                 "holds": approved(g, now) and holds(n), "settled": word.get(base_of(g["lead"]), 0) > n["at"]} for n in needs]
        if g["state"] == "open" and g["paused"] == "broken":
            out.append({"name": g["lead"], "text": "cíl je pozastavený, kniha cílů má nečitelný řádek; popohánět ho budu až po novém "
                                                   "schválení", "since": g["updated"], "blocks": "", "id": g["id"] + "broken"})
        v = vs.get(g["id"]) or {}
        s = sessions.get(g["lead"]) or {}
        if approved(g, now) and not needs and v.get("code") in HIS and s.get("state") == "idle" \
                and not (s.get("attention") or (s.get("ask") and s.get("turnOver"))):
            out.append({"name": g["lead"], "text": f"cíl stojí, sám ho popohnat nesmím: {v.get('why')}",
                        "since": J._int(v.get("since")), "blocks": "", "id": g["id"] + str(v.get("code"))})
    return out


def title_of(g, n=TITLE_MAX):
    return J.safe_text(g["title"], n)


def state_cz(g, now):
    if g["state"] != "open":
        return "hotový podle vedení" if g["state"] == "done" else "zrušený"
    if g["paused"]:
        return "pozastavený" + (" (kniha cílů je poškozená)" if g["paused"] == "broken" else "")
    if approved(g, now):
        return f"schválený ještě {J.ago_short(g['approve']['until'] - now)}"
    return "schválení vypršelo" if g["approve"] else "neschválený"


def line_of(g, now, verdict=None):
    parts = [f"▸ {g['id']} «{title_of(g)}» · {lead_say(g['lead'])} · {state_cz(g, now)}"]
    if g["status"]:
        parts.append(f"«{J.safe_text(g['status'], 120)}» ({J.ago_short(now - g['statusAt'])})")
    needs = open_needs(g)
    if needs:
        parts.append(f"čeká na Lukáše: {len(needs)}")
    if g["pushes"]:
        parts.append(f"popohnaný {len(g['pushes'])}×")
    if approved(g, now) and (verdict or {}).get("code") in STALLED:
        parts.append(f"cíl stojí: {verdict['why']}")
    return " · ".join(parts)


def news(env, since, now):
    """The goals that moved in (since, now], each once: [{"id", "what": done|stands|moved|pushed|approved|paused|new|dropped, "title",
    "short", "text", "at"}], and the newest time seen. A `done` is the lead's word, never a proof."""
    evs = [e for e in Goals(env).events() if isinstance(e, dict) and _valid(e)]
    goals, vs = Goals(env).all(), verdicts(env)
    top, rows = max([e["at"] for e in evs] + [since]), []
    for gid, g in goals.items():
        mine = {e["ev"]: e for e in evs if e["id"] == gid and since < e["at"]}
        v = vs.get(gid) or {}
        stands = approved(g, now) and v.get("code") in STALLED and since < (J._int(v.get("since")) or 0)
        top = max(top, J._int(v.get("since")) or 0) if stands else top
        what = next((w for w, on in (("done", "done" in mine), ("dropped", "drop" in mine), ("paused", bool(g["paused"]) and "pause" in mine),
                                     ("stands", stands), ("moved", "status" in mine or "met" in mine), ("pushed", "push" in mine),
                                     ("approved", "approve" in mine), ("new", "open" in mine)) if on), None)
        if what:
            text = g["result"] if what == "done" else v.get("why") if what == "stands" else g["status"] if what == "moved" else ""
            rows.append({"id": gid, "what": what, "title": title_of(g), "short": lead_say(g["lead"]),
                         "text": J.safe_text(text, 160) if text else "", "pushes": sum(
                             1 for p in g["pushes"] if p["at"] > since), "at": g["updated"]})
    return rows, top


NEWS_CZ = {"done": "hotovo podle vedení", "moved": "posun", "pushed": "popohnal ho kód",
           "approved": "Lukáš schválil", "paused": "pozastaven", "new": "nový návrh", "dropped": "zrušen"}


def news_line(r):
    if r["what"] == "stands":
        return f"▸ cíl stojí: «{r['title']}» ({r['short']}), {r['text']}"
    return f"▸ cíl «{r['title']}» ({r['short']}): {NEWS_CZ[r['what']]}" + (f" «{r['text']}»" if r["text"] else "") + (
        f" · popohnán {r['pushes']}×" if r["pushes"] and r["what"] != "pushed" else "")


# ---------------------------------------------------------------------------------------------------------- jarvis-d

class GoalWorker:
    """jarvis-d's half: tells Lukáš about every approval, then pushes the approved goals `check` lets through, one a tick.
    `state` rides in d-state.json: the approvals told (kept before the line goes out) and what CI said."""
    EVERY_MS = 60 * 1000
    MIN_TIME_LEFT_S = 25  # a delivery may wait for its confirmation (jarvismail)

    def __init__(self, env, state=None, mail=None, log=None, persist=None, repo=None):
        import jarvismail as M
        self.env = env
        self.mail = mail or M.Mail(env)
        self.log = log or (lambda msg: None)
        self.persist = persist or (lambda: None)
        self.repo = repo
        st = state if isinstance(state, dict) else {}
        self.s = {"told": [x for x in st.get("told") or [] if isinstance(x, str)],
                  "ci": st.get("ci") if isinstance(st.get("ci"), dict) else {}}
        self.at = 0

    @property
    def state(self):
        return self.s

    def tick(self, sessions, fold, usage, now, time_left=lambda: 60.0):
        store = Goals(self.env)
        if not store.exists():
            return
        goals = store.all()
        self._announce(goals, now)
        if now - self.at < self.EVERY_MS:
            return
        self.at = now
        try:
            close_drafts(self.env, now)
        except Exception as e:  # noqa: BLE001  the pushes do not wait for it
            self.log(f"goal drafts: {type(e).__name__}: {e}"[:300])
        old, new, sent = verdicts(self.env), {}, False
        for g in goals.values():
            if not approved(g, now):
                continue
            if sent or time_left() < self.MIN_TIME_LEFT_S:
                self.at = 0  # the rest on the next tick
                new[g["id"]] = old.get(g["id"]) or {"code": None, "why": None, "kind": None, "since": now}
                continue
            try:
                rec = push(self.env, self.mail, g["id"], now, daemon=True, sessions=sessions, usage=usage, fold=fold,
                           ci=lambda x: self._ci(x, now, time_left))
                v = {"code": None, "why": None, "kind": rec["gkind"]}
                sent = True
            except Refused as e:
                v = {"code": e.code, "why": str(e).partition(": ")[2] or str(e), "kind": e.kind}
            was = old.get(g["id"]) or {}
            new[g["id"]] = {"code": v["code"], "why": v["why"], "kind": v["kind"],
                            "since": was.get("since") if was.get("code") == v["code"] else now}
        if new != old:
            J.atomic_write(self.env.path(VERDICTS), json.dumps(new, ensure_ascii=False))

    def _announce(self, goals, now):
        import jarvisalert as JA
        live, fresh = [], []
        for g in goals.values():
            if g["approve"]:
                key = told_key(g)
                live.append(key)
                if key not in self.s["told"] and approved(g, now):
                    fresh.append(g)
        if not fresh and set(self.s["told"]) <= set(live):
            return
        self.s["told"] = [k for k in live if k in self.s["told"]] + [told_key(g) for g in fresh]
        self.persist()
        for g in fresh:
            text = JA._cap(f"Máte schválený cíl „{title_of(g)}“, vede ho {lead_say(g['lead'])}. Nejdéle týden ho popoháním. "
                           f"Jestli jste to neschválil vy, řekněte „pozastav ten cíl“.")
            JA.AlertFile(self.env).write(JA.alert_line(JA.new_id("a", now), "jsay", now, text, g["lead"]))

    def _ci(self, g, now, time_left):
        """'green' | 'red' | None of the goal's branch as it was last pushed; GitHub at most every CI_EVERY_MS."""
        import jarviswatch as JW
        c = self.s["ci"].get(g["id"]) or {}
        if now - (J._int(c.get("at")) or 0) < JW.CI_EVERY_MS or time_left() < self.MIN_TIME_LEFT_S:
            return c.get("res")
        repo = self.repo or JW.Repo(self.env, gh_allowed=True)
        st = repo.state(g["cwd"])
        ref = g["on"] or st.get("branch")
        sha = repo.resolve(st["top"], ref, "branch") if st.get("top") and ref else None
        res = repo.ci_status(st["top"], sha)[0] if sha else None
        self.s["ci"] = {k: v for k, v in self.s["ci"].items() if now - (J._int(v.get("at")) or 0) < 86400000}
        self.s["ci"][g["id"]] = {"at": now, "res": res if res in ("green", "red") else None}
        return self.s["ci"][g["id"]]["res"]
