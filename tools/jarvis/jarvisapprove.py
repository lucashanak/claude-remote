"""Jarvis F5e: Lukáš approves through Jarvis (Lukáš 2026-11-11: "Neumí nic potvrdit ani schválit. K čemu mi pak je?").

Decision 14e changes: Jarvis reads what a session asks (a tool permission, an AskUserQuestion) and PROPOSES it; on
Lukáš's "ano" (voice, the Ano of the `jask` notification, the watch, typed) the CODE answers the dialog. Jarvis himself
never approves anything, and what gets approved is decided by the code from the dialog, never by Jarvis's words.

- `read_dialog`: the open hook event of the session (`perm` / `ask`, its ms) + one read-only `capture-pane` of the
  pane I1 resolves. The screen is parsed into the question, the options (number, label, description, Recommended,
  where the pointer ❯ is), the title / tool and its content, and the shape (tabs of several questions, multiSelect).
- The fingerprint: sha256 of the hook event (`<ev> <ms>`, the app's PromptFingerprint key) and of the dialog's text
  with the pointer, the colours and the layout (blanks, line breaks, frames: `squash`) taken out, plus what a permission
  would do, or the question and its options, with every blank of it (F7, `_exact`): a redraw or moving the
  pointer never changes it, another dialog (another event, another text, another blank) always does. Another width of the
  pane changes it only when the width breaks a row of it: then nobody can tell its blanks, and the proposal is refused.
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
  pane (I5: copy-mode, a client's input in the last 20 s, a hold), mail on, I1 (the same claude). Enter and Escape go
  through `_press`: tmux itself compares the screen and sends the key, in one command (F7). After the key the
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
# Claude 2.1.358 does not show all of what a permission would do (the app's WITHHELD in DialogScript, the same signs);
# looked for without the layout, the width may wrap them
HIDDEN_RE = re.compile(r"approvalwithheld|cannotbeshown|…\[?\+\d+(?:char|line)")
HIDDEN_FOOT_RE = re.compile(r"One-time|not(?:all)?shown")  # these only under the options: a command may hold the words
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
# blanks that look like a plain one, or like nothing, and what turns the direction of the text around it
ODD_BLANK = re.compile("[^\\S ]|[\u061c\u200b-\u200f\u202a-\u202e\u2060-\u206f\u2800\ufeff]")
# Claude 2.1.358 writes most of those out in a command: "a<U+202E>b"
ODD_NAMED = re.compile(r"<U\+[0-9A-F]{4,6}>")
# Claude's own notes below what an MCP tool gets; 2.1.358 adds the second one in a narrow pane
MCP_NOTE_RE = re.compile(r" (?:About the |│ This tool: )")
CONTENT_MAX = 200
# measured on 2.1.358: a permission that opens in a pane lower than this has no blank row before its first frame and its
# question, at any size of the dialog; it keeps that layout when the pane is resized
LOW_PANE = 28
# tmux takes a command of 16 KB (3.5a: a condition of 16313 bytes); the rest of the command needs some of it
CONDITION_MAX = 16000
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
    too). Only for a fingerprint that holds the event or the process as well: "a b" and "ab" are one here (`_exact`
    tells them apart in what a permission would do)."""
    s = LAYOUT.sub("", text).replace("esctocancel", "Esctocancel")
    i = s.rfind("Esctocancel")
    return HINTS.sub("", s[:i]) if i >= 0 else s


