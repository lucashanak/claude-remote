package input_test

import (
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/input"
	"github.com/lucashanak/claude-remote/crd/internal/input/inputtest"
	"github.com/lucashanak/claude-remote/crd/internal/lane"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

func TestMain(m *testing.M) { testenv.Main(m, testenv.Options{}) }

const esc = "\x1b"

func exp(f *inputtest.Fake, d time.Duration) int64 { return f.Now().Add(d).UnixMilli() }

// one delivers blob to a new handler on f and returns its result.
func one(t *testing.T, f *inputtest.Fake, blob string) string {
	t.Helper()
	h, c := f.Handler(), inputtest.NewConn("A")
	h.In(c, inputtest.IN("s", 1, exp(f, 10*time.Second), blob))
	return inputtest.Result(c.Ack(t))
}

func until(t *testing.T, what string, f func() bool) {
	t.Helper()
	for end := time.Now().Add(10 * time.Second); !f(); time.Sleep(time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("timed out: " + what)
		}
	}
}

func locked(f *inputtest.Fake, g func() bool) func() bool {
	return func() bool { f.Lock(); defer f.Unlock(); return g() }
}

func TestAppliedText(t *testing.T) {
	for _, text := range []string{"ano", "1", "a\nb\n\tc", "příliš žluťoučký 👍🏽 kůň", "#(date) kill-server -g;", "/help",
		"cesta C:\\dir\\x", "abc\n", strings.Repeat("y", 32767)} {
		f := inputtest.New()
		if got := one(t, f, text+"\r"); got != "applied" {
			t.Fatalf("%.40q: %s", text, got)
		}
		f.Lock()
		if len(f.Sent) != 1 || f.Sent[0] != text || len(f.Bufs) != 0 {
			t.Fatalf("%.40q: sent %.80q, buffers left %d", text, f.Sent, len(f.Bufs))
		}
		f.Unlock()
	}
}

// A paste drawn late (claude busy) is waited for; one never drawn gets no Enter.
func TestPasteDrawnLate(t *testing.T) {
	f := inputtest.New()
	f.Slow = 900 * time.Millisecond
	if got := one(t, f, "ano\r"); got != "applied" {
		t.Fatal(got)
	}
	f = inputtest.New()
	f.Slow = time.Hour
	if got := one(t, f, "ano\r"); got != "unknown:E_IN_PARTIAL" || strings.Join(f.Keys(), " ") != "paste" {
		t.Fatal(got, f.Keys())
	}
	if d := f.Now().Sub(inputtest.Start); d > 3*time.Second {
		t.Fatalf("took %v", d)
	}
}

// Somebody typed into the box between the look and the paste: both texts are in it, no Enter.
func TestForeignTextInTheBoxStopsEnter(t *testing.T) {
	for _, foreign := range []string{"x", "koncept "} {
		f := inputtest.New()
		f.On = func(call string) {
			if call == "paste" {
				f.Box = foreign
			}
		}
		if got := one(t, f, "ano\r"); got != "unknown:E_IN_PARTIAL" || strings.Join(f.Keys(), " ") != "paste" {
			t.Fatalf("%q: %s %v", foreign, got, f.Keys())
		}
	}
}

// Enter that leaves the text in the box: E_IN_STAYED, and no second Enter. A "\" at the end makes a new line.
func TestTextStays(t *testing.T) {
	f := inputtest.New()
	f.Swallow = true
	if got := one(t, f, "ano\r"); got != "unknown:E_IN_STAYED" || strings.Join(f.Keys(), " ") != "paste enter" {
		t.Fatal(got, f.Keys())
	}
	f = inputtest.New()
	f.Swallow = true
	f.On = func(call string) {
		if call == "enter" {
			f.Box = "cesta C:\n"
		}
	}
	if got := one(t, f, "cesta C:\\\r"); got != "unknown:E_IN_STAYED" {
		t.Fatal(got)
	}
	// a slash command may bring its panel in place of the box; for another text a missing box proves nothing
	for text, want := range map[string]string{"/help": "applied", "ano": "unknown:E_IN_STAYED"} {
		f = inputtest.New()
		f.On = func(call string) {
			if call == "enter" {
				f.Screen = screen(t, "help_panel")
			}
		}
		if got := one(t, f, text+"\r"); got != want {
			t.Fatalf("%s: %s, want %s", text, got, want)
		}
	}
}

