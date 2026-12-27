package stream

import (
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// B7: a connection with a terminal attached has at most one piece of bulk on its way; the others keep their cap, and
// it comes back when the terminal ends.
func TestTxCapWithATerminal(t *testing.T) {
	prodCap(t)
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	if tx.term == nil {
		t.Fatal("not asked")
	}
	c, d := newConn("c"), newConn("d")
	on := true
	tx.term = func(x daemon.Conn) bool { return on && x.ID() == "c" }
	for i := range 6 {
		bigTranscript(t, env, uuidN(i), 3)
		subTx(t, tx, c, "w"+uuidN(i), uuidN(i))
		subTx(t, tx, d, "w"+uuidN(i), uuidN(i))
	}
	tx.pollAll()
	tx.flushWG.Wait()
	if a, b := blobBytes(c.take()), blobBytes(d.take()); a != crp.Piece || b != MaxTxConnBytes || crp.Piece > 48<<10 {
		t.Fatalf("with a terminal %d, without %d", a, b)
	}
	on = false
	tx.pollAll()
	tx.kickFlush()
	tx.flushWG.Wait()
	if a := blobBytes(c.take()); a != MaxTxConnBytes-crp.Piece {
		t.Fatal("after the terminal", a)
	}
	tx.cap = 1000
	if on = true; tx.capOf(c) != 1000 {
		t.Fatal("the terminal raised a smaller cap")
	}
}
