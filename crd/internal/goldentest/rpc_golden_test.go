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
		"22-rpc-denied-fresh-create", "23-rpc-denied-set-g", "40-rpc-errors"} {
		frameCheckers[id] = append(frameCheckers[id], func(t *testing.T, v *Vector) {
			for _, f := range framesOf(v, "", "s2c", "RPCRES") {
				h := header(t, f)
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