// R3/K7: a failure of any call before the paste is refused E_TMUX_SOCKET with no key; from the paste on unknown, with
// no further key. The buffer never stays.
func TestFailureOfEachCall(t *testing.T) {
	for _, tc := range []struct{ call, blob, want, keys string }{
		{"guard", "ano\r", "refused:E_TMUX_SOCKET", ""},
		{"pane", "ano\r", "refused:E_TMUX_SOCKET", ""},
		{"look", "ano\r", "refused:E_TMUX_SOCKET", ""},
		{"load", "ano\r", "refused:E_TMUX_SOCKET", ""},
		{"paste", "ano\r", "unknown:E_IN_PARTIAL", "paste"},
		{"enter", "ano\r", "unknown:E_IN_PARTIAL", "paste enter"},
		{"guard", esc, "refused:E_TMUX_SOCKET", ""},
		{"look", esc, "refused:E_TMUX_SOCKET", ""},
		{"escape", esc, "unknown:E_IN_PARTIAL", "escape"},
	} {
		f := inputtest.New()
		f.Fail[tc.call] = inputtest.ErrTmux
		got := one(t, f, tc.blob)
		f.Lock()
		left := len(f.Bufs)
		f.Unlock()
		if got != tc.want || strings.Join(f.Keys(), " ") != tc.keys || left != 0 {
			t.Errorf("%s fails on %q: %s, keys %v, buffers %d; want %s, %q", tc.call, tc.blob, got, f.Keys(), left, tc.want, tc.keys)
		}
	}
}

// held is a screen whose box holds "ano".
func held(blocked bool) *tmuxgate.Screen {
	return &tmuxgate.Screen{Rows: "────────\n❯\u00a0ano\n────────\n", CurX: 5, CurY: 1, Blocked: blocked}
}

// A mode on the pane after Enter hides what became of the text: an empty box, or none, proves nothing then.
func TestModeAfterEnterProvesNothing(t *testing.T) {
	for text, rows := range map[string]string{"ano": "────────\n❯\u00a0\n────────\n", "/help": "history\n"} {
		f := inputtest.New()
		f.On = func(call string) {
			if call == "enter" {
				f.Screen = &tmuxgate.Screen{Modes: 1, Mode: "copy-mode", Rows: rows, CurX: 2, CurY: 1}
			}
		}
		if got := one(t, f, text+"\r"); got != "unknown:E_IN_STAYED" || strings.Join(f.Keys(), " ") != "paste enter" {
			t.Errorf("%s: %s, keys %v", text, got, f.Keys())
		}
	}
}

// The same calls failing only after the paste.
func TestFailureAfterThePaste(t *testing.T) {
	pasted := func(f *inputtest.Fake) bool {
		for _, c := range f.Calls {
			if c == "paste" {
				return true
			}
		}
		return false
	}
	for name, change := range map[string]func(f *inputtest.Fake, call string){
		"look":        func(f *inputtest.Fake, _ string) { f.Fail["look"] = inputtest.ErrTmux },
		"guard":       func(f *inputtest.Fake, _ string) { f.Fail["guard"] = inputtest.ErrTmux },
		"other inode": func(f *inputtest.Fake, _ string) { f.Inode = "2" },
		"mode":        func(f *inputtest.Fake, _ string) { f.Modes = []string{"copy-mode"} },
		"claude gone": func(f *inputtest.Fake, _ string) { f.NotClaude = true },
		// the box holds our text, and still: keys go into other panes too, or the plan is out of its time
		"blocked": func(f *inputtest.Fake, _ string) { f.Screen = held(true) },
		"budget": func(f *inputtest.Fake, call string) {
			if call == "look" {
				f.Unlock()
				f.Set(7600 * time.Millisecond)
				f.Lock()
				f.Screen = held(false)
			}
		},
	} {
		f := inputtest.New()
		f.On = func(call string) {
			if pasted(f) {
				change(f, call)
			}
		}
		if got := one(t, f, "ano\r"); got != "unknown:E_IN_PARTIAL" || strings.Join(f.Keys(), " ") != "paste" {
			t.Errorf("%s: %s, keys %v", name, got, f.Keys())
		}
	}
}

