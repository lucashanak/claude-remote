package stream

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Round 4 (dodatek 6, author B): the linger of an old inode counts from reading what it held at the rotation; the old
// inodes of a source are bounded in number and in what is still read of each.

// k4Env is an ev provider whose five sources hold "seed".
func k4Env(t *testing.T) (*evProvider, string) {
	t.Helper()
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	for _, d := range []string{env.Paths.Events, env.Paths.Notify, env.Paths.Legacy, env.Paths.Forget, env.Paths.Jarvis} {
		if err := os.MkdirAll(filepath.Dir(d), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(d, []byte("seed\n"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	s, _ := newEv(env)
	return s.(*evProvider), filepath.Join(env.Paths.CRDir, "crd.log")
}

func xLines(pfx string, n int) []byte {
	var b bytes.Buffer
	for i := 0; i < n; i++ {
		fmt.Fprintf(&b, "%s%d\n", pfx, i)
	}
	return b.Bytes()
}

// missing counts the lines pfx0..pfx<n-1> not delivered exactly once.
func missing(got map[string]int, pfx string, n int) int {
	miss := 0
	for i := 0; i < n; i++ {
		if got[fmt.Sprintf("%s%d", pfx, i)] != 1 {
			miss++
		}
	}
	return miss
}

func fdCount(t *testing.T) int {
	t.Helper()
	ds, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		t.Fatal(err)
	}
	return len(ds)
}

// Dodatek 6 bod 1 (ov3 N1, the probe TestOv3AppendAfterRotationBehindABacklog): the old inode holds 4 MiB of empty
// lines unread at the rotation, its writer appends 10 000 lines right after the rotation was seen (linger 200 ms).
// Reading the backlog takes longer than the linger; every appended line still arrives once (the linger counted from
// the rename: all 10 000 lost).
func TestEvAppendAfterRotationBehindABacklog(t *testing.T) {
	old := oldLinger
	oldLinger = 200 * time.Millisecond
	t.Cleanup(func() { oldLinger = old })
	e, _ := k4Env(t)
	fl := followerOf(e, "events")
	got := map[string]int{}
	fl.emit = func(_ string, l []byte) {
		if len(l) > 0 {
			got[string(l)]++
		}
	}
	e.round(false)
	w, err := os.OpenFile(fl.path, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	if _, err := w.Write(bytes.Repeat([]byte{'\n'}, 4<<20)); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(fl.path, []byte("N\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	e.round(false) // the rotation is seen here
	if _, err := w.Write(xLines("x", 10000)); err != nil {
		t.Fatal(err)
	}
	t0 := time.Now()
	for more := true; more && time.Since(t0) < 60*time.Second; {
		more = e.round(false)
	}
	time.Sleep(2 * oldLinger)
	for i := 0; i < 10 && e.round(false); i++ {
	}
	e.round(false)
	if miss := missing(got, "x", 10000); miss > 0 || got["N"] != 1 {
		t.Fatalf("read in %v: %d of 10000 lines appended within the linger not delivered once, N %d times", time.Since(t0), miss, got["N"])
	}
	if len(fl.olds) != 0 {
		t.Fatalf("%d old descriptors after the linger", len(fl.olds))
	}
}

// Dodatek 6 bod 1: the linger starts once the backlog of the rotation is read, not at the rename. Rounds go on reading
// the 4 MiB backlog for longer than the linger (200 ms) and only then the writer appends: those lines arrive too
// (counted from the rename, the linger ended first and they were lost).
func TestEvLingerStartsWhenTheBacklogIsRead(t *testing.T) {
	old := oldLinger
	oldLinger = 200 * time.Millisecond
	t.Cleanup(func() { oldLinger = old })
	e, _ := k4Env(t)
	fl := followerOf(e, "events")
	got := map[string]int{}
	fl.emit = func(_ string, l []byte) {
		if len(l) > 0 {
			got[string(l)]++
		}
	}
	e.round(false)
	w, err := os.OpenFile(fl.path, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	if _, err := w.Write(bytes.Repeat([]byte{'\n'}, 4<<20)); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	t0 := time.Now()
	e.round(false) // the rotation is seen here
	for time.Since(t0) < 2*oldLinger {
		e.round(false)
		time.Sleep(20 * time.Millisecond)
	}
	if len(fl.olds) != 1 || fl.olds[0].off >= fl.olds[0].need {
		t.Fatalf("%d old descriptors; the backlog is read already (the test needs it unread)", len(fl.olds))
	}
	if _, err := w.Write(xLines("y", 100)); err != nil {
		t.Fatal(err)
	}
	for more := true; more && time.Since(t0) < 60*time.Second; {
		more = e.round(false)
	}
	time.Sleep(2 * oldLinger)
	for i := 0; i < 10 && e.round(false); i++ {
	}
	if miss := missing(got, "y", 100); miss > 0 {
		t.Fatalf("%d of 100 lines appended %v after the rename, with the backlog unread, lost", miss, 2*oldLinger)
	}
}

// Dodatek 6 bod 1 (ov3 N1, the probe TestOv3AppendAfterRotationRealLinger): the production linger (2 s) and the
// ring's own emit; a backlog of 2/4/8/16 MiB of empty lines at the rotation, the writer appends 1000 lines 100 ms
// after it. None is lost (from 4 MiB on, the backlog took longer than 2 s and all 1000 were lost).
func TestEvAppendAfterRotationWithTheRealLinger(t *testing.T) {
	if oldLinger != 2*time.Second {
		t.Fatalf("oldLinger %v", oldLinger)
	}
	for _, mib := range []int{2, 4, 8, 16} {
		t.Run(fmt.Sprintf("%dMiB", mib), func(t *testing.T) {
			e, _ := k4Env(t)
			fl := followerOf(e, "events")
			got := map[string]int{}
			orig := fl.emit
			fl.emit = func(s string, l []byte) {
				orig(s, l)
				if len(l) > 0 {
					got[string(l)]++
				}
			}
			e.round(false)
			w, err := os.OpenFile(fl.path, os.O_WRONLY|os.O_APPEND, 0)
			if err != nil {
				t.Fatal(err)
			}
			defer w.Close()
			if _, err := w.Write(bytes.Repeat([]byte{'\n'}, mib<<20)); err != nil {
				t.Fatal(err)
			}
			if err := os.Rename(fl.path, fl.path+".1"); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(fl.path, []byte("N\n"), 0o600); err != nil {
				t.Fatal(err)
			}
			t0 := time.Now()
			e.round(false) // the rotation is seen here
			wrote := make(chan error, 1)
			go func() {
				time.Sleep(100 * time.Millisecond)
				_, err := w.Write(xLines("x", 1000))
				wrote <- err
			}()
			rounds := 0
			for more := true; more && time.Since(t0) < 120*time.Second; rounds++ {
				more = e.round(false) || time.Since(t0) < 150*time.Millisecond
			}
			if err := <-wrote; err != nil {
				t.Fatal(err)
			}
			drained := time.Since(t0)
			time.Sleep(oldLinger + 100*time.Millisecond)
			for i := 0; i < 10 && e.round(false); i++ {
			}
			e.round(false)
			if miss := missing(got, "x", 1000); miss > 0 {
				t.Fatalf("%d MiB backlog read in %v (%d rounds): %d of 1000 lines lost", mib, drained, rounds, miss)
			}
			t.Logf("%d MiB backlog read in %v (%d rounds), every line once", mib, drained, rounds)
			if len(fl.olds) != 0 {
				t.Fatalf("%d old descriptors after the linger", len(fl.olds))
			}
		})
	}
}

// Dodatek 6 bod 1: what a writer appends to the old inode within its linger is read to its end when the linger ends,
// even more than one batch (it is closed with the batch of the round that ends the linger otherwise); a line appended
// after that is not read.
func TestEvLingerEndReadsWhatWasAppendedWithin(t *testing.T) {
	e, _ := k4Env(t)
	fl := followerOf(e, "events")
	got := map[string]int{}
	fl.emit = func(_ string, l []byte) { got[string(l)]++ }
	e.round(false)
	w, err := os.OpenFile(fl.path, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	e.round(false)
	if len(fl.olds) != 1 || fl.olds[0].until.IsZero() {
		t.Fatalf("%d old descriptors (want one whose linger runs)", len(fl.olds))
	}
	const n = 3 * maxLinesPerCheck
	if _, err := w.Write(xLines("w", n)); err != nil {
		t.Fatal(err)
	}
	fl.olds[0].until = time.Now().Add(-time.Millisecond) // the linger ends with all of them unread
	for i := 0; i < 10 && e.round(false); i++ {
	}
	if miss := missing(got, "w", n); miss > 0 {
		t.Fatalf("%d of %d lines appended within the linger lost", miss, n)
	}
	if len(fl.olds) != 0 {
		t.Fatalf("%d old descriptors after the linger", len(fl.olds))
	}
	if _, err := w.WriteString("after\n"); err != nil {
		t.Fatal(err)
	}
	e.round(false)
	if got["after"] != 0 {
		t.Fatal("a line appended after the linger was read")
	}
}

// Dodatek 6 bod 2 (ov3 N2): a source renamed away 40 times within the linger keeps at most maxOlds old descriptors;
// the oldest is closed and logged (ev-old-dropped why=count).
func TestEvOldInodesAreBoundedInNumber(t *testing.T) {
	e, logPath := k4Env(t)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	fd0 := fdCount(t)
	var inos []uint64
	for i := 0; i < maxOlds+8; i++ {
		inos = append(inos, fl.ino)
		if err := os.Rename(fl.path, fmt.Sprintf("%s.%d", fl.path, i)); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(fl.path, []byte("r\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		e.round(false)
		if len(fl.olds) > maxOlds {
			t.Fatalf("rotation %d: %d old descriptors", i, len(fl.olds))
		}
	}
	if len(fl.olds) != maxOlds {
		t.Fatalf("%d old descriptors, want %d", len(fl.olds), maxOlds)
	}
	for i, o := range fl.olds { // the newest are kept
		if o.ino != inos[8+i] {
			t.Fatalf("old descriptor %d is inode %d, want %d (the %d-th replaced)", i, o.ino, inos[8+i], 8+i)
		}
	}
	if d := fdCount(t) - fd0; d > maxOlds {
		t.Fatalf("%d descriptors more", d)
	}
	b, _ := os.ReadFile(logPath)
	if c := strings.Count(string(b), "ev=ev-old-dropped src=events why=count"); c != 8 {
		t.Fatalf("%d ev-old-dropped why=count lines, want 8: %q", c, b)
	}
}

// Dodatek 6 bod 1: an old inode that ends in a partial line (no newline after it) is caught up as far as it can be
// read: its linger runs and its descriptor is closed then, the partial line never delivered.
func TestEvOldInodeEndingInAPartialLineIsClosed(t *testing.T) {
	old := oldLinger
	oldLinger = 50 * time.Millisecond
	t.Cleanup(func() { oldLinger = old })
	e, _ := k4Env(t)
	fl := followerOf(e, "events")
	var got []string
	fl.emit = func(_ string, l []byte) { got = append(got, string(l)) }
	e.round(false)
	appendRaw(t, fl.path, "whole\npartial")
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(fl.path, []byte("N\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	for t0 := time.Now(); len(fl.olds) > 0 || time.Since(t0) < 10*time.Millisecond; {
		if time.Since(t0) > 5*time.Second {
			t.Fatalf("%d old descriptors 5 s after the rotation (linger %v)", len(fl.olds), oldLinger)
		}
		e.round(false)
		time.Sleep(5 * time.Millisecond)
	}
	if strings.Join(got, " ") != "whole N" {
		t.Fatalf("delivered %v", got)
	}
}

// Dodatek 6 bod 1: a writer that keeps appending to the old inode more than one batch per round never keeps its
// descriptor open: the linger starts in the round that reads to the end of the rotation's content (here a batch ends
// exactly there, with the writer's lines already behind it), and the descriptor is closed once what was there when
// the linger ended is read.
func TestEvOldInodeUnderAContinuousWriterIsClosed(t *testing.T) {
	old := oldLinger
	oldLinger = 50 * time.Millisecond
	t.Cleanup(func() { oldLinger = old })
	e, _ := k4Env(t)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	w, err := os.OpenFile(fl.path, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	if _, err := w.Write(xLines("b", 2*maxLinesPerCheck)); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	e.round(false) // the rotation reads one batch: one batch of the rotation's content is left
	if len(fl.olds) != 1 || !fl.olds[0].until.IsZero() {
		t.Fatalf("%d old descriptors (want one with a batch left)", len(fl.olds))
	}
	flood := xLines("c", 2*maxLinesPerCheck)
	rounds := 0
	for ; len(fl.olds) > 0 && rounds < 5000; rounds++ {
		if _, err := w.Write(flood); err != nil {
			t.Fatal(err)
		}
		e.round(false)
	}
	if len(fl.olds) != 0 {
		t.Fatalf("the old descriptor is still open after %d rounds of a writer appending two batches each", rounds)
	}
	t.Logf("closed after %d rounds", rounds)
}

// Dodatek 6 bod 2 (ov3 N2): a sparse 1 TiB file renamed over a source: its inode, replaced in turn, has 1 TiB of
// NULs "to read". At most maxOldDebt of it is read (the rest is logged, ev-old-dropped why=debt), so the descriptor is
// closed some rounds after its linger (it was read for 131 072 rounds, 8 MiB each).
func TestEvOldInodeDebtIsBounded(t *testing.T) {
	old := oldLinger
	oldLinger = time.Millisecond
	t.Cleanup(func() { oldLinger = old })
	e, logPath := k4Env(t)
	fl := followerOf(e, "events")
	fl.emit = func(string, []byte) {}
	e.round(false)
	sparse := func() {
		tmp := fl.path + ".tmp"
		f, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
		if err != nil {
			t.Fatal(err)
		}
		if err := f.Truncate(1 << 40); err != nil {
			t.Fatal(err)
		}
		f.Close()
		if err := os.Rename(tmp, fl.path); err != nil {
			t.Fatal(err)
		}
	}
	sparse()
	e.round(false) // follows the sparse file
	sparse()       // and replaces it: the old inode holds 1 TiB unread
	e.round(false)
	if len(fl.olds) == 0 {
		t.Fatal("no old descriptor")
	}
	for _, o := range fl.olds { // the sparse file's, and maybe the seed file's
		if o.need-o.off > maxOldDebt {
			t.Fatalf("an old descriptor with %d bytes to read", o.need-o.off)
		}
	}
	rounds := 0
	for t0 := time.Now(); len(fl.olds) > 0 && rounds < 200 && time.Since(t0) < 60*time.Second; rounds++ {
		e.round(false)
		time.Sleep(time.Millisecond)
	}
	if len(fl.olds) != 0 {
		t.Fatalf("%d old descriptors after %d rounds", len(fl.olds), rounds)
	}
	b, _ := os.ReadFile(logPath)
	if !strings.Contains(string(b), "ev=ev-old-dropped src=events why=debt") {
		t.Fatalf("log %q", b)
	}
	t.Logf("the old inode was closed after %d rounds", rounds)
}

// Dodatek 6 bod 2 (ov3 N2, the probe TestOv3SparseRotationsAccumulate): every round each of the five sources is
// replaced by a sparse 1 TiB file, for 6 s. No source keeps more than maxOlds old descriptors, no round takes 2 s,
// and once the renames stop the old descriptors are closed within the linger and a bounded number of rounds (before:
// 450 of them stayed open, the rounds took 1–2 s and grew with each).
func TestEvSparseRotationsStayBounded(t *testing.T) {
	if oldLinger != 2*time.Second {
		t.Fatalf("oldLinger %v", oldLinger)
	}
	e, _ := k4Env(t)
	for _, fl := range e.followers {
		fl.emit = func(string, []byte) {}
	}
	e.round(false)
	fd0 := fdCount(t)
	olds := func() (n, most int) {
		for _, fl := range e.followers {
			n += len(fl.olds)
			most = max(most, len(fl.olds))
		}
		return n, most
	}
	var longest time.Duration
	rounds := 0
	for start := time.Now(); time.Since(start) < 6*time.Second; rounds++ {
		for _, fl := range e.followers {
			tmp := fl.path + ".k4tmp"
			f, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
			if err != nil {
				t.Fatal(err)
			}
			if err := f.Truncate(1 << 40); err != nil {
				t.Fatal(err)
			}
			f.Close()
			if err := os.Rename(tmp, fl.path); err != nil {
				t.Fatal(err)
			}
		}
		t0 := time.Now()
		e.round(false)
		longest = max(longest, time.Since(t0))
		if _, most := olds(); most > maxOlds {
			t.Fatalf("round %d: a source keeps %d old descriptors", rounds, most)
		}
	}
	n, _ := olds()
	t.Logf("attack: %d rounds, the longest %v, %d old descriptors, %d descriptors more", rounds, longest, n, fdCount(t)-fd0)
	if longest > 2*time.Second {
		t.Errorf("a round under the attack took %v", longest)
	}
	// each old inode is read at most maxOldDebt to its rotation's end, lingers, and at most maxOldDebt more: a bound
	// in rounds (8 MiB each) and the linger, whatever the speed of the box
	quiet, quietRounds := time.Now(), 0
	bound := 2*int(maxOldDebt/maxReadPerCheck) + 24
	for ; n > 0 && (quietRounds < bound || time.Since(quiet) < 2*oldLinger+time.Second) && time.Since(quiet) < 2*time.Minute; quietRounds++ {
		t0 := time.Now()
		e.round(false)
		longest = max(longest, time.Since(t0))
		n, _ = olds()
	}
	t.Logf("after the attack: %d old descriptors after %d rounds, %v; the longest round %v", n, quietRounds, time.Since(quiet), longest)
	if n > 0 {
		t.Fatalf("%d old descriptors still open %d rounds and %v after the last rename", n, quietRounds, time.Since(quiet))
	}
	if longest > 2*time.Second {
		t.Errorf("a round took %v", longest)
	}
	// the five current descriptors are the sparse files now (the seeds' were five too)
	if d := fdCount(t) - fd0; d > 0 {
		t.Errorf("%d descriptors more than before the attack", d)
	}
}
