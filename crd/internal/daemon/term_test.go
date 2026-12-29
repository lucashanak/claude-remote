package daemon

import (
	"bytes"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The rules of the lock, the stop, the TINACKs and TSIZE are replayed from the vectors (goldentest/term_golden_test.go).
// Here is what the vectors cannot show: violations, the wiring into the server, and that the bytes stay out of the log.

const termSidT = "claude-server-x"

// fakeTerm records the calls; onIn runs inside In.
type fakeTerm struct {
	TermHandler
	mu    sync.Mutex
	calls []string
	g     *TermGen
	in    []*TermIn
	onIn  func(in *TermIn)
}

func (h *fakeTerm) add(f string, a ...any) {
	h.mu.Lock()
	h.calls = append(h.calls, fmt.Sprintf(f, a...))
	h.mu.Unlock()
}
func (h *fakeTerm) log() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	return strings.Join(h.calls, ",")
}
func (h *fakeTerm) Sub(g *TermGen)              { h.g = g; h.add("sub %d", g.Gen) }
func (h *fakeTerm) Unsub(g *TermGen)            { h.add("unsub %d", g.Gen) }
func (h *fakeTerm) Ack(g *TermGen, o int64)     { h.add("ack %d", o) }
func (h *fakeTerm) Size(g *TermGen)             { h.add("size") }
func (h *fakeTerm) Gone(conn string)            { h.add("gone %s", conn) }
func (h *fakeTerm) Refuse(code string)          { h.add("refuse %s", code) }
func (h *fakeTerm) Stop(code string)            { h.add("stop %s", code) }
func (h *fakeTerm) Resume()                     { h.add("resume") }
func (h *fakeTerm) Stats(add func(k, v string)) { add("term_attaches", "3") }
func (h *fakeTerm) Heartbeat() time.Time        { return time.Time{} }
func (h *fakeTerm) In(g *TermGen, in *TermIn) {
	h.in = append(h.in, in)
	h.add("in %d", in.N)
	if h.onIn != nil {
		h.onIn(in)
	}
}

type termRig struct {
	h   *fakeTerm
	tab *TermTable
	out []crp.Frame
}

var termNow = time.UnixMilli(1793990000000)

func newTermRig() *termRig {
	r := &termRig{h: &fakeTerm{}}
	r.tab = NewTermTable("c-1", r.h, func(f crp.Frame) { r.out = append(r.out, f) }, func() time.Time { return termNow })
	return r
}

func subFrame(gen int64, kv ...any) crp.Frame {
	return withKV(crp.SUB, crp.Obj{"st": crp.FeatTermPty, "sid": termSidT, "gen": gen, "cols": int64(80), "rows": int64(24), "marker": "m"}, nil, kv)
}

func tinFrame(gen, n int64, k, blob string, kv ...any) crp.Frame {
	return withKV(crp.TIN, crp.Obj{"sid": termSidT, "gen": gen, "n": n, "k": k, "exp": termNow.UnixMilli() + 1000}, []byte(blob), kv)
}

// withKV sets keys of h; a nil value takes the key out.
func withKV(t crp.Type, h crp.Obj, blob []byte, kv []any) crp.Frame {
	for i := 0; i < len(kv); i += 2 {
		if kv[i+1] == nil {
			delete(h, kv[i].(string))
		} else {
			h[kv[i].(string)] = kv[i+1]
		}
	}
	return crp.NewFrame(t, h, blob)
}

// open brings gen to the state that takes keys.
func (r *termRig) open(t *testing.T, gen int64) *TermGen {
	t.Helper()
	if err := r.tab.Frame(subFrame(gen)); err != nil {
		t.Fatal(err)
	}
	g := r.h.g
	g.Attached()
	g.Out([]byte("image"), true, true)
	if err := r.tab.Ack(crp.Obj{termSidT: map[string]any{"gen": gen, "o": int64(5)}}); err != nil {
		t.Fatal(err)
	}
	if p, stop, live := g.Trace(); p != 0 || stop != "no" || !live {
		t.Fatalf("not open: %d %s %v", p, stop, live)
	}
	return g
}