// The tmux server was replaced between the look and the paste: nothing is typed.
func TestOtherServerBeforeThePaste(t *testing.T) {
	for _, blob := range []string{"ano\r", esc} {
		f := inputtest.New()
		f.On = func(call string) {
			if call == "look" {
				f.Inode = "2"
			}
		}
		if got := one(t, f, blob); got != "refused:E_TMUX_SOCKET" || len(f.Keys()) != 0 {
			t.Fatalf("%q: %s %v", blob, got, f.Keys())
		}
	}
}

func TestSessionPaneAndModes(t *testing.T) {
	for name, tc := range map[string]struct {
		set        func(f *inputtest.Fake)
		text, escp string
	}{
		"no session": {func(f *inputtest.Fake) { f.NoSession = true }, "refused:E_NO_SESSION", "refused:E_NO_SESSION"},
		"no claude":  {func(f *inputtest.Fake) { f.NotClaude = true }, "refused:E_PANE_CMD", "refused:E_PANE_CMD"},
		"blocked":    {func(f *inputtest.Fake) { f.Screen = &tmuxgate.Screen{Blocked: true} }, "refused:E_NO_PROMPT", "refused:E_NO_PROMPT"},
		"blank":      {func(f *inputtest.Fake) { f.Screen = &tmuxgate.Screen{Rows: "\n\n\n"} }, "refused:E_NO_PROMPT", "applied"},
		"copy-mode":  {func(f *inputtest.Fake) { f.Modes = []string{"copy-mode"} }, "applied", "applied"},
		"two modes":  {func(f *inputtest.Fake) { f.Modes = []string{"copy-mode", "view-mode"} }, "applied", "applied"},
		"choose":     {func(f *inputtest.Fake) { f.Modes = []string{"tree-mode"} }, "refused:E_PANE_MODE", "refused:E_PANE_MODE"},
		"clock":      {func(f *inputtest.Fake) { f.Modes = []string{"clock-mode"} }, "refused:E_PANE_MODE", "refused:E_PANE_MODE"},
		"stuck mode": {func(f *inputtest.Fake) { f.Modes = []string{"copy-mode"}; f.Fail["cancel"] = inputtest.ErrTmux }, "refused:E_PANE_MODE", "refused:E_PANE_MODE"},
		"dialog":     {func(f *inputtest.Fake) { f.Screen = screen(t, "permission") }, "refused:E_DIALOG", "applied"},
	} {
		for blob, want := range map[string]string{"ano\r": tc.text, esc: tc.escp} {
			f := inputtest.New()
			tc.set(f)
			got := one(t, f, blob)
			if got != want || (strings.HasPrefix(got, "refused") && len(f.Keys()) != 0) {
				t.Errorf("%s, %q: %s, keys %v; want %s", name, blob, got, f.Keys(), want)
			}
		}
	}
}

// exp is checked on the daemon's clock right before the first write; at exp itself it still goes. A client whose clock
// runs ahead gets 10 s for a text and 4 s for an Escape, not more.
func TestExpiry(t *testing.T) {
	for _, tc := range []struct {
		name  string
		blob  string
		exp   time.Duration
		steps time.Duration // the look before the write takes this long
		want  string
	}{
		{"past", "ano\r", -time.Millisecond, 0, "refused:E_IN_EXPIRED"},
		{"now", "ano\r", 0, 0, "applied"},
		{"during the look", "ano\r", time.Second, 1001 * time.Millisecond, "refused:E_IN_EXPIRED"},
		{"exactly", "ano\r", time.Second, time.Second, "applied"},
		{"escape past", esc, -time.Millisecond, 0, "refused:E_IN_EXPIRED"},
		{"escape, clock ahead", esc, time.Hour, 4001 * time.Millisecond, "refused:E_IN_EXPIRED"},
		{"escape in time", esc, time.Hour, 3999 * time.Millisecond, "applied"},
		{"budget", "ano\r", time.Hour, 7600 * time.Millisecond, "refused:E_IN_EXPIRED"},
	} {
		f := inputtest.New()
		h, c := f.Handler(), inputtest.NewConn("A")
		e := exp(f, tc.exp)
		first := true
		f.On = func(call string) {
			if call == "look" && first {
				first = false
				f.Unlock()
				f.Set(tc.steps)
				f.Lock()
			}
		}
		h.In(c, inputtest.IN("s", 1, e, tc.blob))
		got := inputtest.Result(c.Ack(t))
		if got != tc.want || (tc.want != "applied" && len(f.Keys()) != 0) {
			t.Errorf("%s: %s, keys %v; want %s", tc.name, got, f.Keys(), tc.want)
		}
	}
}

