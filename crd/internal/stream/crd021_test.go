package stream

import (
	"bytes"
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// crd 0.2.1 (dodatek B2bc-1 §3.4 K6.4, the probes of kritika-B2b-kod KBK-1 and kritika-B2c-{kod,hrozby}: KCK-1, KCK-4,
// KCH-3, KCH-14). Each test names the change it holds; the mutation table of B2bc-rozhodnuti-G.md says which mutant
// each one kills.

// uuidN is a valid uuid that differs per n.
func uuidN(n int) string { return fmt.Sprintf("0f8e2c1a-1111-4222-8333-%012d", n) }

// bigTranscript writes <uuid>.jsonl of lines lines of 100 000 bytes below the test projects dir.
func bigTranscript(t *testing.T, env *daemon.Env, uuid string, lines int) {
	t.Helper()
	dir := filepath.Join(env.Paths.Projects, "-x")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	var content []byte
	for i := 0; i < lines; i++ {
		content = append(content, append(bytes.Repeat([]byte("b"), 100000), '\n')...)
	}
	if err := os.WriteFile(filepath.Join(dir, uuid+".jsonl"), content, 0o600); err != nil {
		t.Fatal(err)
	}
}

func blobBytes(fs []crp.Frame) int64 {
	var n int64
	for _, f := range fs {
		n += int64(len(f.Blob))
	}
	return n
}

func lastO(t *testing.T, fs []crp.Frame) int64 {
	t.Helper()
	o, ok := crp.Int(fs[len(fs)-1].Header, "o")
	if !ok {
		t.Fatal("last frame has no o")
	}
	return o
}

// KCK-1 (P4/P5, PROBE-A of the critique): 51 watches with 2.2 MiB each, nobody acknowledges: before 0.2.1 every watch
// sent its own 2 MiB window (100 MiB, the writer's queue is 32 MiB); now the connection as a whole stops at
// MaxTxConnBytes, plus at most the one piece each watch with an empty window still gets (RAG-2). After an ACK of the
// watch that sent the most, the connection goes on.
func TestTxConnectionCapSumsTheWindows(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const n = 51 // PROBE-A: all the watches of a box
	for i := 0; i < n; i++ {
		bigTranscript(t, env, uuidN(i), 22)
		if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": fmt.Sprintf("w%d", i), "uuid": uuidN(i), "off": int64(1), "enc": "none"}); err != nil {
			t.Fatal(err)
		}
	}
	tx.pollAll()
	fs := c.take()
	sent := blobBytes(fs)
	const capB = 16 << 20 // the documented number (docs/crd.md), not the constant under test
	if sent > capB+n*crp.Piece || sent < capB-crp.Piece {
		t.Fatalf("%d watches sent %d bytes with no ACK, want the connection's cap %d plus at most a piece per watch", n, sent, capB)
	}
	perWid := map[string]bool{}
	for _, f := range fs {
		w, _ := crp.Str(f.Header, "wid")
		perWid[w] = true
	}
	if len(perWid) != n {
		t.Fatalf("%d of %d watches got a piece under the cap: a watch with nothing in flight waits behind the others", len(perWid), n)
	}
	// acknowledge everything of the watch that sent the most: the cap leaves room, another watch (or the same) sends on
	byWid := map[string]int64{}
	for _, f := range fs {
		w, _ := crp.Str(f.Header, "wid")
		o, _ := crp.Int(f.Header, "o")
		byWid[w] = max(byWid[w], o)
	}
	var ackWid string
	for w, o := range byWid {
		if o > byWid[ackWid] {
			ackWid = w
		}
	}
	if err := tx.Ack(c, crp.Obj{ackWid: byWid[ackWid]}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if more := c.take(); blobBytes(more) == 0 {
		t.Fatalf("an ACK of %s left the connection under its cap but nothing went on", ackWid)
	}
}

// KCK-4 / KCH-3 (probe PROBE-C, P3a): a watch of a wid whose window is full, re-SUBed with ANOTHER uuid (rotation, /clear):
// the new file sends from its own fresh window. Carried over, the old pieces (acknowledged by offsets of the OLD file)
// stood the new watch for good: 0 B in 6 s. The same uuid still carries (review N-2: a loop of re-SUBs never opens a
// new window), see TestTxResubSameUuidKeepsTheWindow.
func TestTxNewUuidOfAWidStartsWithAFreshWindow(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 40)
	bigTranscript(t, env, uuidN(2), 40)
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": int64(1), "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	if old := blobBytes(c.take()); old < daemon.MaxUnackedTxBytes-crp.Piece {
		t.Fatalf("the old uuid filled %d bytes, want its window", old)
	}
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(2), "off": int64(1), "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	if got := blobBytes(c.take()); got < daemon.MaxUnackedTxBytes-crp.Piece {
		t.Fatalf("the new uuid of the wid sent %d bytes with no ACK, want a window of its own", got)
	}
}

// The other half: the same uuid re-SUBed keeps the window (nothing new goes out without an ACK).
func TestTxResubSameUuidKeepsTheWindow(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 40)
	sub := crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": int64(1), "enc": "none"}
	if _, err := tx.Sub(c, sub); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	c.take()
	if _, err := tx.Sub(c, sub); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	if got := blobBytes(c.take()); got != 0 {
		t.Fatalf("a re-SUB of the same uuid sent %d bytes with no ACK: a second window", got)
	}
}

// KCH-14: an ACK is dispatched under the connection's dispatchMu; the read (and gzip) of what it lets through must not
// run in the caller. The open of the transcript blocks here: Ack still returns at once, the pieces go once it is released.
func TestTxAckDoesNotReadInTheCaller(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 60)
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": int64(1), "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	last := lastO(t, c.take())
	release := make(chan struct{})
	var once = func() {
		select {
		case <-release:
		default:
			close(release)
		}
	}
	defer once()
	tx.beforeOpen = func(string) { <-release }
	returned := make(chan error, 1)
	go func() { returned <- tx.Ack(c, crp.Obj{"w": last}) }()
	select {
	case err := <-returned:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Ack did not return while the flush's read blocks: it reads in the caller (under dispatchMu)")
	}
	if got := c.take(); len(got) != 0 {
		t.Fatalf("%d frames before the read was released", len(got))
	}
	once()
	waited := make(chan struct{})
	go func() { tx.flushWG.Wait(); close(waited) }()
	select {
	case <-waited:
	case <-time.After(5 * time.Second):
		t.Fatal("the flusher did not finish after the read was released")
	}
	if got := blobBytes(c.take()); got < daemon.MaxUnackedTxBytes-crp.Piece {
		t.Fatalf("the ACK's window sent %d bytes", got)
	}
}

