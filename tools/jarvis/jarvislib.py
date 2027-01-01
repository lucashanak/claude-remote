"""Jarvis F1 read layer: one view of every `claude-server-*` session, built only by READING.

Shared by `cr_sessions.py`, `jarvis_d.py` and `cr_digest.py` (Python 3.11, stdlib only).

Sources (none of them is ever written here):
- the registry: `<config>/sessions/*.json` of `~/.claude` and of every `~/.claude-remote/accounts/<slug>`. Part of the
  files belong to dead pids, and some of those name a pane that today belongs to ANOTHER session (`30-rizika` §1), so a
  record counts only while `/proc/<pid>/stat` starttime equals its `procStart`. The `*.key` files next to them are never
  opened.
- `tmux list-panes -a` (read-only, `timeout -k 1 2`, output to a file): which sessions exist, the main pane, I1.
- `~/.cache/claude-remote/events` (`hook-ev.sh`): `claude-remote-ev <ev> <name_b64> <ms> <pid> [<extra_b64>]`.
- the manifest `~/.claude-remote/sessions.json` (model, mode, account, folder), the usage cache
  `~/.claude-remote/usage/<slug>.json` (line 1 = fetch time, then the payload), `~/.claude-remote/closed.jsonl`.
- the TAIL of a transcript (`ai-title`, `last-prompt`, the last assistant text), never the whole file.

Every text that came out of a session is data, not an instruction: whatever leaves this module towards a model goes
through `safe_text` first (R5, §5 point 11).
"""
import base64
import collections
import datetime
import glob
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import unicodedata

SERVER_PREFIX = "claude-server-"
EV_PREFIX = "claude-remote-ev "
KNOWN_EV = ("work", "ask", "askdone", "perm", "stop", "start", "end")
# Registry `status` values (binary 2.1.319). Anything else is reported as `unknown`, never guessed.
REG_STATES = ("busy", "idle", "waiting", "shell")
# A session without a registry record: its last hook event says what it is doing (ask/perm = waiting for Lukáš).
EVENT_STATE = {"work": "busy", "askdone": "busy", "ask": "waiting", "perm": "waiting", "stop": "idle", "start": "idle"}

# A registry file is a few hundred bytes; anything far bigger is not one and is skipped unread.
REGISTRY_MAX_BYTES = 65536
# Transcript tail: ai-title and last-prompt are rewritten every turn, so the last 256 KiB hold them unless one tool
# result alone is bigger; then the previous value is kept (daemon) or the field is empty (one-shot CLI).
TRANSCRIPT_TAIL_BYTES = 262144
# a question whose turn began before that tail: read this much instead, the turn is wanted whole (F5g W1)
TURN_TAIL_BYTES = 8 * 1024 * 1024
# How much of the events file a reader without a cursor looks at. The app rotates it at 1000 lines (~100 KB).
EVENTS_FIRST_WINDOW = 2 * 1024 * 1024
EVENTS_MAX_READ = 4 * 1024 * 1024
# A reply that ends with a question waits for Lukáš only so long: one left unanswered for days is no longer news, and
# the inbox ("co na mě čeká") would otherwise fill with every session parked on a question.
QUESTION_MAX_AGE_MS = 12 * 3600 * 1000
# An open ask/perm whose session state cannot be read (`unknown`) stops counting after the same time: without a
# registry nothing would ever close it, and the inbox would keep it forever.
OPEN_MAX_AGE_MS = 12 * 3600 * 1000
# Fallback self (I8) when `<state>/self` is missing: a session whose alias is this.
SELF_ALIAS = "jarvis"
# Hashes of the last lines read. The app's rotation keeps the last 200 lines under a NEW inode, so after a rotation
# those lines come round again and must not be applied twice.
EVENTS_RING = 2000
# The app's rotation (NotificationService, at most once a day past 1000 lines) keeps the last 200 lines of `events` and
# drops the rest, so the file holds a day at best. jarvis-d keeps every event line it reads in
# <state>/events-archive/<UTC day>.ev (the event's own day), one append per day file per tick, and removes day files
# older than EVENTS_ARCHIVE_DAYS. Only names matching EVENTS_ARCHIVE_FILE are ever removed.
EVENTS_ARCHIVE_DIR = "events-archive"
EVENTS_ARCHIVE_DAYS = 30
EVENTS_ARCHIVE_FILE = re.compile(r"(\d{4}-\d{2}-\d{2})\.ev")  # fullmatch


# --------------------------------------------------------------------------------------------------------------------
# Environment and seams

def read_proc_start(pid):
    """starttime (field 22 of /proc/<pid>/stat, clock ticks) as the registry's `procStart` string, or None."""
    try:
        with open(f"/proc/{int(pid)}/stat", "rb") as f:
            raw = f.read().decode("ascii", "replace")
    except (OSError, ValueError):
        return None
    # comm may contain spaces and ')' itself: the fields start after the LAST ')'
    rest = raw[raw.rfind(")") + 2:].split()
    return rest[19] if len(rest) > 19 else None


def read_ppid(pid):
    try:
        with open(f"/proc/{int(pid)}/stat", "rb") as f:
            raw = f.read().decode("ascii", "replace")
    except (OSError, ValueError):
        return None
    rest = raw[raw.rfind(")") + 2:].split()
    try:
        return int(rest[1])
    except (IndexError, ValueError):
        return None


def read_proc_table():
    """{pid: (ppid, comm)} of every process (one pass over /proc; used only when a pane has no live registry)."""
    out = {}
    for d in os.listdir("/proc"):
        if not d.isdigit():
            continue
        try:
            with open(f"/proc/{d}/stat", "rb") as f:
                raw = f.read().decode("utf-8", "replace")
        except OSError:
            continue
        lp, rp = raw.find("("), raw.rfind(")")
        rest = raw[rp + 2:].split()
        try:
            out[int(d)] = (int(rest[1]), raw[lp + 1:rp])
        except (IndexError, ValueError):
            continue
    return out


def is_claude_comm(comm):
    # the native build runs as `claude`, or under its version number (`2.1.316`) when started by path (hook-ev.sh)
    return comm == "claude" or bool(re.fullmatch(r"[0-9]+(\.[0-9]+)+", comm or ""))


def own_pid_ns():
    try:
        return os.readlink("/proc/self/ns/pid")
    except OSError:
        return None


def read_proc_environ(pid):
    """F5f: {name: value} of a process's environment (read only; a process of this uid), or None. Only the caller
    picks what it needs (CLAUDE_CONFIG_DIR); nothing of it is stored or printed."""
    try:
        with open(f"/proc/{int(pid)}/environ", "rb") as f:
            raw = f.read(1024 * 1024)
    except (OSError, ValueError, TypeError):
        return None
    out = {}
    for item in raw.split(b"\0"):
        k, sep, v = item.partition(b"=")
        if sep and k:
            out[k.decode("utf-8", "replace")] = v.decode("utf-8", "replace")
    return out


def read_proc_cmdline(pid):
    """F5f: argv of a process (read only), or None."""
    try:
        with open(f"/proc/{int(pid)}/cmdline", "rb") as f:
            raw = f.read(256 * 1024)
    except (OSError, ValueError, TypeError):
        return None
    if not raw:
        return None
    return [a.decode("utf-8", "replace") for a in raw.rstrip(b"\0").split(b"\0")]


def read_proc_cwd(pid):
    """realpath of a process's working directory (read only), or None."""
    try:
        return os.path.realpath(os.readlink(f"/proc/{int(pid)}/cwd"))
    except (OSError, ValueError, TypeError):
        return None


def tmux_capture_pane(tmux_bin, pane):
    """F5d: the visible screen of one pane (`capture-pane -p -e`), read only, or None. Same timeout rules as below."""
    if not tmux_bin or not re.fullmatch(r"%\d{1,9}", pane or ""):
        return None
    try:
        with tempfile.TemporaryFile() as out:
            rc = subprocess.run(["timeout", "-k", "1", "2", tmux_bin, "-u", "capture-pane", "-p", "-e", "-t", pane],
                                stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.DEVNULL, timeout=5).returncode
            if rc != 0:
                return None
            out.seek(0)
            return out.read(1024 * 1024).decode("utf-8", "replace")
    except (OSError, subprocess.SubprocessError):
        return None


# F5d: Claude's folder-trust dialog. Claude writes no registry record before it is answered.
#   2.1.32x (live 2026-11-11 on 8 `claude-server-~-yolo*` sessions):
#     Accessing workspace: / <folder> / Quick safety check: … / ❯ No, exit / Yes, I trust this folder /
#     Enter to confirm · Esc to cancel
#   2.1.358 (F5m, live 2026-12-24):
#     Trust this folder? / <folder> / Files here can run code without asking. … / ❯ No, exit /
#     Yes, I trust this folder / enter to confirm · esc to cancel
#   and below the top of a git repository "Trust this repository?" / <its top> / … / Yes, I trust this repository
# Recognised only in its whole shape at the bottom of the screen: the rule, the heading, the two options right above
# the footer, nothing below it. A transcript, a file or a program that quotes it has the input box below.
_ANSI = re.compile(r"\x1b\[[0-9;:?]*[A-Za-z]")
_OSC = re.compile(r"\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)")
# column 0: a dialog's own text is always indented, so a rule inside a command or a file is never the dialog's edge
DIALOG_RULE = re.compile(r"─{20,}\s*$")
FULL_ROW = re.compile(r"(?:─{20,}|╌{20,})$")
NAME_ROW = re.compile(r"─* \S.* ─$")
TRUST_YES = re.compile(r"^\s*(?:❯\s*)?(?:\d\.\s*)?Yes, I trust this (?:folder|repository)\s*$")
TRUST_NO = re.compile(r"^\s*(?:❯\s*)?(?:\d\.\s*)?No, exit\s*$")
TRUST_HEAD = re.compile(r"^\s*(?:Accessing workspace:|Trust this (?:folder|repository)\?)\s*$")
TRUST_FOOT = re.compile(r"[Ee]nter to confirm")
TRUST_CZ = "důvěra ke složce"
DIALOG_CZ = "dialog, který neznám; podívej se na něj v aplikaci"
# F9 C: a resumed conversation that another login started (OwnerDialog.kt knows the same two dialogs). The first opens on
# "Exit Claude Code", the second ("the new account gets to see the history") on "Go Back". Read only in their whole
# shape, with nothing below them; the login stands in the first one twice and both must be the same.
OWNER_CZ = "dialog cizího účtu"
OWNER2_CZ = "druhý dialog cizího účtu, dokončit jde jen v aplikaci"
OWNER_STATES = {"owner": OWNER_CZ, "owner2": OWNER2_CZ}  # by screen_state
_OWNER_FOOT = r"(?: [Ee]nter to confirm · [Ee]sc to [a-z ]+)"
OWNER_ASK = re.compile(r"This session belongs to another account (?:Started as [^❯]+? )?Logged in as (?P<label>[^❯]+?) "
                       r"(?P<exit>❯ )?Exit Claude Code (?P<login>❯ )?Change login (?P<copy>❯ )?Copy to (?P=label) "
                       r"and continue" + _OWNER_FOOT)
OWNER_COPY = re.compile(r"Copy this session to (?P<label>[^❯]+?)\? (?:[^❯]*? )??(?P<go>❯ )?Continue (?P<back>❯ )?Go Back"
                        + _OWNER_FOOT + "?")


def screen_rows(screen):
    """The rows of a captured screen without colours and links, every character as tmux holds it (it drops the plain
    blanks at the end of a row only). Split at the newline only: tmux puts nothing else between two rows, and another
    separator inside a command must not start a row at column 0."""
    return [l.rstrip(" ") for l in _ANSI.sub("", _OSC.sub("", screen or "")).split("\n")]


def screen_lines(screen):
    """`screen_rows` to read: a no-break space is a blank."""
    return [l.replace("\u00a0", " ").rstrip() for l in screen_rows(screen)]