def parse_screen(raw):
    """The dialog on a captured screen, or None. {kind: perm|ask, title, content, question, options: [{n, label,
    desc, recommended, free}], pointer, tabs, multi, region, exact, top, blanks, odd, shown}. For the fingerprint:
    `region` is the dialog's text without the pointer and the layout, `exact` what a permission would do, or the question
    with its options, with every blank of it. `top` is the row of the dialog's rule, `blanks` the empty rows that another
    dialog could fill with text (`_condition`), `last` that of the last option below it, `odd`: a blank in what a permission would do is no plain one."""
    lines, plain = J.dialog_lines(raw), J.screen_rows(raw)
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
    options, pointer, cur, last = [], None, None, 0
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
            last = i - start
            if m.group(1):
                pointer = cur["n"]
        else:
            cur["desc"] = (cur["desc"] + " " + l.strip()).strip()
    head = [l for l in lines[start + 1:first] if l.strip() and not FRAME_RE.match(l)]
    chips = head[0] if head and CHIP_RE.search(head[0]) else ""
    ask = ASK_RE.match(head[0]) if head else None
    asked, body = _question(lines[start + 1:first])
    perm = not chips and not ask and bool(PERM_QUESTION_RE.match(asked))
    odd, width = False, J.cells(lines[start]) - 1
    if perm:
        question, title = asked, head[0].strip()
        rows = [start + 1 + k for k in _content_rows(body, title.startswith("Bash"))]
        content = _content([lines[i] for i in rows], len(lines[start]))
        exact = _exact([plain[i] for i in rows], width)
        # the width may break a written one, so it is looked for without the layout
        odd = any(ODD_BLANK.search(plain[i]) for i in rows) or bool(ODD_NAMED.search(LAYOUT.sub("", "\n".join(plain[i] for i in rows))))
        blanks = [i for i in rows if not plain[i]]
        # opened in a higher pane: the next dialog would have the other layout, a row of its text on this blank and one
        # more on the lower frame
        if raw.count("\n") < LOW_PANE:
            blanks += [i - 1 for i in rows if FRAME_RE.match(lines[i]) and not plain[i - 1]][:1]
    elif chips or ask:
        # 2.1.358: "Ask · <topic>" is one question, "Ask  <topic>  <topic>  Submit" are more
        title = (ask.group(1) or ask.group(2) or "").strip() if ask else re.sub(r"[☐☒✔←→]", "", chips).strip()
        question = " ".join(re.sub(r"^\s*│\s?", "", l).strip() for l in head[1:])
        content = ""
        rows = _asked_rows(lines, start + 1, first, foot)
        exact = _exact([re.sub(r"^(\s*)❯", r"\1 ", plain[i]) for i in rows], width)
        blanks = [i for i in rows if not plain[i]]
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
            "region": region, "exact": exact, "top": start, "last": last, "blanks": blanks, "odd": odd, "shown": shown}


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


def _content_rows(lines, bash):
    """What the tool would do: the indexes of the lines of the dialog between its title and its question. Only the
    subtitle of a Bash command (its description, words of the model) is left out: the command itself speaks. A blank line
    is a part of it, but for those of the layout: around the title, before the first frame, below the lower one (a note
    of Claude's follows), above a note about an MCP tool, before the question."""
    filled = [k for k, l in enumerate(lines) if l.strip()]
    text = filled[1:]
    at = next((k for k in text if FRAME_RE.match(lines[k]) or bash and BAR_RE.match(lines[k])), None)
    if at is None:
        if bash or not text:
            return []
        at = text[0]
    low = max((k for k in text if k > at and FRAME_RE.match(lines[k])), default=None)
    mcp = lines[filled[0]].strip() == "Tool use"

    def _layout(k):
        return k - 1 == low or mcp and (low is None or k > low) and bool(MCP_NOTE_RE.match(lines[k + 1]))
    return [k for k in text if k < at and not bash] + [k for k in range(at, text[-1] + 1) if lines[k].strip() or not _layout(k)]


def _asked_rows(lines, top, first, foot):
    """The indexes of a question and of its options, a blank line inside them too: without the topic, the blank lines
    around them, the hints above the footer (they change with the pointer) and the rule 2.1.32x draws among the options."""
    text = [i for i in range(top, first) if lines[i].strip()]
    gap = next((i for i in range(text[0], first) if not lines[i].strip()), text[0])
    text = [i for i in text if i > gap]
    end = max((i for i in range(first, foot) if not lines[i].strip()), default=foot)
    return [*(range(text[0], text[-1] + 1) if text else ()),
            *(i for i in range(first, end) if not J.DIALOG_RULE.match(lines[i]))]


def _exact(lines, width):
    """F7: the content row by row with every blank, for the fingerprint. Claude breaks a long row at the width of the pane and
    nothing on the screen tells its break from one of the text ("rm /a" + "/b" is "rm /a/b" or two commands), nor how many
    blanks stood there. So where a break can be Claude's, the width is a part of the text: the same screen gives the same
    fingerprint, another width another one, and the proposal is refused. Without such a break the width changes nothing."""
    out, prev, wrapped = [], None, False
    for l in lines:
        if FRAME_RE.match(l):
            out, prev = out + ["╌"], None
            continue
        indent = re.match(r" │ ?| ?", l).group()
        row = l[len(indent):]
        if prev is not None:
            # its first word would not have fitted at the end of the row above (2.1.32x drops the blank before it, 2.1.358
            # keeps it); an empty row may be nothing but blanks that did not fit
            word = J.cells(re.match(r" *\S*", row).group()) + (not row.startswith(" "))
            wrapped = wrapped or not row or J.cells(indent + prev) + word > width
        out, prev = out + [row], row
    return "\n".join(out + ([str(width)] if wrapped else []))


