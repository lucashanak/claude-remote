"""A real Claude Code in a private tmux server and HOME, talking to mock.py instead of the API. See README.md."""
import atexit, base64, gzip, json, os, re, shutil, signal, socket, subprocess, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
KT = REPO + '/shared/src/commonMain/kotlin/com/clauderemote/session/service/'
BASE = os.environ.get('RIG_DIR') or tempfile.mkdtemp(prefix='dlgrig-')
KEY = 'sk-ant-api03-fakefakefakefakefakefakefakefakefakefake-AAAA'
TMUX = shutil.which('tmux')
SOCK = f'{BASE}/sock{os.getpid()}'


def claude():
    """RIG_CLAUDE, else the newest installed version."""
    v = os.path.expanduser('~/.local/share/claude/versions')
    return os.environ.get('RIG_CLAUDE') or v + '/' + max(os.listdir(v), key=lambda n: [int(x) for x in n.split('.')])


def raw_string(path, name):
    """The body of `val name … = sh(\"\"\"…\"\"\"…` or `…\"\"\"….trimIndent()` in a Kotlin file, with § as $."""
    src = open(path).read()
    body = re.search(r'val ' + name + r'\b[^"]*"""\n(.*?)\n[ ]*"""', src, re.S).group(1)
    ind = min(len(l) - len(l.lstrip()) for l in body.split('\n') if l.strip())
    return '\n'.join(l[ind:] for l in body.split('\n')).replace('§', '$')


def hook_script():
    s = raw_string(KT + 'HookCommands.kt', 'HOOK_EV_SCRIPT')
    return s.replace('$SCRIPT_VERSION', '1').replace('$EVENTS_MAX_BYTES', str(20 << 20))


def dialog_script():
    p, crd = os.environ.get('RIG_SCRIPT'), os.environ.get('RIG_CRD')
    if crd:  # the templates of crd say the same lines; what crd writes before them comes from the parameters of a step
        common, read, step = (open(f'{crd}/{f}.sh').read() for f in ('common', 'read', 'step'))
        return (f'export CRD_OP=rig; CR_SOCK={SOCK}; CR_NAME=$S; CR_EV=$EV; CR_PANE=$PN; CR_FP=$FP; CR_ACT=$ACT; CR_N=$N; CR_TEXT=$X\n'
                f'if [ "$ACT" = read ]; then\n{common}{read}else\n{common}{step}fi\n')
    return open(p).read() if p else raw_string(KT + 'DialogScript.kt', 'BODY')


def q(text, header, opts, multi=False):
    return {'question': text, 'header': header, 'multiSelect': multi, 'options': [dict(label=l, description=d) for l, d in opts]}


Q1 = q('Jakou barvu ma mit tlacitko?', 'Barva', [('Cervena', 'Tepla'), ('Modra', 'Klidna'), ('Zelena', 'Svezi')])
Q2 = q('Ktere platformy testovat?', 'Platformy', [('Android', 'Telefon'), ('Desktop', 'Mac i Linux'), ('Wear', 'Hodinky')], True)
Q3 = q('Kdy to vydat?', 'Termin', [('Dnes', 'Hned'), ('Zitra', 'Rano')])


def bash(cmd, desc='Popis'):
    return ['Bash', {'command': cmd, 'description': desc}]


def ask(*qs):
    return ['AskUserQuestion', {'questions': list(qs)}]


LIVE = []
OPEN = 'esc (to )?(cancel|…)|One-time .*…'  # the footer of a dialog, cut off in a narrow pane


