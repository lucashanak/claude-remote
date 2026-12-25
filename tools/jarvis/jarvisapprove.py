"""Jarvis F5e: Lukáš approves through Jarvis (Lukáš 2026-11-11: "Neumí nic potvrdit ani schválit. K čemu mi pak je?").

Decision 14e changes: Jarvis reads what a session asks (a tool permission, an AskUserQuestion) and PROPOSES it; on
Lukáš's "ano" (voice, the Ano of the `jask` notification, the watch, typed) the CODE answers the dialog. Jarvis himself
never approves anything, and what gets approved is decided by the code from the dialog, never by Jarvis's words.

- `read_dialog`: the open hook event of the session (`perm` / `ask`, its ms) + one read-only `capture-pane` of the
  pane I1 resolves. The screen is parsed into the question, the options (number, label, description, Recommended,
  where the pointer ❯ is), the title / tool and its content, and the shape (tabs of several questions, multiSelect).
- The fingerprint: sha256 of the hook event (`<ev> <ms>`, the app's PromptFingerprint key) and of the dialog's text
  with the pointer, the colours and the layout (blanks, line breaks, frames: `squash`) taken out: a redraw, moving the
  pointer or another width of the pane never changes it, another dialog (another event, another text) always does.
- F5g B1: `stands` says whether the dialog of a proposal still waits (True), is gone (False) or cannot be told (None).
- F5m: the two shapes are Claude 2.1.32x ("☐ topic", "Esc to cancel") and 2.1.358 ("Ask · topic", "esc to cancel").
  A dialog is read only at the bottom of the screen and only whole; a screen that looks like a dialog but is none we
  know is SAID (jarvislib.dialog_like), never answered.
- Keys (Claude 2.1.322, its own "Confirmation" bindings read from the binary: enter = confirm the FOCUSED option,
  escape = no, up / down = move; there is no binding for `y` or `n`):
    approve a permission  Enter, ONLY while a fresh capture shows `❯ 1. Yes` (no navigation; anything else is stale:
                          never "Yes, and always allow …", never "Yes, and switch to auto mode");
    choose option N       the pointer is moved onto option N, each step checked, then Enter; only a single question
                          with single choice and a real option (never "Type something", never "Chat about this");
    deny                  Escape.
  Right before the first key: the same fingerprint, the same open event as the session's newest, nobody's hands on the
  pane (I5: copy-mode, a client's input in the last 20 s, a hold), mail on, I1 (the same claude). After the key the
  dialog must be gone from the screen (or the session reported work) within a few seconds.
- Never: I7 sessions (PROD / DB- / deploy / Proxmox: "Tohle schval v aplikaci."), the folder-trust dialog, /login or
  any other system dialog (they have no `perm` / `ask` hook event, so they are never read as one).
"""
import hashlib
import itertools
import json
import os
import re
import time

import jarvislib as J

NAMED_RE = re.compile(r"^─+ .* ─$")
OPTION_RE = re.compile(r"^\s*(❯)?\s*(\d{1,2})\.\s+(.*?)\s*$")
FOOTER_RE = re.compile(r"[Ee]sc to cancel")  # Claude 2.1.32x "Esc", 2.1.357 and later "esc"
FRAME_RE = re.compile(r"╌{10,}\s*$")
BAR_RE = re.compile(r"^\s*│\s?")
MORE_RE = re.compile(r"^\s*[↑↓] \d+ more lines?\s*$")  # 2.1.358: the dialog is higher than the pane
ASK_RE = re.compile(r"^\s*Ask(?: · (.*)|(\s.*))?$")
PERM_START_RE = re.compile(r"^\s*Do you want to\b")
PERM_QUESTION_RE = re.compile(r"^\s*Do you want to\b.*\?\s*$")
CHIP_RE = re.compile(r"[☐☒✔]")
NOT_AN_ANSWER = ("Type something", "Type something.", "Type something else", "Chat about this")
# verified live by the lead (2026-11-11, an isolated `tmux -L`, Claude 2.1.322): `n`+Enter RAN the command, `y`+Enter
# ran it, Escape denied it. "Ano" = Enter ONLY while the screen shows the focus on "1. Yes" (the app's regex), else
# stale; "Ne" = Escape. Never an option with "always" or "auto mode" (a persistent approval).
APPROVE_RE = re.compile(r"❯ *1\. Yes[ \t]*$", re.M)
NEVER_RE = re.compile(r"always|auto mode|don['’]t ask again|allow access|accept edits|bypass permissions", re.IGNORECASE)
CONTENT_MAX = 200
MAX_STEPS = 12
CONFIRM_S = 5.0
POLL_S = 0.25
STEP_S = 0.15


