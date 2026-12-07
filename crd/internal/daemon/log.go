package daemon

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

// Log size limits (spec §7.6): cut to the last 16 MB at 20 MB, on a line boundary.
var (
	LogMax  int64 = 20 << 20
	LogKeep int64 = 16 << 20
)

// Logger writes key=value lines to crd.log. It never logs content bytes (terminal, input, rpc stdout, ev lines,
// transcript bytes): callers pass names, counts and codes only.
type Logger struct {
	mu   sync.Mutex
	path string
	f    *os.File
	size int64
	// under is Paths.UnderRoot in test mode (nil in production): the cut checks its paths again right before it reads,
	// creates, renames and reopens them, so a log directory that became a link out of the root is never written
	// (review N-1); the log then goes on into the open file.
	under       func(string) bool
	afterRename func() // test seam: between the rename of a cut and the reopen
	// beneath is set by OpenLogBeneath in test mode (R-4): the cut reads, creates, renames and reopens through an
	// os.Root on the test root, so no link swapped in on the way leads it out.
	beneath *Paths
}

// OpenLogBeneath opens p.Log through OpenBeneath (R-4): in test mode never through a link out of the root.
func OpenLogBeneath(p Paths) (*Logger, error) {
	f, err := OpenBeneath(p, p.Log, os.O_WRONLY|os.O_APPEND|os.O_CREATE, 0o600)
	if err != nil {
		return nil, err
	}
	st, _ := f.Stat()
	l := &Logger{path: p.Log, f: f, size: st.Size()}
	if p.Test {
		l.beneath = &p
	}
	return l, nil
}

// cutBeneath is cut inside an os.Root on the test root (R-4).
func (l *Logger) cutBeneath() {
	p := *l.beneath
	rel, err := filepath.Rel(p.Root, l.path)
	if err != nil {
		return
	}
	root, err := os.OpenRoot(p.Root)
	if err != nil {
		return
	}
	defer root.Close()
	b, err := root.ReadFile(rel)
	if err != nil {
		return
	}
	kept := CutLog(b, LogKeep)
	tmp := rel + ".cut"
	_ = root.Remove(tmp)
	tf, err := root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, 0o600)
	if err != nil {
		return
	}
	_, werr := tf.Write(kept)
	if cerr := tf.Close(); werr != nil || cerr != nil {
		_ = root.Remove(tmp)
		return
	}
	if err := root.Rename(tmp, rel); err != nil {
		_ = root.Remove(tmp)
		return
	}
	if l.afterRename != nil {
		l.afterRename()
	}
	if f, err := OpenBeneath(p, l.path, os.O_WRONLY|os.O_APPEND, 0o600); err == nil {
		l.f.Close()
		l.f = f
		l.size = int64(len(kept))
	}
}

// OpenLog opens (creating 0600) the log at path.
func OpenLog(path string) (*Logger, error) {
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND|os.O_CREATE|syscall.O_NOFOLLOW, 0o600)
	if err != nil {
		return nil, err
	}
	st, _ := f.Stat()
	return &Logger{path: path, f: f, size: st.Size()}, nil
}

// Log writes `ts=… ev=<ev> k=v …`.
func (l *Logger) Log(ev string, kv ...any) {
	if l == nil {
		return
	}
	var b strings.Builder
	b.WriteString("ts=")
	b.WriteString(time.Now().UTC().Format("2006-01-02T15:04:05.000Z"))
	b.WriteString(" ev=")
	b.WriteString(ev)
	for i := 0; i+1 < len(kv); i += 2 {
		b.WriteByte(' ')
		b.WriteString(fmt.Sprint(kv[i]))
		b.WriteByte('=')
		b.WriteString(logValue(fmt.Sprint(kv[i+1])))
	}
	b.WriteByte('\n')
	l.mu.Lock()
	defer l.mu.Unlock()
	n, _ := l.f.WriteString(b.String())
	l.size += int64(n)
	if l.size > LogMax {
		l.cut()
	}
}

// Line writes a preformatted line (the `crd stats …` line).
func (l *Logger) Line(s string) {
	if l == nil {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	n, _ := l.f.WriteString(s + "\n")
	l.size += int64(n)
	if l.size > LogMax {
		l.cut()
	}
}

// maxLogValue caps one logged value (A11): a client-chosen tag or rule cannot make a line of megabytes.
const maxLogValue = 256

// logValue quotes a value that is empty or holds a blank, '=', '"', a byte below 0x20 or 0x7f (A11: a control byte
// from a client cannot forge a line or a field), after cutting it to maxLogValue bytes.
func logValue(s string) string {
	if len(s) > maxLogValue {
		s = TruncUTF8(s, maxLogValue) + "…"
	}
	need := s == ""
	for i := 0; i < len(s) && !need; i++ {
		c := s[i]
		need = c <= ' ' || c == '=' || c == '"' || c == 0x7f
	}
	if need {
		return strconv.Quote(s)
	}
	return s
}

func (l *Logger) allowed(ps ...string) bool {
	for _, p := range ps {
		if l.under != nil && !l.under(p) {
			return false
		}
	}
	return true
}

// cut keeps the last LogKeep bytes starting after a newline, via temp + rename.
func (l *Logger) cut() {
	if l.beneath != nil {
		l.cutBeneath()
		return
	}
	tmp := l.path + ".cut"
	if !l.allowed(l.path, tmp) {
		return
	}
	b, err := os.ReadFile(l.path)
	if err != nil {
		return
	}
	kept := CutLog(b, LogKeep)
	if !l.allowed(l.path, tmp) {
		return
	}
	_ = os.Remove(tmp)
	tf, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return
	}
	_, werr := tf.Write(kept)
	if cerr := tf.Close(); werr != nil || cerr != nil {
		_ = os.Remove(tmp)
		return
	}
	if !l.allowed(l.path, tmp) {
		return // the temp file stays where it is: removing it by path could hit the link's target
	}
	if err := os.Rename(tmp, l.path); err != nil {
		_ = os.Remove(tmp)
		return
	}
	if l.afterRename != nil {
		l.afterRename()
	}
	if !l.allowed(l.path) {
		return
	}
	// open the new file before closing the old one: a failed reopen keeps logging to the old inode instead of
	// going silent until the next start (review K-F12)
	if f, err := os.OpenFile(l.path, os.O_WRONLY|os.O_APPEND|syscall.O_NOFOLLOW, 0o600); err == nil {
		l.f.Close()
		l.f = f
		l.size = int64(len(kept))
	}
}

// CutLog returns the tail of b of at most keep bytes that starts at a line boundary.
func CutLog(b []byte, keep int64) []byte {
	if int64(len(b)) <= keep {
		return b
	}
	t := b[int64(len(b))-keep:]
	if i := bytes.IndexByte(t, '\n'); i >= 0 {
		return t[i+1:]
	}
	return nil
}

// Close closes the log.
func (l *Logger) Close() {
	if l != nil {
		l.f.Close()
	}
}
