package goldentest

import (
	"bytes"
	"encoding/hex"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/input"
	"github.com/lucashanak/claude-remote/crd/internal/input/inputtest"
)

// The vectors of in.once (B6): the recorded INs go through the real handler and its plan on a fake tmux; the INACK
// frames, byte for byte, and the writes must be the recorded ones.

// putInto brings the fake into the state that gives the recorded result.
func putInto(t *testing.T, f *inputtest.Fake, h *input.Handler, code string) {
	t.Helper()
	switch code {
	case "", crp.EInUnsupport, crp.EInSize, crp.EInUTF8, crp.EBusy:
	case crp.EInExpired:
		f.Sleep(10*time.Second + time.Millisecond)
	case crp.ENoSession:
		f.NoSession = true
	case crp.EPaneCmd:
		f.NotClaude = true
	case crp.EDialog:
		f.Box = ""
		s, _ := f.Look("")
		s.Rows = " Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n esc to cancel\n"
		f.Screen = &s
	case crp.EPaneMode:
		f.Modes = []string{"tree-mode"}
	case crp.EDraft:
		f.Box = "koncept"
	case crp.ENoPrompt:
		s, _ := f.Look("")
		s.Rows = "\n"
		f.Screen = &s
	case crp.ETmuxSocket:
		f.Fail["load"] = inputtest.ErrTmux
	case crp.EOff, crp.EShutdown:
		h.Stop(code)
	case crp.EInStayed:
		f.Swallow = true
	case crp.EInPartial:
		f.Fail["paste"] = inputtest.ErrTmux
	default:
		t.Fatalf("no state for %s", code)
	}
}

func inFrame(t *testing.T, f VFrame) crp.Frame {
	t.Helper()
	b, err := hex.DecodeString(*f.BlobHex)
	if err != nil {
		t.Fatal(err)
	}
	return crp.NewFrame(crp.IN, header(t, f), b)
}

// playOnce sends the recorded INs in order; every INACK is compared as it comes. It returns the steps of each IN.
func playOnce(t *testing.T, v *Vector, fresh bool) [][]inputtest.Step {
	t.Helper()
	ins, acks := framesOf(v, "", "c2s", "IN"), framesOf(v, "", "s2c", "INACK")
	if len(ins) == 0 || len(ins) != len(acks) {
		t.Fatalf("%d IN, %d INACK", len(ins), len(acks))
	}
	var out [][]inputtest.Step
	f := inputtest.New()
	h := f.Handler()
	conns := map[string]*inputtest.Conn{}
	for i := range ins {
		if fresh { // each refusal is a state of its own; the counter is played by vector 49
			f = inputtest.New()
			h, conns = f.Handler(), map[string]*inputtest.Conn{}
		}
		// the hand-over of the vector: exp is 10 s after it for a text, 4 s for an Escape
		exp, _ := crp.Int(header(t, ins[i]), "exp")
		lead := 10 * time.Second
		if *ins[i].BlobHex == "1b" {
			lead = 4 * time.Second
		}
		f.Set(time.UnixMilli(exp).Sub(inputtest.Start) - lead)
		c := conns[ins[i].Conn]
		if c == nil {
			c = inputtest.NewConn(ins[i].Conn)
			conns[ins[i].Conn] = c
		}
		fr := inFrame(t, ins[i])
		code, _ := crp.Str(header(t, acks[i]), "code")
		putInto(t, f, h, code)
		if code == crp.EBusy {
			sid, _ := crp.Str(fr.Header, "sid")
			release := make(chan struct{})
			held, f := false, f // the plan it holds ends after f has moved on to the next IN
			f.On = func(string) {
				if !held {
					held = true
					f.Unlock()
					<-release
					f.Lock()
				}
			}
			for k := range int64(input.MaxWaitHost) + 1 { // one runs, 32 wait, 8 to a connection
				o := inputtest.NewConn("fill")
				h.In(o, inputtest.IN(sid, k+1, inputtest.Start.Add(time.Second).UnixMilli(), "x\r"))
				if k == 0 {
					for ; ; time.Sleep(time.Millisecond) {
						f.Lock()
						ok := held
						f.Unlock()
						if ok {
							break
						}
					}
				}
			}
			defer close(release)
		}
		f.Lock()
		n := len(f.Steps)
		f.Unlock()
		h.In(c, fr)
		sameFrame(t, v.ID, c.Ack(t), acks[i])
		for code != crp.EBusy && !h.Idle() {
			time.Sleep(time.Millisecond)
		}
		f.Lock()
		out = append(out, append([]inputtest.Step(nil), f.Steps[n:]...))
		f.Unlock()
	}
	return out
}

