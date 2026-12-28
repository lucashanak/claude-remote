#!/usr/bin/env python3
"""cr-approve: Lukáš approves through Jarvis (F5e). The keys are the code's, never Jarvis's.

    cr-approve show <name> [--json]                      what the session asks (permission or AskUserQuestion), as
                                                          data, with its options and the fingerprint
    cr-approve propose <name> [--option N] [--deny]      a proposal `x-…` (kind approve) with a sentence the CODE
                                                          composes; Jarvis reads it verbatim and ends with it

    cr-approve propose --owner-all                        F9 C: the sessions on the dialog of another account (one
                                                          target account, at most 5): copy them and go on
    cr-approve propose --cut-all                          F9 C: the word to go on for what a restart interrupted (at most 5)

A proposal waits for Lukáš's bare "ano" (the Ano of the `jask` notification, the watch, the voice, typed) as long as
the dialog stands unchanged, at most 12 hours (F5g B1); the "ano" counts right after Jarvis said the sentence, the hook
decides. A new proposal for the same session replaces the old one; another session waits while Lukáš is about to answer
(10 minutes). ALWAYS a proposal (rev-f5e HIGH, the lead): not even
"u pdf-prepocet schval" goes at once, so Lukáš hears the code's sentence before any key; an option number his prompt
named ("zvol dvojku") that differs from --option is said in the sentence. A permission
is approved with its one-time "Yes" only; a question gets one of its real options (single question, single choice);
--deny is Escape. Never: I7 sessions ("Tohle schval v aplikaci."), the folder-trust dialog, /login or any other system
dialog. The answer itself runs in the detached runner (`cr-jarvis run`), right after a last check of the fingerprint.
Exit codes: 0, 2 refused (the reason on stderr), 1 internal error.
"""
import argparse
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.realpath(__file__)))
import jarvislib as J  # noqa: E402
import jarvismail as M  # noqa: E402
import jarvisops as JO  # noqa: E402
import jarvisapprove as JAP  # noqa: E402

Refused = JO.Refused


def _dialog(m, q, fold=None):
    name, why = m.resolve_name((q or "").strip())
    if why:
        raise Refused(why)
    d, why = JAP.read_dialog(m, name, fold or JO.daemon_fold(m.env))
    if isinstance(why, JAP.ToApp):
        raise Refused(f"Řekni Lukášovi doslova: „{why}“")
    if why:
        raise Refused(why)
    return d


def _name(m, q):
    name, why = m.resolve_name((q or "").strip())
    if why:
        raise Refused(why)
    return name


def _trust_or_none(m, name):
    """The trust dialog of `name` when it waits on one (no perm/ask hook event), else None; a trust dialog that may
    not be approved here (outside $HOME, PROD) is refused with its reason."""
    tr, why = JAP.read_trust(m, name)
    if why and not isinstance(why, JAP.NotTrust):
        raise Refused(why)
    return tr


def _owner_or_none(m, name):
    """The same for the dialog of another account (F9 C)."""
    ow, why = JAP.read_owner(m, name)
    if why and not isinstance(why, JAP.NotTrust):
        raise Refused(why)
    return ow


def cmd_show(env, a, out, m, ops):
    name = _name(m, a.name)
    tr = _trust_or_none(m, name)
    ow = None if tr else _owner_or_none(m, name)
    if ow:
        out.write(f"[cr-approve: {M.DATA_NOTE}]\nsession: {J.short_name(ow.name)} · {J.OWNER_CZ} · otisk {ow.fp}\n"
                  f"Navrhni: cr-approve propose '{ow.name}' (zkopíruje konverzaci pod účet, pod kterým běží), nebo pro "
                  f"všechny: cr-approve propose --owner-all\n")
        return 0
    if tr:
        out.write(f"[cr-approve: {M.DATA_NOTE}]\nsession: {J.short_name(tr.name)} · dialog důvěry ke složce · otisk "
                  f"{tr.fp}\nsložka: «{J.safe_text(tr.path, 200)}»\nNavrhni: cr-approve propose '{tr.name}'"
                  f" (potvrdí důvěru), nebo pro všechny se stejnou složkou: cr-approve propose --trust-all {tr.path}\n")
        return 0
    d = _dialog(m, a.name)
    if a.json:
        out.write(JAP.dump(d) + "\n")
        return 0
    out.write(f"[cr-approve: {M.DATA_NOTE}]\n" + "\n".join(JAP.describe(d)) + "\n")
    acts = d.answers()
    opts = [f"--option {n}" for act, n, _ in acts if act == "option"]
    out.write("Navrhni: cr-approve propose " + J.short_name(d.name)
              + (" (schválí jednorázové Yes)" if any(x[0] == "approve" for x in acts) else "")
              + (f" s {' nebo '.join(opts)}" if opts else "") + ", nebo --deny.\n")
    return 0


