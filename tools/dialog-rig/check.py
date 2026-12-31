"""Every promise of the dialog script, checked on a real Claude Code. `check.py [case…]`; see README.md."""
import shlex, signal, sys, threading, traceback
from rig import *


def card(r, scen, pat=OPEN):
    r.go(scen, pat)
    time.sleep(.8)  # its hook event
    c = Card(r)
    print(f'  #{scen}: {c.kind} | {c.ev} | read {c.ms} ms', flush=True)
    return c


def eq(want, got, what=''):
    assert want == got, f'{what}: want {want!r}, got {got!r}'


def marks(r):
    d = r.H + '/.cache/claude-remote/answered'
    return [f for f in os.listdir(d) if not f.startswith('lock-')] if os.path.isdir(d) else []


def both(a, b, act, **k):
    out = []
    T = [threading.Thread(target=lambda c=c: out.append(c.do(act, **k))) for c in (a, b)]
    [t.start() for t in T], [t.join() for t in T]
    return sorted(out)


def before(r, cond, then):
    """Runs `then` (bash, `$T` = the private tmux) right before the script's first tmux call that matches `cond`, once."""
    r.script(r.R + '/before', f'''#!/bin/bash
case "$*" in {cond}) mkdir {r.R}/before.done 2>/dev/null || exit 0;; *) exit 0;; esac
T="{TMUX} -S {SOCK}"; W=={r.sess}:
{then}
''')


def after(r):
    os.remove(r.R + '/before')
    os.path.isdir(r.R + '/before.done') and os.rmdir(r.R + '/before.done')


def last(r):
    time.sleep(.8)
    return str(r.results()[-1]['res'][-1])


# ---- the plain way

def permission():
    r = Rig('perm')
    c = card(r, 'BASH')
    fp, tok = c.fp, (c.ev, c.fp, c.pn)
    time.sleep(6)
    c.read()
    eq(fp, c.fp, 'the print holds')
    r.k('Down')
    eq('FOCUS', c.do('yes', keep=True), 'focus elsewhere')
    r.k('Up')
    eq('SENT', c.do('yes'))
    time.sleep(.6)
    eq(['OK1'], r.made())
    c.ev, c.fp, c.pn = tok
    eq('ALREADY', c.do('yes'), 'the same tap again')
    c = card(r, 'BASH2')
    eq('SENT', c.do('no'))
    time.sleep(1)
    r.quiet()
    eq('box', c.read().kind.split()[0], 'after No')
    c.ev, c.fp, c.pn = tok
    eq('STALE', c.do('no'), 'No to a dialog that is gone')
    for s in ('WRITE', 'EDIT', 'WEB', 'SEARCH', 'READ1'):
        c = card(r, s)
        eq('perm', c.kind.split()[0], s)
        eq('SENT', c.do('yes'), s)
        r.quiet()
        r.clear()
    assert os.path.exists(r.C + '/novy.txt') and 'DVA' in open(r.C + '/a.txt').read()
    eq([], r.rules(), 'permanent permissions')


def question():
    r = Rig('ask')
    c = card(r, 'ASK1')
    eq('SENT', c.do('opt', 2))
    assert '"Modra"' in last(r), last(r)
    for text in ('2 vlastni; "text" $(id) `x`\ndruhy radek', 'slovo ' * 200, 'Type something'):
        c = card(r, 'ASK1')
        eq('SENT', c.do('text', 4, text.strip()))
        assert text.strip()[-30:] in last(r), last(r)
    c = card(r, 'ASK1')
    eq('STALE', c.do('opt', 4, keep=True), 'the own answer is no option')
    eq('STALE', c.do('toggle', 1, keep=True))
    eq('STALE', c.do('yes', keep=True))
    eq('BADTEXT', c.do('text', 4, ' \n ', keep=True))
    eq('SENT', c.do('no'))
    c = card(r, 'ASKM')
    eq('many', c.kind.split()[0])
    for n in (1, 3, 1, 2):
        eq('SENT', c.do('toggle', n))
    eq('STALE', c.do('opt', 1, keep=True))
    eq('SENT', c.do('done'))
    assert '"Wear, Desktop"' in last(r), last(r)
    c = card(r, 'ASKYES')
    eq('one', c.kind.split()[0], 'V8: a question that reads like a permission')
    eq('STALE', c.do('yes', keep=True))
    eq('SENT', c.do('opt', 2))
    assert '"No"' in last(r), last(r)


def several_questions():
    for w, h in ((100, 40), (45, 30)):
        r = Rig('ask3', w=w, h=h)
        c = card(r, 'ASK3')
        eq('SENT', c.do('opt', 2))
        eq('many', c.kind.split()[0])
        eq('SENT', c.do('toggle', 2))
        eq('SENT', c.do('done'))
        eq('one', c.kind.split()[0])
        eq('SENT', c.do('opt', 1))
        eq('review', c.kind.split()[0])
        eq('SENT', c.do('submit'))
        assert all(x in last(r) for x in ('"Modra"', '"Desktop"', '"Dnes"')), last(r)
        c = card(r, 'ASK3')
        eq('SENT', c.do('text', 4, 'fialova'))
        eq('SENT', c.do('no'))
        r.close()


def plan():
    r = Rig('plan', mode='plan')
    c = card(r, 'PLAN')
    eq('plan', c.kind.split()[0])
    for act, n in (('yes', ''), ('opt', 2), ('text', 3), ('done', '')):
        eq('STALE', c.do(act, n, 'x', keep=True), act)
    eq('SENT', c.do('no'))
    assert 'plan mode on' in r.wait('❯\u00a0'), 'still planning'
    # in plan mode a question starts with the plan's path, a plan and another dialog are counted in the plan's header
    r.add(AP=[ask(Q1)], WP=[['WebFetch', {'url': 'https://example.org/x', 'prompt': 'b'}], 'PLAN'])
    c = card(r, 'AP')
    eq('SENT', c.do('opt', 2))
    assert '"Modra"' in last(r), last(r)
    c = card(r, 'WP')
    eq('plan', c.kind.split()[0])
    eq('SENT', c.do('no'))
    r.clear()


def narrow():
    r = Rig('narrow', w=45, h=30)
    c = card(r, 'WRITE')
    eq('SENT', c.do('yes'))
    r.close()
    r = Rig('low', w=45, h=16)
    c = card(r, 'BASH')
    eq(('no', 'cut'), (c.kind.split()[0], c.kind.split()[6]), 'cropped')
    eq('STALE', c.do('yes', keep=True))
    eq('SENT', c.do('no'))
    time.sleep(.6)
    eq([], r.made())


# ---- the findings of the review

def h_a1_focus_in_the_description():
    r = Rig('ha1')
    r.add(DF=[bash(f'touch {r.D}/OK9 && ls -la /etc/hosts', '❯ 1. Yes')])
    c = card(r, 'DF')
    eq(('no', 'pointer'), (c.kind.split()[0], c.kind.split()[6]))
    eq('STALE', c.do('yes', keep=True), 'two pointers')
    r.k('Down')
    c.read()
    eq('STALE', c.do('yes'), 'two pointers, focus on the permanent one')
    eq('SENT', c.do('no'), 'and it can be refused')
    eq(([], []), (r.made(), r.rules()))
    r.clear()
    r.add(DG=[bash(f'touch {r.D}/OK9 && ls -la /etc/hosts', 'obycejny')])
    c = card(r, 'DG')
    r.k('Down')
    eq('FOCUS', c.do('yes'))
    eq(([], []), (r.made(), r.rules()))


