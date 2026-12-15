package cli

import (
	"bytes"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"testing/iotest"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

func TestMain(m *testing.M) { testenv.Main(m, testenv.Options{}) }

// endless is a stdin that always has more.
type endless struct{}

func (endless) Read(p []byte) (int, error) {
	for i := range p {
		p[i] = 'x'
	}
	return len(p), nil
}

// V2-4 (crd 0.2.1): a daemon that does not read must not hold the shim (and with it sshd's session) for good. The write
// that makes no progress for d fails with a timeout.
func TestRelayStdinGivesUpWhenTheDaemonDoesNotRead(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close() // b never reads
	t0 := time.Now()
	err := relayStdin(a, endless{}, 300*time.Millisecond)
	if !isTimeout(err) {
		t.Fatalf("relayStdin returned %v, want a timeout", err)
	}
	if d := time.Since(t0); d < 250*time.Millisecond || d > 5*time.Second {
		t.Fatalf("gave up after %v, want about the deadline", d)
	}
}

// The deadline is "no progress", not "the whole transfer": a daemon that reads slowly but steadily (one chunk per
// 100 ms, 30 chunks = 3 s, the deadline 400 ms) is never cut. One deadline set before the loop would end it at 400 ms.
func TestRelayStdinDeadlineMovesWithEveryWrite(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	got := make(chan int, 1)
	go func() {
		n, buf := 0, make([]byte, 64<<10)
		for {
			time.Sleep(100 * time.Millisecond)
			k, err := b.Read(buf)
			n += k
			if err != nil {
				got <- n
				return
			}
		}
	}()
	in := bytes.NewReader(bytes.Repeat([]byte("y"), 30*(32<<10)))
	if err := relayStdin(a, in, 400*time.Millisecond); err != nil {
		t.Fatalf("a slow but live daemon was cut: %v", err)
	}
	a.Close()
	if n := <-got; n != 30*(32<<10) {
		t.Fatalf("the daemon got %d bytes", n)
	}
}

// The end of stdin is nil: the shim half-closes and relays the answer.
func TestRelayStdinEndsAtEOF(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	done := make(chan []byte, 1)
	go func() { x, _ := io.ReadAll(b); done <- x }()
	if err := relayStdin(a, strings.NewReader("hello"), time.Second); err != nil {
		t.Fatal(err)
	}
	a.Close()
	if got := <-done; string(got) != "hello" {
		t.Fatalf("got %q", got)
	}
}

// RTG-8: a read error of stdin other than its end is returned as it is, after what was read before it went through.
func TestRelayStdinReturnsAReadError(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	done := make(chan []byte, 1)
	go func() { x, _ := io.ReadAll(b); done <- x }()
	boom := errors.New("boom")
	err := relayStdin(a, io.MultiReader(strings.NewReader("hello"), iotest.ErrReader(boom)), time.Second)
	if !errors.Is(err, boom) {
		t.Fatalf("relayStdin returned %v, want the read error", err)
	}
	a.Close()
	if got := <-done; string(got) != "hello" {
		t.Fatalf("the daemon got %q before the error", got)
	}
}

// The shim end to end on a socket that never reads: it ends with rc 1 about the deadline after the socket's buffer
// filled, not after shimDrain or never.
func TestShimEndsWhenTheDaemonSocketStopsReading(t *testing.T) {
	r := testenv.NewRoot(t)
	for _, kv := range r.Env() {
		k, v, _ := strings.Cut(kv, "=")
		t.Setenv(k, v)
	}
	if err := os.MkdirAll(filepath.Dir(r.Sock()), 0o700); err != nil {
		t.Fatal(err)
	}
	ln, err := net.Listen("unix", r.Sock())
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	held := make(chan net.Conn, 1)
	go func() {
		c, err := ln.Accept()
		if err == nil {
			held <- c // accepted and never read
		}
	}()
	oldD, oldIn := shimWriteDeadline, stdinOf
	shimWriteDeadline, stdinOf = 400*time.Millisecond, func() io.Reader { return endless{} }
	defer func() { shimWriteDeadline, stdinOf = oldD, oldIn }()
	rc := make(chan int, 1)
	go func() { rc <- runStdio(nil, io.Discard, io.Discard) }()
	select {
	case got := <-rc:
		if got != 1 {
			t.Fatalf("rc %d, want 1", got)
		}
	case <-time.After(15 * time.Second):
		t.Fatal("the shim still runs 15 s after the daemon stopped reading")
	}
	select {
	case c := <-held:
		c.Close()
	default:
	}
}