def pick(d, a):
    acts = d.answers()
    if a.deny:
        return "deny", None
    if a.option is not None:
        if ("option", a.option) not in {(x[0], x[1]) for x in acts}:
            raise Refused(f"možnost {a.option} přes Jarvise zvolit nejde (není, nebo je to „napiš“, chat či víc "
                          f"otázek); zvol ji v aplikaci")
        return "option", a.option
    if d.p["kind"] == "perm":
        if not any(x[0] == "approve" for x in acts):
            raise Refused("tenhle dialog nemá jednorázové „Yes“; schval ho v aplikaci")
        return "approve", next(x[1] for x in acts if x[0] == "approve")
    rec = [o["n"] for o in d.p["options"] if o["recommended"] and JAP.answerable(o)]
    if d.p["tabs"] or d.p["multi"]:
        raise Refused("víc otázek naráz nebo výběr víc možností přes Jarvise nejde; zvol to v aplikaci")
    if len(rec) == 1:
        return "option", rec[0]
    raise Refused("u otázky řekni, kterou možnost: --option N (zeptej se Lukáše)")


def trusts_for(env, m, path, now):
    """Every session waiting on the trust dialog of the same folder (realpath), at most TRUST_MAX; the others
    (another folder, outside $HOME, PROD …) never join."""
    import jarviswatch as JW
    want = os.path.realpath(path)
    out = []
    for name, s in sorted(JW.sessions_now(env, now).items()):
        if not isinstance(s, dict) or s.get("waitingFor") != J.TRUST_CZ:
            continue
        tr, _ = JAP.read_trust(m, name)
        if tr and os.path.realpath(tr.path) == want:
            out.append(tr)
        if len(out) >= JAP.TRUST_MAX:
            break
    return out


def owner_proposal(env, m, now, name=None):
    """(names, sentence, args) of one proposal for the dialog of another account: `name` alone (None when it shows no such
    dialog), or every session that waits on it for one target account, as many as the sentence holds whole."""
    import jarviswatch as JW
    sessions = JW.sessions_now(env, now)
    if name:
        found = [ow for ow in [_owner_or_none(m, name)] if ow]
        if not found:
            return None
    else:
        read = [JAP.read_owner(m, n) for n, s in sorted(sessions.items())
                if isinstance(s, dict) and s.get("waitingFor") == J.OWNER_CZ and not s.get("self")]
        found = [ow for ow, _ in read if ow]
        if not found:
            raise Refused(next((why for _, why in read), "na dialogu cizího účtu teď nic nestojí"))
    group = [o for o in found if o.slot == found[0].slot][:JAP.OWNER_MAX]
    owned = {o.name: JAP.owner_of(env, (sessions.get(o.name) or {}).get("transcript")) for o in group}

    def say(owners):
        return JAP.owner_sentence(env, owners, owned)
    group = _fits(JAP.fitting(group, say))
    return [o.name for o in group], say(group), {"owner": True, "items": [o.item() for o in group],
                                                "rest": [o.name for o in found if o not in group]}


def cut_proposal(env, m, now):
    """The same for the sessions a restart interrupted."""
    import jarviswatch as JW
    boot = JAP.server_start(m)
    found = JAP.cut_sessions(env, m, JW.sessions_now(env, now), now, JO.daemon_fold(env), boot)[0]
    if not found:
        raise Refused("žádná session po restartu serveru nestojí uprostřed práce")
    items = _fits(JAP.fitting(found[:JAP.CUT_MAX], JAP.cut_sentence))
    return [i["name"] for i in items], JAP.cut_sentence(items), {
        "cut": True, "boot": boot, "items": items, "rest": [i["name"] for i in found[len(items):]]}


def _fits(items):
    if not items:
        raise Refused("věta návrhu by se nevešla celá; vyřešte to v aplikaci")
    return items