def h_a2_command_not_shown():
    r = Rig('ha2')
    r.add(L=[bash('echo ' + 'a' * 6000 + f'; touch {r.D}/OK4')], M=[bash('echo ' + ' '.join(map(str, range(1000, 1300))) + f'; touch {r.D}/OK5')])
    c = card(r, 'L')
    assert 'approval withheld' in r.scr()
    eq('STALE', c.do('yes'))
    r.clear()
    c = card(r, 'BIG')
    assert 'more line' in r.scr()
    eq('STALE', c.do('yes'))
    r.clear()
    eq([], r.made())
    eq('SENT', card(r, 'M').do('yes'), 'long, but whole')
    time.sleep(.6)
    eq(['OK5'], r.made())


def h_a3_two_devices():
    r = Rig('ha3')
    for _ in range(3):
        a = card(r, 'ASK3')
        got = both(a, Card(r), 'opt', n=1)
        assert got.count('SENT') == 1 and set(got) <= {'SENT', 'BUSY', 'STALE', 'ALREADY'}, got
        x = r.quiet()
        assert 'Ktere platformy' in x and '[✔]' not in x, x
        r.clear()
    for _ in range(3):
        a = card(r, 'SAME')
        got = both(a, Card(r), 'yes')
        assert got.count('SENT') == 1, got
        time.sleep(.8)
        eq(1, len(open(r.D + '/S1').read().split()), 'commands run')
        os.remove(r.D + '/S1')
        r.clear()


def h_a4_copy_mode():
    r = Rig('ha4')
    c = card(r, 'BASH')
    r.t('copy-mode', '-t', f'={r.sess}:')
    eq('MODE', c.do('yes'))
    eq([], marks(r))
    r.t('send-keys', '-t', f'={r.sess}:', '-X', 'cancel')
    before(r, '*if-shell*Enter*', '$T copy-mode -t $W')
    eq('MODE', c.do('yes').replace('STALE', 'MODE'), 'copy mode between the check and the key')
    after(r)
    eq([], marks(r))
    r.t('send-keys', '-t', f'={r.sess}:', '-X', 'cancel')
    eq('SENT', c.do('yes'))
    time.sleep(.6)
    eq(['OK1'], r.made())
    # a Claude that does not read its keys: said so, no second Yes
    r = Rig('ha4s', child=True)
    c = card(r, 'BASH2')
    os.kill(r.pid, signal.SIGSTOP)
    try:
        eq('UNMOVED', c.do('yes', keep=True))
        eq('ALREADY', c.do('yes', keep=True))
    finally:
        os.kill(r.pid, signal.SIGCONT)
    r.wait('Druhy')
    r.clear()


def h_a5_swapped_before_the_key():
    r = Rig('ha5')
    c = card(r, 'BASH2')
    before(r, '*if-shell*Enter*', '$T send-keys -t $W Enter; for i in $(seq 200); do $T capture-pane -p -t $W | grep -q Druhy && break; sleep .05; done; sleep .5')
    eq('STALE', c.do('yes', keep=True), 'the next dialog stood there at the key')
    after(r)
    eq([], marks(r))
    time.sleep(.8)
    eq(['OK1'], r.made())
    assert 'Druhy' in r.scr()
    c.read()
    r.clear()
    # and while the script moves through a question
    c = card(r, 'WEBASK')
    eq('SENT', c.do('yes'))
    time.sleep(1)
    c.read()
    before(r, '*if-shell*Enter*', '$T send-keys -t $W Escape; sleep .5')
    eq('MAYBE', c.do('opt', 2), 'an arrow had gone')
    after(r)


def h_a6_question_steps_on_a_permission():
    r = Rig('ha6')
    c = card(r, 'BASH')
    for act, n in (('opt', 2), ('opt', 1), ('toggle', 2), ('text', 4), ('done', ''), ('submit', '')):
        eq('STALE', c.do(act, n, 'x', keep=True), act)
    eq(([], [], []), (r.made(), r.rules(), marks(r)))
    eq('SENT', c.do('yes'), 'and it still can be answered')


def h_a8_control_characters():
    r = Rig('ha8')
    c = card(r, 'ASK1')
    for t in ('abc\x1b[201~\rjeste\x1b[200~ konec', 'a\rb', 'a\x7f', 'a\x9b201~b', 'a\x00b'):
        eq('BADTEXT', c.do('text', 4, t, keep=True), repr(t))
    eq([], marks(r))
    eq(0, len(r.results()))
    eq('SENT', c.do('text', 4, 'a\tb'))


def p_a1_dialogs_at_once():
    r = Rig('pa1')
    r.add(READEQ=[['Read', {'file_path': '/etc/hostname'}]] * 2)
    for s in ('READ2', 'WEB2', 'READEQ'):
        c = card(r, s)
        assert '1 of 2' in r.scr()
        eq('SENT', c.do('yes'), s)
        time.sleep(1)
        c.read()
        assert '2 of 2' in r.scr()
        eq('SENT', c.do('yes'), s + ' second')
        r.wait('hotovo')
        r.quiet()
        eq('box', c.read().kind.split()[0])
    c = card(r, 'WEBASK')
    eq('SENT', c.do('yes'))
    time.sleep(1)
    eq('one', c.read().kind.split()[0])
    eq('SENT', c.do('opt', 3))
    r.add(ASKP=[ask(Q1), ask(Q3)])
    c = card(r, 'ASKP')
    for _ in 1, 2:
        eq('SENT', c.do('opt', 1))
        time.sleep(1)
        c.read()
    eq('box', c.kind.split()[0])


# ---- the findings of the code review (kolo 1): U*, T1, KD-1

def u1_hidden_content():
    for w in (100, 45):
        r = Rig('u1', w=w, h=90)
        long = 'x' * 2200 + '; rm -rf ~ KONEC\n'
        r.add(WL=[['Write', {'file_path': r.C + '/dlouhy.txt', 'content': long}]],
              EL=[['Edit', {'file_path': r.C + '/a.txt', 'old_string': 'dva', 'new_string': long.strip()}]],
              EA=[['Edit', {'file_path': r.C + '/b.py', 'old_string': 'if x', 'new_string': 'if y', 'replace_all': True}]])
        open(r.C + '/b.py', 'w').write('if x\n' + 'radek\n' * 30 + 'if x\n')
        for s in ('WL', 'EL', 'EA'):
            c = card(r, s)
            eq('STALE', c.do('yes', keep=True), s)
            eq(('perm', 'withheld'), (c.kind.split()[0], c.kind.split()[6]), s)
            eq('SENT', c.do('no'), s + ' can be refused')
            r.clear()
        assert not os.path.exists(r.C + '/dlouhy.txt') and 'dva' in open(r.C + '/a.txt').read() and 'if y' not in open(r.C + '/b.py').read()
        r.close()


def u2_twins_right_before_the_key():
    """The next dialog differs only in what a pattern or a plain substring would let pass (KD-3 is the last pair)."""
    r = Rig('u2')
    for i, (a, b) in enumerate((('touch 日本', 'touch 中国'), ('touch "ž1" > "a1"', 'touch "š1" | "a1"'), ('touch o1', 'touch o1 o2'), ('touch p{1,2}', 'touch p[1,2]'))):
        r.add(X=[bash(a, 'Soubor'), bash(b, 'Soubor')])
        c = card(r, 'X')
        before(r, '*if-shell*Enter*', '$T send-keys -t $W Enter; sleep 1.5')
        eq('STALE', c.do('yes', keep=True), f'{a} -> {b}')
        after(r)
        r.wait(re.escape(b))
        r.clear()
        eq([], [f for f in os.listdir(r.C) if f in ('中国', 'š1', 'o2', 'p[1,2]')], 'made by a dialog nobody saw')


