package daemon

import (
	"io"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// stopInput queues three INACKs when it is stopped, like a handler with waiting inputs.
type stopInput struct {
	InputHandler
	c    *conn
	code string
}

func (h *stopInput) Stop(code string) {
	h.code = code
	for i := range int64(3) {
		_ = h.c.w.send(crp.NewFrame(crp.INACK, crp.Obj{"sid": "s", "iseq": i + 1, "st": crp.InRefused, "code": code}, nil))
	}
}

// B6 R6: the INACKs of a stop are on their way before the BYE, which drops what is queued; a client that does not read
// holds the stop for 500 ms and no longer.
func TestStopWritesTheInacksBeforeTheBye(t *testing.T) {
	for _, reads := range []bool{true, false} {
		pr, pw := io.Pipe()
		c := &conn{id: "c-1", feats: map[string]bool{crp.FeatInOnce: true}}
		c.w = newWriter(pw, crp.DefaultMaxFrame, func() { pw.Close() })
		go c.w.run()
		h := &stopInput{c: c}
		s := &Server{input: h}
		got := make(chan []crp.Type, 1)
		if reads {
			go func() {
				time.Sleep(100 * time.Millisecond) // a slow link
				var ts []crp.Type
				b, _ := io.ReadAll(pr)
				for pos := 0; pos < len(b); {
					f, n, ok, err := crp.DecodeOne(b, pos, crp.DefaultMaxFrame, crp.S2C)
					if err != nil || !ok {
						break
					}
					ts, pos = append(ts, f.Type), n
				}
				got <- ts
			}()
		}
		t0 := time.Now()
		s.stopWork(crp.EShutdown, []*conn{c})
		el := time.Since(t0)
		bye := ShutdownBye()
		c.w.terminate(&bye)
		if h.code != crp.EShutdown {
			t.Fatal(h.code)
		}
		if !reads {
			if el < 400*time.Millisecond || el > 2*time.Second {
				t.Fatalf("waited %v for a client that does not read", el)
			}
			pr.Close()
			continue
		}
		if ts := <-got; len(ts) != 4 || ts[2] != crp.INACK || ts[3] != crp.BYE {
			t.Fatalf("frames %v", ts)
		}
	}
}

// offInput records what a stop does; everything else would panic.
type offInput struct {
	InputHandler
	calls chan string
}

func (h *offInput) Refuse(code string)      { h.calls <- "refuse " + code }
func (h *offInput) Stop(code string)        { h.calls <- "stop " + code }
func (h *offInput) In(InputConn, crp.Frame) { h.calls <- "in" }

// slowOff is a provider whose SetOff hangs until release is closed.
type slowOff struct {
	Stream
	release chan struct{}
}

func (s *slowOff) Name() string { return "ev" }
func (s *slowOff) SetOff(bool)  { <-s.release }

// After crd.off no message starts, also while a provider holds the switch up.
func TestCrdOffRefusesInputBeforeTheProviders(t *testing.T) {
	p := &slowOff{release: make(chan struct{})}
	s := testServer(t, p)
	h := &offInput{calls: make(chan string, 8)}
	s.input = h
	done := make(chan struct{})
	old := offWait
	offWait = time.Hour // only the release ends the wait
	defer func() { offWait = old }()
	go func() { s.setOff(true); close(done) }()
	select {
	case got := <-h.calls:
		if got != "refuse "+crp.EOff {
			t.Error(got)
		}
	case <-time.After(5 * time.Second):
		t.Error("crd.off waits for the providers before it refuses input")
	}
	close(p.release)
	<-done
	if got := <-h.calls; !t.Failed() && got != "stop "+crp.EOff {
		t.Fatal(got)
	}
}

// An IN without in.once negotiated is an error (BYE E_PROTO) and does not reach the handler.
func TestInputNeedsTheFeature(t *testing.T) {
	for _, on := range []bool{false, true} {
		h := &offInput{calls: make(chan string, 1)}
		c := &conn{id: "c-1", s: &Server{input: h}, feats: map[string]bool{crp.FeatInOnce: on}}
		err := c.dispatch(crp.NewFrame(crp.IN, crp.Obj{"sid": "s", "iseq": int64(1), "exp": int64(1)}, []byte("a\r")))
		if (err == nil) != on || len(h.calls) == 1 != on {
			t.Fatalf("feature %v: %v, %d calls", on, err, len(h.calls))
		}
	}
}