// A kick that arrives while the flusher is between its pass and its look for more is not lost: the ACK is issued from
// the seam in that very gap, and its window must still go out without any later kick.
func TestTxAKickDuringAFlushPassIsNotLost(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 150)
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": int64(1), "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	last1 := lastO(t, c.take())
	if err := tx.Ack(c, crp.Obj{"w": last1}); err != nil { // kick 1: the flusher sends window 2
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	fs := c.take()
	last2 := lastO(t, fs)
	// now the flusher of the next kick acknowledges window 2 from inside its own gap, once
	var once sync.Once
	tx.afterFlushPass = func() {
		once.Do(func() {
			if err := tx.Ack(c, crp.Obj{"w": last2}); err != nil { // kick 2 during the gap: window 3 must follow
				t.Error(err)
			}
		})
	}
	if err := tx.Ack(c, crp.Obj{"w": last1}); err != nil { // a kick with nothing new to send: the pass is empty, the gap runs
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if got := blobBytes(c.take()); got < daemon.MaxUnackedTxBytes-crp.Piece {
		t.Fatalf("the kick that came during the flusher's gap was lost: %d bytes", got)
	}
}

// resumeConn is a connection whose HELLO carried resume[ev].
type resumeConn struct {
	*fakeConn
	ep  string
	seq int64
}

func (c *resumeConn) Resume(st string) (string, int64, bool) { return c.ep, c.seq, st == "ev" }

// KBK-1 (sonda TestProbeResubAfterHelloResume): HELLO.resume starts the subscription as a replay; after the client's
// UNSUB a SUB without a position starts over with a SNAP (the sentinel's answer) instead of replaying from the old
// HELLO position; a SUB with its own position still wins.
func TestEvUnsubForgetsHelloResume(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	writeLines(t, env.Paths.Events, 1, 6, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	last := e.seq.ring.Last()
	if last < 3 {
		t.Fatalf("seeded %d items", last)
	}
	c := &resumeConn{fakeConn: newConn("c"), ep: e.seq.ring.Ep, seq: last - 2}
	r, err := e.Sub(c, crp.Obj{"st": "ev"})
	if err != nil || r != "replay" {
		t.Fatalf("HELLO.resume SUB: %q, %v", r, err)
	}
	if got := seqs(c.take()); len(got) != 2 {
		t.Fatalf("replay from the HELLO position: %v", got)
	}
	e.Unsub(c, crp.Obj{"st": "ev"})
	if _, err := e.Sub(c, crp.Obj{"st": "ev"}); err != nil {
		t.Fatal(err)
	}
	fs := c.take()
	if len(fs) == 0 || fs[0].Type != crp.SNAP {
		t.Fatalf("a SUB without a position after UNSUB: %d frames, first %v, want a SNAP", len(fs), typesOf(fs))
	}
	e.Unsub(c, crp.Obj{"st": "ev"})
	if r, err = e.Sub(c, crp.Obj{"st": "ev", "ep": e.seq.ring.Ep, "seq": last - 1}); err != nil || r != "replay" {
		t.Fatalf("a SUB with its own position after UNSUB: %q, %v", r, err)
	}
	if got := seqs(c.take()); len(got) != 1 {
		t.Fatalf("replay from the SUB's own position: %v", got)
	}
}

// The HELLO position stays for a connection that never unsubscribed, and Gone cleans up (a new connection of the same
// id would start with the HELLO position again).
func TestEvResumeSurvivesWithoutUnsubAndGoneForgetsTheMark(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	writeLines(t, env.Paths.Events, 1, 6, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	last := e.seq.ring.Last()
	c := &resumeConn{fakeConn: newConn("c"), ep: e.seq.ring.Ep, seq: last - 2}
	e.Unsub(c, crp.Obj{"st": "ev"})
	e.Gone(c)
	e.seq.mu.Lock()
	n := len(e.seq.dropped)
	e.seq.mu.Unlock()
	if n != 0 {
		t.Fatalf("Gone left %d marks", n)
	}
	if r, _ := e.Sub(c, crp.Obj{"st": "ev"}); r != "replay" {
		t.Fatalf("a connection that went and came back with HELLO.resume: %q", r)
	}
}

func typesOf(fs []crp.Frame) []string {
	var out []string
	for _, f := range fs {
		out = append(out, f.Type.Name())
	}
	return out
}

// ---- crd 0.2.1, kolo 1b (dodatek B2bc-2 §3.4 G1–G8): the review's findings, each test names its finding.

// subTx SUBs wid to uuid from off 1 without gzip.
func subTx(t *testing.T, tx *txProvider, c daemon.Conn, wid, uuid string) {
	t.Helper()
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": wid, "uuid": uuid, "off": int64(1), "enc": "none"}); err != nil {
		t.Fatal(err)
	}
}

// topsOf is the highest o per wid of fs, as an ACK map.
func topsOf(fs []crp.Frame) crp.Obj {
	tops := crp.Obj{}
	for _, f := range fs {
		w, _ := crp.Str(f.Header, "wid")
		o, _ := crp.Int(f.Header, "o")
		if cur, ok := tops[w].(int64); !ok || o > cur {
			tops[w] = o
		}
	}
	return tops
}

func bytesOf(fs []crp.Frame, wid string) int64 {
	var n int64
	for _, f := range fs {
		if w, _ := crp.Str(f.Header, "wid"); w == wid {
			n += int64(len(f.Blob))
		}
	}
	return n
}

// G1 (RKG-1, RTG-1, RAG-4): the flusher reads and gzips without t.mu. While its read of the ACKed window blocks, the
// next ACK of that connection, an ACK of another connection, a SUB and an UNSUB all return; in 0.2.1 of kolo 1 they
// waited for the whole read (2 s in the review's probes), and the connection's RPCs with them. The flusher blocks once
// in the transcript's open and once between the open and the read (kolo 1c, RTGb-1: a read and gzip put back under
// t.mu with the open left outside passed the open's seam).
func TestTxFlusherReadsWithoutTheLock(t *testing.T) {
	for _, seam := range []string{"open", "read"} {
		t.Run(seam, func(t *testing.T) { flusherBlocksWithoutTheLock(t, seam) })
	}
}

func flusherBlocksWithoutTheLock(t *testing.T, seam string) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	a, b := newConn("a"), newConn("b")
	for i := 1; i <= 4; i++ {
		bigTranscript(t, env, uuidN(i), 60)
	}
	subTx(t, tx, a, "w1", uuidN(1))
	subTx(t, tx, a, "w2", uuidN(2))
	subTx(t, tx, b, "x", uuidN(3))
	tx.pollAll()
	ta, tb := topsOf(a.take()), topsOf(b.take())
	release, entered := make(chan struct{}), make(chan struct{}, 1)
	var once sync.Once
	free := func() { once.Do(func() { close(release) }) }
	defer func() { free(); tx.flushWG.Wait() }()
	block := func(string) {
		select {
		case entered <- struct{}{}:
		default:
		}
		<-release
	}
	if seam == "open" {
		tx.beforeOpen = block
	} else {
		tx.beforeRead = block
	}
	if err := tx.Ack(a, crp.Obj{"w1": ta["w1"]}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("the flusher never started its read")
	}
	ops := []struct {
		name string
		op   func() error
	}{
		{"the next ACK of the same connection", func() error { return tx.Ack(a, crp.Obj{"w2": ta["w2"]}) }},
		{"an ACK of another connection", func() error { return tx.Ack(b, crp.Obj{"x": tb["x"]}) }},
		{"a SUB", func() error {
			_, err := tx.Sub(a, crp.Obj{"st": "tx", "wid": "w3", "uuid": uuidN(4), "off": int64(1), "enc": "none"})
			return err
		}},
		{"an UNSUB", func() error { tx.Unsub(a, crp.Obj{"st": "tx", "wid": "w2"}); return nil }},
	}
	for _, o := range ops {
		done := make(chan error, 1)
		t0 := time.Now()
		go func() { done <- o.op() }()
		select {
		case err := <-done:
			if err != nil {
				t.Fatalf("%s: %v", o.name, err)
			}
			t.Logf("%s returned in %v while the flusher read", o.name, time.Since(t0))
		case <-time.After(time.Second):
			t.Errorf("%s waited for the flusher blocked in its %s (t.mu held through it)", o.name, seam)
			free()
			<-done
		}
	}
	free()
	tx.flushWG.Wait()
	if got := bytesOf(a.take(), "w1"); got < daemon.MaxUnackedTxBytes-crp.Piece {
		t.Fatalf("w1's acknowledged window sent %d bytes after the read went on", got)
	}
}

// capHeld fills one connection's cap: 12 watches of 2.2 MB, one poll, nobody acknowledges. holders sent more than one
// piece; held got the one piece of an empty window and wait with a pending delta behind the cap.
func capHeld(t *testing.T) (tx *txProvider, c *fakeConn, holders, held []string) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx = s.(*txProvider)
	c = newConn("c")
	for i := 0; i < 12; i++ {
		bigTranscript(t, env, uuidN(i), 22)
		subTx(t, tx, c, fmt.Sprintf("w%d", i), uuidN(i))
	}
	tx.pollAll()
	fs := c.take()
	tx.mu.Lock()
	for wid, w := range tx.watches["c"] {
		switch {
		case bytesOf(fs, wid) > crp.Piece:
			holders = append(holders, wid)
		case w.pend != nil:
			held = append(held, wid)
		}
	}
	tx.mu.Unlock()
	if len(held) == 0 || len(holders) == 0 {
		t.Fatalf("no watch held back by the cap (holders %v, held %v)", holders, held)
	}
	return tx, c, holders, held
}

