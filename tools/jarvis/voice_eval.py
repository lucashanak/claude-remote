#!/usr/bin/env python3
"""Measures how cr-voice sorts dictations, with the real model and the real code (prompt, validation); by hand only.

    voice_eval.py <cases> [--model URL]     lines: text => kind|session|when ; …   ("/" alternatives, "*" anything, "-" none)

The day the cases were written for is fixed (Wed 30 Dec 2026, 15:30 Prague). Nothing is stored and nothing is sent anywhere else.
"""
import argparse
import tempfile
import json
import concurrent.futures as cf
import datetime
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.realpath(__file__)))
import jarvislib as J  # noqa: E402
import jarvisvoice as V  # noqa: E402

NOW = V.to_ms(datetime.datetime(2026, 12, 30, 15, 30))
SESSIONS = {"claude-server-" + s: s for s in ("soniox", "korvetta-web", "crd", "nordlicht-plus", "foton", "jarvis-app")}
OF = {"app": "open", "question": "jarvis", "none": "unsorted"}


def fits(want, got):
    return want == "*" or any(not got if w == "-" else str(got or "").startswith(w) for w in want.split("/"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cases")
    ap.add_argument("--model", default=os.environ.get("JARVIS_LLM_URL"), required=not os.environ.get("JARVIS_LLM_URL"))
    a = ap.parse_args()
    voice_dir = tempfile.mkdtemp()
    with open(os.path.join(voice_dir, "config.json"), "w") as f:
        json.dump({"modelUrl": a.model}, f)
    env = J.Env(environ={"HOME": "/nonexistent", "JARVIS_VOICE_DIR": voice_dir}, now_ms=lambda: NOW)
    v = V.Voice(env, spawn=lambda: None, sessions=lambda e, n: SESSIONS)

    def one(text):
        t = time.monotonic()
        if V.answers(text):
            return [{"kind": "blocked", "session": None, "when": None}], None, None
        items, _, why = v.classify(text, "00000000-0000-0000-0000-000000000000", NOW)
        return items, why, time.monotonic() - t

    with open(a.cases, encoding="utf-8") as f:
        rows = [l.rstrip("\n").split(" => ") for l in f if l.strip() and l[0] != "#"]
    with cf.ThreadPoolExecutor(4) as ex:
        res = list(ex.map(lambda r: one(r[0]), rows))
    kinds = full = failed = 0
    for (text, gold), (items, why, _) in zip(rows, res):
        want = [g.split("|") for g in gold.split(";")]
        got = []
        for i in items:
            w = V.local(i["when"]).strftime("%Y-%m-%d" if i["allDay"] else "%Y-%m-%dT%H:%M") if i["when"] else None
            got.append((i["kind"], (i["session"] or "")[len("claude-server-"):], w, i["text"] if i["kind"] != "blocked" else "", i.get("needs")))
        k = len(got) == len(want)
        for g, w in zip(got, want):
            ok = {OF.get(x, x) for x in w[0].split("/")}
            if "reminder" in ok and "T" not in w[2]:
                ok.add("todo")  # the contract: without an hour a reminder is a todo with a date
            k = k and g[0] in ok
        f = k and all(fits(w[1], g[1]) and fits(w[2], g[2]) for g, w in zip(got, want))
        kinds, full, failed = kinds + k, full + f, failed + bool(why)
        if not f:
            print("KIND " if not k else "FIELD", text, "\n    want", gold, "\n    got ", got, why or "")
    lat = sorted(s for _, _, s in res if s)
    print(f"n={len(rows)} kind={kinds} all={full} failed={failed} median={lat[len(lat) // 2]:.2f}s p95={lat[int(len(lat) * .95)]:.2f}s "
          f"max={lat[-1]:.2f}s")


if __name__ == "__main__":
    main()