// 12 §2.9: each of these is a violation of its own, on a connection where the frame without the fault is accepted.
func TestTermViolations(t *testing.T) {
	big := strings.Repeat("x", crp.MaxTermBlob)
	ack := func(a map[string]any) func(*termRig) error {
		return func(r *termRig) error { return r.tab.Ack(crp.Obj{termSidT: a}) }
	}
	frame := func(fs ...crp.Frame) func(*termRig) error {
		return func(r *termRig) (err error) {
			for _, f := range fs {
				if err != nil {
					return fmt.Errorf("an earlier frame: %w", err)
				}
				err = r.tab.Frame(f)
			}
			return err
		}
	}
	unsub := func(kv ...any) crp.Frame {
		return withKV(crp.UNSUB, crp.Obj{"st": crp.FeatTermPty, "sid": termSidT, "gen": int64(2)}, nil, kv)
	}
	size := func(kv ...any) crp.Frame {
		return withKV(crp.TSIZE, crp.Obj{"sid": termSidT, "gen": int64(2), "cols": int64(80), "rows": int64(24)}, nil, kv)
	}
	for _, tc := range []struct {
		name string
		do   func(*termRig) error
		want error
	}{
		{"sub", frame(subFrame(3)), nil},
		{"sub smallest", frame(subFrame(3, "cols", int64(20), "rows", int64(5))), nil},
		{"sub largest", frame(subFrame(3, "cols", int64(500), "rows", int64(300), "marker", strings.Repeat("m", 163))), nil},
		{"sub same gen", frame(subFrame(2)), errTermSubGen},
		{"sub lower gen, other sid", frame(subFrame(1, "sid", "claude-server-y")), errTermSubGen},
		{"sub without gen", frame(subFrame(3, "gen", nil)), errTermSubGen},
		{"sub without sid", frame(subFrame(3, "sid", nil)), errTermSub},
		{"sub without marker", frame(subFrame(3, "marker", nil)), errTermSub},
		{"sub marker path", frame(subFrame(3, "marker", "a/b")), errTermSub},
		{"sub marker line", frame(subFrame(3, "marker", "a\n")), errTermSub},
		{"sub marker ..", frame(subFrame(3, "marker", "..")), errTermSub},
		{"sub marker long", frame(subFrame(3, "marker", strings.Repeat("m", 164))), errTermSub},
		{"sub cols 19", frame(subFrame(3, "cols", int64(19))), errTermSub},
		{"sub cols 501", frame(subFrame(3, "cols", int64(501))), errTermSub},
		{"sub rows 4", frame(subFrame(3, "rows", int64(4))), errTermSub},
		{"sub rows 301", frame(subFrame(3, "rows", int64(301))), errTermSub},
		{"unsub", frame(unsub()), nil},
		{"unsub other sid", frame(unsub("sid", "claude-server-y")), errTermGenSid},
		{"unsub without gen", frame(unsub("gen", nil)), errTermGenMax},
		{"unsub future gen", frame(unsub("gen", int64(3))), errTermGenMax},
		{"unsub skipped gen", frame(unsub("gen", int64(1))), nil},
		{"size", frame(size()), nil},
		{"size without gen", frame(size("gen", nil)), errTermGenMax},
		{"size cols 0", frame(size("cols", int64(0))), errTermSize},
		{"size rows 65535", frame(size("rows", int64(65535))), errTermSize},
		{"ack", ack(map[string]any{"gen": int64(2), "o": int64(5)}), nil},
		{"ack above", ack(map[string]any{"gen": int64(2), "o": int64(6)}), errTermAck},
		{"ack negative", ack(map[string]any{"gen": int64(2), "o": int64(-1)}), errTermAckForm},
		{"ack without o", ack(map[string]any{"gen": int64(2)}), errTermAckForm},
		{"ack without gen", ack(map[string]any{"o": int64(1)}), errTermAckForm},
		{"ack future gen", ack(map[string]any{"gen": int64(3), "o": int64(0)}), errTermGenMax},
		{"ack ended gen", ack(map[string]any{"gen": int64(1), "o": int64(99)}), nil},
		{"tin", frame(tinFrame(2, 1, "k", "a")), nil},
		{"tin 16 KiB", frame(tinFrame(2, 1, "k", big)), nil},
		{"tin over 16 KiB", frame(tinFrame(2, 1, "k", big+"x")), errTermIn},
		{"tin empty", frame(tinFrame(2, 1, "k", "")), errTermIn},
		{"tin kind", frame(tinFrame(2, 1, "x", "a")), errTermIn},
		{"tin more of keys", frame(tinFrame(2, 1, "k", "a", "more", true)), errTermIn},
		{"tin n 0", frame(tinFrame(2, 0, "k", "a")), errTermIn},
		{"tin n 0 of an ended gen", frame(tinFrame(1, 0, "k", "a")), errTermIn},
		{"tin first n 2", frame(tinFrame(2, 2, "k", "a")), errTermN},
		{"tin n repeated", frame(tinFrame(2, 1, "k", "a"), tinFrame(2, 1, "k", "a")), errTermN},
		{"tin n skipped", frame(tinFrame(2, 1, "k", "a"), tinFrame(2, 3, "k", "a")), errTermN},
		{"tin future gen", frame(tinFrame(3, 1, "k", "a")), errTermGenMax},
		{"tin gen 0", frame(tinFrame(0, 1, "k", "a")), errTermGenMax},
		{"tin other sid", frame(tinFrame(2, 1, "k", "a", "sid", "claude-server-y")), errTermGenSid},
		{"tin k in a paste", frame(tinFrame(2, 1, "p", "a", "more", true), tinFrame(2, 2, "k", "a")), errTermPaste},
		{"tin ctrl-c in a paste", frame(tinFrame(2, 1, "p", "a", "more", true), tinFrame(2, 2, "k", "\x03")), errTermPaste},
		{"tin m in a paste", frame(tinFrame(2, 1, "p", "a", "more", true), tinFrame(2, 2, "m", "a")), errTermPaste},
		{"tin r in a paste", frame(tinFrame(2, 1, "p", "a", "more", true), tinFrame(2, 2, "r", "a")), nil},
		{"tin k behind a paste", frame(tinFrame(2, 1, "p", "a", "more", true), tinFrame(2, 2, "p", "a"), tinFrame(2, 3, "k", "a")), nil},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r := newTermRig()
			r.open(t, 2)
			before := len(r.h.in)
			if err := tc.do(r); err != tc.want {
				t.Fatalf("got %v, want %v", err, tc.want)
			}
			if tc.want == errTermIn && len(r.h.in) != before {
				t.Fatal("the handler got it")
			}
		})
	}
}

