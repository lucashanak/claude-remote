package tmuxgate

import (
	"bytes"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
)

// The calls of in.once (batch B6, R4 and R7). Each builds its whole argv from checked parts: a pane id, a buffer name
// of crd's own and nothing else. The text of a message goes only through stdin, so it never meets an argv rule, never
// shows in /proc/*/cmdline and is in no error of this package.

// Key is a key crd may press. There is no other way to send a key.
type Key int

const (
	KeyEnter Key = iota + 1
	KeyEscape
)

func (k Key) name() string {
	switch k {
	case KeyEnter:
		return "Enter"
	case KeyEscape:
		return "Escape"
	}
	return ""
}

// BufPrefix starts the name of every buffer crd loads.
const BufPrefix = "crp-in-"

var (
	paneRe = regexp.MustCompile(`^%[0-9]+$`)
	bufRe  = regexp.MustCompile(`^` + BufPrefix + `[0-9a-f]{16}$`)
)

var (
	errPane = errors.New("not a pane id")
	errBuf  = errors.New("not a crp-in buffer name")
	errKey  = errors.New("key not allowed")
)

// utf8Env makes the tmux client treat its output as UTF-8 whatever the unit's environment says: without it a client
// replaces every non-ASCII byte of a session name by '_'.
var utf8Env = []string{"LC_ALL=C.UTF-8"}

// LoadArgs, PasteArgs and KeyArgs are the argv of the writing calls after the global flags (golden vectors 46, 50).
func LoadArgs(buf string) []string { return []string{"load-buffer", "-b", buf, "-"} }

// PasteArgs: -p brackets the paste, -r keeps newlines, -d deletes the buffer.
func PasteArgs(buf, pane string) []string {
	return []string{"paste-buffer", "-p", "-r", "-d", "-b", buf, "-t", pane}
}

// KeyArgs is one named key.
func KeyArgs(pane string, k Key) []string { return []string{"send-keys", "-t", pane, k.name()} }

// Load puts text into the buffer buf.
func (g *Gate) Load(buf string, text []byte) error {
	if !bufRe.MatchString(buf) {
		return errBuf
	}
	_, err := g.start(bytes.NewReader(text), utf8Env, LoadArgs(buf))
	return err
}

// Paste writes buf into pane as one bracketed paste and deletes it.
func (g *Gate) Paste(buf, pane string) error {
	if !bufRe.MatchString(buf) {
		return errBuf
	}
	if !paneRe.MatchString(pane) {
		return errPane
	}
	_, err := g.start(nil, utf8Env, PasteArgs(buf, pane))
	return err
}

// SendKey presses k in pane.
func (g *Gate) SendKey(pane string, k Key) error {
	if !paneRe.MatchString(pane) {
		return errPane
	}
	if k.name() == "" {
		return errKey
	}
	_, err := g.start(nil, utf8Env, KeyArgs(pane, k))
	return err
}

// CancelMode ends copy-mode or view-mode of pane (rc 1 when the pane is in no mode).
func (g *Gate) CancelMode(pane string) error {
	if !paneRe.MatchString(pane) {
		return errPane
	}
	_, err := g.start(nil, utf8Env, []string{"send-keys", "-t", pane, "-X", "cancel"})
	return err
}

// DeleteBuffer removes a buffer of crd's.
func (g *Gate) DeleteBuffer(buf string) error {
	if !strings.HasPrefix(buf, BufPrefix) {
		return errBuf
	}
	_, err := g.start(nil, utf8Env, []string{"delete-buffer", "-b", buf})
	return err
}

// Buffers lists the buffers named crp-in-*.
func (g *Gate) Buffers() ([]string, error) {
	out, err := g.start(nil, utf8Env, []string{"list-buffers", "-F", "#{buffer_name}"})
	if err != nil {
		return nil, err
	}
	var bufs []string
	for _, l := range strings.Split(string(out), "\n") {
		if strings.HasPrefix(l, BufPrefix) {
			bufs = append(bufs, l)
		}
	}
	return bufs, nil
}

// PaneRef is a pane and the process tmux started in it.
type PaneRef struct {
	ID      string
	Pid     int64
	Session SessionKey
}

// FirstPane is the first pane of the session named exactly sid, the one its claude runs in (a split, another window or
// a teammate's pane comes later); ok=false when there is no such session. The listing is of all panes: a session that
// is gone is then an answer, not an error, and the name is never parsed as a tmux target.
func (g *Gate) FirstPane(sid string) (p PaneRef, ok bool, err error) {
	out, err := g.start(nil, utf8Env, []string{"list-panes", "-a", "-F", "#{pane_id}:#{pane_pid}:#{pid}:#{start_time}:#{session_id}:#{session_name}"})
	if err != nil {
		return PaneRef{}, false, err
	}
	for _, l := range strings.Split(string(out), "\n") {
		f := strings.SplitN(l, ":", 6)
		if len(f) != 6 || f[5] != sid {
			continue
		}
		pid, err := strconv.ParseInt(f[1], 10, 64)
		if err != nil || !paneRe.MatchString(f[0]) {
			return PaneRef{}, false, errors.New("list-panes: unexpected record")
		}
		return PaneRef{ID: f[0], Pid: pid, Session: SessionKey{int64(num(f[2])), f[3], f[4]}}, true, nil
	}
	return PaneRef{}, false, nil
}

// Screen is one look at a pane.
type Screen struct {
	Modes      int    // modes on the pane, 0 = none
	Mode       string // the top one: copy-mode, view-mode, tree-mode, …
	Blocked    bool   // the pane is dead, takes no input, or repeats its keys into other panes
	CurX, CurY int
	Rows       string // capture-pane -p -e: the visible rows with their SGR attributes
}

const screenFormat = "#{pane_in_mode}:#{pane_dead}:#{pane_input_off}:#{pane_synchronized}:#{cursor_x}:#{cursor_y}:#{pane_mode}"

// Look reads the state and the visible rows of pane in one tmux command list, so the two belong together.
func (g *Gate) Look(pane string) (Screen, error) {
	if !paneRe.MatchString(pane) {
		return Screen{}, errPane
	}
	out, err := g.start(nil, utf8Env, []string{"display-message", "-p", "-t", pane, screenFormat, ";",
		"capture-pane", "-p", "-e", "-t", pane})
	if err != nil {
		return Screen{}, err
	}
	return ParseLook(string(out))
}

// ParseLook reads the output of Look: the state in the first line, then the rows (the recorded screens of the tests
// have the same form).
func ParseLook(out string) (Screen, error) {
	head, rows, _ := strings.Cut(out, "\n")
	f := strings.SplitN(head, ":", 7)
	if len(f) != 7 {
		return Screen{}, fmt.Errorf("pane state has %d fields", len(f))
	}
	n := func(s string) int { v, _ := strconv.Atoi(s); return v } // tmux prints an unset flag as ""
	return Screen{Modes: n(f[0]), Mode: f[6], Blocked: n(f[1]) != 0 || n(f[2]) != 0 || n(f[3]) != 0,
		CurX: n(f[4]), CurY: n(f[5]), Rows: rows}, nil
}
