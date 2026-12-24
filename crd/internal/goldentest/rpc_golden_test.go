package goldentest

import (
	"encoding/hex"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/client"
	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/rpc"
)

// Celek R: rpc exec. deny_scan (the port of gen.py) against the recorded verdicts of vectors 17–23, 38 and 39; the
// RPCRES/RPCPART bytes of 17–23 and 40 rebuilt by rpc's builders (ResultFrames with a piece size: 18 cuts at 100 B).
// Vectors 65-69 (rpc.cmd): the rules, the templates and the verdicts of rpc.Refused and rpc.Admit.

// denyOf returns the recorded rule ("" = allowed) of an expect value: null or a string.
func denyOf(t *testing.T, x any) string {
	t.Helper()
	switch r := x.(type) {
	case nil:
		return ""
	case string:
		return r
	}
	t.Fatalf("deny verdict %T, want null or a string", x)
	return ""
}

func init() {
	celekPresent["celekR"] = true
	for _, id := range []string{"17-rpc-exec-allowed", "18-rpc-exec-parts", "19-rpc-denied-kill-server",
		"20-rpc-denied-unknown-tag", "21-rpc-denied-new-alias", "22-rpc-denied-fresh-create", "23-rpc-denied-set-g"} {
		register("celekR", id, "denyScan", func(t *testing.T, v *Vector) {
			rpcs := framesOf(v, "", "c2s", "RPC")
			if len(rpcs) != 1 {
				t.Fatalf("%d RPC frames, want 1", len(rpcs))
			}
			h := header(t, rpcs[0])
			tag, _ := h["tag"].(string)
			cmd, _ := h["cmd"].(string)
			if got, want := rpc.DenyScan(tag, cmd), denyOf(t, expectJSON(t, v, "denyScan")); got != want {
				t.Fatalf("tag %q cmd %q: crd %q, recorded %q", tag, cmd, got, want)
			}
		})
	}
	for _, id := range []string{"38-rpc-deny-table", "39-rpc-allow-table"} {
		register("celekR", id, "cases", func(t *testing.T, v *Vector) {
			cases, ok := expectJSON(t, v, "cases").([]any)
			if !ok || len(cases) == 0 {
				t.Fatal("no cases")
			}
			for _, c := range cases {
				o := c.(map[string]any)
				tag, _ := o["tag"].(string)
				cmd, _ := o["cmd"].(string)
				if got, want := rpc.DenyScan(tag, cmd), denyOf(t, o["rule"]); got != want {
					t.Errorf("tag %q cmd %q (%v): crd %q, recorded %q", tag, cmd, o["why"], got, want)
				}
			}
			t.Logf("%d cases", len(cases))
		})
	}
	// the probe's soak mix (spec §7.7) is vector 39's shapes byte for byte, each one allowed
	frameCheckers["39-rpc-allow-table"] = append(frameCheckers["39-rpc-allow-table"], func(t *testing.T, v *Vector) {
		cases, _ := expectJSON(t, v, "cases").([]any)
		for _, m := range client.DefaultRPCMix {
			found := false
			for _, c := range cases {
				o := c.(map[string]any)
				if o["tag"] == m.Tag && o["cmd"] == m.Cmd && o["rule"] == nil {
					found = true
				}
			}
			if !found || rpc.DenyScan(m.Tag, m.Cmd) != "" {
				t.Errorf("probe mix %s is not an allowed case of vector 39: %q", m.Tag, m.Cmd)
			}
		}
	})
	register("celekR", "18-rpc-exec-parts", "stdoutBytes", func(t *testing.T, v *Vector) {
		n := 0
		for _, f := range framesOf(v, "", "s2c", "") {
			if f.BlobHex != nil {
				n += len(*f.BlobHex) / 2
			}
		}
		want, _ := expectJSON(t, v, "stdoutBytes").(int64)
		if int64(n) != want {
			t.Fatalf("stdout %d bytes, recorded %d", n, want)
		}
	})
	// successful results: the recorded stdout through ResultFrames, same bytes as recorded
	for id, piece := range map[string]int{"17-rpc-exec-allowed": crp.Piece, "18-rpc-exec-parts": 100} {
		frameCheckers[id] = append(frameCheckers[id], func(t *testing.T, v *Vector) {
			var out []byte
			s2c := framesOf(v, "", "s2c", "")
			for _, f := range s2c {
				if f.BlobHex != nil {
					b, _ := hex.DecodeString(*f.BlobHex)
					out = append(out, b...)
				}
			}
			res := header(t, s2c[len(s2c)-1])
			rid, _ := crp.Int(res, "id")
			rc, _ := crp.Int(res, "rc")
			got := rpc.ResultFrames(rid, rc, out, piece)
			if len(got) != len(s2c) {
				t.Fatalf("%d frames, recorded %d", len(got), len(s2c))
			}
			for i := range got {
				sameFrame(t, v.ID, got[i], s2c[i])
			}
		})
	}
	// refusals and errors: ErrorFrame with the recorded code, rule and rc
	for _, id := range []string{"19-rpc-denied-kill-server", "20-rpc-denied-unknown-tag", "21-rpc-denied-new-alias",
		"22-rpc-denied-fresh-create", "23-rpc-denied-set-g", "40-rpc-errors", "66-rpc-cmd-template", "67-rpc-cmd-stdin",
		"68-rpc-cmd-exp", "69-rpc-cmd-output"} {
		frameCheckers[id] = append(frameCheckers[id], func(t *testing.T, v *Vector) {
			for _, f := range framesOf(v, "", "s2c", "RPCRES") {
				h := header(t, f)
				if ok, _ := crp.Bool(h, "ok"); ok {
					continue
				}
				fid, _ := crp.Int(h, "id")
				code, _ := crp.Str(h, "code")
				rule, _ := crp.Str(h, "rule")
				var rc *int64
				if x, ok := crp.Int(h, "rc"); ok {
					rc = &x
				}
				sameFrame(t, v.ID, rpc.ErrorFrame(fid, code, rule, rc), f)
			}
		})
	}
}