// G2 (RAG-1, RKG-2) in its kolo 1c form (RAGb-1, dodatek B2bc-3 W7): 8 watches with full windows leave by UNSUB (the
// user closed those tabs) and 8 new watches come. The UNSUB keeps the old windows in the connection's sum (their
// pieces may still be queued, and the client acknowledges none of them), so the new watches must not wait for good:
// each gets the one piece of its empty window, the client acknowledges only what the watches it holds sent, and that
// proves the old windows written. Every new transcript arrives whole, in a few turns: whole windows again once the
// old ones are let go, not one piece per turn (the one piece an empty window always gets).
func TestTxAfterAnUnsubOfTheCapsHoldersNewWatchesArriveWhole(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const lines = 22
	for i := 0; i < 16; i++ {
		bigTranscript(t, env, uuidN(i), lines)
	}
	for i := 0; i < 8; i++ {
		subTx(t, tx, c, fmt.Sprintf("old%d", i), uuidN(i))
	}
	tx.pollAll()
	if full := blobBytes(c.take()); full < 8*(daemon.MaxUnackedTxBytes-crp.Piece) {
		t.Fatalf("8 watches sent %d bytes, want 8 full windows", full)
	}
	for i := 0; i < 8; i++ {
		tx.Unsub(c, crp.Obj{"st": "tx", "wid": fmt.Sprintf("old%d", i)})
	}
	held := map[string]int64{}
	for i := 8; i < 16; i++ {
		w := fmt.Sprintf("new%d", i)
		subTx(t, tx, c, w, uuidN(i))
		held[w] = 0
	}
	turns := 0
	for ; turns < 200; turns++ {
		tx.pollAll()
		tx.flushWG.Wait()
		ack := crp.Obj{}
		for _, f := range c.take() {
			w, _ := crp.Str(f.Header, "wid")
			if _, ok := held[w]; !ok {
				continue // a piece of a wid the client gave up: dropped without ACK
			}
			o, _ := crp.Int(f.Header, "o")
			held[w] = max(held[w], o)
			ack[w] = held[w]
		}
		if len(ack) > 0 {
			if err := tx.Ack(c, ack); err != nil {
				t.Fatal(err)
			}
			tx.flushWG.Wait()
		}
		done := true
		for _, o := range held {
			done = done && o == lines*100001
		}
		if done {
			break
		}
	}
	for w, o := range held {
		if o != lines*100001 {
			t.Errorf("%s delivered up to %d of %d after the UNSUB of the 8 full windows", w, o, lines*100001)
		}
	}
	t.Logf("the new transcripts arrived whole in %d turns", turns+1)
	if turns > 6 {
		t.Fatalf("the new watches took %d turns for %d bytes each: the old windows were not let go", turns+1, lines*100001)
	}
}

// G2: the poll does not skip a watch whose delta waits: it tries it again. The holders vanish here without the UNSUB's
// kick (as if it was lost), only polls follow.
func TestTxPollTriesADeltaHeldBackByTheCapAgain(t *testing.T) {
	tx, c, holders, held := capHeld(t)
	tx.mu.Lock()
	for _, w := range holders {
		delete(tx.watches["c"], w)
	}
	tx.mu.Unlock()
	tx.pollAll()
	fs := c.take()
	for _, w := range held {
		if bytesOf(fs, w) == 0 {
			t.Errorf("%s with a pending delta and room under the cap sent nothing in a poll: the poll skipped it", w)
		}
	}
}

// G3 (RAG-2, RTG-3): a watch with nothing in flight gets one piece under a full cap, and only one.
func TestTxAnIdleWatchGetsOnePieceUnderAFullCap(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	for i := 0; i < 10; i++ {
		bigTranscript(t, env, uuidN(i), 22)
	}
	for i := 0; i < 9; i++ {
		subTx(t, tx, c, fmt.Sprintf("w%d", i), uuidN(i))
	}
	tx.pollAll()
	if full := blobBytes(c.take()); full < 16<<20-crp.Piece {
		t.Fatalf("9 watches filled %d bytes, want the cap", full)
	}
	subTx(t, tx, c, "w9", uuidN(9))
	tx.pollAll()
	fs := c.take()
	if got, all := bytesOf(fs, "w9"), blobBytes(fs); got == 0 || got > crp.Piece || all != got {
		t.Fatalf("under a full cap the new watch sent %d bytes (all watches %d), want one piece of its own", got, all)
	}
}

// G4 (RKG-3, RAG-3): after a re-SUB with another uuid, a late ACK of the old file's offsets above anything the new
// window sent is ignored (logged once): it used to free the new window, 4 MB in flight that nobody received.
func TestTxAckAboveWhatTheWindowSentIsIgnored(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 80)
	bigTranscript(t, env, uuidN(2), 80)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	oldMax := lastO(t, c.take())
	for i := 0; i < 3; i++ { // the client reads on in the old file
		if err := tx.Ack(c, crp.Obj{"w": oldMax}); err != nil {
			t.Fatal(err)
		}
		tx.flushWG.Wait()
		oldMax = lastO(t, c.take())
	}
	subTx(t, tx, c, "w", uuidN(2))
	tx.pollAll()
	first := blobBytes(c.take())
	for i := 0; i < 2; i++ {
		if err := tx.Ack(c, crp.Obj{"w": oldMax}); err != nil {
			t.Fatal(err)
		}
		tx.flushWG.Wait()
	}
	second := blobBytes(c.take())
	if first < daemon.MaxUnackedTxBytes-crp.Piece || second != 0 {
		t.Fatalf("new window sent %d, then %d more after ACKs of the old offset %d: the window is %d", first, second, oldMax,
			daemon.MaxUnackedTxBytes)
	}
	if n := strings.Count(logOf(t, env.Paths.CRDir), "ev=tx-ack-beyond wid=w "); n != 1 {
		t.Fatalf("tx-ack-beyond logged %d times, want once for the watch", n)
	}
}

// G4 (dodatek B2bc-2, opravy po kontrole 2): a re-SUB of the same uuid takes over a FULL window with its topO: the
// rightful ACKs of the carried pieces free it and the whole transcript arrives. Without topO the carried pieces'
// ACKs were all "above" and the window stood for good.
func TestTxResubOfTheSameUuidTakesTheWindowsTopAlong(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const lines = 50
	bigTranscript(t, env, uuidN(1), lines)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	carried := lastO(t, c.take()) // a full window in flight, not acknowledged
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": carried, "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	if got := blobBytes(c.take()); got != 0 {
		t.Fatalf("the re-SUB of the same uuid sent %d bytes past a full carried window", got)
	}
	last := carried
	for round := 0; round < 20 && last < lines*100001; round++ {
		if err := tx.Ack(c, crp.Obj{"w": last}); err != nil {
			t.Fatal(err)
		}
		tx.flushWG.Wait()
		tx.pollAll()
		fs := c.take()
		if len(fs) == 0 {
			t.Fatalf("round %d: the ACK of %d (carried pieces up to %d) freed nothing", round, last, carried)
		}
		last = lastO(t, fs)
	}
	if last != lines*100001 {
		t.Fatalf("delivered up to %d of %d", last, lines*100001)
	}
}