// exp is cut to 5 s from the receipt; an earlier one stays.
func TestTermExpIsCut(t *testing.T) {
	r := newTermRig()
	r.open(t, 1)
	for i, ms := range []int64{-1000, 4999, 5000, 5001, 1 << 50} {
		if err := r.tab.Frame(tinFrame(1, int64(i)+1, "k", "a", "exp", termNow.UnixMilli()+ms)); err != nil {
			t.Fatal(err)
		}
		if got := r.h.in[i].Exp.Sub(termNow).Milliseconds(); got != min(ms, 5000) {
			t.Fatalf("exp +%d became +%d", ms, got)
		}
	}
}

// The handler gets no input before attached, none of an ended gen and none with a violation; it gets the pieces of a
// paste marked.
func TestTermHandlerGetsOnlyAcceptedInput(t *testing.T) {
	r := newTermRig()
	_ = r.tab.Frame(subFrame(1))
	_ = r.tab.Frame(tinFrame(1, 1, "k", "a"))
	if len(r.h.in) != 0 || len(r.out) != 1 {
		t.Fatalf("before attached: %d inputs, %d answers", len(r.h.in), len(r.out))
	}
	g := r.open(t, 2)
	for i, more := range []bool{true, true, false, false} {
		_ = r.tab.Frame(tinFrame(2, int64(i)+1, "p", "a", "more", more))
	}
	var cont []bool
	for _, in := range r.h.in {
		cont = append(cont, in.Cont)
	}
	if !slices.Equal(cont, []bool{false, true, true, false}) {
		t.Fatalf("cont %v", cont)
	}
	g.End("gone", "ended")
	_ = r.tab.Frame(tinFrame(2, 5, "k", "a"))
	if len(r.h.in) != 4 {
		t.Fatal("input of an ended gen")
	}
	if got := r.h.log(); got != "sub 1,unsub 1,sub 2,ack 5,in 1,in 2,in 3,in 4" {
		t.Fatal(got)
	}
}

// TIN.see binds keys and pastes to what the user saw; a Ctrl-C alone always goes. Anything else in it ends the connection.
func TestTermSeeOfTheInput(t *testing.T) {
	r := newTermRig()
	r.open(t, 1)
	for i, text := range []string{"a", "\x03", "a\x03"} {
		_ = r.tab.Frame(tinFrame(1, int64(i)+1, "k", text, "see", "box"))
	}
	_ = r.tab.Frame(tinFrame(1, 4, "p", "a", "see", "box"))
	_ = r.tab.Frame(tinFrame(1, 5, "k", "a"))
	_ = r.tab.Frame(tinFrame(1, 6, "k", "a", "see", "none"))
	_ = r.tab.Frame(tinFrame(1, 7, "k", "1", "see", "dialog", "saw", "Bash command\nDo you want to proceed", "sum", strings.Repeat("0a", 32)))
	_ = r.tab.Frame(tinFrame(1, 8, "k", "\x03", "see", "dialog", "saw", "a"))
	var see []string
	for _, in := range r.h.in {
		see = append(see, in.See+":"+in.Saw+in.Sum)
	}
	if want := []string{"box:", ":", "box:", "box:", ":", "none:", "dialog:Bash command\nDo you want to proceed" + strings.Repeat("0a", 32), ":"}; !slices.Equal(see, want) {
		t.Fatalf("see %q", see)
	}
	for i, bad := range [][]any{{"k", "see", ""}, {"k", "see", "x"}, {"k", "saw", "a"}, {"k", "see", "box", "saw", "a"}, {"k", "see", "none", "saw", "a"},
		{"k", "see", "dialog"}, {"k", "see", "dialog", "saw", ""}, {"k", "see", "dialog", "saw", "a#{b}"}, {"k", "see", "dialog", "saw", "a \nb"},
		{"k", "see", "dialog", "saw", strings.Repeat("a", 1025)},
		{"k", "see", "dialog", "saw", strings.Repeat("a\n", 16) + "a"}, {"k", "see", "dialog", "saw", "a", "sum", ""}, {"k", "see", "dialog", "saw", "a", "sum", strings.Repeat("A", 64)},
		{"k", "see", "dialog", "saw", "a", "sum", strings.Repeat("a", 65)}, {"k", "see", "box", "sum", strings.Repeat("a", 64)}, {"k", "sum", strings.Repeat("a", 64)}, {"m", "see", "none"}, {"r", "see", "box"}} {
		r := newTermRig()
		r.open(t, 1)
		if err := r.tab.Frame(tinFrame(1, 1, bad[0].(string), "\x03", bad[1:]...)); err == nil || len(r.h.in) != 0 {
			t.Errorf("%d %q: %v", i, bad, err)
		}
	}
}

// Nothing goes out on an ended or not yet attached gen, nor an output outside 1 B to 16 KiB; painted only ends an image.
func TestTermOutLimits(t *testing.T) {
	r := newTermRig()
	_ = r.tab.Frame(subFrame(1))
	g := r.h.g
	if g.Out([]byte("x"), true, false) {
		t.Fatal("output before attached")
	}
	g.Attached()
	g.Attached()
	if g.Out(nil, true, true) || g.Out(make([]byte, crp.MaxTermBlob+1), true, false) || len(r.out) != 1 {
		t.Fatalf("%d frames", len(r.out))
	}
	if !g.Out(make([]byte, crp.MaxTermBlob), false, true) || !g.Out([]byte("x"), false, true) {
		t.Fatal("output refused")
	}
	if r.out[1].Header["painted"] != true || r.out[2].Header["painted"] != nil {
		t.Fatalf("%v", r.out)
	}
	g.End("detached", "external")
	g.End("gone", "ended")
	if n := len(r.out); g.Out([]byte("x"), false, false) || n != 4 {
		t.Fatalf("%d frames", n)
	}
}