// verdict runs rpc.Refused over one recorded case; now is the clock of vector 68 unless the case names one.
func verdict(o map[string]any, cmdFeat bool) string {
	tag, _ := o["tag"].(string)
	cmd, _ := o["cmd"].(string)
	stdin, _ := o["stdin"].(int64)
	now, _ := o["now"].(int64)
	exp, hasExp := o["exp"].(int64)
	if _, recorded := o["exp"]; !recorded { // the case is not about exp
		exp, hasExp = now, true
	}
	return rpc.Refused(tag, cmd, int(stdin), cmdFeat, exp, hasExp, now)
}

func init() {
	register("celekR", "65-rpc-cmd-read", "negotiation", func(t *testing.T, v *Vector) {
		sameJSON(t, "negotiation", negJSON(negotiateRef(t, v, firstHello(t, v, ""))), expectJSON(t, v, "negotiation"))
	})
	register("celekR", "65-rpc-cmd-read", "rules", func(t *testing.T, v *Vector) {
		got := crp.Obj{}
		for tag := range expectJSON(t, v, "rules").(map[string]any) {
			if r, ok := rpc.RuleOf(tag); ok {
				got[tag] = crp.Obj{"stdin": int64(r.Stdin), "stdout": int64(r.Stdout), "template": r.Template, "exp": r.Exp, "feature": r.Feature}
			}
		}
		sameJSON(t, "rules", got, expectJSON(t, v, "rules"))
	})
	register("celekR", "65-rpc-cmd-read", "withoutFeature", func(t *testing.T, v *Vector) {
		for tag, want := range expectJSON(t, v, "withoutFeature").(map[string]any) {
			if got := rpc.Refused(tag, "true", 0, false, 0, true, 0); got != denyOf(t, want) {
				t.Errorf("%s: %q, recorded %v", tag, got, want)
			}
		}
	})
	for id, key := range map[string]string{"65-rpc-cmd-read": "builders", "66-rpc-cmd-template": "cases", "67-rpc-cmd-stdin": "cases",
		"68-rpc-cmd-exp": "cases"} {
		register("celekR", id, key, func(t *testing.T, v *Vector) {
			cases := expectJSON(t, v, key).([]any)
			if len(cases) == 0 {
				t.Fatal("no cases")
			}
			for _, c := range cases {
				o := c.(map[string]any)
				if got, want := verdict(o, true), denyOf(t, o["rule"]); got != want {
					t.Errorf("%v: crd %q", o, got)
				}
			}
			t.Logf("%d cases", len(cases))
		})
	}
	register("celekR", "66-rpc-cmd-template", "templates", func(t *testing.T, v *Vector) {
		got := crp.Obj{}
		for tag := range expectJSON(t, v, "templates").(map[string]any) {
			var ts []any
			for _, x := range rpc.Templates(tag) {
				ts = append(ts, x)
			}
			got[tag] = ts
		}
		sameJSON(t, "templates", got, expectJSON(t, v, "templates"))
	})
	register("celekR", "68-rpc-cmd-exp", "admit", func(t *testing.T, v *Vector) {
		for _, c := range expectJSON(t, v, "admit").([]any) {
			o := c.(map[string]any)
			left, code := rpc.Admit(o["tag"].(string), o["ms"].(int64), o["exp"].(int64), o["now"].(int64))
			var got any = left
			if code != "" {
				got = code
			}
			if got != o["result"] {
				t.Errorf("%v: crd %v", o, got)
			}
		}
	})
	register("celekR", "69-rpc-cmd-output", "stdoutLimit", func(t *testing.T, v *Vector) {
		r, _ := rpc.RuleOf("cmds.list")
		if want := expectJSON(t, v, "stdoutLimit"); int64(r.Stdout) != want {
			t.Errorf("crd %d, recorded %v", r.Stdout, want)
		}
	})
}