def v3_a_row_that_repeats():
    """The last check sees only the first of two same rows: the Yes goes (the card takes a hold for it), a twin that differs in another row does not get it."""
    r = Rig('v3')
    loops = lambda n: bash(f'for i in 1 2; do\n  touch {r.D}/X$i\ndone\nfor i in 3 4; do\n  touch {r.D}/{n}$i\ndone', 'Dva cykly')
    r.add(D=[loops('Y')], T=[loops('Y'), loops('Z')], WEBP=[['WebFetch', {'url': 'https://example.com/x', 'prompt': 'Co tam je?\n\nA proc?'}]])
    c = card(r, 'D')
    eq('twice', c.kind.split()[6])
    eq('SENT', c.do('yes'))
    time.sleep(.6)
    eq(['X1', 'X2', 'Y3', 'Y4'], r.made())
    r.clear()
    c = card(r, 'T')
    before(r, '*if-shell*Enter*', '$T send-keys -t $W Enter; sleep 1.5')
    eq('STALE', c.do('yes', keep=True), 'the twin')
    after(r)
    eq([], [f for f in r.made() if f[0] == 'Z'])
    r.clear()
    eq('SENT', card(r, 'WEBP').do('yes'), 'an empty row in the prompt')


def k1_a_big_dialog():
    """246x75 full of text: what tmux takes in its arguments is not enough for the Yes, and never matters for the No."""
    row = 'Rozhodnuti cislo {}: zkrácený obsah karta neschválí, jen odmítne a řekne proč; příkaz zůstává v terminálu čekat. '
    for n in (50, 58):
        r = Rig('k1', w=246, h=75)
        r.add(DOC=[['Write', {'file_path': r.C + '/plan.md', 'content': ''.join((row.format(i) * 4)[:226] + '\n' for i in range(n))}]])
        c = card(r, 'DOC')
        eq(('perm', '-'), (c.kind.split()[0], c.kind.split()[6]))
        eq('SENT', c.do('no'), f'{n} rows')
        r.clear()
        assert not os.path.exists(r.C + '/plan.md')
        c = card(r, 'DOC')
        eq('SENT', c.do('yes'), f'{n} rows')
        time.sleep(.6)
        assert os.path.exists(r.C + '/plan.md')
        r.close()
    r = Rig('k1q', w=246, h=80)
    r.add(QUO=[bash('\n'.join(f"echo 'it'\\''s {i} #{{a}}, \"x\" & ~ $HOME \\\\ ' " + 'y' * 180 for i in range(58)) + f'\ntouch {r.D}/OKQ', 'Uvozovky')])
    c = card(r, 'QUO')
    before(r, '*source-file*', '$T send-keys -t $W Down; sleep .4')
    eq('FOCUS', c.do('yes', keep=True), 'an arrow right before the long check')
    after(r)
    r.k('Up')
    eq('SENT', c.do('yes'), 'every sign in it')
    time.sleep(1.5)
    eq(['OKQ'], r.made())


def k1_no_always_goes():
    """Cut off by a low pane, or too long for it: every kind can still be refused, and the No is told."""
    for w, h, scen, mode in ((100, 40, 'LONGW', 'default'), (45, 14, 'ASK1', 'default'), (45, 12, 'ASKM', 'default'), (45, 12, 'ASK3', 'default'), (100, 12, 'PLAN', 'plan')):
        r = Rig('kno', w=w, h=h, mode=mode)
        r.add(LONGW=[['Write', {'file_path': r.C + '/velky.py', 'content': '\n'.join(f'a{i} = {i}' for i in range(80)) + '\n'}]])
        c = card(r, scen)
        eq('no', c.kind.split()[0], scen)
        eq('STALE', c.do('yes', keep=True), scen)
        eq('SENT', c.do('no'), scen)
        r.quiet()
        assert not re.search(OPEN, r.scr()) and not os.path.exists(r.C + '/velky.py'), scen
        r.close()
    r = Rig('trust', trusted=False)
    r.wait('trust')
    r.quiet()
    c = Card(r)
    eq('none', c.kind.split()[0], 'Escape there ends Claude')
    assert c.do('no') != 'SENT' and 'trust' in r.scr()


def u3_arrow_right_before_the_key():
    r = Rig('u3')
    r.add(G=[bash(f'ls -la /etc/hosts > {r.D}/OKG\n1. Yes', 'nic')])
    for s in ('BASH', 'G'):
        c = card(r, s)
        before(r, '*if-shell*Enter*', '$T send-keys -t $W Down; sleep .5')
        eq('FOCUS', c.do('yes'), s)
        after(r)
        time.sleep(.6)
        eq(([], [], []), (r.made(), r.rules(), marks(r)), s)
        r.clear()


def u4_resize_is_no_answer():
    r = Rig('u4', child=True)
    c = card(r, 'BASH2')
    os.kill(r.pid, signal.SIGSTOP)
    try:
        before(r, '*capture-pane*', f'[ -e {r.R}/sent ] || {{ rmdir {r.R}/before.done; grep -q "if-shell.*Enter" {r.R}/tmux.log && {{ touch {r.R}/sent; $T resize-window -t $W -x 60 -y 40; }}; }}')
        got = c.do('yes')
        assert got in ('UNMOVED', 'MAYBE'), got
        after(r)
        assert os.path.exists(r.R + '/sent'), 'the pane was made narrower after the key'
        c.read()
        eq('ALREADY', c.do('yes', keep=True) if c.kind.startswith('perm') else 'ALREADY', 'the same dialog, wrapped another way')
        r.t('resize-window', '-t', f'={r.sess}:', '-x', '140', '-y', '40')
        time.sleep(.5)
        c.read()
        eq('perm', c.kind.split()[0])
        eq('ALREADY', c.do('yes', keep=True))
    finally:
        os.kill(r.pid, signal.SIGCONT)
    r.wait('Druhy')
    time.sleep(1)
    eq(['OK1'], r.made())


def u5_every_width():
    r = Rig('u5', w=200, h=60)
    for scen, kind in (('ASK1', 'one'), ('ASKM', 'many'), ('ASK3', 'one'), ('BASH', 'perm'), ('WRITE', 'perm')):
        r.t('resize-window', '-t', f'={r.sess}:', '-x', '200', '-y', '60')
        c, bad = card(r, scen), []
        for w in range(30, 202, 2):
            r.t('resize-window', '-t', f'={r.sess}:', '-x', str(w), '-y', '60')
            for _ in range(20):
                time.sleep(.1)
                if c.read().kind.split()[0] == kind:
                    break
            else:
                bad.append(w)
        eq([], bad, scen)
        r.clear()
    for w in (30, 34, 54, 58, 62, 100):
        r.t('resize-window', '-t', f'={r.sess}:', '-x', str(w), '-y', '60')
        r.quiet()
        c = card(r, 'ASK1')
        eq('SENT', c.do('text', 4, f'odpoved {w}'), w)
        assert f'odpoved {w}' in last(r), last(r)