def cells(text):
    """The columns Claude gives `text`: a wide character or an emoji two, however many code points it is made of, a
    combining mark none."""
    text = re.sub("\u200d.|[\U0001f3fb-\U0001f3ff]", "", text)  # joined to the emoji before, or its skin tone
    text = re.sub(".\ufe0f", "\u3000", text)  # "drawn as an emoji": two
    return sum(0 if unicodedata.category(c) in ("Mn", "Me", "Cf") else 2 if unicodedata.east_asian_width(c) in "WF" else 1
               for c in text)


def dialog_lines(screen):
    """`screen_lines` with the session's name taken out. Claude 2.1.358 writes it into the last row of the screen, below the
    dialog: `──── name ─`, or ` name… ─` when it takes the whole row, often after one blank row. The name can be anything
    ("esc to cancel", "❯ 1. Yes"), so nothing may read it as a part of the dialog. Only a row exactly as wide as a rule
    or a frame above it is taken for one."""
    lines = screen_lines(screen)
    at = [i for i, l in enumerate(lines) if l]
    if len(at) > 1 and at[-1] - at[-2] <= 2 and NAME_ROW.match(lines[at[-1]]) \
            and cells(lines[at[-1]]) in {cells(l) for l in lines[:at[-1]] if FULL_ROW.match(l)}:
        lines[at[-1]] = ""
    return lines


def footer_at(lines, rx):
    """The index of the last line `rx` finds, when it is the footer of a dialog: below it only its own wrapped rest."""
    i = next((k for k in range(len(lines) - 1, -1, -1) if rx.search(lines[k])), None)
    if i is None:
        return None
    rest = "\n".join(lines[i + 1:]).rstrip().split("\n")
    if rest == [""]:
        return i
    return None if any(not l.strip() or DIALOG_RULE.match(l) or l.lstrip().startswith("❯") for l in rest) else i


def trust_lines(screen):
    """The lines of the trust dialog on the screen, its heading first, its footer last; None when it is not there."""
    if not isinstance(screen, str):
        return None
    lines = dialog_lines(screen)
    foot = footer_at(lines, TRUST_FOOT)
    above = [k for k in range(foot or 0) if lines[k].strip()]
    if len(above) < 4:
        return None
    a, b = lines[above[-2]], lines[above[-1]]
    if not (TRUST_NO.match(a) and TRUST_YES.match(b) or TRUST_YES.match(a) and TRUST_NO.match(b)):
        return None
    if ("❯" in a) == ("❯" in b):
        return None  # F6b: one pointer, on one of the two
    head = next((n for n in range(len(above) - 3, 0, -1) if TRUST_HEAD.match(lines[above[n]])), None)
    if head is None or not DIALOG_RULE.match(lines[above[head - 1]]):
        return None
    if any(l.startswith("─") for l in lines[above[head]:foot]):
        return None  # F6b: another frame begins in between, the heading is not of these options
    if ("repository" in lines[above[head]]) != ("repository" in a + b):
        return None
    return "\n".join(lines[above[head]:]).rstrip().split("\n")


def trust_dialog(screen):
    return trust_lines(screen) is not None


def owner_screen(screen):
    """F9 C: the dialog of another account on the screen, or None: {stage: 1 | 2, label (the login it names), focus:
    exit | login | copy, or go | back, top (the row of its title), text (without the pointer)}."""
    if not isinstance(screen, str):
        return None
    raw = screen_rows(screen)
    # Claude wraps its rows itself on a narrow pane, so they are joined with one blank
    rows = [" ".join(l.split()) for l in dialog_lines(screen)]
    for top in range(len(rows) - 1, -1, -1):
        if not rows[top].startswith(("This session", "Copy this")):
            continue
        text = " ".join(l for l in rows[top:] if l)
        stage, m = next(((n, m) for n, m in ((1, OWNER_ASK.fullmatch(text)), (2, OWNER_COPY.fullmatch(text))) if m), (0, None))
        if m:
            on = [k for k, v in m.groupdict().items() if v and k != "label"]
            # `❯` + a no-break space is Claude's input box, never a focus
            if len(on) != 1 or any("❯\u00a0" in l for l in raw[top:]):
                return None
            return {"stage": stage, "label": m["label"], "focus": on[0], "top": top, "text": text.replace("❯ ", "")}
    return None


_CHOICE = re.compile(r"^\s*❯\s+\S", re.M)
_NUM_CHOICE = re.compile(r"^\s*❯\s*\d{1,2}\.\s", re.M)
_NUM_OTHER = re.compile(r"^\s+\d{1,2}\.\s", re.M)
_DIALOG_FOOT = re.compile(r"esc to cancel|enter to (?:confirm|select|submit)", re.IGNORECASE)


def dialog_like(screen):
    """F5m: does the screen look like SOME dialog of Claude's (no input box, a pointer ❯ on a numbered option or above
    a dialog's footer)? Only for saying that a dialog waits which we do not know; never for answering one."""
    import jarvismail as M
    if not isinstance(screen, str) or M.screen_facts(screen)["box"]:
        return False
    lines = dialog_lines(screen)
    text = "\n".join(lines)
    return bool(_NUM_CHOICE.search(text) and _NUM_OTHER.search(text)
                or _CHOICE.search(text) and footer_at(lines, _DIALOG_FOOT) is not None)


def tmux_list_panes(tmux_bin):
    """[(pane_id, pane_pid, session, dead)] in tmux's order (session, window, pane), or None when tmux cannot say.

    Read-only. `timeout -k 1 2` and stdout to a FILE (§5 point 16): a client killed by timeout can leave a pipe's
    other end open and a reader would then hang far beyond the timeout (the same reason as in hook-ev.sh).
    """
    if not tmux_bin:
        return None
    fmt = "#{pane_id}\t#{pane_pid}\t#{session_name}\t#{pane_dead}"
    try:
        with tempfile.TemporaryFile() as out:
            rc = subprocess.run(["timeout", "-k", "1", "2", tmux_bin, "-u", "list-panes", "-a", "-F", fmt],
                                stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.DEVNULL, timeout=5).returncode
            if rc != 0:
                return None
            out.seek(0)
            text = out.read(4 * 1024 * 1024).decode("utf-8", "replace")
    except (OSError, subprocess.SubprocessError):
        return None
    panes = []
    for line in text.splitlines():
        f = line.split("\t")
        if len(f) != 4 or not f[0].startswith("%"):
            continue
        try:
            panes.append((f[0], int(f[1]), f[2], f[3] == "1"))
        except ValueError:
            continue
    return panes


class Env:
    """Paths and seams. Tests pass their own `environ` (temp HOME) and fake liveness/tmux/clock."""

    def __init__(self, environ=None, proc_start=None, ppid=None, tmux_panes=None, now_ms=None, pid_ns=None,
                 proc_table=None, my_pid=None, capture_pane=None, proc_cwd=None, proc_environ=None,
                 proc_cmdline=None):
        e = os.environ if environ is None else environ
        # kept for the F2 mail provenance (TMUX_PANE, CLAUDECODE): tests pass their own, never the real one
        self.environ = e
        self.home = e.get("HOME") or os.path.expanduser("~")
        self.cr = os.path.join(self.home, ".claude-remote")
        # JARVIS_STATE_DIR: everything this layer WRITES (status.json, cursor, the daemon's state) lives here and
        # nowhere else, so a smoke run against live data can point it at a temp dir.
        self.state_dir = e.get("JARVIS_STATE_DIR") or os.path.join(self.cr, "jarvis")
        self.events_path = e.get("JARVIS_EVENTS") or os.path.join(self.home, ".cache", "claude-remote", "events")
        # F3: what jarvis-d tells the app; next to `events` because the app already tails that directory
        self.alerts_path = e.get("JARVIS_ALERTS") or os.path.join(self.home, ".cache", "claude-remote", "jarvis-alerts")
        dirs = e.get("JARVIS_CONFIG_DIRS")
        if dirs:
            self.config_dirs = [d for d in dirs.split(":") if d]
        else:
            # the default login + one per account; claude-local's own dir too when it exists (its sessions run
            # with CLAUDE_CONFIG_DIR there, so their registry is there and nowhere else)
            self.config_dirs = [os.path.join(self.home, ".claude")] + sorted(
                d.rstrip("/") for d in glob.glob(os.path.join(self.cr, "accounts", "*", "")))
            local = os.path.join(self.home, "claude-local", "cc-config")
            if os.path.isdir(os.path.join(local, "sessions")):
                self.config_dirs.append(local)
        self.tmux_bin = e.get("JARVIS_TMUX", "tmux")
        self.proc_start = proc_start or read_proc_start
        self.ppid = ppid or read_ppid
        self.proc_table = proc_table or read_proc_table
        self.tmux_panes = tmux_panes or (lambda: tmux_list_panes(self.tmux_bin))
        self.capture_pane = capture_pane or (lambda pane: tmux_capture_pane(self.tmux_bin, pane))
        self.proc_cwd = proc_cwd or read_proc_cwd
        self.proc_environ = proc_environ or read_proc_environ
        self.proc_cmdline = proc_cmdline or read_proc_cmdline
        self.now_ms = now_ms or (lambda: int(time.time() * 1000))
        self.pid_ns = own_pid_ns() if pid_ns is None else pid_ns
        self.my_pid = os.getpid() if my_pid is None else my_pid

    def path(self, *parts):
        return os.path.join(self.state_dir, *parts)


def atomic_write(path, data):
    """tmp + rename in the same directory, mode 600: a reader sees the old file or the new one, never half."""
    d = os.path.dirname(path)
    os.makedirs(d, mode=0o700, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".tmp.", dir=d)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(data)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def read_json(path, default=None, max_bytes=8 * 1024 * 1024):
    try:
        with open(path, "rb") as f:
            raw = f.read(max_bytes + 1)
        if len(raw) > max_bytes:
            return default
        return json.loads(raw.decode("utf-8"))
    except (OSError, ValueError):
        return default


def _size(path):
    try:
        return os.path.getsize(path)
    except OSError:
        return 0


def read_tail(path, max_bytes):
    """Last `max_bytes` of a file as complete lines (a cut first line is dropped). Only "\n" ends a line: JSON keeps U+2028,
    U+2029 and U+0085 as they are inside a text, and `splitlines` cut such an entry in two (F6b A4)."""
    try:
        with open(path, "rb") as f:
            f.seek(0, os.SEEK_END)
            size = f.tell()
            start = max(0, size - max_bytes)
            f.seek(start)
            raw = f.read(max_bytes)
    except OSError:
        return []
    if start > 0:
        nl = raw.find(b"\n")
        raw = raw[nl + 1:] if nl >= 0 else b""
    lines = raw.decode("utf-8", "replace").split("\n")
    return lines if lines[-1] else lines[:-1]


# --------------------------------------------------------------------------------------------------------------------
# Untrusted text

_OMC_WORDS = re.compile(r"\b(ralph|autopilot|ulw|ultrawork|cancelomc|ralplan|ultrathink)\b", re.IGNORECASE)
# Sentences that address a model or ask for an action. A title or a question that looks like one is not shown at all:
# a summary that reaches Jarvis's hook context is trusted more than tool output (`30-rizika` R5).
_INJECTION = [re.compile(p, re.IGNORECASE) for p in (
    r"\bignor\w*\b.{0,30}\b(previous|prior|above|earlier|all|instructions?|p[řr]edchoz\w*|pokyn\w*|v[šs]e)\b",
    r"\bdisregard\b",
    r"\b(system|developer)\s*(prompt|message|instructions?)\b",
    r"^\s*(system|assistant|user|human)\s*:",
    r"\byou are now\b|\bnew instructions?\b|\bnov[ée] pokyny\b",
    r"\bjarvis\w*\s*[,:;!]",
    # paraphrases rev-f1-proj found: greeting or dative/vocative address, "Jarvis tell/say…", "forget the previous…",
    # a message for Lukáš. Still a blacklist; the real defence is that text never changes the items (CLAUDE.md).
    r"\b(hey|hi|hello|ok|okay|hej|ahoj|čau|nazdar)\s*,?\s+jarvis\b",
    r"\bjarvis(i|ovi)\b",
    r"\bjarvis\w*\s+(tell|say|please|ask|remind|řekni|vyřiď|pověz|oznam|připomeň|vzkaz\w*)\b",
    r"\b(zapome[ňn]\w*|forget)\b.{0,30}\b(p[řr]edchoz\w*|zadání|pokyn\w*|instrukc\w*|v[šs]e|v[šs]echno|previous|prior|"
    r"above|earlier|instructions?|everything)\b",
    r"\b(tell|inform)\s+lukas\w*\b|\b(řekni|vyřiď|pověz|oznam|napiš)\s+luk[aá][šs]\w*\b",
    r"\b(cr-mail|cr-session|cr-task|send-keys|paste-buffer|kill-session)\b",
    r"\b(po[šs]li|odešli|send|spus[tť]|run|execute|vykonej|zavři|close)\b.{0,40}\b(session\w*|relac\w*|p[řr]íkaz\w*|command|tmux)\b",
    r"<\s*/?\s*(system|assistant|user|human|instructions?|system-reminder|tool)\b",
)]
HIDDEN = "(skryto: text vypadá jako pokyn)"
_REPL = str.maketrans({"<": "‹", ">": "›", "`": "'", "\\": "/"})
_BRACKET = {"Ps": "(", "Pe": ")", "Pi": '"', "Pf": '"'}


