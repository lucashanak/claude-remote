package itest

import (
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Dodatek 5 bod 5 (N6): a daemon whose rpc side failed at start runs on over the socket. It logs CRITICAL
// rpc-init-failed, WELCOME offers ev, sess and tx but not rpc.exec (the client asked for it), ev is live (backlog and
// a new line), and an RPC frame is a protocol error: BYE E_PROTO.
func TestRPCInitFailureOverTheSocket(t *testing.T) {
	r := testenv.NewRoot(t)
	fx := writeFixture(t, r)
	d := startDaemon(t, r, "ITEST_RPC_INIT_FAILS=1")
	if lg := d.log(); !strings.Contains(lg, `ev=CRITICAL rpc-init-failed="login shell fails (itest)"`) {
		t.Fatalf("no CRITICAL rpc-init-failed:\n%s", lg)
	}
	c := dial(t, r, hello("dev-norpc", link1, 1, nil))
	if c.c.First.Type != crp.WELCOME {
		t.Fatalf("first frame %s", c.c.First.Type.Name())
	}
	feats := featsOf(c.c.First)
	for _, f := range []string{"ev", "sess", "tx"} {
		if !slices.Contains(feats, f) {
			t.Fatalf("WELCOME feats %v without %s", feats, f)
		}
	}
	if slices.Contains(feats, "rpc.exec") {
		t.Fatalf("WELCOME offers rpc.exec: %v", feats)
	}
	c.send(crp.SUB, crp.Obj{"st": "ev"}, nil)
	c.expect(crp.SNAP, 3*time.Second)
	for i := 0; i < 30; i++ {
		c.expect(crp.EV, 2*time.Second)
	}
	l := evLine("stop", "claude-server-norpc", 1793990000001, 4200, "")
	appendTo(t, fx.events, l+"\n")
	if it := evOf(t, c.expect(crp.EV, 3*time.Second)); it.line != l {
		t.Fatalf("live item %+v", it)
	}
	c.send(crp.RPC, crp.Obj{"id": int64(1), "m": "exec", "tag": "health", "cmd": "true", "ms": int64(1000),
		"kind": "short"}, nil)
	for {
		f, err := c.next(3 * time.Second)
		if err != nil {
			t.Fatalf("no BYE after RPC: %v", err)
		}
		if f.Type == crp.RPCRES {
			t.Fatalf("RPCRES without rpc: %v", f.Header)
		}
		if f.Type == crp.BYE {
			if f.Header["code"] != crp.EProto {
				t.Fatalf("BYE %v, want E_PROTO", f.Header)
			}
			break
		}
	}
	// the daemon serves on: a new connection gets its WELCOME
	if c2 := dial(t, r, hello("dev-norpc", link2, 1, nil)); c2.c.First.Type != crp.WELCOME {
		t.Fatalf("after the BYE: %s", c2.c.First.Type.Name())
	}
}