def _content(lines, width):
    """The content as Lukáš hears it: one line, without the frames."""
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
    # `exact` is never empty in a dialog that is offered, so a proposal from before F7 (without it) matches none any more
    text = f"{ev} {ms}\n{dialog['region']}\n{dialog['exact']}"
    return hashlib.sha256(text.encode("utf-8", "replace")).hexdigest()[:16]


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


class ToApp(str):
    """A refusal Jarvis says to Lukáš word for word: nothing was proposed, the session's own card decides."""


def go_to_app(name, ev, why):
    short = J.short_name(name)
    return ToApp({
        "long": f"{short} chce povolení, které je na přečtení moc dlouhé. Otevřete ji v aplikaci, pane, nejlépe na "
                f"počítači; tam ho uvidíte celé a povolíte, nebo odmítnete.",
        "cut": f"{short} {'se ptá' if ev == 'ask' else 'chce povolení'}, ale celé se to nevejde na obrazovku. Otevřete "
               f"ji v aplikaci na počítači ve velkém okně, pane.",
        "hidden": f"{short} chce povolení, ale Claude z něj ukazuje jen část. Neschvalujte ho, pane; v aplikaci ho "
                  f"odmítněte a řekněte jí, ať to rozdělí na menší kroky.",
    }[why])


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
        return None, go_to_app(name, op["ev"], "cut")
    rows = J.screen_rows(raw) if p and p["kind"] == "perm" else []
    if rows and (HIDDEN_RE.search(LAYOUT.sub("", "\n".join(rows[p["top"]:])))
                 or HIDDEN_FOOT_RE.search(LAYOUT.sub("", "\n".join(rows[p["top"] + p["last"] + 1:])))):
        return None, go_to_app(name, op["ev"], "hidden")
    # F7: nor one that has a blank nobody would hear in the sentence, or rows tmux cannot compare before the key
    if not p or p["kind"] == "perm" and not p["content"] or p["odd"] or _condition(raw, p["top"], p["blanks"]) is None:
        return None, f"dialog {J.short_name(name)} na obrazovce nepoznám; schval to v aplikaci"
    if p["kind"] != ("perm" if op["ev"] == "perm" else "ask"):
        return None, f"obrazovka {J.short_name(name)} neodpovídá hlášenému dialogu; schval to v aplikaci"
    if p["kind"] == "perm" and len(p["content"]) > CONTENT_MAX:
        return None, go_to_app(name, op["ev"], "long")  # rev-f5e MED: what Lukáš would approve must fit the sentence he hears, whole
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
    if action == "option":
        raw, p = _move_to(mail, d, n, sleep)
        if not p:
            return False, CHANGED
    else:
        # no navigation for a permission: Enter only over exactly "❯ 1. Yes" on a fresh capture (same fingerprint)
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", pane])
        p = parse_screen(raw) if rc == 0 else None
        if not p or fingerprint(d.ev, d.ms, p) != d.fp or action == "approve" and not APPROVE_RE.search(p["shown"]):
            return False, CHANGED
    if _press(mail, pane, raw, p["top"], "Escape" if action == "deny" else "Enter", p["blanks"]) is False:
        return False, CHANGED
    if _gone(mail, d, since, sleep):
        return True, done_sentence(d, action, n)
    return False, f"Nevím, jestli to v {J.short_name(name)} prošlo; zkontroluj to v aplikaci."


def _condition(raw, top, blanks=()):
    """The format that is true in tmux only while the pane shows the screen `raw` from its row `top` down, with the rows
    `blanks` empty; None when tmux cannot tell. Its search finds only the FIRST row of the screen that looks so: a row
    that stands higher too, in the dialog or in the conversation above, cannot be checked. Not checked and let pass are
    only what Claude draws in the same place in every dialog of one layout: its full rows (they start at column 0, no
    text of a dialog does) and the blank rows outside of `blanks`; were there text instead, a row below would have moved."""
    rows = J.screen_rows(raw)
    seen, want = "#{pane_in_mode}", "0"
    for i, l in enumerate(rows[top:], top):
        if l or i in blanks:
            if rows.index(l) != i and not J.FULL_ROW.match(l):
                return None
            # `C/r` = the first row of the visible screen the pattern matches; then the format's own `#` and `}`
            rx = re.sub(r"[#}]", r"#\g<0>", re.sub(r"[\\.^$*+?()\[\]{}|]", r"\\\g<0>", l))
            seen, want = seen + "-#{C/r:^" + rx + "$}", f"{want}-{rows.index(l) + 1}"
    cond = "#{==:" + seen + "," + want + "}"
    return cond if len(cond.encode("utf-8", "replace")) <= CONDITION_MAX else None


