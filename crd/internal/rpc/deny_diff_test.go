package rpc

import (
	"bufio"
	"bytes"
	"encoding/hex"
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// genPy finds protocol/crp/golden/gen.py above the package directory (the repo, or a git archive of crd + protocol).
func genPy(t *testing.T) string {
	t.Helper()
	d, _ := os.Getwd()
	for {
		p := filepath.Join(d, "protocol", "crp", "golden", "gen.py")
		if _, err := os.Stat(p); err == nil {
			return p
		}
		if filepath.Dir(d) == d {
			t.Fatal("protocol/crp/golden/gen.py not found above the package")
		}
		d = filepath.Dir(d)
	}
}

// runOracle runs testdata/deny_oracle.py once over the whole batch (one python process, no bytecode written).
func runOracle(t *testing.T, gen string, in [][2]string) []string {
	t.Helper()
	py := ""
	for _, d := range filepath.SplitList(os.Getenv("PATH")) {
		if st, err := os.Stat(filepath.Join(d, "python3")); d != "" && err == nil && !st.IsDir() && st.Mode()&0o111 != 0 {
			py = filepath.Join(d, "python3")
			break
		}
	}
	if py == "" {
		if os.Getenv("CI") != "" {
			t.Fatal("python3 missing in CI")
		}
		t.Skip("python3 not installed")
	}
	var stdin bytes.Buffer
	for _, x := range in {
		stdin.WriteString(hex.EncodeToString([]byte(x[0])) + " " + hex.EncodeToString([]byte(x[1])) + "\n")
	}
	oracle, _ := filepath.Abs(filepath.Join("testdata", "deny_oracle.py"))
	cmd := testenv.Command(t, nil, py, "-I", "-B", oracle, gen)
	cmd.Stdin = &stdin
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	out, err := cmd.Output()
	if err != nil {
		t.Fatalf("oracle: %v %s", err, stderr.String())
	}
	var rules []string
	sc := bufio.NewScanner(bytes.NewReader(out))
	sc.Buffer(make([]byte, 1<<20), 1<<24)
	for sc.Scan() {
		l := sc.Text()
		if l == "-" {
			rules = append(rules, "")
			continue
		}
		b, err := hex.DecodeString(l)
		if err != nil {
			t.Fatalf("oracle line %q", l)
		}
		rules = append(rules, string(b))
	}
	if len(rules) != len(in) {
		t.Fatalf("oracle answered %d of %d", len(rules), len(in))
	}
	return rules
}

var (
	gTags = []string{"reconcile", "git.status", "health", "redraw", "probe.has-session", "probe.transcript", "remote.scroll", "logship", "flags",
		"manifest.read", "close.state", "closed.list", "sess.list", "pane.probe", "dir.list", "cmds.list", "history.list", "accounts.list",
		"omc.status", "claudemd.read", "fav.write", "fav.move", "claudemd.save"}
	gBadTags  = []string{"", "usage", "uuid.refresh", "Redraw", "reconcile ", "x\x00", "ölo", "\xed\xa0\x80"}
	gSafeCmd  = []string{"echo", "cat", "printf", "git", "ls", "head", "awk", "grep", "jq", "date", "true", "timeout 3", "env", "command", "xargs", "nohup", "/bin/echo", "LC_ALL=C", "X=1"}
	gBadCmd   = []string{"eval", "kill", ".", "source", "/usr/bin/kill", "loginctl", "$X", "`id`", "\"$(echo x)\"", "${T}", "\\$X"}
	gKeywords = []string{"if", "then", "else", "elif", "do", "while", "until", "!", "{", "}", "time", "fi", "done", "esac", "case", "for", "select"}
	gTmux     = []string{"tmux", "/usr/bin/tmux", "/usr/local/bin/tmux", "\\tmux", "'tmux'", "tm\\ux", "\"tmux\""}
	gVerbs    = []string{"list-sessions", "list-panes", "list-clients", "list-windows", "has-session", "display-message", "show-environment", "capture-pane", "refresh-client", "send-keys", "copy-mode"}
	gBadVerbs = []string{"new", "set", "kill-ser", "killp", "detach-client", "attach", "ls", "a"}
	gGlobal   = []string{"-u", "-N", "-S /tmp/x", "-L x", "-f /dev/null", "-C", "-2"}
	gArgs     = []string{"-t", "'=claude-server-a'", "=x:", "-F", "'#{session_name}'", "\"$c\"", "-X", "page-up", "cancel", "C-d", "-S", "-a", "-p", "-e", "-ag", "-A", "-g", "-gs", "-Ag",
		"2>/dev/null", ">", "f", "</dev/null", ">\"$CR_F\"", "2>&1", "';'", "\\;", "foo\\;", "\";\"", ";", "-C 10x10", "/dev/pts/3", "Enter", "'/exit'"}
	gText = []string{"kill-server", "new-session", "set-option", "#(", "copy-pipe", "pkill", "killall", "kill -9", ".credentials", "loginctl",
		"TMUX_TMPDIR", "/tmux-", "drift.sh", "systemctl", "respawn", "window-size", "split-window", "run-shell"}
	gOps     = []string{" ", "\t", "; ", " | ", " && ", " || ", "\n", " & ", " $(", ")", "`", " (", "|", ";"}
	gSpecial = []string{"$'a\\tb'", "{a,b}", "?*[", "<<EOF", "<<<", "<(x)", "'unclosed", "\"unclosed", "\\", "\r", "\x00", "é", "\xed\xa0\x80",
		"\\\n", "''", "\"\"", "2>", ">|", "&>", "<<-", "<>", "<&3", ">>log", "{", "}", "'>'", "\">\"", ">''", "a=b", "$((1+2))"}
	gRedir = []string{"<\"$CR_F\"", ">\"$F\"", "2>\"$E\"", "> f", "< f", ">>f", "2>/dev/null", "<<<\"$X\"", "&>f", ">''", "'>' x"}
)

func pick(r *rand.Rand, xs []string) string { return xs[r.Intn(len(xs))] }

// sqWrap quotes s for one more `sh -c` level (a quote becomes quote, backslash, quote, quote), so gen.py's recursion sees s again.
func sqWrap(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

func genSimple(r *rand.Rand, safe bool) string {
	var w []string
	if r.Intn(4) == 0 {
		w = append(w, pick(r, gKeywords))
	}
	if !safe && r.Intn(5) == 0 {
		w = append(w, pick(r, gRedir))
	}
	switch k := r.Intn(10); {
	case k < 4: // tmux
		w = append(w, pick(r, gTmux))
		if r.Intn(3) == 0 {
			if safe {
				w = append(w, "-u")
			} else {
				w = append(w, pick(r, gGlobal))
			}
		}
		if safe || r.Intn(4) > 0 {
			w = append(w, pick(r, gVerbs))
		} else {
			w = append(w, pick(r, gBadVerbs))
		}
		for n := r.Intn(5); n > 0; n-- {
			if safe {
				w = append(w, pick(r, []string{"-t", "'=claude-server-a'", "-F", "'#{session_name}'", "2>/dev/null", "-a", "-p", "-S"}))
			} else {
				w = append(w, pick(r, gArgs))
			}
		}
		if !safe && r.Intn(6) == 0 {
			w = append(w, pick(r, []string{"\\;", "';'", "foo\\;"}), pick(r, append(gVerbs, gBadVerbs...)))
		}
	case k < 5 && !safe:
		w = append(w, pick(r, gBadCmd), "x")
	case k < 6:
		sh := pick(r, []string{"sh", "bash", "/bin/sh", "zsh", "dash"})
		inner := genSimple(r, safe)
		if len(inner) >= 2048 { // genSimple recursed into this case already: no further level
			w = append(w, inner)
			break
		}
		for d := r.Intn(7); d > 0 && len(inner) < 2048; d-- { // each level triples the quotes: cap the size
			inner = sh + " " + pick(r, []string{"-c", "-lc", "-ec"}) + " " + sqWrap(inner)
		}
		w = append(w, sh, pick(r, []string{"-c", "-lc", "-ec"}), sqWrap(inner))
	default:
		w = append(w, pick(r, gSafeCmd))
		for n := r.Intn(4); n > 0; n-- {
			w = append(w, pick(r, []string{"x", "'a b'", "\"$HOME/x\"", "-n", "--", "'%s\\n'", "\"$(date)\"", "~/claude-remote", "{print $1}"}))
		}
	}
	if r.Intn(3) == 0 {
		w = append(w, pick(r, gRedir))
	}
	if !safe {
		if r.Intn(5) == 0 {
			w = append(w, pick(r, gSpecial))
		}
		if r.Intn(12) == 0 {
			w = append(w, pick(r, gText))
		}
	}
	return strings.Join(w, " ")
}

func genInput(r *rand.Rand) (string, string) {
	tag := pick(r, gTags)
	if r.Intn(20) == 0 {
		tag = pick(r, gBadTags)
	}
	if r.Intn(8) == 0 {
		tag = "remote.scroll"
	}
	safe := r.Intn(100) < 40
	var b strings.Builder
	for n := 1 + r.Intn(3); n > 0; n-- {
		b.WriteString(genSimple(r, safe))
		if n > 1 {
			if safe {
				b.WriteString(pick(r, []string{"; ", " | ", " && ", "\n"}))
			} else {
				b.WriteString(pick(r, gOps))
			}
		}
	}
	if safe && r.Intn(3) == 0 {
		b.WriteString("; while IFS= read -r c; do echo \"$c\"; done <\"$CR_F\"")
	}
	if !safe && r.Intn(10) == 0 {
		s := []byte(b.String())
		if len(s) > 0 {
			s[r.Intn(len(s))] = pick(r, gSpecial)[0]
		}
		return tag, string(s)
	}
	return tag, b.String()
}

// TestDenyScanMatchesGenPy is the differential test of dodatek 1 A9: ≥ 20 000 seeded inputs through the Go port and
// gen.py; every rule family is hit a minimum number of times and at least 20 % of the inputs are allowed.
func TestDenyScanMatchesGenPy(t *testing.T) {
	seed := time.Now().UnixNano()
	if s := os.Getenv("CRD_DENY_SEED"); s != "" {
		seed, _ = strconv.ParseInt(s, 10, 64)
	}
	t.Logf("seed %d (CRD_DENY_SEED=%d reproduces)", seed, seed)
	r := rand.New(rand.NewSource(seed))
	n := 20000
	if s := os.Getenv("CRD_DENY_N"); s != "" { // a smaller batch only to measure memory and time (the box's PAMĚŤ rule)
		n, _ = strconv.Atoi(s)
	}
	in := make([][2]string, 0, n+64)
	for i := 0; i < n; i++ {
		tag, cmd := genInput(r)
		in = append(in, [2]string{tag, cmd})
	}
	// the KK-01 shapes and the recorded vectors' edge cases are always in the batch
	for _, c := range []string{`while IFS= read -r c; do echo; done <"$CR_F"`, `if true; then echo; fi 2>"$E"`, `{ echo; } >"$F"`,
		`> x eval y`, `>"$F" eval y`, `>'' eval y`, `'>' x`, `&>"$F" true`, `x; >$F $Y`, "a\\", "'", "\"", "\\\n"} {
		in = append(in, [2]string{"redraw", c})
	}
	maxLen, total := 0, 0
	for _, x := range in {
		total += len(x[1])
		if len(x[1]) > maxLen {
			maxLen = len(x[1])
		}
	}
	t.Logf("batch %d inputs, %d bytes, longest %d", len(in), total, maxLen)
	if maxLen > 64<<10 {
		t.Fatalf("generator made a %d-byte input; the oracle batch must stay small", maxLen)
	}
	start := time.Now()
	want := runOracle(t, genPy(t), in)
	pyTime := time.Since(start)
	fam := map[string]int{}
	allowed, bad := 0, 0
	for i, x := range in {
		got := DenyScan(x[0], x[1])
		if got != want[i] {
			bad++
			if bad <= 20 {
				t.Errorf("tag %q cmd %q (hex %x): go %q, gen.py %q", x[0], x[1], x[1], got, want[i])
			}
		}
		switch f := family(want[i]); f {
		case "":
			allowed++
		default:
			fam[f]++
		}
	}
	if bad > 0 {
		t.Fatalf("%d of %d inputs differ", bad, len(in))
	}
	t.Logf("%d inputs, %d allowed, families %v, gen.py %v", len(in), allowed, fam, pyTime)
	if allowed*5 < len(in) {
		t.Errorf("allowed %d of %d, want >= 20 %%", allowed, len(in))
	}
	for _, f := range []string{"tag", "text", "cmdvar", "cmd", "tmux-flag", "tmux-verb", "tmux-args:send-keys", "tmux-args:refresh-client", "depth"} {
		if fam[f] < 50 {
			t.Errorf("family %s hit %d times, want >= 50", f, fam[f])
		}
	}
}

func family(rule string) string {
	switch {
	case rule == "":
		return ""
	case rule == "cmdvar" || rule == "depth" || strings.HasPrefix(rule, "tmux-args:"):
		return rule
	}
	if i := strings.IndexByte(rule, ':'); i >= 0 {
		return rule[:i]
	}
	return fmt.Sprint("other:", rule)
}