// blocker holds the handler in the first call of a plan until release is closed.
func blocker(f *inputtest.Fake, call string) (release chan struct{}) {
	release = make(chan struct{})
	once := true
	f.On = func(c string) {
		if c == call && once {
			once = false
			f.Unlock()
			<-release
			f.Lock()
		}
	}
	return release
}

func called(f *inputtest.Fake, call string) func() bool {
	return locked(f, func() bool {
		for _, c := range f.Calls {
			if c == call {
				return true
			}
		}
		return false
	})
}

// R1: one counter per connection over all sids; dup comes before the blob; a refused IN moves it too, also E_BUSY.
func TestIseq(t *testing.T) {
	f := inputtest.New()
	h, a, b := f.Handler(), inputtest.NewConn("A"), inputtest.NewConn("B")
	in := func(c *inputtest.Conn, sid string, iseq int64, blob string) string {
		h.In(c, inputtest.IN(sid, iseq, exp(f, 10*time.Second), blob))
		return inputtest.Result(c.Ack(t))
	}
	for i, tc := range []struct {
		c    *inputtest.Conn
		sid  string
		iseq int64
		blob string
		want string
	}{
		{a, "s", 0, "ano\r", "dup"}, {a, "s", 1, "ano\r", "applied"}, {a, "s", 1, "ano\r", "dup"}, {a, "t", 1, "ano\r", "dup"},
		{a, "t", 5, "bad", "refused:E_IN_UNSUPPORTED"}, {a, "t", 5, "ano\r", "dup"}, {a, "s", 4, "bad", "dup"},
		{a, "a:b", 6, "ano\r", "refused:E_NO_SESSION"}, {a, "", 7, "ano\r", "refused:E_NO_SESSION"}, {a, "s", 7, "ano\r", "dup"},
		{b, "s", 1, "ano\r", "applied"}, {a, "s", 9, "ano\r", "applied"},
	} {
		if got := in(tc.c, tc.sid, tc.iseq, tc.blob); got != tc.want {
			t.Errorf("step %d: %s, want %s", i, got, tc.want)
		}
	}
	if len(f.Sent) != 3 {
		t.Fatalf("typed %q", f.Sent)
	}
}

// R6/K13: 1000 INs at once, on a tmux that hangs: In never waits, 8 wait, the rest is E_BUSY, and the refused ones are
// used up. A second connection still gets its 8, a third the rest of the host's 32.
func TestQueueLimits(t *testing.T) {
	f := inputtest.New()
	h := f.Handler()
	release := blocker(f, "look")
	a := inputtest.NewConn("A")
	t0 := time.Now()
	e := exp(f, 10*time.Second)
	h.In(a, inputtest.IN("s", 1, e, "0\r"))
	until(t, "first plan runs", called(f, "look"))
	for i := int64(2); i <= 1000; i++ {
		h.In(a, inputtest.IN("s", i, e, fmt.Sprintf("%d\r", i)))
	}
	if d := time.Since(t0); d > 3*time.Second {
		t.Fatalf("In waited: %v", d)
	}
	if n := len(a.Ch); n != 999-input.MaxWaitConn {
		t.Fatalf("%d refused at once", n)
	}
	for range 999 - input.MaxWaitConn {
		if got := inputtest.Result(a.Ack(t)); got != "refused:E_BUSY" {
			t.Fatal(got)
		}
	}
	h.In(a, inputtest.IN("s", 1000, e, "x\r"))
	if got := inputtest.Result(a.Ack(t)); got != "dup" {
		t.Fatalf("a refused iseq was not used up: %s", got)
	}
	var others []*inputtest.Conn
	for k := range 4 {
		c := inputtest.NewConn(fmt.Sprint("B", k))
		others = append(others, c)
		for i := range int64(input.MaxWaitConn) {
			h.In(c, inputtest.IN("s", i+1, e, "b\r"))
		}
		want := 0
		if k == 3 {
			want = 5*input.MaxWaitConn - input.MaxWaitHost
		}
		if len(c.Ch) != want {
			t.Fatalf("connection %d: %d refused, want %d", k, len(c.Ch), want)
		}
	}
	close(release)
	for i := range input.MaxWaitConn + 1 {
		if got := inputtest.Result(a.Ack(t)); got != "applied" {
			t.Fatalf("%d: %s", i, got)
		}
	}
	for _, c := range others[:3] {
		for range input.MaxWaitConn {
			if got := inputtest.Result(c.Ack(t)); got != "applied" {
				t.Fatal(got)
			}
		}
	}
	if got := strings.Join(f.Sent[:9], " "); got != "0 2 3 4 5 6 7 8 9" {
		t.Fatalf("order %s", got)
	}
}