# what the width of the pane decides: blanks and line breaks, and the frames Claude draws around the text
LAYOUT = re.compile(r"[\s│─╌]+")
# the hints before "esc to cancel": 2.1.358 changes them with the width and with the option the pointer is on
HINTS = re.compile(r"(?:Enterto(?:select|confirm).{0,40}|(?:(?:tabtoamend|↑/↓tonavigate|←/→toswitch|spacetotoggle|"
                   r"enterto(?:select|confirm|submit)|ctrl\+gtoeditin\w+)·)+)$")


def squash(text):
    """The text without its layout, up to the footer (the last "Esc to cancel" with the hints before it, which wrap
    too). Only for a fingerprint that holds the event or the process as well: "a b" and "ab" are one here."""
    s = LAYOUT.sub("", text).replace("esctocancel", "Esctocancel")
    i = s.rfind("Esctocancel")
    return HINTS.sub("", s[:i]) if i >= 0 else s


def parse_screen(raw):
    """The dialog on a captured screen, or None. {kind: perm|ask, title, content, question, options: [{n, label,
    desc, recommended, free}], pointer, tabs, multi, region}. `region` is the dialog's text without the pointer and
    the layout, for the fingerprint."""
    lines = J.screen_lines(raw)
    foot = J.footer_at(lines, FOOTER_RE)
    if foot is None:
        return None
    first = next((i for i in range(foot - 1, -1, -1) if (OPTION_RE.match(lines[i]) or [""] * 3)[2] == "1"), None)
    if first is None:
        return None
    # F6a A1: Claude writes the session's name into its rules. `──── jarvis ─` is the frame like a plain rule; a name over
    # the whole row can only be guessed at here (no second rule to compare it with): then the dialog is not read at all,
    # because a frame passed over would take the conversation above it for the dialog's own words
    start = next((i for i in range(first - 1, -1, -1) if J.DIALOG_RULE.match(lines[i]) or NAMED_RE.match(lines[i])), None)
    cols = max(len(l) for l in lines)
    if start is None or any(l.startswith(" ") and l.endswith(" ─") and 2 * len(l) >= cols
                            for l in lines[start + 1:first]):
        return None
    options, pointer, cur = [], None, None
    col = OPTION_RE.match(lines[first]).start(2)
    for i in range(first, foot):
        l = lines[i]
        if J.DIALOG_RULE.match(l) or not l.strip():
            continue
        if MORE_RE.match(l):
            return None  # F5m: a part of the dialog is not on the screen
        m = OPTION_RE.match(l)
        # F5m: the options stand in one column, numbered in a row. A deeper number belongs to a wrapped label or a
        # description; anything else means that `first` is a quoted "1." inside one, not the dialog's own
        if m and m.start(2) <= col:
            if m.start(2) < col or int(m.group(2)) != len(options) + 1 or m.group(1) and pointer:
                return None
            cur = {"n": int(m.group(2)), "label": m.group(3), "desc": "",
                   "recommended": "(Recommended)" in m.group(3), "free": False}
            options.append(cur)
            if m.group(1):
                pointer = cur["n"]
        else:
            cur["desc"] = (cur["desc"] + " " + l.strip()).strip()
    head = [l for l in lines[start + 1:first] if l.strip() and not FRAME_RE.match(l)]
    chips = head[0] if head and CHIP_RE.search(head[0]) else ""
    ask = ASK_RE.match(head[0]) if head else None
    asked, body = _question(lines[start + 1:first])
    perm = not chips and not ask and bool(PERM_QUESTION_RE.match(asked))
    if perm:
        question, title = asked, head[0].strip()
        content = _content(body, title.startswith("Bash"), len(lines[start]))
    elif chips or ask:
        # 2.1.358: "Ask · <topic>" is one question, "Ask  <topic>  <topic>  Submit" are more
        title = (ask.group(1) or ask.group(2) or "").strip() if ask else re.sub(r"[☐☒✔←→]", "", chips).strip()
        question = " ".join(re.sub(r"^\s*│\s?", "", l).strip() for l in head[1:])
        content = ""
        if ask:
            # its last option is the free text: "Type something else", or what somebody has typed there
            options[-1]["free"] = True
    else:
        return None  # F5m: neither a permission nor a question (a plan, a menu)
    region = squash("\n".join(lines[start + 1:]).replace("❯", " "))
    # rev-f5e LOW: the "❯ 1. Yes" check reads the dialog's own options only (one quoted above them is no focus)
    shown = "\n".join(lines[first:foot])
    return {"kind": "perm" if perm else "ask", "title": title, "content": content, "question": question,
            "options": options, "pointer": pointer,
            "tabs": ask.group(1) is None if ask else len(CHIP_RE.findall(chips)) > 1 or "Submit" in chips,
            "multi": any(o["label"] == "Type something" or o["label"].startswith(("[ ]", "[✔]", "[x]", "☐", "☒"))
                         for o in options),
            "region": region, "shown": shown}