func init() {
	celekPresent["celek6"] = true
	for id, fresh := range map[string]bool{"46-in-once-applied": false, "47-in-once-refused": true, "48-in-once-unknown": true,
		"49-in-once-dup": false, "50-in-once-escape": false} {
		register("celek6", id, "statuses", func(t *testing.T, v *Vector) {
			steps := playOnce(t, v, fresh)
			var got []any
			for i, a := range framesOf(v, "", "s2c", "INACK") {
				h := header(t, a)
				delete(h, "sid")
				delete(h, "iseq")
				got = append(got, map[string]any(h))
				if h["st"] == crp.InRefused || h["st"] == crp.InDup {
					for _, s := range steps[i] {
						if len(s.Tmux) > 0 && s.Tmux[0] != "load-buffer" {
							t.Errorf("%v wrote %v", h, s.Tmux)
						}
					}
				}
			}
			sameJSON(t, "statuses", got, expectJSON(t, v, "statuses"))
		})
	}
	for _, id := range []string{"46-in-once-applied", "50-in-once-escape"} {
		register("celek6", id, "writes", func(t *testing.T, v *Vector) {
			var got []any
			for _, steps := range playOnce(t, v, false) {
				ws := []any{}
				for _, s := range steps {
					w := map[string]any{}
					if s.Tmux == nil {
						w["sleepMs"] = s.SleepMs
					} else {
						var argv []any
						for _, a := range s.Tmux {
							if strings.HasPrefix(a, "crp-in-") && len(a) == 23 {
								a = "crp-in-0f1e2d3c4b5a6978" // random in the plan, fixed in the vector (modelInput.buf)
							}
							argv = append(argv, a)
						}
						w["tmux"] = argv
						if s.Tmux[0] == "load-buffer" {
							w["stdin"] = s.Stdin
						}
					}
					ws = append(ws, w)
				}
				got = append(got, ws)
			}
			sameJSON(t, "writes", got, expectJSON(t, v, "writes"))
		})
	}
	register("celek6", "47-in-once-refused", "blobs", func(t *testing.T, v *Vector) {
		for _, x := range expectJSON(t, v, "blobs").([]any) {
			o := x.(map[string]any)
			fill, _ := hex.DecodeString(o["fillHex"].(string))
			tail, _ := hex.DecodeString(o["tailHex"].(string))
			want, _ := o["code"].(string)
			if got := input.CheckBlob(append(bytes.Repeat(fill, int(o["fill"].(int64))), tail...)); got != want {
				t.Errorf("%v: %q, recorded %q", o["why"], got, want)
			}
		}
	})
	register("celek6", "47-in-once-refused", "codes", func(t *testing.T, v *Vector) {
		var got, want []string
		for _, x := range expectJSON(t, v, "codes").([]any) {
			want = append(want, x.(map[string]any)["code"].(string))
		}
		got = []string{crp.EInUnsupport, crp.EInSize, crp.EInUTF8, crp.EInExpired, crp.ENoSession, crp.EPaneCmd, crp.EDialog,
			crp.EPaneMode, crp.EDraft, crp.ENoPrompt, crp.ETmuxSocket, crp.EBusy, crp.EOff, crp.EShutdown}
		if strings.Join(got, " ") != strings.Join(want, " ") {
			t.Fatalf("crd refuses with %v, recorded %v", got, want)
		}
	})
	register("celek6", "48-in-once-unknown", "codes", func(t *testing.T, v *Vector) {
		sameJSON(t, "codes", []any{crp.EInStayed, crp.EInPartial}, expectJSON(t, v, "codes"))
	})
	register("celek6", "49-in-once-dup", "typed", func(t *testing.T, v *Vector) {
		var got []any
		ins := framesOf(v, "", "c2s", "IN")
		for i, steps := range playOnce(t, v, false) {
			if len(steps) > 0 {
				got = append(got, header(t, ins[i])["iseq"])
			}
		}
		sameJSON(t, "typed", got, expectJSON(t, v, "typed"))
	})
}