// A sid that hangs does not hold another one; at most MaxRunning plans run.
func TestSidsRunBesideEachOther(t *testing.T) {
	f := inputtest.New()
	h, c := f.Handler(), inputtest.NewConn("A")
	release := blocker(f, "look")
	defer close(release)
	h.In(c, inputtest.IN("s", 1, exp(f, 10*time.Second), "a\r"))
	until(t, "first plan runs", called(f, "look"))
	h.In(c, inputtest.IN("t", 2, exp(f, 10*time.Second), "b\r"))
	if fr := c.Ack(t); fr.Header["sid"] != "t" || inputtest.Result(fr) != "applied" {
		t.Fatal(fr.Header)
	}
}

// One writer a session (12 4.6): a plan waits for the terminal that types there, keeps the session behind an Escape, and
// types nothing when the name went to another session meanwhile.
func TestSessionIsSharedWithTheTerminal(t *testing.T) {
	key := tmuxgate.SessionKey{ID: "$s"}
	start := func(f *inputtest.Fake) (*lane.Lanes, *input.Handler, *inputtest.Conn) {
		turns, h := &lane.Lanes{}, f.Handler()
		h.Share(turns, &lane.Buffers{})
		return turns, h, inputtest.NewConn("A")
	}
	f := inputtest.New()
	turns, h, c := start(f)
	free, _ := turns.Acquire(key, 0)
	h.In(c, inputtest.IN("s", 1, exp(f, 200*time.Millisecond), "a\r"))
	if got := inputtest.Result(c.Ack(t)); got != "refused:E_BUSY" || len(f.Keys()) != 0 {
		t.Fatal(got, f.Keys())
	}
	h.In(c, inputtest.IN("s", 2, exp(f, 10*time.Second), "a\r"))
	time.Sleep(100 * time.Millisecond)
	f.Lock()
	f.Moved = "x"
	f.Unlock()
	free()
	if got := inputtest.Result(c.Ack(t)); got != "refused:E_NO_SESSION" || len(f.Keys()) != 0 {
		t.Fatal(got, f.Keys())
	}

	f = inputtest.New()
	turns, h, c = start(f)
	held := make(chan bool, 1)
	f.On = func(call string) {
		if call == "esc" || call == "paste" {
			_, ok := turns.Acquire(key, 0)
			held <- !ok
		}
	}
	h.In(c, inputtest.IN("s", 1, exp(f, 10*time.Second), "a\r"))
	if got := inputtest.Result(c.Ack(t)); got != "applied" || !<-held {
		t.Fatal(got, "or the session was free during the paste")
	}
	if free, ok := turns.Acquire(key, 5*time.Second); !ok {
		t.Fatal("the session is never given back")
	} else {
		free()
	}
}

