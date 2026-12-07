package daemon

// Round 4 (dodatek 4 po ověření 2): crd.off never waits on a provider for longer than offWait (review R-1), the
// connection over the host's cap is refused with a code that is not a strike (R-3), and the gaps the second
// verification found in the tests of the host's queue budget (V2c-V2f) and of the write-timeout cause (V6a).

import (
	"errors"
	"net"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// stuckStream is a provider whose SetOff does not return until released (a round stuck in a blocking open).
type stuckStream struct {
	panicStream
	release chan struct{}
}

func (s *stuckStream) SetOff(bool) { <-s.release }

// R-1: a provider that hangs in SetOff delays crd.off by offWait at most: the connection still gets BYE E_OFF, the
// switch back still happens when crd.off goes away, and the wait is logged.
func TestSetOffNeverWaitsLongerThanOffWait(t *testing.T) {
	st := &stuckStream{release: make(chan struct{})}
	defer close(st.release)
	s := testServer(t, st)
	old := offWait
	offWait = 300 * time.Millisecond
	defer func() { offWait = old }()
	out := &recW{}
	wdone := make(chan struct{})
	c := &conn{s: s, id: "c-1", done: make(chan struct{})}
	c.w = newWriter(out, crp.DefaultMaxFrame, func() { close(wdone) })
	s.conns[c.id] = c
	go c.w.run()
	for _, off := range []bool{true, false} {
		returned := make(chan struct{})
		go func() { s.setOff(off); close(returned) }()
		select {
		case <-returned:
		case <-time.After(3 * time.Second):
			t.Fatalf("setOff(%v) waited for a provider that hangs", off)
		}
		if s.Off() != off {
			t.Fatalf("off = %v after setOff(%v)", s.Off(), off)
		}
	}
	select {
	case <-wdone:
	case <-time.After(3 * time.Second):
		t.Fatal("no BYE written")
	}
	_, fs, err := crp.DecodeStream(append([]byte(crp.Magic), out.b.Bytes()...), crp.S2C, crp.DefaultMaxFrame, false, false)
	if err != nil || len(fs) != 1 || fs[0].Type != crp.BYE || fs[0].Header["code"] != crp.EOff {
		t.Fatalf("frames %v err %v", fs, err)
	}
	if l, _ := os.ReadFile(s.Log.path); strings.Count(string(l), "ev=crd-off-slow") != 2 {
		t.Fatalf("log %q", l)
	}
}

// R-3, S-5: the refusal over a cap is BYE E_BUSY{retryMs} (erratum §3.5 with B2), never E_PROTO (a strike) nor
// E_SHUTDOWN; retryMs grows with the refusals of the window, carries jitter and never passes 60 s.
func TestBusyByeIsNotAStrike(t *testing.T) {
	f := BusyBye(2000)
	ms, ok := crp.Int(f.Header, "retryMs")
	if f.Type != crp.BYE || f.Header["code"] != crp.EBusy || !ok || ms != 2000 || f.Header["msg"] != MsgConnLimit {
		t.Fatalf("%s %v", f.Type.Name(), f.Header)
	}
	if b, err := crp.Encode(f); err != nil || len(b) > 200 {
		t.Fatalf("encode %d %v", len(b), err)
	}
	prev := int64(0)
	for n := 1; n <= 6; n++ {
		lo, hi := BusyRetry(n, 0), BusyRetry(n, 0.999)
		if lo >= hi || lo <= prev {
			t.Fatalf("n=%d: retry %d..%d after %d (no growth or no jitter)", n, lo, hi, prev)
		}
		prev = lo
	}
	for n := 1; n <= 100; n++ {
		for _, j := range []float64{0, 0.5, 0.999} {
			if ms := BusyRetry(n, j); ms > BusyRetryMax || ms < BusyRetryMin/2 {
				t.Fatalf("n=%d j=%v: retry %d out of bounds", n, j, ms)
			}
		}
	}
	s := testServer(t, nil)
	first, _ := crp.Int(s.busyBye().Header, "retryMs")
	var last int64
	for i := 0; i < 10; i++ {
		last, _ = crp.Int(s.busyBye().Header, "retryMs")
	}
	if first > 2400 || last < 40000 {
		t.Fatalf("pressure: first %d, after 11 refusals %d", first, last)
	}
}

// shedRig is a server with connections whose writers do not run (their queues only grow) and count their kills.
type shedRig struct {
	s     *Server
	frame crp.Frame
	fs    int // encoded size of frame
}

func newShedRig(t *testing.T) *shedRig {
	frame := crp.NewFrame(crp.EV, crp.Obj{"st": "ev", "ep": "e", "seq": int64(1)}, make([]byte, 60<<10))
	b, err := crp.Encode(frame)
	if err != nil {
		t.Fatal(err)
	}
	return &shedRig{s: testServer(t, nil), frame: frame, fs: len(b)}
}

func (r *shedRig) conn(id string, frames int) (*conn, *int) {
	killed := 0
	c := &conn{s: r.s, id: id, done: make(chan struct{})}
	c.w = newWriter(&recW{}, crp.DefaultMaxFrame, func() {})
	c.w.host, c.w.kill = &r.s.qTotal, func() { killed++ }
	r.s.conns[id] = c
	for i := 0; i < frames; i++ {
		c.Send(r.frame)
	}
	return c, &killed
}

// stall sets how long c's queue has stood still.
func stall(c *conn, d time.Duration) {
	c.w.mu.Lock()
	c.w.since = time.Now().Add(-d)
	c.w.mu.Unlock()
}

// V2c, R-5: among eight connections the shed closes the one whose queue stood still the longest, even when it is
// the smallest (sizes 1..8 frames, stalls 8..1 s), whatever the order of the map (32 rounds).
func TestHostShedPicksTheLongestStalled(t *testing.T) {
	r := newShedRig(t)
	old := hostQueueBudget
	defer func() { hostQueueBudget = old }()
	for round := 0; round < 32; round++ {
		hostQueueBudget = old
		r.s.conns = map[string]*conn{}
		r.s.qTotal.Store(0)
		cs := make([]*conn, 9)
		ks := make([]*int, 9)
		for k := 1; k <= 8; k++ {
			cs[k], ks[k] = r.conn("c-"+strconv.Itoa(round)+"-"+strconv.Itoa(k), k)
			stall(cs[k], time.Duration(9-k)*time.Second)
		}
		hostQueueBudget = int64(36*r.fs + r.fs/2) // 1+..+8 = 36 frames fit
		cs[8].Send(r.frame)                       // 37: one over, sent by the freshest (and largest) queue
		for k := 1; k <= 8; k++ {
			if want := k == 1; (*ks[k] == 1) != want {
				t.Fatalf("round %d: queue of %d frames killed %d times", round, k, *ks[k])
			}
		}
		if r.s.qTotal.Load() != int64(36*r.fs) {
			t.Fatalf("round %d: sum %d, want %d", round, r.s.qTotal.Load(), 36*r.fs)
		}
	}
}

// R-5 (verification 3: 47 holders, a victim reading at 200 KB/s): the victim has the largest queue but keeps making
// progress; the holders, each smaller, never read. The shed takes holders until the sum fits; the victim stays.
func TestHostShedSparesTheSteadyReader(t *testing.T) {
	r := newShedRig(t)
	old := hostQueueBudget
	defer func() { hostQueueBudget = old }()
	victim, kv := r.conn("c-victim", 10)
	var kh []*int
	for i := 0; i < 5; i++ {
		c, k := r.conn("c-holder-"+strconv.Itoa(i), 3)
		stall(c, time.Duration(30+i)*time.Second)
		kh = append(kh, k)
	}
	stall(victim, 50*time.Millisecond)
	hostQueueBudget = int64(20*r.fs + r.fs/2) // 25 frames queued: 5 over
	victim.Send(r.frame)                      // 26
	shed := 0
	for _, k := range kh {
		shed += *k
	}
	if *kv != 0 || shed != 2 {
		t.Fatalf("victim killed %d, holders shed %d", *kv, shed)
	}
}

// V2d: when closing one queue is not enough, the shed goes on with the next stalled one until the sum is under the
// budget (a lowered budget stands in for queues that grew while the budget was full).
func TestHostShedClosesAsManyAsNeeded(t *testing.T) {
	r := newShedRig(t)
	old := hostQueueBudget
	defer func() { hostQueueBudget = old }()
	a, ka := r.conn("c-a", 4)
	b, kb := r.conn("c-b", 3)
	c, kc := r.conn("c-c", 1)
	stall(a, 3*time.Second)
	stall(b, 2*time.Second)
	stall(c, time.Second)
	hostQueueBudget = int64(2*r.fs + r.fs/2)
	c.Send(r.frame) // 4+3+2 = 9 frames: a and b must go, c (2) stays
	if *ka != 1 || *kb != 1 || *kc != 0 || r.s.qTotal.Load() != int64(2*r.fs) {
		t.Fatalf("killed a %d b %d c %d, sum %d", *ka, *kb, *kc, r.s.qTotal.Load())
	}
}

type errW struct{}

func (errW) Write([]byte) (int, error) { return 0, errors.New("peer gone") }

// V2e: a writer whose socket write fails leaves the host's sum with everything it still had queued.
func TestWriteFailureLeavesTheHostSum(t *testing.T) {
	r := newShedRig(t)
	done := make(chan struct{})
	w := newWriter(errW{}, crp.DefaultMaxFrame, func() { close(done) })
	w.host = &r.s.qTotal
	for i := 0; i < 5; i++ {
		if err := w.send(r.frame); err != nil {
			t.Fatal(err)
		}
	}
	if r.s.qTotal.Load() != int64(5*r.fs) {
		t.Fatalf("sum %d before the write", r.s.qTotal.Load())
	}
	go w.run()
	<-done
	if r.s.qTotal.Load() != 0 {
		t.Fatalf("sum %d after the failed write (%d frames still counted)", r.s.qTotal.Load(), r.s.qTotal.Load()/int64(r.fs))
	}
}

// resumeFailStream queues an item for HELLO.resume, then refuses the position (a protocol error).
type resumeFailStream struct{ panicStream }

func (resumeFailStream) Sub(c Conn, _ crp.Obj) (string, error) {
	c.Send(crp.NewFrame(crp.EV, crp.Obj{"st": "ev", "ep": "e", "seq": int64(1)}, make([]byte, 1000)))
	return "", errors.New("bad resume position")
}

// V2f: a HELLO.resume that fails after something was queued (the writer never ran) answers BYE E_PROTO and leaves
// nothing in the host's sum.
func TestFailedResumeLeavesTheHostSum(t *testing.T) {
	s := testServer(t, resumeFailStream{})
	srv, cl := socketPair(t)
	done := make(chan struct{})
	go func() { s.handle(srv); close(done) }()
	h := crp.Obj{"proto": []any{int64(1)}, "dev": "d", "link": "5b1e2f0c9a7d3e41", "att": int64(1), "ie": "0000000000000000",
		"app": "t", "feats": []any{"ev"}, "maxFrame": int64(crp.MinMaxFrame),
		"resume": map[string]any{"ev": map[string]any{"ep": "e", "seq": int64(1)}}}
	b, err := crp.Encode(crp.NewFrame(crp.HELLO, h, nil))
	if err != nil {
		t.Fatal(err)
	}
	pre := "crd-shim 1 {\"uid\":" + strconv.Itoa(os.Getuid()) + ",\"env\":{}}\n"
	if _, err := cl.Write(append(append([]byte(pre), crp.Magic...), b...)); err != nil {
		t.Fatal(err)
	}
	_ = cl.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := crp.SkipJunk(cl); err != nil {
		t.Fatal(err)
	}
	if f, err := crp.NewReader(cl, crp.S2C).Next(); err != nil || f.Type != crp.BYE || f.Header["code"] != crp.EProto {
		t.Fatalf("answer %s %v %v", f.Type.Name(), f.Header, err)
	}
	<-done
	if n := s.qTotal.Load(); n != 0 {
		t.Fatalf("host sum %d after the failed resume", n)
	}
}

// V6a: cause=write-timeout only for an expired write deadline: a write that fails because the client shut down its
// reading side (EPIPE, a net.Error that is not a timeout) is not named write-timeout.
func TestPeerErrorIsNotAWriteTimeout(t *testing.T) {
	s := testServer(t, nil)
	srv, cl := socketPair(t)
	done := make(chan struct{})
	go func() { s.handle(srv); close(done) }()
	clientHello(t, cl)
	if w, err := crp.NewReader(cl, crp.S2C).Next(); err != nil || w.Type != crp.WELCOME {
		t.Fatalf("first frame %v %v", w.Type.Name(), err)
	}
	if err := cl.(*net.UnixConn).CloseRead(); err != nil {
		t.Fatal(err)
	}
	b, _ := crp.Encode(crp.NewFrame(crp.PING, crp.Obj{"t": int64(1)}, nil))
	if _, err := cl.Write(b); err != nil { // the PONG to it is the write that fails
		t.Fatal(err)
	}
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("the connection did not end")
	}
	l, _ := os.ReadFile(s.Log.path)
	if !strings.Contains(string(l), "ev=conn-close conn=c-0001") || strings.Contains(string(l), "write-timeout") {
		t.Fatalf("log %q", l)
	}
}