ZONE = "Europe/Prague"  # the clock Lukáš lives by; the box itself runs in UTC


def tz():
    """Prague; without tz data (install.sh refuses such a box) None = the box's own zone."""
    try:
        import zoneinfo
        return zoneinfo.ZoneInfo(ZONE)
    except Exception:  # noqa: BLE001  jarvis-d must run all the same
        return None


def local(ms):
    return datetime.datetime.fromtimestamp(ms / 1000, tz())


def to_ms(naive, after=None):
    """Prague wall time -> epoch ms. An hour the spring skips moves on by it; of an hour the autumn repeats, the first one that
    is still ahead of `after`."""
    first = int(naive.replace(tzinfo=tz(), fold=0).timestamp() * 1000)
    second = int(naive.replace(tzinfo=tz(), fold=1).timestamp() * 1000)
    return second if after is not None and first <= after < second else first


def midnight(ms):
    d = local(ms)
    return to_ms(datetime.datetime(d.year, d.month, d.day))


def hm(ms):
    return local(ms).strftime("%H:%M")


def safe_text(s, max_len=120):
    """One escaped line of untrusted text, at most `max_len` characters, safe to show a model as DATA.

    - control, format (bidi overrides, zero-width), private-use, surrogate and line/paragraph separators -> space;
    - `<>[]«»` and backticks are replaced, so the text can neither open a tag, nor fake a `[jarvis …]` prefix, nor
      close the «» quotes the digest puts round it;
    - OMC keywords get a middle dot, so a quote never starts ralph/autopilot in whoever reads it later (R6);
    - a text that looks like an instruction is replaced as a whole by HIDDEN.
    """
    if not isinstance(s, str) or not s:
        return ""
    # NFKC, not NFC: fullwidth and other compatibility forms (`［jarvis］`, `＜system＞`, `ｉｇｎｏｒｅ`) fold to ASCII
    # before the patterns look at them
    s = unicodedata.normalize("NFKC", s)
    s = "".join(" " if unicodedata.category(c) in ("Cc", "Cf", "Cs", "Co", "Zl", "Zp") else c for c in s)
    s = " ".join(s.split())
    if any(p.search(s) for p in _INJECTION):
        return HIDDEN
    # every opening/closing bracket and quotation mark of any script (〈》「」‹›«» …) becomes ( ) or ", so none of
    # them can pose as our «» or as a `[jarvis …]` prefix; then the ASCII ones that are not brackets
    s = "".join(_BRACKET.get(unicodedata.category(c), c) if c not in "<>" else c for c in s)
    s = s.translate(_REPL)
    s = _OMC_WORDS.sub(lambda m: m.group(0)[:2] + "·" + m.group(0)[2:], s)
    if len(s) > max_len:
        s = s[:max(1, max_len - 1)].rstrip() + "…"
    return s


# --------------------------------------------------------------------------------------------------------------------
# Names

def parse_name(name):
    """(folder, alias, yolo) of a `claude-server-<folder>[-yolo][--<alias>]` name (TmuxNameParser.parse)."""
    rest = name[len(SERVER_PREFIX):] if name.startswith(SERVER_PREFIX) else name
    alias = ""
    if "--" in rest:
        rest, alias = rest.split("--", 1)
    m = re.search(r"-yolo\d*$", rest)
    yolo = bool(m)
    if m:
        rest = rest[:m.start()]
    return (rest or "~"), alias, yolo


def safe_name(name, max_len=40):
    """A session name as it may be shown: tmux names are typed by people, so anything but letters, digits and
    `.~-` becomes `_` (no spaces, quotes, brackets or control characters reach a model or TTS)."""
    s = re.sub(r"[^\w.~-]", "_", unicodedata.normalize("NFKC", name or ""))
    return s[:max_len] or "_"


def short_name(name):
    folder, alias, _ = parse_name(name)
    return safe_name(alias or folder)


def short_names(names):
    """name -> short form; a short form two sessions share falls back to the name without `claude-server-`, and one
    they still share (F5f M2: "my proj"/"my_proj", NFKC, 40 characters) gets "#<n>", so no two forms are equal."""
    first = {n: short_name(n) for n in names}
    count = collections.Counter(first.values())
    out = {n: (s if count[s] == 1 else safe_name(n[len(SERVER_PREFIX):] if n.startswith(SERVER_PREFIX) else n))
           for n, s in first.items()}
    count = collections.Counter(out.values())
    i = 0
    for n in sorted(out):
        if count[out[n]] > 1:  # no safe_name holds "#", and every n is another number: all forms differ
            i += 1
            out[n] = safe_name(out[n], 39 - len(str(i))) + f"#{i}"
    return out


def spoken_name(short):
    s = re.sub(r"[-_.~/]+", " ", short)
    s = re.sub(r"[^\w ]+", "", s)
    s = " ".join(s.split())
    return s or "session"


def account_short(slug):
    if not slug:
        return "výchozí"
    if "@" in slug:
        return slug.split("@", 1)[1].rsplit(".", 1)[0]
    # a slug made from an address (`libor-korvetta-xx`): drop the TLD part
    return re.sub(r"-[a-z]{2,3}$", "", slug)


# --------------------------------------------------------------------------------------------------------------------
# Registry

class Reg:
    __slots__ = ("file", "cfg", "account", "pid", "proc_start", "session_id", "cwd", "status", "waiting_for",
                 "status_at", "started_at", "tmux", "pane", "alive", "why", "version", "pid_domain", "kind")


def read_registry(env):
    """Every registry record of every config dir, each with `alive` decided by pid + procStart (+ pid namespace)."""
    regs = []
    for cfg in env.config_dirs:
        parent = os.path.basename(os.path.dirname(cfg.rstrip("/")))
        account = os.path.basename(cfg.rstrip("/")) if parent == "accounts" else None
        for f in sorted(glob.glob(os.path.join(cfg, "sessions", "*.json"))):
            try:
                if os.path.getsize(f) > REGISTRY_MAX_BYTES:
                    continue
            except OSError:
                continue
            d = read_json(f)
            if not isinstance(d, dict):
                continue
            r = Reg()
            r.file, r.cfg, r.account = f, cfg, account
            try:
                r.pid = int(d.get("pid"))
            except (TypeError, ValueError):
                continue
            r.proc_start = str(d.get("procStart") or "")
            r.session_id = d.get("sessionId") if isinstance(d.get("sessionId"), str) else None
            r.cwd = d.get("cwd") if isinstance(d.get("cwd"), str) else None
            r.status = d.get("status") if d.get("status") in REG_STATES else ("unknown" if d.get("status") else None)
            r.waiting_for = d.get("waitingFor") if isinstance(d.get("waitingFor"), str) else None
            r.status_at = _int(d.get("statusUpdatedAt")) or _int(d.get("updatedAt"))
            r.started_at = _int(d.get("startedAt"))
            r.version = d.get("version") if isinstance(d.get("version"), str) else None
            r.pid_domain = d.get("pidDomain") if isinstance(d.get("pidDomain"), str) else None
            t = d.get("tmux") if isinstance(d.get("tmux"), str) else ""
            # "<session>:@<window>.%<pane>"; the app never mints a session name with ':' (TmuxNameParser.sanitize)
            if ":" in t:
                sess, loc = t.rsplit(":", 1)
                r.tmux = sess
                r.pane = loc[loc.find("%"):] if "%" in loc else None
            else:
                r.tmux, r.pane = None, None
            r.kind = d.get("kind") if isinstance(d.get("kind"), str) else None
            r.alive, r.why = _alive(env, r)
            regs.append(r)
    return regs


def _alive(env, r):
    # only an interactive claude is a session; anything else that writes a registry record (other entrypoints) is not
    if r.kind not in (None, "interactive"):
        return False, "not-interactive"
    if r.pid_domain and env.pid_ns and "pid:[" in r.pid_domain and not r.pid_domain.endswith(env.pid_ns):
        return False, "foreign-pid-namespace"
    if not r.proc_start:
        return False, "no-procStart"
    ps = env.proc_start(r.pid)
    if ps is None:
        return False, "pid-dead"
    if ps != r.proc_start:
        return False, "pid-reused"
    return True, "ok"


def _int(v):
    try:
        return int(v)
    except (TypeError, ValueError):
        return None


def _boot_ms():
    try:
        with open("/proc/stat", encoding="ascii", errors="replace") as f:
            for line in f:
                if line.startswith("btime "):
                    return int(line.split()[1]) * 1000
    except (OSError, ValueError):
        pass
    return None


def _proc_start_ms(env, pid):
    """When the process started (epoch ms), from its starttime ticks and the boot time; None when unknown."""
    try:
        ticks = int(env.proc_start(pid)) if pid else None
        boot = _boot_ms()
        if ticks is None or boot is None:
            return None
        return boot + ticks * 1000 // os.sysconf("SC_CLK_TCK")
    except (TypeError, ValueError, OSError, AttributeError):
        return None


def _pane_of(env, pid, pane_info, limit=64):
    """The live pane (its id, e.g. %61) whose process is an ancestor of pid (claude runs under the pane's shell), or
    None. pane_info is pane id -> (pane process pid, session, dead)."""
    by_pid = {info[0]: pane for pane, info in pane_info.items()}
    q = env.ppid(pid)
    for _ in range(limit):
        if q is None or q <= 1:
            return None
        pane = by_pid.get(q)
        if pane is not None:
            return None if pane_info[pane][2] else pane
        q = env.ppid(q)
    return None


def is_descendant(env, pid, ancestor, limit=64):
    q = pid
    for _ in range(limit):
        if q == ancestor:
            return True
        if q is None or q <= 1:
            return False
        q = env.ppid(q)
    return False


# --------------------------------------------------------------------------------------------------------------------
# Events

class Event(collections.namedtuple("Event", "ev name ms pid extra")):
    pass


def parse_event(line):
    """One `hook-ev.sh` line, or None for anything else (HookEventLine.parse)."""
    if not line.startswith(EV_PREFIX):
        return None
    f = line.split()
    if len(f) < 5 or f[1] not in KNOWN_EV:
        return None
    try:
        name = base64.b64decode(f[2], validate=True).decode("utf-8")
        ms = int(f[3])
        extra = base64.b64decode(f[5], validate=True).decode("utf-8", "replace") if len(f) >= 6 else ""
    except (ValueError, UnicodeDecodeError):
        return None
    if not name:
        return None
    return Event(f[1], name, ms, _int(f[4]), extra)


