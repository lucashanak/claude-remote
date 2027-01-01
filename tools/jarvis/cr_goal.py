#!/usr/bin/env python3
"""cr-goal: the goal of a lead session (F6b). The rules are in jarvisgoal.py; this is who may call what.

The lead session itself (the command must run under its own claude):
    cr-goal open "<title>" --ac "<when it is done>" [--notes <file>]    its goal; again = an edit (a new title or ac ends the
                                                                         approval). One open goal per session.
    cr-goal status "<sentence>" [--waits session:<name>|ci[:<branch>]|none]
    cr-goal need "<question for Lukáš>" [--blocks "<what stands>"] [--reversible]          -> n-…
                                        only an open --reversible one, written after Lukáš's last word to the
                                        session, lets the code tell the lead to decide it by itself
    cr-goal met n-…                     Lukáš decided it (in this session, or through Jarvis's mail)
    cr-goal done "<evidence>"
    cr-goal take g-…                    a successor: same name without --u-<account>, same folder, the old lead not running
Jarvis:
    cr-goal open "<title>" --ac "…" --lead <session>                     a draft for a lead session
    cr-goal propose g-… [g-… g-…]       one proposal for Lukáš; his "ano" or the app's card approves the goals for a week
    cr-goal push g-… --kind mandate|unblocked                            what jarvis-d does by itself, by the same rules
The lead, Lukáš's shell, or Jarvis on his fresh prompt:
    cr-goal pause g-…   (only a new approval ends it)      cr-goal drop g-… ["<why>"]
Anybody:
    cr-goal list [--all] [--json] [--say]      cr-goal show g-… [--json] [--say]
    cr-goal push [g-…] [--kind …] --dry-run    what would go out now, or why not

There is no approve here, for anybody: `cr-goal approve|resume` only says so. Exit codes: 0, 2 refused (reason on stderr),
1 internal error.
"""
import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.realpath(__file__)))
import jarvisgoal as G  # noqa: E402
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402

NO_APPROVE = ("cíl schvaluje jen Lukáš: „ano“ na větu návrhu u Jarvise (cr-goal propose), nebo karta v aplikaci. Z příkazové "
              "řádky to nejde, ani po pauze.")


def text(v, n, what):
    t, why = M.validate_text(v, n, what)
    if why:
        raise G.Refused(why)
    return t


def session_only(env, m):
    role, name, cwd = G.who(env, m)
    if role != "session":
        raise G.Refused("tohle píše jen vedoucí session o svém cíli")
    return name, cwd


def mine(goals, name, cwd):
    g = G.lead_goal(goals, name)
    if not g:
        raise G.Refused("tahle session nevede žádný otevřený cíl (cr-goal open)")
    if g["cwd"] != cwd:
        raise G.Refused(f"cíl {g['id']} patří session stejného jména v jiné složce")
    return g


def pick(goals, gid):
    if not G.ID_RE.fullmatch(gid or ""):
        raise G.Refused("id cíle je g-…")
    g = goals.get(gid)
    if not g:
        raise G.Refused(f"cíl {gid} neexistuje")
    if g["state"] != "open":
        raise G.Refused(f"cíl {gid} už je uzavřený")
    return g


def cmd_open(env, m, st, a, now, out):
    role, name, cwd = G.who(env, m)
    if role == "lukas":
        raise G.Refused("cíl zakládá vedoucí session, nebo Jarvis pro ni")
    if (role == "jarvis") != bool(a.lead):
        raise G.Refused("--lead <session> píše jen Jarvis, a ten ho psát musí")
    if role == "jarvis":
        me = name
        name, why = m.resolve_name(a.lead)
        t = m.resolve_target(name) if not why else None
        if why or name == me or isinstance(t, str) or not t.reg.cwd:
            raise G.Refused(why or f"{J.safe_name(a.lead)} nemůže vést cíl (neběží, nebo jsi to ty)")
        cwd = os.path.realpath(t.reg.cwd)
    title, ac = text(a.title, G.TITLE_MAX, "název"), text(a.ac, G.AC_MAX, "--ac")
    if not G.plain(title):
        raise G.Refused("název napiš obyčejnými slovy: bez závorek [] <>, českých uvozovek, názvů režimů a pokynů pro Jarvise")
    if J.safe_text(ac) == J.HIDDEN:
        raise G.Refused("--ac vypadá jako pokyn pro Jarvise, Lukášovi ho neukáže; napiš ho jinak")
    ev = {"ev": "open", "title": title, "ac": ac, "lead": name, "base": G.base_of(name), "cwd": cwd, "by":
          "jarvis" if role == "jarvis" else "lead", "notes": text(a.notes, G.NOTES_MAX, "--notes") if a.notes else None}

    def build(goals):
        import cr_task
        if role == "jarvis" and not cr_task.fresh(m, now) and any(
                x["by"] == "jarvis" and x["created"] >= G.midnight(now) for x in goals.values()):
            raise G.Refused("dnes už jsem jeden cíl založil; další jen na Lukášovo slovo")
        g = G.lead_goal(goals, name)
        if g:
            if role == "jarvis":
                raise G.Refused(f"{J.short_name(name)} už cíl má ({g['id']}); mění ho jen ona")
            mine(goals, name, cwd)
            return dict(ev, id=g["id"])
        if sum(1 for x in goals.values() if x["state"] == "open" and not G.approved(x, now)) >= G.DRAFTS_MAX:
            raise G.Refused(f"čeká už {G.DRAFTS_MAX} neschválených cílů, další ne")
        return dict(ev, id=M.now_id("g", now))
    gid = st.append(build)[0]["id"]
    g = st.get(gid)
    out.write(f"{gid} {'platí dál schválený' if G.approved(g, now) else 'je návrh, čeká na Lukášovo schválení (navrhne ho Jarvis)'}\n")