// G5 (RTG-2): a wid re-SUBed 20 times with alternating uuids and nothing acknowledged: the replaced windows stay in
// the connection's sum, so what is in flight stays at the cap plus a piece per watch (it was 41 MB, over the
// writer's 32 MiB queue). An ACK of a piece sent after them proves them written: the sum lets go and the current
// watch sends its window.
func TestTxReplacedWindowsStayInTheConnectionsSum(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 40)
	bigTranscript(t, env, uuidN(2), 40)
	const subs = 20
	var total int64
	var fs []crp.Frame
	for i := 0; i < subs; i++ {
		subTx(t, tx, c, "w", uuidN(1+i%2))
		tx.pollAll()
		fs = c.take()
		total += blobBytes(fs)
	}
	if total > 16<<20+subs*crp.Piece {
		t.Fatalf("%d re-SUBs with alternating uuids, no ACK: %d bytes in flight, over the cap %d plus a piece per watch", subs, total, 16<<20)
	}
	if len(fs) == 0 {
		t.Fatal("the last watch got no piece under the full cap: a watch with an empty window waits behind the others")
	}
	if err := tx.Ack(c, crp.Obj{"w": lastO(t, fs)}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if got := blobBytes(c.take()); got < daemon.MaxUnackedTxBytes-2*crp.Piece {
		t.Fatalf("after an ACK of the current watch's piece it sent %d bytes: the replaced windows were never let go", got)
	}
}

// txCli is a client of one wid "w": it takes every queued frame, acknowledges the maximum o of the current base and
// starts that maximum over at a piece with reset (the base changed), one ACK per turn.
type txCli struct {
	tx           *txProvider
	c            *fakeConn
	given, acked int64
	lastO        int64
}

func (k *txCli) turn() int {
	fs := k.c.take()
	for _, f := range fs {
		o, _ := crp.Int(f.Header, "o")
		if r, _ := f.Header["reset"].(bool); r {
			k.given, k.acked = 0, 0
		}
		k.lastO, k.given = o, max(k.given, o)
	}
	if k.given > k.acked {
		_ = k.tx.Ack(k.c, crp.Obj{"w": k.given})
		k.acked = k.given
		k.tx.flushWG.Wait()
	}
	return len(fs)
}

func (k *txCli) run(rounds int) {
	for i, idle := 0, 0; i < rounds && idle < 4; i++ {
		k.tx.pollAll()
		if k.turn() == 0 {
			idle++
		} else {
			idle = 0
		}
	}
}

// grow appends 3 MB in steps after a shrink, with turns between, and returns the final size.
func (k *txCli) grow(t *testing.T, p string) int64 {
	t.Helper()
	f, err := os.OpenFile(p, os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	line := append(bytes.Repeat([]byte("b"), 9999), '\n')
	for i := 0; i < 30; i++ {
		if _, err := f.Write(bytes.Repeat(line, 10)); err != nil {
			t.Fatal(err)
		}
		k.run(3)
	}
	f.Close()
	k.run(100)
	st, err := os.Stat(p)
	if err != nil {
		t.Fatal(err)
	}
	return st.Size()
}

// G6 (dodatek B2bc-2 V3, probe T1): the transcript shrinks while a window of the old base is in flight; the poll finds
// the file shorter than its offset and the watch starts over with reset. The window starts over with it: before, the
// old base's pieces stayed at the head of the window, the new base's small ACKs never freed them and the watch stood
// after about one window (2 099 152 of 3 050 000 in the probe).
func TestTxAShrunkTranscriptStartsTheWindowOver(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	line := append(bytes.Repeat([]byte("b"), 9999), '\n')
	p := transcript(t, env, uuidN(1), bytes.Repeat(line, 300))
	subTx(t, tx, c, "w", uuidN(1))
	k := &txCli{tx: tx, c: c}
	tx.pollAll()
	k.turn()
	tx.pollAll() // a window of the old base in flight when the file shrinks
	if err := os.WriteFile(p, bytes.Repeat(line, 5), 0o600); err != nil {
		t.Fatal(err)
	}
	k.run(5)
	if size := k.grow(t, p); k.lastO != size {
		t.Fatalf("delivered up to %d of %d after the shrink", k.lastO, size)
	}
}

// G6: the other reset, a read that fails in the flush (the file shrank below the pending delta): the window starts
// over too.
func TestTxAFailedReadStartsTheWindowOver(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 60)
	p := filepath.Join(env.Paths.Projects, "-x", uuidN(1)+".jsonl")
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	fs := c.take()
	half, _ := crp.Int(fs[len(fs)/2].Header, "o")
	line := append(bytes.Repeat([]byte("b"), 9999), '\n')
	if err := os.WriteFile(p, bytes.Repeat(line, 5), 0o600); err != nil {
		t.Fatal(err)
	}
	k := &txCli{tx: tx, c: c, given: half, acked: half, lastO: lastO(t, fs)}
	if err := tx.Ack(c, crp.Obj{"w": half}); err != nil { // the next piece's read fails: the watch starts over
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	tx.mu.Lock()
	model := tx.watches["c"]["w"].model
	tx.mu.Unlock()
	if model.Off != 0 || !model.pendingReset {
		t.Fatalf("no failed read in the flush: model %+v", model)
	}
	k.run(5)
	if size := k.grow(t, p); k.lastO != size {
		t.Fatalf("delivered up to %d of %d after the failed read", k.lastO, size)
	}
}

// G7 (RAG-5, RKG-8): an UNSUB that comes after Gone (closeConn on another goroutine) leaves no mark behind.
func TestEvUnsubAfterGoneLeavesNoMark(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	writeLines(t, env.Paths.Events, 1, 3, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	c := newConn("c")
	if _, err := e.Sub(c, crp.Obj{"st": "ev"}); err != nil {
		t.Fatal(err)
	}
	close(c.done)
	e.Gone(c)
	e.Unsub(c, crp.Obj{"st": "ev"})
	e.seq.mu.Lock()
	n := len(e.seq.dropped)
	e.seq.mu.Unlock()
	if n != 0 {
		t.Fatalf("an UNSUB after Gone left %d marks of a closed connection", n)
	}
}

// G8 (RTG-7): the cap is per connection: one connection at its cap does not hold back the watch of another.
func TestTxConnectionCapIsPerConnection(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	a, b := newConn("a"), newConn("b")
	for i := 0; i < 11; i++ {
		bigTranscript(t, env, uuidN(i), 22)
	}
	for i := 0; i < 10; i++ {
		subTx(t, tx, a, fmt.Sprintf("w%d", i), uuidN(i))
	}
	tx.pollAll()
	if full := blobBytes(a.take()); full < 16<<20-crp.Piece {
		t.Fatalf("connection a sent %d, want its cap", full)
	}
	subTx(t, tx, b, "x", uuidN(10))
	tx.pollAll()
	if got := blobBytes(b.take()); got < daemon.MaxUnackedTxBytes-crp.Piece {
		t.Fatalf("connection b's only watch sent %d bytes while a was at its cap, want its window", got)
	}
}

// G1: a watch replaced (re-SUB of the same uuid, the window is shared) while the flusher reads its piece: the piece is
// not sent, and its reservation goes back to the window. Left in, the never-sent piece would stop every later ACK at
// it and the window would stand; sent, the client would get its bytes twice.
func TestTxAPieceReadForAReplacedWatchGoesBackToTheWindow(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const lines = 60
	bigTranscript(t, env, uuidN(1), lines)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	at := lastO(t, c.take())
	release, entered := make(chan struct{}), make(chan struct{})
	var first sync.Once
	tx.beforeOpen = func(string) {
		first.Do(func() { close(entered); <-release })
	}
	defer func() {
		select {
		case <-release:
		default:
			close(release)
		}
	}()
	if err := tx.Ack(c, crp.Obj{"w": at}); err != nil { // the flusher reserves the next piece and blocks in its read
		t.Fatal(err)
	}
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("the flusher never started its read")
	}
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": at, "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	close(release)
	tx.flushWG.Wait()
	next := at
	for round := 0; round < 20 && next < lines*100001; round++ {
		tx.pollAll()
		fs := c.take()
		if len(fs) == 0 {
			t.Fatalf("round %d: nothing more after %d of %d", round, next, lines*100001)
		}
		for _, f := range fs {
			fo, _ := crp.Int(f.Header, "f")
			oo, _ := crp.Int(f.Header, "o")
			if fo != next {
				t.Fatalf("round %d: a piece from %d, want %d (the replaced watch's piece went out)", round, fo, next)
			}
			next = oo
		}
		if err := tx.Ack(c, crp.Obj{"w": next}); err != nil {
			t.Fatal(err)
		}
		tx.flushWG.Wait()
	}
	if next != lines*100001 {
		t.Fatalf("delivered up to %d of %d", next, lines*100001)
	}
}

// ---- crd 0.2.1, kolo 1c (dodatek B2bc-3 §3.4 Gc1–Gc11): the findings of the verification of kolo 1b, each test names
// its finding. The reviewers' probes (zz_rtgb_test.go, zz_adv*_test.go) are taken over here.

// sumOf is the connection's sum (watches and retired windows) and how many entries hold its retired windows.
func sumOf(tx *txProvider, c daemon.Conn) (sum int64, retired int) {
	tx.mu.Lock()
	defer tx.mu.Unlock()
	return tx.connSentB(c), retiredEntries(tx, c.ID())
}

// retiredEntries counts the entries that hold conn's retired windows (t.mu held): one per window when they are a list,
// one when they are summed (read by reflection, so the tests also run against the list of kolo 1b, D18).
func retiredEntries(tx *txProvider, conn string) int {
	v := reflect.ValueOf(tx.retired).MapIndex(reflect.ValueOf(conn))
	switch {
	case !v.IsValid():
		return 0
	case v.Kind() == reflect.Slice:
		return v.Len()
	default:
		return 1
	}
}

// Gc1 (RAGb-1): the app's own pattern, UNSUB of a wid and SUB of a new one (CT's generation of wids), in 4 rounds of
// 64 watches and no ACK at all. The UNSUB keeps the windows in the connection's sum like a re-SUB with another uuid,
// so what is in flight stays at the cap plus a piece per SUB (kolo 1b: 67 MB, the writer's queue is 32 MiB).
func TestTxUnsubAndSubOfNewWidsStayUnderTheCap(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	for i := 0; i < 9; i++ {
		bigTranscript(t, env, uuidN(i), 22)
	}
	const rounds, perRound = 4, MaxTxWatchesPerConn
	var total int64
	for round := 0; round < rounds; round++ {
		if round > 0 {
			for i := 0; i < perRound; i++ {
				tx.Unsub(c, crp.Obj{"st": "tx", "wid": fmt.Sprintf("r%d-w%d", round-1, i)})
			}
			tx.flushWG.Wait()
		}
		for i := 0; i < perRound; i++ {
			subTx(t, tx, c, fmt.Sprintf("r%d-w%d", round, i), uuidN(i%9))
		}
		tx.pollAll()
		tx.flushWG.Wait()
		total += blobBytes(c.take())
	}
	if limit := int64(16<<20 + rounds*perRound*crp.Piece); total > limit {
		t.Fatalf("%d rounds of UNSUB and SUB of %d new wids, no ACK: %d bytes in flight, over the cap plus a piece per SUB (%d)",
			rounds, perRound, total, limit)
	}
}

// Gc2 (RAGb-3, RKGb-1): 4 000 rotations of one wid between two uuids and no ACK: the retired windows of the connection
// are at most maxRetired entries (kolo 1b: 3 999 entries, each costing memory and a step of every reservation; kolo 2,
// RKGc-1/RAGc-1: 8 instead of 1), and they sum them: the connection's sum is everything sent.
func TestTxRetiredWindowsAreOneEntryPerConnection(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 3)
	bigTranscript(t, env, uuidN(2), 3)
	var total int64
	for i := 0; i < 4000; i++ {
		subTx(t, tx, c, "w", uuidN(1+i%2))
		tx.pollAll()
		total += blobBytes(c.take())
	}
	if sum, n := sumOf(tx, c); n > 8 || sum != total {
		t.Fatalf("after 4000 rotations with no ACK: %d entries of retired windows (want at most 8), the connection's sum %d of %d sent", n, sum, total)
	}
}