def _press(mail, pane, raw, top, key, blanks=()):
    """F7: sends `key` only while the pane still shows the screen `raw` (`_condition`). One command of the tmux
    server looks and sends, so no other screen gets in between; what is left is a dialog Claude has already changed but
    not drawn yet. True = sent, False = the screen is another one (or in copy mode, or tmux could not compare it), None =
    tmux did not say."""
    cond = _condition(raw, top, blanks)
    if cond is None:
        return False
    rc, out = mail.tmux(["if-shell", "-F", "-t", pane, cond, f"send-keys -t {pane} {key} ; display-message -p sent"])
    return out.strip() == "sent" if rc == 0 else None


def _move_to(mail, d, n, sleep):
    """Moves the pointer onto option n with Up/Down, checking the screen (same fingerprint) after every step. (the last
    screen, its dialog), or (None, None)."""
    for _ in range(MAX_STEPS):
        rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", d.target.pane])
        p = parse_screen(raw) if rc == 0 else None
        if not p or fingerprint(d.ev, d.ms, p) != d.fp or p["pointer"] is None:
            return None, None
        if p["pointer"] == n:
            o = next(o for o in p["options"] if o["n"] == n)
            return (raw, p) if answerable(o) and d.p["kind"] == "ask" else (None, None)
        # rev-f5e LOW: nobody's hands right before EVERY arrow (an arrow into a prompt that came back would pull the
        # previous prompt into its box)
        if mail.check_hands(d.target, mail.env.now_ms()):
            return None, None
        mail.tmux(["send-keys", "-t", d.target.pane, "Down" if p["pointer"] < n else "Up"])
        sleep(STEP_S)
    return None, None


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
    if args.get("trust") or args.get("owner"):
        look = _trust_stands if args.get("trust") else _owner_stands
        seen = [look(mail, i, sessions) for i in args.get("items") or []]
        return True if True in seen else None if None in seen else False
    if args.get("cut"):
        return _cut_stands(mail, args, sessions)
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


def _trust_top(raw):
    """The row of the trust dialog's rule."""
    return max(i for i, l in enumerate(J.dialog_lines(raw)) if J.DIALOG_RULE.match(l))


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
    if _condition(raw, _trust_top(raw)) is None:
        return None, f"dialog {short} na obrazovce nepoznám; schval to v aplikaci"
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
        if _press(mail, pane, raw, _trust_top(raw), "Enter") is False:
            skipped.append(f"{short} (dialog se změnil)")
            continue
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


def fitting(items, say):
    """F9 C3: the first of `items` whose sentence `say(items)` goes out whole (a cut one hides what Lukáš would approve);
    [] when not even one does. The rest is for the next proposal."""
    from jarvisalert import TEXT_MAX
    while items and len(say(items)) > TEXT_MAX:
        items = items[:-1]
    return items


# ---------------------------------------------------------------------------------------------- another account's dialog
# F9 C (Lukáš 2026-12-27): a resumed conversation another login started stands on "This session belongs to another
# account" (jarvislib.owner_screen). After one yes the code moves the focus to "Copy to <login> and continue" and then,
# in the second dialog, to "Continue"; Enter goes out only on those two, never on Exit, Change login or Go Back, and
# never Escape. X in the dialog is the account the claude RUNS on, so it must be the manifest's too (else drift or a
# switch of the app is about to change it) and its own e-mail; which account is right only Lukáš knows, so the sentence
# says both and that X will see the history.

OWNER_MAX = 5
OWNER_POLL_S = 0.25
COPY_WAIT_S = 10.0
BOX_STEADY_S = 3.0  # an input box this long after the first Enter: this Claude asks no second time
OWNER_CHANGED = "dialog se změnil"
OWNER_UNSURE = "kopii se nepodařilo potvrdit, dokončete to v aplikaci"


class Owner:
    def __init__(self, name, pane, slot, scr, raw):
        self.name, self.target, self.slot, self.scr, self.raw = name, pane, slot, scr, raw
        self.fp = hashlib.sha256(f"{pane.pane}\n{pane.pid}\n{pane.start}\n{slot}\n{squash(scr['text'])}".encode(
            "utf-8", "replace")).hexdigest()[:16]

    def item(self):
        t = self.target
        return {"name": self.name, "pane": t.pane, "pid": t.pid, "start": t.start, "slot": self.slot, "fp": self.fp}