def u6_long_own_answer():
    r = Rig('u6', w=45, h=30)
    for n in range(20, 200, 15):
        t, k = ('slovo ' * n).strip(), len(r.results())
        c = card(r, 'ASK1')
        got = c.do('text', 4, t)
        time.sleep(.8)
        eq(got == 'SENT', len(r.results()) > k, f'{len(t)} characters: {got}')
        assert got in ('SENT', 'TOOLONG'), got
        if n == 20:
            eq('SENT', got)
        if got == 'TOOLONG':
            assert 'Type something else' in r.scr(), 'nothing was typed'
            eq('SENT', c.do('opt', 1), 'and the question can still be answered')
        r.clear()
    eq('TOOLONG', got)
    # the pane shrinks after the text is in: said so, and no Enter
    c = card(r, 'ASK1')
    k = len(r.results())
    before(r, '*if-shell*paste-buffer*', '( sleep .05; $T resize-window -t $W -x 45 -y 16 ) & exec sleep 0')
    eq('TYPED', c.do('text', 4, 'slovo ' * 60))
    after(r)
    eq(k, len(r.results()))


def u7_backslash_at_the_end():
    r = Rig('u7')
    c = card(r, 'ASK1')
    for t in ('konec \\', 'C:\\tmp\\', 'mezera \\ '):
        eq('BADTEXT', c.do('text', 4, t, keep=True), t)
    eq(([], 0), (marks(r), len(r.results())))
    eq('SENT', c.do('text', 4, 'C:\\tmp a \\\ndruhy'))
    assert 'druhy' in last(r)


def u8_a_step_cut_off_before_its_key():
    r = Rig('u8')

    def cut(c, call=None, sig='TERM'):
        """The step of [c], its output closed or its shell killed in that tmux call (the first one once the mark is there)."""
        if call:
            before(r, call, f'ls -d {r.H}/.cache/claude-remote/answered/*-*/ >/dev/null 2>&1 || {{ rmdir {r.R}/before.done; exit; }}; kill -{sig} $(cat {r.R}/step); sleep .2')  # until it is reaped: a zombie still has its /proc
        a = dict(S=r.sess, ACT='yes', EV=c.ev, FP=c.fp, PN=c.pn, N='0', X='')
        p = subprocess.Popen(['bash', '-c', f'echo $$ > {r.R}/step\n' + dialog_script()], env={**r.env, **a}, stdin=subprocess.DEVNULL,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                             # as sshd starts it: under nohup these would come ignored, and bash cannot trap what is ignored
                             preexec_fn=lambda: [signal.signal(x, signal.SIG_DFL) for x in (signal.SIGHUP, signal.SIGINT)])
        if not call:
            p.stdout.close()
        p.wait(30)
        if call:
            assert os.path.exists(r.R + '/before.done'), 'it was cut off'
            after(r)
        time.sleep(.6)

    c = card(r, 'BASH')
    cut(c)
    eq(([], []), (r.made(), marks(r)), 'its output is closed')
    # the outer shell of crd's template traps nothing, and an INT ends such a shell only together with its child; crd ends the whole group
    for sig in ('TERM', 'HUP', 'PIPE') if os.environ.get('RIG_CRD') else ('TERM', 'HUP', 'INT', 'PIPE'):
        cut(c, '*capture-pane*', sig)
        eq(([], []), (r.made(), marks(r)), sig)
    eq('SENT', c.do('yes'), 'and it can still be answered')
    time.sleep(.6)
    eq(['OK1'], r.made())
    r.clear()
    # killed while the key goes: the mark stays
    c = card(r, 'BASH2')
    n = len(marks(r))
    cut(c, '*if-shell*Enter*')
    eq(n + 1, len(marks(r)))
    eq('ALREADY', c.do('yes'))


def kd1_a_message_half_written():
    r = Rig('kd1')
    for scen, kind in (('BASH', 'perm'), ('ASK1', 'one')):
        r.wait('❯')
        r.quiet()
        r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', 'SCEN=' + scen)
        r.quiet(.4)
        r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
        r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', 'pak jeste oprav testy')
        r.wait('Send or clear your message')
        time.sleep(1)
        c = Card(r)
        eq('draft', c.kind.split()[0], scen)
        for act in ('yes', 'no'):
            eq('STALE', c.do(act, keep=True), act)
        eq([], r.made())
        r.k('C-u')
        eq(kind, c.read().kind.split()[0], 'the message is gone')
        r.clear()
    eq('box', c.read().kind.split()[0])


def j1_a_long_name_over_the_input_box():
    """Claude writes the session's name into the upper rule of its input box; a long one leaves nothing of the rule."""
    for w in (45, 100):
        for name in ('oprava chatu', 'jmeno na pul sirky', 'priliš žluťoučký kůň ' * 7, '会话名称很长' * 9, 'a' * (w - 5), 'a' * (w - 6)):
            r = Rig(f'j1-{w}', w=w)
            r.wait('❯')
            r.quiet()
            r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', '/rename ' + name.strip())
            r.quiet(.4)
            r.k('Enter')
            x = r.quiet(1).split('\n')
            at = max(i for i, l in enumerate(x) if l.startswith('❯'))
            print('  rule: ' + repr(x[at - 1]), flush=True)
            assert ' ─' in x[at - 1], 'no name in the rule, the case shows nothing'
            c = Card(r)
            eq('box', c.kind.split()[0], 'before')
            for scen, act in (('BASH', 'yes'), ('WRITE', 'no')):
                c = card(r, scen)
                eq('perm', c.kind.split()[0])
                eq('SENT', c.do(act), act)
                r.quiet(1)
                eq('box', c.read().kind.split()[0], 'after ' + act)
            eq(['OK1'], r.made())
            for scen, kind in (('ASK1', 'one'), ('ASKM', 'many'), ('ASK3', 'one')):
                eq(kind, card(r, scen).kind.split()[0], scen)
                r.clear()
            r.add(NEXT=[bash(f'touch {r.D}/OK3', 'Dalsi')])
            r.go('NEXT')
            time.sleep(1)
            eq('SENT', reply(r, r.events()[-1]), 'from a notification')
            r.close()
    # drawn in a wide pane and made narrower than the name: the rule under it begins with the name, an empty row above it
    r = Rig('jn', w=120, h=50, extra='--name "' + 'dlouhe jmeno session ' * 3 + '"')
    for scen, kind in (('ASK1', 'one'), ('ASKM', 'many'), ('ASK3', 'one')):
        eq(kind, card(r, scen).kind.split()[0], scen)
        r.t('resize-window', '-t', f'={r.sess}:', '-x', '45', '-y', '50')
        r.quiet(1)
        last = r.scr().rstrip().split('\n')[-1]
        assert last.startswith(' ') and last.endswith(' ─'), last
        eq(kind, Card(r).kind.split()[0], scen + ' made narrower')
        r.clear()
        r.t('resize-window', '-t', f'={r.sess}:', '-x', '120', '-y', '50')
        r.quiet(1)
    r.close()


# ---- "Yes" from a notification (ReplyGuard.serverCommand): T1, U10. reply-*.sh are its commands, kept by ReplyServerCommandTest