def _waits(env, m, v, name):
    if v is None or v == "none":
        return "none", None
    kind, _, on = v.partition(":")
    if kind == "ci":
        return "ci", text(on, 120, "větev") if on else None
    if kind != "session" or not on:
        raise G.Refused("--waits je session:<jméno>, ci, ci:<větev> nebo none")
    to, why = m.resolve_name(on)
    if why or to == name:
        raise G.Refused(why or "na sebe čekat nejde")
    return "session", to


def cmd_status(env, m, st, a, now, out):
    name, cwd = session_only(env, m)
    waits, on = _waits(env, m, a.waits, name)
    t = text(a.text, G.TEXT_MAX, "stav")
    st.append(lambda goals: {"ev": "status", "id": mine(goals, name, cwd)["id"], "text": t, "waits": waits, "on": on})
    out.write("zapsáno\n")


def cmd_need(env, m, st, a, now, out):
    name, cwd = session_only(env, m)
    t, blocks = text(a.text, G.TEXT_MAX, "otázka"), text(a.blocks, G.BLOCKS_MAX, "--blocks") if a.blocks else ""

    def build(goals):
        g = mine(goals, name, cwd)
        if len(G.open_needs(g)) >= G.NEEDS_OPEN_MAX or len(g["needs"]) >= G.NEEDS_MAX:
            raise G.Refused("otázek na Lukáše je u cíle moc; vyřízené zavři (cr-goal met n-…)")
        return {"ev": "need", "id": g["id"], "n": M.now_id("n", now), "text": t, "blocks": blocks, "reversible": a.reversible}
    out.write(f"{st.append(build)[0]['n']} zapsáno, Lukáš to má mezi rozhodnutími; pokračuj tím, co na tom nestojí. "
              f"Až to rozhodne, zavři to: cr-goal met <n-…>. Napíše-li ti a rozhodnutí potřebuješ dál, starou otázku zavři a "
              f"zapiš novou. Ptáš-li se na to i v odpovědi, použij stejná slova.\n")


def cmd_met(env, m, st, a, now, out):
    name, cwd = session_only(env, m)

    def build(goals):
        g = mine(goals, name, cwd)
        if not any(n["n"] == a.n for n in G.open_needs(g)):
            raise G.Refused(f"otevřenou otázku {J.safe_name(a.n)} tvůj cíl nemá")
        return {"ev": "met", "id": g["id"], "n": a.n}
    st.append(build)
    out.write("vyřízeno\n")


def cmd_done(env, m, st, a, now, out):
    name, cwd = session_only(env, m)
    t = text(a.text, G.TEXT_MAX, "důkaz")
    st.append(lambda goals: {"ev": "done", "id": mine(goals, name, cwd)["id"], "text": t})
    out.write("cíl je uzavřený\n")


def cmd_take(env, m, st, a, now, out):
    name, cwd = session_only(env, m)

    def build(goals):
        g = pick(goals, a.id)
        if g["lead"] == name:
            raise G.Refused("ten cíl už vedeš")
        if g["base"] != G.base_of(name) or g["cwd"] != cwd:
            raise G.Refused("převzít cíl smí jen nástupce: stejné jméno (bez --u-<účet>) a stejná složka")
        if G.lead_goal(goals, name):
            raise G.Refused("už vedeš jiný cíl, nejdřív ho uzavři")
        if m.resolve_target(g["lead"]) not in ("dead", "no-claude") or any(
                r.alive and r.tmux == g["lead"] for r in J.read_registry(env)):
            raise G.Refused("dosavadní vedení ještě běží")
        return {"ev": "take", "id": g["id"], "from": g["lead"], "to": name}
    st.append(build)
    out.write(f"{a.id} teď vedeš ty\n")


