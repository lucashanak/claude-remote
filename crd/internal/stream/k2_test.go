package stream

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Round 2 after review (dodatek 4): bounded ev reads, lazy tx pieces, the ring without a copy per append, the old
// inode read on after a rotation, crd.off racing a rename.

func followerOf(e *evProvider, src string) *follower {
	for _, fl := range e.followers {
		if fl.src == src {
			return fl
		}
	}
	return nil
}

func liveHeap() int64 {
	var m runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&m)
	return int64(m.HeapAlloc)
}

// Dodatek 4 bod 8 (advB F2): 8 MiB of empty lines appended to events between real lines. The live heap while they are
// read stays small (one batch of lines, never a slice of every line of the block), and every line arrives once, in
// order: the offset moves only past the last line handed over.
func TestEvNewlineBurstIsReadInBoundedBatches(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	if err := os.WriteFile(env.Paths.Events, []byte("seed\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	const empties = 8 << 20
	var got []string
	n, peak := 0, int64(0)
	base := liveHeap()
	fl.emit = func(_ string, line []byte) {
		if len(line) > 0 {
			got = append(got, string(line))
			return
		}
		if n%(1<<20) == 0 { // the batch being handed over is live here
			if h := liveHeap() - base; h > peak {
				peak = h
			}
		}
		n++
	}
	var burst bytes.Buffer
	burst.WriteString("A1\nA2\nA3\n")
	burst.Write(bytes.Repeat([]byte{'\n'}, empties))
	burst.WriteString("Z1\nZ2\n")
	f, err := os.OpenFile(env.Paths.Events, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.Write(burst.Bytes()); err != nil {
		t.Fatal(err)
	}
	f.Close()
	burst = bytes.Buffer{}
	for i := 0; i < 5000 && len(got) < 5; i++ {
		e.round(false)
	}
	t.Logf("live heap peak +%d MiB, %d empty lines, lines %v", peak>>20, n, got)
	if peak > 16<<20 {
		t.Errorf("live heap grew by %d MiB while the burst was read", peak>>20)
	}
	if strings.Join(got, " ") != "A1 A2 A3 Z1 Z2" || n != empties {
		t.Fatalf("lines %v and %d empty lines, want A1 A2 A3 Z1 Z2 around %d", got, n, empties)
	}
}

// Dodatek 4 bod 10 (advB F3): a full ring takes an item without copying all of its items: 65 536 appends to a
// full ev ring cost little memory and time (B1a's copy per Append: some 26 GB and many seconds); the ring's view of
// first, last and the items stays what it was.
func TestRingAppendDoesNotCopyTheRing(t *testing.T) {
	r := NewRing("e", EvRingItems, BacklogPer)
	r.MaxBytes = EvRingBytes
	for i := 0; i < EvRingItems; i++ {
		r.Append("events", nil, nil)
	}
	var m0, m1 runtime.MemStats
	runtime.ReadMemStats(&m0)
	start := time.Now()
	const n = 1 << 16
	within(t, 30*time.Second, "65 536 appends to a full ring", func() {
		for i := 0; i < n; i++ {
			r.Append("events", nil, nil)
		}
	})
	el := time.Since(start)
	runtime.ReadMemStats(&m1)
	alloc := m1.TotalAlloc - m0.TotalAlloc
	t.Logf("%d appends: %v, allocated %d MiB", n, el, alloc>>20)
	if alloc > 64<<20 || el > 2*time.Second {
		t.Fatalf("%d appends to a full ring allocated %d MiB in %v", n, alloc>>20, el)
	}
	last := int64(EvRingItems + n)
	if r.Last() != last || r.First() != last-EvRingItems+1 || len(r.items) != EvRingItems || r.items[0].Seq != r.First() {
		t.Fatalf("first %d last %d len %d", r.First(), r.Last(), len(r.items))
	}
	if k, it, _ := r.NextFor(last - 1); k != "item" || it.Seq != last {
		t.Fatalf("NextFor: %s %d", k, it.Seq)
	}
}

// Dodatek 4 bod 10 (advB F3): 256 KiB of empty lines while the ev loop runs: the heartbeat never stalls (a round
// is one bounded batch, the loop goes on at once) and every line is in the ring soon.
func TestEvBurstKeepsTheHeartbeat(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	if err := os.WriteFile(env.Paths.Events, []byte("seed\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	s, _ := newEv(env)
	e := s.(*evProvider)
	e.rotateEvery = time.Hour
	stop := make(chan struct{})
	done := make(chan struct{})
	h0 := e.Heartbeat()
	go func() { e.Start(stop); close(done) }()
	defer func() { close(stop); <-done }()
	seq := func() int64 { e.seq.mu.Lock(); defer e.seq.mu.Unlock(); return e.seq.ring.Last() }
	// the burst comes after the start's rotation pass and first round (a rotation's final read of the old inode
	// would take it all at once, and the rounds would not be what is measured)
	deadline := time.Now().Add(5 * time.Second)
	for !e.Heartbeat().After(h0) && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if seq() != 1 {
		t.Fatalf("ev_seq %d before the burst", seq())
	}
	const n = 256 << 10
	f, err := os.OpenFile(env.Paths.Events, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.Write(bytes.Repeat([]byte{'\n'}, n)); err != nil {
		t.Fatal(err)
	}
	f.Close()
	start := time.Now()
	gap := time.Duration(0)
	for seq() < 1+n && time.Since(start) < 15*time.Second {
		time.Sleep(50 * time.Millisecond)
		if g := time.Since(e.Heartbeat()); g > gap {
			gap = g
		}
	}
	t.Logf("%d empty lines in the ring after %v, longest heartbeat age %v", seq()-1, time.Since(start), gap)
	if seq() != 1+n {
		t.Fatalf("ev_seq %d after 15 s, want %d", seq(), 1+n)
	}
	if gap > 2*time.Second {
		t.Fatalf("the ev heartbeat stood still for %v during the burst", gap)
	}
}

// Dodatek 4 bod 9 (advB F1): a resume with off > 0 into a transcript grown to a sparse 128 GiB holds a range, not a
// list of 2.8 million pieces: the heap stays small. The pieces sent are cut one by one: contiguous, 48 KiB each but
// the last, more:true on each, within the window, and the next ones follow the ACK.
func TestTxSparseResumeHoldsARangeNotThePieces(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	uuid := "11111111-2222-4333-8444-555555555555"
	p := transcript(t, env, uuid, []byte("{\"a\":1}\n"))
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuid, "off": int64(8)}); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	c.take()
	f, err := os.OpenFile(p, os.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	const size = int64(128) << 30
	if _, err := f.WriteAt([]byte("\n"), size-1); err != nil {
		t.Fatal(err)
	}
	f.Close()
	var st syscall.Stat_t
	if err := syscall.Stat(p, &st); err != nil || st.Blocks*512 > 16<<20 {
		t.Fatalf("the transcript is not sparse: %d blocks (%v)", st.Blocks, err)
	}
	base := liveHeap()
	tx.pollAll()
	grew := liveHeap() - base
	tx.mu.Lock()
	pend := tx.watches["c"]["w"].pend
	tx.mu.Unlock()
	t.Logf("heap grew %d MiB, pending %v", grew>>20, pend)
	if grew > 32<<20 {
		t.Fatalf("a resume into a sparse 128 GiB transcript grew the heap by %d MiB", grew>>20)
	}
	next := int64(8)
	for round := 0; round < 3; round++ {
		fs := c.take()
		var bytes int64
		for i, fr := range fs {
			fo, _ := crp.Int(fr.Header, "f")
			oo, _ := crp.Int(fr.Header, "o")
			more, _ := fr.Header["more"].(bool)
			bytes += oo - fo
			if fo != next || oo-fo != crp.Piece || !more || int64(len(fr.Blob)) != oo-fo {
				t.Fatalf("round %d frame %d: f %d o %d more %v blob %d, want f %d and a full piece with more", round, i, fo, oo, more,
					len(fr.Blob), next)
			}
			if _, reset := fr.Header["reset"]; reset {
				t.Fatalf("round %d frame %d: reset on a resume inside the file", round, i)
			}
			next = oo
		}
		if len(fs) == 0 || bytes > daemon.MaxUnackedTxBytes {
			t.Fatalf("round %d: %d frames, %d bytes", round, len(fs), bytes)
		}
		if err := tx.Ack(c, crp.Obj{"w": next}); err != nil {
			t.Fatal(err)
		}
		tx.flushWG.Wait() // the ACK's pieces go on the flusher's goroutine (crd 0.2.1, KCH-14)
	}
	for _, fr := range c.take() { // what the last ACK let through
		next, _ = crp.Int(fr.Header, "o")
	}
	tx.mu.Lock()
	pend = tx.watches["c"]["w"].pend
	tx.mu.Unlock()
	if pend == nil || pend.F != next || pend.O != size || pend.Reset {
		t.Fatalf("pending %v after the pieces up to %d", pend, next)
	}
}

// The last piece of a lazily cut delta: shorter, without more, and the reset of an adjusted delta only on the first.
func TestTxLazyPiecesEndAndReset(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	uuid := "21111111-2222-4333-8444-555555555555"
	line := append(bytes.Repeat([]byte("c"), 999), '\n')
	content := bytes.Repeat(line, 300) // 300 000 bytes > TxTail: off 0 starts in the tail window with reset
	transcript(t, env, uuid, content)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	c := newConn("c")
	if _, err := tx.Sub(c, crp.Obj{"st": "tx", "wid": "w", "uuid": uuid, "off": int64(0)}); err != nil {
		t.Fatal(err)
	}
	tx.pollAll()
	var w TxWatch
	d, err := w.Poll(int64(len(content)), func(off, n int64) ([]byte, error) { return content[off : off+n], nil })
	if err != nil || d == nil {
		t.Fatal(err)
	}
	want := Pieces(d)
	fs := c.take()
	if len(fs) != len(want) {
		t.Fatalf("%d frames, want %d", len(fs), len(want))
	}
	for i, fr := range fs {
		g := TxFrame("w", uuid, want[i], false)
		if fmt.Sprint(fr.Header) != fmt.Sprint(g.Header) || !bytes.Equal(fr.Blob, g.Blob) {
			t.Fatalf("frame %d: %v, want %v", i, fr.Header, g.Header)
		}
	}
	if tx.watches["c"]["w"].pend != nil {
		t.Fatal("a delta sent whole still pending")
	}
}

// Dodatek 4 bod 16 (advB F4): a writer that opened events before crd's rotation renamed it writes after the
// rotation: the line is in the old inode only, and the next round still delivers it. After oldLinger the old
// descriptor is closed.
func TestRotationReadsTheOldInodeOn(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	var got []string
	fl.emit = func(_ string, line []byte) { got = append(got, string(line)) }
	w, err := os.OpenFile(p.Events, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	ino := fl.ino
	e.rotate(fl)
	if fl.ino == ino || wcl(t, p.Events) != MarkerKeepLines {
		t.Fatalf("no rotation: %d lines", wcl(t, p.Events))
	}
	if _, err := w.WriteString("late-1\n"); err != nil {
		t.Fatal(err)
	}
	e.round(false)
	if _, err := w.WriteString("late-2\n"); err != nil {
		t.Fatal(err)
	}
	writeLines(t, p.Events, 2000, 2000, os.O_APPEND)
	e.round(false)
	if strings.Join(got, " ") != "late-1 late-2 L2000" {
		t.Fatalf("delivered %v, want late-1 late-2 L2000", got)
	}
	if len(fl.olds) != 1 {
		t.Fatalf("%d old descriptors within the linger", len(fl.olds))
	}
	fl.olds[0].until = time.Now().Add(-time.Millisecond)
	e.round(false)
	if len(fl.olds) != 0 {
		t.Fatalf("%d old descriptors after the linger", len(fl.olds))
	}
}

// Dodatek 4 bod 16 (advB F4, the reviewer's probe): hook-like writers (open O_APPEND, one write, close) while crd
// rotates events again and again: no line is lost, none doubled, none garbled.
func TestRotationUnderAppendersLosesNoLine(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	if err := os.WriteFile(env.Paths.Events, []byte(strings.Repeat("pre\n", 1500)), 0o600); err != nil {
		t.Fatal(err)
	}
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	var mu sync.Mutex
	var got []string
	fl.emit = func(_ string, line []byte) { mu.Lock(); got = append(got, string(line)); mu.Unlock() }
	const n, writers = 30000, 3
	var wg sync.WaitGroup
	for w := 0; w < writers; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := w; i < n; i += writers {
				f, err := os.OpenFile(env.Paths.Events, os.O_WRONLY|os.O_APPEND|os.O_CREATE, 0o600)
				if err != nil {
					continue
				}
				fmt.Fprintf(f, "L%d %s\n", i, strings.Repeat("x", i%300))
				f.Close()
			}
		}(w)
	}
	done := make(chan struct{})
	go func() { wg.Wait(); close(done) }()
	rot := 0
loop:
	for {
		select {
		case <-done:
			break loop
		default:
		}
		e.round(false)
		_ = testenv.SafeRemoveAll(env.Paths.Rotated)
		before := fl.ino
		e.rotate(fl)
		if fl.ino != before {
			rot++
		}
	}
	for i := 0; i < 5; i++ {
		e.round(false)
		time.Sleep(10 * time.Millisecond)
	}
	seen := map[int]int{}
	bad := 0
	for _, l := range got {
		if l == "pre" {
			continue
		}
		fs := strings.Fields(l)
		i, err := strconv.Atoi(strings.TrimPrefix(fs[0], "L"))
		if !strings.HasPrefix(l, "L") || err != nil || l != fmt.Sprintf("L%d %s", i, strings.Repeat("x", i%300)) {
			bad++
			continue
		}
		seen[i]++
	}
	missing, dup := 0, 0
	for i := 0; i < n; i++ {
		switch seen[i] {
		case 0:
			missing++
		case 1:
		default:
			dup++
		}
	}
	t.Logf("rotations %d, lines %d, missing %d, doubled %d, garbled %d", rot, len(got), missing, dup, bad)
	if rot == 0 || missing+dup+bad > 0 {
		t.Fatalf("rotations %d: %d lines missing, %d doubled, %d garbled", rot, missing, dup, bad)
	}
}

// T3 (S-3 over the seam): SetOff(true) called while a rotation is about to rename returns only after the rename
// (it waits for offMu, which the rotation holds through the rename): a SetOff that has returned never sees a rename
// after it. The next rotation, under crd.off, renames nothing.
func TestOffRacingARenameReturnsAfterIt(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	old := offRoundWait
	offRoundWait = time.Millisecond // the rotation holds the round: SetOff waits for offMu only
	t.Cleanup(func() { offRoundWait = old })
	offDone := make(chan struct{})
	var once sync.Once
	e.atRename = func(string) {
		once.Do(func() {
			go func() { e.SetOff(true); close(offDone) }()
			time.Sleep(50 * time.Millisecond) // SetOff is waiting for offMu now
		})
	}
	var early bool
	e.inRename = func(string) {
		select {
		case <-offDone:
			early = true
		case <-time.After(300 * time.Millisecond):
		}
	}
	fl := followerOf(e, "events")
	e.rotate(fl)
	within(t, 5*time.Second, "SetOff during the rename", func() { <-offDone })
	if early {
		t.Fatal("SetOff(true) returned before the rename: a rotation renamed under crd.off")
	}
	if n := wcl(t, p.Events); n != MarkerKeepLines {
		t.Fatalf("the rotation that began before crd.off did not finish: %d lines", n)
	}
	writeLines(t, p.Events, 2000, 3200, os.O_APPEND)
	_ = testenv.SafeRemoveAll(p.Rotated)
	e.rotate(fl)
	if n := wcl(t, p.Events); n != MarkerKeepLines+1201 {
		t.Fatalf("rotated under crd.off: %d lines", n)
	}
	if ms, _ := filepath.Glob(p.Events + ".rot.crd.*"); len(ms) != 0 {
		t.Fatalf("temp left: %v", ms)
	}
}

// A rotation that copies the kept tail while a writer's line is only partly in the file (Linux extends the size page
// by page within one write; the GHA ubuntu-26.04 image of 2026-12-07 hit it in TestRotationUnderAppendersLosesNoLine,
// 3 runs of 3) must not put that partial line into the new file: the writer finishes it in the old inode, and the
// next writer appends to the new file right after the partial bytes — one garbled line, one line missing. The kept
// tail ends at its last complete line; the partial line is read whole from the old inode.
func TestRotationNeverCopiesAPartialLastLine(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	if err := os.WriteFile(env.Paths.Events, []byte(strings.Repeat("pre\n", 1500)), 0o600); err != nil {
		t.Fatal(err)
	}
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	var got []string
	fl.emit = func(_ string, line []byte) { got = append(got, string(line)) }
	e.round(false)
	// a writer that opened the file before the rotation and has written only part of its line
	w, err := os.OpenFile(env.Paths.Events, os.O_WRONLY|os.O_APPEND, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	if _, err := w.WriteString("L1 abc"); err != nil {
		t.Fatal(err)
	}
	_ = testenv.SafeRemoveAll(env.Paths.Rotated)
	before := fl.ino
	e.rotate(fl)
	if fl.ino == before {
		t.Fatal("no rotation")
	}
	kept, err := os.ReadFile(env.Paths.Events)
	if err != nil {
		t.Fatal(err)
	}
	if len(kept) > 0 && kept[len(kept)-1] != '\n' {
		t.Fatalf("the kept tail ends with a partial line: %q", kept[max(len(kept)-20, 0):])
	}
	// the first writer ends its line (in the old inode), a new writer appends to the new file
	if _, err := w.WriteString("def\n"); err != nil {
		t.Fatal(err)
	}
	n, err := os.OpenFile(env.Paths.Events, os.O_WRONLY|os.O_APPEND, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := n.WriteString("L2 x\n"); err != nil {
		t.Fatal(err)
	}
	n.Close()
	for i := 0; i < 5; i++ {
		e.round(false)
		time.Sleep(10 * time.Millisecond)
	}
	var mine []string
	for _, l := range got {
		if l != "pre" {
			mine = append(mine, l)
		}
	}
	slices.Sort(mine)
	if want := []string{"L1 abcdef", "L2 x"}; !slices.Equal(mine, want) {
		t.Fatalf("emitted %q, want %q", mine, want)
	}
}

func TestCompleteEnd(t *testing.T) {
	blk := strings.Repeat("x", countBlock)
	for _, tc := range []struct {
		name  string
		data  string
		limit int64
		want  int64
	}{
		{"empty", "", 10, 0},
		{"no newline", "abc", 10, 0},
		{"partial last line", "ab\ncd", 10, 3},
		{"complete last line", "ab\ncd\n", 10, 6},
		{"newline beyond the limit", "ab\nxy", 2, 0},
		{"newline just before the window", "ab\nxyz", 3, 0},
		{"newline exactly at the window start (size-limit)", "ab\nxyz", 4, 3},
		{"newline at the first byte of the window", "abc\nxy", 3, 4},
		{"newline at index 0 of a block", "\n" + blk[:countBlock-1] + "z", 1 << 30, 1},
		{"newline at index 0 of the last block", blk + "\n" + blk[:countBlock-1], 1 << 30, countBlock + 1},
	} {
		got, err := completeEnd(strings.NewReader(tc.data), int64(len(tc.data)), tc.limit)
		if err != nil || got != tc.want {
			t.Errorf("%s: completeEnd(%d bytes, %d) = %d, %v; want %d", tc.name, len(tc.data), tc.limit, got, err, tc.want)
		}
	}
}

// A source that is a hole without a newline (a sparse file, one giant line) must not hold the round lock for the
// time it takes to read it back to its last newline: the scan is bounded by rotKeepMax. 16 GiB of hole took 14 s
// before the bound (64 GiB: 57.7 s, enough for the watchdog to kill the daemon); now only the last 16 MiB are read
// and nothing is kept (RFA-1).
func TestRotationOfAHoleIsBounded(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	if err := os.Truncate(p.Events, 16<<30); err != nil {
		t.Skipf("no sparse file: %v", err)
	}
	_ = testenv.SafeRemoveAll(p.Rotated)
	ino := fl.ino
	t0 := time.Now()
	e.rotate(fl)
	if d := time.Since(t0); d > 2*time.Second {
		t.Fatalf("the rotation of a 16 GiB hole took %v, want < 2 s", d)
	}
	if fl.ino == ino {
		t.Fatal("no rotation")
	}
	if st, err := os.Stat(p.Events); err != nil || st.Size() != 0 {
		t.Fatalf("kept tail: %v, %v; want empty", st, err)
	}
}

// A source that a foreign process truncates between the bounds of the kept tail and its copy gives a short copy: that
// is no rotation (nothing is renamed, the temp file is removed), never a tail cut at a wrong place (RFA-2).
func TestRotationShortCopyIsNoRotation(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	_ = testenv.SafeRemoveAll(p.Rotated)
	e.beforeCopy = func(string) {
		if err := os.Truncate(p.Events, 100); err != nil {
			t.Error(err)
		}
	}
	ino := fl.ino
	e.rotate(fl)
	if fl.ino != ino {
		t.Fatal("a short copy was renamed over the source")
	}
	if st, err := os.Stat(p.Events); err != nil || st.Size() != 100 {
		t.Fatalf("source: %v, %v; want the truncated 100 bytes", st, err)
	}
	if ms, _ := filepath.Glob(p.Events + ".rot.crd.*"); len(ms) != 0 {
		t.Fatalf("temp left: %v", ms)
	}
}

// Round 2, V-1: the last newline lies between 1 MiB and rotKeepMax from the end (a long unfinished line after it).
// The rotation must still find it, so that the kept tail is the last MarkerKeepLines whole lines; a search bounded
// by less than rotKeepMax would see no newline and keep nothing.
func TestRotationFindsNewlineFurtherBackThan1MiB(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	appendRaw(t, p.Events, strings.Repeat("x", 3<<20)) // an unfinished line of 3 MiB
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	_ = testenv.SafeRemoveAll(p.Rotated)
	ino := fl.ino
	e.rotate(fl)
	if fl.ino == ino {
		t.Fatal("no rotation")
	}
	var want strings.Builder
	for i := 1200 - MarkerKeepLines + 1; i <= 1200; i++ {
		fmt.Fprintf(&want, "L%d\n", i)
	}
	if got, _ := os.ReadFile(p.Events); string(got) != want.String() {
		t.Fatalf("kept %d bytes, want the last %d lines (%d bytes)", len(got), MarkerKeepLines, want.Len())
	}
}

// Round 2, AV-1: a source truncated and grown again past its old size during the copy gives a copy of the planned
// length that does not end at the planned newline: no rotation (a later writer's line would be glued to the cut one).
func TestRotationRegrownSourceIsNoRotation(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	_ = testenv.SafeRemoveAll(p.Rotated)
	e.beforeCopy = func(string) {
		if err := os.Truncate(p.Events, 0); err != nil {
			t.Error(err)
		}
		var b strings.Builder
		for b.Len() < 20000 {
			b.WriteString("N\n")
		}
		b.WriteString("PARTIAL-no-newline")
		appendRaw(t, p.Events, b.String())
	}
	ino := fl.ino
	e.rotate(fl)
	if fl.ino != ino {
		t.Fatal("a copy that does not end at the planned newline was renamed over the source")
	}
	if ms, _ := filepath.Glob(p.Events + ".rot.crd.*"); len(ms) != 0 {
		t.Fatalf("temp left: %v", ms)
	}
}

// Round 2, V-2: a source cut by exactly one byte gives a copy one byte short: no rotation.
func TestRotationOneByteShortCopyIsNoRotation(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	_ = testenv.SafeRemoveAll(p.Rotated)
	e.beforeCopy = func(string) {
		st, err := os.Stat(p.Events)
		if err != nil {
			t.Error(err)
			return
		}
		if err := os.Truncate(p.Events, st.Size()-1); err != nil {
			t.Error(err)
		}
	}
	ino := fl.ino
	e.rotate(fl)
	if fl.ino != ino {
		t.Fatal("a copy one byte short was renamed over the source")
	}
	if ms, _ := filepath.Glob(p.Events + ".rot.crd.*"); len(ms) != 0 {
		t.Fatalf("temp left: %v", ms)
	}
}