// Once the connection is closed nobody is answered, a running write included, and nothing new begins.
func TestTermCloseAnswersNobody(t *testing.T) {
	r := newTermRig()
	g := r.open(t, 1)
	_ = r.tab.Frame(tinFrame(1, 1, "k", "a"))
	_ = r.tab.Frame(tinFrame(1, 2, "k", "b"))
	if c := g.Begin("", r.h.in[0]); c != "" {
		t.Fatal(c)
	}
	n := len(r.out)
	if !r.tab.Active() {
		t.Fatal("an attached gen is not active")
	}
	r.tab.Close()
	if c := g.Begin("", r.h.in[1]); c != crp.ETermGen {
		t.Fatalf("a write began after the close: %q", c)
	}
	g.Done(crp.InApplied, "", r.h.in[0])
	if len(r.out) != n || r.tab.Active() || !strings.HasSuffix(r.h.log(), ",gone c-1") {
		t.Fatalf("%d frames more, active %v, %s", len(r.out)-n, r.tab.Active(), r.h.log())
	}
}

// Ended gens are forgotten once they owe nothing.
func TestTermTableForgetsEndedGens(t *testing.T) {
	r := newTermRig()
	g := r.open(t, 1)
	_ = r.tab.Frame(tinFrame(1, 1, "k", "a"))
	_ = g.Begin("", r.h.in[0])
	for gen := int64(2); gen < 50; gen++ {
		_ = r.tab.Frame(subFrame(gen))
	}
	if len(r.tab.gens) != 2 {
		t.Fatalf("%d gens kept, want the live one and the one that owes a TINACK", len(r.tab.gens))
	}
	g.Done(crp.InApplied, "", r.h.in[0])
	_ = r.tab.Frame(subFrame(50))
	if len(r.tab.gens) != 1 {
		t.Fatalf("%d gens kept", len(r.tab.gens))
	}
}

// P4: an input prints without its bytes, whatever the verb.
func TestTermInPrintsNoBytes(t *testing.T) {
	in := &TermIn{N: 7, K: "k", Blob: []byte("tajne")}
	for _, s := range []string{fmt.Sprint(in), fmt.Sprintf("%v %+v %#v %s", *in, *in, *in, *in), fmt.Sprintf("%+v %#v", in, in),
		fmt.Sprintf("%+v", []*TermIn{in}), fmt.Sprintf("%+v", []TermIn{*in})} {
		if strings.Contains(s, "tajne") || strings.Contains(s, "116 97") || strings.Contains(s, "0x74, 0x61") || !strings.Contains(s, "5 B n=7") {
			t.Fatal(s)
		}
	}
}

func termHello(t *testing.T, c io.Writer, feats ...any) {
	t.Helper()
	h := crp.Obj{"proto": []any{int64(1)}, "dev": "d", "link": "5b1e2f0c9a7d3e41", "att": int64(1), "ie": "0000000000000000",
		"app": "t", "feats": feats, "maxFrame": int64(crp.MinMaxFrame)}
	pre := fmt.Sprintf("crd-shim 1 {\"uid\":%d,\"env\":{}}\n", os.Getuid())
	if _, err := c.Write(append(append([]byte(pre), crp.Magic...), crp.MustEncode(crp.NewFrame(crp.HELLO, h, nil))...)); err != nil {
		t.Fatal(err)
	}
}

// AC-5: a panic while a TIN is handled closes that connection; the log has its type and place, not the value.
func TestTermPanicLogsNoValue(t *testing.T) {
	s := testServer(t, nil)
	h := &fakeTerm{onIn: func(in *TermIn) { panic("typed: " + string(in.Blob)) }}
	s.term, s.feats = h, offeredAll(nil, false, false, true)
	srv, cl := socketPair(t)
	done := make(chan struct{})
	go func() { s.handle(srv); close(done) }()
	termHello(t, cl, "term.pty")
	_ = cl.SetDeadline(time.Now().Add(10 * time.Second))
	if _, err := crp.SkipJunk(cl); err != nil {
		t.Fatal(err)
	}
	rd := crp.NewReader(cl, crp.S2C)
	w, err := rd.Next()
	if err != nil || fmt.Sprint(w.Header["feats"]) != "[term.pty]" {
		t.Fatalf("%v %v", w.Header, err)
	}
	send := func(f crp.Frame) {
		if _, err := cl.Write(crp.MustEncode(f)); err != nil {
			t.Fatal(err)
		}
	}
	send(subFrame(1))
	for h.log() == "" {
		time.Sleep(time.Millisecond)
	}
	h.g.Attached()
	send(tinFrame(1, 1, "k", "tajne"))
	<-done
	b, _ := os.ReadFile(s.Log.path)
	if log := string(b); !strings.Contains(log, `panic="string at `) || !strings.Contains(log, " term_test.go:") || strings.Contains(log, "tajne") {
		t.Fatalf("log %q", log)
	}
	if !strings.HasSuffix(h.log(), "in 1,gone c-0001") {
		t.Fatal(h.log())
	}
}

type panicWriter struct{}

func (panicWriter) Write(b []byte) (int, error) { panic(fmt.Errorf("wrote %q", b)) }

