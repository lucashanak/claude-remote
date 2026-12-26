package term

import (
	"bytes"
	"errors"
	"math/rand"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

func TestMain(m *testing.M) { testenv.Main(m, testenv.Options{TmuxLock: true}) }

const (
	begin = "\x1b[?2026h"
	end   = "\x1b[?2026l"
	reset = gone + "\x1b[1;1H\x1b[1;24r"
	// what tmux 3.5a writes before it goes home when it forgets the terminal
	gone = "\x1b(B\x1b[m\x1b[?12l\x1b[?25h\x1b[?1006l\x1b[?1000l\x1b[?1002l\x1b[?1003l"
)

var t0 = time.Unix(1000, 0)

func newScreen() *screen {
	s := &screen{mem: &budget{max: 24 << 20}, cols: 80, rows: 24}
	s.attached(t0, true)
	return s
}

func feed(t *testing.T, s *screen, x string) {
	t.Helper()
	if err := s.read([]byte(x)); err != nil {
		t.Fatal(err)
	}
}

// out sends all that may go; the client shows it when ack.
func out(s *screen, ack bool) (b string, fr []frame) {
	for {
		f := s.next(t0)
		if f == nil {
			return b, fr
		}
		b += string(f.blob)
		fr = append(fr, *f)
		if ack {
			s.acked = s.sent
		}
	}
}

// The limits of 12 §2.10 and of the memory table.
func TestLimitsPinned(t *testing.T) {
	if window != 48<<10 || maxLive != 64<<10 || imageCap(120, 40) != 64<<10+60*4800 || daemon.TermBudget != 24<<20 ||
		maxKeys != 64<<10 || maxPaste != 1<<20 || pasteGap != 2*time.Second || pasteMax != 30*time.Second || maxConn != 8 ||
		maxHost != 16 || maxStarts != 10 || minFreePTY != 64 || escHold != 300*time.Millisecond || imageMax != 2*time.Second ||
		seekMax != 300*time.Millisecond || redrawGap != 250*time.Millisecond || resizeGap != 100*time.Millisecond ||
		watchEvery != time.Second || faultWindow != 10*time.Minute || mouseRead != 50*time.Millisecond || replyMax != 2*time.Second {
		t.Fatal("a limit changed")
	}
}

// The marks are taken out and found however the reads cut them, in both forms; nothing else changes.
func TestMarksInAnyCut(t *testing.T) {
	for _, m := range [][2]string{{begin, end}, {"\x1bP=1s\x1b\\", "\x1bP=2s\x1b\\"}} {
		in := "\x1b[?25l" + reset + "\x1b[c" + m[0] + "\x1b[1mž\x1b[?2004h\x1bPq#1\x1b\\obraz" + m[1] + "dál\x1b]0;t\x07"
		want := strings.NewReplacer(m[0], "", m[1], "").Replace(in)
		for step := 1; step <= len(in); step++ {
			s := newScreen()
			var got string
			var fr []frame
			for i := 0; i < len(in); i += step {
				feed(t, s, in[i:min(i+step, len(in))])
				g, f := out(s, true)
				got, fr = got+g, append(fr, f...)
			}
			at, n := 0, 0
			for i, f := range fr {
				at += len(f.blob)
				if f.start != (i == 0) {
					t.Fatalf("step %d: start in frame %d", step, i)
				}
				if f.end {
					n++
					if at != strings.Index(want, "dál") {
						t.Fatalf("step %d: painted after %d bytes", step, at)
					}
				}
			}
			if got != want || n != 1 {
				t.Fatalf("step %d: %d images, %q", step, n, got)
			}
		}
	}
}

// T2: tmux drops the output of a slow client in the middle of a sequence; the mark behind it is found, and is not sent on.
func TestMarkBehindACutSequence(t *testing.T) {
	for _, x := range []string{"\x1b[23", "\x1b[", "\x1b", "\xc3", "\x1b("} {
		in := "abc" + x + begin + "IMG" + end
		for step := 1; step <= len(in); step++ {
			var p tap
			data, marks := "", ""
			for i := 0; i < len(in); i += step {
				p.feed([]byte(in[i:min(i+step, len(in))]), 24, func(k tapKind, d []byte) {
					data += string(d)
					marks += map[tapKind]string{tapBegin: "B", tapEnd: "E"}[k]
				})
			}
			if marks != "BE" || data != "abc"+x+"IMG" {
				t.Errorf("%q, step %d: marks %q, data %q", x, step, marks, data)
			}
		}
	}
}

// T1: an image is what tmux draws after it forgot the terminal for the client. Home and the region also come in the usual
// output of a pane, and tmux forgets behind a wide character too: the next marks then hold the status line only. Bytes
// of tmux 3.5a.
func TestStatusLineIsNoImage(t *testing.T) {
	status := begin + "\x1b[?25l\x1b[30m\x1b[42m\x1b[24;1H[a] 0:sh*\x1b(B\x1b[m\x1b[?12l\x1b[?25h\x1b[5;7H" + end
	home := "\x1b[1;1H\x1b[1;24r"
	for _, c := range []struct {
		what, before string
		image        bool
	}{
		{"a region of a pane", "\x1b[1L\x1b[23;1H1\r\x1b[1L" + home + "\x1b[23;1H", false},
		{"the mouse went off", "\x1b[?1006l\x1b[?1000l\x1b[?1002l\x1b[?1003l\x1b[5;5H" + home, false},
		{"a variation selector", "\x1b[5;5H\u26a0\ufe0f" + reset, false},
		{"a skin tone", "\x1b[5;5H\U0001f44d\U0001f3fd" + reset, false},
		{"a flag", "\x1b[5;5H\U0001f1e8\U0001f1ff" + reset, false},
		{"with margins", "\u26a0\ufe0f\x1b[?69h" + reset, false},
		{"with a shape of the cursor", "\u26a0\ufe0f" + strings.Replace(reset, "?25h", "?25h\x1b[2 q", 1), false},
		{"a picture", "SIXEL IMAGE (9x2)\r\n+++++++++\r\n" + reset, false},
		{"a wide character, then the client", "\u26a0\ufe0f" + reset + "\x1b[?25h" + reset, true},
		{"a wide character, a move, then the client", "\u26a0\ufe0f\x1b[5;7H" + reset, true},
		{"a letter inside what forgets", strings.Replace(reset, "\x1b[?1000l", "ž\x1b[?1000l", 1), false},
		{"a letter behind home", strings.Replace(reset, "\x1b[1;24r", "ž\x1b[1;24r", 1), false},
		{"a letter", "\x1b[5;5Hž" + reset, true},
		{"an emoji", "\U0001f44d" + reset, true},
		{"the shape of the cursor", strings.Replace(reset, "?25h", "?25h\x1b[2 q", 1), true},
	} {
		for _, step := range []int{1, 3, 1 << 10} {
			s := newScreen()
			feed(t, s, begin+"i"+end)
			out(s, true)
			s.ph = phDrain
			s.winched(t0)
			for i, x := 0, c.before+status; i < len(x); i += step {
				feed(t, s, x[i:min(i+step, len(x))])
			}
			if _, fr := out(s, true); (len(fr) > 0) != c.image {
				t.Errorf("%s, step %d: %d frames, want an image %v", c.what, step, len(fr), c.image)
			}
		}
	}
}

// The end of an image counts only behind its begin, and its last byte waits until the end is known.
func TestImageEnd(t *testing.T) {
	s := newScreen()
	feed(t, s, "a"+end+"b")
	if b, fr := out(s, true); b != "a" || fr[0].end || s.ph != phImage {
		t.Fatalf("%q %v", b, s.ph)
	}
	feed(t, s, begin+"c"+end)
	if b, fr := out(s, true); b != "bc" || !fr[len(fr)-1].end || s.ph != phLive {
		t.Fatalf("%q", b)
	}
}

// Frames end between sequences and characters; one longer than a frame is cut.
func TestFramesEndBetweenSequences(t *testing.T) {
	r := rand.New(rand.NewSource(1))
	parts := []string{"ž", "x", "\x1b[38;5;120m", "\x1b]8;;http://a/\x1b\\", "👍", "\x1b(B", "\r\n"}
	s := newScreen()
	feed(t, s, begin+"i"+end)
	out(s, true)
	want := ""
	for range 9000 {
		want += parts[r.Intn(len(parts))]
	}
	want = want[:strings.LastIndex(want[:min(len(want), 60000)], "\r\n")+2]
	feed(t, s, want)
	got, fr := out(s, true)
	if got != want || len(fr) < 4 {
		t.Fatal(len(got), len(want), len(fr))
	}
	var v vt
	for i, f := range fr {
		for _, c := range f.blob {
			v.step(c)
		}
		if v.st != 0 || len(f.blob) > crp.MaxTermBlob {
			t.Fatalf("frame %d ends inside a sequence", i)
		}
	}
	long := "\x1b]52;c;" + strings.Repeat("A", 40000) + "\x07"
	feed(t, s, long)
	if got, fr := out(s, true); got != long || len(fr[0].blob) != crp.MaxTermBlob {
		t.Fatal(len(got))
	}
}

// 48 KiB without an ACK, not a byte more.
func TestWindow(t *testing.T) {
	s := newScreen()
	feed(t, s, begin+strings.Repeat("x", 100000)+end)
	b, _ := out(s, false)
	if len(b) != window {
		t.Fatal(len(b))
	}
	s.acked = 1000
	if b, _ := out(s, false); len(b) != 1000 {
		t.Fatal(len(b))
	}
}

// An image is never dropped: up to its cap it all goes out, over the cap it ends the terminal.
func TestImageCap(t *testing.T) {
	s := newScreen()
	feed(t, s, begin+strings.Repeat("x", imageCap(80, 24)))
	if s.read([]byte("x")) != errImage {
		t.Fatal("no cap")
	}
	s = newScreen()
	feed(t, s, begin+strings.Repeat("x", imageCap(80, 24))+end)
	if b, _ := out(s, true); len(b) != imageCap(80, 24) {
		t.Fatal(len(b))
	}
	s = newScreen()
	s.mem.max = 100
	if s.read(make([]byte, 101)) != errBudget || s.mem.used.Load() != 0 {
		t.Fatal("no budget")
	}
}

// A client that is behind: the output behind the last image is dropped, that image is not; once the client has it all,
// SIGWINCH goes out and the output starts again with the reset of the image and the modes tmux does not repeat.
func TestDropAndRedraw(t *testing.T) {
	s := newScreen()
	image := strings.Repeat("i", 60000)
	feed(t, s, begin+image+end)
	first, _ := out(s, false)
	feed(t, s, strings.Repeat("l", maxLive))
	if s.ph != phLive {
		t.Fatal("dropped too early")
	}
	feed(t, s, "l")
	if s.ph != phDrain || s.drops != 1 {
		t.Fatal("not dropped")
	}
	feed(t, s, "more"+begin+"lost"+end)
	if s.drained() {
		t.Fatal("drained with a queue")
	}
	s.acked = s.sent
	rest, fr := out(s, false)
	if first+rest != image || !fr[len(fr)-1].end {
		t.Fatal("the image lost something", len(first+rest))
	}
	if s.drained() {
		t.Fatal("drained before the ACK")
	}
	s.acked = s.sent
	if !s.drained() || s.mem.used.Load() != 0 {
		t.Fatal("not drained", s.mem.used.Load())
	}
	s.winched(t0)
	feed(t, s, "tail of old\x1b[1;1H\x1b[1;23rx"+begin+"not this")
	if _, fr := out(s, true); len(fr) != 0 {
		t.Fatal("sent before the reset")
	}
	feed(t, s, "\x1b[?7h"+reset+"\x1b[5;5H"+begin+"new"+end+"z")
	b, fr := out(s, true)
	if b != modePrefix+strings.TrimPrefix(reset, gone)+"\x1b[5;5Hnewz" || !fr[0].start {
		t.Fatalf("%q", b)
	}
	ends := 0
	for _, f := range fr {
		if f.end {
			ends++
		}
	}
	if ends != 1 || strings.ContainsRune(b, 0x18) {
		t.Fatal(ends)
	}
}

// Dropping behind a half-sent long sequence ends it: what follows is not swallowed, and the client can drain.
func TestDropInsideALongSequence(t *testing.T) {
	for _, tail := range []string{"", "\x07after", "\x1b"} {
		s := newScreen()
		feed(t, s, begin+"i"+end)
		out(s, true)
		feed(t, s, "\x1b]52;c;"+strings.Repeat("A", 60000)+tail)
		sent, _ := out(s, false)
		if err := s.drain(); err != nil {
			t.Fatal(err)
		}
		s.acked = s.sent
		rest, _ := out(s, true)
		var v vt
		for _, c := range []byte(sent + rest) {
			v.step(c)
		}
		if v.st != 0 || !s.drained() || strings.Contains(rest, "after") {
			t.Fatalf("%q: state %d, drained %v", tail, v.st, s.drained())
		}
	}
	s := newScreen()
	feed(t, s, begin+"i"+end)
	out(s, true)
	feed(t, s, "\x1b["+strings.Repeat("1;", 10000))
	out(s, true)
	s.drain()
	if out(s, true); !s.drained() {
		t.Fatal("a cut CSI holds the drain for ever")
	}
}

// Times: 2 s for an image, 300 ms for its begin behind SIGWINCH and then one new client within the same 2 s.
func TestImageTimes(t *testing.T) {
	s := newScreen()
	if again, err := s.overdue(t0.Add(imageMax - 1)); again || err != nil {
		t.Fatal(again, err)
	}
	if _, err := s.overdue(t0.Add(imageMax)); !errors.Is(err, errImage) {
		t.Fatal(err)
	}
	feed(t, s, begin+"i"+end)
	if again, err := s.overdue(t0.Add(time.Hour)); again || err != nil {
		t.Fatal(again, err)
	}
	out(s, true)
	s.drain()
	s.winched(t0)
	if again, _ := s.overdue(t0.Add(seekMax - 1)); again {
		t.Fatal("too early")
	}
	if again, err := s.overdue(t0.Add(seekMax)); !again || err != nil {
		t.Fatal(again, err)
	}
	s.attached(t0.Add(seekMax), false)
	if again, err := s.overdue(t0.Add(imageMax - 1)); again || err != nil {
		t.Fatal("a second new client", err)
	}
	if _, err := s.overdue(t0.Add(imageMax)); err == nil {
		t.Fatal("the new client has a time of its own")
	}
	feed(t, s, "init"+begin+"n"+end)
	if b, fr := out(s, true); b != "initn" || !fr[0].start {
		t.Fatalf("%q", b)
	}
}

// An image drawn before the pane changed is marked, whether it waits, or was asked for.
func TestStaleImages(t *testing.T) {
	s := newScreen()
	feed(t, s, begin+"i"+end)
	s.repaned()
	if _, fr := out(s, true); !fr[0].stale {
		t.Fatal("a queued image")
	}
	s.drain()
	s.winched(t0)
	s.repaned()
	feed(t, s, reset+begin+"i"+end)
	if _, fr := out(s, true); !fr[0].stale {
		t.Fatal("an image on its way")
	}
	s.drain()
	s.winched(t0)
	feed(t, s, reset+begin+"i"+end)
	if _, fr := out(s, true); fr[0].stale {
		t.Fatal("the image after the change")
	}
}

func TestQueue(t *testing.T) {
	r := rand.New(rand.NewSource(2))
	var q queue
	var ref []byte
	for range 3000 {
		if r.Intn(2) == 0 {
			b := make([]byte, r.Intn(40000))
			r.Read(b)
			q.push(b)
			ref = append(ref, b...)
		} else if len(ref) > 0 {
			n := r.Intn(len(ref) + 1)
			if !bytes.Equal(q.peek(n), ref[:n]) {
				t.Fatal("peek")
			}
			q.skip(n)
			ref = ref[n:]
		}
		if q.n != len(ref) {
			t.Fatal("length")
		}
	}
}