def _question(lines):
    """(the question right above the options, the lines above it). The width may wrap it, so it goes up to its own first
    line, a blank line, a frame or a `│` line; a note of Claude's may stand right above it (F6a)."""
    end = next((k for k in range(len(lines), 0, -1) if lines[k - 1].strip()), 0)
    top = end
    while top and lines[top - 1].strip() and not FRAME_RE.match(lines[top - 1]) and not BAR_RE.match(lines[top - 1]):
        top -= 1
        if PERM_START_RE.match(lines[top]):
            break
    return " ".join(l.strip() for l in lines[top:end]), lines[:top]


def _content(lines, bash, width):
    """What the tool would do: every line of the dialog between its title and its question, without the frames. Only
    the subtitle of a Bash command (its description, words of the model) is left out: the command itself speaks."""
    lines = [l for l in lines if l.strip()][1:]
    if bash:
        lines = lines[next((k for k, l in enumerate(lines) if FRAME_RE.match(l) or BAR_RE.match(l)), len(lines)):]
    content, cut = "", False
    for l in lines:
        if FRAME_RE.match(l):
            cut = False
            continue
        raw = re.sub(r"^\s*│\s?|^\s", "", l)
        piece = raw.strip()
        # A line Claude cut in the middle of a word fills the box to its last column: it joins the next WITHOUT a
        # blank (the live `…36f14f6a035` + `2/scratchpad`), a line wrapped at a blank joins with one
        if piece:
            content = content + piece if content and cut and not raw.startswith(" ") else (content + " " + piece).strip()
        cut = len(l) >= width - 1
    return content


def fingerprint(ev, ms, dialog):
    return hashlib.sha256(f"{ev} {ms}\n{dialog['region']}".encode("utf-8", "replace")).hexdigest()[:16]


class Dialog:
    """What one session asks right now, read for a proposal or right before the keys."""

    def __init__(self, name, target, ev, ms, extra, parsed):
        self.name, self.target, self.ev, self.ms, self.extra, self.p = name, target, ev, ms, extra, parsed
        self.fp = fingerprint(ev, ms, parsed)

    def answers(self):
        """[(action, n, label)] the code may send for this dialog: approve / option N / deny."""
        out = [("deny", None, "Ne")]
        if self.p["kind"] == "perm":
            yes = [o for o in self.p["options"][:1] if o["label"] == "Yes" and not o["desc"]]
            if yes:
                out.insert(0, ("approve", yes[0]["n"], "Yes"))
        elif not (self.p["tabs"] or self.p["multi"]):
            out[:0] = [("option", o["n"], o["label"]) for o in self.p["options"] if answerable(o)]
        return out


def answerable(opt):
    """A real answer of a QUESTION (never "Type something" / "Chat about this"). A permission is answered only with
    its option labelled exactly "Yes" (Dialog.answers, _move_to): every persistent choice ("Yes, and don't ask again",
    "Yes, allow all edits during this session") has a longer label."""
    return not opt["free"] and opt["label"] not in NOT_AN_ANSWER and not NEVER_RE.search(opt["label"])


def _unknown_dialog(mail, t):
    """F5m: a dialog on the screen of `t` that no hook event announced; only to say so."""
    if isinstance(t, str):
        return False
    rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", t.pane])
    return rc == 0 and J.dialog_like(raw)


