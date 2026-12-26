package tmuxgate

import (
	"errors"
	"os"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Only a pane id, a buffer of crd's and names in the form of the table reach tmux; a control client never does.
func TestTermCallsRefuseWithoutACall(t *testing.T) {
	g := &Gate{Sock: "/nonexistent/s"}
	for _, w := range []TermWrite{
		{}, {Pane: "%1"}, {Pane: "=s:", Keys: []string{"Enter"}}, {Pane: "%1 ; x", Keys: []string{"Enter"}},
		{Pane: "%1", Text: []byte("x")}, {Pane: "%1", Text: []byte("x"), Buf: "mine"},
		{Pane: "%1", Keys: []string{"x' ; run-shell x"}}, {Pane: "%1", Keys: []string{"Enter", ""}}, {Pane: "%1", Keys: []string{"-X"}},
		{Pane: "%1", Keys: []string{"run shell"}}, {Pane: "%1", Keys: []string{"C-'"}}, {Pane: "%1", Keys: []string{"C-\n"}},
		{Pane: "%1", Keys: strings.Split(strings.Repeat("Enter ", MaxTermKeys)+"Enter", " ")},
	} {
		if ok, err := g.TermWrite(w); ok || err == nil {
			t.Errorf("%+v accepted", w)
		}
	}
	for _, sid := range []string{"", "s", "=s", "$", "$1:", "$1\n", "$1 ", "%1", "a:b"} {
		if _, err := g.Attach(sid, os.Stdin, false); err == nil || err.Error() != "not a session id" {
			t.Errorf("attach to %q", sid)
		}
	}
	if g.DetachClient("s") == nil || g.IgnoreSize("s", true) == nil {
		t.Error("not a tty")
	}
	if _, err := g.Run("list-sessions", "-F", "-C"); err == nil {
		t.Error("a control client")
	}
	if n := g.Calls.Load(); n != 0 {
		t.Fatalf("%d calls", n)
	}
	in := &Gate{Sock: "/nonexistent/s", Allowed: func(string) bool { return false }}
	if _, err := in.Attach("$1", os.Stdin, false); err == nil || !strings.Contains(err.Error(), "root") {
		t.Error("attach outside the root", err)
	}
}

// A call without an answer is told apart: what it asked for may still happen.
func TestTimeoutIsNamed(t *testing.T) {
	fakeTmux(t, "tmux 3.5a", "exec sleep 30")
	g := &Gate{Sock: testenv.NewRoot(t).GuardedSocket()}
	if _, err := g.TermWrite(TermWrite{Pane: "%1", Keys: []string{"Enter"}}); !errors.Is(err, ErrTimeout) {
		t.Fatal(err)
	}
	fakeTmux(t, "tmux 3.5a", "exit 1")
	if _, err := g.TermLook(); err == nil || errors.Is(err, ErrTimeout) {
		t.Fatal(err)
	}
}

// The look finds the session by its exact name, and by its id whatever it is called.
func TestTermSession(t *testing.T) {
	testenv.RequireTmux(t)
	sock := testenv.NewRoot(t).GuardedSocket()
	testenv.StartTmux(t, sock, "abc", "ab", "a b:c")
	g := &Gate{Sock: sock}
	s, ok, err := g.TermSession("ab")
	if err != nil || !ok || s.Key.ID != "$1" || s.Pane != "%1" || s.Passthrough != "off" || s.DetachOnDestroy != "on" ||
		s.Key.Pid != int64(testenv.TmuxPid(t, sock)) || s.Created == "" || s.Version == "" || !strings.Contains(s.Mouse, "root MouseDown1Pane ") {
		t.Fatalf("%+v %v %v", s, ok, err)
	}
	for _, n := range []string{"a", "=ab", "$1", "ab:"} {
		if _, ok, err := g.TermSession(n); ok || err != nil {
			t.Errorf("%q found, %v", n, err)
		}
	}
	p, ok, err := g.FirstPane("ab")
	if err != nil || !ok || p.Session != s.Key {
		t.Fatalf("in.once has another key: %+v", p)
	}
	if ses, srv, err := g.TermAlive(s.Key); !ses || !srv || err != nil {
		t.Error(ses, srv, err)
	}
	other := s.Key
	other.Start = "1"
	if ses, srv, _ := g.TermAlive(other); ses || srv {
		t.Error("another server")
	}
	testenv.KillTmuxSession(t, sock, "ab")
	if ses, srv, _ := g.TermAlive(s.Key); ses || !srv {
		t.Error("a session that ended", ses, srv)
	}
	if out, err := testenv.Tmux(t, sock, "bind-key", "-n", "MouseDown3Status", "display-message", "x"); err != nil {
		t.Fatal(out)
	}
	if x, _, _ := g.TermSession("abc"); x.Mouse == s.Mouse {
		t.Error("a new mouse binding is not seen")
	}
	testenv.KillTmux(t, sock)
	if ses, _, err := g.TermAlive(s.Key); ses || err != nil {
		t.Error("the server is gone", ses, err)
	}
}

// The guard is in the same command as the write: a pane that is not ready gets nothing, and no buffer stays.
func TestTermWriteIsGuarded(t *testing.T) {
	testenv.RequireTmux(t)
	sock := testenv.NewRoot(t).GuardedSocket()
	testenv.StartTmux(t, sock, "s")
	do := func(args ...string) string {
		t.Helper()
		out, err := testenv.Tmux(t, sock, args...)
		if err != nil {
			t.Fatal(args, out)
		}
		return out
	}
	do("respawn-pane", "-k", "-t", "s:", "bash -c 'stty -echo raw; exec cat -v'")
	g := &Gate{Sock: sock}
	const buf = "crp-in-0123456789abcdef"
	write := func(text string) (bool, error) {
		return g.TermWrite(TermWrite{Pane: "%0", Buf: buf, Text: []byte(text), Keys: []string{"C-\\", "F1"}})
	}
	for name, sw := range map[string][2][]string{
		"copy mode":   {{"copy-mode", "-t", "%0"}, {"send-keys", "-X", "-t", "%0", "cancel"}},
		"input off":   {{"select-pane", "-d", "-t", "%0"}, {"select-pane", "-e", "-t", "%0"}},
		"passthrough": {{"set", "-p", "-t", "%0", "allow-passthrough", "on"}, {"set", "-p", "-u", "-t", "%0", "allow-passthrough"}},
		"sync":        {{"set", "-w", "-t", "%0", "synchronize-panes", "on"}, {"set", "-w", "-t", "%0", "synchronize-panes", "off"}},
		"inactive":    {{"split-window", "-t", "%0", "sleep 3600"}, {"select-pane", "-t", "%0"}},
	} {
		do(sw[0]...)
		if ok, err := write("NO"); ok || err != nil {
			t.Errorf("%s: %v %v", name, ok, err)
		}
		do(sw[1]...)
	}
	if ok, err := write("žA; kill \\' $(x) #{pid}"); !ok || err != nil {
		t.Fatal(ok, err)
	}
	if out := do("list-buffers"); out != "" {
		t.Error("buffers", out)
	}
	if ok, err := g.TermWrite(TermWrite{Pane: "%77", Keys: []string{"Enter"}}); ok || err != nil && errors.Is(err, ErrTimeout) {
		t.Error("a pane that is not there", err)
	}
	var out string
	for range 100 {
		if out = strings.TrimSpace(do("capture-pane", "-p", "-t", "%0")); strings.HasSuffix(out, "OP") {
			break
		}
	}
	if want := "M-EM->A; kill \\' $(x) #{pid}^\\^[OP"; out != want {
		t.Fatalf("%q, want %q", out, want)
	}
}
