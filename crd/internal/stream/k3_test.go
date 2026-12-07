package stream

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"sync/atomic"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Round 3 (dodatek 5, author B): the old inode read over rounds, an inode back within its linger, the read sizes.

const floodMiB = 8

// floodSources writes "A<src>", floodMiB MiB of empty lines and "Z<src>" to every ev source through a descriptor
// opened before (a writer of Stage A), renames the source away and puts "N<src>" where it was: the old inodes hold
// more than one read bound (maxReadPerCheck) unread when the rotation is seen.
func floodSources(t *testing.T, paths []string, names []string) {
	t.Helper()
	blob := bytes.Repeat([]byte{'\n'}, floodMiB<<20)
	for i, p := range paths {
		f, err := os.OpenFile(p, os.O_WRONLY|os.O_APPEND, 0)
		if err != nil {
			t.Fatal(err)
		}
		_, err = fmt.Fprintf(f, "A%s\n%sZ%s\n", names[i], blob, names[i])
		f.Close()
		if err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(p, p+".1"); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte("N"+names[i]+"\n"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
}

func sourcePaths(e *evProvider) ([]string, []string) {
	var paths, names []string
	for _, fl := range e.followers {
		paths, names = append(paths, fl.path), append(names, fl.src)
	}
	return paths, names
}

// Dodatek 5 bod 9 (ov2 M1, the reviewer's probe TestOv2DrainAllSourcesInOneRound): five sources, each with 8 MiB
// of empty lines unread, renamed away. The final read of the old inodes is spread over rounds: no round takes
// over 2 s (one round read all of them: 40 s, the watchdog's heartbeat is 10 s). The old inodes are read to their
// end even when the linger is over (here 1 ms): every line arrives once.
func TestEvFloodedOldInodesAreReadOverRounds(t *testing.T) {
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
	old := oldLinger
	oldLinger = time.Millisecond
	t.Cleanup(func() { oldLinger = old })
	s, _ := newEv(env)
	e := s.(*evProvider)
	empties := map[string]int{}
	lines := map[string]int{}
	for _, fl := range e.followers {
		fl.emit = func(src string, l []byte) {
			if len(l) == 0 {
				empties[src]++
				return
			}
			lines[string(l)]++
		}
	}
	paths, names := sourcePaths(e)
	floodSources(t, paths, names)
	longest, rounds := time.Duration(0), 0
	start := time.Now()
	for more := true; more && time.Since(start) < 120*time.Second; rounds++ {
		t0 := time.Now()
		more = e.round(false)
		if d := time.Since(t0); d > longest {
			longest = d
		}
	}
	t.Logf("%d rounds in %v, the longest %v", rounds, time.Since(start), longest)
	if longest > 2*time.Second {
		t.Errorf("one round took %v", longest)
	}
	time.Sleep(10 * oldLinger) // the linger runs from the round that read the old inodes to their end (dodatek 6 bod 1)
	e.round(false)
	for _, src := range names {
		if empties[src] != floodMiB<<20 {
			t.Errorf("%s: %d empty lines, want %d", src, empties[src], floodMiB<<20)
		}
		for _, l := range []string{"A" + src, "Z" + src, "N" + src} {
			if lines[l] != 1 {
				t.Errorf("%s: %q delivered %d times", src, l, lines[l])
			}
		}
	}
	if len(lines) != 3*len(names) {
		t.Errorf("lines %v", lines)
	}
	for _, fl := range e.followers {
		if len(fl.olds) != 0 {
			t.Errorf("%s: %d old descriptors left open", fl.src, len(fl.olds))
		}
	}
}

// Dodatek 5 bod 9 (ov2 M1, the probe TestOv2DrainUnderTheRunningLoop): the same flood while the ev loop runs (the
// test holds the round lock while it writes and renames, so no round reads before the renames): the heartbeat stays fresh
// (it was 32.7 s old; the watchdog's limit is 10 s, this test asks for 2 s) and every line is delivered. The lines
// are counted, not put in the ring: 42 million ring items take minutes under -race, and the reads are what is
// measured.
func TestEvFloodedOldInodesKeepTheHeartbeat(t *testing.T) {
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
	e := s.(*evProvider)
	e.rotateEvery = time.Hour
	paths, names := sourcePaths(e)
	var n atomic.Int64
	for _, fl := range e.followers {
		fl.emit = func(string, []byte) { n.Add(1) }
	}
	stop := make(chan struct{})
	done := make(chan struct{})
	h0 := e.Heartbeat()
	go func() { e.Start(stop); close(done) }()
	defer func() { close(stop); <-done }()
	for deadline := time.Now().Add(5 * time.Second); !e.Heartbeat().After(h0) && time.Now().Before(deadline); {
		time.Sleep(10 * time.Millisecond)
	}
	base := n.Load()
	e.lockRound()
	floodSources(t, paths, names)
	e.unlockRound()
	want := base + int64(len(paths))*(floodMiB<<20+3)
	start := time.Now()
	age := time.Duration(0)
	for n.Load() < want && time.Since(start) < 120*time.Second {
		time.Sleep(20 * time.Millisecond)
		if a := time.Since(e.Heartbeat()); a > age {
			age = a
		}
	}
	time.Sleep(100 * time.Millisecond) // nothing more comes
	t.Logf("%d lines after %v, oldest heartbeat %v", n.Load()-base, time.Since(start), age)
	if n.Load() != want {
		t.Fatalf("%d lines, want %d", n.Load()-base, want-base)
	}
	if age > 2*time.Second {
		t.Fatalf("the heartbeat was %v old", age)
	}
}

// Dodatek 5 bod 10 (ov2 L2, the probe TestOv2bInodeFlipBackWithinLinger): the source is renamed away and back
// within the linger, with or without a file there meanwhile: the inode that returns is read on where its old
// descriptor stands, never again from 0, so every line arrives once.
func TestEvInodeBackWithinTheLingerIsReadOnce(t *testing.T) {
	for _, gap := range []string{"missing", "newfile"} {
		t.Run(gap, func(t *testing.T) {
			root := testenv.NewRoot(t)
			env := evEnv(t, root)
			p := env.Paths.Events
			if err := os.WriteFile(p, []byte("seed\n"), 0o600); err != nil {
				t.Fatal(err)
			}
			s, _ := newEv(env)
			e := s.(*evProvider)
			fl := followerOf(e, "events")
			got := map[string]int{}
			fl.emit = func(_ string, l []byte) { got[string(l)]++ }
			e.round(false)
			appendRaw(t, p, "a1\n")
			e.round(false)
			if err := os.Rename(p, p+".away"); err != nil {
				t.Fatal(err)
			}
			if gap == "newfile" {
				if err := os.WriteFile(p, []byte("n1\n"), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			e.round(false)
			if err := os.Rename(p+".away", p); err != nil {
				t.Fatal(err)
			}
			e.round(false)
			for i := 0; i < 5; i++ {
				appendRaw(t, p, fmt.Sprintf("b%d\n", i))
				e.round(false)
			}
			want := map[string]int{"a1": 1, "b0": 1, "b1": 1, "b2": 1, "b3": 1, "b4": 1}
			if gap == "newfile" {
				want["n1"] = 1
			}
			if fmt.Sprint(got) != fmt.Sprint(want) {
				t.Fatalf("delivered %v, want %v", got, want)
			}
			wantOlds := map[string]int{"missing": 0, "newfile": 1}[gap] // the file of the gap; the inode back is current
			if len(fl.olds) != wantOlds {
				t.Fatalf("%d old descriptors, want %d", len(fl.olds), wantOlds)
			}
		})
	}
}

// Dodatek 5 bod 11 (ov2 L5, N2): 8 MiB of empty lines read the way a follower reads them: 2048 batches of 4096,
// each reading 64 KiB, not 1 MiB (TotalAlloc before the round: 2 GiB and more), and every line once.
func TestEvReadOfEmptyLinesAllocatesLittle(t *testing.T) {
	root := testenv.NewRoot(t)
	p := filepath.Join(root.Dir, "ev")
	if err := os.WriteFile(p, bytes.Repeat([]byte{'\n'}, floodMiB<<20), 0o600); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(p)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	var m0, m1 runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&m0)
	off, n, reads, sk := int64(0), 0, 0, false
	for more := true; more; reads++ {
		var lines [][]byte
		lines, off, sk, more = readLines(f, off, sk, evReadChunk)
		n += len(lines)
	}
	runtime.ReadMemStats(&m1)
	alloc := m1.TotalAlloc - m0.TotalAlloc
	t.Logf("%d lines in %d reads, TotalAlloc +%d MiB", n, reads, alloc>>20)
	if n != floodMiB<<20 || off != floodMiB<<20 {
		t.Fatalf("%d lines, offset %d", n, off)
	}
	if alloc > 400<<20 { // 2048 reads of 64 KiB and 2048 slices of 4096 lines: some 320 MiB
		t.Fatalf("reading 8 MiB of empty lines allocated %d MiB", alloc>>20)
	}
}

// Dodatek 5 bod 15 (ov2 test N08b): a read of lines takes at most evReadChunk = 1 MiB (one batch of 4096 lines of
// 2 KiB would be 8 MiB): it hands over the lines of that 1 MiB and allocates about that much.
func TestEvReadTakesAtMostOneMiB(t *testing.T) {
	root := testenv.NewRoot(t)
	p := filepath.Join(root.Dir, "ev")
	line := append(bytes.Repeat([]byte{'x'}, 2047), '\n')
	if err := os.WriteFile(p, bytes.Repeat(line, 4096), 0o600); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(p)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	var m0, m1 runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&m0)
	lines, off, _, more := readLines(f, 0, false, evReadChunk)
	runtime.ReadMemStats(&m1)
	alloc := m1.TotalAlloc - m0.TotalAlloc
	t.Logf("%d lines, offset %d, more %v, TotalAlloc +%d KiB", len(lines), off, more, alloc>>10)
	if len(lines) != 512 || off != 1<<20 || !more {
		t.Fatalf("%d lines up to %d (more %v), want 512 up to 1 MiB", len(lines), off, more)
	}
	if alloc > 3<<20 {
		t.Fatalf("one read allocated %d KiB", alloc>>10)
	}
}

// Dodatek 5 bod 15 (ov2 test N10): the items a trim drops are cleared in the ring's array, so their lines can be
// collected (a dropped item still pointing at its line would keep it as long as the array lives).
func TestRingTrimClearsTheDroppedItems(t *testing.T) {
	r := NewRing("e", 8, 0)
	for i := 1; i <= 5; i++ {
		r.Append("events", []byte(fmt.Sprintf("line %d", i)), nil)
	}
	all := r.items // the array the trims below work in (they never grow it)
	r.Cap = 2
	r.Trim()
	if r.First() != 4 || r.Last() != 5 || &r.items[0] != &all[3] {
		t.Fatalf("first %d last %d", r.First(), r.Last())
	}
	r.TrimBefore(5)
	if r.First() != 5 {
		t.Fatalf("first %d after TrimBefore(5)", r.First())
	}
	for i := 0; i < 4; i++ {
		if all[i].Line != nil || all[i].Src != "" || all[i].Seq != 0 {
			t.Fatalf("item %d, dropped, is still in the array: %+v", i+1, all[i])
		}
	}
	if string(all[4].Line) != "line 5" {
		t.Fatalf("the item kept: %+v", all[4])
	}
}

// Dodatek 5 bod 15 (ov2 test N14a): the old inode of crd's rotation is read for 2 s: a line its writer appends
// 1.5 s after the rename is delivered, one appended after 2 s is not, and the descriptor is closed then.
func TestRotationOldInodeLingersTwoSeconds(t *testing.T) {
	if oldLinger != 2*time.Second {
		t.Fatalf("oldLinger %v", oldLinger)
	}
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
	t0 := time.Now()
	if fl.ino == ino {
		t.Fatal("no rotation")
	}
	// a round reads an old inode before it closes one whose linger ended: an empty round at 1 s ends a shorter one
	time.Sleep(time.Second - time.Since(t0))
	e.round(false)
	time.Sleep(1500*time.Millisecond - time.Since(t0))
	if _, err := w.WriteString("at-1.5s\n"); err != nil {
		t.Fatal(err)
	}
	e.round(false)
	if time.Since(t0) >= 1900*time.Millisecond {
		t.Skip("the round after 1.5 s ran at the linger's end (slow box)")
	}
	if fmt.Sprint(got) != "[at-1.5s]" || len(fl.olds) != 1 {
		t.Fatalf("delivered %v, %d old descriptors at 1.5 s; want [at-1.5s] and one", got, len(fl.olds))
	}
	time.Sleep(2100*time.Millisecond - time.Since(t0))
	e.round(false)
	if _, err := w.WriteString("at-2.1s\n"); err != nil {
		t.Fatal(err)
	}
	e.round(false)
	if fmt.Sprint(got) != "[at-1.5s]" || len(fl.olds) != 0 {
		t.Fatalf("delivered %v, %d old descriptors after 2 s; want [at-1.5s] and none", got, len(fl.olds))
	}
}

// Dodatek 5 bod 15 (ov2 test N18b): an old inode with more than one batch left makes the round report more (the
// loop goes on at once, not at the next tick).
func TestReadOldsReportsMore(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths.Events
	if err := os.WriteFile(p, []byte("seed\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	n := 0
	fl.emit = func(string, []byte) { n++ }
	writeLines(t, p, 1, 3*maxLinesPerCheck, os.O_APPEND)
	if err := os.Rename(p, p+".1"); err != nil {
		t.Fatal(err)
	}
	if !e.round(false) || n != maxLinesPerCheck || len(fl.olds) != 1 {
		t.Fatalf("the round that saw the rotation: %d lines, %d old descriptors", n, len(fl.olds))
	}
	if !fl.readOlds() || n != 2*maxLinesPerCheck {
		t.Fatalf("readOlds with a batch left reported no more (%d lines)", n)
	}
	if fl.readOlds() || n != 3*maxLinesPerCheck {
		t.Fatalf("readOlds at the end reported more (%d lines)", n)
	}
}

// Dodatek 5 bod 9: a Stage A rotation (tail -n 200 into a temp file, mv over the source) while more than one batch
// of the old inode is unread: the window the kept tail is skipped against is the end of the old inode, not of the
// batch read so far, so the kept lines arrive once, from the old inode, and the line after them once.
func TestEvFloodedStageARotationSkipsTheKeptTail(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths.Events
	if err := os.WriteFile(p, []byte("seed\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	got := map[string]int{}
	fl.emit = func(_ string, l []byte) { got[string(l)]++ }
	const n = 3 * maxLinesPerCheck
	writeLines(t, p, 1, n, os.O_APPEND)
	data, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	ls := bytes.SplitAfter(data, []byte{'\n'})
	ls = ls[:len(ls)-1] // the empty piece after the last newline
	tmp := p + ".tmp"
	if err := os.WriteFile(tmp, append(bytes.Join(ls[len(ls)-MarkerKeepLines:], nil), "after\n"...), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(tmp, p); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 100 && e.round(false); i++ {
	}
	bad := 0
	for i := 1; i <= n; i++ {
		if c := got["L"+strconv.Itoa(i)]; c != 1 {
			if bad++; bad <= 5 {
				t.Errorf("L%d delivered %d times", i, c)
			}
		}
	}
	if got["after"] != 1 || len(got) != n+1 {
		t.Fatalf("%d lines wrong; after %d times, %d distinct lines", bad, got["after"], len(got))
	}
}

// Dodatek 5 bod 9 (ov2 M1, rotate.go): crd's own rotation of a source with more than one batch unread reads one
// batch before the copy (check) and one of the old inode after the rename, under the round lock; the rest comes in
// the next rounds, each line once (the kept tail is skipped by its offset in the new file).
func TestCrdRotationReadsTheOldInodeOverRounds(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths.Events
	writeLines(t, p, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	fl := followerOf(e, "events")
	got := map[string]int{}
	fl.emit = func(_ string, l []byte) { got[string(l)]++ }
	const last = 1200 + 4*maxLinesPerCheck
	writeLines(t, p, 1201, last, os.O_APPEND)
	ino := fl.ino
	e.rotate(fl)
	if fl.ino == ino || wcl(t, p) != MarkerKeepLines {
		t.Fatalf("no rotation: %d lines", wcl(t, p))
	}
	if len(got) > 2*maxLinesPerCheck || len(fl.olds) != 1 {
		t.Fatalf("the rotation read %d lines under the round lock (%d old descriptors)", len(got), len(fl.olds))
	}
	appendRaw(t, p, "after\n")
	for i := 0; i < 100 && e.round(false); i++ {
	}
	e.round(false) // a crd rotation reports no more: the loop's next round
	for i := 0; i < 100 && e.round(false); i++ {
	}
	bad := 0
	for i := 1201; i <= last; i++ {
		if c := got["L"+strconv.Itoa(i)]; c != 1 {
			if bad++; bad <= 5 {
				t.Errorf("L%d delivered %d times", i, c)
			}
		}
	}
	if got["after"] != 1 || len(got) != last-1200+1 {
		t.Fatalf("%d lines wrong; after %d times, %d distinct lines", bad, got["after"], len(got))
	}
}