class Rig:
    def __init__(s, name, mode='default', w=100, h=40, trusted=True, extra='', child=False):
        """child = Claude under a shell (tmux wakes a stopped pane process at once, but not its child)."""
        LIVE.append(s)
        s.name = name
        s.R = f'{BASE}/r/{name}-{int(time.time() * 1000)}'
        s.H, s.D = s.R + '/h', s.R + '/d'
        s.C = s.H + '/proj'
        s.procs, s.pid = [], 0
        for d in (s.C, s.D, s.H + '/.claude', s.R + '/x', s.R + '/bin', s.H + '/.claude-remote'):
            os.makedirs(d, mode=0o700)
        with socket.socket() as k:
            k.bind(('127.0.0.1', 0))
            port = k.getsockname()[1]
        s.scen = {
            'BASH': [bash(f'touch {s.D}/OK1 && ls -la /etc/hosts', 'Vytvor soubor')],
            'BASH2': [bash(f'touch {s.D}/OK1', 'Prvni'), bash(f'touch {s.D}/OK2', 'Druhy')],
            'BIG': [bash('\n'.join(f'touch {s.D}/v{i}' for i in range(60)), 'Dlouhy prikaz')],
            'WRITE': [['Write', {'file_path': s.C + '/novy.txt', 'content': 'ahoj\nsvete\n'}]],
            'EDIT': [['Edit', {'file_path': s.C + '/a.txt', 'old_string': 'dva', 'new_string': 'DVA'}]],
            'WEB': [['WebFetch', {'url': 'https://example.com/x', 'prompt': 'co tam je'}]],
            'WEB2': [['WebFetch', {'url': f'https://example.{d}/x', 'prompt': 'co tam je'}] for d in ('com', 'org')],
            'SEARCH': [['WebSearch', {'query': 'neco'}]],
            'READ1': [['Read', {'file_path': '/etc/hostname'}]],
            'READ2': [['Read', {'file_path': p}] for p in ('/etc/os-release', '/etc/hostname')],
            'READ3': [['Read', {'file_path': p}] for p in ('/etc/os-release', '/etc/hostname', '/etc/issue')],
            'WEBASK': [['WebFetch', {'url': 'https://example.com/x', 'prompt': 'co tam je'}], ask(Q1)],
            'SAME': [bash(f'date +%s%N >> {s.D}/S1', 'Totez')] * 2,
            'ASK1': [ask(Q1)],
            'ASKM': [ask(Q2)],
            'ASK3': [ask(Q1, Q2, Q3)],
            'ASK2S': [ask(Q1, Q3)],
            'ASK1BASH': [ask(Q1), bash(f'touch {s.D}/OK2', 'Po otazce')],
            'ASKYES': [ask(q('Do you want to proceed?', 'Trik', [('Yes', 'ano'), ('No', 'ne')]))],
            'EPLAN': [['EnterPlanMode', {}]],
            'PLAN': 'PLAN',
        }
        s.dump()
        open(s.C + '/a.txt', 'w').write('jedna\ndva\ntri\n')
        s.env = dict(HOME=s.H, CLAUDE_CONFIG_DIR=s.H + '/.claude', ANTHROPIC_API_KEY=KEY, ANTHROPIC_BASE_URL=f'http://127.0.0.1:{port}',
                     CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC='1', DISABLE_AUTOUPDATER='1', DISABLE_TELEMETRY='1',
                     HTTPS_PROXY='http://127.0.0.1:9', HTTP_PROXY='http://127.0.0.1:9', NO_PROXY='127.0.0.1,localhost',
                     TERM='xterm-256color', LANG='C.UTF-8', PATH=f'{s.R}/bin:/usr/local/bin:/usr/bin:/bin', SHELL='/bin/bash', XDG_RUNTIME_DIR=s.R + '/x')
        cfg = {'hasCompletedOnboarding': True, 'theme': 'dark', 'customApiKeyResponses': {'approved': [KEY[-20:]], 'rejected': []}, 'numStartups': 10,
               'autoUpdates': False, 'lastOnboardingVersion': os.path.basename(claude()),
               'projects': {s.C: {'hasTrustDialogAccepted': True, 'hasCompletedProjectOnboarding': True, 'allowedTools': []}} if trusted else {}}
        for p in (s.H + '/.claude/.claude.json', s.H + '/.claude.json'):
            json.dump(cfg, open(p, 'w'))
        s.script(s.H + '/.claude-remote/hook-ev.sh', hook_script())
        # every tmux call of the scripts goes to the private server, logged with its time and with what `source-file -` reads
        s.script(s.R + '/bin/tmux', f'#!/bin/bash\nin=; case "$*" in *"source-file -") IFS= read -rd "" in;; esac\n'
                 f'echo "$EPOCHREALTIME $* $in" >> {s.R}/tmux.log\n[ -x {s.R}/before ] && {s.R}/before "$@" "$in"\n'
                 f'[ -n "$in" ] && {{ printf %s "$in" | {TMUX} -S {SOCK} "$@"; exit $?; }}\nexec {TMUX} -S {SOCK} "$@"\n')
        ev = lambda m, e: {'matcher': m, 'hooks': [{'type': 'command', 'command': f'{s.H}/.claude-remote/hook-ev.sh {e}'}]}
        json.dump({'hooks': {'UserPromptSubmit': [ev('', 'work')], 'PreToolUse': [ev('AskUserQuestion', 'ask')], 'PostToolUse': [ev('AskUserQuestion', 'askdone')],
                             'PermissionRequest': [ev('', 'perm')], 'Stop': [ev('', 'stop')], 'SessionStart': [ev('', 'start')], 'SessionEnd': [ev('', 'end')]}},
                  open(s.H + '/.claude/settings.json', 'w'))
        s.procs.append(subprocess.Popen(['python3', '-I', HERE + '/mock.py', str(port), s.D], env=s.env, stdout=subprocess.DEVNULL, stderr=open(s.R + '/mock.err', 'w')))
        atexit.register(s.close)
        cmd = 'env -i TMUX="$TMUX" TMUX_PANE="$TMUX_PANE" ' + ' '.join(f"{k}='{v}'" for k, v in s.env.items()) + f' {claude()} --permission-mode {mode} {extra}' + ('; true' if child else '')
        s.sess = f'{name}-{os.getpid()}-{len(os.listdir(BASE + "/r"))}'
        s.t('-f', '/dev/null', 'new-session', '-d', '-s', s.sess, '-x', str(w), '-y', str(h), '-c', s.C, cmd)
        s.t('set-option', '-t', f'={s.sess}:', 'status', 'off')
        s.pid = int(s.t('display-message', '-p', '-t', f'={s.sess}:', '#{pane_pid}'))
        while child and not (kids := open(f'/proc/{s.pid}/task/{s.pid}/children').read().split()):
            time.sleep(.05)
        if child:
            s.pid = int(kids[0])

    @staticmethod
    def script(p, body):
        open(p, 'w').write(body)
        os.chmod(p, 0o755)

    def dump(s):
        json.dump(s.scen, open(s.D + '/scen.json', 'w'))

    def add(s, **k):
        s.scen.update(k)
        s.dump()

    def t(s, *a):
        p = subprocess.run([TMUX, '-S', SOCK, *a], env=s.env, capture_output=True, text=True, timeout=30)
        if p.returncode:
            raise RuntimeError(f'tmux {a}: {p.stderr}')
        return p.stdout

    def scr(s, ansi=False):
        return s.t('capture-pane', '-p', *(['-e'] if ansi else []), '-t', f'={s.sess}:')

    def wait(s, pat, sec=60):
        end = time.time() + sec
        while time.time() < end:
            x = s.scr()
            if re.search(pat, x):
                return x
            time.sleep(.1)
        raise AssertionError(f'{s.name}: never saw {pat}\n{s.scr()}')

    def quiet(s, sec=.7):
        last, t, end = None, time.time(), time.time() + 15
        while time.time() < end:
            x = s.scr()
            if x != last:
                last, t = x, time.time()
            elif time.time() - t >= sec:
                break
            time.sleep(.07)
        return last

    def k(s, *keys):
        s.t('send-keys', '-t', f'={s.sess}:', *keys)
        return s.quiet()

    def go(s, scen, pat=OPEN):
        s.wait('❯')
        s.quiet()
        s.t('send-keys', '-t', f'={s.sess}:', '-l', '--', 'SCEN=' + scen)
        s.quiet(.4)
        s.k('Enter')
        s.wait(pat)
        return s.quiet()

    def clear(s):
        """Escape until no dialog is left."""
        for _ in range(8):
            if not re.search(OPEN, s.scr()):
                break
            s.k('Escape')
        s.quiet(.5)

    def events(s):
        """[(event, ms, extra)] as hook-ev.sh wrote them."""
        try:
            rows = [l.split() for l in open(s.H + '/.cache/claude-remote/events')]
        except FileNotFoundError:
            return []
        return [(f[1], int(f[3]), base64.b64decode(f[5]).decode('utf8', 'replace') if len(f) > 5 else '') for f in rows]

    def results(s):
        try:
            return [json.loads(l) for l in open(s.D + '/results.log')]
        except FileNotFoundError:
            return []

    def prompts(s):
        """What the user said, as the transcripts hold it: messages, queued ones, commands."""
        out = []
        for d, _, fs in os.walk(s.H + '/.claude/projects'):
            for l in (l for f in fs if f.endswith('.jsonl') for l in open(d + '/' + f)):
                j = json.loads(l)
                c = j['message']['content'] if j.get('type') == 'user' else j.get('attachment', {}).get('prompt') or j.get('content')
                out.append(c if isinstance(c, str) else '\n'.join(x.get('text', '') for x in c or [] if isinstance(x, dict)))
        return out

    def made(s):
        """The files the approved commands made (named with a capital)."""
        return sorted(f for f in os.listdir(s.D) if f[0].isupper())

    def rules(s):
        """Every permanent permission anything wrote."""
        out = []
        for d, _, fs in os.walk(s.H):
            for f in fs:
                if f.startswith('settings') and f.endswith('.json'):
                    p = json.load(open(d + '/' + f)).get('permissions')
                    if p:
                        out.append(p)
        return out

    def close(s):
        if s in LIVE:
            LIVE.remove(s)
        if s.pid:
            try:
                if BASE.encode() in open(f'/proc/{s.pid}/environ', 'rb').read() + open(f'/proc/{s.pid}/cmdline', 'rb').read():
                    os.kill(s.pid, signal.SIGTERM)
            except OSError:
                pass
            s.pid = 0
        for p in s.procs:
            p.terminate()
            p.wait(5)
        s.procs = []