// Gc2: the summed entry waits for a piece reserved after the LATEST window it holds. A's window retires, A's new
// watch sends, B's window retires after that: an ACK of A's new pieces proves A's old window written but not B's,
// so the sum stays (B's bytes are in it). A piece of B's new watch, reserved after both, lets it go.
func TestTxTheRetiredSumWaitsForAPieceAfterItsLatestWindow(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	for i := 1; i <= 4; i++ {
		bigTranscript(t, env, uuidN(i), 1)
	}
	subTx(t, tx, c, "a", uuidN(1))
	subTx(t, tx, c, "b", uuidN(3))
	tx.pollAll()
	bOld := bytesOf(c.take(), "b")
	subTx(t, tx, c, "a", uuidN(2)) // A's old window retires
	tx.pollAll()
	aNew := topsOf(c.take())["a"]
	subTx(t, tx, c, "b", uuidN(4)) // B's retires after A's new pieces
	if err := tx.Ack(c, crp.Obj{"a": aNew}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if sum, n := sumOf(tx, c); n == 0 || sum < bOld {
		t.Fatalf("an ACK of pieces reserved before B's window retired let it go: sum %d (B's old window %d), %d entries", sum, bOld, n)
	}
	tx.pollAll()
	if err := tx.Ack(c, topsOf(c.take())); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if sum, n := sumOf(tx, c); n != 0 || sum != 0 {
		t.Fatalf("an ACK of B's new pieces, reserved after every retired window, left sum %d, %d entries", sum, n)
	}
}

// RB26: one ACK of many wids proves by its latest piece, whatever the order of the wids in it: a ACK that holds an
// older wid and the piece reserved after the retirement lets the retired window go at once (the app sends one merged
// ACK per turn). Repeated, because the order of a map is random.
func TestTxAMergedAckProvesByItsLatestPiece(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	for i := 1; i <= 3; i++ {
		bigTranscript(t, env, uuidN(i), 1)
	}
	for rep := 0; rep < 24; rep++ {
		s, _ := newTx(env)
		tx := s.(*txProvider)
		c := newConn("c")
		subTx(t, tx, c, "old", uuidN(1))
		subTx(t, tx, c, "w", uuidN(2))
		tx.pollAll()
		tops := topsOf(c.take())
		subTx(t, tx, c, "w", uuidN(3)) // w's window retires after old's pieces
		tx.pollAll()
		tops["w"] = topsOf(c.take())["w"]
		if err := tx.Ack(c, tops); err != nil {
			t.Fatal(err)
		}
		tx.flushWG.Wait()
		if _, n := sumOf(tx, c); n != 0 {
			t.Fatalf("rep %d: an ACK of %v (w's piece reserved after the retirement) kept the retired window", rep, tops)
		}
	}
}

// Gc4 (RAGb-4, mutant Mi): poll loop, ACKs, uuid rotations and UNSUB/SUB from several goroutines. The pieces of a watch
// go out in order: per (wid, u) a frame continues the previous one (f == its o), or starts a watch (f 1) or a reset
// (f 0). Without the guard of `reading` in reserve two readers of one watch sent pieces out of order (37 in the probe).
func TestTxPiecesStayInOrderUnderLoad(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	for i := 0; i < 16; i++ {
		bigTranscript(t, env, uuidN(i), 25)
	}
	const W = 8
	sub := func(w, u int) {
		_, _ = tx.Sub(c, crp.Obj{"st": "tx", "wid": fmt.Sprintf("w%d", w), "uuid": uuidN(u), "off": int64(1), "enc": "gzip"})
	}
	for w := 0; w < W; w++ {
		sub(w, w)
	}
	stop := make(chan struct{})
	started := make(chan struct{})
	go func() { close(started); tx.Start(stop) }()
	<-started
	var all []crp.Frame
	deadline := time.Now().Add(3 * time.Second)
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { // the client: takes what came, acknowledges the last o of each wid
		defer wg.Done()
		for time.Now().Before(deadline) {
			fs := c.take()
			all = append(all, fs...)
			a := crp.Obj{}
			for _, f := range fs {
				wid, _ := crp.Str(f.Header, "wid")
				o, _ := crp.Int(f.Header, "o")
				a[wid] = o
			}
			if len(a) > 0 {
				_ = tx.Ack(c, a)
			}
			time.Sleep(time.Millisecond)
		}
	}()
	go func() { // rotations, close and reopen, polls
		defer wg.Done()
		r := rand.New(rand.NewSource(1))
		for time.Now().Before(deadline) {
			w := r.Intn(W)
			switch r.Intn(3) {
			case 0:
				sub(w, w+8*r.Intn(2))
			case 1:
				tx.Unsub(c, crp.Obj{"st": "tx", "wid": fmt.Sprintf("w%d", w)})
				sub(w, w+8*r.Intn(2))
			case 2:
				tx.pollAll()
			}
			time.Sleep(time.Duration(r.Intn(3)) * time.Millisecond)
		}
	}()
	wg.Wait()
	close(stop)
	tx.flushWG.Wait()
	all = append(all, c.take()...)
	prev := map[string]int64{}
	bad := 0
	for _, f := range all {
		wid, _ := crp.Str(f.Header, "wid")
		u, _ := crp.Str(f.Header, "u")
		ff, _ := crp.Int(f.Header, "f")
		o, _ := crp.Int(f.Header, "o")
		k := wid + "/" + u
		if p, ok := prev[k]; ok && ff != p && ff != 1 && ff != 0 {
			if bad++; bad <= 4 {
				t.Errorf("%s: a piece from %d after one up to %d", k, ff, p)
			}
		}
		prev[k] = o
	}
	if len(all) < 100 {
		t.Fatalf("only %d frames under load", len(all))
	}
	if bad > 0 {
		t.Fatalf("%d of %d frames out of order", bad, len(all))
	}
}

// Gc4 (RAGb-4, mutant Mi), deterministic: one ACK frees two watches; the flusher takes both and blocks in the read of
// the first one's piece (X). A poll of the other one (Y) reserves Y's next piece and blocks in its read. When the
// flusher goes on to Y it must leave Y alone (the poll is reading it): a second reader would send Y's later pieces
// before the poll's piece.
func TestTxAWatchHasOneReaderAtATime(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 60)
	bigTranscript(t, env, uuidN(2), 60)
	subTx(t, tx, c, "a", uuidN(1))
	subTx(t, tx, c, "b", uuidN(2))
	tx.pollAll()
	tops := topsOf(c.take())
	var calls sync.Mutex
	n, first := 0, ""
	in1, rel1, in2, rel2 := make(chan struct{}), make(chan struct{}), make(chan struct{}), make(chan struct{})
	freed := false
	free := func() {
		if !freed {
			freed = true
			close(rel1)
			close(rel2)
		}
	}
	defer free()
	tx.beforeRead = func(path string) {
		calls.Lock()
		n++
		k := n
		if k == 1 {
			first = path
		}
		calls.Unlock()
		switch k {
		case 1: // the flusher, in the read of X's piece
			close(in1)
			<-rel1
		case 2: // the poll, in the read of Y's piece
			close(in2)
			<-rel2
		}
	}
	if err := tx.Ack(c, tops); err != nil {
		t.Fatal(err)
	}
	select {
	case <-in1:
	case <-time.After(5 * time.Second):
		t.Fatal("the flusher never started its read")
	}
	tx.mu.Lock()
	var y *txWatch
	for _, w := range tx.watches["c"] {
		if w.path != first {
			y = w
		}
	}
	tx.mu.Unlock()
	polled := make(chan struct{})
	go func() { tx.poll(y); close(polled) }()
	select {
	case <-in2:
	case <-time.After(5 * time.Second):
		t.Fatal("the poll never started its read of the other watch's piece")
	}
	close(rel1)
	tx.flushWG.Wait() // the flusher goes on to Y while the poll still reads Y's piece
	close(rel2)
	freed = true
	<-polled
	prev := tops[y.wid].(int64)
	for _, f := range c.take() {
		if w, _ := crp.Str(f.Header, "wid"); w != y.wid {
			continue
		}
		ff, _ := crp.Int(f.Header, "f")
		if ff != prev {
			t.Fatalf("%s: a piece from %d after one up to %d: a second reader sent the watch's later pieces first", y.wid, ff, prev)
		}
		prev, _ = crp.Int(f.Header, "o")
	}
	if prev == tops[y.wid].(int64) {
		t.Fatalf("%s sent nothing after the ACK", y.wid)
	}
}

