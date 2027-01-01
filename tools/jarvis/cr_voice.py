#!/usr/bin/env python3
"""cr-voice: the voice assistant's server tool (docs/architecture.md "Voice assistant"; the work is in jarvisvoice.py and jarviswiki.py).

    cr-voice submit   <- {"v":1,"id":"<uuid>","text":"…","at":<ms said, optional>}      a dictation: stored, then sorted
    cr-voice act      <- {"v":1,"op":"<uuid>","do":"undo|change|discard|retry|sent|add|done|reopen|edit|delete","id":…,…}
    cr-voice state                                                                       all the tasks screen shows
    cr-voice ask      <- {"v":1,"id":"<uuid>","text":"…"}                                 a question over the wiki: the documents
    cr-voice answer   <- {"v":1,"id":"<uuid>"}                                            what became of it (jarviswiki.py)
    cr-voice wiki-find <- {"v":1,"q":"…","limit":20,"deep":<optional>}                    documents for reading; empty q = changed last
    cr-voice wiki-doc  <- {"v":1,"id":"…"} or {"v":1,"url":"…"}                           one document, fresh from the wiki
    cr-voice wiki-file <- {"v":1,"id":"…"}                                                the same into a file of this server
    cr-voice warm                                                                        a dictation starts: gets the model loaded
    cr-voice flush [--wait]                                                              writes the due notes to the wiki
    cr-voice wiki-refresh | wiki-answer [--wait]                                          the detached children of the above

JSON on stdin, ONE line of JSON on stdout. Exit 0 for every answered request (`"ok":false` with `error` and a Czech
`message` too, for the three wiki- verbs of reading also as `say`), 1 only for an internal error. Nothing dictated is ever logged or printed to stderr.
"""
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.realpath(__file__)))
import jarvislib as J  # noqa: E402
import jarvisvoice as V  # noqa: E402
import jarviswiki as W  # noqa: E402

STDIN_MAX = 1024 * 1024
VERBS = ("submit", "act", "state", "warm", "flush", "ask", "answer", "wiki-refresh", "wiki-answer")
READS = {"wiki-find": W.wiki_find, "wiki-doc": W.wiki_doc, "wiki-file": W.wiki_file}


def request(stream):
    raw = stream.read(STDIN_MAX + 1)
    try:
        d = json.loads(raw) if len(raw) <= STDIN_MAX else None
    except (ValueError, RecursionError):
        d = None
    if not isinstance(d, dict):
        raise V.Refused("bad-request", "Požadavek nejde přečíst.")
    return d


def beside(fn, v):
    """The wiki's part of a verb that is not about it: whatever goes wrong there, the verb answers."""
    try:
        return fn(v)
    except Exception as e:  # noqa: BLE001
        sys.stderr.write(f"cr-voice: wiki: {type(e).__name__}\n")
        return None


def main(argv=None, env=None, stdin=None, out=None, voice=None):
    argv = sys.argv[1:] if argv is None else argv
    out = out or sys.stdout
    if not argv or argv[0] not in (*VERBS, *READS) or argv[1:] not in ([], ["--wait"]):
        sys.stderr.write((__doc__ or "").split("\n\n")[1] + "\n")
        return 2
    old, rc = os.umask(0o077), 0
    try:
        v = voice or V.Voice(env or J.Env())
        if argv[0] in ("submit", "act"):
            ans = getattr(v, argv[0])(request(stdin or sys.stdin.buffer))
        elif argv[0] == "ask":
            ans = W.ask(v, request(stdin or sys.stdin.buffer))
        elif argv[0] == "answer":
            ans = W.answer(v, request(stdin or sys.stdin.buffer))
        elif argv[0] in READS:
            ans = READS[argv[0]](v, request(stdin or sys.stdin.buffer))
        elif argv[0] == "state":
            ans = v.state()
            ans["wiki"] = beside(W.for_state, v)
            ans["wikiRead"] = bool(beside(W.can_read, v))
        elif argv[0] == "warm":
            ans = {"warming": v.warm(wait="--wait" in argv)}
        elif argv[0] == "wiki-refresh":
            ans = {"embedded": W.refresh(v)}
        elif argv[0] == "wiki-answer":
            ans = {"answered": W.answer_pending(v)}
        else:
            ans = {"written": v.flush(wait="--wait" in argv)}
        ans = {"v": 1, "ok": True, **ans}
    except V.Refused as e:
        ans = {"v": 1, "ok": False, "error": e.code, "message": str(e)}
    except Exception as e:  # noqa: BLE001  the message of an exception may hold what was dictated: only its type is told
        ans, rc = {"v": 1, "ok": False, "error": "internal", "message": "Na serveru se něco pokazilo (cr-voice)."}, 1
        tb = e.__traceback__
        while tb and tb.tb_next:
            tb = tb.tb_next
        sys.stderr.write(f"cr-voice: {type(e).__name__} at line {tb.tb_lineno if tb else '?'}\n")
    finally:
        os.umask(old)
    if argv[0] in READS and not ans["ok"]:
        ans["say"] = ans["message"]
    out.write(json.dumps(ans, ensure_ascii=True, separators=(",", ":")) + "\n")
    out.flush()
    return rc


if __name__ == "__main__":
    sys.exit(main())