def _look_owner(mail, pane):
    """(the raw screen or None, owner_screen of it)."""
    rc, raw = mail.tmux(["capture-pane", "-p", "-e", "-t", pane])
    return (raw, J.owner_screen(raw)) if rc == 0 and raw.strip() else (None, None)


def read_owner(mail, name):
    """(Owner, None) or (None, why in Czech); `why` is a NotTrust when the first dialog is not on the screen."""
    import jarvisops as JO
    env, short = mail.env, J.short_name(name)
    t = trust_pane(mail, name)
    if isinstance(t, str):
        return None, NotTrust(f"{short} teď nemá živého claude ({t})")
    raw, scr = _look_owner(mail, t.pane)
    if scr and scr["stage"] == 2:
        return None, f"{short} stojí na druhém dialogu cizího účtu (Copy this session); dokončete to v aplikaci"
    if not scr or scr["stage"] != 1:
        return None, NotTrust(f"{short} nestojí na dialogu cizího účtu")
    cwd = env.proc_cwd(t.pid)
    if mail.check_high_impact(name) or cwd and mail.check_high_impact(cwd):
        return None, "Tohle schval v aplikaci (PROD, DB-, deploy, Proxmox)."
    slot = JO.slot_from_environ(env, env.proc_environ(t.pid))
    if not slot or not cwd:
        return None, f"nepoznám, pod jakým účtem {short} běží; vyřešte to v aplikaci"
    man = J.read_manifest(env).get(name)
    if man is None or (man.get("accountSlug") or "default") != slot:
        return None, f"{short} běží pod jiným účtem, než má zapsaný; vyřešte to přepnutím účtu v aplikaci."
    email = J.account_email(env, slot)
    if not email or scr["label"].split(" ")[0] != email:
        return None, f"dialog {short} jmenuje jiný účet, než pod kterým běží; vyřešte to v aplikaci"
    _, allowed, why = JO.switch_policy(env, cwd)
    if why or allowed and slot not in allowed:
        return None, f"Účet {JO.acct_say(slot)} není pro složku {short} povolený; vyřešte to v aplikaci."
    if _condition(raw, scr["top"]) is None:
        return None, f"dialog {short} na obrazovce nepoznám; vyřešte to v aplikaci"
    return Owner(name, t, slot, scr, raw), None


def owner_of(env, transcript):
    """The slot whose login the conversation belongs to (its last `session-owner` record), or None. Only for the
    sentence, it permits nothing."""
    import jarvisops as JO
    uuid = None
    for line in J.read_tail(transcript, 8 * 1024 * 1024) if transcript else ():
        if '"session-owner"' in line:
            try:
                d = json.loads(line)
            except ValueError:
                continue
            if isinstance(d, dict) and d.get("type") == "session-owner":
                uuid = d.get("accountUuid")
    for slot in JO.accounts(env) if isinstance(uuid, str) and uuid else ():
        for p in [os.path.join(J.slot_dir(env, slot), ".claude.json")] + (
                [os.path.join(env.home, ".claude.json")] if slot == "default" else []):
            acct = (J.read_json(p, {}, max_bytes=32 * 1024 * 1024) or {}).get("oauthAccount")
            if isinstance(acct, dict) and acct.get("accountUuid") == uuid:
                return slot
    return None


def owner_sentence(env, owners, owned_by):
    """`owned_by`: {name: slot | None} of `owner_of`; every session of one sentence runs on the same account."""
    import jarvisops as JO
    slot = owners[0].slot
    x = JO.acct_say(slot)
    here = x + (" (osobní)" if slot in JO.personal_accounts(env) else "")

    def of(o):
        a = owned_by.get(o.name)
        return f"účtu {JO.acct_say(a)}" if a and a != slot else "jinému účtu"
    n = len(owners)
    if n == 1:
        return (f"{J.short_name(owners[0].name)} čeká na dialogu cizího účtu: konverzace patří {of(owners[0])}, session teď "
                f"běží pod účtem {here}. Účet {x} uvidí celou její historii. Zkopírovat ji a pokračovat?")
    return (f"{n} {J.plural(n, 'session', 'sessions', 'sessions')} {J.plural(n, 'čeká', 'čekají', 'čeká')} na dialogu cizího "
            "účtu: " + ", ".join(f"{J.short_name(o.name)} (patří {of(o)})" for o in owners)
            + f". Teď běží pod účtem {here}. Účet {x} uvidí celou jejich historii. Zkopírovat je a pokračovat?")