// R5: an Escape within 1 s of the last typed one to the same session is applied with nothing written, whoever sent it.
func TestEscapeMerge(t *testing.T) {
	f := inputtest.New()
	h, a, b := f.Handler(), inputtest.NewConn("A"), inputtest.NewConn("B")
	iseq := map[*inputtest.Conn]int64{}
	press := func(c *inputtest.Conn, sid string, at time.Duration, blob string) int {
		t.Helper()
		f.Set(at)
		n := len(f.Keys())
		iseq[c]++
		h.In(c, inputtest.IN(sid, iseq[c], exp(f, 4*time.Second), blob))
		if got := inputtest.Result(c.Ack(t)); got != "applied" {
			t.Fatal(got)
		}
		keys := len(f.Keys()) - n
		until(t, "queue at rest", func() bool { return h.Idle() })
		return keys
	}
	for i, tc := range []struct {
		c    *inputtest.Conn
		sid  string
		at   time.Duration
		blob string
		keys int
	}{
		{a, "s", 0, esc, 1}, {b, "s", 600 * time.Millisecond, esc, 0}, {a, "t", 700 * time.Millisecond, esc, 1},
		{a, "s", 999 * time.Millisecond, esc, 0}, {a, "s", 1000 * time.Millisecond, esc, 1}, // the merged ones do not move the window
		{b, "s", 1400 * time.Millisecond, "text\r", 2}, {a, "s", 1600 * time.Millisecond, esc, 1}, // about the new turn
	} {
		if got := press(tc.c, tc.sid, tc.at, tc.blob); got != tc.keys {
			t.Errorf("step %d: %d keys, want %d", i, got, tc.keys)
		}
	}
}

// H9: what comes right after an Escape waits 300 ms, or the terminal reads it as Alt+key.
func TestEscapeHoldsTheQueue(t *testing.T) {
	f := inputtest.New()
	h, c := f.Handler(), inputtest.NewConn("A")
	h.In(c, inputtest.IN("s", 1, exp(f, 4*time.Second), esc))
	h.In(c, inputtest.IN("s", 2, exp(f, 10*time.Second), "ano\r"))
	c.Ack(t)
	if got := inputtest.Result(c.Ack(t)); got != "applied" {
		t.Fatal(got)
	}
	f.Lock()
	defer f.Unlock()
	if len(f.Steps) < 3 || f.Steps[0].Tmux[0] != "send-keys" || f.Steps[1].SleepMs != 300 || f.Steps[2].Tmux[0] != "load-buffer" {
		t.Fatalf("%+v", f.Steps)
	}
}

// R6: a closed connection takes its waiting INs with it, the running one ends, other connections stay.
func TestGone(t *testing.T) {
	f := inputtest.New()
	h, a, b := f.Handler(), inputtest.NewConn("A"), inputtest.NewConn("B")
	release := blocker(f, "look")
	e := exp(f, 10*time.Second)
	h.In(a, inputtest.IN("s", 1, e, "běží\r"))
	until(t, "first plan runs", called(f, "look"))
	h.In(a, inputtest.IN("s", 2, e, "čeká\r"))
	h.In(b, inputtest.IN("s", 1, e, "cizí\r"))
	h.Gone(a)
	close(release)
	if got := inputtest.Result(b.Ack(t)); got != "applied" {
		t.Fatal(got)
	}
	if got := strings.Join(f.Sent, " "); got != "běží cizí" {
		t.Fatalf("typed %q", got)
	}
}

// R6: Stop refuses what waits and what comes, waits for the running plan and has its INACK out before it returns.
func TestStopWaitsForTheRunningPlan(t *testing.T) {
	f := inputtest.New()
	h, c := f.Handler(), inputtest.NewConn("A")
	release := blocker(f, "paste")
	e := exp(f, 10*time.Second)
	h.In(c, inputtest.IN("s", 1, e, "běží\r"))
	until(t, "paste", called(f, "paste"))
	h.In(c, inputtest.IN("s", 2, e, "čeká\r"))
	done := make(chan struct{})
	go func() { h.Stop("E_SHUTDOWN"); close(done) }()
	if fr := c.Ack(t); fr.Header["iseq"] != int64(2) || inputtest.Result(fr) != "refused:E_SHUTDOWN" {
		t.Fatal(fr.Header)
	}
	h.In(c, inputtest.IN("t", 3, e, "nová\r"))
	if got := inputtest.Result(c.Ack(t)); got != "refused:E_SHUTDOWN" {
		t.Fatal(got)
	}
	select {
	case <-done:
		t.Fatal("Stop did not wait")
	case <-time.After(50 * time.Millisecond):
	}
	close(release)
	<-done
	select {
	case fr := <-c.Ch:
		if inputtest.Result(fr) != "applied" {
			t.Fatal(fr.Header)
		}
	default:
		t.Fatal("Stop returned before the INACK")
	}
	h.Resume()
	h.In(c, inputtest.IN("s", 4, e, "znovu\r"))
	if got := inputtest.Result(c.Ack(t)); got != "applied" {
		t.Fatal(got)
	}
}