// RB9 (RTGb-2): an idle poll at the same size is no shrink: the window stays and the ACK of what it sent frees it
// (as a reset it went to the retired windows, and the ACK of everything sent was "beyond" the new one).
func TestTxIdlePollKeepsTheWindow(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 10)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	top := lastO(t, c.take())
	tx.pollAll() // nothing new: size == Off
	if err := tx.Ack(c, crp.Obj{"w": top}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if n, r := sumOf(tx, c); n != 0 || r != 0 {
		t.Fatalf("after an idle poll and the ACK of everything sent: %d bytes still count (%d retired entries)", n, r)
	}
}

// RB1 + RB8 (RTGb-4): a piece read for a replaced watch (same uuid, shared window) goes back: the window's sentB is the
// sum of its pieces, and nothing is retired (the window is the new watch's).
func TestTxAReplacedReadLeavesTheWindowExact(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 60)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	at := lastO(t, c.take())
	release, entered := make(chan struct{}), make(chan struct{})
	var first sync.Once
	tx.beforeOpen = func(string) { first.Do(func() { close(entered); <-release }) }
	if err := tx.Ack(c, crp.Obj{"w": at}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		close(release)
		t.Fatal("the flusher never started its read")
	}
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": at, "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	close(release)
	tx.flushWG.Wait()
	tx.mu.Lock()
	win := tx.watches["c"]["w"].win
	var pieces int64
	for _, p := range win.sentO {
		pieces += p.n
	}
	sentB, sum, ret := win.sentB, tx.connSentB(c), retiredEntries(tx, "c")
	tx.mu.Unlock()
	if sentB != pieces || sum != sentB || ret != 0 {
		t.Fatalf("window sentB %d, its pieces %d, connection sum %d, retired entries %d", sentB, pieces, sum, ret)
	}
}

// RB8 (RTGb-4): a piece read for a watch replaced (same uuid) while the shared window still has bytes in flight: the
// old watch must not retire the window the new watch holds (it would count twice in the connection's sum).
func TestTxAReplacedReadWithBytesInFlightRetiresNothing(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 60)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	fs := c.take()
	half, _ := crp.Int(fs[len(fs)/2].Header, "o")
	release, entered := make(chan struct{}), make(chan struct{})
	var first sync.Once
	tx.beforeOpen = func(string) { first.Do(func() { close(entered); <-release }) }
	if err := tx.Ack(c, crp.Obj{"w": half}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		close(release)
		t.Fatal("the flusher never started its read")
	}
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidN(1), "off": half, "enc": "none"}); err != nil {
		t.Fatal(err)
	}
	close(release)
	tx.flushWG.Wait()
	tx.mu.Lock()
	win := tx.watches["c"]["w"].win
	sentB, sum, ret := win.sentB, tx.connSentB(c), retiredEntries(tx, "c")
	tx.mu.Unlock()
	if sentB == 0 || sum != sentB || ret != 0 {
		t.Fatalf("window %d, connection sum %d, retired entries %d", sentB, sum, ret)
	}
}

// RB2 + RB5 = Mf (RTGb-3, RAGb-5): an ACK of a piece reserved BEFORE the retirement proves nothing, also the piece
// reserved last before it (its seq equals the retirement's): the retired window stays in the sum.
func TestTxAnAckOfAnOlderPieceKeepsTheRetiredWindow(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 5)
	bigTranscript(t, env, uuidN(2), 5)
	bigTranscript(t, env, uuidN(3), 5)
	subTx(t, tx, c, "w1", uuidN(1))
	tx.pollAll()
	w1 := blobBytes(c.take())
	subTx(t, tx, c, "w2", uuidN(2))
	tx.pollAll() // w2's pieces are the latest reservations
	top2 := lastO(t, c.take())
	subTx(t, tx, c, "w1", uuidN(3)) // w1's window retires after them
	if err := tx.Ack(c, crp.Obj{"w2": top2}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if sum, r := sumOf(tx, c); r != 1 || sum != w1 {
		t.Fatalf("an ACK of pieces reserved before the retirement let the retired window go: %d retired entries, sum %d (w1 sent %d)", r, sum, w1)
	}
}