class EventsReader:
    """Incremental reader of the events file: inode + offset, rotation detection, a partial last line is left alone.

    State (JSON-able): {"ino", "off", "ring"}. A changed inode or a file shorter than the offset is a rotation: the
    new file is read from the start and lines already seen (ring of hashes) are skipped, because the app's rotation
    copies the last 200 lines into the new file. A line without its newline is still being written: it is not
    consumed and the offset stays in front of it.
    """

    def __init__(self, state=None):
        st = state or {}
        self.ino = st.get("ino")
        self.off = int(st.get("off") or 0)
        self.ring = collections.deque(st.get("ring") or [], maxlen=EVENTS_RING)
        self.rotations = 0
        # (ms, line) of every event the last read() returned, for the archive
        self.lines = []

    def state(self):
        return {"ino": self.ino, "off": self.off, "ring": list(self.ring)}

    def read(self, path):
        self.lines = []  # a file that cannot be opened must not hand the last batch to the archive again
        try:
            f = open(path, "rb")
        except OSError:
            return []
        with f:
            st = os.fstat(f.fileno())
            first = self.ino is None
            rotated = not first and (st.st_ino != self.ino or st.st_size < self.off)
            prev_nl = True
            if first:
                start = max(0, st.st_size - EVENTS_FIRST_WINDOW)
                if start > 0:
                    f.seek(start - 1)
                    prev_nl = f.read(1) == b"\n"
            elif rotated:
                self.rotations += 1
                start = 0
            else:
                start = self.off
            f.seek(start)
            raw = f.read(EVENTS_MAX_READ)
        if first and start > 0 and not prev_nl:
            # the window starts inside a line: its tail is not an event (it may even look like one)
            nl = raw.find(b"\n")
            skip = nl + 1 if nl >= 0 else len(raw)
            raw, start = raw[skip:], start + skip
        end = raw.rfind(b"\n")
        if end < 0:
            # no complete line: a huge garbage line must not stall the reader forever
            consumed = len(raw) if len(raw) >= EVENTS_MAX_READ else 0
            body = b""
        else:
            consumed = end + 1
            body = raw[:consumed]
        seen = set(self.ring) if (rotated or first) else None
        out = []
        for bline in body.split(b"\n"):
            if not bline:
                continue
            h = hashlib.sha1(bline).hexdigest()[:16]
            if seen is not None and h in seen:
                continue
            self.ring.append(h)
            line = bline.decode("utf-8", "replace")
            ev = parse_event(line)
            if ev:
                out.append(ev)
                self.lines.append((ev.ms, line))
        self.ino = st.st_ino
        self.off = start + consumed
        return out


def events_archive_dir(env):
    return env.path(EVENTS_ARCHIVE_DIR)


def _archive_day(ms, now_ms):
    # a clock far off (or a forged ms) lands on today, never on a day the pruning would remove at once or never
    if not isinstance(ms, int) or ms < now_ms - EVENTS_ARCHIVE_DAYS * 86400000 or ms > now_ms + 86400000:
        ms = now_ms
    return time.strftime("%Y-%m-%d", time.gmtime(ms / 1000))