def _owner_stands(mail, item, sessions):
    """`stands` for one session of an owner proposal: the screen alone decides, as for a trust one."""
    import jarvisops as JO
    name = item.get("name") or ""
    if (sessions.get(name) or {}).get("state") in GONE_STATES:
        return False
    t = trust_pane(mail, name)
    if isinstance(t, str):
        return None if t != "no-claude" else False
    raw, scr = _look_owner(mail, t.pane)
    if raw is None:
        return None
    if not scr or scr["stage"] != 1:
        return None if "Thissessionbelongstoanotheraccount" in squash("\n".join(J.screen_lines(raw))) else False
    return Owner(name, t, JO.slot_from_environ(mail.env, mail.env.proc_environ(t.pid)), scr, raw).fp == item.get("fp")


def _same_pane(mail, item):
    t = trust_pane(mail, item["name"])
    return not isinstance(t, str) and (t.pane, t.pid, t.start) == (item["pane"], item["pid"], item["start"])


def _owner_check(mail, item):
    ow, _ = read_owner(mail, item["name"])
    if not ow or ow.fp != item.get("fp"):
        return None, OWNER_CHANGED
    if mail.check_hands(ow.target, mail.env.now_ms()):
        return None, "někdo do ní píše"
    return ow, None


def _copy_one(mail, item, sleep):
    """None when the conversation is copied, else why not. Every key goes through `_press`, over the screen just read."""
    pane, name = item["pane"], item["name"]
    ow, why = _owner_check(mail, item)
    for _ in range(2):  # Exit -> Change login -> Copy
        if not ow or ow.scr["focus"] == "copy":
            break
        was = ow.scr["focus"]
        if _press(mail, pane, ow.raw, ow.scr["top"], "Down") is not True:
            return OWNER_CHANGED
        for _ in range(int(2 / STEP_S)):  # a loaded box redraws late; no second key before it did
            sleep(STEP_S)
            if (_look_owner(mail, pane)[1] or {}).get("focus") != was:
                break
        ow, why = _owner_check(mail, item)
        if ow and ow.scr["focus"] == was:
            return OWNER_CHANGED
    if not ow:
        return why
    if ow.scr["focus"] != "copy" or _press(mail, pane, ow.raw, ow.scr["top"], "Enter") is False:
        return OWNER_CHANGED
    label, box = ow.scr["label"], 0
    moved = entered = False
    end = time.monotonic() + COPY_WAIT_S
    for _ in range(int(COPY_WAIT_S / OWNER_POLL_S)):
        if time.monotonic() >= end:
            break
        sleep(OWNER_POLL_S)
        raw, scr = _look_owner(mail, pane)
        if raw is None:
            continue
        if scr and scr["stage"] == 2 and not entered:
            box = 0
            if scr["label"] != label or not _same_pane(mail, item) or mail.check_hands(ow.target, mail.env.now_ms()):
                return OWNER_UNSURE
            if scr["focus"] == "back" and not moved:
                moved = _press(mail, pane, raw, scr["top"], "Up") is not False
            elif scr["focus"] == "go":
                if _press(mail, pane, raw, scr["top"], "Enter") is False:
                    return OWNER_UNSURE
                entered = True
                end = time.monotonic() + COPY_WAIT_S
        elif not scr and _boxed(raw):
            box += 1
            if entered or box * OWNER_POLL_S >= BOX_STEADY_S:
                # the claude still runs: that was no Exit
                return None if _same_pane(mail, item) else OWNER_UNSURE
        else:
            box = 0
    return "nevím, jestli to prošlo" if entered else OWNER_UNSURE


def _boxed(raw):
    import jarvismail as M
    return M.screen_facts(raw)["box"]


def execute_owner(mail, args, sleep=time.sleep):
    """(ok, message): each session checked on its own; what does not fit is skipped and named in the result."""
    import jarvisops as JO
    if mail.off():
        return False, "Jarvis je vypnutý (off), nic jsem nepotvrdil."
    items = (args.get("items") or [])[:OWNER_MAX]
    done, skipped = [], []
    for i, item in enumerate(items):
        if i:
            sleep(2)
        why = _copy_one(mail, item, sleep)
        short = J.short_name(item["name"])
        done += [short] if why is None else []
        skipped += [f"{short} ({why})"] if why else []
    msg = f"Konverzace zkopírována pod účet {JO.acct_say(items[0]['slot'])}: {', '.join(done)}." if done else "Nic jsem nepotvrdil."
    return bool(done), msg + _left(skipped, args)