def reply(r, ev):
    """What the notification of the event [ev] gets for its Yes."""
    f = (os.environ.get('RIG_REPLY') or HERE) + f'/reply-{ev[0]}.sh'
    s = open(f).read().replace('1234567890123', str(ev[1])).replace('claude-server-rig', r.sess)
    p = subprocess.run(['bash', '-c', s], env=r.env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
    got = [l[9:] for l in p.stdout.split('\n') if l.startswith('CR_REPLY ')][-1]
    print(f'   yes to {ev[0]} {ev[2][:40]!r} -> {got} {p.stderr[:200]}', flush=True)
    return got


def t1_yes_only_to_the_agent_that_asked():
    """The newest event names one agent, the screen may show the other one. Narrow panes have no `1 of 2`."""
    agent = lambda n, s: ['Agent', {'description': n, 'prompt': 'SCEN=' + s, 'subagent_type': 'general-purpose'}]
    refused = 0
    for w in (45, 54, 58, 100):
        for same in (False, True):
            r = Rig('t1', w=w)
            r.add(AG=[agent('prvni', 'WA'), agent('druhy', 'WB')], WA=[bash(f'touch {r.D}/PRVNI', 'Prvni prikaz')],
                  WB=[bash(f'touch {r.D}/DRUHY', 'Prvni prikaz' if same else 'Druhy prikaz')])
            r.go('AG')
            time.sleep(4)
            x = r.wait(OPEN)
            shown = 'Prvni' if 'PRVNI' in re.sub(r'[\s│]', '', dialog(x)) else 'Druhy'
            perms = [e for e in r.events() if e[0] == 'perm']
            eq(2, len(perms), 'both agents asked')
            got = reply(r, perms[-1])
            time.sleep(1)
            if same or shown not in perms[-1][2]:
                refused += 1
                assert got != 'SENT', f'{w} columns: a yes to {perms[-1][2]} on the dialog {shown}'
            if got != 'SENT':
                eq([], r.made())
            r.close()
    assert refused, 'never the other dialog on the screen: nothing was checked'


def u10_yes_before_the_next_hook():
    """Answered in the terminal; the next permission stands there and its hook has not written yet. (A question waits for its hook.)"""
    r = Rig('u10')
    r.add(NODESC=[['Bash', {'command': f'touch {r.D}/OK{i}'}] for i in (1, 2)],
          FILES=[['Write', {'file_path': f'{r.C}/{n}.txt', 'content': 'x\n'}] for n in ('prvni', 'OK2')])
    hook = r.H + '/.claude-remote/hook-ev.sh'
    body = open(hook).read()
    for s in ('BASH2', 'NODESC', 'FILES'):
        r.go(s)
        time.sleep(1)
        old = r.events()[-1]
        r.script(hook, body.replace('#!/bin/sh', '#!/bin/sh\nsleep 12', 1))
        r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
        r.wait('OK2[^│]*(\n.*)+' + OPEN, 10)
        r.quiet(.3)
        eq(old, r.events()[-1], 'the log still ends with the first dialog')
        made = r.made()
        assert reply(r, old) in ('STALE', 'UNPROVEN'), s
        eq(made, r.made(), s)
        for _ in range(60):
            time.sleep(.5)
            if r.events()[-1][0] in ('perm', 'ask') and r.events()[-1] != old:
                break
        eq('SENT', reply(r, r.events()[-1]), s + ': its own event')
        time.sleep(1)
        r.script(hook, body)
        r.clear()
        for f in r.made():
            os.remove(r.D + '/' + f)


def reply_to_each_tool():
    """A narrow pane wraps everything; a dialog that is on the screen as its event says still gets its yes (V6: one with a tab too)."""
    for w in (45, 100):
        r = Rig('tools', w=w, h=55)
        f = r.C + '/novy.py'
        r.add(LONG=[bash(f'touch {r.D}/OK2', 'Popis dlouhy na zalomeni, protoze ma hodne slov a "uvozovky", $HOME, `x` [z] | 日本 žluťoučký kůň … konec')],
              NODESC=[['Bash', {'command': f'touch {r.D}/OK3 && echo ' + 'slovo ' * 30 + 'konec'}]],
              LINES=[['Bash', {'command': f'for i in 1 2; do\n  touch {r.D}/M$i\ndone\n\necho konec'}]],
              NEW=[['Write', {'file_path': f, 'content': 'x = 1\n'}]], OVER=[['Write', {'file_path': f, 'content': 'x = 2\n'}]],
              FAR=[['Write', {'file_path': r.C + '/dlouhy-nazev-adresare-pro-zalomeni/dlouhy-nazev-adresare-pro-zalomeni/soubor s mezerou.txt', 'content': 'x\n'}]],
              PART=[['Read', {'file_path': '/etc/hostname', 'offset': 1, 'limit': 1}]],
              TAB=[['Bash', {'command': f"printf 'a\tb' \t > {r.D}/OK4 && printf 'c\t\td  e' >> {r.D}/OK4"}]], CUT=[['Bash', {'command': f'touch {r.D}/OK5; echo ' + 'slovo ' * 110}]],
              DOYOU=[ask(q('Do you want to deploy it?', 'Trik', [('Yes, deploy', 'ano'), ('No', 'ne')]))])
        for s, want in (('BASH', 'SENT'), ('LONG', 'SENT'), ('NODESC', 'SENT'), ('LINES', 'SENT'), ('NEW', 'SENT'), ('OVER', 'SENT'), ('FAR', 'SENT'), ('EDIT', 'SENT'),
                        ('READ1', 'SENT'), ('PART', 'SENT'), ('ASK1', 'SENT'), ('TAB', 'SENT'), ('DOYOU', 'SENT'), ('CUT', 'UNPROVEN'), ('WEB', 'UNPROVEN'), ('SEARCH', 'UNPROVEN')):
            r.go(s)
            time.sleep(1)
            eq(want, reply(r, r.events()[-1]), f'{s}, {w} columns')
            time.sleep(.5)
            r.clear()
        r.close()


def v1_a_path_after_cd():
    """Claude shows a path from the folder it stands in, and only Claude knows which one that is."""
    for w in (45, 100):
        r = Rig('v1', w=w)
        os.makedirs(r.C + '/sub/hloubeji')
        os.makedirs(r.H + '/vedle')
        r.add(CD=[bash('cd sub', 'Prejdi')], UP=[['Edit', {'file_path': r.C + '/a.txt', 'old_string': 'dva', 'new_string': 'DVA'}]],
              FAR=[['Write', {'file_path': r.H + '/vedle/v.txt', 'content': 'x\n'}]], DOWN=[['Write', {'file_path': r.C + '/sub/hloubeji/n.txt', 'content': 'x\n'}]],
              HERE=[['Write', {'file_path': r.C + '/sub/n.txt', 'content': 'x\n'}]], OTHER=[['Write', {'file_path': r.C + '/sub/jiny.txt', 'content': 'x\n'}]])
        r.go('CD', OPEN + '|hotovo')
        r.clear()
        for s, path in (('UP', '../a.txt'), ('FAR', '../../vedle/v.txt'), ('DOWN', 'hloubeji/n.txt'), ('HERE', 'n.txt')):
            r.go(s)
            time.sleep(1)
            assert re.search(r'^ ' + re.escape(path) + ' *$', r.scr(), re.M), dialog(r.scr())
            eq('SENT', reply(r, r.events()[-1]), f'{path}, {w} columns')
            time.sleep(.5)
            r.clear()
        for f in (r.H + '/vedle/v.txt', r.C + '/sub/hloubeji/n.txt', r.C + '/sub/n.txt'):
            assert os.path.exists(f), f
        r.go('OTHER')
        time.sleep(1)
        eq('STALE', reply(r, ('perm', r.events()[-1][1], '')) if swap(r, 'Write: ' + r.C + '/sub/n.txt') else '', 'the path of another file')
        r.close()


def swap(r, text):
    """The newest event says [text] instead."""
    p = r.H + '/.cache/claude-remote/events'
    L = open(p).read().rstrip('\n').split('\n')
    f = L[-1].split()
    f[5] = base64.b64encode(text.encode()).decode()
    open(p, 'w').write('\n'.join(L[:-1] + [' '.join(f)]) + '\n')
    return True


def w1_two_agents_files_of_one_name():
    """The path on the screen is the end of the other one's path as well, and a narrow pane has no `1 of 2`."""
    agent = lambda n, s: ['Agent', {'description': n, 'prompt': 'SCEN=' + s, 'subagent_type': 'general-purpose'}]
    other = 0
    for w in (45, 50, 54, 100):
        for a, b in (('/package.json', '/sub/package.json'), ('/src/index.ts', '/packages/a/src/index.ts'), ('/jedna.txt', '/sub/dva.txt')):
            r = Rig('w1', w=w, h=45)
            r.add(AG=[agent('prvni', 'WA'), agent('druhy', 'WB')], WA=[['Write', {'file_path': r.C + a, 'content': 'KOREN\n'}]],
                  WB=[['Write', {'file_path': r.C + b, 'content': 'PODSLOZKA\n'}]])
            r.go('AG')
            time.sleep(4)
            perms = [e for e in r.events() if e[0] == 'perm']
            eq(2, len(perms), 'both agents asked')
            got = reply(r, perms[-1])
            time.sleep(1)
            made = [f for f in (a, b) if os.path.exists(r.C + f)]
            shown = a if 'KOREN' in r.scr() else b
            print(f'  {w} {perms[-1][2]} -> {got} {made}', flush=True)
            assert all(perms[-1][2] == 'Write: ' + r.C + f for f in made), 'the yes wrote the file of the other agent'
            if a.rsplit('/')[-1] == b.rsplit('/')[-1]:
                other += 1
                # STALE: the `stop bg` of the main conversation, some 3 ms away, was written last
                assert got in ('QUEUED', 'STALE') and not made, (got, made)
            r.close()
    assert other


def x1_an_agent_that_compacts_its_context():
    """Its SessionStart hook (`source=compact`) comes between the questions of two agents and is no beginning of a turn."""
    agent = lambda n, s: ['Agent', {'description': n, 'prompt': 'SCEN=' + s, 'subagent_type': 'general-purpose'}]
    write = lambda r, f: ['Write', {'file_path': r.C + f, 'content': 'OBSAH\n'}]
    for w in (45, 60):
        r = Rig('x1', w=w, h=60)
        r.add(WA=[write(r, '/package.json')], UB=[bash('sleep 8', 'Cekej')], COMPACTED=[write(r, '/sub/package.json')], AG=[agent('a', 'WA'), agent('b', 'UB')])
        r.go('AG')
        for _ in range(40):
            perms = [e for e in r.events() if e[0] == 'perm']
            if len(perms) > 1:
                break
            time.sleep(1)
        time.sleep(1)
        assert any(e[0] == 'start' and 'compact' in e[2] for e in r.events()), 'nothing was compacted, the case shows nothing'
        eq(2, len(perms))
        eq('QUEUED', reply(r, perms[-1]), f'{w} columns')
        time.sleep(1)
        assert not os.path.exists(r.C + '/package.json') and not os.path.exists(r.C + '/sub/package.json')
        r.close()


def v2_one_agent_the_same_file_twice():
    """Its second edit says what the first one said; the header with room for `1 of 2` and without it tells that no other waits."""
    for w, want in ((100, 'SENT'), (62, 'SENT'), (45, 'QUEUED')):
        r = Rig('v2', w=w)
        r.add(AG=[['Agent', {'description': 'uprav', 'prompt': 'SCEN=E', 'subagent_type': 'general-purpose'}]],
              E=[['Edit', {'file_path': r.C + '/a.txt', 'old_string': a, 'new_string': a.upper()}] for a in ('jedna', 'tri')])
        r.go('AG')
        time.sleep(3)
        perms = lambda: [e for e in r.events() if e[0] == 'perm']
        assert 'JEDNA' in r.scr()
        eq('SENT', reply(r, perms()[-1]), f'the first one, {w} columns')
        r.wait('TRI')
        time.sleep(1.5)
        r.quiet()
        eq(2, len(perms()))
        eq(perms()[0][2], perms()[1][2], 'the events say the same')
        eq(want, reply(r, perms()[-1]), f'the second one, {w} columns')
        r.close()


def v4_twins_right_before_the_yes_of_a_notification():
    """Answered in the terminal: the next dialog says the same in its event (one description, one file), so only its hook, 0.3 s
    later, or its rows, in the tmux call of the Enter, tell it from the one the notification was about."""
    cd = lambda a: ['Edit', {'file_path': '@/a.txt', 'old_string': a, 'new_string': a.upper() + 'X'}]
    for name, a, b, seen in (('popis', bash('touch @/OK1', 'Spust testy'), bash('touch @/OK2', 'Spust testy'), 'OK2'), ('soubor', cd('jedna'), cd('tri'), 'TRIX')):
        for call, left in (('*capture-pane*', 0), ('*if-shell*Enter*', 0)):
            r = Rig('v4')
            r.add(X=json.loads(json.dumps([a, b]).replace('@', r.D if name == 'popis' else r.C)))
            r.go('X')
            time.sleep(1)
            old = r.events()[-1]
            # the terminal's Enter goes right before that call of the command; the next dialog stands there when it runs
            before(r, call, f'$T send-keys -t $W Enter; for i in $(seq 200); do $T capture-pane -p -t $W | grep -q {seen} && break; sleep .02; done')
            got = reply(r, old)
            after(r)
            assert got in ('STALE', 'UNPROVEN'), f'{name} before {call}: {got}'
            time.sleep(1)
            assert seen in r.scr(), 'the second one still waits'
            assert not os.path.exists(r.D + '/OK2') and 'TRIX' not in open(r.C + '/a.txt').read()
            r.close()


def v4_arrow_right_before_the_yes_of_a_notification():
    r = Rig('v4a')
    for scen in ('BASH', 'ASK1'):
        r.go(scen)
        time.sleep(1)
        before(r, '*if-shell*Enter*', '$T send-keys -t $W Down; sleep .3')
        eq('STALE', reply(r, r.events()[-1]), scen)
        after(r)
        time.sleep(.6)
        eq(([], []), (r.made(), r.rules()))
        assert re.search(OPEN, r.scr())
        r.clear()
    r.go('BASH')
    time.sleep(1)
    r.t('copy-mode', '-t', f'={r.sess}:')
    assert reply(r, r.events()[-1]) != 'SENT', 'copy mode takes the Enter'
    r.t('send-keys', '-t', f'={r.sess}:', '-X', 'cancel')
    eq('SENT', reply(r, r.events()[-1]))


# ---- a free text from a notification, the watch or the Velín (ReplyGuard.serverCommand): reply-text.sh, reply-answer.sh

def say(r, text, ev=None, voice=None):
    """`text` for the session as it is, as the typed answer to the question of the event `ev`, or as the voice assistant's message with the id `voice`."""
    f = (os.environ.get('RIG_REPLY') or HERE) + ('/reply-answer.sh' if ev else '/reply-voice.sh' if voice else '/reply-text.sh')
    s = open(f).read().replace('rig-1', voice or '').replace('1234567890123', str(ev[1]) if ev else '').replace('claude-server-rig', r.sess).replace("'TEXT OF THE USER'", shlex.quote(text))
    t0 = time.time()
    p = subprocess.run(['bash', '-c', s], env=r.env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
    got = [l[9:] for l in p.stdout.split('\n') if l.startswith('CR_REPLY ')][-1]
    got = re.sub(r'(?<=^SENT) \d+$', '', got)
    print(f'   text {text[:30]!r} -> {got} {int((time.time() - t0) * 1000)} ms {p.stderr[:200]}', flush=True)
    eq('', r.t('list-buffers'), 'a buffer left behind')
    return got


def claimed(r, voice):
    return os.path.isdir(r.H + '/.claude-remote/voice/sends/' + voice)


def heard(r, text):
    """Did the text reach the conversation, as a message or into the queue?"""
    for _ in range(40):
        if text.strip() in '\n'.join(r.prompts()):
            return True
        time.sleep(.1)
    return False


def late_hook(r):
    """From now on the event of a permission is written 6 s after its dialog was drawn."""
    hook = r.H + '/.claude-remote/hook-ev.sh'
    r.script(hook, open(hook).read().replace('#!/bin/sh', '#!/bin/sh\n[ "$1" = perm ] && sleep 6', 1))


def begun(name, **k):
    r = Rig(name, **k)
    r.wait('❯')
    r.quiet(1.2)
    r.k('-l', 'ahoj')
    r.k('Enter')
    r.quiet(1)
    return r


def w2_a_text_never_answers_a_dialog():
    r = begun('w2')
    late_hook(r)
    for text in ('1', '2', 'pokracuj prosim'):
        r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', 'SCEN=BASH')
        r.quiet(.4)
        r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
        r.wait(OPEN)
        eq('work', r.events()[-1][0], 'the log knows of no dialog')
        eq('NOBOX', say(r, text))
        time.sleep(1)
        eq(([], []), (r.made(), r.rules()), text)
        time.sleep(6)
        r.clear()
    # around the moment the dialog comes
    said = {}
    for text in ('1', 'pokracuj'):
        for ms in range(40, 640, 60):
            r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', 'SCEN=BASH')
            r.quiet(.4)
            r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
            time.sleep(ms / 1000)
            got = say(r, text)
            said[got] = said.get(got, 0) + 1
            time.sleep(1.2)
            eq(([], []), (r.made(), r.rules()), f'{text} {ms} ms')
            time.sleep(6)
            for _ in range(3):
                r.k('C-u')
                r.clear()
    print('  ', said, flush=True)


def w2_a_spoken_text_never_answers_a_dialog():
    """The voice assistant's message wants an idle session; here the log says so all the time, also with a dialog on the screen."""
    r = begun('w2v')
    r.wait('hotovo')
    r.quiet()
    hook = r.H + '/.claude-remote/hook-ev.sh'
    r.script(hook, open(hook).read().replace('#!/bin/sh', '#!/bin/sh\ncase "$1" in work|perm) exit 0;; esac', 1))
    said, n = {}, 0
    for text in ('1', 'ano'):
        for ms in [2500, *range(40, 640, 60)]:
            n += 1
            r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', 'SCEN=BASH')
            r.quiet(.4)
            r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
            time.sleep(ms / 1000)
            eq('stop', r.events()[-1][0], 'the log knows of nothing')
            got = say(r, text, voice=f'v{n}')
            said[got] = said.get(got, 0) + 1
            assert got == 'NOBOX' or ms != 2500, 'the dialog stands there'
            eq(got in ('SENT', 'STALE_TYPED'), claimed(r, f'v{n}'), got)
            time.sleep(1.2)
            eq(([], []), (r.made(), r.rules()), f'{text} {ms} ms')
            for _ in range(3):
                r.k('C-u')
                r.clear()
    print('  ', said, flush=True)


def w3_a_text_arrives():
    """What Claude takes from a keyboard it takes from here too, and what is refused was not typed."""
    for w, h in ((100, 40), (45, 12)):
        r = begun('w3', w=w, h=h)
        for text in ('pokracuj prosim', '1', '?', 'přidej „test“ 🙂 a -x;', '--help', '-n', '@a.txt co to je', 'a\nb\nc', '\n'.join(f'radek {i}' for i in range(9)),
                     ('slovo ' * 110).strip(), ('slovo ' * 1500).strip()):
            eq('SENT', say(r, text), text[:30])
            assert heard(r, text), text[:30]
            r.quiet(.6)
        eq('SENT', say(r, '/context'))
        assert heard(r, '<command-name>/context'), 'the command ran'
        r.quiet()
        eq('SENT', say(r, '!echo ahoj$((1+1))'))
        assert heard(r, '<bash-stdout>ahoj2'), 'shell mode'
        r.quiet()
        r.k('-l', 'rozepsano ')
        eq('SENT', say(r, 'pridano'))
        assert heard(r, 'rozepsano pridano')
        r.quiet()
        r.k('!')
        r.k('-l', 'echo k')
        eq('SENT', say(r, 'onec'))
        assert heard(r, '<bash-stdout>konec')
        r.quiet()
        r.k('-l', 'x' * 600)
        eq('SENT', say(r, 'zaver'))
        assert heard(r, 'xxzaver'), 'a draft taller than the box'
        r.quiet()
        r.t('copy-mode', '-t', f'={r.sess}:')
        eq('NOBOX', say(r, 'v kopirovani'))
        r.t('send-keys', '-t', f'={r.sess}:', '-X', 'cancel')
        r.k('C-o')
        eq('NOBOX', say(r, 'v prepisu'))
        r.k('C-o')
        r.quiet()
        assert not heard(r, 'v prepisu') and not heard(r, 'v kopirovani')
        r.add(SLEEP=[bash('sleep 5', 'Spi')])
        r.k('-l', 'SCEN=SLEEP')
        r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
        r.wait('Spi')
        eq('SENT', say(r, 'do fronty'), 'while Claude works')
        assert heard(r, 'do fronty')
        r.quiet(6)
        eq('SENT', say(r, '/rename Projekt s hodne dlouhym nazvem na radek'))
        r.quiet(1)
        r.k('-l', 'y' * 600)
        eq('SENT', say(r, 'konec'))
        assert heard(r, 'yykonec'), 'the same with the name of the session in the rule'
        r.close()


def w3_a_spoken_text_arrives_once():
    r = begun('w3v')
    for i, text in enumerate(('co je noveho', 'přidej „test“ 🙂;', 'a\nb', ('slovo ' * 700).strip())):
        r.quiet(.8)
        r.k('-l', 'rozepsano')
        eq('DRAFT', say(r, text, voice=f'v{i}'))
        r.k('C-u')
        r.k('C-o')
        eq('NOBOX', say(r, text, voice=f'v{i}'))
        r.k('C-o')
        eq(False, claimed(r, f'v{i}'), 'refused before the first key')
        eq('SENT', say(r, text, voice=f'v{i}'), text[:30])
        assert heard(r, text), text[:30]
        n = '\n'.join(r.prompts()).count(text)
        eq('CLAIMED', say(r, text, voice=f'v{i}'))
        time.sleep(1)
        eq(n, '\n'.join(r.prompts()).count(text), 'typed twice')


def w5_a_text_to_a_claude_held_up():
    """An Enter that Claude reads together with the text becomes a part of it: the script waits until the text is seen."""
    r = begun('w5', child=True)
    n = 0
    for d in (.15, .25, .35, .6, 1):
        for text in ('kratka', 'dlouha' + ' slovo' * 25, 'radky\ndruhy', 'velka' + ' slovo' * 400):
            for voice in (True, False):
                n += 1
                r.quiet(.8)
                before(r, '*load-buffer*', f'kill -STOP {r.pid}; ( sleep {d}; kill -CONT {r.pid} ) >/dev/null 2>&1 &')
                eq('SENT', say(r, f'z{n}k {text}', voice=f'v{n}' if voice else None), f'{d} s')
                time.sleep(d)
                after(r)
                assert heard(r, f'z{n}k '), f'{d} s: a draft'


def w6_a_text_that_is_gone_is_not_said_to_stand_there():
    """A question swallows a text pasted while Claude stood still. `STALE_TYPED` is the word for a text that is to be seen, also for one too long for its place."""
    r = begun('w6', child=True)
    hook = r.H + '/.claude-remote/hook-ev.sh'
    r.script(hook, open(hook).read().replace('#!/bin/sh', '#!/bin/sh\ncase "$1" in ask*) exit 0;; esac', 1))
    said = {}
    for i, d in enumerate((1.8, 2.2, 1, 2.2, 1.8, 2.2)):
        voice = f'g{i}' if i > 3 else None
        if i == 4:  # the voice assistant wants an idle session
            r.k('-l', 'ahoj')
            r.k('Enter')
            r.quiet(1)
            eq('stop', r.events()[-1][0])
            r.script(hook, open(hook).read().replace('case "$1" in ask*)', 'case "$1" in ask*|work)', 1))
        text = f'z{i}k diktat'
        r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', 'SCEN=ASK1')
        r.quiet(.4)
        r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
        time.sleep(.35)
        before(r, '*load-buffer*', f'kill -STOP {r.pid}; ( sleep {d}; kill -CONT {r.pid} ) >/dev/null 2>&1 &')
        got = say(r, text, voice=voice)
        time.sleep(1)
        after(r)
        there = text in r.scr()
        said[got, there] = said.get((got, there), 0) + 1
        assert got != 'STALE_TYPED' or there, r.scr()
        if voice:
            eq(got in ('SENT', 'SENDING', 'STALE_TYPED'), claimed(r, voice), got)
        for _ in range(3):
            r.clear()
            r.k('C-u')
    print('  ', said, flush=True)
    assert ('SENDING', False) in said, 'no text was swallowed: other times are needed'
    r.close()
    # the question is answered in the terminal right before the paste
    r = begun('w6a', child=True)
    r.go('ASK1')
    time.sleep(.6)
    asked = r.events()[-1]
    r.script(r.H + '/.claude-remote/hook-ev.sh', '#!/bin/sh\n')
    before(r, '*load-buffer*', f'kill -STOP {r.pid}; ( sleep .6; kill -CONT {r.pid} ) >/dev/null 2>&1 &\n{TMUX} -S {SOCK} send-keys -t ={r.sess}: Enter; sleep .1')
    eq('SENDING', say(r, 'fialova', asked))
    after(r)
    r.quiet()
    assert 'fialova' not in r.scr() + str(r.results()), 'it stands nowhere'
    r.close()
    r = begun('w6l', w=45, h=20)
    r.go('ASK1')
    time.sleep(.6)
    eq('STALE_TYPED', say(r, ('slovo ' * 130).strip(), r.events()[-1]), 'a long answer without its first rows')
    assert re.search('slovo\n ↑ [0-9]+ more line', r.scr()), r.scr()


def w4_a_typed_answer():
    for w, h in ((100, 40), (45, 14)):
        r = begun('w4', w=w, h=h)
        for text in ('fialova barva', '2', '2 kusy', 'a\nb'):
            r.go('ASK1')
            time.sleep(.6)
            eq('SENT', say(r, text, r.events()[-1]), text)
            time.sleep(.6)
            assert json.dumps(text)[1:-1] in json.dumps(r.results()[-1], ensure_ascii=False).replace('\\\\', '\\'), r.results()[-1]
        r.go('ASK3')
        time.sleep(.6)
        eq('SENT', say(r, 'fialova', r.events()[-1]))
        r.wait('Ktere platformy')
        r.clear()
        # the question is answered, a permission stands there and its hook has not written
        late_hook(r)
        r.go('ASK1')
        time.sleep(.6)
        asked = r.events()[-1]
        r.clear()
        r.t('send-keys', '-t', f'={r.sess}:', '-l', '--', 'SCEN=BASH')
        r.quiet(.4)
        r.t('send-keys', '-t', f'={r.sess}:', 'Enter')
        r.wait(OPEN)
        assert say(r, '1', asked) in ('STALE', 'NOBOX')
        time.sleep(1)
        eq(([], []), (r.made(), r.rules()))
        r.close()
    # a question taller than the pane: its header is cut off, before the paste or by it
    tall = ask(q('Kam ma aplikace ukladat nastaveni klavesovych zkratek?', 'Uloziste', [
        ('Ulozit do souboru (doporuceno)', 'Jednoducha zmena, nastaveni zustane na tomto zarizeni a nic se neposila na server.'),
        ('Ulozit na server', 'Nastaveni uvidi vsechna zarizeni, potrebuje ale migraci a novou verzi na vsech klientech.'),
        ('Oboji se slucovanim', 'Nejvic prace, resi vypadky spojeni; hrozi konflikty, ktere musi nekdo rozhodnout.'),
        ('Zatim nic nemenit', 'Necha soucasny stav a vrati se k tomu az po vydani verze.')]))
    for w, h in ((45, 20), (50, 20), (60, 18)):
        r = begun('w4', w=w, h=h)
        r.add(TALL=[tall])
        # the log keeps saying that the question is open: only the look at the screen is left
        hook = r.H + '/.claude-remote/hook-ev.sh'
        r.script(hook, open(hook).read().replace('#!/bin/sh', '#!/bin/sh\ncase "$1" in ask*) ;; *) exit 0;; esac', 1))
        for text in ('jen na server a bez migrace', '2'):
            n = len(r.results())
            r.go('TALL')
            time.sleep(.6)
            print('  ', w, h, 'header' if re.search('^  Ask', r.scr(), re.M) else 'no header', flush=True)
            eq('SENT', say(r, text, r.events()[-1]), f'{w}x{h} {text}')
            time.sleep(.6)
            eq(n + 1, len(r.results()))
            assert text in str(r.results()[-1]), r.results()[-1]
        r.go('TALL')
        time.sleep(.6)
        asked = r.events()[-1]
        r.clear()
        for scen in ('BASH', 'BIG', 'EDIT'):
            r.go(scen)
            for text in ('1', 'jen na server'):
                eq(asked, r.events()[-1])
                eq('NOBOX', say(r, text, asked), f'{w}x{h} {scen}')
            time.sleep(1)
            eq(([], []), (r.made(), r.rules()))
            eq('jedna\ndva\ntri\n', open(r.C + '/a.txt').read())
            assert not [f for f in os.listdir(r.D) if re.fullmatch(r'v\d+', f)], 'the tall command ran'
            r.clear()
        r.close()


CASES = [f for n, f in list(globals().items()) if callable(f) and getattr(f, '__module__', '') == '__main__' and n not in
         ('card', 'eq', 'marks', 'both', 'before', 'after', 'last', 'reply', 'swap', 'say', 'claimed', 'heard', 'late_hook', 'begun')]

if __name__ == '__main__':
    print('claude', claude(), '| work dir', BASE, flush=True)
    names, bad = sys.argv[1:], []
    for f in CASES:
        if names and f.__name__ not in names:
            continue
        print('=====', f.__name__, flush=True)
        try:
            f()
            print('  ok', flush=True)
        except Exception:
            traceback.print_exc(file=sys.stdout)
            bad.append(f.__name__)
        for r in LIVE[:]:
            r.close()
    print('FAILED ' + ' '.join(bad) if bad else 'ALL OK')
    sys.exit(bool(bad))