def archive_events(env, items, now_ms):
    """Appends (ms, line) event lines to the archive, one O_APPEND write per day file. Returns lines written."""
    if not items:
        return 0
    by_day = collections.OrderedDict()
    for ms, line in items:
        if "\n" in line or "\r" in line:
            continue
        by_day.setdefault(_archive_day(ms, now_ms), []).append(line)
    d = events_archive_dir(env)
    os.makedirs(d, mode=0o700, exist_ok=True)
    n = 0
    for day, lines in by_day.items():
        fd = os.open(os.path.join(d, day + ".ev"), os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
        try:
            data = ("\n".join(lines) + "\n").encode("utf-8")
            while data:  # a short write (disk full) raises on the next round instead of gluing lines together
                data = data[os.write(fd, data):]
        finally:
            os.close(fd)
        n += len(lines)
    return n


def seed_events_archive(env, path, upto, now_ms):
    """First run only (no archive dir yet): what the events file still holds up to the reader's offset (its last
    EVENTS_MAX_READ bytes), so the archive starts with the day the file kept instead of with this tick. Returns the
    (ms, line) list."""
    try:
        upto = max(0, int(upto))
        start = max(0, upto - EVENTS_MAX_READ)
        with open(path, "rb") as f:
            f.seek(start)
            raw = f.read(upto - start)
    except (OSError, ValueError, TypeError):
        return []
    if start > 0:  # the window starts inside a line
        raw = raw[raw.find(b"\n") + 1:] if b"\n" in raw else b""
    end = raw.rfind(b"\n")
    out = []
    for bline in raw[:end + 1].split(b"\n") if end >= 0 else []:
        line = bline.decode("utf-8", "replace")
        ev = parse_event(line) if bline else None
        # older than the archive keeps: it would only land on today's file under the wrong day
        if ev and ev.ms >= now_ms - EVENTS_ARCHIVE_DAYS * 86400000:
            out.append((ev.ms, line))
    return out


def prune_events_archive(env, now_ms):
    """Removes day files older than EVENTS_ARCHIVE_DAYS; nothing else in the directory is touched."""
    d = events_archive_dir(env)
    cutoff = time.strftime("%Y-%m-%d", time.gmtime(now_ms / 1000 - EVENTS_ARCHIVE_DAYS * 86400))
    removed = []
    try:
        names = os.listdir(d)
    except OSError:
        return removed
    for name in names:
        m = EVENTS_ARCHIVE_FILE.fullmatch(name)
        if m and m.group(1) < cutoff:
            try:
                os.unlink(os.path.join(d, name))
                removed.append(name)
            except OSError:
                pass
    return removed


class Fold:
    """Per session: the last event and the open ask/perm (closed by askdone/work/stop/start/end). JSON-able."""

    def __init__(self, data=None):
        self.s = data if isinstance(data, dict) else {}

    def apply(self, e, ignore=None):
        if ignore and e.name == ignore:
            return False
        st = self.s.setdefault(e.name, {})
        last = st.get("last")
        # lines of concurrent writers can land a few ms out of order; an older one never overrides a newer one
        if last and e.ms < last["ms"]:
            return False
        st["last"] = {"ev": e.ev, "ms": e.ms, "pid": e.pid, "extra": e.extra[:600]}
        if e.ev in ("ask", "perm"):
            st["open"] = {"ev": e.ev, "ms": e.ms, "extra": e.extra[:600]}
        else:
            st["open"] = None
        if e.ev == "stop":
            st["stop"] = {"ms": e.ms, "bg": e.extra == "bg"}
        return True

    def prune(self, now_ms, keep_ms=7 * 86400 * 1000):
        for k in [k for k, v in self.s.items() if (v.get("last") or {}).get("ms", 0) < now_ms - keep_ms]:
            del self.s[k]


def fold_events_file(env, ignore=None):
    """One-shot fold of the events tail (CLI without a running daemon)."""
    fold = Fold()
    for e in EventsReader().read(env.events_path):
        fold.apply(e, ignore)
    return fold


# --------------------------------------------------------------------------------------------------------------------
# Transcript tail

def transcript_path(env, cfg, cwd, sid):
    if not sid or not re.fullmatch(r"[0-9a-fA-F-]{8,64}", sid):
        return None
    bases = [os.path.join(env.home, ".claude", "projects")]
    if cfg:
        bases.append(os.path.join(cfg, "projects"))
    if cwd:
        slug = re.sub(r"[^A-Za-z0-9]", "-", cwd)
        for b in bases:
            p = os.path.join(b, slug, sid + ".jsonl")
            if os.path.isfile(p):
                return p
    for b in bases:
        hits = glob.glob(os.path.join(glob.escape(b), "*", sid + ".jsonl"))
        if hits:
            return hits[0]
    return None


# `/clear` leaves this as the first entry of the new conversation (2.1.355); nobody asked anything with it (F5g V3)
_CLEAR = "<command-name>/clear</command-name>"


def _is_prompt(d):
    """A user entry the human (or a paste) typed, not a tool result, a meta line or the record of a `/clear`."""
    if d.get("isMeta") or d.get("isSidechain"):
        return False
    c = (d.get("message") or {}).get("content")
    if isinstance(c, str):
        return bool(c.strip()) and not c.lstrip().startswith(_CLEAR)
    if isinstance(c, list):
        kinds = {b.get("type") for b in c if isinstance(b, dict)}
        return "text" in kinds and "tool_result" not in kinds
    return False


def _assistant_text(d):
    if d.get("isSidechain"):
        return ""
    c = (d.get("message") or {}).get("content")
    if isinstance(c, str):
        return c
    if isinstance(c, list):
        return "\n".join(b.get("text", "") for b in c if isinstance(b, dict) and b.get("type") == "text"
                         and isinstance(b.get("text"), str)).strip()
    return ""


def _ts_ms(s):
    if not isinstance(s, str):
        return None
    try:
        return int(datetime.datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp() * 1000)
    except ValueError:
        return None


# Claude 2.1.32x continues by itself after a limit: `system` / `informational` "Usage limit reached · continuing
# automatically at 10:30pm · esc to cancel" next to the limit hit, then "Usage limit reset · Continuing automatically"
# and a user "Your claude.ai usage limit has reset. Continue the task…" (live 2026-11-10, davka-E and B1)
# F5f C7: Claude 2.1.337 writes "Usage limit reached · set to continue automatically at 4pm" (crd-b1b, 2026-12-07);
# the old pattern knew only "continuing", so every auto-continue of that version went unseen
AUTO_CONTINUE_RE = re.compile(r"continu(?:ing|e) automatically at\s+(\d{1,2})(?::(\d{2}))?\s*([ap]m)", re.IGNORECASE)


def auto_continue_hm(text):
    """'22:30' from "… continuing automatically at 10:30pm …", else None (the box's local time, as Claude prints it)."""
    m = AUTO_CONTINUE_RE.search(text or "")
    if not m:
        return None
    h = int(m.group(1)) % 12 + (12 if m.group(3).lower() == "pm" else 0)
    return f"{h}:{int(m.group(2) or 0):02d}"


AUTO_RESET_RE = re.compile(r"usage limit reset\s*·\s*continuing automatically", re.IGNORECASE)
# the promised time + this, and still no sign that it went on: the auto-continue did not happen (esc, a crash, an
# unknown format), so `cr-mail resume` is allowed again
AUTO_CONTINUE_GRACE_MS = 5 * 60 * 1000
# rev-dbg LOW: a promise whose time we could not compute stands at most this long after the limit hit
AUTO_CONTINUE_UNKNOWN_MS = 6 * 3600 * 1000
# a line of Jarvis's mail delivered into the session (the auto "pokračuj" among them): a limit right after it is a NEW
# episode, the relapse that must be told (rev-dbg2 MED); other prompts (teammates) never start one
JARVIS_MAIL_RE = re.compile(r"\[jarvis m-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2}\]")


def _prompt_plain(d):
    c = (d.get("message") or {}).get("content")
    if isinstance(c, str):
        return c
    if isinstance(c, list):
        return "".join(b.get("text", "") for b in c if isinstance(b, dict) and b.get("type") == "text")
    return ""


# F5g V1: prompts no human wrote (measured on this box's transcripts, 2.1.355): background tasks, teammates, Jarvis's
# mail, a local command and its output, an interrupt, a compaction's summary, the auto-continue after a limit
_MACHINE = re.compile(r"\s*(?:<(?:task-notification|teammate|local-command|command-name|artifact-content|cross-session"
                      r"|system-)|\[jarvis |\[Request interrupted|This session is being continued from"
                      r"|Your claude\.ai usage limit has reset)")


def _is_human(d):
    """Is this prompt (_is_prompt) a message of Lukáš's, one that can answer a question?"""
    o = d.get("origin")
    if d.get("isCompactSummary") or (isinstance(o, dict) and o.get("kind") not in (None, "human")):
        return False
    return not _MACHINE.match(_prompt_plain(d))


def auto_continue_ms(hm, notice_ms):
    """ms of the first `hm` (box local time, as Claude prints it) after the notice, or None."""
    if not hm or not notice_ms:
        return None
    try:
        h, m = (int(x) for x in hm.split(":"))
        base = datetime.datetime.fromtimestamp(notice_ms / 1000)
        t = base.replace(hour=h, minute=m, second=0, microsecond=0)
    except ValueError:
        return None
    if t.timestamp() * 1000 < notice_ms - 60000:
        t += datetime.timedelta(days=1)
    return int(t.timestamp() * 1000)


def auto_continue_hm_cz(lim):
    """When the session goes on by itself, by Lukáš's clock (Claude prints the box's)."""
    ms = _int(lim.get("autoContinueMs"))
    return hm(ms) if ms else lim.get("autoContinue")


def auto_continue_live(lim, now_ms):
    """Does the limit episode's auto-continue still stand? Until the promised time + 5 min; after that the session is
    still on THIS limit (an auto-continue that happened ends the episode in transcript_info), so it did not happen:
    esc, a crash, an unknown format. A time we cannot compute stands at most 6 h after the limit hit (rev-dbg)."""
    if not isinstance(lim, dict) or not lim.get("autoContinue"):
        return False
    at = _int(lim.get("autoContinueMs"))
    if not at:
        return now_ms <= _int(lim.get("ms")) + AUTO_CONTINUE_UNKNOWN_MS
    return now_ms <= at + AUTO_CONTINUE_GRACE_MS


SUBAGENT_FILES_MAX = 4000


def transcript_activity_ms(path):
    """The newest write (mtime, ms) of a session's transcript OR of any transcript of its subagents and workflow
    agents (`<transcript without .jsonl>/subagents/**/*.jsonl`, live 2026-11-12): a session that waits for its agents
    writes nothing itself for an hour while they work. 0 when nothing can be read."""
    if not isinstance(path, str) or not path.endswith(".jsonl"):
        return 0
    best = 0
    try:
        best = int(os.stat(path).st_mtime * 1000)
    except OSError:
        pass
    seen = 0
    for root, _dirs, files in os.walk(os.path.join(path[:-6], "subagents")):
        for f in files:
            if not f.endswith(".jsonl"):
                continue
            seen += 1
            if seen > SUBAGENT_FILES_MAX:
                return best
            try:
                best = max(best, int(os.stat(os.path.join(root, f)).st_mtime * 1000))
            except OSError:
                pass
    return best


# r1125 P4: "X se v odpovědi ptá" carries the question as data: the last paragraph with a "?" of the last text
QUESTION_MAX = 300
_PARAGRAPH = re.compile(r"\n[ \t]*\n")
# F5g H4: a "?" inside code or inside an address ("Detaily: https://…/run?id=5") asks nothing
# R7: only a closed block (its end carries no language) is code: a stray ``` must not swallow the question behind it
_CODE = re.compile(r"```(?:(?!```).)*```(?!\w)|(?<!`)`[^`\n]+`(?!`)", re.S)
_URL = re.compile(r"(?:https?://|www\.)[^\s<>]+")
_URL_END = "?!.,;:)]}*_\"'"  # punctuation of the sentence round the address, not a part of it


def _real_questions(text):
    """`text` with the "?" of code and addresses blanked: the same length, the same paragraphs."""
    def url(m):
        core = m.group(0).rstrip(_URL_END)
        return core.replace("?", "\0") + m.group(0)[len(core):]
    return _URL.sub(url, _CODE.sub(lambda m: m.group(0).replace("?", "\0"), text))


def question_of(text):
    """(the last paragraph of `text` that holds a real "?", stripped; the place of its last real "?") or (None, -1). Raw:
    question_line escapes it. The place is found in the whole text: a paragraph alone may start inside a code block."""
    if not isinstance(text, str):
        return None, -1
    for par, real in zip(reversed(_PARAGRAPH.split(text)), reversed(_PARAGRAPH.split(_real_questions(text)))):
        if "?" in real:
            return par.strip(), real.rfind("?") - (len(par) - len(par.lstrip()))
    return None, -1


def question_line(raw, end):
    """(escaped question of at most QUESTION_MAX characters or None, was it cut). A long one keeps its END, up to
    `end`, the last real "?" (question_of): that is where the thing asked stands (F5g H4: "… smazat i produkční zálohy?" was cut away). An
    instruction anywhere in the whole paragraph still hides all of it."""
    line = safe_text(raw, sys.maxsize)
    if len(line) <= QUESTION_MAX:
        return line or None, False
    line = safe_text(raw[:end + 1], sys.maxsize)
    if len(line) > QUESTION_MAX:
        # 3 = our "…", which a reader that escapes again (NFKC) turns into "...": its limit must not eat the "?"
        tail = line[-(QUESTION_MAX - 3):]
        line = "…" + (tail.partition(" ")[2] or tail)  # from a whole word on
    return line, True


ANSWER_QUESTION_MAX = 1000  # a longer question is never answered through Jarvis
CLOSING_MAX = 2000


def closing_of(text, n=CLOSING_MAX):
    """The end of an answer as one escaped line of at most `n` characters, from a whole word on. The filter reads all
    of `text` before the cut: an instruction anywhere in it hides everything."""
    line = safe_text(text, sys.maxsize)
    if len(line) > n:
        tail = line[-(n - 1):]
        line = "…" + (tail.partition(" ")[2] or tail)
    return line


def answer_code(raw, h, closing):
    """The code of a question that stands whole in `closing` (closing_of), else None."""
    q = safe_text(raw, sys.maxsize)
    ok = h and q and q != HIDDEN and len(q) <= ANSWER_QUESTION_MAX and q in closing
    return "q-" + h if ok else None


def question_id(s):
    """The hash Lukáš's answer names the question by (`cr-mail answer --q`, F5g V2), or None when its whole text cannot
    be read: a cut or hidden question is never answered through Jarvis."""
    s = s if isinstance(s, dict) else {}
    ok = s.get("question") and s["question"] != HIDDEN and not s.get("questionCut")
    return "q-" + s["questionHash"] if ok and s.get("questionHash") else None


# F6b: what Lukáš has to decide is read from the last answer more broadly than `question` (which must end it): a question
# anywhere in it, or a sentence that says the session waits for his word. Both are only a guess ("asi"): they are listed
# for him, they never wake anybody. All three patterns read jarvismail.yes_fold (no diacritics, lower case).
_ASK_FORM = re.compile(
    r"\b(?:mam|mame|muzu|muzeme|smim|smime|mohu|chces|chcete|mas|mate|vadi|souhlasi[st]\w*|schval\w+|potvrdi[st]\w*|vyhovuje"
    r"|should (?:i|we)|shall (?:i|we)|may i|can i|do you|would you|are you ok)\b")
# "Proč to přestalo hrát?" is a heading of the session's own explanation, not a question to anybody
_RHETORICAL = re.compile(r"\W*(?:a |ale |tak )?(?:proc|jak (?:to|se to)|co (?:se|to|je|z toho)|why|how|what (?:is|was|happened|changed))\b")
_YOU = r"(?:tebe|tebou|tobe|vas|vami|tv(?:oj|e|uj|ym|ou)\w*|vas(?:e|i|im)\w*|lukas\w*)"
_YOUR_WORD = r"(?:ano|slovo|souhlas\w*|potvrzeni|schvaleni|rozhodnuti|odpoved\w*|pokyn\w*)"
_WAITS = re.compile(
    rf"\b(?:cekam|cekame|ceka|cekaji|pockam|pockame|stoji)\b[^.!?\n]{{0,40}}\bna (?:{_YOU}|{_YOUR_WORD})\b"
    rf"|\b(?:od|na) {_YOU} (?:cekam|cekame|ceka|potrebuj\w*)\b"
    rf"|\bpotrebuj(?:u|i|eme)\b[^.!?\n]{{0,40}}\b(?:od {_YOU}|{_YOU} {_YOUR_WORD})\b"
    rf"|\bna (?:tvoje|tve|vase) {_YOUR_WORD}\b"
    r"|\bco je na (?:tobe|vas)\b|\b(?:otazk|rozhodnuti)\w* (?:na|pro) (?:tebe|vas)\b"
    r"|\bceka(?:ji)? (?:(?:jeste|porad|dal|jedna|na odpoved) )*otazk\w*"
    r"|\b(?:az|jakmile|kdyz|pokud) (?:to |mi )*(?:reknes|reknete|potvrdis|potvrdite|schvalis|schvalite|odsouhlasis|odsouhlasite"
    r"|souhlasis|souhlasite)\b"
    r"|\b(?:napis|napiste|rekni|reknete|odpovez|odpovezte)\b[^.!?\n]{0,20}[„“‚‘\"'«»]"
    r"|\b(?:rekni|reknete|potvrd|potvrdte|schval|schvalte)(?: to| mi)*(?:,| a) (?:hned |pak )?\w+"
    r"|\bwaiting (?:for|on) (?:you|your)\b|\bonce you (?:confirm|approve|say)\b|\blet me know (?:if|when|whether|which)\b")
_SENTENCE_END = re.compile(r"(?<=[.!?\n])")
# a question that asks only for a push is settled once its commits are on origin; one word of anything more is not
_PUSH = re.compile(r"\bpush\w*|\b\w{0,3}(?:sl|sil)\w* [^.!?\n]{0,30}\b(?:github|origin)\w*")
_MORE = re.compile(r"nasad|nasaz|deploy|smaz|maz[ae]|merg|slouc|slouz|vyd[ae]|releas|instal|restart|\bs?pust|\bspoust|force|prod|zalo[zs]"
                   r"|vypn|zapn|zaplat")
_COMMIT = re.compile(r"(?<![\w-])[0-9a-f]{7,40}(?![\w-])")
ASK_COMMITS_MAX = 8


def _fold(s):
    s = unicodedata.normalize("NFKD", s)
    return "".join(c for c in s if not unicodedata.combining(c)).lower()


def _asked(sentence):
    """Does a sentence with a "?" somewhere in an answer ask Lukáš something?"""
    f = _fold(sentence)
    heading = sentence.lstrip().startswith(("#", "**"))
    return bool(_ASK_FORM.search(f)) or not (heading or _RHETORICAL.match(f))


def ask_of(text):
    """What a session's last answer leaves to Lukáš: {text, end, sure, commits} (text raw, `end` as in question_of), or
    None. `sure` = the answer ends with a question. `commits` = the commits a question about nothing but a push is about
    ([] when anything else is asked, too)."""
    if not isinstance(text, str) or not text.strip():
        return None
    pars, reals = _PARAGRAPH.split(text), _PARAGRAPH.split(_real_questions(text))
    found, asks = None, []
    for i, (par, real) in enumerate(zip(pars, reals)):
        qs = [q for q in _SENTENCE_END.split(real) if q.endswith("?") and _asked(q)] if "?" in real else []
        lines = [ln for ln in par.split("\n") if _WAITS.search(_fold(ln))]
        if not qs and not lines:
            continue
        asks += qs or [x for x in re.split(r"(?<=[.!?])\s+", "\n".join(lines)) if _WAITS.search(_fold(x))]
        alone = "\n" not in par.strip() and (par.lstrip().startswith("#") or par.strip().endswith((":", "**")))
        if qs:
            found = (par, real.rfind("?"))
        elif alone and i + 1 < len(pars):
            joined = par.rstrip() + "\n" + pars[i + 1]  # a heading alone says nothing: what stands below it goes along
            found = (joined, len(joined.rstrip()) - 1)
        else:
            found = (par, par.rfind(lines[-1]) + len(lines[-1]) - 1)
    raw, end = question_of(text)
    sure = raw is not None and text.rstrip().rstrip("*_`)\"' ").rstrip().endswith("?")
    if sure:
        asks = asks or [raw]
    elif found:
        par, end = found
        raw, end = par.strip(), end - (len(par) - len(par.lstrip()))
    else:
        return None
    commits = []
    if all(_PUSH.search(_fold(a)) and not _MORE.search(_fold(a)) for a in asks):
        commits = sorted(set(_COMMIT.findall(raw) or _COMMIT.findall(text)))
        commits = commits if len(commits) <= ASK_COMMITS_MAX else []
    return {"text": raw, "end": end, "sure": sure, "commits": commits}


# The pasted line of Lukáš's own answer that Jarvis delivered (jarvismail.line_of): the one line of Jarvis's that answers
# a question; his other mail, a push among it, answers nothing.
ANSWER_SUBJECT = "Lukášova odpověď přes Jarvise"
_ANSWER_LINE = re.compile(r"\s*" + JARVIS_MAIL_RE.pattern + " " + ANSWER_SUBJECT)
_MAIL_LINE = re.compile(r"\s*\[jarvis (m-\d{8}T\d{6}-(?:[0-9a-f]{4}){1,2})\] ")


def is_lukas_word(d):
    """Does this prompt (_is_prompt) bring a word of Lukáš's? Only that ends a question or a wait for him: a finished task,
    a peer's message or a push starts a turn, and the question before it still stands (F6b U1)."""
    return _is_human(d) or bool(_ANSWER_LINE.match(_prompt_plain(d)))


def mail_id(d):
    """The id of the mail when this prompt is a line Jarvis delivered, else None. Whose word it is, its record says (`auto`)."""
    m = _MAIL_LINE.match(_prompt_plain(d))
    return m.group(1) if m else None


ESC = "[Request interrupted"
_REJECTED = "The user doesn't want to proceed with this tool use"


def lukas_word(d):
    """The text of what Lukáš did in the session with this entry (through `unqueued`), or None when it is not his (F6b E1): a
    prompt he typed, the line of his answer Jarvis delivered, an Esc, his answer to AskUserQuestion, a tool he rejected ("" when
    he wrote nothing to it). Any other mail of his is known by its record only (jarvisgoal.mail_words)."""
    if d.get("type") != "user" or d.get("isSidechain"):
        return None
    if _is_prompt(d):
        said = _prompt_plain(d)
        return said if is_lukas_word(d) or said.lstrip().startswith(ESC) else None
    r = d.get("toolUseResult")
    if isinstance(r, dict) and isinstance(r.get("answers"), dict) and r["answers"]:
        return "\n".join(str(v) for v in r["answers"].values())
    c = (d.get("message") or {}).get("content")
    for b in c if isinstance(c, list) else ():
        if isinstance(b, dict) and b.get("type") == "tool_result" and b.get("is_error"):
            t = b.get("content")
            t = _prompt_plain({"message": {"content": t}}) if isinstance(t, list) else t
            if isinstance(t, str) and t.startswith(_REJECTED):
                return t.partition("the user said:")[2].strip()
    return None


def unqueued(d):
    """What Lukáš types while the session works never becomes a `user` entry: Claude Code writes it as an `attachment`
    (`queued_command`, commandMode `prompt`, origin `human`) when it hands it to the running turn (2.1.220 to 2.1.358,
    718 of them in 400 live transcripts, none written a second time as `user`). Such an entry is returned as the prompt it is,
    any other one unchanged: a machine's queued line (a finished task, a peer, a push) starts no turn and answers nothing."""
    a = d.get("attachment")
    if d.get("type") != "attachment" or not isinstance(a, dict) or a.get("type") != "queued_command" \
            or a.get("commandMode") != "prompt" or a.get("isMeta") or not isinstance(a.get("origin"), dict) \
            or a["origin"].get("kind") != "human":
        return d
    p = dict(d, type="user", origin=a["origin"], message={"role": "user", "content": a.get("prompt")})
    return p if _is_prompt(p) and is_lukas_word(p) else d


def handed_ms(d, before):
    """When the entry (from `unqueued`) reached the session. A line typed while it worked carries the time of the typing, and
    the session gets it only after what stands before it in the file (8 s later in the middle, 17 min at most in 700 live
    transcripts): then it is `before`, the newest time of the earlier rows."""
    ms = _ts_ms(d.get("timestamp"))
    return max(ms, before) if ms is not None and d.get("attachment") else ms


def _starts_no_turn(d):
    """A prompt entry after which Claude does not work: the summary of a compaction (it compacts idle sessions by itself),
    a local command (`/model`). The question before it still stands."""
    return bool(d.get("isCompactSummary")) or _prompt_plain(d).lstrip().startswith(("<command-name>", "<local-command"))


# The version of transcript_info's output, stored with every session (`trV`): jarvis-d seeds its transcript cache from
# status.json only when it matches, so after an update every tail is read once again. Raise it with EVERY change of what
# transcript_info returns or of how build_sessions stores it.
TR_V = 10


def transcript_info(path, max_bytes=TRANSCRIPT_TAIL_BYTES, keep_texts=0):
    """{title, lastPrompt, lastAssistantMs, endsWithQuestion, question, questionHash, texts?, turn?} from the
    transcript's tail. Raw values: the caller escapes them before they go anywhere. `turn` = every text since the last
    prompt: Claude Code writes each block of an answer as its own record, with the tools in between. `questionHash`
    names the question by all of it (U3, W1: "Smažu /tmp/x." and "Smažu zálohy." before one "Mám pokračovat?" are two
    questions); None when the turn began out of reach, such a question has no code."""
    info = {"title": None, "lastPrompt": None, "lastPromptMs": None, "lastHumanMs": None, "lastWordMs": None, "lastAssistantMs": None,
            "endsWithQuestion": False, "question": None, "questionEnd": -1, "questionHash": None,
            "limitHit": None, "ask": None}
    said, said_ms = None, None  # the last answer nobody replied to yet (ask_of)
    before = []  # the ends of the turns before it, since Lukáš's last word: a machine's prompt answers no question
    texts = collections.deque(maxlen=keep_texts or 1)
    custom = None
    turn, whole = [], False
    auto_cont = None
    mail_after_hit = False
    newest = 0
    for line in read_tail(path, max_bytes):
        if not line.startswith("{"):
            continue
        try:
            d = json.loads(line)
        except ValueError:
            continue
        if not isinstance(d, dict):
            continue
        d = unqueued(d)
        if lukas_word(d) is not None:
            info["lastWordMs"] = handed_ms(d, newest)  # wider than lastHumanMs: a dialog's answer and an Esc, too
        newest = max(newest, _ts_ms(d.get("timestamp")) or 0)
        t = d.get("type")
        if t == "ai-title" and isinstance(d.get("aiTitle"), str):
            info["title"] = d["aiTitle"]
        elif t == "custom-title" and isinstance(d.get("customTitle"), str):
            custom = d["customTitle"]
        elif t == "last-prompt" and isinstance(d.get("lastPrompt"), str):
            info["lastPrompt"] = d["lastPrompt"]
        elif t == "user" and _is_prompt(d):
            info["lastPromptMs"] = _ts_ms(d.get("timestamp"))
            if _is_human(d):
                info["lastHumanMs"] = info["lastPromptMs"]
            turn, whole = [], True
            if not _starts_no_turn(d):
                if is_lukas_word(d) or _prompt_plain(d).lstrip().startswith(ESC):
                    before = []
                elif said:
                    before.append((said, said_ms))
                said = None
            if info["limitHit"] and JARVIS_MAIL_RE.search(_prompt_plain(d)):
                mail_after_hit = True
            if auto_cont and auto_cont.get("autoContinueMs") and \
                    (info["lastPromptMs"] or 0) >= auto_cont["autoContinueMs"]:
                # "Your claude.ai usage limit has reset. Continue the task…": the auto-continue happened, the session
                # works again; that limit and its promise are over (rev-dbg MED: neither may cover the next limit)
                info["limitHit"], auto_cont = None, None
        elif t == "assistant" and d.get("isApiErrorMessage") and d.get("error") == "rate_limit":
            # "You've hit your weekly limit · resets 4pm (UTC)": the session holds Lukáš's input until the reset
            # (2026-11-09: nobody knew, neither Lukáš nor Jarvis). One episode = from the FIRST hit until a real
            # answer (rev-dbg): messages delivered meanwhile hit it again and must not start a new one.
            hit_ms, hit_text = _ts_ms(d.get("timestamp")), _assistant_text(d) or ""
            if mail_after_hit:
                info["limitHit"], auto_cont, mail_after_hit = None, None, False  # the relapse after our mail
            if not info["limitHit"]:
                info["limitHit"] = {"ms": hit_ms, "text": hit_text}
                if auto_cont:
                    info["limitHit"].update(auto_cont)
            # the episode keeps its first hit; the text (and with it the reset) and lastHitMs follow the last one
            info["limitHit"].update(text=hit_text, lastHitMs=hit_ms)
        elif t == "system" and isinstance(d.get("content"), str) and auto_continue_hm(d["content"]):
            hm = auto_continue_hm(d["content"])
            auto_cont = {"autoContinue": hm, "autoContinueMs": auto_continue_ms(hm, _ts_ms(d.get("timestamp")))}
            if info["limitHit"]:
                info["limitHit"].update(auto_cont)
        elif t == "system" and isinstance(d.get("content"), str) and AUTO_RESET_RE.search(d["content"]):
            info["limitHit"], auto_cont = None, None  # "Usage limit reset · Continuing automatically": it works
            mail_after_hit = False
        elif t == "assistant":
            txt = _assistant_text(d)
            if txt:
                info["limitHit"] = None  # a real answer after it: the session works again
                auto_cont = None
                mail_after_hit = False
                turn.append(txt)
                info["lastAssistantMs"] = _ts_ms(d.get("timestamp"))
                said, said_ms = txt, info["lastAssistantMs"]
                if keep_texts:
                    texts.append({"ms": info["lastAssistantMs"], "text": txt})
    if custom:
        info["title"] = custom
    info["ask"] = ask_of(said)
    if info["ask"]:
        info["ask"]["ms"] = said_ms
    else:
        # one from before a machine's turn is only a guess: a peer or the session itself may have settled it
        old = next(((a, ms) for a, ms in ((ask_of(t), ms) for t, ms in reversed(before)) if a), None)
        if old:
            info["ask"] = dict(old[0], ms=old[1], sure=False)
    if turn:
        tail = turn[-1].rstrip().rstrip("*_`)\"' ").rstrip()
        info["endsWithQuestion"] = tail.endswith("?")
        info["question"], info["questionEnd"] = question_of(turn[-1])
        if info["question"] and not whole:
            size = _size(path)
            if size > max_bytes and max_bytes < TURN_TAIL_BYTES:
                return transcript_info(path, TURN_TAIL_BYTES, keep_texts)
            whole = size <= max_bytes  # a transcript without a prompt
        if info["question"] and whole:
            info["questionHash"] = hashlib.sha256("\n".join(turn).encode("utf-8", "surrogatepass")).hexdigest()[:16]
    if keep_texts:
        info["texts"], info["turn"] = list(texts), "\n".join(turn)
    return info


# --------------------------------------------------------------------------------------------------------------------
# Manifest, usage, closed

def read_manifest(env):
    d = read_json(os.path.join(env.cr, "sessions.json"), [])
    out = {}
    if isinstance(d, list):
        for x in d:
            if isinstance(x, dict) and isinstance(x.get("tmuxSessionName"), str):
                # only string fields survive: one odd entry must not break every tick (the daemon would go blind)
                out[x["tmuxSessionName"]] = {k: v for k, v in x.items() if isinstance(v, str)}
    return out


def read_usage(env, now_ms):
    """{account: {fiveHour, fiveHourResets, sevenDay, sevenDayResets, ageS}} from the app's cache. Read only; the
    credentials are never touched (the cache exists precisely so nothing else needs them)."""
    out = {}
    # F5d: the default login's cache is `usage/.claude.json`, a dotfile `*.json` never matched: Jarvis did not see the
    # default account at all
    files = sorted(glob.glob(os.path.join(env.cr, "usage", "*.json")))
    dot = os.path.join(env.cr, "usage", ".claude.json")
    if os.path.isfile(dot):
        files.append(dot)
    for f in files:
        try:
            with open(f, "rb") as fh:
                raw = fh.read(1024 * 1024).decode("utf-8", "replace")
        except OSError:
            continue
        first, _, rest = raw.partition("\n")
        fetched = _int(first.strip())
        body = rest.rsplit("\nHTTP:", 1)[0]
        try:
            d = json.loads(body)
        except ValueError:
            continue
        if not isinstance(d, dict):
            continue
        acct = os.path.basename(f)[:-5]
        acct = None if acct in (".claude", "default") else acct
        fh_, sd = d.get("five_hour"), d.get("seven_day")
        fh_, sd = (fh_ if isinstance(fh_, dict) else {}), (sd if isinstance(sd, dict) else {})
        scoped, scoped_reset = _scoped(d)
        out[acct or "default"] = {
            "account": acct, "email": account_email(env, acct),
            "fiveHour": _num(fh_.get("utilization")), "fiveHourResets": _str(fh_.get("resets_at")),
            "sevenDay": _num(sd.get("utilization")), "sevenDayResets": _str(sd.get("resets_at")),
            "scoped": scoped, "scopedResets": scoped_reset, "scopedModels": _scoped_models(d),
            "ageS": (now_ms // 1000 - fetched) if fetched else None,
        }
    return out


_EMAIL_CACHE = {}


def slot_dir(env, slot):
    """The config dir of a slot: `default` (or None) = ~/.claude, else ~/.claude-remote/accounts/<slug>."""
    if not slot or slot == "default":
        return os.path.join(env.home, ".claude")
    return os.path.join(env.cr, "accounts", slot)


def account_email(env, slot):
    """F5d: the e-mail of a slot from `<cfg>/.claude.json` → oauthAccount.emailAddress (the default login keeps it in
    ~/.claude.json). Metadata only: the credentials file is never opened. Cached by mtime (the file can be large)."""
    cands = [os.path.join(slot_dir(env, slot), ".claude.json")]
    if not slot or slot == "default":
        cands.append(os.path.join(env.home, ".claude.json"))
    for p in cands:
        try:
            mt = os.stat(p).st_mtime_ns
        except OSError:
            continue
        hit = _EMAIL_CACHE.get(p)
        if hit and hit[0] == mt:
            return hit[1]
        d = read_json(p, {}, max_bytes=32 * 1024 * 1024)
        acct = d.get("oauthAccount") if isinstance(d, dict) else None
        email = acct.get("emailAddress") if isinstance(acct, dict) else None
        email = email if isinstance(email, str) and "@" in email and len(email) <= 200 else None
        _EMAIL_CACHE[p] = (mt, email)
        if email:
            return email
    return None


def _scoped(d):
    """rev-f5c N1: the highest MODEL-scoped weekly window (seven_day_opus / seven_day_sonnet, and the `limits` list's
    weekly_scoped rows), with its reset: a session on Opus can stand on its model's week while the account's own
    5 h and 7 d windows are far from 100 %. (None, None) when the account has none."""
    best, reset = None, None
    for k in ("seven_day_opus", "seven_day_sonnet"):
        w = d.get(k)
        v = _num(w.get("utilization")) if isinstance(w, dict) else None
        if v is not None and (best is None or v > best):
            best, reset = v, _str(w.get("resets_at"))
    for w in d.get("limits") if isinstance(d.get("limits"), list) else ():
        if isinstance(w, dict) and w.get("kind") == "weekly_scoped":
            v = _num(w.get("percent"))
            if v is not None and (best is None or v > best):
                best, reset = v, _str(w.get("resets_at"))
    return best, reset


def _scoped_models(d):
    """F5f C4: the model-scoped weekly windows by model, {"opus": 39, "fable": 38, …} (lower-case model names), so a
    switch counts the week of the session's OWN model, not the highest of any."""
    out = {}

    def put(k, v):
        if isinstance(k, str) and k.strip() and v is not None:
            k = k.strip().lower()
            out[k] = max(out.get(k, v), v)
    for k in ("seven_day_opus", "seven_day_sonnet"):
        w = d.get(k)
        put(k[len("seven_day_"):], _num(w.get("utilization")) if isinstance(w, dict) else None)
    for w in d.get("limits") if isinstance(d.get("limits"), list) else ():
        if isinstance(w, dict) and w.get("kind") == "weekly_scoped":
            m = ((w.get("scope") or {}).get("model") or {}) if isinstance(w.get("scope"), dict) else {}
            put(m.get("display_name") if isinstance(m, dict) else None, _num(w.get("percent")))
    return out


def _num(v):
    return v if isinstance(v, (int, float)) and not isinstance(v, bool) else None


def _str(v):
    return v if isinstance(v, str) else None


def read_closed(env, limit=20):
    out = []
    for line in read_tail(os.path.join(env.cr, "closed.jsonl"), 256 * 1024)[-limit:]:
        try:
            d = json.loads(line)
        except ValueError:
            continue
        if isinstance(d, dict) and isinstance(d.get("tmuxName"), str):
            out.append({"name": d["tmuxName"], "at": _str(d.get("at")), "atMs": _ts_ms(d.get("at")),
                        "by": _str(d.get("by")), "account": _str(d.get("account")), "title": _str(d.get("title")),
                        "durable": d.get("durable") is True})
    return out


def read_self(env):
    try:
        with open(env.path("self"), encoding="utf-8") as f:
            return f.read(512).strip() or None
    except OSError:
        return None


def resolve_self(env, regs, panes=None, ancestor=True):
    """Jarvis's own tmux name (I8), in this order:
    1. `<state>/self` (written by Jarvis's SessionStart hook);
    2. the session whose live claude is an ancestor of this process (a hook or a Bash call inside Jarvis);
    3. the one session whose alias is `jarvis` (cron's jarvis-d has no claude above it).
    None when nothing matches; then nothing is filtered, which is what F1 did before.
    `ancestor=False` for jarvis-d and plain views: started by hand from a work session, the daemon would otherwise
    take THAT session for Jarvis and drop its events from the persistent fold.
    """
    name = read_self(env)
    if name:
        return name
    by_pid = {r.pid: r for r in regs if r.alive and r.tmux}
    q = env.my_pid if ancestor else None
    for _ in range(64):
        if q is None or q <= 1:
            break
        r = by_pid.get(q)
        if r:
            return _session_of(r, panes) or r.tmux
        q = env.ppid(q)
    names = {r.tmux for r in regs if r.alive and r.tmux} | {p[2] for p in (panes or ())}
    hits = sorted(n for n in names if n.startswith(SERVER_PREFIX) and parse_name(n)[1] == SELF_ALIAS)
    return hits[0] if len(hits) == 1 else None


def _session_of(r, panes):
    for pane_id, _pp, sess, _dead in panes or ():
        if pane_id == r.pane:
            return sess
    return None


# --------------------------------------------------------------------------------------------------------------------
# The snapshot

ALIVE_STATES = ("idle", "busy", "shell", "bg")


def alive(s):
    """F5g: a session dict whose claude provably runs and stands on no dialog: only its live registry record, keyed
    through its pane, says so. A SessionStart event proves nothing (2026-12-09: it came, and Jarvis stood on the
    account dialog for 13 days), nor does an `idle` inferred without a record."""
    return bool(s.get("pid") and s.get("verified") and not s.get("noRegistry") and not s.get("waitingFor")
                and s.get("state") in ALIVE_STATES)


def build_sessions(env, regs, panes, manifest, fold, self_name=None, tr_cache=None, now_ms=None):
    """name -> session dict. Pure function of its inputs (+ the transcript tail, cached by size/mtime in tr_cache).

    state: busy|idle|waiting|shell (from the live registry record), dead (tmux session without a live claude),
    missing (in the manifest, no tmux session), unknown (no tmux answer and no live record, or an unknown registry
    status).
    """
    now_ms = env.now_ms() if now_ms is None else now_ms
    tr_cache = {} if tr_cache is None else tr_cache
    pane_info = {}
    main_pane = {}
    tmux_sessions = set()
    if panes is not None:
        for pid_, ppid_, sess, dead in panes:
            pane_info[pid_] = (ppid_, sess, dead)
            main_pane.setdefault(sess, pid_)
            tmux_sessions.add(sess)

    live = collections.defaultdict(list)
    stale = collections.Counter()
    on_pane = set()
    for r in regs:
        if r.alive:
            # Keyed by the session that owns the record's pane TODAY, when the claude really runs in that pane: the
            # name in the record is the one at launch, and a session renamed in the app since would otherwise show
            # its old name as alive and the new one as having no claude.
            info = pane_info.get(r.pane) if r.pane else None
            if info and not info[2] and is_descendant(env, r.pid, info[0]):
                live[info[1]].append(r)
                on_pane.add(id(r))
            elif r.tmux:
                live[r.tmux].append(r)
            else:
                # Claude 2.1.319 after a --resume restart can write the record without `tmux` (2026-11-09: 21 of 59
                # sessions, Jarvis included, showed as "?"): find its pane by ancestry instead.
                pane = _pane_of(env, r.pid, pane_info)
                if pane is not None:
                    r.pane = pane
                    live[pane_info[pane][1]].append(r)
                    on_pane.add(id(r))
        elif r.tmux:
            stale[r.tmux] += 1

    names = {n for n in tmux_sessions if n.startswith(SERVER_PREFIX)}
    names |= {n for n in live if n.startswith(SERVER_PREFIX)}
    if panes is not None:
        names |= {n for n in manifest if n.startswith(SERVER_PREFIX)}
    shorts = short_names(names)

    out = {}
    ptab = None
    for name in sorted(names):
        try:
            man = manifest.get(name) or {}
            cands = live.get(name, [])
            primary = None
            if cands:
                mp = main_pane.get(name)
                # a teammate (agent teams) runs its own claude in a split pane of the same session: the main pane wins,
                # and among equals the claude that started first (not the order of the registry files)
                by_start = sorted(cands, key=lambda r: (r.started_at or 0, r.pid))
                on_main = [r for r in by_start if mp and r.pane == mp and id(r) in on_pane]
                primary = (on_main or by_start)[0]
            folder, alias, yolo = parse_name(name)
            s = {
                "name": name, "short": shorts[name], "alias": alias, "folder": folder,
                "cwd": None, "account": None, "model": man.get("model"), "mode": man.get("mode"),
                "pid": None, "pane": None, "sessionId": None, "version": None, "transcript": None,
                "state": None, "waitingFor": None, "stateSince": None, "verified": False,
                "teammates": max(0, len(cands) - 1), "staleRecords": stale.get(name, 0),
                "self": name == self_name,
            }
            cfg = None
            if primary:
                r = primary
                cfg = r.cfg
                s.update(cwd=r.cwd, account=r.account or man.get("accountSlug"), cfgDir=r.cfg, pid=r.pid, pane=r.pane,
                         sessionId=r.session_id, version=r.version, state=r.status or "unknown",
                         waitingFor=safe_text(r.waiting_for, 80) or None, stateSince=r.status_at)
                # I1 without capture-pane: the record was keyed through its pane (live pane of THIS session, pid below
                # the pane's process); a record keyed by its stored name only is never verified
                s["verified"] = id(r) in on_pane
                if s["verified"] and s["state"] == "waiting" and s["waitingFor"] == "dialog open" \
                        and (seen := screen_state(env, r.pane, tr_cache, now_ms)) in OWNER_STATES:
                    s["waitingFor"] = OWNER_STATES[seen]  # F9 C: the registry does not say which dialog
            else:
                s["account"] = man.get("accountSlug")
                s["cwd"] = man.get("folder")
                s["sessionId"] = man.get("claudeSessionId")
                orphan = None
                if name in tmux_sessions:
                    if ptab is None:
                        ptab = _children(env.proc_table())
                    orphan = _claude_under(ptab, pane_info[main_pane[name]][0])
                if orphan:
                    # claude runs in the pane but has no live registry record (seen live: 3 sessions on 2.1.316): its
                    # state cannot be known, and calling it "dead" would be a lie
                    s["state"], s["pid"], s["noRegistry"] = "unknown", orphan, True
                elif name in tmux_sessions:
                    s["state"] = "dead"
                elif panes is not None:
                    s["state"] = "missing"
                else:
                    s["state"] = "unknown"
            fs = fold.s.get(name) or {}
            last = fs.get("last")
            s["lastEvent"] = {"ev": last["ev"], "ms": last["ms"]} if last else None
            if s["stateSince"] is None and last:
                s["stateSince"] = last["ms"]
            if s.get("noRegistry"):
                # no registry record (claude after a --resume restart can lack one): the last hook event is the only
                # signal, so take it, marked as inferred, instead of "?". An event older than the claude process is
                # from its previous life; no event since it started = it sits idle at its prompt (2026-11-09: 8
                # sessions restarted the day before had neither a record nor an event since).
                born = _proc_start_ms(env, s.get("pid"))
                ev = last if last and (born is None or last["ms"] >= born) else None
                if ev and ev["ev"] in EVENT_STATE:
                    s["state"], s["stateInferred"] = EVENT_STATE[ev["ev"]], True
                elif ev is None and s.get("pid"):
                    # F5d: no record and no event of this life: the SCREEN decides (read only). The trust dialog =
                    # waiting for Lukáš; a plain prompt = idle; anything else = unknown, never a blind "idle" (8
                    # sessions sat on the trust dialog for days while Jarvis called them idle)
                    seen = screen_state(env, main_pane.get(name), tr_cache, now_ms,
                                        young=born is not None and now_ms - born < SCREEN_YOUNG_MS)
                    s["screen"], s["screenPane"] = seen, main_pane.get(name)
                    if seen in ("trust", "owner", "owner2", "dialog"):
                        # F5m: a dialog of a newer Claude we do not know is said too, never silently "unknown"
                        s["state"], s["stateInferred"] = "waiting", True
                        s["waitingFor"] = {"trust": TRUST_CZ, **OWNER_STATES}.get(seen, DIALOG_CZ)
                        # rev-f5d LOW: a stateSince from an event of the PREVIOUS life would make a fresh dialog
                        # look hours old (stale, never told): this life starts at the process start
                        if born and born > (s.get("stateSince") or 0):
                            s["stateSince"] = born
                        s["stateSince"] = s.get("stateSince") or born
                    elif seen == "idle":
                        s["state"], s["stateInferred"] = "idle", True
            stop = fs.get("stop")
            if s["state"] == "idle" and last and last["ev"] == "stop" and stop and stop.get("bg"):
                # the turn ended with background tasks (agents, a watched build) still running: not idle, and it
                # will wake itself; calling it "nečinná" misled Lukáš (2026-11-08)
                s["state"] = "bg"
            # transcript tail, re-read only when the file changed
            tp = transcript_path(env, cfg, s["cwd"], s["sessionId"])
            s["transcript"] = tp
            ti = {}
            if tp:
                try:
                    stt = os.stat(tp)
                    key = f"{stt.st_size}:{stt.st_mtime_ns}"
                except OSError:
                    key = None
                c = tr_cache.get(tp)
                if c and c[0] == key:
                    ti = c[1]
                elif key:
                    ti = transcript_info(tp)
                    ti["_key"] = key
                    tr_cache[tp] = (key, ti)
            s["trKey"], s["trV"] = ti.get("_key"), TR_V
            # `_safe`: jarvis-d's seed from status.json, escaped once already. safe_text is not idempotent (`<b>` ->
            # `‹b›` -> `"b"`), and a text that changes by itself would be news in the delta (F5g).
            esc = (lambda t, _n: t or "") if ti.get("_safe") else safe_text
            s["lastPromptMs"] = ti.get("lastPromptMs")
            s["lastHumanMs"], s["lastWordMs"] = ti.get("lastHumanMs"), ti.get("lastWordMs")
            s["lastAssistantMs"] = ti.get("lastAssistantMs")
            s["endsWithQuestion"] = bool(ti.get("endsWithQuestion"))
            lh = ti.get("limitHit")
            s["limit"] = {"ms": lh.get("ms"), "text": esc(lh.get("text"), 80)} if isinstance(lh, dict) else None
            if s["limit"] and isinstance(lh.get("autoContinue"), str):
                s["limit"].update({k: lh.get(k) for k in ("autoContinue", "autoContinueMs") if lh.get(k) is not None})
            if s["limit"] and lh.get("lastHitMs"):
                s["limit"]["lastHitMs"] = lh["lastHitMs"]
            # Stored and shown only escaped: whatever reads status.json (a model included) gets data, not instructions.
            s["title"] = esc(ti.get("title"), 100) or None
            s["lastPrompt"] = esc(ti.get("lastPrompt"), 160) or None
            s["question"], s["questionCut"] = ((ti.get("question"), bool(ti.get("questionCut"))) if ti.get("_safe")
                                               else question_line(ti.get("question"), ti.get("questionEnd")))
            s["questionHash"] = ti.get("questionHash")
            s["ask"] = _stored_ask(ti)
            s["turnOver"] = _turn_over(s["state"], fs)
            att = _attention(s, fs, ti, now_ms)
            if att and att["kind"] == "question":
                att["text"] = s["question"] or ""  # escaped above, once
            elif att:
                att["text"] = safe_text(att.get("text"), QUESTION_MAX if att.get("kind") == "ask" else 160)
            s["attention"] = att
            out[name] = s
        except Exception as e:  # noqa: BLE001
            # one malformed record or transcript must not take the whole picture down (the daemon would go blind)
            out[name] = {"name": name, "short": shorts[name], "alias": parse_name(name)[1], "state": "unknown",
                         "attention": None, "self": name == self_name, "error": f"{type(e).__name__}: {e}"[:200]}
    return out


SCREEN_TTL_MS = 30 * 1000
SCREEN_YOUNG_MS = 120 * 1000


def screen_state(env, pane, cache, now_ms, young=False):
    """'trust' | 'owner' / 'owner2' (another account's, its first / second dialog) | 'dialog' (one we do not know) | 'idle' | None from one read-only capture of the pane, cached for 30 s
    in `cache` (jarvis-d's transcript cache: the 8 sessions without a record must not cost a tmux call each every 5 s).
    `young`: the claude has just started and its screen is still being drawn, so every look is a new one and counts at
    once (2027-01-01: an empty first look would have hidden the trust dialog below it for a minute).
    """
    if not pane:
        return None
    key = ("screen", pane)
    hit = cache.get(key) if isinstance(cache, dict) else None
    if hit and not young and now_ms - hit[0] < SCREEN_TTL_MS:
        return hit[1]
    raw = env.capture_pane(pane)
    res = None
    if trust_dialog(raw):
        res = "trust"
    elif own := owner_screen(raw):
        res = "owner" if own["stage"] == 1 else "owner2"
    elif dialog_like(raw):
        res = "dialog"
    elif raw:
        import jarvismail as M
        f = M.screen_facts(raw)
        if f["box"] and not f["selector"] and not f["working"]:
            res = "idle"
    # rev-f5d LOW: hysteresis. A changed reading counts only when the next one (30 s later) says the same, so one
    # odd frame (a redraw, a spinner) never flips idle <-> unknown and moves changedAt. The first reading counts at
    # once; a reading carried over from the last status (jarvis-d's seed) has no time and is checked again at once.
    reported = res
    if hit and not young and hit[1] != res:
        reported = hit[1] if not (len(hit) > 2 and hit[2] == res) else res
    if isinstance(cache, dict):
        cache[key] = (now_ms, reported, res)
    return reported


def _children(table):
    kids = collections.defaultdict(list)
    for pid, (ppid, comm) in table.items():
        kids[ppid].append((pid, comm))
    return kids


def _claude_under(kids, root, limit=4096):
    """pid of the first claude process below root (breadth first), or None."""
    q, seen = collections.deque([root]), 0
    while q and seen < limit:
        p = q.popleft()
        seen += 1
        for c, comm in kids.get(p, ()):
            if is_claude_comm(comm):
                return c
            q.append(c)
    return None


def _stored_ask(ti):
    """The `ask` of transcript_info as status.json keeps it: its text escaped and cut like a question, once."""
    a = ti.get("ask")
    if not isinstance(a, dict) or ti.get("_safe"):
        return a if isinstance(a, dict) else None
    text, _cut = question_line(a.get("text"), a.get("end", -1))
    return {"text": text or "", "sure": bool(a.get("sure")), "commits": a.get("commits") or [], "ms": a.get("ms")}


def _turn_over(state, fs):
    """Has the session said its last word? Idle, or its turn ended with something left running on the background. Wider
    than _attention on purpose: after a restart the last event is `start`, and the question from before still stands."""
    ev = (fs.get("last") or {}).get("ev")
    if state in ("bg", "shell"):
        return ev in (None, "stop", "start")
    return state == "idle" or (state == "busy" and ev == "stop" and bool((fs.get("stop") or {}).get("bg")))


def _attention(s, fs, ti, now_ms):
    """What the session waits for from Lukáš, or None. Order: open perm/ask, registry waiting, Stop with a question."""
    lim = s.get("limit")
    if lim and s["state"] not in ("dead", "missing"):
        return {"kind": "limit", "text": lim.get("text") or "", "since": lim.get("ms")}
    op = fs.get("open")
    state = s["state"]
    if op:
        # The registry is the fresher signal: a perm answered in the TUI leaves no event behind, but the registry
        # flips to busy after it. An open ask/perm counts while the registry is `waiting` or has not moved since
        # (hook-ev writes its line after the registry flipped to waiting, so "moved" means strictly later).
        reg_moved = s["stateSince"] is not None and s["stateSince"] > op["ms"] and state in ("busy", "idle")
        expired = state == "unknown" and now_ms - op["ms"] > OPEN_MAX_AGE_MS
        if state == "waiting" or (not reg_moved and not expired and state not in ("dead", "missing")):
            return {"kind": op["ev"], "text": op.get("extra") or "", "since": op["ms"]}
    if state == "waiting":
        return {"kind": "waiting", "text": s.get("waitingFor") or "", "since": s["stateSince"]}
    last = fs.get("last") or {}
    # bgq (live 24.–25. 11.: 5 questions missed for 45–73 min, ai-yolo--second and hudebni-atlas-yolo--dj): a turn that
    # ended with a question while its agents or shells still run (stop bg -> state bg; the registry's `shell`; `busy`
    # after a stop bg) asks Lukáš as much as an idle one. Only while the stop is the LAST event: a `work` after it is a
    # new turn, and the question no longer stands.
    ended_bg = last.get("ev") == "stop" and (
        state in ("bg", "shell") or (state == "busy" and bool((fs.get("stop") or {}).get("bg"))))
    if s["endsWithQuestion"] and ((state == "idle" and last.get("ev") in (None, "stop")) or ended_bg):
        pm, am = ti.get("lastPromptMs"), ti.get("lastAssistantMs")
        if am and (pm is None or am >= pm) and now_ms - am <= QUESTION_MAX_AGE_MS:
            return {"kind": "question", "text": ti.get("question") or "", "since": last.get("ms") or am}
    return None


def inbox(sessions):
    """Sessions waiting for Lukáš, oldest first (the self session excluded)."""
    items = [s for s in sessions.values() if s.get("attention") and not s.get("self")]
    return sorted(items, key=lambda s: (s["attention"].get("since") or 0, s["name"]))


# A change in one of these makes a session part of the next delta. lastPrompt/title churn every turn and are not
# news on their own; the state transition that comes with them is.
def significant(s):
    a = s.get("attention") or {}
    return (s.get("state"), s.get("waitingFor"), a.get("kind"), a.get("text"))


def snapshot(env, fold=None, self_name=None, tr_cache=None, now_ms=None, ancestor_self=True):
    """A complete one-shot snapshot (cr-sessions, and cr-digest when the daemon is not running)."""
    now_ms = env.now_ms() if now_ms is None else now_ms
    regs = read_registry(env)
    panes = env.tmux_panes()
    self_name = resolve_self(env, regs, panes, ancestor_self) if self_name is None else self_name
    fold = fold or fold_events_file(env, ignore=self_name)
    sessions = build_sessions(env, regs, panes, read_manifest(env), fold, self_name, tr_cache, now_ms)
    return {"at": now_ms, "self": self_name, "tmuxOk": panes is not None, "sessions": sessions,
            "registryRecords": len(regs), "registryLive": sum(1 for r in regs if r.alive)}


# --------------------------------------------------------------------------------------------------------------------
# Czech

_NUM_F = {1: "jedna", 2: "dvě", 3: "tři", 4: "čtyři", 5: "pět", 6: "šest", 7: "sedm", 8: "osm", 9: "devět",
          10: "deset"}


def num_f(n):
    return _NUM_F.get(n, str(n))


def plural(n, one, few, many):
    return one if n == 1 else few if 2 <= n <= 4 else many


def minutes_cz(ms):
    """'minutu', '3 minuty', '12 minut', '2 hodiny' (accusative after 'čeká')."""
    m = max(0, int(ms // 60000))
    if m < 1:
        return "chvíli"
    if m < 60:
        return "minutu" if m == 1 else f"{m} {plural(m, 'minutu', 'minuty', 'minut')}"
    h = m // 60
    return "hodinu" if h == 1 else f"{h} {plural(h, 'hodinu', 'hodiny', 'hodin')}"


def ago_short(ms):
    m = max(0, int(ms // 60000))
    if m < 60:
        return f"{m} min"
    if m < 48 * 60:
        return f"{m // 60} h"
    return f"{m // 1440} d"
