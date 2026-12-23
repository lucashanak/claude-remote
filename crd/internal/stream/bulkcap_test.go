package stream

import (
	"fmt"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// B7: with the lowered cap of crd.env a connection has at most 48 KiB in flight, over all its watches and their retired
// windows, and every watch still arrives whole.
func TestTxTheLoweredBulkCapHoldsAndEveryWatchArrivesWhole(t *testing.T) {
	prodCap(t)
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	env.BulkCap = crp.Piece
	s, err := newTx(env)
	if err != nil {
		t.Fatal(err)
	}
	tx := s.(*txProvider)
	c := newConn("c")
	const n, lines = 5, 3
	for i := 0; i < n; i++ {
		bigTranscript(t, env, uuidN(i), lines)
		subTx(t, tx, c, fmt.Sprintf("w%d", i), uuidN(i))
	}
	got := map[string]int64{}
	for turn := 0; turn < 1000; turn++ {
		tx.pollAll()
		tx.kickFlush()
		tx.flushWG.Wait()
		fs := c.take()
		if len(fs) == 0 {
			break
		}
		if b := blobBytes(fs); b > crp.Piece {
			t.Fatalf("turn %d: %d bytes in flight, over the cap of %d", turn, b, crp.Piece)
		}
		for _, f := range fs {
			w, _ := crp.Str(f.Header, "wid")
			got[w] += int64(len(f.Blob))
		}
		if err := tx.ack(c, topsOf(fs)); err != nil { // no kick: the next turn sends
			t.Fatal(err)
		}
	}
	for i := 0; i < n; i++ {
		if w := fmt.Sprintf("w%d", i); got[w] != lines*100001-1 {
			t.Errorf("%s got %d of %d bytes", w, got[w], lines*100001-1)
		}
	}
}
