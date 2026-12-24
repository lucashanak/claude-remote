package term

import (
	"bytes"
	"strconv"
)

// vt finds where control sequences and characters of a terminal's output end; it knows no more of them.
type vt struct {
	st   byte   // 0 between sequences, else the state below
	left int    // vtUTF8: bytes to come
	seq  []byte // the sequence so far, at most maxSeq
}

const (
	vtEsc    = iota + 1 // ESC seen
	vtInter             // ESC and an intermediate
	vtCSI               //
	vtString            // OSC, DCS and the like, to ST or BEL
	vtStrEsc            // ESC inside a string
	vtUTF8
	maxSeq = 64
)

// step takes one byte; true = a sequence or a character ends with it.
func (v *vt) step(b byte) bool {
	if b == 0x1b && v.cut() {
		v.st = 0
	}
	if v.st == 0 {
		v.seq = v.seq[:0]
	}
	if len(v.seq) < maxSeq {
		v.seq = append(v.seq, b)
	}
	switch v.st {
	case 0:
		switch {
		case b == 0x1b:
			v.st = vtEsc
		case b >= 0xc2 && b < 0xf5:
			v.st, v.left = vtUTF8, 1
			if b >= 0xe0 {
				v.left++
			}
			if b >= 0xf0 {
				v.left++
			}
		}
	case vtUTF8:
		if v.left--; v.left == 0 || b&0xc0 != 0x80 {
			v.st = 0
		}
	case vtEsc, vtInter:
		switch {
		case v.st == vtEsc && b == '[':
			v.st = vtCSI
		case v.st == vtEsc && (b == ']' || b == 'P' || b == '_' || b == '^' || b == 'X'):
			v.st = vtString
		case b >= 0x20 && b < 0x30:
			v.st = vtInter
		default:
			v.st = 0
		}
	case vtCSI:
		if b >= 0x40 && b < 0x7f || b == 0x18 || b == 0x1a {
			v.st = 0
		}
	case vtString:
		if b == 0x1b {
			v.st = vtStrEsc
		} else if b == 0x07 || b == 0x18 || b == 0x1a {
			v.st = 0
		}
	case vtStrEsc:
		if b == '\\' {
			v.st = 0
		} else if b != 0x1b {
			v.st = vtString
		}
	}
	return v.st == 0
}

// cut: an ESC now begins a new sequence and the one before has no end. tmux drops the output of a slow client at any byte.
func (v *vt) cut() bool { return v.st != 0 && !v.inString() }

func (v *vt) inString() bool { return v.st == vtString || v.st == vtStrEsc }

// The marks tmux puts around a whole image for a client with -T sync: 3.5a, then 3.3a.
var (
	markBegin = [][]byte{[]byte("\x1b[?2026h"), []byte("\x1bP=1s\x1b\\")}
	markEnd   = [][]byte{[]byte("\x1b[?2026l"), []byte("\x1bP=2s\x1b\\")}
	home      = []byte("\x1b[1;1H")
)

// tmux 3.5a forgets what it knows of the terminal (tty_invalidate) with these sequences, then home and the whole region.
// After a SIGWINCH and after output it dropped, the next pair of marks holds the whole screen: until then no pane may
// write. Home and the region alone come in the usual output of a pane too, and the next marks may hold the status line only.
// Before them it resets the colours (and turns margins on); behind ?25h it repeats the shape of the cursor when it has one.
var forget = []string{"\x1b[?12l", "\x1b[?25h", "\x1b[?1006l", "\x1b[?1000l", "\x1b[?1002l", "\x1b[?1003l"}

// ownForget: tmux forgets also behind a character it made wide (a variation selector, a skin tone, a flag) and behind the
// text in place of a picture, and draws nothing then. last is what it wrote right before.
func ownForget(last uint32) bool {
	switch last & 0xffffff {
	case 0xefb88f, 0x2b0d0a, 0x290d0a: // U+FE0F, "+\r\n", ")\r\n"
		return true
	}
	return last >= 0xf09f87a6 && last <= 0xf09f87bf || last >= 0xf09f8fbb && last <= 0xf09f8fbf // U+1F1E6-1F1FF, U+1F3FB-1F3FF
}

func isMark(seq []byte, whole bool, marks [][]byte) bool {
	for _, m := range marks {
		if bytes.Equal(m, seq) || !whole && bytes.HasPrefix(m, seq) {
			return true
		}
	}
	return false
}

// tap takes the marks out of what tmux writes. What may still become a mark is held back until it is decided, so a read
// that ends inside one changes nothing.
type tap struct {
	v    vt
	held []byte
	last uint32 // the last 4 bytes of text; 0 = another sequence came behind them
	gone int    // how far forget, home and the region have come
}

type tapKind int

const (
	tapData  tapKind = iota
	tapBegin         // a mark
	tapEnd           // a mark
	tapReset         // tmux forgot the terminal and will draw the whole screen; comes right after its bytes
)

func (p *tap) feed(b []byte, rows int, emit func(k tapKind, data []byte)) {
	from := 0 // of b, not emitted
	flush := func(to int) {
		if len(p.held) > 0 {
			emit(tapData, p.held)
			p.held = nil
		}
		if to > from {
			emit(tapData, b[from:to])
		}
		from = to
	}
	for i, c := range b {
		if c == 0x1b && !p.v.inString() {
			flush(i)
		}
		done := p.v.step(c)
		seq := p.v.seq
		if !done {
			continue
		}
		if seq[0] != 0x1b {
			p.gone = 0
			for _, x := range seq {
				p.last = p.last<<8 | uint32(x)
			}
			continue
		}
		switch {
		case isMark(seq, true, markBegin):
			p.held, from = nil, i+1
			emit(tapBegin, nil)
			continue
		case isMark(seq, true, markEnd):
			p.held, from = nil, i+1
			emit(tapEnd, nil)
			continue
		}
		switch {
		case p.gone == 0 && (string(seq) == "\x1b(B" || string(seq) == "\x1b[m" || string(seq) == "\x1b[?69h"), p.gone == 2 && bytes.HasSuffix(seq, []byte(" q")):
		case p.gone < len(forget) && string(seq) == forget[p.gone], p.gone == len(forget) && bytes.Equal(seq, home):
			p.gone++
		case p.gone > len(forget) && string(seq) == "\x1b[1;"+strconv.Itoa(rows)+"r":
			own := ownForget(p.last)
			p.gone, p.last = 0, 0
			if !own {
				flush(i + 1)
				emit(tapReset, nil)
			}
		default:
			p.gone, p.last = 0, 0
		}
	}
	if p.v.st != 0 && (isMark(p.v.seq, false, markBegin) || isMark(p.v.seq, false, markEnd)) {
		p.held = append(p.held, b[from:]...)
		return
	}
	flush(len(b))
}