def read_dialog(mail, name, fold=None, now=None):
    """(Dialog, None) or (None, why in Czech)."""
    if mail.check_high_impact(name):
        return None, "Tohle schval v aplikaci (PROD, DB-, deploy, Proxmox)."
    t = mail.resolve_target(name)
    if isinstance(t, str):
        # a claude that asks before it starts has no registry record yet
        if _unknown_dialog(mail, trust_pane(mail, name)):
            return None, f"{J.short_name(name)} má na obrazovce {J.DIALOG_CZ}"
        return None, f"{J.short_name(name)} teď nemá živého claude ({t})"
    fs = mail.fresh_events(name, fold)
    op, last = fs.get("open"), fs.get("last") or {}
    if not op or op.get("ev") not in ("perm", "ask"):
        why = f"{J.short_name(name)} nečeká na povolení ani na odpověď na otázku"
        return None, why + f", ale na obrazovce má {J.DIALOG_CZ}" if _unknown_dialog(mail, t) else why
    if last.get("ev") != op["ev"] or last.get("ms") != op["ms"]:
        return None, f"{J.short_name(name)} se mezitím pohnula"
    rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", t.pane])
    p = parse_screen(raw) if rc == 0 else None
    if not p and rc == 0 and any(MORE_RE.match(l) for l in J.screen_lines(raw)):
        return None, LONG
    if not p or p["kind"] == "perm" and not p["content"]:
        return None, f"dialog {J.short_name(name)} na obrazovce nepoznám; schval to v aplikaci"
    if p["kind"] != ("perm" if op["ev"] == "perm" else "ask"):
        return None, f"obrazovka {J.short_name(name)} neodpovídá hlášenému dialogu; schval to v aplikaci"
    if p["kind"] == "perm" and len(p["content"]) > CONTENT_MAX:
        return None, LONG  # rev-f5e MED: what Lukáš would approve must fit the sentence he hears, whole
    return Dialog(name, t, op["ev"], op["ms"], op.get("extra") or "", p), None


def ask_question(mail, name, fold=None):
    """r1125 P4: the question of the session's open AskUserQuestion, read from the screen the way read_dialog reads it
    (the open `ask` event + one read-only capture-pane), or None. Read only: no I7 refusal, nothing is answered, and
    the text is raw (the caller escapes it)."""
    try:
        t = mail.resolve_target(name)
        if isinstance(t, str):
            return None
        op = mail.fresh_events(name, fold).get("open")
        if not op or op.get("ev") != "ask":
            return None
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", t.pane])
        p = parse_screen(raw) if rc == 0 else None
    except Exception:  # noqa: BLE001  a question we cannot read is simply not there
        return None
    if not p or p["kind"] != "ask" or not p["question"].strip():
        return None
    return (f"{p['title']}: " if p["title"] else "") + p["question"].strip()


def describe(d):
    """Structured, escaped lines for `cr-approve show` (texts are data)."""
    p = d.p
    out = [f"session: {J.short_name(d.name)} · {'povolení' if p['kind'] == 'perm' else 'otázka'} · otisk {d.fp}"]
    if p["kind"] == "perm":
        out.append(f"nástroj: «{J.safe_text(p['title'], 120)}»")
        if p["content"]:
            out.append(f"co dělá: «{J.safe_text(p['content'], CONTENT_MAX)}»")
        out.append(f"dotaz: «{J.safe_text(p['question'], 120)}»")
    else:
        if p["title"]:
            out.append(f"téma: «{J.safe_text(p['title'], 80)}»")
        out.append(f"otázka: «{J.safe_text(p['question'], CONTENT_MAX)}»")
    for o in p["options"]:
        tag = []
        if o["recommended"]:
            tag.append("doporučeno")
        if not answerable(o):
            tag.append("tudy ne")
        out.append(f"  {o['n']}. «{J.safe_text(o['label'], 100)}»" + (f" ({', '.join(tag)})" if tag else "")
                   + (f" · «{J.safe_text(o['desc'], 120)}»" if o["desc"] else ""))
    if p["tabs"]:
        out.append("víc otázek naráz (záložky): přes Jarvise nejde, zvolit v aplikaci")
    if p["multi"]:
        out.append("výběr víc možností: přes Jarvise nejde, zvolit v aplikaci")
    return out