def _left(skipped, args):
    return (" Přeskočeno: " + ", ".join(skipped) + "." if skipped else "") + (
        " Čekají ještě: " + ", ".join(J.short_name(n) for n in args["rest"]) + "." if args.get("rest") else "")


# ------------------------------------------------------------------------------------------ interrupted by a restart
# F9 C: after a restart of the tmux server (a crash of the box, an OOM) the sessions come back idle; the ones it caught in
# the middle of a turn stand until somebody tells them. Both must say so: the last hook event before the restart, and
# the transcript (alone it looked open for 22 of 71). One fixed text per restart, after one yes; it is no answer: a
# session that waited for Lukáš (`ask`, `perm`) is only named.

CUT_MAX = 5
CUT_FRESH_MS = 24 * 3600 * 1000
CUT_BORN_MS = 10 * 60 * 1000
CUT_GAP_MS = 60 * 1000
CUT_TTL_MS = 2 * 3600 * 1000
CUT_WENT_ON = ("work", "askdone", "ask", "perm", "stop")
CUT_TEXT = ("Restart serveru tě přerušil uprostřed práce. Nejdřív zkontroluj, co se stihlo dokončit, a pak pokračuj, kde jsi "
            "skončil. Nic nevratného neopakuj naslepo. Příkazy, agenty a workflow na pozadí restart ukončil. "
            "Tohle není souhlas s ničím, na co ses ptal.")


def server_start(mail):
    """When the tmux server started (ms), or None: the key of "once per restart"."""
    rc, out = mail.tmux(["display-message", "-p", "#{start_time}"])
    return int(out.strip()) * 1000 if rc == 0 and re.fullmatch(r"\d{9,11}", out.strip()) else None


def _events_around(env, boot, now):
    """({name: its last event before the restart, without start / end}, the names with a sign of work since)."""
    day, before, after = 86400000, {}, set()
    paths = [os.path.join(J.events_archive_dir(env), time.strftime("%Y-%m-%d", time.gmtime(ms / 1000)) + ".ev")
             for ms in range(boot - CUT_FRESH_MS, now + day, day)]
    for p in paths + [env.events_path]:
        for line in J.read_tail(p, 32 * 1024 * 1024):
            e = J.parse_event(line)
            if not e or e.ev not in CUT_WENT_ON:
                continue
            if e.ms >= boot:
                after.add(e.name)
            elif e.ms >= boot - CUT_FRESH_MS and (e.name not in before or e.ms >= before[e.name].ms):
                before[e.name] = e
    return before, after


def _turn_open(transcript, boot):
    """Did the conversation stop in the middle of a turn at `boot`, with no answer since? Claude writes a pair with the
    model `<synthetic>` by itself after a resume: no sign of going on."""
    last = None
    for line in J.read_tail(transcript, 2 * 1024 * 1024) if transcript else ():
        try:
            d = json.loads(line) if line.startswith("{") else None
        except ValueError:
            continue
        if not isinstance(d, dict) or d.get("type") not in ("user", "assistant") or d.get("isSidechain") or d.get("isMeta"):
            continue
        ms = J._ts_ms(d.get("timestamp"))
        if ms is None:
            continue
        if ms < boot:
            last = d
        elif d["type"] == "assistant" and (d.get("message") or {}).get("model") != "<synthetic>":
            return False
    if not last:
        return False
    if last["type"] == "user":
        return not J._prompt_plain(last).lstrip().startswith("[Request interrupted")
    return (last.get("message") or {}).get("stop_reason") in (None, "tool_use") and not last.get("isApiErrorMessage")


def cut_sessions(env, mail, sessions, now, fold, boot):
    """([{name, pid}] the restart at `boot` interrupted at work and that stand since, [names] it caught waiting for Lukáš)."""
    items, asked = [], []
    if not boot or not 0 <= now - boot < CUT_FRESH_MS:
        return items, asked
    before, after = _events_around(env, boot, now)
    sent = {e.get("to") for e in mail.ledger(boot) if e.get("ev") == "cut" and e.get("boot") == boot}
    for name, s in sorted(sessions.items()):
        b = before.get(name)
        if not isinstance(s, dict) or s.get("self") or not b or b.ev == "stop" or name in after or name in sent:
            continue
        born = J._proc_start_ms(env, s.get("pid"))
        # both times are rounded to whole seconds
        if born is None or not -2000 <= born - boot <= CUT_BORN_MS:
            continue
        if s.get("state") != "idle" or s.get("limit") or s.get("waitingFor") or mail.check_high_impact(name) \
                or not mail.allowed(name):
            continue
        if b.ev in ("ask", "perm"):
            asked.append(name)
        elif _turn_open(s.get("transcript"), boot):
            t = mail.probe(name, fold, now)
            if not isinstance(t, str) and t.pid == s.get("pid"):
                items.append({"name": name, "pid": t.pid})
    return items, asked