// The same for the writer, and for a runtime panic (an index, a nil pointer): the place is ours, not the runtime's.
func TestPanicSiteNamesTypeAndPlace(t *testing.T) {
	s := testServer(t, nil)
	w := newWriter(panicWriter{}, crp.DefaultMaxFrame, func() {})
	_ = w.send(crp.NewFrame(crp.TOUT, crp.Obj{"sid": "s", "gen": int64(1), "o": int64(5)}, []byte("tajne")))
	w.runGuarded(s.Log, "c-1")
	b, _ := os.ReadFile(s.Log.path)
	if log := string(b); !strings.Contains(log, `panic="*fmt.`) && !strings.Contains(log, `panic="*errors.`) ||
		!strings.Contains(log, "panicWriter.Write term_test.go:") || strings.Contains(log, "tajne") {
		t.Fatalf("log %q", log)
	}
	var none []int
	var g *TermGen
	for want, f := range map[string]func(){"runtime.boundsError at ": func() { _ = none[len(b)] }, "runtime.errorString at ": func() { _ = g.Sid + "x" }} {
		func() {
			defer func() {
				if got := PanicSite(recover()); !strings.HasPrefix(got, want) || !strings.Contains(got, " term_test.go:") {
					t.Errorf("%q, want %q", got, want)
				}
			}()
			f()
		}()
	}
}

// Without term.pty negotiated its frames are violations and nothing reaches the handler.
func TestTermNeedsTheFeature(t *testing.T) {
	ack := crp.NewFrame(crp.ACK, crp.Obj{"acks": map[string]any{crp.FeatTermPty: map[string]any{termSidT: map[string]any{"gen": int64(1), "o": int64(0)}}}}, nil)
	size := crp.NewFrame(crp.TSIZE, crp.Obj{"sid": termSidT, "gen": int64(1), "cols": int64(80), "rows": int64(24)}, nil)
	unsub := crp.NewFrame(crp.UNSUB, crp.Obj{"st": crp.FeatTermPty, "sid": termSidT, "gen": int64(1)}, nil)
	for _, on := range []bool{false, true} {
		h := &fakeTerm{}
		c := &conn{id: "c-1", s: &Server{term: h}, feats: map[string]bool{crp.FeatTermPty: on}}
		if on {
			c.term = NewTermTable("c-1", h, func(crp.Frame) {}, time.Now)
		}
		for _, f := range []crp.Frame{subFrame(1), ack, size, tinFrame(1, 1, "k", "a"), unsub} {
			if err := c.dispatch(f); (err == nil) != on {
				t.Errorf("feature %v, %s: %v", on, f.Type.Name(), err)
			}
		}
		if (h.log() != "") != on {
			t.Fatalf("feature %v: %s", on, h.log())
		}
	}
}

// TINACK and TSTATE overtake TOUT, and TOUT everything else.
func TestTermWriterClasses(t *testing.T) {
	var got []string
	w := newWriter(io.Discard, crp.DefaultMaxFrame, func() {})
	w.sent = func(t crp.Type) { got = append(got, t.Name()) }
	for _, f := range []crp.Frame{
		crp.NewFrame(crp.TX, crp.Obj{}, []byte("x")), crp.NewFrame(crp.EV, crp.Obj{}, []byte("x")), crp.NewFrame(crp.RPCRES, crp.Obj{}, nil),
		crp.NewFrame(crp.TOUT, crp.Obj{}, []byte("x")), termAck("s", 1, 1, 1, crp.InApplied, ""), crp.NewFrame(crp.TSTATE, crp.Obj{}, nil),
	} {
		if err := w.send(f); err != nil {
			t.Fatal(err)
		}
	}
	w.finish()
	w.run()
	if strings.Join(got, " ") != "TINACK TSTATE TOUT RPCRES EV TX" {
		t.Fatal(got)
	}
}

// stopTerm answers three inputs when it is stopped, like a handler with a running batch.
type stopTerm struct {
	fakeTerm
	c *conn
}

func (h *stopTerm) Stop(code string) {
	for i := range int64(3) {
		_ = h.c.w.send(termAck("s", 1, i+1, i+1, crp.InApplied, ""))
	}
}

// AC-10: the TINACKs of a stop are written before the BYE also on a connection without in.once.
func TestStopWritesTheTinacksBeforeTheBye(t *testing.T) {
	pr, pw := io.Pipe()
	c := &conn{id: "c-1", feats: map[string]bool{crp.FeatTermPty: true}}
	c.w = newWriter(pw, crp.DefaultMaxFrame, func() { pw.Close() })
	go c.w.run()
	got := make(chan int, 1)
	go func() {
		time.Sleep(50 * time.Millisecond) // a slow link
		b, _ := io.ReadAll(pr)
		got <- bytes.Count(b, []byte(`"st":"applied"`))
	}()
	(&Server{term: &stopTerm{c: c}}).stopWork(crp.EShutdown, []*conn{c})
	bye := ShutdownBye()
	c.w.terminate(&bye)
	if n := <-got; n != 3 {
		t.Fatalf("%d TINACKs before the BYE", n)
	}
}