def sentence(d, action, n=None, said=None):
    """The Czech sentence the CODE composes for the proposal (Jarvis reads it verbatim; the `jask` text). `said`: the
    option numbers Lukáš's own prompt named; an option outside them is said so in the sentence (rev-f5e HIGH)."""
    short = J.short_name(d.name)
    p = d.p
    if action == "deny":
        return f"{short} {'chce povolení' if p['kind'] == 'perm' else 'se ptá'}: {_what(d)}. Zamítnout?"
    if action == "approve":
        return f"{short} chce povolení: {_what(d)}. Schválit?"
    o = next(o for o in p["options"] if o["n"] == n)
    rec = "doporučená " if o["recommended"] else ""
    label = J.safe_text(o["label"].replace("(Recommended)", "").strip(), 80)
    note = (f" (ve tvé zprávě: {', '.join(str(x) for x in said)})" if said and n not in said else "")
    return f"{short} se ptá: {J.safe_text(p['question'], 120)}; {rec}možnost {n}: {label}{note}. Zvolit ji?"


def _what(d):
    p = d.p
    if p["kind"] == "perm":
        tool = re.split(r"\s+·\s+| command\b", p["title"])[0].strip() or "nástroj"
        # never cut (kolo 5): Lukáš approves what he hears, so the WHOLE command; read_dialog sent anything over
        # CONTENT_MAX to the app already
        return J.safe_text(f"{tool} {p['content']}".strip(), CONTENT_MAX + 200)
    return J.safe_text(p["question"], 140)


def done_sentence(d, action, n=None):
    short = J.short_name(d.name)
    if action == "deny":
        return f"Zamítnuto: {short} to neudělá."
    if action == "approve":
        return f"Schváleno: {short} může {_what(d)}."
    o = next((o for o in d.p["options"] if o["n"] == n), {"label": "?"})
    return f"Zvoleno: {short}, možnost {n}: {J.safe_text(o['label'].replace('(Recommended)', '').strip(), 80)}."


CHANGED = "Dialog se mezitím změnil, nic jsem neschválil."
LONG = "Dlouhý příkaz, schval ho v aplikaci."


def execute(mail, name, args, fold=None, sleep=time.sleep):
    """(ok, message): answer the dialog exactly as approved, or nothing. `args`: args_json."""
    if mail.off():
        return False, "Jarvis je vypnutý (off), nic jsem neschválil."
    d, why = read_dialog(mail, name, fold)
    if not d or d.ev != args.get("ev") or d.ms != args.get("ms") or d.fp != args.get("fp") \
            or not same_claude(d.target, args):
        return False, CHANGED
    action, n = args.get("action"), args.get("n")
    allowed = {(a, x) for a, x, _ in d.answers()}
    if (action, n if action != "deny" else None) not in allowed:
        return False, "Tuhle volbu přes Jarvise neudělám; zvol to v aplikaci."
    why = mail.check_hands(d.target, mail.env.now_ms())
    if why:
        return False, f"Do {J.short_name(name)} teď někdo píše ({why}), nic jsem neschválil."
    since = mail.env.now_ms()
    pane = d.target.pane
    if action == "deny":
        mail.tmux(["send-keys", "-t", pane, "Escape"])
    elif action == "approve":
        # no navigation for a permission: Enter only over exactly "❯ 1. Yes" on a fresh capture (same fingerprint)
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", pane])
        p = parse_screen(raw) if rc == 0 else None
        if not p or fingerprint(d.ev, d.ms, p) != d.fp or not APPROVE_RE.search(p["shown"]):
            return False, CHANGED
        mail.tmux(["send-keys", "-t", pane, "Enter"])
    else:
        ok = _move_to(mail, d, n, sleep)
        if not ok:
            return False, CHANGED
        mail.tmux(["send-keys", "-t", pane, "Enter"])
    if _gone(mail, d, since, sleep):
        return True, done_sentence(d, action, n)
    return False, f"Nevím, jestli to v {J.short_name(name)} prošlo; zkontroluj to v aplikaci."