// RB11 (RTGb-5): one ACK frame for many wids, one of them above its window: the others are still acknowledged.
func TestTxAnAckBeyondForOneWidStillAcksTheOthers(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const n = 16
	for i := 0; i < n; i++ {
		bigTranscript(t, env, uuidN(i), 1)
		subTx(t, tx, c, fmt.Sprintf("w%d", i), uuidN(i))
	}
	tx.pollAll()
	tops := topsOf(c.take())
	ack := crp.Obj{}
	for wid, o := range tops {
		ack[wid] = o.(int64) + 1000 // beyond
	}
	ack["w0"] = tops["w0"]
	if err := tx.Ack(c, ack); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	tx.mu.Lock()
	left := tx.watches["c"]["w0"].win.sentB
	tx.mu.Unlock()
	if left != 0 {
		t.Fatalf("w0's rightful ACK in a frame with %d ACKs beyond left %d bytes in its window", n-1, left)
	}
}

// RB7 = Mm (RTGb-5, RAGb-5): a re-SUB of the same uuid from a lower offset keeps the carried topO: a rightful ACK of the
// carried pieces still frees them after the new watch sent lower pieces.
func TestTxTopOStaysTheMaximum(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 15)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	top := lastO(t, c.take())
	subTx(t, tx, c, "w", uuidN(1)) // same uuid, from off 1 again
	tx.pollAll()
	lower := lastO(t, c.take())
	if lower >= top {
		t.Fatalf("setup: the new watch reached %d, want below %d", lower, top)
	}
	if err := tx.Ack(c, crp.Obj{"w": top}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	tx.mu.Lock()
	beyond := tx.watches["c"]["w"].ackBeyond
	tx.mu.Unlock()
	if beyond {
		t.Fatalf("the ACK of the carried top %d was taken as beyond the window (new pieces up to %d)", top, lower)
	}
}

// RB3 = Mh (RTGb-5, RAGb-5): after a re-SUB of the same uuid from a lower offset, an ACK of the carried top stops at
// the new watch's piece that is still being read (reserved, never sent): it is not freed.
func TestTxAnAckStopsAtAPieceStillRead(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 15)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	top := lastO(t, c.take())
	subTx(t, tx, c, "w", uuidN(1))
	release, entered := make(chan struct{}), make(chan struct{})
	var opens int
	tx.beforeOpen = func(string) { // the poll's own open is the first, the flush's the second
		if opens++; opens == 2 {
			close(entered)
			<-release
		}
	}
	done := make(chan struct{})
	go func() { tx.pollAll(); close(done) }()
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("the flush never started its read")
	}
	if err := tx.Ack(c, crp.Obj{"w": top}); err != nil {
		t.Fatal(err)
	}
	tx.mu.Lock()
	win := tx.watches["c"]["w"].win
	sentB, nO := win.sentB, len(win.sentO)
	tx.mu.Unlock()
	close(release)
	<-done
	tx.flushWG.Wait()
	if sentB == 0 || nO != 1 {
		t.Fatalf("the ACK freed the piece still being read: window %d bytes, %d pieces", sentB, nO)
	}
}

// RB32 (RTGb-4): the window a failed read takes from its watch stays in the connection's sum.
func TestTxAFailedReadRetiresTheWindow(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 60)
	p := filepath.Join(env.Paths.Projects, "-x", uuidN(1)+".jsonl")
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	fs := c.take()
	half, _ := crp.Int(fs[len(fs)/2].Header, "o")
	if err := os.WriteFile(p, bytes.Repeat(append(bytes.Repeat([]byte("b"), 9999), '\n'), 5), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := tx.Ack(c, crp.Obj{"w": half}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if n, r := sumOf(tx, c); n == 0 || r != 1 {
		t.Fatalf("after the failed read the unacknowledged rest of the window no longer counts: sum %d, retired entries %d", n, r)
	}
}

// RB33 (RTGb-4): the window a shrink takes from its watch stays in the connection's sum.
func TestTxAShrinkRetiresTheWindow(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 10)
	p := filepath.Join(env.Paths.Projects, "-x", uuidN(1)+".jsonl")
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	sent := blobBytes(c.take())
	if err := os.WriteFile(p, bytes.Repeat(append(bytes.Repeat([]byte("b"), 9999), '\n'), 5), 0o600); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	if n, r := sumOf(tx, c); n < sent || r != 1 {
		t.Fatalf("after the shrink the old base's %d unacknowledged bytes no longer count: sum %d, retired entries %d", sent, n, r)
	}
}

// RB10 = Ml (RTGb-6, RAGb-5): Gone forgets the connection's retired windows.
func TestTxGoneForgetsRetired(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 5)
	bigTranscript(t, env, uuidN(2), 5)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	subTx(t, tx, c, "w", uuidN(2))
	if _, r := sumOf(tx, c); r != 1 {
		t.Fatalf("setup: %d retired entries before Gone", r)
	}
	tx.Gone(c)
	tx.mu.Lock()
	n := len(tx.retired)
	tx.mu.Unlock()
	if n != 0 {
		t.Fatalf("Gone left %d connections' retired windows", n)
	}
}

// RB18 (RTGb-6): a re-SUB of the same uuid shares the window and retires nothing (else it counts twice).
func TestTxSameUuidRetiresNothing(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 5)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	sent := blobBytes(c.take())
	subTx(t, tx, c, "w", uuidN(1))
	if n, r := sumOf(tx, c); n != sent || r != 0 {
		t.Fatalf("a re-SUB of the same uuid: sum %d (sent %d), retired entries %d", n, sent, r)
	}
}

// ---- crd 0.2.1, kolo 2 (dodatek B2bc-4 §2.6: RKGc-1 = RAGc-1, RTGc-1, RAGc-2).

// retiredSum is the bytes of conn's retired windows (t.mu held), read by reflection like retiredEntries (one summed
// entry in kolo 1c, a list of entries since kolo 2), so the tests also run against kolo 1c (D18).
func retiredSum(tx *txProvider, conn string) int64 {
	v := reflect.ValueOf(tx.retired).MapIndex(reflect.ValueOf(conn))
	switch {
	case !v.IsValid():
		return 0
	case v.Kind() == reflect.Slice:
		var n int64
		for i := 0; i < v.Len(); i++ {
			n += v.Index(i).FieldByName("sentB").Int()
		}
		return n
	default:
		return v.FieldByName("sentB").Int()
	}
}

