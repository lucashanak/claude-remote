package daemon

// Tests of the daemon fixes after review 1 (dodatek 4: body 6, 17, 18, 28).

import (
	"bytes"
	"errors"
	"fmt"
	"math"
	"net"
	"os"
	"runtime/debug"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// serveInProcess runs Serve on a fresh test root and returns its paths and a stop function (the notifyStop seam;
// no signal to the test process). It fails when Serve returns before stop.
func serveInProcess(t *testing.T) (Paths, func() int) {
	t.Helper()
	r := testenv.NewRoot(t)
	p, err := ResolveServe(env(testEnv(r)))
	if err != nil {
		t.Fatal(err)
	}
	umask := syscall.Umask(0o022) // Serve sets 0077 for the whole test process: put it back afterwards
	syscall.Umask(umask)
	t.Cleanup(func() { syscall.Umask(umask) })
	stopCh := make(chan chan<- os.Signal, 1)
	oldNotify := notifyStop
	notifyStop = func(c chan<- os.Signal) { stopCh <- c }
	t.Cleanup(func() { notifyStop = oldNotify })
	var errOut bytes.Buffer
	done := make(chan int, 1)
	go func() { done <- Serve(p, &errOut) }()
	sig := <-stopCh
	for dl := time.Now().Add(5 * time.Second); ; time.Sleep(20 * time.Millisecond) {
		select {
		case rc := <-done:
			b, _ := os.ReadFile(p.Log)
			t.Fatalf("Serve returned %d before its stop: %s\n%s", rc, errOut.String(), b)
		default:
		}
		if c, err := net.Dial("unix", p.Sock); err == nil {
			c.Close()
			break
		}
		if time.Now().After(dl) {
			t.Fatal("Serve does not listen")
		}
	}
	stopped := false
	stop := func() int {
		if stopped {
			return 0
		}
		stopped = true
		sig <- syscall.SIGTERM
		select {
		case rc := <-done:
			return rc
		case <-time.After(10 * time.Second):
			t.Fatal("Serve did not stop")
		}
		return -1
	}
	t.Cleanup(func() { stop() })
	return p, stop
}

// Dodatek 4 bod 6 (K3; reviewer probe TestProbeRPCInitFailureKillsServe inverted): a failed rpc start costs
// rpc.exec only. Serve runs on (socket, streams), logs CRITICAL rpc-init-failed, does not offer rpc.exec, exits 0.
func TestRPCInitFailureLeavesTheDaemonRunning(t *testing.T) {
	old := rpcFactory
	t.Cleanup(func() { rpcFactory = old })
	RegisterRPC(func(*RPCEnv) (RPCHandler, error) { return nil, errors.New(`login shell "/bin/nope" missing`) })
	p, stop := serveInProcess(t)
	b, _ := os.ReadFile(p.Log)
	lg := string(b)
	if !strings.Contains(lg, `ev=CRITICAL rpc-init-failed="login shell \"/bin/nope\" missing"`) {
		t.Fatalf("no CRITICAL rpc-init-failed line:\n%s", lg)
	}
	start := ""
	for _, l := range strings.Split(lg, "\n") {
		if strings.Contains(l, " ev=start ") {
			start = l
		}
	}
	if start == "" || strings.Contains(start, "rpc.exec") {
		t.Fatalf("start line %q (rpc.exec offered or no start)", start)
	}
	if rc := stop(); rc != 0 {
		t.Fatalf("Serve returned %d", rc)
	}
}

// Dodatek 4 bod 28 (X14): Serve gives the runtime its memory limit, and crd stats shows it (mem_limit_kb); in test
// mode only with CRD_TEST_MEM_LIMIT_MB.
func TestServeSetsTheMemoryLimit(t *testing.T) {
	prev := debug.SetMemoryLimit(-1)
	t.Cleanup(func() { debug.SetMemoryLimit(prev) })
	debug.SetMemoryLimit(math.MaxInt64)
	t.Setenv("CRD_TEST_MEM_LIMIT_MB", "1500")
	t.Setenv("CRD_TEST_STATS_MS", "50")
	p, stop := serveInProcess(t)
	want := fmt.Sprintf(" mem_limit_kb=%d ", 1500<<10)
	var lg string
	for dl := time.Now().Add(3 * time.Second); time.Now().Before(dl); time.Sleep(50 * time.Millisecond) {
		b, _ := os.ReadFile(p.Log)
		if lg = string(b); strings.Contains(lg, want) {
			break
		}
	}
	stop()
	if !strings.Contains(lg, want) {
		t.Fatalf("no stats line with%s:\n%s", want, lg)
	}
}

// Dodatek 4 bod 17 (K11): the jitter comes after the cap; at the cap retryMs still spreads (40–60 s) and stays
// within 60 s.
func TestBusyRetryJitterAfterTheCap(t *testing.T) {
	for _, n := range []int{6, 7, 10, 64} {
		prev := int64(0)
		for _, j := range []float64{0, 0.25, 0.5, 0.75, 0.999} {
			ms := BusyRetry(n, j)
			if ms <= prev || ms > BusyRetryMax {
				t.Fatalf("n=%d j=%v: %d after %d (no spread at the cap, or over %d)", n, j, ms, prev, BusyRetryMax)
			}
			prev = ms
		}
		if lo, hi := BusyRetry(n, 0), BusyRetry(n, 0.999); hi-lo < 19000 {
			t.Fatalf("n=%d: spread %d..%d", n, lo, hi)
		}
	}
}

// Dodatek 4 bod 28 (X05): busyBye draws the jitter itself; the first refusals of fresh servers do not all carry the
// same retryMs.
func TestBusyByeDrawsItsJitter(t *testing.T) {
	seen := map[int64]bool{}
	for i := 0; i < 20; i++ {
		s := &Server{}
		ms, _ := crp.Int(s.busyBye().Header, "retryMs")
		if ms < BusyRetryMin*8/10 || ms > BusyRetryMin*12/10 {
			t.Fatalf("first refusal: retryMs %d", ms)
		}
		seen[ms] = true
	}
	if len(seen) < 5 {
		t.Fatalf("20 first refusals carried only %d distinct retryMs: %v", len(seen), seen)
	}
}

// blockW is a socket that takes its first write and then hangs until released.
type blockW struct {
	n       atomic.Int32 // written by the writer goroutine, read by the test
	release chan struct{}
}

func (b *blockW) Write(p []byte) (int, error) {
	if b.n.Add(1) > 1 {
		<-b.release
	}
	return len(p), nil
}

// Dodatek 4 bod 18 (K4): a frame queued while the previous write hangs does not reset the stall age of the
// connection; the host shed sees how long the hanging write has waited.
func TestStallAgeKeepsAHangingWrite(t *testing.T) {
	bw := &blockW{release: make(chan struct{})}
	done := make(chan struct{})
	w := newWriter(bw, 1<<20, func() { close(done) })
	go w.run()
	defer func() { close(bw.release); w.terminate(nil); <-done }()
	f := crp.NewFrame(crp.PONG, crp.Obj{"t": int64(1), "now": int64(1)}, nil)
	_ = w.send(f) // written
	_ = w.send(f) // taken off the queue, its write hangs
	for i := 0; i < 100 && (w.pending() != 0 || bw.n.Load() < 2); i++ {
		time.Sleep(5 * time.Millisecond)
	}
	if w.pending() != 0 || bw.n.Load() < 2 {
		t.Fatalf("the second write does not hang (pending %d, writes %d)", w.pending(), bw.n.Load())
	}
	time.Sleep(300 * time.Millisecond)
	_ = w.send(f) // queued behind the hanging write
	if a := w.stalled(time.Now()); a < 250*time.Millisecond {
		t.Fatalf("stall age %v after a write hung 300 ms", a)
	}
}