def _move_to(mail, d, n, sleep):
    """Moves the pointer onto option n with Up/Down, checking the screen (same fingerprint) after every step."""
    for _ in range(MAX_STEPS):
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", d.target.pane])
        p = parse_screen(raw) if rc == 0 else None
        if not p or fingerprint(d.ev, d.ms, p) != d.fp or p["pointer"] is None:
            return False
        if p["pointer"] == n:
            o = next(o for o in p["options"] if o["n"] == n)
            return answerable(o) and d.p["kind"] == "ask"
        # rev-f5e LOW: nobody's hands right before EVERY arrow (an arrow into a prompt that came back would pull the
        # previous prompt into its box)
        if mail.check_hands(d.target, mail.env.now_ms()):
            return False
        mail.tmux(["send-keys", "-t", d.target.pane, "Down" if p["pointer"] < n else "Up"])
        sleep(STEP_S)
    return False


def _gone(mail, d, since, sleep):
    deadline = time.monotonic() + CONFIRM_S
    while True:
        if mail.worked_since(d.name, since) or _askdone_since(mail, d.name, since):
            return True
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", d.target.pane])
        p = parse_screen(raw) if rc == 0 else None
        if rc == 0 and (p is None or fingerprint(d.ev, d.ms, p) != d.fp):
            return True
        if time.monotonic() >= deadline:
            return False
        sleep(POLL_S)


def _askdone_since(mail, name, since):
    for line in reversed(J.read_tail(mail.env.events_path, 262144)):
        e = J.parse_event(line)
        if e and e.name == name and e.ev in ("askdone", "stop") and e.ms >= since - 50:
            return True
    return False


def args_json(d, action, n):
    r = d.target.reg
    return {"name": d.name, "ev": d.ev, "ms": d.ms, "fp": d.fp, "action": action, "n": n, "pid": d.target.pid,
            "procStart": r.proc_start, "sessionId": r.session_id}


def same_claude(t, args):
    """F5g B1: the target is the claude the proposal was made for. What the record does not know is not compared."""
    return all(args.get(k) in (None, v) for k, v in
               (("pid", t.pid), ("procStart", t.reg.proc_start), ("sessionId", t.reg.session_id)))


def stands(mail, args, sessions=None, fold=None):
    """F5g B1: True = the dialog of this proposal still waits, False = it is gone or another one, None = nobody can
    tell now (tmux silent, the screen unreadable, a limit over it). Read only; may call tmux, so never under a lock.
    `sessions`: jarvis-d's picture of this tick."""
    sessions = sessions or {}
    if args.get("trust"):
        seen = [_trust_stands(mail, i, sessions) for i in args.get("items") or []]
        return True if True in seen else None if None in seen else False
    name = args.get("name") or ""
    s = sessions.get(name) or {}
    if s.get("state") in GONE_STATES:
        return False
    att = s.get("attention") or {}
    if (att.get("kind"), att.get("since")) == (args.get("ev"), args.get("ms")):
        return True
    # F5g L5: a permission answered in the TUI leaves no event, but the registry moves on after it (as in _attention)
    if s.get("state") in ("busy", "idle") and not s.get("noRegistry") and att.get("kind") != "limit" \
            and (J._int(s.get("stateSince")) or 0) > (J._int(args.get("ms")) or 0):
        return False
    fs = mail.fresh_events(name, fold)
    if not fs.get("last"):
        return None
    op = fs.get("open") or {}
    if (op.get("ev"), op.get("ms")) != (args.get("ev"), args.get("ms")):
        return False
    if att.get("kind") == "limit":
        return None
    t = mail.resolve_target(name)
    if isinstance(t, str):
        return None
    if not same_claude(t, args):
        return False
    rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", t.pane])
    p = parse_screen(raw) if rc == 0 else None
    return fingerprint(op["ev"], op["ms"], p) == args.get("fp") if p else None


def dump(d):
    return json.dumps({"name": d.name, "ev": d.ev, "ms": d.ms, "fp": d.fp, "dialog": {
        k: d.p[k] for k in ("kind", "title", "content", "question", "options", "pointer", "tabs", "multi")},
        "answers": [{"action": a, "n": n, "label": l} for a, n, l in d.answers()]}, ensure_ascii=False, indent=1)


