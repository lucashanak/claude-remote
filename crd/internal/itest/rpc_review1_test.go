package itest

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Dodatek 4 bod 1 (K1, advA 2) over the socket: crd.off ends an rpc child that dropped its marker (`env -i` exec),
// the connection gets BYE E_OFF and nothing outlives it; no CRITICAL refusal.
func TestCrdOffEndsAChildWithoutMarker(t *testing.T) {
	r := testenv.NewRoot(t)
	d := startDaemon(t, r)
	c := dial(t, r, hello("android-off", link1, 1, nil))
	c.send(crp.RPC, crp.Obj{"id": int64(1), "m": "exec", "tag": "health", "cmd": "env -i sleep 30", "ms": int64(60000),
		"kind": "short"}, nil)
	children := filepath.Join(r.Home, ".claude-remote", "crd", "state", "children")
	child := 0
	waitFor(t, 5*time.Second, "the child's record", func() bool {
		b, _ := os.ReadFile(children)
		l := strings.Split(strings.TrimSpace(string(b)), "\n")
		if len(l) < 3 {
			return false
		}
		child, _ = strconv.Atoi(strings.Fields(l[2])[0])
		return child > 1
	})
	waitFor(t, 3*time.Second, "sleep without the marker", func() bool {
		env, _ := os.ReadFile("/proc/" + strconv.Itoa(child) + "/environ")
		cm, _ := os.ReadFile("/proc/" + strconv.Itoa(child) + "/comm")
		return strings.TrimSpace(string(cm)) == "sleep" && !strings.Contains(string(env), "CRD_CHILD=")
	})
	t0 := time.Now()
	must(t, os.WriteFile(filepath.Join(r.Home, ".claude-remote", "crd.off"), nil, 0o600))
	for {
		f, err := c.next(5 * time.Second)
		if err != nil {
			t.Fatalf("no BYE E_OFF: %v", err)
		}
		if f.Type == crp.RPCRES {
			t.Fatalf("an answer before BYE: %v", f.Header)
		}
		if f.Type == crp.BYE {
			if f.Header["code"] != crp.EOff {
				t.Fatalf("BYE %v", f.Header)
			}
			break
		}
	}
	if d := time.Since(t0); d > 4*time.Second {
		t.Fatalf("BYE E_OFF after %v", d)
	}
	waitFor(t, 2*time.Second, "the child ended", func() bool {
		b, err := os.ReadFile("/proc/" + strconv.Itoa(child) + "/stat")
		return err != nil || strings.Contains(string(b), ") Z ")
	})
	if lg := d.log(); strings.Contains(lg, "ev=CRITICAL") {
		t.Fatalf("log:\n%s", lg)
	}
}
