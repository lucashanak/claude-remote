package rpc

import (
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// backToBack is a client that has the next rpc ready: it goes out as soon as the answer is there.
type backToBack struct {
	*fconn
	next func()
}

func (c *backToBack) Send(f crp.Frame) {
	c.fconn.Send(f)
	if f.Type == crp.RPCRES {
		c.next()
	}
}

// Review N2a: the answer went out before its slot was free, and of the next 16 rpcs one got E_BUSY. All 16 slots are taken; the first
// answer brings the next rpc, which must run, and never a 17th beside it.
func TestTheSlotIsFreeWhenTheAnswerIsOut(t *testing.T) {
	g := newRig(t)
	hold := []*fconn{newConn("a"), newConn("b"), newConn("c")}
	for i := range maxPerHost - 1 {
		if err := g.h.Exec(hold[i%3], rpcFrame(int64(i+1), "health", "sleep 30", 60000, nil)); err != nil {
			t.Fatal(err)
		}
	}
	later := newConn("later")
	first := &backToBack{fconn: newConn("first")}
	before, beside, done := 0, 0, make(chan struct{})
	first.next = func() {
		defer close(done)
		before = g.running()
		for id := range int64(2) { // the second is one too many
			if err := g.h.Exec(later, rpcFrame(id+1, "health", "sleep 1; echo ran", 20000, nil)); err != nil {
				t.Error(err)
			}
		}
		beside = g.running()
	}
	if err := g.h.Exec(first, rpcFrame(1, "health", "true", 20000, nil)); err != nil {
		t.Fatal(err)
	}
	await(t, first.fconn, 1, 20*time.Second)
	<-done
	if r := await(t, later, 2, 20*time.Second); r.res["code"] != crp.EBusy {
		t.Fatalf("a rpc beside 16: %v", r.res)
	}
	if r := await(t, later, 1, 20*time.Second); r.res["ok"] != true || string(r.out) != "ran\n" {
		t.Fatalf("the rpc behind the answer: %v %q", r.res, r.out)
	}
	if before != maxPerHost-1 || beside != maxPerHost {
		t.Fatalf("%d slots taken at the answer, %d behind it", before, beside)
	}
	for _, c := range hold {
		g.h.Gone(c)
	}
}