// crd-term.off stops the terminal alone; crd.off stops it with the rest, and taking one away does not undo the other.
func TestTermOffSwitches(t *testing.T) {
	s := testServer(t, nil)
	h := &fakeTerm{}
	s.term = h
	s.setTermOff(false)
	s.setTermOff(true)
	s.setTermOff(true)
	if s.Off() {
		t.Fatal("crd-term.off switched all of crd off")
	}
	s.setOff(true)
	s.setOff(false) // crd-term.off is still there
	s.setTermOff(false)
	s.setOff(true)
	s.setTermOff(true)
	s.setTermOff(false) // crd.off is still there
	s.setOff(false)
	want := "refuse E_OFF,refuse E_OFF,stop E_OFF,resume,refuse E_OFF,stop E_OFF,refuse E_OFF,resume"
	if got := h.log(); got != want {
		t.Fatalf("got  %s\nwant %s", got, want)
	}
}

func TestWatchOffSeesCrdTermOff(t *testing.T) {
	s := testServer(t, nil)
	dir := filepath.Dir(s.Log.path)
	s.P = Paths{CR: dir, Off: filepath.Join(dir, "crd.off"), TermOff: filepath.Join(dir, "crd-term.off")}
	h := &fakeTerm{}
	s.term = h
	go s.watchOff()
	defer close(s.stop)
	wait := func(want string) {
		t.Helper()
		for until := time.Now().Add(5 * time.Second); h.log() != want; time.Sleep(5 * time.Millisecond) {
			if time.Now().After(until) {
				t.Fatalf("got %q, want %q", h.log(), want)
			}
		}
	}
	if err := os.WriteFile(s.P.TermOff, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	wait("refuse E_OFF")
	if err := testenv.SafeRemoveAll(s.P.TermOff); err != nil {
		t.Fatal(err)
	}
	wait("refuse E_OFF,resume")
}

// The provider's loop counts for the watchdog and its numbers for the stats line; tx learns of an attached terminal.
func TestTermHealthStatsAndActive(t *testing.T) {
	s := testServer(t, nil)
	s.hbAcc.Store(time.Now().UnixNano())
	if !s.Healthy() {
		t.Fatal("not healthy without a terminal")
	}
	h := &fakeTerm{}
	s.term = h
	if s.Healthy() {
		t.Fatal("a dead terminal handler is healthy")
	}
	if l := s.StatsLine(); !strings.Contains(l, " term_attaches=3 rss_kb=") {
		t.Fatal(l)
	}
	env := &Env{}
	c := &conn{id: "c-1", s: s, feats: map[string]bool{}}
	if env.TermActive(c) || env.TermActive(nil) {
		t.Fatal("active without term.pty")
	}
	c.term = NewTermTable("c-1", h, func(crp.Frame) {}, time.Now)
	_ = c.term.Frame(subFrame(1))
	if env.TermActive(c) {
		t.Fatal("active before attached")
	}
	h.g.Attached()
	if !env.TermActive(c) {
		t.Fatal("not active")
	}
	h.g.End("gone", "ended")
	if env.TermActive(c) {
		t.Fatal("active after the end")
	}
}

// The reader and the terminal work on one gen at once (go test -race); every input gets exactly one answer, in order.
func TestTermGenConcurrently(t *testing.T) {
	const n = 400
	var mu sync.Mutex
	next, bad := int64(1), ""
	h := &fakeTerm{}
	tab := NewTermTable("c-1", h, func(f crp.Frame) {
		if f.Type == crp.TINACK {
			mu.Lock()
			from, _ := crp.Int(f.Header, "from")
			to, _ := crp.Int(f.Header, "n")
			if from != next {
				bad = fmt.Sprintf("%d after %d", from, next-1)
			}
			next = to + 1
			mu.Unlock()
		}
	}, time.Now)
	queue := make(chan *TermIn, n)
	h.onIn = func(in *TermIn) { queue <- in }
	_ = tab.Frame(subFrame(1))
	g := h.g
	g.Attached()
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		for in := range queue {
			if g.Begin("", in) == "" {
				g.Done(crp.InApplied, "", in)
			}
		}
	}()
	go func() {
		defer wg.Done()
		for i := range n {
			g.Out([]byte("x"), i%20 == 0, i%20 == 19)
			g.Take()
			_ = tab.Active()
		}
	}()
	for i := range int64(n) {
		if err := tab.Frame(tinFrame(1, i+1, []string{"k", "r"}[i%2], "a")); err != nil {
			t.Fatal(err)
		}
		_ = tab.Ack(crp.Obj{termSidT: map[string]any{"gen": int64(1), "o": int64(0)}})
	}
	close(queue)
	wg.Wait()
	if bad != "" || next != n+1 {
		t.Fatalf("answered up to %d of %d, %s", next-1, n, bad)
	}
}

// A Ctrl-C meant for one pane never goes into another, not even when the new one's image was shown in between.
func TestTermCtrlCStaysWithItsPane(t *testing.T) {
	r := newTermRig()
	g := r.open(t, 1)
	_ = r.tab.Frame(tinFrame(1, 1, "k", "\x03"))
	g.Rebind()
	g.Out([]byte("other"), true, true)
	if err := r.tab.Ack(crp.Obj{termSidT: map[string]any{"gen": int64(1), "o": int64(10)}}); err != nil {
		t.Fatal(err)
	}
	_ = r.tab.Frame(tinFrame(1, 2, "k", "\x03"))
	if c := g.Begin("", r.h.in[0]); c != crp.ETermPane {
		t.Fatalf("the Ctrl-C of the old pane: %q", c)
	}
	if c := g.Begin("", r.h.in[1]); c != "" {
		t.Fatalf("the Ctrl-C of the new pane: %q", c)
	}
}

