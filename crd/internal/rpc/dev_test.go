package rpc

import (
	"fmt"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// One device, whatever number of connections it has, leaves room for the others.
func TestOneDeviceLeavesRoom(t *testing.T) {
	g := newRig(t)
	codes := map[string]int{}
	var all []*fconn
	run := func(id string, n int) {
		c := newConn(id)
		all = append(all, c)
		for k := range n {
			before := g.running()
			if err := g.h.Exec(c, rpcFrame(int64(k+1), "health", "exec sleep 20", 30000, nil)); err != nil {
				t.Fatal(err)
			}
			if g.running() > before {
				codes[id[:1]]++
				continue
			}
			if f := <-c.ch; f.Header["code"] != crp.EBusy {
				t.Fatalf("%s: %v", id, f.Header)
			}
		}
	}
	for i := range 3 {
		run(fmt.Sprintf("a/%d", i), 6)
	}
	run("b/0", 6)
	if codes["a"] != maxPerDev || codes["b"] != 6 {
		t.Fatalf("running: %v", codes)
	}
	for _, c := range all {
		g.h.Gone(c)
	}
}