# ---------------------------------------------------------------------------------------------------------- trust
# Lukáš 2026-11-12: the folder-trust dialog ("Yes, I trust this folder") may be approved through Jarvis too, for a
# folder under his $HOME (realpath, $HOME itself included), never for a PROD / DB- / deploy / Proxmox session or path.
# There is no hook event for it: the screen is read (jarvislib.trust_lines, its whole shape), and the fingerprint is
# the folder, the pane, the claude below the pane (pid + procStart) and the dialog's text. The focus starts on
# "No, exit" (checked live by the lead, F5m again on 2.1.358): Down, then the focus must stand on "Yes, I trust this
# folder", then Enter; before every key the fingerprint again and nobody's hands on the pane (I5).

TRUST_MAX = 10
GONE_STATES = ("gone", "dead", "missing")


class Pane:
    """What check_hands needs (name, pane) plus the claude below the pane."""

    def __init__(self, name, pane, pane_pid, pid, start):
        self.name, self.pane, self.pane_pid, self.pid, self.start = name, pane, pane_pid, pid, start


class Trust:
    def __init__(self, name, pane, path, text):
        self.name, self.target, self.path, self.text = name, pane, path, text
        # the folder is in the text ("Accessing workspace: …"), so a path the pane's width wraps changes nothing
        self.fp = hashlib.sha256("\n".join([pane.pane, str(pane.pid), str(pane.start), squash(text)]).encode(
            "utf-8", "replace")).hexdigest()[:16]

    def item(self):
        t = self.target
        return {"name": self.name, "pane": t.pane, "pid": t.pid, "start": t.start, "path": self.path, "fp": self.fp}


def trust_screen(raw):
    """(folder, dialog text without the pointer) of a trust dialog on the screen, or None."""
    lines = J.trust_lines(raw)
    if not lines:
        return None
    i = next((k for k in range(1, len(lines)) if lines[k].strip()), 0)
    path = re.sub(r"^│ ?", "", lines[i].strip())
    if not path.startswith("/"):
        return None
    rest = lines[i + 1:]
    if lines[0].strip() == "Trust this folder?":
        # F5m: up to the blank line, so a folder the width wraps is read whole (read_trust compares it with the cwd).
        # Its wrapped rows start with "│" (F6b); a blank lost at such a break makes another path, which is refused
        wrapped = list(itertools.takewhile(str.strip, rest))
        path += "".join(re.sub(r"^│ ?", "", l.strip()) for l in wrapped)
        rest = rest[len(wrapped):]
    # F6b: the address after "Learn more" is there only when the window is wide enough: no part of what is approved
    text = re.sub(r" ?Learn more(?:: \S+)?", "", " ".join(" ".join(rest).replace("❯", " ").split()))
    return path, f"{lines[0].strip()} {path} {text}"


def trust_focus(raw, rx):
    """Is the pointer of the trust dialog on the option `rx`, and on no other?"""
    on = [l for l in J.trust_lines(raw) or () if l.lstrip().startswith("❯")]
    return len(on) == 1 and bool(rx.match(on[0]))


def trust_pane(mail, name):
    """Pane, or why not: the first live pane of the session and the claude that runs below it."""
    rc, out = mail.tmux(["list-panes", "-s", "-t", "=" + name + ":", "-F",
                         "#{pane_id}\t#{pane_pid}\t#{session_name}\t#{pane_dead}\t#{pane_in_mode}"])
    f = out.splitlines()[0].split("\t") if rc == 0 and out.strip() else []
    if len(f) < 4 or f[3] == "1" or not f[0].startswith("%"):
        return "pane"
    try:
        pane_pid = int(f[1])
    except ValueError:
        return "pane"
    env = mail.env
    pid = J._claude_under(J._children(env.proc_table()), pane_pid)
    if not pid:
        return "no-claude"
    return Pane(name, f[0], pane_pid, pid, env.proc_start(pid))


def under_home(env, path):
    home = os.path.realpath(env.home)
    real = os.path.realpath(path)
    return real == home or real.startswith(home.rstrip("/") + "/")


class NotTrust(str):
    """A refusal that says the session shows no trust dialog at all (the caller may look for another dialog)."""


