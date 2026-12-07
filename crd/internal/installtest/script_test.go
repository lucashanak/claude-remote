package installtest

import (
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// forbidden reads crd/install/forbidden-words.txt, the list the CI grep uses too (whole words, case-sensitive).
func forbidden(t *testing.T) []string {
	t.Helper()
	var out []string
	for _, l := range readLines(filepath.Join(testenv.RepoRoot(), "crd", "install", "forbidden-words.txt")) {
		if l = strings.TrimSpace(l); l != "" {
			out = append(out, l)
		}
	}
	must(t, len(out) >= 16, "forbidden word list too short: %v", out)
	return out
}

func isWordByte(c byte) bool {
	return c == '_' || c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
}

// wordHits finds w as a whole word (grep -w: no word character on either side), in comments too.
func wordHits(text, w string) []int {
	var out []int
	for i := 0; ; {
		j := strings.Index(text[i:], w)
		if j < 0 {
			return out
		}
		at := i + j
		end := at + len(w)
		if (at == 0 || !isWordByte(text[at-1])) && (end == len(text) || !isWordByte(text[end])) {
			out = append(out, strings.Count(text[:at], "\n")+1)
		}
		i = at + 1
	}
}

func TestScriptHasNoForbiddenWord(t *testing.T) {
	s := readScript(t)
	for _, w := range forbidden(t) {
		if hits := wordHits(s, w); len(hits) > 0 {
			t.Errorf("forbidden word %q in crd-install.sh at lines %v", w, hits)
		}
	}
	// the check itself finds what it must
	for _, w := range forbidden(t) {
		must(t, len(wordHits("x "+w+" y", w)) == 1, "word check misses %q", w)
	}
	must(t, len(wordHits("readlink ln", "link")) == 0 && len(wordHits("KillMode", "kill")) == 0, "word check too wide")
}

var reSc = regexp.MustCompile(`(?m)(^|[^A-Za-z0-9_-])sc ([a-z-]+)`)

func codeLines(s string) string {
	var b strings.Builder
	for _, l := range strings.Split(s, "\n") {
		if strings.HasPrefix(strings.TrimSpace(l), "#") {
			continue
		}
		b.WriteString(l + "\n")
	}
	return b.String()
}

func TestScriptCallsSystemctlOnlyAsUserWithAllowedVerbs(t *testing.T) {
	code := codeLines(readScript(t))
	// twice: called in sc(), looked up by the test guard; always by its bare name, so the PATH (and in tests the
	// double first on it) decides (KH-7)
	must(t, strings.Count(code, "systemctl") == 2, "systemctl must appear twice (sc() and the guard): %d", strings.Count(code, "systemctl"))
	must(t, strings.Contains(code, `sc() { timeout --foreground 60 systemctl --user "$@" 9>&- </dev/null; }`), "sc() changed")
	must(t, strings.Contains(code, `SCP=$(command -v systemctl) || fail test-guard`), "test guard lookup changed")
	for _, bad := range []string{"/systemctl", "command -p", "env -i", "$SCP "} {
		must(t, !strings.Contains(code, bad), "systemctl reached around the PATH: %q", bad)
	}
	seen := map[string]bool{}
	for _, m := range reSc.FindAllStringSubmatch(code, -1) {
		seen[m[2]] = true
		must(t, verbs[m[2]], "sc %s is not an allowed verb", m[2])
	}
	for _, v := range []string{"show", "restart", "stop", "reset-failed"} {
		must(t, seen[v], "sc %s never used (pattern stale?)", v)
	}
}

func TestUnitTemplateInTheScriptIsTheFile(t *testing.T) {
	s := readScript(t)
	start := "<<'CRD_UNIT'"
	i := strings.Index(s, start)
	must(t, i >= 0, "no template heredoc")
	body := s[strings.Index(s[i:], "\n")+i+1:]
	j := strings.Index(body, "\nCRD_UNIT\n")
	must(t, j >= 0, "heredoc not closed")
	file, err := os.ReadFile(templatePath())
	must(t, err == nil, "%v", err)
	must(t, body[:j+1] == string(file), "heredoc differs from crd/install/claude-remote-crd.service")
	must(t, strings.Count(s, start) == 1, "more than one template heredoc")
}

// The template is spec §7.2 with one erratum: After=default.target first (else default.target -> crd -> restore
// -> default.target is an ordering cycle at boot, dodatek A1), StartLimit* in [Unit].
func TestUnitTemplateShape(t *testing.T) {
	file, err := os.ReadFile(templatePath())
	must(t, err == nil, "%v", err)
	f := string(file)
	unit, svc, _ := strings.Cut(f, "[Service]\n")
	for _, l := range []string{"After=default.target claude-remote-restore.service\n", "StartLimitIntervalSec=300\n", "StartLimitBurst=10\n"} {
		must(t, strings.Contains(unit, l), "[Unit] lacks %q", l)
	}
	for _, l := range []string{"Type=notify\n", "ExecStart=%h/.claude-remote/crd/bin/crd serve\n", "KillMode=process\n",
		"Restart=always\n", "MemoryMax=256M\n", "TasksMax=256\n", "UnsetEnvironment=TMUX TMUX_PANE\n",
		"[Install]\nWantedBy=default.target\n"} {
		must(t, strings.Contains(svc, l), "[Service]/[Install] lacks %q", l)
	}
	must(t, !strings.Contains(svc, "StartLimit"), "StartLimit* in [Service] is ignored by systemd")
}

func TestScriptLeavesTheMarkerToTheLauncher(t *testing.T) {
	s := readScript(t)
	must(t, !strings.Contains(s, "__CR_END__") && !strings.Contains(s, "__CR_TRUNCATED__"), "the body prints a launcher marker")
}

// sandboxing reads from the template list of KH-21: the unit must see the real /tmp, $HOME and the tmux sockets.
var sandboxing = []string{"PrivateTmp", "ProtectHome", "ProtectSystem", "InaccessiblePaths", "TemporaryFileSystem",
	"PrivateUsers", "ReadOnlyPaths"}

func TestUnitTemplateHasNoSandboxing(t *testing.T) {
	file, err := os.ReadFile(templatePath())
	must(t, err == nil, "%v", err)
	for _, w := range sandboxing {
		must(t, !strings.Contains(string(file), w), "the template sets %s: crd would not see the sessions' files and sockets", w)
		must(t, strings.Contains("x\n"+w+"=yes\n", w), "check misses %s", w)
	}
}

// KH-7: the lines before the bash part are POSIX (an eval in dash or zsh reads only them), ignore SIGPIPE and
// SIGHUP first, and hand the body to bash by its literal name; the body fits one argument (MAX_ARG_STRLEN).
func TestWrapperIsPOSIXAndHandsTheBodyToBash(t *testing.T) {
	s := readScript(t)
	open := "CRD_BODY=$(cat <<'CRD_BASH'\n"
	i := strings.Index(s, open)
	must(t, i > 0 && strings.Count(s, open) == 1, "no single body heredoc")
	head := codeLines(s[:i])
	must(t, strings.TrimSpace(head) == "trap '' PIPE HUP\nexport CRD_MODE CRD_VER CRD_SHA CRD_SRC", "wrapper changed: %q", head)
	rest := s[i+len(open):]
	j := strings.Index(rest, "\nCRD_BASH\n)\n")
	must(t, j > 0, "body heredoc not closed")
	must(t, rest[j:] == "\nCRD_BASH\n)\nexec bash --noprofile --norc -c \"$CRD_BODY\"\n", "tail changed: %q", rest[j:])
	must(t, j < 128*1024-1, "body %d bytes: over one execve argument", j)
	must(t, !strings.Contains(rest[:j], "\nCRD_BASH\n"), "body ends early")
}