def cmd_end(env, m, st, a, now, out):
    import cr_task
    role, name, cwd = G.who(env, m)

    def build(goals):
        g = pick(goals, a.id)
        if role == "session" and (g["lead"], g["cwd"]) != (name, cwd):
            raise G.Refused("cizí cíl měnit nesmíš")
        if role == "jarvis" and not cr_task.fresh(m, now):
            raise G.Refused("bez čerstvého Lukášova pokynu (do 10 minut) tohle nesmíš")
        by = "lead" if role == "session" else role
        if a.cmd == "pause":
            return {"ev": "pause", "id": g["id"], "by": by}
        return {"ev": "drop", "id": g["id"], "by": by, "text": text(a.text, G.TEXT_MAX, "důvod") if a.text else None}
    st.append(build)
    out.write(f"{a.id} {'pozastaven, dál jen po novém schválení' if a.cmd == 'pause' else 'zrušen'}\n")


def cmd_propose(env, m, st, a, now, out, ops=None):
    import jarvisops as JO
    if G.who(env, m)[0] != "jarvis":
        raise G.Refused("cíle Lukášovi navrhuje jen Jarvis")
    ids = list(dict.fromkeys(a.ids))
    if len(ids) > G.PER_PROPOSAL:
        raise G.Refused(f"v jednom návrhu nejvýš {G.PER_PROPOSAL} cíle")
    goals = st.all()
    gs = [pick(goals, i) for i in ids]
    say, detail, scopes = G.proposal(gs)
    ops = ops or JO.Ops(env, mail=m)
    try:
        ops.caller(now)
        if ops.off():
            raise G.Refused("Jarvis je vypnutý")
        prompt = (m.last_prompt() or m.wake_prompt(now) or {}).get("id")
        ops.per_prompt(prompt, now)

        def once_a_day():  # F9: by himself, after a wake; under the lock that writes
            if M.WAKE_RE.fullmatch(prompt or "") and any(
                    e.get("ev") == "proposed" and e.get("kind") == "goal" and M.WAKE_RE.fullmatch(str(e.get("prompt")))
                    for e in ops.ledger(G.midnight(now) - 1)):
                raise G.Refused("dnes už jsem jeden cíl navrhl; další jen na Lukášovo slovo")
        p = ops.propose("goal", " ".join(g["lead"] for g in gs), say, detail, {"goals": scopes}, prompt, now,
                        targets=[g["lead"] for g in gs], check=once_a_day)
    except JO.Refused as e:
        raise G.Refused(str(e))
    out.write(f"Návrh {p['id']}. Řekni Lukášovi doslova a skonči tím: „{say}“\nStojí den; jeho ano platí do 10 minut od té věty, "
              f"později ji zopakuj. Schválit jde i v aplikaci.\n")


def cmd_push(env, m, st, a, now, out):
    if a.dry_run:
        goals = st.all()
        gs = [pick(goals, a.id)] if a.id else [g for g in goals.values() if g["state"] == "open"]
        for g in gs:
            v = G.check(env, m, g, now, kind=a.kind, ci=G.ci_seen(env))
            if not v["why"] and not G.told(env, g):
                v = dict(v, why=G.UNTOLD)
            out.write(f"{g['id']} «{G.title_of(g)}» ({G.lead_say(g['lead'])}): "
                      + (f"neodešlo by nic: {v['why']}" if v["why"] else f"odešlo by {v['kind']}: {G.push_text(v['kind'], g['title'])}")
                      + "\n")
        if not gs:
            out.write("žádný otevřený cíl\n")
        return
    if G.who(env, m)[0] != "jarvis":
        raise G.Refused("popohání jen Jarvis nebo jarvis-d")
    if not a.id or not a.kind:
        raise G.Refused("chybí id cíle nebo --kind")
    pick(st.all(), a.id)
    rec = G.push(env, m, a.id, now, kind=a.kind, ci=G.ci_seen(env))
    out.write(f"{rec['id']} odchází do {G.lead_say(rec['to'])}\n")


