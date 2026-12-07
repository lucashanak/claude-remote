package installtest

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The CI gate crd/install/verify-unit.sh runs offline (private HOME and runtime directory, never the user
// manager). It must pass the template and fail on the two known traps: StartLimit* in [Service] (systemd exits 0
// with "Unknown key ... ignoring") and the spec's After= without default.target (an ordering cycle with the
// restore unit at boot, also exit 0).
func gate(t *testing.T, tmp, unit string) (int, string) {
	t.Helper()
	var out bytes.Buffer
	cmd := testenv.Command(t, []string{"TMPDIR=" + tmp}, "bash", filepath.Join(testenv.RepoRoot(), "crd", "install", "verify-unit.sh"), unit)
	cmd.Stdout, cmd.Stderr = &out, &out
	_ = cmd.Run()
	return cmd.ProcessState.ExitCode(), out.String()
}

func requireAnalyze(t *testing.T) {
	t.Helper()
	for _, d := range []string{"/usr/bin", "/bin"} {
		if _, err := os.Stat(filepath.Join(d, "systemd-analyze")); err == nil {
			return
		}
	}
	if os.Getenv("CI") != "" {
		t.Fatal("systemd-analyze missing in CI")
	}
	t.Skip("no systemd-analyze on this machine")
}

func TestVerifyGate(t *testing.T) {
	requireAnalyze(t)
	tmpl, err := os.ReadFile(templatePath())
	must(t, err == nil, "%v", err)
	r := testenv.NewRoot(t)
	defer testenv.SafeRemoveAll(r.Dir)
	mut := func(name, s string) string {
		p := filepath.Join(r.Dir, name)
		must(t, os.WriteFile(p, []byte(s), 0o644) == nil, "write")
		return p
	}
	rc, out := gate(t, r.Dir, templatePath())
	must(t, rc == 0, "template fails the gate (rc %d):\n%s", rc, out)
	must(t, strings.Contains(out, "systemd "), "the gate does not print the systemd version:\n%s", out)
	for name, s := range map[string]string{
		"startlimit-in-service": strings.Replace(string(tmpl), "[Service]\n", "[Service]\nStartLimitIntervalSec=300\n", 1),
		"after-without-default": strings.Replace(string(tmpl), "After=default.target claude-remote-restore.service", "After=claude-remote-restore.service", 1),
		"unknown-key":           strings.Replace(string(tmpl), "Nice=5\n", "Nice=5\nNoSuchKey=1\n", 1),
		"no-binary-path":        strings.Replace(string(tmpl), "ExecStart=%h/.claude-remote/crd/bin/crd serve", "ExecStart=%h/.claude-remote/crd/bin/nothere serve", 1),
	} {
		must(t, s != string(tmpl), "%s: mutation did not apply", name)
		rc, out := gate(t, r.Dir, mut(name, s))
		must(t, rc != 0, "%s passes the gate:\n%s", name, out)
	}
}