// A refused piece closes the paste: keys behind it are refused, not a violation, and the next piece begins a new paste.
func TestTermHoleClosesThePaste(t *testing.T) {
	r := newTermRig()
	g := r.open(t, 1)
	_ = r.tab.Frame(tinFrame(1, 1, "p", "a", "more", true))
	if c := g.Begin(crp.EPaneMode, r.h.in[0]); c != crp.EPaneMode {
		t.Fatal(c)
	}
	if err := r.tab.Frame(tinFrame(1, 2, "k", "a")); err != nil {
		t.Fatal(err)
	}
	if c := g.Begin("", r.h.in[1]); c != crp.ETermHalt {
		t.Fatalf("a key behind the hole: %q", c)
	}
	_ = r.tab.Frame(tinFrame(1, 3, "p", "a"))
	if r.h.in[2].Cont {
		t.Fatal("goes on with the paste that was refused")
	}
}

// heapMiB is what is reachable now.
func heapMiB() int64 {
	var m runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&m)
	return int64(m.HeapAlloc) >> 20
}

// acks lists the TINACKs sent since the frame number from.
func (r *termRig) acks(from int) string {
	var got []string
	for _, f := range r.out[from:] {
		if f.Type == crp.TINACK {
			code, _ := crp.Str(f.Header, "code")
			got = append(got, strings.TrimSpace(fmt.Sprintf("%v-%v %v %s", f.Header["from"], f.Header["n"], f.Header["st"], code)))
		}
	}
	return strings.Join(got, ",")
}

// Behind a running write inputs wait for their TINACK, but one with its result holds neither its bytes nor a record.
func TestTermOwedHoldsNoBytes(t *testing.T) {
	big := strings.Repeat("x", crp.MaxTermBlob)
	for _, tc := range []struct {
		name string
		n    int64 // inputs behind the running write
		do   func(r *termRig, g *TermGen, in crp.Frame, i int64) error
		end  func(r *termRig, g *TermGen)
		owed int
		want string
	}{
		{"of an ended gen", 20000, func(r *termRig, g *TermGen, in crp.Frame, i int64) error {
			if i == 0 {
				g.End("", "")
			}
			return r.tab.Frame(in)
		}, func(*termRig, *TermGen) {}, 2, "1-1 applied,2-20001 refused E_TERM_GEN"},
		{"waiting when the gen ends", 3000, func(r *termRig, g *TermGen, in crp.Frame, i int64) error {
			return r.tab.Frame(in)
		}, func(r *termRig, g *TermGen) { g.End("refused", crp.EOff) }, 2, "1-1 applied,2-3001 refused E_OFF"},
		{"refused by Begin", 20000, func(r *termRig, g *TermGen, in crp.Frame, i int64) error {
			err := r.tab.Frame(in)
			g.Begin(crp.EBusy, r.h.in[0])
			r.h.in = nil
			return err
		}, func(*termRig, *TermGen) {}, 3, "1-1 applied,2-2 refused E_BUSY,3-20001 refused E_TERM_HALT"},
		{"replies that overtook it", 20000, func(r *termRig, g *TermGen, in crp.Frame, i int64) error {
			in.Header["k"] = "r"
			err := r.tab.Frame(in)
			if c := g.Begin("", r.h.in[0]); c != "" {
				t.Fatal(c)
			}
			g.Done(crp.InApplied, "", r.h.in[0])
			r.h.in = nil
			return err
		}, func(*termRig, *TermGen) {}, 2, "1-20001 applied"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r := newTermRig()
			g := r.open(t, 1)
			_ = r.tab.Frame(tinFrame(1, 1, "k", "a"))
			running := r.h.in[0]
			if c := g.Begin("", running); c != "" {
				t.Fatal(c)
			}
			r.h.in = nil
			sent, before := len(r.out), heapMiB()
			for i := range tc.n {
				if err := tc.do(r, g, tinFrame(1, i+2, "k", big), i); err != nil {
					t.Fatalf("input %d: %v", i+2, err)
				}
			}
			tc.end(r, g)
			r.h.in = nil // the handler has let go of its queue
			if got := heapMiB() - before; got > 4 {
				t.Errorf("%d inputs hold %d MiB", tc.n, got)
			}
			if len(g.owed) != tc.owed {
				t.Errorf("%d records", len(g.owed))
			}
			if got := r.acks(sent); got != "" {
				t.Fatalf("answered before the running write: %s", got)
			}
			g.Done(crp.InApplied, "", running)
			if got := r.acks(sent); got != tc.want {
				t.Fatalf("got %s, want %s", got, tc.want)
			}
		})
	}
}

// More than MaxTermOwed records are a violation: inputs without a result, and those of an ended gen whose n do not join.
func TestTermOwedIsBounded(t *testing.T) {
	for _, ended := range []bool{false, true} {
		r := newTermRig()
		g := r.open(t, 1)
		_ = r.tab.Frame(tinFrame(1, 1, "k", "a"))
		_ = g.Begin("", r.h.in[0])
		step := int64(1)
		if ended {
			g.End("", "")
			step = 2
		}
		for i := int64(1); i < 4096; i++ {
			if err := r.tab.Frame(tinFrame(1, 1+i*step, "k", "a")); err != nil {
				t.Fatalf("ended %v, input %d: %v", ended, i+1, err)
			}
		}
		if err := r.tab.Frame(tinFrame(1, 1+4096*step, "k", "a")); err != errTermOwed {
			t.Fatalf("ended %v: %v", ended, err)
		}
		if len(g.owed) != 4096 {
			t.Fatalf("ended %v: %d records", ended, len(g.owed))
		}
	}
}