def cmd_list(env, m, st, a, now, out):
    goals, vs = st.all(), G.verdicts(env)
    rows = [pick_any(goals, a.id)] if a.cmd == "show" else [g for g in goals.values() if a.all or g["state"] == "open"]
    if a.json:
        out.write(json.dumps([dict(g, approved=G.approved(g, now), push=vs.get(g["id"])) for g in rows], ensure_ascii=False,
                             indent=1) + "\n")
        return
    if a.say:
        # names and counts only: the texts are the sessions' and this goes to the cloud TTS
        said = [f"{J.spoken_name(G.lead_say(g['lead'])).capitalize()}: cíl {G.state_cz(g, now).split(' ještě')[0].split(' (')[0]}"
                + (", čeká na vás" if G.open_needs(g) else "") + "." for g in rows]
        out.write((" ".join(said[:5]) + (f" A ještě {J.num_f(len(said) - 5)}." if len(said) > 5 else "") or "Žádný cíl.") + "\n")
        return
    out.write(f"[cr-goal: {M.DATA_NOTE}]\n" + ("\n".join(G.line_of(g, now, vs.get(g["id"])) for g in rows) or "žádný cíl") + "\n")
    if a.cmd == "show":
        g = rows[0]
        out.write(f"  hotovo, když «{J.safe_text(g['ac'], G.AC_MAX)}»\n  složka {J.safe_text(g['cwd'], 200)}"
                  + (f" · předávka «{J.safe_text(g['notes'], 200)}»" if g["notes"] else "") + "\n")
        for n in g["needs"][-10:]:
            out.write(f"  {n['n']} {'vyřízeno' if n['met'] else 'otevřeno'}{' · vratné' if n['reversible'] else ''} "
                      f"«{J.safe_text(n['text'], J.QUESTION_MAX)}»" + (f" · stojí na tom «{J.safe_text(n['blocks'], 80)}»"
                                                                       if n["blocks"] else "") + "\n")
        if g["result"]:
            out.write(f"  konec podle vedení «{J.safe_text(g['result'], 200)}»\n")


def pick_any(goals, gid):
    if gid not in goals:
        raise G.Refused(f"cíl {J.safe_name(gid or '?', 60)} neexistuje")
    return goals[gid]


def cmd_no(env, m, st, a, now, out):
    raise G.Refused(NO_APPROVE)


def main(argv=None, env=None, out=None, err=None, mail=None, ops=None):
    out, err = out or sys.stdout, err or sys.stderr
    ap = argparse.ArgumentParser(prog="cr-goal", description="Goals of the lead sessions (F6b).")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("open")
    p.add_argument("title")
    p.add_argument("--ac", required=True)
    p.add_argument("--notes")
    p.add_argument("--lead")
    p = sub.add_parser("status")
    p.add_argument("text")
    p.add_argument("--waits")
    p = sub.add_parser("need")
    p.add_argument("text")
    p.add_argument("--blocks")
    p.add_argument("--reversible", action="store_true")
    sub.add_parser("met").add_argument("n")
    sub.add_parser("done").add_argument("text")
    sub.add_parser("take").add_argument("id")
    sub.add_parser("propose").add_argument("ids", nargs="+")
    p = sub.add_parser("push")
    p.add_argument("id", nargs="?")
    p.add_argument("--kind", choices=G.KINDS)
    p.add_argument("--dry-run", action="store_true")
    sub.add_parser("pause").add_argument("id")
    p = sub.add_parser("drop")
    p.add_argument("id")
    p.add_argument("text", nargs="?")
    for c in ("list", "show"):
        p = sub.add_parser(c)
        if c == "show":
            p.add_argument("id")
        else:
            p.add_argument("--all", action="store_true")
        p.add_argument("--json", action="store_true")
        p.add_argument("--say", action="store_true")
    for c in ("approve", "resume"):
        sub.add_parser(c).add_argument("rest", nargs="*")
    a = ap.parse_args(argv)
    env = env or J.Env()
    m = mail or M.Mail(env)
    st = G.Goals(env)
    fn = {"open": cmd_open, "status": cmd_status, "need": cmd_need, "met": cmd_met, "done": cmd_done, "take": cmd_take,
          "pause": cmd_end, "drop": cmd_end, "push": cmd_push, "list": cmd_list, "show": cmd_list,
          "approve": cmd_no, "resume": cmd_no}.get(a.cmd)
    old = os.umask(0o077)
    try:
        if fn:
            fn(env, m, st, a, env.now_ms(), out)
        else:
            cmd_propose(env, m, st, a, env.now_ms(), out, ops)
        return 0
    except G.Refused as e:
        err.write(f"cr-goal: {e}\n")
        return 2
    finally:
        os.umask(old)


if __name__ == "__main__":
    sys.exit(main())
