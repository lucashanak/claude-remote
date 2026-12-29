package goldentest

import (
	"encoding/hex"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// The vectors of term.pty (B7): modelInput.steps go through the daemon's own TermTable and TermGen. The frames they send
// must be the recorded ones, byte for byte and in order, and the lock and the stop behind every step those of the trace.

// termRec is a terminal that does nothing by itself: the steps play its part.
type termRec struct {
	gens map[int64]*daemon.TermGen
	ins  map[int64]map[int64]*daemon.TermIn // gen -> n
}

func (r *termRec) Sub(g *daemon.TermGen) {
	r.gens[g.Gen], r.ins[g.Gen] = g, map[int64]*daemon.TermIn{}
}
func (r *termRec) Unsub(*daemon.TermGen)                   {}
func (r *termRec) Ack(*daemon.TermGen, int64)              {}
func (r *termRec) In(g *daemon.TermGen, in *daemon.TermIn) { r.ins[g.Gen][in.N] = in }
func (r *termRec) Size(*daemon.TermGen)                    {}
func (r *termRec) Gone(string)                             {}
func (r *termRec) Refuse(string)                           {}
func (r *termRec) Stop(string)                             {}
func (r *termRec) Resume()                                 {}
func (r *termRec) Stats(func(k, v string))                 {}
func (r *termRec) Heartbeat() time.Time                    { return time.Now() }
func (r *termRec) of(gen int64, ns []any) (in []*daemon.TermIn) { // the inputs of a step
	for _, n := range ns {
		in = append(in, r.ins[gen][n.(int64)])
	}
	return in
}

type termSide struct {
	rec *termRec
	tab *daemon.TermTable
}

func playTerm(t *testing.T, v *Vector) (trace, took []any) {
	t.Helper()
	x, err := crp.ParseValue(v.ModelInput["steps"])
	if err != nil {
		t.Fatal(err)
	}
	var want []VFrame
	for _, f := range v.Frames {
		if f.Dir == "s2c" && f.TypeName != "WELCOME" {
			want = append(want, f)
		}
	}
	sides, n, hold := map[string]*termSide{}, 0, false
	var held []crp.Frame
	out := func(f crp.Frame) {
		if n >= len(want) {
			t.Fatalf("a frame nobody recorded: %s %s", f.Type.Name(), crp.MustCanon(f.Header))
		}
		sameFrame(t, v.ID, f, want[n])
		n++
	}
	side := func(conn string) *termSide {
		if sides[conn] == nil {
			rec := &termRec{map[int64]*daemon.TermGen{}, map[int64]map[int64]*daemon.TermIn{}}
			send := func(f crp.Frame) {
				if hold {
					held = append(held, f)
					return
				}
				out(f)
			}
			sides[conn] = &termSide{rec, daemon.NewTermTable(conn, rec, send, time.Now)}
		}
		return sides[conn]
	}
	for i, x := range x.([]any) {
		s := x.(map[string]any)
		conn, _ := crp.Str(s, "conn")
		if conn == "" {
			conn = "A"
		}
		sd := side(conn)
		gen, _ := crp.Int(s, "gen")
		ns, _ := s["ns"].([]any)
		op, _ := crp.Str(s, "do")
		g, in := sd.rec.gens[gen], sd.rec.of(gen, ns)
		code, _ := crp.Str(s, "code")
		switch op {
		case "":
			at, _ := crp.Int(s, "frame")
			f := v.Frames[at]
			if v.Frames[0].TypeName == "HELLO" {
				f = v.Frames[at+2]
			}
			h := header(t, f)
			gen, _ = crp.Int(h, "gen")
			if f.TypeName == "ACK" {
				a, _ := crp.Sub(h, "acks")
				a, _ = crp.Sub(a, crp.FeatTermPty)
				for _, o := range a {
					gen, _ = crp.Int(o.(map[string]any), "gen")
				}
				err = sd.tab.Ack(a)
			} else {
				var blob []byte
				if f.BlobHex != nil {
					blob, _ = hex.DecodeString(*f.BlobHex)
				}
				typ, _ := crp.TypeByName(f.TypeName)
				err = sd.tab.Frame(crp.NewFrame(typ, h, blob))
			}
			if err != nil {
				out(daemon.Bye(crp.EProto, err.Error()))
			}
			g = sd.rec.gens[gen]
		case "attach":
			g.Attached()
		case "out":
			b, _ := crp.Str(s, "blobHex")
			blob, _ := hex.DecodeString(b)
			start, _ := crp.Bool(s, "start")
			end, _ := crp.Bool(s, "end")
			hold, _ = crp.Bool(s, "hold")
			if !g.Out(blob, start, end) {
				t.Fatalf("step %d: output refused", i)
			}
			hold = false
		case "release":
			for _, f := range held {
				out(f)
			}
			held = nil
		case "rebind":
			g.Rebind()
		case "begin":
			found, _ := crp.Str(s, "found")
			if got := g.Begin(found, in...); got != code {
				t.Fatalf("step %d: Begin %q, recorded %q", i, got, code)
			}
		case "done":
			st, _ := crp.Str(s, "st")
			g.Done(st, code, in...)
		case "take":
			k := g.Take()
			took = append(took, map[string]any{"cols": int64(k.Cols), "rows": int64(k.Rows), "resize": k.Resize, "redraw": k.Redraw})
		case "end":
			state, _ := crp.Str(s, "state")
			reason, _ := crp.Str(s, "reason")
			g.End(state, reason)
		default:
			t.Fatalf("step %q", op)
		}
		if g == nil {
			trace = append(trace, nil)
		} else if p, stop, live := g.Trace(); live {
			trace = append(trace, []any{p, stop})
		} else {
			trace = append(trace, nil)
		}
	}
	if n != len(want) {
		t.Fatalf("%d frames sent, %d recorded", n, len(want))
	}
	return trace, took
}

func rankJSON() (all []any) {
	for _, g := range daemon.TermRank() {
		group := []any{}
		for _, c := range g {
			group = append(group, c)
		}
		all = append(all, group)
	}
	return all
}

func init() {
	celekPresent["celek7"] = true
	for id, row := range owners {
		if row["trace"] != "celek7" {
			continue
		}
		register("celek7", id, "trace", func(t *testing.T, v *Vector) {
			trace, _ := playTerm(t, v)
			sameJSON(t, "trace", trace, expectJSON(t, v, "trace"))
		})
		if row["took"] != "" {
			register("celek7", id, "took", func(t *testing.T, v *Vector) {
				_, took := playTerm(t, v)
				sameJSON(t, "took", took, expectJSON(t, v, "took"))
			})
		}
	}
	register("celek7", "51-term-pty-attach", "negotiation", func(t *testing.T, v *Vector) {
		n := negotiateRef(t, v, firstHello(t, v, "A"))
		sameJSON(t, "negotiation", negJSON(n), expectJSON(t, v, "negotiation"))
		if n := daemon.Negotiate(firstHello(t, v, "A"), 1, 1, daemon.ProductFeats, crp.DefaultMaxFrame); strings.Join(n.Feats, " ") != "ev tx in.once term.pty rpc.exec gzip" {
			t.Fatalf("crd negotiates %v", n.Feats)
		}
	})
	register("celek7", "53-term-pty-input", "codes", func(t *testing.T, v *Vector) {
		codes := expectJSON(t, v, "codes").(map[string]any)
		sent := map[string]map[string]bool{crp.InRefused: {}, crp.InUnknown: {}}
		for _, f := range framesOf(v, "", "s2c", "TINACK") {
			h := header(t, f)
			if st, _ := crp.Str(h, "st"); st != crp.InApplied {
				c, _ := crp.Str(h, "code")
				sent[st][c] = true
			}
		}
		for st, want := range map[string][]string{
			crp.InRefused: {crp.ETermLocked, crp.ETermScroll, crp.ETermPane, crp.ETermHalt, crp.ETermGen, crp.EPaneMode, crp.EBusy, crp.EInExpired,
				crp.EInSize, crp.EInUnsupport, crp.EInUTF8, crp.ENoSession, crp.ETmuxSocket, crp.EOff, crp.EShutdown},
			crp.InUnknown: {crp.ETimeout, crp.EInPartial},
		} {
			rec := codes[st].(map[string]any)
			for _, c := range want {
				if _, ok := rec[c]; !ok || !sent[st][c] {
					t.Errorf("%s %s: in the table %v, sent %v", st, c, ok, sent[st][c])
				}
			}
			if len(rec) != len(want) || len(sent[st]) != len(want) {
				t.Errorf("%s: %d codes in the table, %d sent, %d known", st, len(rec), len(sent[st]), len(want))
			}
		}
	})
	register("celek7", "53-term-pty-input", "rank", func(t *testing.T, v *Vector) {
		all := rankJSON()
		sameJSON(t, "rank", all[:len(all)-1], expectJSON(t, v, "rank"))
	})
	register("celek7", "70-term-pty-see", "rank", func(t *testing.T, v *Vector) { // what comes behind that of 53
		all := rankJSON()
		sameJSON(t, "rank", all[len(all)-1:], expectJSON(t, v, "rank"))
	})
	register("celek7", "70-term-pty-see", "screens", func(t *testing.T, v *Vector) {
		for _, c := range expectJSON(t, v, "screens").([]any) {
			c := c.(map[string]any)
			var rows []string
			for _, r := range c["rows"].([]any) {
				rows = append(rows, r.(string))
			}
			see, _ := c["see"].(string)
			sum, _ := c["sum"].(string)
			if gotSee, got := tmuxgate.DialogSum(rows); got != sum || gotSee != see {
				t.Errorf("%s: %q %q, want %q %q", c["note"], gotSee, got, see, sum)
			}
		}
	})
	register("celek7", "70-term-pty-see", "codes", func(t *testing.T, v *Vector) {
		rec := expectJSON(t, v, "codes").(map[string]any)[crp.InRefused].(map[string]any)
		if _, ok := rec[crp.ETermSeen]; !ok || len(rec) != 1 {
			t.Error(rec)
		}
	})
	register("celek7", "70-term-pty-see", "negotiation", func(t *testing.T, v *Vector) {
		n := negotiateRef(t, v, firstHello(t, v, "A"))
		sameJSON(t, "negotiation", negJSON(n), expectJSON(t, v, "negotiation"))
		if n := daemon.Negotiate(firstHello(t, v, "A"), 1, 1, daemon.ProductFeats, crp.DefaultMaxFrame); strings.Join(n.Feats, " ") != "ev tx in.once term.pty term.see rpc.exec gzip" {
			t.Fatalf("crd negotiates %v", n.Feats)
		}
	})
	register("celek7", "57-term-pty-end", "reasons", func(t *testing.T, v *Vector) {
		var got []string
		for _, f := range framesOf(v, "", "s2c", "TSTATE") {
			h := header(t, f)
			st, _ := crp.Str(h, "state")
			if r, ok := crp.Str(h, "reason"); ok && !slices.Contains(got, st+" "+r) {
				got = append(got, st+" "+r)
			}
		}
		var want []string
		for _, r := range []string{crp.ENoSession, crp.ETmuxSocket, crp.EOff, crp.EShutdown, crp.EBusy, crp.ETermTmux, crp.ETermImage, crp.ETermFault} {
			want = append(want, "refused "+r)
		}
		want = append(want, "detached external", "gone ended", "gone server-changed")
		slices.Sort(got)
		slices.Sort(want)
		if strings.Join(got, ",") != strings.Join(want, ",") {
			t.Fatalf("recorded %v, known %v", got, want)
		}
		n := 0
		for _, rs := range expectJSON(t, v, "reasons").(map[string]any) {
			n += len(rs.([]any))
		}
		if n != len(want) {
			t.Fatalf("%d reasons in the table, %d known", n, len(want))
		}
	})
}