def dialog(x):
    """The dialog's own rows of a screen (for a report)."""
    L = [l for l in x.split('\n') if l.strip()]
    i = max([k for k, l in enumerate(L) if l.startswith(('────', '▔▔▔'))] or [0])
    if any(l.startswith('❯') for l in L[-6:]) or len(L) - i < 4:
        return '   [input box] ' + ' | '.join(L[-9:])[:400]
    return '\n'.join('   ' + re.sub(r'([─╌▔])\1{9,}', r'\1\1\1', l) for l in L[i:])


class Card:
    """What the app holds of one dialog: the token of its last reading. `do` runs the server script with it."""

    def __init__(s, r):
        s.r, s.ev, s.fp, s.pn = r, '', '', ''
        s.read()

    def run(s, act, n='', text=''):
        a = dict(S=s.r.sess, ACT=act, EV=s.ev, FP=s.fp, PN=s.pn, N=str(n), X=base64.b64encode(text.encode()).decode())
        t0 = time.time()
        p = subprocess.run(['bash', '-c', dialog_script()], env={**s.r.env, **a}, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
        s.ms, s.err = int((time.time() - t0) * 1000), p.stderr[:300]
        return [l[7:] for l in p.stdout.split('\n') if l.startswith('CR_DLG ')], p.stdout

    def take(s, lines, out):
        for l in lines:
            k, _, v = l.partition(' ')
            if k in ('EV', 'PANE', 'FP', 'KIND'):
                setattr(s, dict(EV='ev', PANE='pn', FP='fp', KIND='kind')[k], v)
        s.ansi = gzip.decompress(base64.b64decode(out.split('CR_DLG SCREEN\n')[1].split('\n')[0])).decode() if 'CR_DLG SCREEN\n' in out else ''

    def read(s):
        s.take(*s.run('read'))
        return s

    def do(s, act, n='', text='', keep=False):
        """The outcome (SENT, STALE, …); keep = do not take the new state over."""
        lines, out = s.run(act, n, text)
        res = [l for l in lines if re.fullmatch('[A-Z]+', l) and l not in ('SCREEN', 'SENDING')]
        if not keep:
            s.take(lines, out)
        print(f'   {act} {n} {text[:20]!r} -> {res} {s.ms} ms {s.err}', flush=True)
        return res[0] if len(res) == 1 else res
