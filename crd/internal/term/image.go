package term

import (
	"errors"
	"sync/atomic"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// Times and sizes of the image (spike P, 11). None of them ever lets a key in: only the ACK of an image does.
const (
	window     = 48 << 10               // output the client has not ACKed
	maxLive    = 64 << 10               // queued behind the last image; over it the rest is dropped and a new image drawn
	imageMax   = 2 * time.Second        // from the start of the client, or from SIGWINCH, to the end of the image
	seekMax    = 300 * time.Millisecond // from SIGWINCH to the begin of the image; then a new tmux client, once
	redrawGap  = 250 * time.Millisecond // between two forced images
	resizeGap  = 100 * time.Millisecond // between two sizes
	sizeWait   = 20 * time.Millisecond  // until tmux is asked again whether it knows the new size
	blockSize  = 16 << 10
	maxPreMark = 4 << 10 // between the reset and the begin mark tmux only moves the cursor
	// modePrefix are the modes a redraw does not repeat.
	modePrefix = "\x1b[?1049h\x1b[?1h\x1b=\x1b[?2004h"
)

// imageCap bounds one image: 60 B a cell is the worst one measured.
func imageCap(cols, rows int) int { return 64<<10 + 60*cols*rows }

var (
	errImage  = errors.New("no whole image")
	errBudget = errors.New("terminal memory is used up")
)

// budget is the memory of all terminals, images and pastes: bytes really held.
type budget struct {
	used atomic.Int64
	max  int64
}

func (b *budget) take(n int) bool {
	if b.used.Add(int64(n)) > b.max {
		b.used.Add(-int64(n))
		return false
	}
	return true
}
func (b *budget) give(n int) { b.used.Add(-int64(n)) }

// queue is bytes in blocks, so what is held is what is counted (a block more at the most).
type queue struct {
	blocks [][]byte
	head   int // read of blocks[0]
	n      int
}

func (q *queue) push(b []byte) {
	q.n += len(b)
	for len(b) > 0 {
		k := len(q.blocks) - 1
		if k < 0 || len(q.blocks[k]) == cap(q.blocks[k]) {
			q.blocks = append(q.blocks, make([]byte, 0, max(min(len(b), blockSize), 512)))
			k++
		}
		m := min(len(b), cap(q.blocks[k])-len(q.blocks[k]))
		q.blocks[k] = append(q.blocks[k], b[:m]...)
		b = b[m:]
	}
}

func (q *queue) peek(n int) []byte {
	out := make([]byte, 0, min(n, q.n))
	head := q.head
	for _, b := range q.blocks {
		if len(out) == cap(out) {
			break
		}
		b = b[head:]
		head = 0
		out = append(out, b[:min(len(b), cap(out)-len(out))]...)
	}
	return out
}

func (q *queue) skip(n int) {
	q.n -= n
	for n > 0 {
		left := len(q.blocks[0]) - q.head
		if n < left {
			q.head += n
			return
		}
		n -= left
		q.blocks[0] = nil
		q.blocks, q.head = q.blocks[1:], 0
	}
}

type phase int

const (
	phImage phase = iota // an image is read; nothing is dropped
	phLive
	phDrain // new output is dropped until the client has all that was sent
	phSeek  // SIGWINCH went out; output is dropped until the image begins
)

// image is a whole image in the queue, by offsets of the output.
type image struct {
	start, end int64 // end -1 = not all read
	stale      bool  // drawn for the pane before the present one
}

// frame is one TOUT.
type frame struct {
	blob       []byte
	start, end bool
	stale      bool
}

// screen is the state of one attach's output (12 §4.1). It has no goroutine, no tmux and no clock.
type screen struct {
	mem         *budget
	cols, rows  int // of the PTY
	ph          phase
	tap         tap
	out         vt // what was sent, to cut and drop between sequences only
	q           queue
	sent, acked int64
	imgs        []image
	begun       bool   // the image being read has its begin mark
	pre         []byte // phSeek: since the reset; nil = no reset yet
	staleNext   bool   // the pane changed after SIGWINCH
	limit       time.Time
	seekBy      time.Time // zero = the new client was used already, or not seeking
	drops       int
	asked       []query
}

// attached starts the output of a new tmux client. fresh = the first one; the other one continues a redraw.
func (s *screen) attached(now time.Time, fresh bool) {
	s.tap, s.ph, s.begun, s.pre, s.seekBy = tap{}, phImage, false, nil, time.Time{}
	if fresh {
		s.limit = now.Add(imageMax)
	}
	s.imgs = append(s.imgs, image{start: s.tail(), end: -1, stale: s.staleNext})
	s.staleNext = false
}

func (s *screen) tail() int64 { return s.sent + int64(s.q.n) }

func (s *screen) push(b []byte) error {
	if !s.mem.take(len(b)) {
		return errBudget
	}
	s.q.push(b)
	return nil
}

// read takes what tmux wrote.
func (s *screen) read(b []byte) (err error) {
	s.tap.feed(b, s.rows, func(k tapKind, d []byte) {
		if err == nil {
			err = s.event(k, d)
		}
	})
	return err
}

func (s *screen) event(k tapKind, d []byte) error {
	switch s.ph {
	case phImage:
		cur := &s.imgs[len(s.imgs)-1]
		switch k {
		case tapData:
			if s.tail()-cur.start+int64(len(d)) > int64(imageCap(s.cols, s.rows)) {
				return errImage
			}
			return s.push(d)
		case tapBegin:
			s.begun = true
		case tapEnd:
			if s.begun && s.tail() > cur.start {
				cur.end, s.ph, s.limit = s.tail(), phLive, time.Time{}
			}
		}
	case phLive:
		if k != tapData {
			return nil
		}
		if err := s.push(d); err != nil {
			return err
		}
		if s.tail()-max(s.sent, s.lastEnd()) > maxLive {
			s.drops++
			return s.drain()
		}
	case phSeek:
		switch {
		case k == tapReset:
			s.pre = append([]byte(nil), "\x1b[1;1H\x1b[1;"...)
			s.pre = append(append(s.pre, itoa(s.rows)...), 'r')
		case k == tapData && s.pre != nil:
			if s.pre = append(s.pre, d...); len(s.pre) > maxPreMark {
				s.pre = nil
			}
		case k == tapBegin && s.pre != nil:
			s.ph, s.begun, s.seekBy = phImage, true, time.Time{}
			s.imgs = append(s.imgs, image{start: s.tail(), end: -1, stale: s.staleNext})
			pre := s.pre
			s.pre, s.staleNext = nil, false
			// the cursor moves between the reset and the mark belong to the image: its first bytes are relative to them
			return s.push(append([]byte(modePrefix), pre...))
		}
	}
	return nil
}

// lastEnd is the end of the last whole image, 0 = it is gone out.
func (s *screen) lastEnd() int64 {
	if len(s.imgs) == 0 {
		return 0
	}
	return s.imgs[len(s.imgs)-1].end
}

// drain drops what is queued behind the last image; what was sent of a sequence is finished first.
func (s *screen) drain() error {
	s.ph = phDrain
	keep := int(max(s.lastEnd()-s.sent, 0))
	if keep == 0 && s.out.st != 0 {
		v := s.out
		v.seq = append([]byte(nil), v.seq...)
		whole := false
		for _, c := range s.q.peek(s.q.n) {
			keep++
			if v.step(c) {
				whole = true
				break
			}
		}
		if !whole { // its rest was not read yet and is dropped with the other output: end it here
			end := "\x18"
			if v.inString() {
				end = "\x1b\\"
			}
			return s.push([]byte(end))
		}
	}
	if drop := s.q.n - keep; drop > 0 {
		b := s.q.peek(keep)
		s.q = queue{}
		s.q.push(b)
		s.mem.give(drop)
	}
	return nil
}

// drained: the client has shown all; SIGWINCH may go out.
func (s *screen) drained() bool { return s.ph == phDrain && s.q.n == 0 && s.acked == s.sent }

// winched: SIGWINCH went out.
func (s *screen) winched(now time.Time) {
	s.ph, s.pre, s.staleNext = phSeek, nil, false
	s.seekBy, s.limit = now.Add(seekMax), now.Add(imageMax)
}

// repaned: another pane is the active one. An image drawn before that must not be taken for its image.
func (s *screen) repaned() {
	if s.ph == phSeek {
		s.staleNext = true
	}
	for i := range s.imgs {
		if s.imgs[i].start >= s.sent {
			s.imgs[i].stale = true
		}
	}
}

// overdue tells what the clock asks for: a new tmux client, or the end.
func (s *screen) overdue(now time.Time) (again bool, err error) {
	if !s.limit.IsZero() && !now.Before(s.limit) {
		return false, errImage
	}
	return !s.seekBy.IsZero() && !now.Before(s.seekBy), nil
}

// next cuts the next frame, nil = nothing may go now. A frame begins with an image or ends with one, and is cut between
// sequences unless one is longer than a frame. The last byte of an image not read to its end is held back.
func (s *screen) next(now time.Time) *frame {
	n := min(int64(s.q.n), crp.MaxTermBlob, window-(s.sent-s.acked))
	f := &frame{}
	var end int64 = -1
	for _, im := range s.imgs {
		if im.start > s.sent {
			n = min(n, im.start-s.sent)
			break
		}
		if im.start == s.sent {
			f.start, f.stale = true, im.stale
		}
		if im.end < 0 {
			n = min(n, int64(s.q.n)-1)
		} else if im.end > s.sent {
			n, end = min(n, im.end-s.sent), im.end
			break
		}
	}
	if n <= 0 {
		return nil
	}
	b := s.q.peek(int(n))
	cut, v := 0, s.out
	v.seq = append(make([]byte, 0, maxSeq), v.seq...)
	at := v
	var asked []query
	mark := 0
	for i, c := range b {
		if v.step(c) {
			if q, ok := queryOf(v.seq); ok {
				asked = append(asked, query{q, now})
			}
			cut, at, mark = i+1, v, len(asked)
		}
	}
	if cut == 0 {
		if len(b) < crp.MaxTermBlob && s.sent+n != end {
			return nil // the rest of the sequence, or room for it, comes
		}
		cut, at = len(b), v
	}
	at.seq = append([]byte(nil), at.seq...)
	s.out = at
	for _, q := range asked[:mark] {
		if len(s.asked) < 32 {
			s.asked = append(s.asked, q)
		}
	}
	f.blob = append([]byte(nil), b[:cut]...)
	s.q.skip(cut)
	s.mem.give(cut)
	s.sent += int64(cut)
	f.end = s.sent == end
	for len(s.imgs) > 0 && s.imgs[0].end >= 0 && s.imgs[0].end <= s.sent {
		s.imgs = s.imgs[1:]
	}
	return f
}

// free gives the memory back.
func (s *screen) free() {
	s.mem.give(s.q.n)
	s.q = queue{}
}