// A plan that hangs longer than 3 s is not waited for and writes nothing more.
func TestStopGivesUpAfterThreeSeconds(t *testing.T) {
	f := inputtest.New()
	h, c := f.Handler(), inputtest.NewConn("A")
	release := blocker(f, "load")
	h.In(c, inputtest.IN("s", 1, exp(f, 10*time.Second), "ano\r"))
	until(t, "load", called(f, "load"))
	t0 := time.Now()
	h.Stop("E_OFF")
	if d := time.Since(t0); d < 2900*time.Millisecond || d > 4*time.Second {
		t.Fatalf("Stop took %v", d)
	}
	close(release)
	if got := inputtest.Result(c.Ack(t)); got != "refused:E_OFF" || len(f.Keys()) != 0 {
		t.Fatal(got, f.Keys())
	}
}

// B11: what a crashed daemon left is deleted at the start, other buffers stay. With tmux away, before the first plan.
func TestOldBuffersAreDeleted(t *testing.T) {
	f := inputtest.New()
	f.Bufs["crp-in-0123456789abcdef"], f.Bufs["buffer0"] = "tajné", "cizí"
	f.Fail["guard"] = inputtest.ErrTmux
	h := f.Handler()
	h.Start()
	if len(f.Bufs) != 2 {
		t.Fatal("deleted without the guard")
	}
	f.Fail["guard"] = nil
	c := inputtest.NewConn("A")
	h.In(c, inputtest.IN("s", 1, exp(f, 10*time.Second), "ano\r"))
	c.Ack(t)
	f.Lock()
	defer f.Unlock()
	if len(f.Bufs) != 1 || f.Bufs["buffer0"] == "" {
		t.Fatalf("%v", f.Bufs)
	}
}

// The content is in no log line, whatever happens to it.
func TestContentIsNeverLogged(t *testing.T) {
	const canary = "KANAREK-heslo"
	for _, call := range []string{"", "guard", "pane", "look", "load", "paste", "enter"} {
		f := inputtest.New()
		if call != "" {
			f.Fail[call] = inputtest.ErrTmux
		}
		one(t, f, canary+"\r")
		f.Lock()
		if len(f.Logged) == 0 || strings.Contains(strings.Join(f.Logged, " "), canary) {
			t.Fatalf("%s: %v", call, f.Logged)
		}
		f.Unlock()
	}
}

func TestStats(t *testing.T) {
	f := inputtest.New()
	h, c := f.Handler(), inputtest.NewConn("A")
	for i, b := range []string{"a\r", "x", "b\r"} {
		h.In(c, inputtest.IN("s", int64(i+1), exp(f, time.Second), b))
		c.Ack(t)
	}
	f.Lock()
	f.Swallow = true
	f.Unlock()
	h.In(c, inputtest.IN("s", 9, exp(f, time.Second), "c\r"))
	c.Ack(t)
	got := ""
	h.Stats(func(k, v string) { got += k + "=" + v + " " })
	if got != "in_applied=2 in_refused=1 in_unknown=1 " {
		t.Fatal(got)
	}
}

// N1: a tmux call that fails after a look at a dialog, a draft or a mode keeps that look's code: E_TMUX_SOCKET would let the
// client type over the terminal's way into what crd has just seen.
func TestTmuxFailureAfterALookKeepsWhatWasSeen(t *testing.T) {
	for name, c := range map[string]struct {
		scr   *tmuxgate.Screen // nil: the fake's own field
		box   string
		modes []string
		want  string
	}{
		"dialog": {&tmuxgate.Screen{Rows: " Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n Esc to cancel\n"}, "", nil, crp.EDialog},
		"draft":  {nil, "rozepsano", nil, crp.EDraft},
		"mode":   {nil, "", []string{"copy-mode"}, crp.EPaneMode},
	} {
		f := inputtest.New()
		f.Screen, f.Box, f.Modes = c.scr, c.box, c.modes
		n := 0
		f.On = func(call string) {
			if call == "look" {
				if n++; n == 2 {
					f.Fail["look"] = errors.New("tmux timeout")
				}
			}
		}
		if got := one(t, f, "ano\r"); got != "refused:"+c.want || n != 2 {
			t.Errorf("%s: %s after %d looks, want refused:%s", name, got, n, c.want)
		}
	}
}