def _shorts(names):
    return ", ".join(J.short_name(n) for n in names)


def cut_text(items, asked):
    """What jarvis-d says about the restart, or None."""
    n, out = len(items), []
    if items:
        out.append(f"Restart serveru přerušil {n} {J.plural(n, 'session', 'sessions', 'sessions')} uprostřed práce a od té doby "
                   f"stojí: {_shorts(i['name'] for i in items)}.")
    if asked:
        out.append(f"Před restartem serveru {'čekala' if len(asked) == 1 else 'čekaly'} na vaši odpověď: {_shorts(asked)}.")
    return " ".join(out) or None


def cut_sentence(items):
    return (f"Restart přerušil uprostřed práce: {_shorts(i['name'] for i in items)}. Poslat {'jí' if len(items) == 1 else 'jim postupně'} "
            f"pokyn, ať {'pokračuje' if len(items) == 1 else 'pokračují'}?")


def _cut_stands(mail, args, sessions):
    """`stands` of a cut proposal, from cheap facts only (every 30 s; queue_cut checks the rest)."""
    boot = server_start(mail)
    if boot is None or not sessions:
        return None
    return boot == args.get("boot") and any(
        s.get("state") == "idle" and s.get("pid") == i.get("pid") and not (
            (s.get("lastEvent") or {}).get("ev") in CUT_WENT_ON and (J._int(s["lastEvent"].get("ms")) or 0) >= boot)
        for i in args.get("items") or () for s in [sessions.get(i["name"]) or {}])


def queue_cut(mail, args, by):
    """(ok, message): the word to go on into the mail queue, a minute apart, for each approved session that still stands
    exactly as it did."""
    import jarvisops as JO
    import jarviswatch as JW
    if mail.off():
        return False, "Jarvis je vypnutý (off), nic jsem neposlal."
    env, boot = mail.env, args.get("boot")
    now = env.now_ms()
    still = cut_sessions(env, mail, JW.sessions_now(env, now), now, JO.daemon_fold(env), boot)[0] \
        if server_start(mail) == boot else []
    done, skipped = [], []
    for item in (args.get("items") or [])[:CUT_MAX]:
        name, why = item["name"], "už pokračuje, nebo to teď nejde ověřit"

        def sent():
            return "už dostala" if any(e.get("ev") == "cut" and e.get("to") == name and e.get("boot") == boot
                                       for e in mail.ledger(boot)) else None
        if item in still:
            at = now + len(done) * CUT_GAP_MS
            _, why = mail.send_approved(name, CUT_TEXT, by, guard=sent, extra={
                "auto": "cut", "opened": False, "boot": boot, "cutPid": item["pid"], "notBefore": at, "expires": at + CUT_TTL_MS})
        if why:
            skipped.append(f"{J.short_name(name)} ({why})")
        else:
            done.append(J.short_name(name))
    msg = f"Pokyn pokračovat {'dostane' if len(done) == 1 else 'dostanou postupně'}: {', '.join(done)}." if done else "Nic jsem neposlal."
    return bool(done), msg + _left(skipped, args)


def cut_gone(mail, rec):
    """Why the queued word to go on is no longer right, or None. What nobody can tell now is left to the probe."""
    boot = server_start(mail)
    if boot is not None and boot != rec.get("boot"):
        return "restart"
    for line in J.read_tail(mail.env.events_path, 262144):
        e = J.parse_event(line)
        if e and e.name == rec["to"] and e.ev in CUT_WENT_ON and e.ms >= rec["boot"]:
            return "went-on"
    t = mail.resolve_target(rec["to"])
    if not isinstance(t, str) and t.pid != rec.get("cutPid"):
        return "went-on"
    # the app keeps only the last lines of the events, so the transcript is asked too
    import jarviswatch as JW
    tr = (JW.sessions_now(mail.env, mail.env.now_ms()).get(rec["to"]) or {}).get("transcript")
    return "went-on" if tr and os.path.isfile(tr) and not _turn_open(tr, rec["boot"]) else None
