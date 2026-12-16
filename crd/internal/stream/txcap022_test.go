package stream

import (
	"fmt"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// prodCap runs a test with the production cap (the other tests keep 16 MiB, txcap_test.go).
func prodCap(t *testing.T) {
	old := txConnCap
	txConnCap = MaxTxConnBytes
	t.Cleanup(func() { txConnCap = old })
}

// crd 0.2.2 (B3 N1): what is in flight on a connection is what an RPC's answer waits behind on a slow link, so the
// cap is hard: 51 watches that nobody acknowledges send the cap together, not the cap plus a piece each.
func TestTxTheConnectionCapIsHard(t *testing.T) {
	prodCap(t)
	if MaxTxConnBytes != 3*crp.Piece {
		t.Fatalf("MaxTxConnBytes = %d, measured for 3 pieces (docs/crd.md, P5)", MaxTxConnBytes)
	}
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const n = 51
	for i := 0; i < n; i++ {
		bigTranscript(t, env, uuidN(i), 3)
		subTx(t, tx, c, fmt.Sprintf("w%d", i), uuidN(i))
	}
	for i := 0; i < 3; i++ { // further polls and kicks send nothing more
		tx.pollAll()
		tx.kickFlush()
		tx.flushWG.Wait()
	}
	if sent := blobBytes(c.take()); sent != 3*crp.Piece {
		t.Fatalf("%d watches sent %d bytes with no ACK, want exactly the cap %d", n, sent, 3*crp.Piece)
	}
}

// Nobody waits for good behind the others: a client that acknowledges what it gets receives every watch whole, and
// never has more than the cap in flight.
func TestTxEveryWatchArrivesWholeUnderTheHardCap(t *testing.T) {
	prodCap(t)
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const n, lines = 51, 3
	for i := 0; i < n; i++ {
		bigTranscript(t, env, uuidN(i), lines)
		subTx(t, tx, c, fmt.Sprintf("w%d", i), uuidN(i))
	}
	got := map[string]int64{}
	for turn := 0; turn < 4000; turn++ {
		tx.pollAll()
		tx.flushWG.Wait()
		fs := c.take()
		if len(fs) == 0 {
			break
		}
		if b := blobBytes(fs); b > MaxTxConnBytes {
			t.Fatalf("turn %d: %d bytes in flight, over the cap", turn, b)
		}
		for _, f := range fs {
			w, _ := crp.Str(f.Header, "wid")
			got[w] += int64(len(f.Blob))
		}
		if err := tx.Ack(c, topsOf(fs)); err != nil {
			t.Fatal(err)
		}
		tx.flushWG.Wait()
		for _, f := range c.take() { // what the ACK's kick sent
			w, _ := crp.Str(f.Header, "wid")
			got[w] += int64(len(f.Blob))
			if err := tx.Ack(c, crp.Obj{w: mustO(t, f)}); err != nil {
				t.Fatal(err)
			}
		}
	}
	for i := 0; i < n; i++ {
		if w := fmt.Sprintf("w%d", i); got[w] != lines*100001-1 { // subTx subscribes from offset 1
			t.Errorf("%s got %d of %d bytes", w, got[w], lines*100001-1)
		}
	}
}

// The one exception: while no piece of a current watch is in flight, one piece goes over the cap. Without it a
// connection whose bytes in flight are all retired windows (the client dropped them without ACK after its UNSUB)
// would never send again: no current piece, no ACK, no proof.
func TestTxRetiredWindowsAloneNeverStallTheConnection(t *testing.T) {
	prodCap(t)
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 3)
	bigTranscript(t, env, uuidN(2), 3)
	subTx(t, tx, c, "old", uuidN(1))
	tx.pollAll()
	tx.flushWG.Wait()
	if b := blobBytes(c.take()); b != 3*crp.Piece {
		t.Fatalf("the first watch sent %d, want the cap", b)
	}
	tx.Unsub(c, crp.Obj{"st": "tx", "wid": "old"}) // its window is retired, never acknowledged
	subTx(t, tx, c, "new", uuidN(2))
	tx.pollAll()
	tx.flushWG.Wait()
	fs := c.take()
	if b := bytesOf(fs, "new"); b != crp.Piece {
		t.Fatalf("with only retired windows in flight the new watch sent %d bytes, want one piece", b)
	}
	if err := tx.Ack(c, topsOf(fs)); err != nil { // proves the retired window written
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if b := bytesOf(c.take(), "new"); b != 3*crp.Piece {
		t.Fatalf("after the ACK that proves the retired window the new watch sent %d bytes, want the cap", b)
	}
}

// Under a full cap a watch that subscribes sends nothing (0.2.1 gave it a piece: 51 watches, 51 pieces over the cap).
func TestTxANewWatchWaitsUnderAFullCap(t *testing.T) {
	prodCap(t)
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 3)
	bigTranscript(t, env, uuidN(2), 3)
	subTx(t, tx, c, "a", uuidN(1))
	tx.pollAll()
	tx.flushWG.Wait()
	first := c.take()
	subTx(t, tx, c, "b", uuidN(2))
	tx.pollAll()
	tx.flushWG.Wait()
	if b := blobBytes(c.take()); b != 0 {
		t.Fatalf("under a full cap a new watch sent %d bytes", b)
	}
	if err := tx.Ack(c, crp.Obj{"a": mustO(t, first[0])}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if b := blobBytes(c.take()); b != crp.Piece {
		t.Fatalf("an ACK of one piece let %d bytes go, want one piece", b)
	}
}

func mustO(t *testing.T, f crp.Frame) int64 {
	t.Helper()
	o, ok := crp.Int(f.Header, "o")
	if !ok {
		t.Fatal("frame has no o")
	}
	return o
}