def read_trust(mail, name):
    """(Trust, None) or (None, why in Czech); `why` is a NotTrust when no trust dialog is on the screen."""
    short = J.short_name(name)
    t = trust_pane(mail, name)
    if isinstance(t, str):
        return None, NotTrust(f"{short} teď nemá živého claude ({t})")
    rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", t.pane])
    got = trust_screen(raw) if rc == 0 else None
    if not got:
        return None, NotTrust(f"{short} nečeká na důvěru ke složce")
    path, text = got
    if mail.check_high_impact(name) or mail.check_high_impact(path):
        return None, "Tohle schval v aplikaci (PROD, DB-, deploy, Proxmox)."
    if not under_home(mail.env, path):
        return None, f"složka {path} je mimo tvůj domov; tu potvrď v aplikaci"
    # rev-stuck LOW: the folder on the screen must be the claude's own working directory (a wrapped or cut path on
    # the screen never passes for another folder)
    cwd = mail.env.proc_cwd(t.pid)
    if not cwd or os.path.realpath(path) != os.path.realpath(cwd):
        return None, f"složka v dialogu {short} nesedí se složkou, ve které claude běží; potvrď to v aplikaci"
    return Trust(name, t, path, text), None


def trust_sentence(trusts):
    if len(trusts) == 1:
        return f"{J.short_name(trusts[0].name)} čeká na důvěru ke složce {trusts[0].path}. Potvrdit?"
    n = len(trusts)
    return (f"{n} {J.plural(n, 'session', 'sessions', 'sessions')} čeká na důvěru ke složce {trusts[0].path}: "
            + ", ".join(J.short_name(t.name) for t in trusts) + ". Potvrdit všem?")


def _trust_stands(mail, item, sessions):
    """`stands` for one session of a trust proposal; there is no event for it, so the screen alone decides."""
    name = item.get("name") or ""
    if (sessions.get(name) or {}).get("state") in GONE_STATES:
        return False
    t = trust_pane(mail, name)
    if isinstance(t, str):
        return False if t == "no-claude" else None
    rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", t.pane])
    if rc != 0 or not raw.strip():
        return None
    got = trust_screen(raw)
    if not got:
        # a mark of the dialog the width wraps is no other screen
        seen = squash("\n".join(J.screen_lines(raw)))
        return None if "Accessingworkspace:" in seen or "Trustthisfolder?" in seen else False
    return Trust(name, t, *got).fp == item.get("fp")


def _trust_check(mail, item):
    """(Trust, None) when the dialog is still exactly the approved one and nobody's hands are on the pane."""
    tr, why = read_trust(mail, item["name"])
    # the fingerprint holds the folder, the pane, the claude's pid and procStart and the dialog's text
    if not tr or tr.fp != item.get("fp"):
        return None, "dialog se změnil"
    if mail.check_hands(tr.target, mail.env.now_ms()):
        return None, "někdo do ní píše"
    return tr, None


def execute_trust(mail, items, sleep=time.sleep):
    """(ok, message): each session checked on its own; what does not fit is skipped and named in the result."""
    if mail.off():
        return False, "Jarvis je vypnutý (off), nic jsem nepotvrdil."
    done, skipped = [], []
    for item in items[:TRUST_MAX]:
        short = J.short_name(item.get("name") or "?")
        tr, why = _trust_check(mail, item)
        if not tr:
            skipped.append(f"{short} ({why})")
            continue
        pane = tr.target.pane
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", pane])
        if rc == 0 and trust_focus(raw, J.TRUST_NO):
            mail.tmux(["send-keys", "-t", pane, "Down"])
            sleep(STEP_S)
        tr, why = _trust_check(mail, item)  # again right before Enter
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", pane])
        if not tr or rc != 0 or not trust_focus(raw, J.TRUST_YES):
            skipped.append(f"{short} ({why or 'fokus není na Yes, I trust this folder'})")
            continue
        mail.tmux(["send-keys", "-t", pane, "Enter"])
        if _trust_gone(mail, pane, sleep):
            done.append(short)
        else:
            skipped.append(f"{short} (nevím, jestli to prošlo)")
    path = items[0].get("path") if items else "?"
    msg = (f"Potvrzena důvěra ke složce {path}: {', '.join(done)}." if done else "Nic jsem nepotvrdil.")
    if skipped:
        msg += " Přeskočeno: " + ", ".join(skipped) + "."
    return bool(done), msg


def _trust_gone(mail, pane, sleep):
    deadline = time.monotonic() + CONFIRM_S
    while True:
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", pane])
        if rc == 0 and not J.trust_dialog(raw):
            return True
        if time.monotonic() >= deadline:
            return False
        sleep(POLL_S)
