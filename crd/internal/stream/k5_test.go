package stream

import (
	"bytes"
	"fmt"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Round 5 (dodatek 7, author B): the probes of ov4 V6, V3 and V5 as tests.

// Dodatek 7 bod 1 (ov4 V6, mutant V09): an old inode with a 2 MiB backlog; once the round that read it to its end
// started the linger, its writer appends a line half a linger later. The linger counts from that catch-up, so the line
// arrives, once (with a linger that ended at the catch-up: never).
func TestEvAppendAfterCatchUpWithinTheLinger(t *testing.T) {
	old := oldLinger
	oldLinger = time.Second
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
	if _, err := w.Write(bytes.Repeat([]byte{'\n'}, 2<<20)); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(fl.path, []byte("N\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	var caught, wrote time.Time
	t0 := time.Now()
	for wrote.IsZero() || len(fl.olds) > 0 {
		if time.Since(t0) > 30*time.Second {
			t.Fatalf("%d old descriptors 30 s after the rotation (linger %v)", len(fl.olds), oldLinger)
		}
		e.round(false)
		if caught.IsZero() && (len(fl.olds) == 0 || !fl.olds[0].until.IsZero()) {
			caught = time.Now()
		}
		if !caught.IsZero() && wrote.IsZero() && time.Since(caught) > oldLinger/2 {
			if _, err := w.Write([]byte("late\n")); err != nil {
				t.Fatal(err)
			}
			wrote = time.Now()
		}
		time.Sleep(time.Millisecond)
	}
	t.Logf("caught up %v after the rotation, late written %v after that", caught.Sub(t0), wrote.Sub(caught))
	if got["late"] != 1 || got["N"] != 1 {
		t.Fatalf("a line appended %v after the catch-up (linger %v) delivered %d times, N %d times", wrote.Sub(caught), oldLinger, got["late"], got["N"])
	}
}

// k5Drops renames a source away maxOlds+8 times in a row, each old inode with per bytes of empty lines (more than the
// rounds of the run read of it), and runs rounds until every old descriptor is closed. It returns the empty lines
// delivered, the sum of unread in ev-old-dropped lines and the log.
func k5Drops(t *testing.T, per int) (int64, int64, string) {
	t.Helper()
	e, logPath := k4Env(t)
	fl := followerOf(e, "events")
	var empties int64
	fl.emit = func(_ string, l []byte) {
		if len(l) == 0 {
			empties++
		}
	}
	e.round(false)
	for i := 0; i < maxOlds+8; i++ {
		appendRaw(t, fl.path, string(bytes.Repeat([]byte{'\n'}, per)))
		if err := os.Rename(fl.path, fmt.Sprintf("%s.%d", fl.path, i)); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(fl.path, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		e.round(false)
	}
	for t0 := time.Now(); len(fl.olds) > 0; {
		if time.Since(t0) > 2*time.Minute {
			t.Fatalf("%d old descriptors 2 min after the rotations", len(fl.olds))
		}
		e.round(false)
	}
	b, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatal(err)
	}
	var unread int64
	for _, ln := range strings.Split(string(b), "\n") {
		if !strings.Contains(ln, "ev=ev-old-dropped") {
			continue
		}
		i := strings.Index(ln, "unread=")
		if i < 0 {
			t.Fatalf("no unread in %q", ln)
		}
		v, err := strconv.ParseInt(strings.Fields(ln[i+len("unread="):])[0], 10, 64)
		if err != nil {
			t.Fatal(err)
		}
		unread += v
	}
	return empties, unread, string(b)
}

// Dodatek 7 bod 2 (ov4 V3, mutants V12 and V03): 40 rotations within the linger, each old inode with 256 KiB of empty
// lines (64 batches; a round reads one of each): the 8 oldest are closed with lines unread. What was delivered and
// what ev-old-dropped logs unread add up to what was written: the descriptor closed is the one dropped from the list,
// and its unread is logged.
func TestEvEvictedOldInodesLogWhatIsLeftUnread(t *testing.T) {
	const per = 256 << 10
	empties, unread, lg := k5Drops(t, per)
	total := int64((maxOlds + 8) * per)
	t.Logf("written %d, delivered %d, logged unread %d", total, empties, unread)
	if c := strings.Count(lg, "ev=ev-old-dropped src=events why=count"); c != 8 {
		t.Fatalf("%d ev-old-dropped why=count lines, want 8", c)
	}
	if unread == 0 || empties+unread != total {
		t.Fatalf("written %d, delivered %d + logged unread %d = %d", total, empties, unread, empties+unread)
	}
}

// Dodatek 7 bod 3 (ov4 V5): a backlog of 1.5 MiB with a debt bound of 1 MiB. At the rotation 0.5 MiB of it lies beyond
// the bound, but the seal bounds again from the offset then and reads it, with the 1 000 lines appended within the
// linger: nothing is lost, so nothing is logged (it was logged at the rotation: why=debt unread=520192).
func TestEvDebtReadAfterTheSealIsNotLogged(t *testing.T) {
	old, od := oldLinger, maxOldDebt
	oldLinger, maxOldDebt = 300*time.Millisecond, 1<<20
	t.Cleanup(func() { oldLinger, maxOldDebt = old, od })
	e, logPath := k4Env(t)
	fl := followerOf(e, "events")
	got := map[string]int{}
	empties := 0
	fl.emit = func(_ string, l []byte) {
		if len(l) == 0 {
			empties++
		} else {
			got[string(l)]++
		}
	}
	e.round(false)
	w, err := os.OpenFile(fl.path, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	const back = 3 << 19
	if _, err := w.Write(bytes.Repeat([]byte{'\n'}, back)); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(fl.path, []byte("N\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	e.round(false)
	if _, err := w.Write(xLines("x", 1000)); err != nil {
		t.Fatal(err)
	}
	for t0 := time.Now(); len(fl.olds) > 0; {
		if time.Since(t0) > time.Minute {
			t.Fatalf("%d old descriptors a minute after the rotation", len(fl.olds))
		}
		e.round(false)
		time.Sleep(time.Millisecond)
	}
	b, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatal(err)
	}
	if empties != back || missing(got, "x", 1000) != 0 || got["N"] != 1 {
		t.Fatalf("delivered %d of %d empty lines, %d of 1000 x lines missing, N %d times", empties, back, missing(got, "x", 1000), got["N"])
	}
	if strings.Contains(string(b), "ev-old-dropped") {
		t.Fatalf("ev-old-dropped logged although every line was delivered: %q", b)
	}
}

// Dodatek 7 bod 3: as TestEvEvictedOldInodesLogWhatIsLeftUnread with a debt bound of 64 KiB, so at the rotation each
// old inode holds lines beyond the bound. The 8 closed over the count log what of them is unread (why=debt, next to
// why=count); the others are read on through the linger and the seal bounds again from there, so what they log, if
// anything, is what their closing leaves. Delivered and logged unread add up to what was written: nothing is logged
// twice, nothing read is logged, nothing dropped goes unlogged (logged at the rotation, the debt was counted for all
// 40, and again at the seal).
func TestEvOldInodeDropsAddUpToWhatIsLost(t *testing.T) {
	od := maxOldDebt
	maxOldDebt = 64 << 10
	t.Cleanup(func() { maxOldDebt = od })
	const per = 256 << 10
	empties, unread, lg := k5Drops(t, per)
	total := int64((maxOlds + 8) * per)
	t.Logf("written %d, delivered %d, logged unread %d", total, empties, unread)
	if c := strings.Count(lg, "ev=ev-old-dropped src=events why=count"); c != 8 {
		t.Fatalf("%d ev-old-dropped why=count lines, want 8", c)
	}
	if c := strings.Count(lg, "ev=ev-old-dropped src=events why=debt"); c < 8 || c > maxOlds+8 {
		t.Fatalf("%d ev-old-dropped why=debt lines, want at least the 8 closed over the count, at most one per old inode", c)
	}
	if empties+unread != total {
		t.Fatalf("written %d, delivered %d + logged unread %d = %d", total, empties, unread, empties+unread)
	}
}

// Dodatek 7 bod 3 (ov4 V4): a writer appends 400 000 lines (3.3 MiB) to the old inode within the linger, the linger
// ends before a round reads them, the debt bound is 1 MiB. What the seal leaves unread is logged once, when the
// descriptor is closed, and exactly: delivered bytes and logged unread add up to what was appended (logged at the seal,
// the unread counted the bytes the last batch read beyond the bound as well).
func TestEvDebtAtTheSealIsLoggedOnceExactly(t *testing.T) {
	old, od := oldLinger, maxOldDebt
	oldLinger, maxOldDebt = 300*time.Millisecond, 1<<20
	t.Cleanup(func() { oldLinger, maxOldDebt = old, od })
	e, logPath := k4Env(t)
	fl := followerOf(e, "events")
	var read int64
	fl.emit = func(_ string, l []byte) {
		if len(l) > 0 && l[0] == 'y' {
			read += int64(len(l)) + 1
		}
	}
	e.round(false)
	w, err := os.OpenFile(fl.path, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	if err := os.Rename(fl.path, fl.path+".1"); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(fl.path, []byte("N\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	e.round(false) // the old inode is read to its end: its linger starts
	big := xLines("y", 400000)
	if _, err := w.Write(big); err != nil {
		t.Fatal(err)
	}
	time.Sleep(oldLinger + 50*time.Millisecond) // the linger ends before a round reads what was appended
	for t0 := time.Now(); len(fl.olds) > 0; {
		if time.Since(t0) > time.Minute {
			t.Fatalf("%d old descriptors a minute after the rotation", len(fl.olds))
		}
		e.round(false)
	}
	b, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatal(err)
	}
	var lg []string
	for _, ln := range strings.Split(string(b), "\n") {
		if strings.Contains(ln, "ev=ev-old-dropped") {
			lg = append(lg, ln)
		}
	}
	if len(lg) != 1 || !strings.Contains(lg[0], "why=debt") {
		t.Fatalf("ev-old-dropped lines %q, want one why=debt", lg)
	}
	unread, err := strconv.ParseInt(strings.Fields(lg[0][strings.Index(lg[0], "unread=")+len("unread="):])[0], 10, 64)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("appended %d, delivered %d, logged unread %d", len(big), read, unread)
	if read < maxOldDebt || read+unread != int64(len(big)) {
		t.Fatalf("appended %d, delivered %d + logged unread %d = %d", len(big), read, unread, read+unread)
	}
}
