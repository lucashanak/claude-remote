"""Stands in for Claude Code in a pane: draws recorded dialogs and reacts to keys as 2.1.358 does (measured with tools/dialog-rig).

tui.py <keys log> <events file or -> <deaf|-> <screen>…   screen = <fixture>[=<hook event line>]
The recorded screens are drawn one after another (`<fixture>-45.ansi` in a pane that narrow, when there is one); a counter above them
moves all the time, as Claude's own screen does.
"""
import os, re, select, sys, termios, time, tty

log, events, deaf, screens = sys.argv[1], sys.argv[2], sys.argv[3] == 'deaf', sys.argv[4:]
plain = lambda s: re.sub('\x1b\\[[0-9;]*m', '', s)
rows, at, count, narrow = [], -1, 0, False


def say(what):
    with open(log, 'a') as f:
        f.write(what.replace('\n', '\\n') + '\n')


def load():
    global rows, narrow
    narrow = os.get_terminal_size(0).columns <= 45
    name = screens[at].partition('=')[0] if at < len(screens) else os.path.dirname(screens[0].partition('=')[0]) + '/box.ansi'
    small = name[:-5] + '-45.ansi'
    rows = open(small if narrow and os.path.exists(small) else name).read().split('\n')[1:]


def go(n=None):
    global at
    at = at + 1 if n is None else n
    load()
    event = screens[at].partition('=')[2] if at < len(screens) else ''
    if event and events != '-':
        with open(events, 'a') as f:
            f.write(event + '\n')


def options():
    """Rows the pointer can stand on, in order: (row, number or the button's name)."""
    out = []
    for i, r in enumerate(rows):
        m = re.match(r' {1,3}[❯ ] (?:(\d+)\. | {3}(Submit|Next)$)', plain(r).rstrip())
        if m and (m[2] or int(m[1]) == 1 or out):
            if m[1] == '1':
                out = []
            out.append((i, m[1] or m[2]))
    return out


def focus():
    o = options()
    return next((k for k, (i, _) in enumerate(o) if '❯' in plain(rows[i])), None), o


def move(d):
    k, o = focus()
    if k is None:
        return
    a, b = o[k][0], o[(k + d) % len(o)][0]
    rows[a] = rows[a].replace('❯', ' ', 1)
    # the pointer's column is the same in all of them: two before the number, five before a button's word
    t = plain(rows[b])
    col = re.match(r' *', t).end() - (5 if t.strip() in ('Submit', 'Next') else 2)
    rows[b] = t[:col] + '❯' + t[col + 1:]


def draw():
    if narrow != (os.get_terminal_size(0).columns <= 45):
        load()
    # a dialog cut off at the top fills the pane
    head = [f'● hotovo {count}', '', '─' * 60, f'  bezi {count} s', ''] if plain(rows[0])[:1] in '─▔' else []
    sys.stdout.write('\x1b[H\x1b[2J\x1b[?25l' + '\r\n'.join(head + rows).rstrip('\r\n') + '\x1b[0m')
    sys.stdout.flush()


def key(k):
    f, o = focus()
    here = o[f][1] if f is not None else None
    if k == '\x1b':
        say('Escape')
        deaf or go(len(screens))
    elif k in ('\x1b[A', '\x1bOA', '\x1b[B', '\x1bOB'):
        say('Up' if k[-1] == 'A' else 'Down')
        deaf or move(-1 if k[-1] == 'A' else 1)
    elif k == '\r':
        say(f'Enter {here}')
        deaf or go()
    elif k == ' ':
        say(f'Space {here}')
        if not deaf and here:
            i = o[f][0]
            rows[i] = rows[i].replace('[ ]', '[X]', 1).replace('[✔]', '[ ]', 1).replace('[X]', '[✔]', 1)
    elif k.startswith('\x1b[200~'):
        text = k[6:].partition('\x1b[201~')[0].replace('\r', '\n')
        say(f'Paste {here} {text}')
        if not deaf and here:
            i = o[f][0]
            rows[i] = plain(rows[i]).replace('Type something else', text.split('\n')[0])
    else:
        for c in k:
            say(f'Typed {c}')
            if not deaf and c.isdigit():
                go()


old = termios.tcgetattr(0)
tty.setraw(0)
sys.stdout.write('\x1b[?2004h')
go()
try:
    while True:
        draw()
        if select.select([0], [], [], .15)[0]:
            got = os.read(0, 65536).decode('utf8', 'replace')
            for k in re.findall('\x1b\\[200~.*?\x1b\\[201~|\x1b[\\[O][A-Z]|[\\s\\S]', got, re.S):
                key(k)
        else:
            count += 1
finally:
    termios.tcsetattr(0, termios.TCSADRAIN, old)
