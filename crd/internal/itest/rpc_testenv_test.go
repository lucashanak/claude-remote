package itest

import (
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// A3 (for the R-2 tests of celek S): a grouped session on the private server lists the same panes as its target, and
// the group shows in session_group.
func TestGroupedSessionSharesThePanes(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "claude-server-victim")
	testenv.NewTmuxGroupedSession(t, sock, "claude-server-group", "claude-server-victim")
	out, err := testenv.Tmux(t, sock, "list-sessions", "-F", "#{session_name} #{session_grouped} #{session_group}")
	if err != nil {
		t.Fatal(err, out)
	}
	groups := map[string]string{}
	for _, l := range strings.Split(strings.TrimSpace(out), "\n") {
		f := strings.Fields(l)
		if len(f) != 3 || f[1] != "1" {
			t.Fatalf("list-sessions %q", out)
		}
		groups[f[0]] = f[2]
	}
	if len(groups) != 2 || groups["claude-server-victim"] != groups["claude-server-group"] {
		t.Fatalf("groups %v", groups)
	}
	panes := map[string][]string{}
	out, err = testenv.Tmux(t, sock, "list-panes", "-a", "-F", "#{session_name} #{pane_id}")
	if err != nil {
		t.Fatal(err, out)
	}
	for _, l := range strings.Split(strings.TrimSpace(out), "\n") {
		f := strings.Fields(l)
		panes[f[1]] = append(panes[f[1]], f[0])
	}
	if len(panes) != 1 {
		t.Fatalf("panes %v, want one pane under both sessions", panes)
	}
	for _, ss := range panes {
		if len(ss) != 2 {
			t.Fatalf("panes %v", panes)
		}
	}
}
