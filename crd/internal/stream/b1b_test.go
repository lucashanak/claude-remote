package stream

// B1b stream fixes (zadání celek S, dodatek 1 A4, A13, A14): each test names the review finding it closes.

import (
	"bytes"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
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

const txUUID = "0f8e2c1a-1111-4222-8333-944455556666"

func txSub(wid, uuid string, off int64) crp.Obj {
	return crp.Obj{"st": "tx", "wid": wid, "uuid": uuid, "off": off}
}

// ---- N-3: the watch limit refuses that SUB only ----

func isWatchLimit(t *testing.T, err error, wid string) {
	t.Helper()
	var sr *daemon.SubRefused
	if !errors.As(err, &sr) || sr.Code != crp.EBusy || sr.Msg != "watch limit" || sr.Extra["wid"] != wid {
		t.Fatalf("over the limit: %#v, want SubRefused{E_BUSY, watch limit, wid %s}", err, wid)
	}
}

// N-3 (dodatek A4): a new wid over the per-connection or the host limit is refused with SubRefused{E_BUSY, wid} (the
// server's ERR re:"SUB", the connection lives); the watches already there keep streaming.
func TestTxWatchLimitRefusesThatSubOnly(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	transcript(t, env, txUUID, []byte("{\"a\":1}\n"))
	c := newConn("c")
	for i := 0; i < MaxTxWatchesPerConn; i++ {
		if _, err := tx.Sub(c, txSub("w"+strconv.Itoa(i), txUUID, 0)); err != nil {
			t.Fatal(err)
		}
	}
	_, err := tx.Sub(c, txSub("one-more", txUUID, 0))
	isWatchLimit(t, err, "one-more")
	tx.pollAll()
	if n := len(c.take()); n != MaxTxWatchesPerConn {
		t.Fatalf("%d TX after the refusal, want one per watch", n)
	}
	for k := 1; k < MaxTxWatchesHost/MaxTxWatchesPerConn; k++ {
		ck := newConn("c" + strconv.Itoa(k))
		for i := 0; i < MaxTxWatchesPerConn; i++ {
			if _, err := tx.Sub(ck, txSub("w"+strconv.Itoa(i), txUUID, 0)); err != nil {
				t.Fatal(err)
			}
		}
	}
	_, err = tx.Sub(newConn("late"), txSub("late-wid", txUUID, 0))
	isWatchLimit(t, err, "late-wid")
}

// ---- N-9: a sess table over the header limit ----

// wideTable is n rows whose names and commands are 256 bytes: about 600 bytes each in a SNAP header.
func wideTable(n int, pid int64) func() (map[string]Row, identity, bool) {
	return func() (map[string]Row, identity, bool) {
		m := map[string]Row{}
		for i := 0; i < n; i++ {
			name := fmt.Sprintf("claude-server-%03d-", i)
			name += strings.Repeat("n", MaxRowField-len(name))
			m[name] = Row{Name: name, Created: 1, PanePid: int64(1000 + i), Cmd: strings.Repeat("c", MaxRowField)}
		}
		return m, identity{inode: "1", pid: pid, start: "5"}, true
	}
}

func isSessRefusal(t *testing.T, what string, fs []crp.Frame) {
	t.Helper()
	if len(fs) != 1 || fs[0].Type != crp.ERR || fs[0].Header["code"] != crp.EOutput || fs[0].Header["re"] != "SUB" ||
		fs[0].Header["st"] != "sess" {
		t.Fatalf("%s: %d frames %v, want one ERR{E_OUTPUT, re SUB, st sess}", what, len(fs), fs)
	}
}

func subscribed(sp *sessProvider, c *fakeConn) bool {
	sp.seq.mu.Lock()
	defer sp.seq.mu.Unlock()
	_, ok := sp.seq.subs[c.ID()]
	return ok
}

// N-9 (dodatek A4): a table whose SNAP header would pass the smallest maxFrame refuses the SUB with E_OUTPUT, both
// for a subscriber that waited for the first table and for one that comes later; nothing of either stays registered
// and no frame over the limit is ever sent.
func TestSessTableOverTheHeaderLimitRefusesTheSub(t *testing.T) {
	sp, c, reads := sessWith(t)
	*reads = append(*reads, wideTable(120, 100))
	if _, err := sp.Sub(c, crp.Obj{"st": "sess"}); err != nil {
		t.Fatal(err)
	}
	sp.poll()
	isSessRefusal(t, "waiting subscriber", c.take())
	if subscribed(sp, c) {
		t.Fatal("the refused subscriber stayed registered")
	}
	c2 := newConn("c2")
	_, err := sp.Sub(c2, crp.Obj{"st": "sess"})
	var sr *daemon.SubRefused
	if !errors.As(err, &sr) || sr.Code != crp.EOutput || len(c2.take()) != 0 || subscribed(sp, c2) {
		t.Fatalf("SUB with a known table over the limit: %#v", err)
	}
	// a table just under the limit is served
	sp2, c3, reads2 := sessWith(t)
	*reads2 = append(*reads2, wideTable(90, 100))
	sp2.Sub(c3, crp.Obj{"st": "sess"})
	sp2.poll()
	fs := c3.take()
	if len(fs) != 1 || fs[0].Type != crp.SNAP {
		t.Fatalf("a table of 90 rows: %v", fs)
	}
	if b, _ := crp.Canon(fs[0].Header); len(b) > SessSnapMax || len(b) < SessSnapMax/2 {
		t.Fatalf("SNAP header %d bytes (limit %d)", len(b), SessSnapMax)
	}
}

// N-9: the ops of one poll go out as several EV items whose headers are at most SessEvMax, with consecutive seqs; a
// SNAP the table no longer fits mid-connection (tmux-restart) is the same ERR, an implicit UNSUB.
func TestSessDiffsAreSplitAndARestartOverTheLimitRefuses(t *testing.T) {
	sp, c, reads := sessWith(t)
	*reads = append(*reads, wideTable(1, 100), wideTable(90, 100), wideTable(120, 101), wideTable(121, 101))
	sp.Sub(c, crp.Obj{"st": "sess"})
	sp.poll()
	if fs := c.take(); len(fs) != 1 || fs[0].Type != crp.SNAP {
		t.Fatalf("first table: %v", fs)
	}
	sp.poll() // 89 rows added: about 53 KiB of ops
	fs := c.take()
	if len(fs) < 4 {
		t.Fatalf("%d EV for 89 adds, want them split", len(fs))
	}
	adds := 0
	for i, f := range fs {
		b, _ := crp.Canon(f.Header)
		seq, _ := crp.Int(f.Header, "seq")
		if f.Type != crp.EV || len(b) > SessEvMax || seq != int64(i+1) {
			t.Fatalf("EV %d: type %v, header %d bytes, seq %d", i, f.Type, len(b), seq)
		}
		ops, _ := f.Header["ops"].([]any)
		adds += len(ops)
	}
	if adds != 89 {
		t.Fatalf("%d ops in the split EVs, want 89", adds)
	}
	sp.poll() // a new server with a table over the limit
	isSessRefusal(t, "tmux-restart over the limit", c.take())
	if subscribed(sp, c) {
		t.Fatal("still subscribed after the refusal")
	}
	sp.poll()
	if fs := c.take(); len(fs) != 0 {
		t.Fatalf("frames after the implicit UNSUB: %v", fs)
	}
}

// N-9: a paused subscriber whose overflow SNAP cannot be rendered gets the stream's refusal and loses the
// subscription; it never gets a SNAP the writer would refuse.
func TestOverflowSnapThatCannotRenderRefuses(t *testing.T) {
	r := NewRing("e", 1000, 25)
	st := newSeqStream("ev", r)
	tooBig := false
	st.itemFrame = func(it Item) crp.Frame { return EvFrame(r.Ep, it) }
	st.snapFrames = func(reason string, back []Item) []crp.Frame {
		if tooBig {
			return nil
		}
		return EvSnap(r, reason, back)
	}
	var refused []string
	st.refused = func(c daemon.Conn) { refused = append(refused, c.ID()) }
	c := newConn("c1")
	st.subscribe(c, nil)
	c.take()
	for i := 1; i <= 3000; i++ {
		st.appendItem("events", []byte(fmt.Sprintf("l-%d", i)), nil)
	}
	c.take()
	tooBig = true
	if err := st.ack(c, crp.Obj{"ep": "e", "seq": int64(daemon.MaxUnackedItems)}); err != nil {
		t.Fatal(err)
	}
	if fs := c.take(); len(fs) != 0 || len(refused) != 1 || refused[0] != "c1" {
		t.Fatalf("overflow without a SNAP: frames %v, refused %v", fs, refused)
	}
	st.mu.Lock()
	_, still := st.subs["c1"]
	st.mu.Unlock()
	if still {
		t.Fatal("still subscribed")
	}
}

// ---- R-2: the pane command from /proc ----

// R-2 (dodatek A13): parseWindowName is tmux's names.c parse_window_name (the cases measured against
// pane_current_command on 3.5a and 3.3a, S-rozhodnutí); paneCmd of no process is "".
func TestPaneCommandIsTmuxsWindowName(t *testing.T) {
	for in, want := range map[string]string{
		"sleep":                       "sleep",
		"/usr/bin/sleep":              "sleep",
		"-bash":                       "bash",
		"-long-process-name-over-15":  "long-process-name-over-15",
		"/x/y/some name":              "some",
		"exec vim":                    "vim",
		`"quoted" rest`:               "quoted",
		"evil\nNONCE:1:1:%9:4242:0:x": "evil\nNONCE:1:1:%9:4242:0:x",
		"name\x01\x02":                "name",
		"":                            "",
		"  - -x":                      "x",
	} {
		if got := parseWindowName(in); got != want {
			t.Errorf("parseWindowName(%q) = %q, want %q", in, got, want)
		}
	}
	for _, pid := range []int64{0, -1, 1 << 40} {
		if got := paneCmd(pid); got != "" {
			t.Errorf("paneCmd(%d) = %q", pid, got)
		}
	}
	if got := paneCmd(int64(os.Getpid())); len(got) > MaxRowField {
		t.Fatalf("paneCmd of the test process: %d bytes", len(got))
	}
}

// ---- R-4: the open is below the root even when a link appears after the check ----

// victimDir is a directory outside the test root (a second root) holding events and notify of 1500 VICTIM lines.
func victimDir(t *testing.T) (string, []byte) {
	t.Helper()
	r2 := testenv.NewRoot(t)
	vdir := filepath.Join(r2.Dir, "vc")
	if err := os.Mkdir(vdir, 0o700); err != nil {
		t.Fatal(err)
	}
	var vb bytes.Buffer
	for i := 0; i < 1500; i++ {
		fmt.Fprintf(&vb, "VICTIM-%d\n", i)
	}
	for _, n := range []string{"events", "notify", txUUID + ".jsonl"} {
		if err := os.WriteFile(filepath.Join(vdir, n), vb.Bytes(), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return vdir, vb.Bytes()
}

// swapToLink moves dir away and puts a link to target in its place (the switch an attacker races against a check).
func swapToLink(t *testing.T, dir, target string) {
	t.Helper()
	if err := os.Rename(dir, dir+".orig"); err != nil {
		t.Fatal(err)
	}
	testenv.SafeSymlink(t, target, dir)
}

// R-4 (zadání S2): the directory of the ev sources becomes a link out of the root between the root check and the
// open (the follower's seam): no line from outside is emitted.
func TestEvOpenAfterTheCheckStaysBelowTheRoot(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 10, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	c := newConn("c")
	e.Sub(c, crp.Obj{"st": "ev"})
	c.take()
	vdir, _ := victimDir(t)
	if err := os.Rename(p.Events, p.Events+".moved"); err != nil { // the next check opens the path again
		t.Fatal(err)
	}
	swapped := false
	for _, fl := range e.followers {
		if fl.src == "events" {
			fl.beforeOpen = func() {
				if !swapped {
					swapped = true
					swapToLink(t, p.Cache, vdir)
				}
			}
		}
	}
	for i := 0; i < 3; i++ {
		e.round(false)
	}
	if !swapped {
		t.Fatal("the seam never ran")
	}
	if got := blobsOf(c.take()); strings.Contains(got, "VICTIM") {
		t.Fatalf("lines from outside the root: %.200s", got)
	}
}

// R-4: the projects directory becomes a link out of the root right before a transcript's open: no TX from outside.
func TestTxOpenAfterTheCheckStaysBelowTheRoot(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	transcript(t, env, txUUID, []byte("{\"own\":1}\n"))
	vdir, _ := victimDir(t)
	c := newConn("c")
	if _, err := tx.Sub(c, txSub("w", txUUID, 0)); err != nil {
		t.Fatal(err)
	}
	swapped := false
	tx.beforeOpen = func(string) {
		if !swapped {
			swapped = true
			swapToLink(t, filepath.Join(env.Paths.Projects, "-x"), vdir)
		}
	}
	for i := 0; i < 3; i++ {
		tx.pollAll()
	}
	for _, f := range c.take() {
		if bytes.Contains(f.Blob, []byte("VICTIM")) {
			t.Fatalf("TX from outside the root: %.100s", f.Blob)
		}
	}
	if !swapped {
		t.Fatal("the seam never ran")
	}
}

// R-4: the directory of events becomes a link out of the root after the last check and right before the rename,
// and the directory it leads to holds a file with the temp file's name: the rename stays in the root, nothing outside
// changes.
func TestRotationRenameStaysBelowTheRoot(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	vdir, vb := victimDir(t)
	decoy := filepath.Join(vdir, "events.rot.crd."+strconv.Itoa(os.Getpid()))
	if err := os.WriteFile(decoy, []byte("DECOY\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	e.atRename = func(string) { swapToLink(t, p.Cache, vdir) }
	for _, fl := range e.followers {
		if fl.src == "events" {
			e.rotate(fl)
		}
	}
	if b, _ := os.ReadFile(filepath.Join(vdir, "events")); !bytes.Equal(b, vb) {
		t.Fatalf("events outside the root changed: %.60q", b)
	}
	if b, _ := os.ReadFile(decoy); string(b) != "DECOY\n" {
		t.Fatalf("the file outside the root was renamed or rewritten: %q", b)
	}
	if es, _ := os.ReadDir(vdir); len(es) != 4 {
		t.Fatalf("files outside the root: %v", es)
	}
}

// ---- S-1: the rotation streams the kept tail ----

func allocDuring(f func()) uint64 {
	var a, b runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&a)
	f()
	runtime.ReadMemStats(&b)
	return b.TotalAlloc - a.TotalAlloc
}

func blocksOf(t *testing.T, p string) int64 {
	t.Helper()
	var st syscall.Stat_t
	if err := syscall.Stat(p, &st); err != nil {
		t.Fatal(err)
	}
	return st.Blocks * 512
}

// S-1 (zadání S3): a kept tail of 200 lines over EvLineMax (12 MiB) is copied without holding it, and a last line
// that is a 320 MiB hole is never read whole: the rotation allocates a few MiB either way, and the sparse file stays
// sparse (checked, so the case really is a hole and not 320 MiB on the disk).
func TestRotationMemoryIsBoundedByABlock(t *testing.T) {
	big := append(bytes.Repeat([]byte("Q"), EvLineMax+1), '\n')
	for _, c := range []struct {
		name string
		hole int64
		keep int
	}{{"oversize tail", 0, MarkerKeepLines}, {"sparse giant last line", 320 << 20, 0}} {
		root := testenv.NewRoot(t)
		env := evEnv(t, root)
		p := env.Paths
		writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
		f, err := os.OpenFile(p.Events, os.O_WRONLY|os.O_APPEND, 0o600)
		if err != nil {
			t.Fatal(err)
		}
		for i := 0; i < MarkerKeepLines-1; i++ {
			f.Write(big)
		}
		st, _ := f.Stat()
		if c.hole > 0 {
			f.Truncate(st.Size() + c.hole)
		}
		f.WriteString("end\n")
		f.Close()
		if c.hole > 0 {
			if b := blocksOf(t, p.Events); b > 64<<20 {
				t.Fatalf("%s: the file takes %d bytes on the disk, not sparse", c.name, b)
			}
		}
		s, _ := newEv(env)
		e := s.(*evProvider)
		alloc := allocDuring(func() {
			for _, fl := range e.followers {
				if fl.src == "events" {
					e.rotate(fl)
				}
			}
		})
		if alloc > 8<<20 {
			t.Fatalf("%s: the rotation allocated %d MiB", c.name, alloc>>20)
		}
		b, err := os.ReadFile(p.Events)
		if err != nil || bytes.Count(b, []byte{'\n'}) != c.keep || (c.keep > 0 && !bytes.HasSuffix(b, []byte("\nend\n"))) {
			t.Fatalf("%s: %d lines kept (%d bytes), want %d", c.name, bytes.Count(b, []byte{'\n'}), len(b), c.keep)
		}
		if ms, _ := filepath.Glob(p.Events + ".rot.crd.*"); len(ms) != 0 {
			t.Fatalf("%s: temp left: %v", c.name, ms)
		}
	}
}

// ---- S-2: the count runs without the round lock and skips holes ----

// S-2 (zadání S3): while a rotation counts its source, a round and crd.off go on (neither waits for the count).
func TestRotationCountsWithoutTheRoundLock(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	entered, release := make(chan struct{}), make(chan struct{})
	var once, rel sync.Once
	e.beforeCount = func(string) { once.Do(func() { close(entered); <-release }) }
	t.Cleanup(func() { rel.Do(func() { close(release) }) })
	done := make(chan struct{})
	go func() { e.round(true); close(done) }()
	<-entered
	within(t, time.Second, "a round while a rotation counts", func() { e.round(false) })
	within(t, 2*time.Second, "crd.off while a rotation counts", func() { e.SetOff(true); e.SetOff(false) })
	rel.Do(func() { close(release) })
	<-done
	if strings.Contains(logOf(t, p.CRDir), "ev-off-slow") {
		t.Fatal("SetOff waited for the count")
	}
	if n := wcl(t, p.Events); n != MarkerKeepLines {
		t.Fatalf("%d lines after the rotation", n)
	}
}

// S-2: holes cost the count nothing (SEEK_DATA): 900 lines, a 4 GiB hole and 50 lines are 950 lines, counted at
// once, and the source is not rotated; a source with more data than countBudget and few lines counts as over.
func TestCountSkipsHolesAndIsBounded(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	f, err := os.OpenFile(p.Events, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	f.Write(bytes.Repeat([]byte("a\n"), 900))
	f.Seek(4<<30, 0)
	f.Write(bytes.Repeat([]byte("b\n"), 50))
	f.Close()
	if b := blocksOf(t, p.Events); b > 1<<20 {
		t.Fatalf("not sparse: %d bytes on the disk", b)
	}
	start := time.Now()
	if n := countLines(p, p.Events, MarkerMaxLines, nil); n != 950 {
		t.Fatalf("countLines %d, want 950", n)
	}
	if d := time.Since(start); d > time.Second {
		t.Fatalf("the count read the hole: %v", d)
	}
	st0, _ := os.Stat(p.Events)
	s, _ := newEv(env)
	e := s.(*evProvider)
	for _, fl := range e.followers {
		if fl.src == "events" {
			e.rotate(fl)
		}
	}
	if st1, _ := os.Stat(p.Events); !os.SameFile(st0, st1) || st1.Size() != st0.Size() {
		t.Fatal("a source of 950 lines was rotated")
	}
	// more data than the budget in lines of 1 MiB: over at once, never read to the end
	long := append(bytes.Repeat([]byte("L"), 1<<20-1), '\n')
	g, _ := os.OpenFile(p.Notify, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	for i := int64(0); i < countBudget>>20+8; i++ {
		g.Write(long)
	}
	g.Close()
	if n := countLines(p, p.Notify, MarkerMaxLines, nil); n != MarkerMaxLines+1 {
		t.Fatalf("a source over the budget counts %d", n)
	}
	if n := countLines(p, p.Notify, MarkerMaxLines, func() bool { return true }); n != 0 {
		t.Fatalf("a count stopped by crd.off gave %d", n)
	}
}

// ---- S-3: crd.off stops a running rotation; toggling piles nothing up ----

// S-3 (zadání S3): crd.off set while the kept tail is being copied: no rename, the temp file removed, no stamp.
func TestOffDuringARotationRenamesNothing(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	old := offRoundWait
	offRoundWait = 50 * time.Millisecond
	t.Cleanup(func() { offRoundWait = old })
	e.beforeRename = func(string) { e.SetOff(true) } // returns after offRoundWait: the rotation holds the round
	within(t, 5*time.Second, "a rotation that sets crd.off itself", func() {
		for _, fl := range e.followers {
			e.rotate(fl)
		}
	})
	if n := wcl(t, p.Events); n != 1200 {
		t.Fatalf("rotated after crd.off: %d lines", n)
	}
	if ms, _ := filepath.Glob(p.Events + ".rot.crd.*"); len(ms) != 0 {
		t.Fatalf("temp left: %v", ms)
	}
	if _, err := os.Lstat(p.Rotated); !os.IsNotExist(err) {
		t.Fatal("events.rotated touched after crd.off")
	}
}

// S-3: twenty SetOff calls while a rotation hangs all return within the bound and leave no goroutine behind.
func TestOffTogglingWhileARotationHangsPilesNothingUp(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	writeLines(t, p.Events, 1, 1200, os.O_TRUNC)
	s, _ := newEv(env)
	e := s.(*evProvider)
	old := offRoundWait
	offRoundWait = 100 * time.Millisecond
	t.Cleanup(func() { offRoundWait = old })
	entered, release := make(chan struct{}), make(chan struct{})
	var once, rel sync.Once
	e.beforeRename = func(string) { once.Do(func() { close(entered); <-release }) }
	t.Cleanup(func() { rel.Do(func() { close(release) }) })
	runtime.GC()
	base := runtime.NumGoroutine()
	done := make(chan struct{})
	go func() {
		for _, fl := range e.followers {
			e.rotate(fl)
		}
		close(done)
	}()
	<-entered
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func(off bool) { defer wg.Done(); e.SetOff(off) }(i%2 == 1)
	}
	within(t, 2*time.Second, "20 SetOff calls during a hanging rotation", wg.Wait)
	time.Sleep(50 * time.Millisecond) // let the timers' goroutines end
	if n := runtime.NumGoroutine(); n > base+2 {
		t.Fatalf("%d goroutines after the toggles, %d before (+1 the rotation)", n, base)
	}
	rel.Do(func() { close(release) })
	<-done
}

// ---- S-4, D-2: one log line per path and streak ----

// S-4 (zadání S3): a FIFO transcript polled by 3000 re-SUBs, and by UNSUB/SUB with other wids, is logged once.
func TestTxNotRegularIsLoggedOncePerPath(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	fifo := transcript(t, env, txUUID, nil)
	if err := os.Rename(fifo, fifo+".gone"); err != nil {
		t.Fatal(err)
	}
	mkfifo(t, fifo)
	c := newConn("c")
	for i := 0; i < 3000; i++ {
		wid := "w"
		if i%3 == 2 {
			tx.Unsub(c, crp.Obj{"st": "tx", "wid": wid})
			wid = "w" + strconv.Itoa(i%11)
		}
		if _, err := tx.Sub(c, txSub(wid, txUUID, 0)); err != nil {
			t.Fatal(err)
		}
		tx.pollAll()
	}
	if n := strings.Count(logOf(t, env.Paths.CRDir), "ev=tx-not-regular "); n != 1 {
		t.Fatalf("tx-not-regular logged %d times", n)
	}
}

// D-2/E11/E14: FIFO, regular file, FIFO again at one path: two log lines (a new streak is logged), for a transcript
// and for an ev source.
func TestNotRegularAgainIsLoggedAgain(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	p := env.Paths
	s, _ := newTx(env)
	tx := s.(*txProvider)
	tp := transcript(t, env, txUUID, nil)
	writeLines(t, p.Events, 1, 3, os.O_TRUNC)
	es, _ := newEv(env)
	e := es.(*evProvider)
	c := newConn("c")
	tx.Sub(c, txSub("w", txUUID, 0))
	n := 0
	toFifo := func() {
		n++
		for _, x := range []string{tp, p.Events} {
			if err := os.Rename(x, x+".r"+strconv.Itoa(n)); err != nil {
				t.Fatal(err)
			}
			mkfifo(t, x)
		}
	}
	toRegular := func() {
		n++
		for _, x := range []string{tp, p.Events} {
			if err := os.Rename(x, x+".f"+strconv.Itoa(n)); err != nil {
				t.Fatal(err)
			}
			writeLines(t, x, 1, 1, os.O_TRUNC)
		}
	}
	poll := func() {
		for i := 0; i < 3; i++ {
			tx.pollAll()
			e.round(false)
		}
	}
	toFifo()
	poll()
	toRegular()
	poll()
	toFifo()
	poll()
	lg := logOf(t, p.CRDir)
	if a, b := strings.Count(lg, "ev=tx-not-regular "), strings.Count(lg, "ev=ev-not-regular src=events "); a != 2 || b != 2 {
		t.Fatalf("logged tx %d, events %d times; want 2 each", a, b)
	}
}

// ---- N-4, P5/D-5: transcript polls ----

// N-4 (zadání S3): a transcript whose new part is a 32 GiB hole costs one poll a bounded scan, and the scan holds
// up neither Sub nor the other watches.
func TestTxGiantHoleBlocksNoOtherWatch(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	other := "1f8e2c1a-1111-4222-8333-944455556666"
	hp := transcript(t, env, txUUID, []byte("{\"a\":1}\n"))
	if err := os.Truncate(hp, 32<<30); err != nil {
		t.Fatal(err)
	}
	if b := blocksOf(t, hp); b > 1<<20 {
		t.Fatalf("not sparse: %d bytes on the disk", b)
	}
	transcript(t, env, other, []byte("{\"b\":2}\n"))
	c1, c2 := newConn("c1"), newConn("c2")
	tx.Sub(c1, txSub("hole", txUUID, 8))
	tx.Sub(c2, txSub("ok", other, 0))
	entered, release := make(chan struct{}), make(chan struct{})
	var once, rel sync.Once
	tx.afterScan = func() { once.Do(func() { close(entered); <-release }) } // between a scan and its use
	t.Cleanup(func() { rel.Do(func() { close(release) }) })
	done := make(chan struct{})
	go func() { tx.pollAll(); close(done) }()
	<-entered
	within(t, time.Second, "a SUB while a watch polls", func() {
		if _, err := tx.Sub(newConn("c3"), txSub("x", other, 0)); err != nil {
			t.Error(err)
		}
	})
	rel.Do(func() { close(release) })
	within(t, 5*time.Second, "a poll of a 32 GiB hole", func() { <-done })
	if fs := c2.take(); len(fs) != 1 || fs[0].Type != crp.TX {
		t.Fatalf("the other watch got %v", fs)
	}
	within(t, 5*time.Second, "polls of a 32 GiB hole", func() {
		for i := 0; i < 3; i++ {
			tx.pollAll()
		}
	})
}

// P5/D-5: a re-SUB between a watch's scan and its use under t.mu: the old watch's result is dropped, so the wid
// never has two windows.
func TestTxReSubAfterTheScanOpensNoSecondWindow(t *testing.T) {
	root := testenv.NewRoot(t)
	env := evEnv(t, root)
	s, _ := newTx(env)
	tx := s.(*txProvider)
	line := append(bytes.Repeat([]byte("b"), 9999), '\n')
	transcript(t, env, txUUID, bytes.Repeat(line, 800))
	c := newConn("c")
	sub := txSub("w", txUUID, 1)
	if _, err := tx.Sub(c, sub); err != nil {
		t.Fatal(err)
	}
	resubs := 0
	tx.afterScan = func() {
		if resubs < 3 {
			resubs++
			if _, err := tx.Sub(c, sub); err != nil {
				t.Error(err)
			}
		}
	}
	for i := 0; i < 5; i++ {
		tx.pollAll()
	}
	sent := 0
	for _, f := range c.take() {
		sent += len(f.Blob)
	}
	if resubs != 3 || sent == 0 || sent > daemon.MaxUnackedTxBytes {
		t.Fatalf("%d re-SUBs after the scan: %d TX bytes before any ACK (window %d)", resubs, sent, daemon.MaxUnackedTxBytes)
	}
}
