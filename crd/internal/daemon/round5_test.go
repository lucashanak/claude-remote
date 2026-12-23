package daemon

// Round 5 (B1b celek R, dodatek 1 A10/A11, D-3, D-4, R-4, R22, N-6, R-6).

import (
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// R-6: queue budget + rpc buffers + baseline < GoMemLimit ≤ MemoryMax − reserve; the limit applies in production only.
func TestMemoryInequality(t *testing.T) {
	if !(MaxHostQueueBytes+RPCBufferBudget+MemoryBaseline < GoMemLimit && GoMemLimit <= MemoryMax-MemoryReserve) {
		t.Fatalf("%d + %d + %d < %d <= %d - %d does not hold", MaxHostQueueBytes, RPCBufferBudget, MemoryBaseline,
			GoMemLimit, MemoryMax, MemoryReserve)
	}
	if hostQueueBudget != MaxHostQueueBytes {
		t.Fatalf("hostQueueBudget %d", hostQueueBudget)
	}
	none := func(string) string { return "" }
	mb := func(string) string { return "150" }
	if memoryLimit(Paths{}, none) != GoMemLimit || memoryLimit(Paths{}, mb) != GoMemLimit ||
		memoryLimit(Paths{Test: true}, none) != 0 || memoryLimit(Paths{Test: true}, mb) != 150<<20 {
		t.Fatal("memoryLimit")
	}
}

// D-3: the production values of offWait and of the stat backstop are pinned.
func TestOffWaitAndPollPinned(t *testing.T) {
	if offWait != time.Second || offPoll != time.Second {
		t.Fatalf("offWait %v offPoll %v", offWait, offPoll)
	}
}

// orderStream records when its SetOff returned.
type orderStream struct {
	panicStream
	mu   sync.Mutex
	done time.Time
}

func (s *orderStream) SetOff(bool) {
	time.Sleep(150 * time.Millisecond)
	s.mu.Lock()
	s.done = time.Now()
	s.mu.Unlock()
}

// orderRPC records when Stop was called and returned.
type orderRPC struct {
	mu          sync.Mutex
	stop, ended time.Time
}

func (r *orderRPC) Exec(RPCConn, crp.Frame) error { return nil }
func (r *orderRPC) Gone(RPCConn)                  {}
func (r *orderRPC) Stop() {
	r.mu.Lock()
	r.stop = time.Now()
	r.mu.Unlock()
	time.Sleep(100 * time.Millisecond)
	r.mu.Lock()
	r.ended = time.Now()
	r.mu.Unlock()
}
func (r *orderRPC) Resume()                 {}
func (r *orderRPC) Heartbeat() time.Time    { return time.Now() }
func (r *orderRPC) Stats(func(k, v string)) {}

// D-4: on crd.off the providers stop first, then the rpc children end, and only then the connection gets BYE E_OFF.
func TestSetOffOrderProvidersRPCThenBye(t *testing.T) {
	st := &orderStream{}
	s := testServer(t, st)
	rp := &orderRPC{}
	s.rpc = rp
	var byeAt time.Time
	wdone := make(chan struct{})
	c := &conn{s: s, id: "c-1", done: make(chan struct{})}
	out := &recW{}
	c.w = newWriter(out, crp.DefaultMaxFrame, func() { byeAt = time.Now(); close(wdone) }) // after the BYE write
	s.conns[c.id] = c
	go c.w.run()
	s.setOff(true)
	select {
	case <-wdone:
	case <-time.After(3 * time.Second):
		t.Fatal("no BYE")
	}
	st.mu.Lock()
	rp.mu.Lock()
	defer st.mu.Unlock()
	defer rp.mu.Unlock()
	_, fs, err := crp.DecodeStream(append([]byte(crp.Magic), out.b.Bytes()...), crp.S2C, crp.DefaultMaxFrame, false, false)
	if err != nil || len(fs) != 1 || fs[0].Header["code"] != crp.EOff {
		t.Fatalf("frames %v %v", fs, err)
	}
	if st.done.IsZero() || rp.stop.Before(st.done) || byeAt.Before(rp.ended) {
		t.Fatalf("providers done %v, rpc stop %v ended %v, BYE %v", st.done, rp.stop, rp.ended, byeAt)
	}
}

// deadlineW records SetWriteDeadline calls and the bytes written.
type deadlineW struct {
	mu        sync.Mutex
	deadlines int
	n         int
}

func (d *deadlineW) Write(p []byte) (int, error) {
	d.mu.Lock()
	d.n += len(p)
	d.mu.Unlock()
	return len(p), nil
}

// N-6: the write deadline is renewed per 64 KiB written, not once per frame.
func TestWriteDeadlinePerChunk(t *testing.T) {
	dw := &deadlineW{}
	done := make(chan struct{})
	w := newWriter(dw, crp.DefaultMaxFrame, func() { close(done) })
	w.deadline = func(time.Time) error { dw.mu.Lock(); dw.deadlines++; dw.mu.Unlock(); return nil }
	go w.run()
	if err := w.send(crp.NewFrame(crp.EV, crp.Obj{"st": "ev", "ep": "e", "seq": int64(1)}, make([]byte, 300<<10))); err != nil {
		t.Fatal(err)
	}
	w.finish()
	<-done
	dw.mu.Lock()
	defer dw.mu.Unlock()
	if want := (dw.n + writeChunk - 1) / writeChunk; dw.deadlines != want || want < 5 {
		t.Fatalf("%d deadlines for %d bytes, want %d", dw.deadlines, dw.n, want)
	}
}

// R22: crd.off is seen through inotify, not only through the stat backstop: with the backstop at an hour, creating
// and removing crd.off still switches within 500 ms.
func TestCrdOffSeenByInotify(t *testing.T) {
	old := offPoll
	offPoll = time.Hour
	defer func() { offPoll = old }() // runs last, when watchOff no longer reads it
	s := testServer(t, nil)
	r := testenv.NewRoot(t)
	s.P = Paths{CR: r.Home, Off: filepath.Join(r.Home, "crd.off")}
	ended := make(chan struct{})
	go func() { s.watchOff(); close(ended) }()
	defer func() {
		s.stopOnce.Do(func() { close(s.stop) })
		<-ended // it writes to the log, whose LogMax the next test changes
	}()
	time.Sleep(100 * time.Millisecond) // the watch is in place
	for _, on := range []bool{true, false, true} {
		if on {
			if err := os.WriteFile(s.P.Off, nil, 0o600); err != nil {
				t.Fatal(err)
			}
		} else if err := testenv.SafeRemoveAll(s.P.Off); err != nil {
			t.Fatal(err)
		}
		t0 := time.Now()
		for s.Off() != on && time.Since(t0) < 500*time.Millisecond {
			time.Sleep(5 * time.Millisecond)
		}
		if s.Off() != on {
			t.Fatalf("crd.off %v not seen within 500 ms (inotify)", on)
		}
	}
}

// A11: a value with a control byte, 0x7f, '=' or a blank is quoted (no forged line or field); long values are cut.
func TestLogValueQuotesControlBytes(t *testing.T) {
	for in, want := range map[string]string{"plain": "plain", "a\x01b": `"a\x01b"`, "a\x7fb": `"a\x7fb"`, "a\rb": `"a\rb"`,
		"x ev=fake": `"x ev=fake"`, "": `""`, "a\nts=1": `"a\nts=1"`} {
		if got := logValue(in); got != want {
			t.Errorf("logValue(%q) = %s, want %s", in, got, want)
		}
	}
	if got := logValue(strings.Repeat("a", 5000)); len(got) > maxLogValue+8 {
		t.Fatalf("long value logged as %d bytes", len(got))
	}
}

// R-4: the log is opened and cut through the test root: a log directory swapped for a link out of the root after
// the open is not followed by the cut, nothing is written outside.
func TestLogCutStaysBeneathRoot(t *testing.T) {
	r := testenv.NewRoot(t)
	root, _ := filepath.EvalSymlinks(r.Dir)
	dir := filepath.Join(root, "h", "crd")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	p := Paths{Test: true, Root: root, Log: filepath.Join(dir, "crd.log")}
	l, err := OpenLogBeneath(p)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	outside := testenv.NewRoot(t) // another root stands in for "outside"
	if err := os.Rename(dir, dir+".orig"); err != nil {
		t.Fatal(err)
	}
	testenv.SafeSymlink(t, outside.Dir, dir)
	oldMax, oldKeep := LogMax, LogKeep
	LogMax, LogKeep = 1000, 500
	defer func() { LogMax, LogKeep = oldMax, oldKeep }()
	for i := 0; i < 50; i++ {
		l.Log("x", "i", i)
	}
	ents, _ := os.ReadDir(outside.Dir)
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), "crd.log") {
			t.Fatalf("cut wrote %s outside the root", e.Name())
		}
	}
	// a link at the log path itself is refused at open
	if err := os.Rename(dir, dir+".link"); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(dir+".orig", dir); err != nil {
		t.Fatal(err)
	}
	testenv.SafeSymlink(t, filepath.Join(outside.Dir, "x.log"), filepath.Join(dir, "crd2.log"))
	if _, err := OpenLogBeneath(Paths{Test: true, Root: root, Log: filepath.Join(dir, "crd2.log")}); err == nil {
		t.Fatal("log opened through a link")
	}
	if _, err := os.Stat(filepath.Join(outside.Dir, "x.log")); err == nil {
		t.Fatal("a file was created through the link")
	}
}