// Behind a hole nothing is typed that came before the renewed image, even when it is decided after its ACK. The code says
// E_TERM_HALT: the client counts it to the hole, not to a new lock.
func TestTermInputOfTheStopStaysHalted(t *testing.T) {
	r := newTermRig()
	g := r.open(t, 1)
	_ = r.tab.Frame(tinFrame(1, 1, "k", "a"))
	if c := g.Begin(crp.EPaneMode, r.h.in[0]); c != crp.EPaneMode {
		t.Fatal(c)
	}
	_ = r.tab.Frame(crp.NewFrame(crp.TSIZE, crp.Obj{"sid": termSidT, "gen": int64(1), "cols": int64(80), "rows": int64(24), "renew": true}, nil))
	_ = r.tab.Frame(tinFrame(1, 2, "k", "b")) // on its way when the client asked
	g.Out([]byte("again"), true, true)
	if err := r.tab.Ack(crp.Obj{termSidT: map[string]any{"gen": int64(1), "o": int64(10)}}); err != nil {
		t.Fatal(err)
	}
	if p, stop, _ := g.Trace(); p != 0 || stop != "no" {
		t.Fatalf("not renewed: %d %s", p, stop)
	}
	if c := g.Begin("", r.h.in[1]); c != crp.ETermHalt {
		t.Fatalf("got %q", c)
	}
}

// Results are told together only when both st and code are the same.
func TestTermOwedJoinsOnlyTheSameResult(t *testing.T) {
	r := newTermRig()
	g := r.open(t, 1)
	for i, k := range []string{"r", "m", "m", "m", "m"} {
		_ = r.tab.Frame(tinFrame(1, int64(i)+1, k, "a"))
	}
	if c := g.Begin("", r.h.in...); c != "" {
		t.Fatal(c)
	}
	sent := len(r.out)
	g.Done(crp.InRefused, crp.ETimeout, r.h.in[1])
	g.Done(crp.InUnknown, crp.ETimeout, r.h.in[2], r.h.in[3])
	g.Done(crp.InUnknown, crp.EInPartial, r.h.in[4])
	g.Done(crp.InApplied, "", r.h.in[0])
	if got := r.acks(sent); got != "1-1 applied,2-2 refused E_TIMEOUT,3-4 unknown E_TIMEOUT,5-5 unknown E_IN_PARTIAL" {
		t.Fatal(got)
	}
}

// The ACK of an image opens the lock only while its size is the last one the client asked for; else another image comes.
func TestTermImageOfAnOlderSize(t *testing.T) {
	size := func(r *termRig, cols, rows int64) {
		if err := r.tab.Frame(crp.NewFrame(crp.TSIZE, crp.Obj{"sid": termSidT, "gen": int64(1), "cols": cols, "rows": rows}, nil)); err != nil {
			t.Fatal(err)
		}
	}
	for _, tc := range []struct {
		name    string
		do      func(r *termRig, g *TermGen)
		open    bool
		painted bool
	}{
		{"the same size", func(r *termRig, g *TermGen) {
			g.Out([]byte("a"), true, false)
			size(r, 80, 24)
			g.Out([]byte("b"), false, true)
		}, true, true},
		{"during the image", func(r *termRig, g *TermGen) {
			g.Out([]byte("a"), true, false)
			size(r, 81, 24)
			g.Out([]byte("b"), false, true)
		}, false, true},
		{"rows, before the ACK", func(r *termRig, g *TermGen) { g.Out([]byte("ab"), true, true); size(r, 80, 25) }, false, true},
		{"there and back", func(r *termRig, g *TermGen) { g.Out([]byte("ab"), true, true); size(r, 80, 25); size(r, 80, 24) }, false, true},
		{"before the image, not taken", func(r *termRig, g *TermGen) { size(r, 80, 25); g.Out([]byte("ab"), true, true) }, false, false},
		{"columns only, not taken", func(r *termRig, g *TermGen) { size(r, 81, 24); g.Out([]byte("ab"), true, true) }, false, false},
		{"before the image, taken", func(r *termRig, g *TermGen) { size(r, 80, 25); g.Take(); g.Out([]byte("ab"), true, true) }, true, true},
	} {
		for _, first := range []bool{true, false} {
			t.Run(fmt.Sprint(tc.name, " first=", first), func(t *testing.T) {
				r := newTermRig()
				if first {
					_ = r.tab.Frame(subFrame(1))
					r.h.g.Attached()
				} else {
					r.open(t, 1)
				}
				g := r.h.g
				tc.do(r, g)
				if got := r.out[len(r.out)-1].Header["painted"] == true; got != tc.painted {
					t.Error("painted", got)
				}
				ack := func() bool {
					_ = r.tab.Ack(crp.Obj{termSidT: map[string]any{"gen": int64(1), "o": g.sent}})
					p, _, _ := g.Trace()
					return p == 0
				}
				if got := ack(); got != tc.open {
					t.Fatal("open", got)
				}
				if k := g.Take(); !tc.open && !k.Redraw {
					t.Fatal("no other image is asked for")
				}
				g.Out([]byte("ab"), true, true)
				if !ack() {
					t.Fatal("locked behind the image of the last size")
				}
			})
		}
	}
}
