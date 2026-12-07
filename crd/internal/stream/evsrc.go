package stream

import (
	"bytes"
	"errors"
	"io"
	"os"
	"slices"
	"strconv"
	"syscall"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

// Constants shared with the Stage A watcher (NotificationService.kt; EvConstantsMatchKotlin keeps them equal).
const (
	MarkerMaxLines            = 1000 // MARKER_MAX_LINES
	MarkerKeepLines           = 200  // MARKER_KEEP_LINES
	EventsRotateMinutes       = 1440 // EVENTS_ROTATE_MIN_INTERVAL_MIN
	SeedLines                 = 25   // tail -q -n 25 (D-B0-13)
	skipWindow                = MarkerKeepLines + 64
	maxReadPerCheck     int64 = 8 << 20
	// EvLineMax: a source line longer than this never enters the ring or the backlog (dodatek 2 P1.4): its EV would
	// not fit the smallest maxFrame (64 KiB) a client may negotiate, and a frame over it is a poison item that every
	// resume would send again. Dropped lines are logged (ev-oversize, length only) and counted (ev_dropped).
	EvLineMax = 60 << 10
	// SeedTailBytes: seeding reads only this much of each source's end (review A-F10).
	SeedTailBytes int64 = 2 << 20
	// maxLinesPerCheck bounds the lines one read hands over (review advB F2): a burst of short lines costs one batch
	// per read, never a slice of every line of the block; the rest follows in the next read, which the loop starts at
	// once (round reports more).
	maxLinesPerCheck = 4096
	// evReadChunk bounds a read that holds lines; it reads on up to maxReadPerCheck only when the chunk holds no
	// newline (a line longer than the chunk), so a burst of short lines never reads 8 MiB per batch.
	evReadChunk int64 = 1 << 20
	// evFirstRead is what a read takes first (review ov2 L5): it reads on up to its chunk only when this holds fewer
	// lines than one batch takes, so a burst of empty lines costs 64 KiB per batch of 4096, not 1 MiB.
	evFirstRead int64 = 64 << 10
)

// oldLinger is how long the descriptor of a source's previous inode is still read after a rotation (review advB F4):
// a writer that opened the file before the rename and writes after it reaches only the old inode. It counts from the
// round whose read caught up with what the inode held at the rotation (review ov3 N1: counted from the rename, a
// backlog read for longer than 2 s lost every line appended meanwhile).
var oldLinger = 2 * time.Second

// maxOlds bounds the previous inodes a follower keeps open, and maxOldDebt what is still read of one beyond what was
// read (review ov3 N2: a sparse 1 TiB file renamed over a source every round kept each replaced inode open for its
// 1 TiB of NULs, hundreds of descriptors that held the loop busy long after the renames stopped). The oldest is
// closed when one more comes; what either bound leaves unread is logged (ev-old-dropped) when the descriptor is
// closed, once (review ov4: logged at the rotation, debt that the seal then read was counted as lost).
const maxOlds = 32

var maxOldDebt int64 = 64 << 20

// oversize is the stand-in of a dropped line in the follower's window: it contains a newline, so it never equals a
// real line, and two dropped lines of the same length compare equal (the kept-tail skip still lines up).
func oversize(n int) []byte { return []byte("\ncrd-oversize " + strconv.Itoa(n)) }

func isOversize(l []byte) (int, bool) {
	if len(l) == 0 || l[0] != '\n' {
		return 0, false
	}
	n, _ := strconv.Atoi(string(l[len("\ncrd-oversize "):]))
	return n, true
}

// lineOf maps a source line to what the follower keeps of it.
func lineOf(l []byte) []byte {
	if len(l) > EvLineMax {
		return oversize(len(l))
	}
	return append([]byte{}, l...)
}

// EvSources is the seeding order (spec §4.4) with the jarvis erratum (dodatek R2: after forget, never rotated).
var EvSources = []string{"events", "notify", "legacy", "forget", "jarvis"}

// follower follows one ev source file by offset (no tail process, spec §4.7). off is always just after the last
// complete line read: a line is emitted only once its newline is there (dodatek R11).
type follower struct {
	p         daemon.Paths
	src, path string
	f         *os.File
	dev, ino  uint64
	off       int64
	window    [][]byte          // the last skipWindow lines of the current inode (emitted or skipped as kept tail)
	pending   [][]byte          // the window of the inode that went away while no new file is there yet (review A-F9)
	skipping  bool              // inside a line longer than one read: everything up to its newline is dropped
	under     func(string) bool // test mode: Paths.UnderRoot, asked again at every use (review N-1); nil in production
	olds      []oldInode        // previous inodes, read on until their linger ends (oldLinger)
	outside   bool              // the last check found the path outside the test root (logged once per streak)
	irregular bool              // the last open found no regular file of this uid there (logged once per streak)
	emit      func(src string, line []byte)
	drop      func(src string, n int)
	oldGone   func(src, why string, unread int64) // logs `ev-old-dropped`: what a bound on the old inodes left unread
	refuse    func(src string)                    // logs `ev source outside test root`
	odd       func(src string)                    // logs `ev source not a regular file`
	// beforeOpen is a test seam right before the source is opened (between the root check and the open, review R-4).
	beforeOpen func()
}

// oldInode is the open descriptor of a source's inode that a rotation replaced, with its read position. need is
// the size the inode had when it was retired: that much is read to its end, one batch per round (review ov2 M1).
// until is zero while that is not read yet, then the end of the linger; when the linger ends, need becomes the size
// then (sealed): what writers appended within the linger is read to its end too, nothing after it. end is the size
// at the last bound: what lies beyond need there and is not read when the descriptor is closed is its debt.
type oldInode struct {
	f        *os.File
	dev, ino uint64
	off      int64
	need     int64
	end      int64
	skipping bool
	until    time.Time
	sealed   bool
}

var (
	errOutside    = errors.New("ev source outside test root")
	errNotRegular = errors.New("not a regular file of this user")
)

// srcUID is the owner every source and transcript must have: the daemon's own uid (a test sets another one to reach
// the branch of a file of another owner, which a one-user test cannot create).
var srcUID = uint32(os.Getuid())

// regularBeneath opens path for reading through daemon.OpenBeneath (review R-4): never through a final link, never
// blocking (O_NONBLOCK: the open of a FIFO or a device returns at once, review R-1), in test mode below the test root
// with no link on the way leading out of it; then keepRegular. Reads of a regular file ignore O_NONBLOCK.
func regularBeneath(p daemon.Paths, path string) (*os.File, error) {
	f, err := daemon.OpenBeneath(p, path, os.O_RDONLY, 0)
	if err != nil {
		return nil, err
	}
	return keepRegular(f)
}

// keepRegular keeps f only when fstat shows a regular file owned by srcUID; anything else is closed unread
// (errNotRegular).
func keepRegular(f *os.File) (*os.File, error) {
	st, err := f.Stat()
	if err != nil {
		f.Close()
		return nil, err
	}
	if !st.Mode().IsRegular() || st.Sys().(*syscall.Stat_t).Uid != srcUID {
		f.Close()
		return nil, errNotRegular
	}
	return f, nil
}

// allowed is the test mode's check of the source path at the moment of use (review N-1): a directory on the way that
// became a link out of the root after the start makes the source unreadable; nothing is read there and nothing written.
func (fl *follower) allowed() bool {
	if fl.under == nil || fl.under(fl.path) {
		fl.outside = false
		return true
	}
	if !fl.outside && fl.refuse != nil {
		fl.refuse(fl.src)
	}
	fl.outside = true
	return false
}

// open opens the source: never through a final link (every source path is fixed, review A-F17), never blocking, and
// only a regular file of this uid (review R-1: a FIFO at /tmp/claude-notify stopped the round, crd.off and the start).
// Another kind of file is logged once until the path holds something else, and tried again every round.
func (fl *follower) open() (*os.File, error) {
	if !fl.allowed() {
		return nil, errOutside
	}
	if fl.beforeOpen != nil {
		fl.beforeOpen()
	}
	f, err := regularBeneath(fl.p, fl.path)
	if errors.Is(err, errNotRegular) {
		if !fl.irregular && fl.odd != nil {
			fl.odd(fl.src)
		}
		fl.irregular = true
		return nil, err
	}
	fl.irregular = false
	return f, err
}

// deliver emits a line, or reports a dropped one.
func (fl *follower) deliver(l []byte) {
	if n, ok := isOversize(l); ok {
		if fl.drop != nil {
			fl.drop(fl.src, n)
		}
		return
	}
	fl.emit(fl.src, l)
}

func statIno(st os.FileInfo) (uint64, uint64) {
	s := st.Sys().(*syscall.Stat_t)
	return uint64(s.Dev), s.Ino
}

func (fl *follower) remember(line []byte) {
	fl.window = append(fl.window, line)
	if len(fl.window) > skipWindow {
		fl.window = fl.window[len(fl.window)-skipWindow:]
	}
}

// readLines reads complete lines of f from off: at most maxLinesPerCheck lines, read in a chunk of at most chunk
// bytes (evFirstRead first, the chunk only when that holds fewer lines than one batch; on up to maxReadPerCheck when
// the chunk holds no newline). It returns them, the offset just after the last
// one, the skipping state and more: it stopped at one of those bounds after progress, so more is there already. A
// read without any newline that fills maxReadPerCheck belongs to an oversize line: its bytes are passed over
// (skipping) and the line ends up as one oversize stand-in, so a line without newline never stalls the source.
func readLines(f *os.File, off int64, skipping bool, chunk int64) ([][]byte, int64, bool, bool) {
	st, err := f.Stat()
	if err != nil || st.Size() <= off {
		return nil, off, skipping, false
	}
	avail := st.Size() - off
	n := min(avail, chunk, maxReadPerCheck)
	buf, ok := readChunk(f, off, min(n, evFirstRead))
	if ok && int64(len(buf)) < n && bytes.Count(buf, []byte{'\n'}) < maxLinesPerCheck {
		buf, ok = readChunk(f, off, n) // fewer lines than one batch takes
	}
	if ok && bytes.IndexByte(buf, '\n') < 0 && int64(len(buf)) < min(avail, maxReadPerCheck) {
		buf, ok = readChunk(f, off, min(avail, maxReadPerCheck)) // a line longer than the chunk
	}
	if !ok {
		return nil, off, skipping, false
	}
	if bytes.IndexByte(buf, '\n') < 0 {
		if int64(len(buf)) == maxReadPerCheck {
			return nil, off + maxReadPerCheck, true, avail > maxReadPerCheck
		}
		return nil, off, skipping, false
	}
	lines := make([][]byte, 0, min(bytes.Count(buf, []byte{'\n'}), maxLinesPerCheck))
	pos := 0
	for len(lines) < maxLinesPerCheck {
		j := bytes.IndexByte(buf[pos:], '\n')
		if j < 0 {
			break
		}
		if pos == 0 && skipping {
			lines = append(lines, oversize(-1))
		} else {
			lines = append(lines, lineOf(buf[pos:pos+j]))
		}
		pos += j + 1
	}
	more := int64(len(buf)) < avail || (len(lines) == maxLinesPerCheck && bytes.IndexByte(buf[pos:], '\n') >= 0)
	return lines, off + int64(pos), false, more
}

// readChunk reads n bytes of f at off; a short read at EOF (the file shrank meanwhile) keeps what was read.
func readChunk(f *os.File, off, n int64) ([]byte, bool) {
	buf := make([]byte, n)
	k, err := f.ReadAt(buf, off)
	if err != nil && err != io.EOF {
		return nil, false
	}
	return buf[:k], true
}

// lastBatch is the read of the current inode after a rotation replaced it: one batch now (remembered in the window
// when keep), the rest in the next rounds through retire and readOlds, with the heartbeat in between (review ov2
// M1: a drain of 8 MiB of empty lines under the round lock held the heartbeat for 6 s per source). When more is
// left, the window becomes the end of the old inode, which a rotator's kept tail copies. more: lines are left.
func (fl *follower) lastBatch(keep bool) bool {
	lines, off, sk, more := readLines(fl.f, fl.off, fl.skipping, evReadChunk)
	for _, l := range lines {
		fl.deliver(l)
		if keep {
			fl.remember(l)
		}
	}
	fl.off, fl.skipping = off, sk
	if more && keep {
		fl.window = tailWindow(fl.f)
	}
	fl.retire()
	return more
}

// tailWindow is the last skipWindow complete lines of f, from its last maxReadPerCheck bytes at most (the window a
// follower would hold had it read f to its end), scanned from the end: a block of empty lines costs no slice of
// all of them.
func tailWindow(f *os.File) [][]byte {
	st, err := f.Stat()
	if err != nil {
		return nil
	}
	base := max(st.Size()-maxReadPerCheck, 0)
	buf, ok := readChunk(f, base, st.Size()-base)
	if !ok {
		return nil
	}
	end := bytes.LastIndexByte(buf, '\n')
	if end < 0 {
		return nil
	}
	var out [][]byte
	for len(out) < skipWindow {
		j := bytes.LastIndexByte(buf[:end], '\n')
		if j < 0 && base > 0 {
			break // the line starts before what was read
		}
		out = append(out, lineOf(buf[j+1:end]))
		if j < 0 {
			break
		}
		end = j
	}
	slices.Reverse(out)
	return out
}

// retire keeps the current descriptor, whose inode a rotation replaced, open: what it held then is read to its end
// (need, at most maxOldDebt), lines that writers append to the old inode after the rename until oldLinger ends
// (review advB F4). Over maxOlds the oldest is closed.
func (fl *follower) retire() {
	o := oldInode{f: fl.f, dev: fl.dev, ino: fl.ino, off: fl.off, need: fl.off, skipping: fl.skipping}
	if st, err := fl.f.Stat(); err == nil {
		fl.bound(&o, st.Size())
	}
	if o.off >= o.need {
		o.until = time.Now().Add(oldLinger) // nothing of the rotation left to read: the linger starts now
	}
	if len(fl.olds) >= maxOlds {
		d := fl.olds[0]
		d.f.Close()
		fl.gone("count", max(d.need-d.off, 0))
		fl.goneDebt(d)
		fl.olds = slices.Delete(fl.olds, 0, 1)
	}
	fl.olds = append(fl.olds, o)
	fl.f, fl.skipping = nil, false
}

// bound sets o's need to size, at most maxOldDebt beyond o's offset; what lies beyond is logged when the descriptor
// is closed (goneDebt), not here: the seal bounds again from the offset then, and reads on.
func (fl *follower) bound(o *oldInode, size int64) {
	o.need = max(o.need, min(size, o.off+maxOldDebt))
	o.end = size
}

// goneDebt logs what of o's size at its last bound lies beyond need and was not read (a batch may read past need).
func (fl *follower) goneDebt(o oldInode) {
	if unread := o.end - max(o.off, o.need); unread > 0 {
		fl.gone("debt", unread)
	}
}

func (fl *follower) gone(why string, unread int64) {
	if fl.oldGone != nil {
		fl.oldGone(fl.src, why, unread)
	}
}

// takeOld moves the previous inode dev/ino back to the current descriptor, at its read position (review ov2 L2: an
// inode renamed away and back within the linger was read twice, by its old descriptor and again from 0).
func (fl *follower) takeOld(dev, ino uint64) bool {
	for i, o := range fl.olds {
		if o.dev == dev && o.ino == ino {
			fl.f, fl.off, fl.skipping = o.f, o.off, o.skipping
			fl.olds = slices.Delete(fl.olds, i, i+1)
			return true
		}
	}
	return false
}

// readOlds reads what is new in the previous inodes (one batch each). The linger of one starts in the round whose
// read reached need; when it ends, need becomes the inode's size then (sealed), and the descriptor is closed once
// that is read. more: one of them still has lines to read.
func (fl *follower) readOlds() bool {
	more := false
	now := time.Now()
	keep := fl.olds[:0]
	for _, o := range fl.olds {
		lines, off, sk, m := readLines(o.f, o.off, o.skipping, evReadChunk)
		for _, l := range lines {
			fl.deliver(l)
		}
		o.off, o.skipping = off, sk
		if o.until.IsZero() && (o.off >= o.need || !m) { // caught up: need is read, or nothing more can be read now
			o.until = now.Add(oldLinger)
		}
		if !o.sealed && !o.until.IsZero() && !now.Before(o.until) {
			o.sealed = true
			if st, err := o.f.Stat(); err == nil {
				fl.bound(&o, st.Size())
			}
		}
		if !o.sealed || m && o.off < o.need {
			keep = append(keep, o)
			more = more || m
		} else {
			o.f.Close()
			fl.goneDebt(o)
		}
	}
	clear(fl.olds[len(keep):])
	fl.olds = keep
	return more
}

// lastLines returns the last n complete lines of data and the offset after the last complete line.
func lastLines(data []byte, n int) ([][]byte, int64) {
	end := bytes.LastIndexByte(data, '\n')
	if end < 0 {
		return nil, 0
	}
	all := bytes.Split(data[:end], []byte{'\n'})
	if len(all) > n {
		all = all[len(all)-n:]
	}
	out := make([][]byte, len(all))
	for i, l := range all {
		out[i] = lineOf(l)
	}
	return out, int64(end) + 1
}

// SkipKept is the length of the longest prefix of fresh that equals a contiguous run of window (dodatek Q1): the
// rotator's kept tail, wherever it sits in the window (lines appended between its tail and mv follow it).
func SkipKept(window, fresh [][]byte) int {
	best := 0
	for j := range window {
		k := 0
		for k < len(fresh) && j+k < len(window) && bytes.Equal(fresh[k], window[j+k]) {
			k++
		}
		if k > best {
			best = k
		}
	}
	return best
}

// seed reads the last SeedLines complete lines (spec §4.4) from the last SeedTailBytes of the file and positions
// the follower at the end of them. The lines it returns include oversize stand-ins (deliver drops them).
func (fl *follower) seed() [][]byte {
	f, err := fl.open()
	if err != nil {
		return nil
	}
	st, err := f.Stat()
	if err != nil {
		f.Close()
		return nil
	}
	base := st.Size() - SeedTailBytes
	if base < 0 {
		base = 0
	}
	data := make([]byte, st.Size()-base)
	k, err := f.ReadAt(data, base)
	if err != nil && err != io.EOF {
		f.Close()
		return nil
	}
	data = data[:k]
	fl.f = f
	fl.dev, fl.ino = statIno(st)
	if base > 0 { // the tail starts inside a line: that line is older than the seed and not ours to read
		i := bytes.IndexByte(data, '\n')
		if i < 0 {
			fl.off, fl.skipping = base+int64(k), true
			return nil
		}
		data, base = data[i+1:], base+int64(i)+1
	}
	win, off := lastLines(data, skipWindow)
	fl.off = base + off
	fl.window = win
	if len(win) > SeedLines {
		return win[len(win)-SeedLines:]
	}
	return win
}

// check reads what is new and reports more: a read stopped at its bound and more lines are already there. On an
// inode change or a truncation it first reads one batch of the old descriptor, then reads the new file from its
// start and skips the kept tail (spec §4.7); the old inode of a rotation is read on in the next rounds (readOlds),
// and taken back where it stands when it returns to the path (takeOld). What is
// at the path is learned by opening it (never by a stat of the path, which follows links and leaves the root, review
// R-4): a path that cannot be opened as a regular file of this uid counts as missing.
func (fl *follower) check() bool {
	if !fl.allowed() {
		return false // the open descriptor stays as it is; the follower goes on once the path is back under the root
	}
	more := fl.readOlds()
	nf, err := fl.open()
	var st os.FileInfo
	if err == nil {
		if st, err = nf.Stat(); err != nil {
			nf.Close()
			nf = nil
		}
	}
	var skip [][]byte
	if fl.f != nil {
		rotated := err != nil
		if err == nil {
			dev, ino := statIno(st)
			rotated = dev != fl.dev || ino != fl.ino
		}
		truncated := !rotated && st.Size() < fl.off
		if rotated || truncated {
			if rotated {
				more = fl.lastBatch(true) || more
			} else {
				fl.f.Close()
				fl.f = nil
				fl.skipping = false
			}
			skip = fl.window
			fl.window = nil
		}
	}
	if fl.f == nil {
		if skip == nil {
			skip = fl.pending
		}
		if err != nil {
			fl.pending = skip // a rotator with a gap (mv away, new file later): the kept tail is still skipped
			return more
		}
		dev, ino := statIno(st)
		if fl.takeOld(dev, ino) { // the inode came back within its linger: read on where its descriptor stands
			nf.Close()
			fl.dev, fl.ino, fl.pending, fl.window = dev, ino, nil, skip
			return fl.readOn() || more
		}
		fl.f, fl.pending = nf, nil
		fl.dev, fl.ino = dev, ino
		fl.off = 0
		lines, off, sk, m := readLines(nf, 0, false, maxReadPerCheck) // the kept tail lies within one batch
		k := SkipKept(skip, lines)
		for i, l := range lines {
			if i >= k {
				fl.deliver(l)
			}
			fl.remember(l)
		}
		fl.off, fl.skipping = off, sk
		return more || m
	}
	if nf != nil {
		nf.Close() // the same file: go on with the open descriptor
	}
	return fl.readOn() || more
}

// readOn reads one batch of the current descriptor from its offset.
func (fl *follower) readOn() bool {
	lines, off, sk, m := readLines(fl.f, fl.off, fl.skipping, evReadChunk)
	for _, l := range lines {
		fl.deliver(l)
		fl.remember(l)
	}
	fl.off, fl.skipping = off, sk
	return m
}
