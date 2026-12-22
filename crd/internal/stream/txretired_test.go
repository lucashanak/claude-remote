package stream

import (
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// RGc2-2: two retired windows of different sizes and an acknowledged piece reserved between them. The ACK releases
// exactly the older one; the newer one, whose pieces may still wait in the writer's queue, stays in the connection's sum
// with its own bytes. (A partial release that drops the newest entries instead of the oldest passed every other test.)
func TestTxAPartialReleaseKeepsTheNewerWindow(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 1) // a's first window: ~100 KB
	bigTranscript(t, env, uuidN(2), 1)
	bigTranscript(t, env, uuidN(3), 1)
	bigTranscript(t, env, uuidN(4), 5) // b's first window: ~500 KB
	bigTranscript(t, env, uuidN(5), 1)
	subTx(t, tx, c, "a", uuidN(1))
	tx.pollAll()
	tx.flushWG.Wait()
	first := blobBytes(c.take())
	subTx(t, tx, c, "a", uuidN(2)) // retirement 1 (first bytes)
	subTx(t, tx, c, "p", uuidN(3))
	tx.pollAll()
	tx.flushWG.Wait()
	proof := topsOf(c.take())["p"] // reserved after retirement 1
	subTx(t, tx, c, "b", uuidN(4))
	tx.pollAll()
	tx.flushWG.Wait()
	second := bytesOf(c.take(), "b")
	subTx(t, tx, c, "b", uuidN(5)) // retirement 2 (second bytes), after p's pieces
	tx.mu.Lock()
	before, n := retiredSum(tx, "c"), retiredEntries(tx, "c")
	tx.mu.Unlock()
	if n != 2 || before != first+second || first == second {
		t.Fatalf("setup: %d entries, %d bytes (want 2 entries of %d + %d)", n, before, first, second)
	}
	if err := tx.Ack(c, crp.Obj{"p": proof}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	tx.mu.Lock()
	after, n2 := retiredSum(tx, "c"), retiredEntries(tx, "c")
	tx.mu.Unlock()
	if after != second || n2 != 1 {
		t.Fatalf("an ACK of a piece reserved between the two retirements left %d bytes in %d entries, want the newer window's %d in 1",
			after, n2, second)
	}
}