def cmd_propose(env, a, out, m, ops):
    now = env.now_ms()
    by = ops.caller(now)
    if m.off():
        raise Refused("Jarvis je vypnutý (off)")
    lp = (m.last_prompt() or m.wake_prompt(now) or {}) if by == "jarvis" else {}
    pid = lp.get("id")
    trusts, d, many = None, None, None  # many: (the names, the sentence, the args) of an F9 C proposal
    if a.owner_all or a.cut_all:
        many = (owner_proposal if a.owner_all else cut_proposal)(env, m, now)
    elif a.trust_all:
        trusts = trusts_for(env, m, a.trust_all, now)
        if not trusts:
            raise Refused(f"na důvěru ke složce {a.trust_all} pod tvým domovem teď nic nečeká")
    elif a.name:
        tr = _trust_or_none(m, _name(m, a.name))
        trusts = [tr] if tr else None
        many = None if tr else owner_proposal(env, m, now, _name(m, a.name))
    else:
        raise Refused("řekni jméno session, nebo --trust-all <cesta>, --owner-all, --cut-all")
    if (trusts or many) and (a.deny or a.option is not None):
        raise Refused("tenhle dialog jde přes Jarvise jen potvrdit; odmítnout ho jde v aplikaci")
    if trusts:
        trusts = _fits(JAP.fitting(trusts, JAP.trust_sentence))
    if not trusts and not many:
        d = _dialog(m, a.name)
        action, n = pick(d, a)
    ops.per_prompt(pid, now)
    names = many[0] if many else [t.name for t in trusts] if trusts else [d.name]
    # F5g B1: one session shows one dialog, so its own older proposal gives way (Ops.propose drops it)
    own = sum(1 for r in ops.all() if r["state"] == "proposed" and r["kind"] == "approve" and JO.is_hot(r, now)
              and set(r.get("targets") or ()) & set(names))
    if m._pending() > own:
        raise Refused("už čeká jiný návrh; nejdřív ať Lukáš rozhodne o něm")
    # rev-f5e HIGH (lead): never at once, not even "u X schval" or from a shell (a session can unset CLAUDECODE):
    # always a proposal, so Lukáš hears the code's sentence before anything is pressed and his bare "ano" decides
    if many:
        _, say, args = many
        p = ops.propose("approve", names[0], say, "", args, pid, now, targets=names)
    elif trusts:
        say = JAP.trust_sentence(trusts)
        p = ops.propose("approve", trusts[0].name, say, "", {"trust": True, "items": [t.item() for t in trusts]},
                        pid, now, targets=names)
    else:
        say = JAP.sentence(d, action, n, said=lp.get("optionNumbers") or None)
        p = ops.propose("approve", d.name, say, "", JAP.args_json(d, action, n), pid, now)
    out.write(f"Návrh {p['id']}. Řekni Lukášovi doslova (a nic víc o tom): „{say}“ Provede se po jeho ano, "
              f"dokud ten dialog stojí beze změny (nejvýš 12 hodin). Odpoví-li až později, větu mu nejdřív zopakuj.\n")
    return 0


def main(argv=None, env=None, out=None, err=None, mail=None, ops=None):
    out, err = out or sys.stdout, err or sys.stderr
    ap = argparse.ArgumentParser(prog="cr-approve", description="Approvals through Jarvis (F5e).")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("show")
    p.add_argument("name")
    p.add_argument("--json", action="store_true")
    p = sub.add_parser("propose")
    p.add_argument("name", nargs="?")
    p.add_argument("--trust-all", dest="trust_all")
    p.add_argument("--owner-all", dest="owner_all", action="store_true")
    p.add_argument("--cut-all", dest="cut_all", action="store_true")
    p.add_argument("--option", type=int)
    p.add_argument("--deny", action="store_true")
    a = ap.parse_args(argv)
    env = env or J.Env()
    m = mail or M.Mail(env)
    old = os.umask(0o077)
    try:
        ops = ops or JO.Ops(env, mail=m)
        return {"show": cmd_show, "propose": cmd_propose}[a.cmd](env, a, out, m, ops)
    except Refused as e:
        err.write(f"cr-approve: {e}\n")
        return 2
    finally:
        os.umask(old)


if __name__ == "__main__":
    sys.exit(main())
