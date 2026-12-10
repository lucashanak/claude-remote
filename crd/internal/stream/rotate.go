package stream

import (
	"bytes"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

// Rotation bounds (review S-1, S-2).
const (
	// countBlock is the read size of the line count and the tail scan: their memory is one block, whatever the file
	// size (review N-5).
	countBlock = 64 << 10
	// countBudget bounds the data bytes one count reads; holes (SEEK_DATA/SEEK_HOLE) cost nothing. A source that holds
	// more data and still no more than MarkerMaxLines lines (lines of 64 KiB on average, never delivered) counts as
	// over, so it is rotated: a count never reads a source of any size to its end (review S-2).
	countBudget int64 = 64 << 20
	// rotKeepMax bounds the kept tail in bytes: 200 lines of at most EvLineMax are 12 MiB. A longer tail (lines that
	// are never delivered anyway) keeps only whole lines that start in its last rotKeepMax bytes, possibly none: a
	// giant last line, sparse or not, is never copied whole (review S-1).
	rotKeepMax int64 = 16 << 20
)

// SEEK_DATA and SEEK_HOLE (lseek(2)); the syscall package does not name them.
const (
	seekData = 3
	seekHole = 4
)

// tailKeep is `tail -n n`: the last n lines, a final line without newline counting as one.
func tailKeep(data []byte, n int) []byte {
	i := len(data)
	if i > 0 && data[i-1] == '\n' {
		i--
	}
	for c := 0; i > 0; i-- {
		if data[i-1] == '\n' {
			c++
			if c == n {
				break
			}
		}
	}
	return data[i:]
}

// countLines is `wc -l` of path up to max+1: it returns as soon as more than max newlines are counted, skips holes,
// and counts a source whose data passes countBudget as max+1 (see countBudget). stop (crd.off) ends a count with 0.
// The file is opened like a source (regularBeneath); a file that cannot be opened counts 0.
func countLines(p daemon.Paths, path string, max int, stop func() bool) int {
	f, err := regularBeneath(p, path)
	if err != nil {
		return 0
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return 0
	}
	size := st.Size()
	buf := make([]byte, countBlock)
	n, read := 0, int64(0)
	for off := int64(0); off < size; {
		d, err := f.Seek(off, seekData)
		if errors.Is(err, syscall.ENXIO) {
			return n // no data after off: the rest is a hole
		}
		if err != nil {
			d = off // no SEEK_DATA here: read on
		}
		h, err := f.Seek(d, seekHole)
		if err != nil || h <= d || h > size {
			h = size
		}
		for pos := d; pos < h; {
			if stop != nil && stop() {
				return 0
			}
			k := int64(countBlock)
			if k > h-pos {
				k = h - pos
			}
			got, err := f.ReadAt(buf[:k], pos)
			n += bytes.Count(buf[:got], []byte{'\n'})
			read += int64(got)
			if n > max {
				return n
			}
			if read >= countBudget {
				return max + 1
			}
			if err != nil || got == 0 {
				return n
			}
			pos += int64(got)
		}
		off = h
	}
	return n
}

// keptStart is the offset where tailKeep(file[:size], n) starts, found by scanning backwards in blocks without
// keeping any of them (review S-1). A tail longer than keepMax starts at the first line start within the last keepMax
// bytes instead (whole lines only), or at size when no line starts there.
func keptStart(f io.ReaderAt, size int64, n int, keepMax int64) (int64, error) {
	lim := int64(0)
	if size > keepMax {
		lim = size - keepMax
	}
	lo := lim
	if lo > 0 {
		lo-- // a newline at lim-1 makes lim a line start
	}
	buf := make([]byte, countBlock)
	nl, first := 0, int64(-1)
	for pos := size; pos > lo; {
		k := int64(countBlock)
		if k > pos-lo {
			k = pos - lo
		}
		pos -= k
		b := buf[:k]
		if err := readFull(f, b, pos); err != nil {
			return 0, err
		}
		for i := len(b) - 1; i >= 0; i-- {
			if b[i] != '\n' || pos+int64(i) == size-1 {
				continue // the newline that ends the last line does not start a line
			}
			if nl++; nl == n {
				return pos + int64(i) + 1, nil
			}
			first = pos + int64(i) + 1
		}
	}
	switch {
	case lim == 0:
		return 0, nil // fewer than n lines: the whole file
	case first < 0:
		return size, nil
	}
	return first, nil
}

// completeEnd is the offset just after the last newline of f[:size] that lies within the last limit bytes, or 0 when
// there is none: a rotation copies whole lines only, and never reads further back than it may keep (rotKeepMax). The
// scan holds the round lock, so an unbounded one (a hole or one giant line, 64 GiB took 57.7 s) outlasts SetOff's
// wait and the heartbeat, and the watchdog kills the daemon.
func completeEnd(f io.ReaderAt, size, limit int64) (int64, error) {
	lo := max(size-limit, 0)
	buf := make([]byte, countBlock)
	for pos := size; pos > lo; {
		k := min(int64(countBlock), pos-lo)
		pos -= k
		b := buf[:k]
		if err := readFull(f, b, pos); err != nil {
			return 0, err
		}
		if i := bytes.LastIndexByte(b, '\n'); i >= 0 {
			return pos + int64(i) + 1, nil
		}
	}
	return 0, nil
}

// windowBuilder sees the kept tail as it is copied and keeps what lastLines(kept, n) gives: the last n complete
// lines (lineOf: an oversize line is its stand-in, so memory is the window, never the tail) and the offset after
// the last newline.
type windowBuilder struct {
	n      int
	lines  [][]byte
	cur    []byte
	curLen int
	total  int64
	done   int64
}

func (w *windowBuilder) Write(p []byte) (int, error) {
	all := len(p)
	for len(p) > 0 {
		i := bytes.IndexByte(p, '\n')
		part := p
		if i >= 0 {
			part = p[:i]
		}
		w.curLen += len(part)
		w.total += int64(len(part))
		if room := EvLineMax + 1 - len(w.cur); room > 0 {
			if room > len(part) {
				room = len(part)
			}
			w.cur = append(w.cur, part[:room]...)
		}
		if i < 0 {
			break
		}
		l := oversize(w.curLen)
		if w.curLen <= EvLineMax {
			l = append([]byte{}, w.cur...)
		}
		w.lines = append(w.lines, l)
		if len(w.lines) > w.n {
			w.lines = append([][]byte(nil), w.lines[len(w.lines)-w.n:]...)
		}
		w.cur, w.curLen = w.cur[:0], 0
		w.total++
		w.done = w.total
		p = p[i+1:]
	}
	return all, nil
}

// lockRound takes the round lock (a one-slot semaphore, so SetOff can wait for it with a bound).
func (e *evProvider) lockRound()   { e.roundSem <- struct{}{} }
func (e *evProvider) unlockRound() { <-e.roundSem }

// due is the part of the Stage A rule that reads (spec §4.7): over MarkerMaxLines lines, events only when
// events.rotated is older than 24 h, notify at most once per 24 h. It runs without the round lock (review S-2): a
// count of a large source holds up neither the other sources nor crd.off, and crd.off ends it.
func (e *evProvider) due(fl *follower) bool {
	if e.isOff() || (fl.src != "events" && fl.src != "notify") {
		return false
	}
	now := time.Now()
	if fl.src == "notify" && !e.lastNotifyRot.IsZero() && now.Sub(e.lastNotifyRot) < 24*time.Hour {
		return false
	}
	if !e.under(fl.src, fl.path) {
		return false
	}
	if fl.src == "events" && e.stampFresh(now) {
		return false
	}
	if e.beforeCount != nil {
		e.beforeCount(fl.src)
	}
	return countLines(e.p, fl.path, MarkerMaxLines, e.isOff) > MarkerMaxLines // a round that rotates nothing does not start the notify timer (review A-F16)
}

// stampFresh reports an events.rotated younger than 24 h; it is opened like a source (no link, never blocking) and
// its fstat read, never a stat of the path.
func (e *evProvider) stampFresh(now time.Time) bool {
	f, err := daemon.OpenBeneath(e.p, e.p.Rotated, os.O_RDONLY, 0)
	if err != nil {
		return false
	}
	defer f.Close()
	st, err := f.Stat()
	return err == nil && now.Sub(st.ModTime()) < EventsRotateMinutes*time.Minute
}

// rotate applies the Stage A rule shared with older watchers (spec §4.7, NotificationService.kt
// buildNotifyWatcherCommand): over MarkerMaxLines lines keep MarkerKeepLines; events only when events.rotated is
// older than 24 h (then touched), notify at most once per 24 h by an in-memory timer. Never legacy, forget or jarvis.
// The count runs first, without the round lock (due); the rotation itself holds it: under flock -n rotate.lock (skip
// when held), the kept tail streamed into a unique temp file <file>.rot.crd.<pid> (0600, O_EXCL) and renamed over the
// source. Every file is opened through daemon.OpenBeneath and renamed or removed inside an os.Root on the test root
// in test mode (review R-4). crd.off is checked again under offMu right before the rename, and the rename happens
// under it: once SetOff(true) has set the flag, no rotation renames anything (review S-3). A temp file left behind
// by a crash is cleaned at the next start.
func (e *evProvider) rotate(fl *follower) {
	if !e.due(fl) {
		return
	}
	e.lockRound()
	defer e.unlockRound()
	if e.isOff() || !e.under(fl.src, e.p.RotLock) {
		return
	}
	lk, err := lockBeneath(e.p, e.p.RotLock)
	if err != nil {
		e.log.Log("rotate-skip", "src", fl.src, "why", "lock")
		return
	}
	defer lk.Close()
	fl.check() // everything up to now is emitted and in the window
	tmp := fl.path + ".rot.crd." + strconv.Itoa(os.Getpid())
	if !e.under(fl.src, fl.path, tmp) {
		return
	}
	src, err := regularBeneath(e.p, fl.path)
	if err != nil {
		return
	}
	defer src.Close()
	sst, err := src.Stat()
	if err != nil {
		return
	}
	size := sst.Size()
	// The kept tail ends at its last complete line: a writer may have only part of its line in the file yet (Linux
	// extends the size page by page within one write). That part, copied, would stay without its end in the new file
	// (the writer ends it in the old inode) and the next writer's line would be glued onto it. The whole line is read
	// from the old descriptor (lastBatch, readOlds). Unlike Stage A's `tail -n`, a last line that never gets its
	// newline is not kept (the follower never emitted it either).
	if size, err = completeEnd(src, size, rotKeepMax); err != nil {
		return
	}
	start, err := keptStart(src, size, MarkerKeepLines, rotKeepMax)
	if err != nil {
		return
	}
	tf, err := daemon.OpenBeneath(e.p, tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return
	}
	drop := func() {
		if e.p.Test {
			if root, rel, err := openRoot(e.p, tmp); err == nil {
				_ = root.Remove(rel)
				root.Close()
			}
			return
		}
		_ = os.Remove(tmp)
	}
	wb := &windowBuilder{n: skipWindow}
	if e.beforeCopy != nil {
		e.beforeCopy(fl.src)
	}
	n, werr := io.Copy(tf, io.TeeReader(io.NewSectionReader(src, start, size-start), wb))
	if werr == nil && (n != size-start || wb.done != n) {
		// a foreign truncation of the source: a short copy, or one that does not end at the planned newline (the
		// source regrew past its old size), is never a rotation
		werr = io.ErrUnexpectedEOF
	}
	if werr == nil {
		werr = tf.Chmod(0o600)
	}
	if cerr := tf.Close(); werr != nil || cerr != nil {
		drop()
		return
	}
	if e.beforeRename != nil {
		e.beforeRename(fl.src)
	}
	e.offMu.Lock()
	if e.off || !e.under(fl.src, fl.path, tmp) {
		e.offMu.Unlock()
		drop()
		return
	}
	if e.atRename != nil {
		e.atRename(fl.src)
	}
	err = e.rename(fl.src, tmp, fl.path)
	e.offMu.Unlock()
	if err != nil {
		drop()
		return
	}
	now := time.Now()
	if fl.src == "notify" {
		e.lastNotifyRot = now
	}
	if fl.src == "events" && e.under(fl.src, e.p.Rotated) {
		touchBeneath(e.p, e.p.Rotated, now)
	}
	// Lines appended to the old inode between the copy and the rename exist only there, and so do those of a writer
	// that opened it before the rename and writes after it: one batch of the old descriptor is read now, the rest
	// in the next rounds (readOlds, to its end and on for oldLinger).
	if fl.f != nil {
		fl.lastBatch(false)
	}
	// Continue after the kept tail's last complete line, so a line appended after the rename is read.
	if nf, err := fl.open(); err == nil {
		if st, err := nf.Stat(); err == nil {
			fl.f = nf
			fl.dev, fl.ino = statIno(st)
			fl.window, fl.off = wb.lines, wb.done
		} else {
			nf.Close()
		}
	}
	e.log.Log("rotate", "src", fl.src, "lines", MarkerKeepLines)
}

// rename renames the rotation's temp file over the source (offMu held); inRename is a test seam right before it.
func (e *evProvider) rename(src, tmp, path string) error {
	if e.inRename != nil {
		e.inRename(src)
	}
	return renameBeneath(e.p, tmp, path)
}

// openRoot is an os.Root on the test root and path relative to it (test mode only).
func openRoot(p daemon.Paths, path string) (*os.Root, string, error) {
	rel, err := filepath.Rel(p.Root, filepath.Clean(path))
	if err != nil || rel == "." || rel == ".." || strings.HasPrefix(rel, "../") {
		return nil, "", daemon.ErrOutsideRoot
	}
	root, err := os.OpenRoot(p.Root)
	if err != nil {
		return nil, "", err
	}
	return root, rel, nil
}

// renameBeneath is os.Rename, in test mode inside an os.Root on the test root (no link on either path leads out of
// it, review R-4).
func renameBeneath(p daemon.Paths, oldp, newp string) error {
	if !p.Test {
		return os.Rename(oldp, newp)
	}
	root, ro, err := openRoot(p, oldp)
	if err != nil {
		return err
	}
	defer root.Close()
	rn, err := filepath.Rel(p.Root, filepath.Clean(newp))
	if err != nil || rn == ".." || strings.HasPrefix(rn, "../") {
		return daemon.ErrOutsideRoot
	}
	return root.Rename(ro, rn)
}

// lockBeneath is daemon.FlockNB through daemon.OpenBeneath: flock -n on path, never through a link, never outside
// the test root (review R-4: rotate.lock was created outside through a switched link).
func lockBeneath(p daemon.Paths, path string) (*os.File, error) {
	f, err := daemon.OpenBeneath(p, path, os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}

// touchBeneath creates path if missing and sets its times to now on the open descriptor (never a stat or utime of
// the path, which would follow a link). O_NONBLOCK: a FIFO there without a reader fails at once instead of stopping
// the round (review R-1).
func touchBeneath(p daemon.Paths, path string, now time.Time) {
	f, err := daemon.OpenBeneath(p, path, os.O_WRONLY|os.O_CREATE, 0o600)
	if err != nil {
		return
	}
	defer f.Close()
	rc, err := f.SyscallConn()
	if err != nil {
		return
	}
	tv := syscall.NsecToTimeval(now.UnixNano())
	_ = rc.Control(func(fd uintptr) { _ = syscall.Futimes(int(fd), []syscall.Timeval{tv, tv}) })
}

// under is Paths.UnderRoot for each of ps, logged when one is outside (always true in production). It is the
// diagnostic check; daemon.OpenBeneath and the os.Root renames are what keep the files in the root.
func (e *evProvider) under(src string, ps ...string) bool {
	for _, p := range ps {
		if !e.p.UnderRoot(p) {
			e.log.Log("ev-outside-root", "src", src, "why", errOutside.Error())
			return false
		}
	}
	return true
}

// cleanRotTemps removes this daemon's leftover temp files of an interrupted rotation (SIGKILL between create and
// rename): `<events|notify>.rot.crd.<pid>`, regular files only. A leftover with the current pid would otherwise make
// every rotation fail its O_EXCL create (review A-F16). Only one crd runs per home (the flock), so none is live. In
// test mode the check and the removal happen inside an os.Root on the test root.
func (e *evProvider) cleanRotTemps() {
	for _, p := range []string{e.p.Events, e.p.Notify} {
		ms, _ := filepath.Glob(p + ".rot.crd.*")
		for _, m := range ms {
			if _, err := strconv.Atoi(strings.TrimPrefix(m, p+".rot.crd.")); err != nil {
				continue
			}
			if e.p.Test {
				root, rel, err := openRoot(e.p, m)
				if err != nil {
					continue
				}
				if st, err := root.Lstat(rel); err == nil && st.Mode().IsRegular() && root.Remove(rel) == nil {
					e.log.Log("rotate-temp-removed", "src", filepath.Base(p))
				}
				root.Close()
				continue
			}
			if st, err := os.Lstat(m); err == nil && st.Mode().IsRegular() {
				_ = os.Remove(m)
				e.log.Log("rotate-temp-removed", "src", filepath.Base(p))
			}
		}
	}
}