// bigLines writes <uuid>.jsonl of lines lines of 100 000 bytes like bigTranscript, a line at a time (a transcript of
// hundreds of MB without holding it in memory).
func bigLines(t *testing.T, env *daemon.Env, uuid string, lines int) {
	t.Helper()
	dir := filepath.Join(env.Paths.Projects, "-x")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	f, err := os.OpenFile(filepath.Join(dir, uuid+".jsonl"), os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	line := append(bytes.Repeat([]byte("b"), 100000), '\n')
	for i := 0; i < lines; i++ {
		if _, err := f.Write(line); err != nil {
			t.Fatal(err)
		}
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
}

// RKGc-1 = RAGc-1 (the reviewers' probe TestAdvC3SteadyChurn): W streams with a client that acknowledges every piece
// one turn later, and every turn another tab is closed and reopened under a new wid (the app's rotation: UNSUB and
// SUB of gen+1) whose pieces are never acknowledged. Each ACK proves written what was retired before W's acknowledged
// pieces were reserved. Kolo 1c kept one summed entry whose seq every retirement moved past every ACK, so it was never
// released: after ~55 turns it filled the cap and W got one piece a turn (48 KiB/turn, the sum 20.6 MB and growing).
func TestAdvC3SteadyChurn(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	const turns = 100
	bigLines(t, env, uuidN(1), turns*21+20) // W: more than its 2 MiB window for every turn
	bigTranscript(t, env, uuidN(2), 3)
	subTx(t, tx, c, "W", uuidN(1))
	subTx(t, tx, c, "x.0", uuidN(2))
	var ackW, steady int64
	for r := 0; r < turns; r++ {
		tx.Unsub(c, crp.Obj{"st": "tx", "wid": fmt.Sprintf("x.%d", r)})
		subTx(t, tx, c, fmt.Sprintf("x.%d", r+1), uuidN(2))
		if ackW > 0 {
			if err := tx.Ack(c, crp.Obj{"W": ackW}); err != nil { // what came last turn, after this turn's rotation
				t.Fatal(err)
			}
		}
		tx.pollAll()
		tx.flushWG.Wait()
		fs := c.take()
		if r >= turns-20 {
			steady += bytesOf(fs, "W")
		}
		if o, ok := topsOf(fs)["W"].(int64); ok && o > ackW {
			ackW = o
		}
	}
	tx.mu.Lock()
	ret, n := retiredSum(tx, "c"), retiredEntries(tx, "c")
	tx.mu.Unlock()
	t.Logf("W got %d KiB/turn in the last 20 of %d turns, retired %d bytes in %d entries", steady/20/1024, turns, ret, n)
	if ret > MaxTxConnBytes || steady < 20<<20 {
		t.Fatalf("%d turns of a rotation per turn, ACK one turn late: W got %d KiB/turn in the last 20 turns (want over 1 MiB), "+
			"retired %d bytes in %d entries (cap %d)", turns, steady/20/1024, ret, n, MaxTxConnBytes)
	}
}

// RKGc-1: more than maxRetired windows retired within one round trip: the two oldest merge into one with the LATER
// seq. A piece of p reserved after the first retirement but before the second proves only the first written, and the
// merged entry holds the second as well, so an ACK of it releases nothing (mutant: the merged entry keeps the earlier
// seq and the ACK lets the second window go before its pieces were written).
func TestTxMergedRetiredWindowsWaitForTheLaterOne(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	for i := 1; i <= 3; i++ {
		bigTranscript(t, env, uuidN(i), 1)
	}
	subTx(t, tx, c, "a", uuidN(1))
	tx.pollAll()
	c.take()
	subTx(t, tx, c, "a", uuidN(2)) // retirement 1
	subTx(t, tx, c, "p", uuidN(3))
	tx.pollAll() // p's whole transcript (inside its window) and a's new pieces: reserved after retirement 1
	proof := topsOf(c.take())["p"]
	var last crp.Obj
	for i := 0; i < maxRetired; i++ { // retirements 2..9: the first two merge
		subTx(t, tx, c, "a", uuidN(1+i%2)) // a is on uuid 2: uuid 1, 2, 1, … each retires its window
		tx.pollAll()
		last = topsOf(c.take())
	}
	tx.mu.Lock()
	before, n := retiredSum(tx, "c"), retiredEntries(tx, "c")
	tx.mu.Unlock()
	if n != maxRetired || before == 0 {
		t.Fatalf("setup: %d retired entries of %d bytes, want %d", n, before, maxRetired)
	}
	if err := tx.Ack(c, crp.Obj{"p": proof}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	tx.mu.Lock()
	after := retiredSum(tx, "c")
	tx.mu.Unlock()
	if after != before {
		t.Fatalf("an ACK of a piece reserved between the first and the second retirement released %d of %d retired bytes "+
			"(the second window was merged with the first)", before-after, before)
	}
	// a's current pieces were reserved after every retirement: their ACK releases every entry at once
	if err := tx.Ack(c, crp.Obj{"a": last["a"]}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if sum, n := sumOf(tx, c); n != 0 || sum != 0 {
		t.Fatalf("an ACK of pieces reserved after every retirement left sum %d in %d retired entries", sum, n)
	}
}

// RTGc-1 (the reviewers' probe, mutant N10 of the tests: an UNSUB that retires only windows of more than one piece):
// the UNSUB of a watch whose window holds exactly one piece keeps that piece in the connection's sum.
func TestZZUnsubOfAOnePieceWindowKeepsItInTheSum(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 1)
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	tx.flushWG.Wait()
	fs := c.take()
	if len(fs) < 2 {
		t.Fatalf("want at least 2 pieces, got %d", len(fs))
	}
	o, _ := crp.Int(fs[len(fs)-2].Header, "o")
	if err := tx.Ack(c, crp.Obj{"w": o}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	before, _ := sumOf(tx, c)
	if before <= 0 || before > crp.Piece {
		t.Fatalf("setup: window should hold one piece, holds %d", before)
	}
	tx.Unsub(c, crp.Obj{"st": "tx", "wid": "w"})
	tx.flushWG.Wait()
	if after, n := sumOf(tx, c); after != before || n != 1 {
		t.Fatalf("UNSUB of a one-piece window: sum %d (was %d), %d retired entries", after, before, n)
	}
}

// RAGc-2 (mutant N14 of the adversarial review: retire without its guard `sentB > 0`): retiring an empty window keeps
// nothing. A's window retires with bytes, A's new pieces are reserved after it, then the UNSUB of an idle watch retires
// an empty window: the ACK of A's new pieces releases everything (an entry for the empty window, with its later seq,
// would stay and in kolo 1c would have held back the release of A's old window).
func TestTxAnEmptyWindowRetiresNothing(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 1)
	bigTranscript(t, env, uuidN(2), 1)
	subTx(t, tx, c, "a", uuidN(1))
	tx.pollAll()
	tx.flushWG.Wait()
	c.take()
	subTx(t, tx, c, "a", uuidN(2)) // a's window retires (with bytes)
	tx.pollAll()
	tx.flushWG.Wait()
	tops := topsOf(c.take())       // a's new pieces, reserved after the retirement
	subTx(t, tx, c, "e", uuidN(9)) // no transcript: an empty window
	tx.pollAll()
	tx.flushWG.Wait()
	tx.Unsub(c, crp.Obj{"st": "tx", "wid": "e"})
	if _, n := sumOf(tx, c); n != 1 {
		t.Fatalf("the UNSUB of an idle watch: %d retired entries, want a's one", n)
	}
	if err := tx.Ack(c, tops); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if sum, n := sumOf(tx, c); n != 0 || sum != 0 {
		t.Fatalf("an ACK of pieces reserved after the last retired window with bytes left sum %d, %d entries", sum, n)
	}
}

// RAGc-2 (mutant N10 of the adversarial review: in the error branch of flush the window is retired before the piece
// that failed is given back to it): a failed read retires exactly the window's sent and unacknowledged bytes, not the
// piece that was reserved and never sent.
func TestTxAFailedReadRetiresOnlyWhatWasSent(t *testing.T) {
	env := evEnv(t, testenv.NewRoot(t))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	bigTranscript(t, env, uuidN(1), 60)
	p := filepath.Join(env.Paths.Projects, "-x", uuidN(1)+".jsonl")
	subTx(t, tx, c, "w", uuidN(1))
	tx.pollAll()
	fs := c.take()
	half, _ := crp.Int(fs[len(fs)/2].Header, "o")
	var rest int64 // sent and not acknowledged
	for _, f := range fs {
		if o, _ := crp.Int(f.Header, "o"); o > half {
			rest += int64(len(f.Blob))
		}
	}
	if err := os.WriteFile(p, bytes.Repeat(append(bytes.Repeat([]byte("b"), 9999), '\n'), 5), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := tx.Ack(c, crp.Obj{"w": half}); err != nil {
		t.Fatal(err)
	}
	tx.flushWG.Wait()
	if fs := c.take(); len(fs) != 0 {
		t.Fatalf("setup: the read did not fail, %d frames went out", len(fs))
	}
	if n, r := sumOf(tx, c); n != rest || r != 1 {
		t.Fatalf("after the failed read: sum %d, want the %d bytes sent and not acknowledged (%d retired entries)", n, rest, r)
	}
}
