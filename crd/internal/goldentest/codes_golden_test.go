package goldentest

import (
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// Every error code the vectors send from the daemon (BYE, ERR, RPCRES) is one of crp's named codes (spec §3.5), so
// the codes the rpc and stream parts answer with are spelled once, as the vectors spell them.
func TestGoldenCodesAreNamed(t *testing.T) {
	named := map[string]bool{}
	for _, c := range []string{crp.EFrame, crp.EProto, crp.EVersion, crp.ENoDaemon, crp.EDaemonDown, crp.EOff, crp.Superseded,
		crp.Stale, crp.EShutdown, crp.ETmuxSocket, crp.ENotActive, crp.ENoSession, crp.EInUnsupport,
		crp.EDenied, crp.EBusy, crp.EOutput, crp.ETimeout} {
		named[c] = true
	}
	seen := map[string]bool{}
	for _, v := range loadAll(t) {
		for _, typ := range []string{"BYE", "ERR", "RPCRES"} {
			for _, f := range v.Frames {
				if f.TypeName != typ || f.Dir != "s2c" {
					continue
				}
				if c, ok := crp.Str(header(t, f), "code"); ok {
					seen[c] = true
				}
			}
		}
	}
	for _, c := range []string{crp.EDenied, crp.EBusy, crp.EOutput, crp.ETimeout} {
		if !seen[c] {
			t.Errorf("%s is in no vector", c)
		}
	}
	for c := range seen {
		if !named[c] {
			t.Errorf("vector code %s has no constant", c)
		}
	}
}
