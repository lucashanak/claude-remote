package itest

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The watch of the frames itself (termConn.take): each broken promise is reported. It needs no daemon.
func TestTermWatchReports(t *testing.T) {
	st := func(kv ...any) crp.Frame { return frameOf(crp.TSTATE, nil, kv...) }
	out := func(blob string, kv ...any) crp.Frame { return frameOf(crp.TOUT, []byte(blob), kv...) }
	ack := func(kv ...any) crp.Frame { return frameOf(crp.TINACK, nil, kv...) }
	on, first := st("state", "attached"), out("ab", "o", 2, "painted", true)
	big := strings.Repeat("x", crp.MaxTermBlob)
	for name, c := range map[string]struct {
		frames []crp.Frame
		want   string // "" = nothing is wrong
	}{
		"right": {[]crp.Frame{on, first, out("c", "o", 3, "redraw", true, "renew", true), out("d", "o", 4, "painted", true),
			ack("from", 1, "n", 2, "st", "applied"), ack("from", 3, "n", 3, "st", "refused", "code", "E_BUSY"), st("state", "gone", "reason", "ended")}, ""},
		"output before attached":    {[]crp.Frame{first}, "TOUT in state"},
		"output behind the end":     {[]crp.Frame{on, st("state", "gone", "reason", "ended"), first}, ""}, // 15 O6
		"attached twice":            {[]crp.Frame{on, on}, "TSTATE attached after"},
		"an end without a reason":   {[]crp.Frame{on, st("state", "gone")}, "TSTATE map"},
		"a gap in o":                {[]crp.Frame{on, first, out("c", "o", 4)}, "TOUT of 1 B at 2"},
		"an empty blob":             {[]crp.Frame{on, out("", "o", 0)}, "TOUT of 0 B"},
		"a blob too long":           {[]crp.Frame{on, out(big+"x", "o", len(big)+1)}, "TOUT of 16385 B"},
		"over the window":           {[]crp.Frame{on, out(big, "o", len(big)), out(big, "o", 2*len(big)), out(big, "o", 3*len(big)), out("x", "o", 3*len(big)+1)}, "the window is 48 KiB"},
		"renew alone":               {[]crp.Frame{on, first, out("c", "o", 3, "renew", true)}, "renew without redraw"},
		"redraw on the first image": {[]crp.Frame{on, out("a", "o", 1, "redraw", true)}, "the first image carries redraw"},
		"painted twice":             {[]crp.Frame{on, first, out("c", "o", 3, "painted", true)}, "painted twice"},
		"a mark over two frames":    {[]crp.Frame{on, out("a\x1b[?20", "o", 7), out("26lb", "o", 11)}, "a sync marker"},
		"a TINACK left out":         {[]crp.Frame{on, ack("from", 2, "n", 2, "st", "applied")}, "TINACK 2..2 behind 0"},
		"a TINACK of nothing":       {[]crp.Frame{on, ack("from", 1, "n", 4, "st", "applied")}, "TINACK 1..4 behind 0 of 3"},
		"refused without a code":    {[]crp.Frame{on, ack("from", 1, "n", 1, "st", "refused")}, "TINACK map"},
		"another sid":               {[]crp.Frame{st("state", "attached", "sid", "b")}, "with another sid"},
		"another gen":               {[]crp.Frame{st("state", "attached", "gen", 2)}, "never subscribed"},
	} {
		c0 := &termConn{gens: map[int64]*tgen{}}
		c0.gens[1] = &tgen{c: c0, sid: "a", gen: 1, manual: true, n: 3, res: map[int64]string{}}
		for _, f := range c.frames {
			c0.take(f)
		}
		if got := strings.Join(c0.bad, "\n"); (got == "") != (c.want == "") || !strings.Contains(got, c.want) {
			t.Errorf("%s: %q, want %q", name, got, c.want)
		}
	}
}

func frameOf(typ crp.Type, blob []byte, kv ...any) crp.Frame {
	h := crp.Obj{"sid": "a", "gen": int64(1)}
	for i := 0; i < len(kv); i += 2 {
		if n, ok := kv[i+1].(int); ok {
			kv[i+1] = int64(n)
		}
		h[kv[i].(string)] = kv[i+1]
	}
	return crp.NewFrame(typ, h, blob)
}

// The helpers of testenv: a hook runs for a word anywhere in the arguments, and only then; the host's PTYs are counted.
func TestTermHarness(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock, rec := r.GuardedSocket(), filepath.Join(r.Dir, "rec")
	testenv.StartTmux(t, sock, "keep")
	must(t, os.Mkdir(rec, 0o700))
	path := testenv.RecordingTmux(t, rec)
	run := func(args ...string) error {
		return testenv.Command(t, []string{path}, "sh", append([]string{"-c", `exec tmux -S "$0" "$@"`, sock}, args...)...).Run()
	}
	testenv.HookTmux(t, rec, "list-buffers", "exit 7")
	if run("list-buffers") == nil || run("if-shell", "-F", "1", "list-buffers ; list-keys") == nil {
		t.Fatal("the hook did not run")
	}
	must(t, run("list-sessions"))
	testenv.HookTmux(t, rec, "list-buffers", "")
	must(t, run("list-buffers"))
	testenv.TmuxConf(t, sock, "set -g mouse on")
	if out, _ := testenv.Tmux(t, sock, "display-message", "-p", "#{mouse}"); strings.TrimSpace(out) != "1" {
		t.Fatalf("mouse %q", out)
	}
	if free, ok := testenv.FreePTYs(); ok && (free <= 0 || free > 1<<20) {
		t.Fatalf("%d free PTYs", free)
	}
}
