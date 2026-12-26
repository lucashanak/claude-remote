package tmuxgate

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"syscall"
)

// The calls of term.pty (batch B7). Like those of input.go each builds its whole argv from checked parts. Typed text
// goes only through stdin; a key goes by its name, and package term takes names from a fixed table only.
//
// A control client (-C) stays forbidden: its start crashed the tmux servers 3.5a and 3.3a, and with them every session.

// ErrTimeout: tmux did not answer within CallTimeout. What the call asked for may still happen.
var ErrTimeout = errors.New("tmux did not answer")

// SessionKey is a session whatever its name is now: the server and tmux's session id.
type SessionKey struct {
	Pid   int64  // of the server
	Start string // of the server, seconds
	ID    string // $N
}

// TermSession is what a session is when a terminal is opened on it.
type TermSession struct {
	Key             SessionKey
	Created         string
	Version         string
	Pane            string
	Passthrough     string // allow-passthrough of the active pane
	DetachOnDestroy string
	Mouse           string // see TermLook
}

// TermClient is an attached client and what it shows.
type TermClient struct {
	TTY              string
	Pid              int64
	Key              SessionKey
	Created          string
	Pane             string // the active one
	Passthrough      string
	Dead, Off, Sync  bool
	Mode             string // "" = none
	Cols, Rows       int
	WinCols, WinRows int
	OffX, OffY       int
	Zoomed           bool
	StatusRows       int
	StatusTop        bool
	Panes            [][4]int // left, top, right, bottom in the window
}

// TermLook is one look at the server.
type TermLook struct {
	Clients []TermClient
	Mouse   string // the bindings of the mouse in the tables root, copy-mode and copy-mode-vi, one a line
}

// Client finds the client on tty.
func (l TermLook) Client(tty string) (TermClient, bool) {
	i := slices.IndexFunc(l.Clients, func(c TermClient) bool { return c.TTY == tty })
	if i < 0 {
		return TermClient{}, false
	}
	return l.Clients[i], true
}

const (
	termSessionFormat = "S:#{pid}:#{start_time}:#{session_id}:#{session_created}:#{version}:#{pane_id}:#{allow-passthrough}:#{detach-on-destroy}:#{session_name}"
	termClientFormat  = "C:#{client_tty}:#{client_pid}:#{pid}:#{start_time}:#{session_id}:#{session_created}:#{pane_id}:#{allow-passthrough}:" +
		"#{pane_dead}:#{pane_input_off}:#{pane_synchronized}:#{pane_mode}:#{client_width}:#{client_height}:#{window_width}:#{window_height}:" +
		"#{window_offset_x}:#{window_offset_y}:#{window_zoomed_flag}:#{status}:#{status-position}:#{P:#{pane_left} #{pane_top} #{pane_right} #{pane_bottom};}"
)

func mouseKeyArgs() (a []string) {
	for _, table := range []string{"root", "copy-mode", "copy-mode-vi"} {
		a = append(a, ";", "list-keys", "-T", table)
	}
	return a
}

var mouseKeyRe = regexp.MustCompile(`Mouse|Wheel|Click`)

// mouseBindings keeps the bindings of the mouse; the columns of list-keys depend on the widest key, so they go.
func mouseBindings(lines []string) string {
	var out []string
	for _, l := range lines {
		rest, ok := strings.CutPrefix(l, "bind-key")
		if !ok {
			continue
		}
		before, rest, ok := strings.Cut(rest, "-T ")
		if !ok {
			continue
		}
		table, rest, _ := strings.Cut(rest, " ")
		key, cmd, _ := strings.Cut(strings.TrimLeft(rest, " "), " ")
		if mouseKeyRe.MatchString(key) {
			out = append(out, strings.TrimSpace(strings.TrimSpace(before)+" "+table+" "+key+" "+strings.TrimLeft(cmd, " ")))
		}
	}
	return strings.Join(out, "\n") + "\n"
}

func num(s string) int { n, _ := strconv.Atoi(s); return n } // tmux prints an unset value as ""

func (g *Gate) lines(args ...string) ([]string, error) {
	out, err := g.start(nil, utf8Env, args)
	return strings.Split(string(out), "\n"), err
}

// TermSession finds the session named exactly sid; ok=false when there is none. The name is never a tmux target here.
func (g *Gate) TermSession(sid string) (s TermSession, ok bool, err error) {
	ls, err := g.lines(append([]string{"list-sessions", "-F", termSessionFormat}, mouseKeyArgs()...)...)
	if err != nil {
		return s, false, err
	}
	for _, l := range ls {
		f := strings.SplitN(l, ":", 10)
		if len(f) != 10 || f[0] != "S" || f[9] != sid {
			continue
		}
		pid, err := strconv.ParseInt(f[1], 10, 64)
		if err != nil || !paneRe.MatchString(f[6]) {
			return s, false, errors.New("list-sessions: unexpected record")
		}
		return TermSession{Key: SessionKey{pid, f[2], f[3]}, Created: f[4], Version: f[5], Pane: f[6], Passthrough: f[7],
			DetachOnDestroy: f[8], Mouse: mouseBindings(ls)}, true, nil
	}
	return s, false, nil
}

// TermAlive says whether the session key exists, and whether the server is still that of key.
func (g *Gate) TermAlive(key SessionKey) (session, server bool, err error) {
	ls, err := g.lines("list-sessions", "-F", "#{pid}:#{start_time}:#{session_id}")
	if err != nil {
		if err != ErrTimeout && StartTime(key.Pid) == "" {
			return false, true, nil // the server is gone, and its sessions with it
		}
		return false, false, err
	}
	srv := fmt.Sprintf("%d:%s:", key.Pid, key.Start)
	return slices.Contains(ls, srv+key.ID), strings.HasPrefix(ls[0], srv), nil
}

// TermLook looks at every client.
func (g *Gate) TermLook() (look TermLook, err error) {
	ls, err := g.lines(append([]string{"list-clients", "-F", termClientFormat}, mouseKeyArgs()...)...)
	if err != nil {
		return look, err
	}
	for _, l := range ls {
		f := strings.Split(l, ":")
		if len(f) != 23 || f[0] != "C" {
			continue
		}
		c := TermClient{TTY: f[1], Pid: int64(num(f[2])), Key: SessionKey{int64(num(f[3])), f[4], f[5]}, Created: f[6], Pane: f[7],
			Passthrough: f[8], Dead: num(f[9]) != 0, Off: num(f[10]) != 0, Sync: num(f[11]) != 0, Mode: f[12], Cols: num(f[13]),
			Rows: num(f[14]), WinCols: num(f[15]), WinRows: num(f[16]), OffX: num(f[17]), OffY: num(f[18]), Zoomed: num(f[19]) != 0,
			StatusRows: num(f[20]), StatusTop: f[21] == "top"}
		if f[20] == "on" {
			c.StatusRows = 1
		}
		for _, p := range strings.Split(f[22], ";") {
			var r [4]int
			if n, _ := fmt.Sscan(p, &r[0], &r[1], &r[2], &r[3]); n == 4 {
				c.Panes = append(c.Panes, r)
			}
		}
		look.Clients = append(look.Clients, c)
	}
	look.Mouse = mouseBindings(ls)
	return look, nil
}

// TermWrite is one batch: text first, then keys by name.
type TermWrite struct {
	Pane  string
	Buf   string // for the text
	Text  []byte
	Paste bool // bracketed
	Keys  []string
}

// MaxTermKeys is the most keys of one TermWrite: the argv stays far below the 16 KiB tmux takes in one message.
const MaxTermKeys = 256

var termKeyRe = regexp.MustCompile(`^(?:[CMS]-)*(?:[a-z]|[A-Z][A-Za-z]*[0-9]*|[\\\]^_])$`)

var errTermWrite = errors.New("bad terminal write")

// termGuard holds when keys may go into the pane; asked in the same tmux command as the write.
const termGuard = "#{&&:#{==:#{pane_in_mode}#{pane_dead}#{pane_input_off}#{pane_synchronized}#{pane_active},00001},#{==:#{allow-passthrough},off}}"

// TermWrite writes w. wrote=false: tmux says that the pane was not ready and nothing went in. An error: the write may
// have happened, whole or in part.
func (g *Gate) TermWrite(w TermWrite) (wrote bool, err error) {
	if !paneRe.MatchString(w.Pane) || (len(w.Text) == 0 && len(w.Keys) == 0) || (len(w.Text) > 0 && !bufRe.MatchString(w.Buf)) ||
		len(w.Keys) > MaxTermKeys || slices.ContainsFunc(w.Keys, func(k string) bool { return !termKeyRe.MatchString(k) }) {
		return false, errTermWrite
	}
	cmd := ""
	if len(w.Text) > 0 {
		p := ""
		if w.Paste {
			p = "-p "
		}
		cmd = "load-buffer -b " + w.Buf + " - ; paste-buffer " + p + "-r -d -b " + w.Buf + " -t " + w.Pane + " ; "
	}
	if len(w.Keys) > 0 {
		cmd += "send-keys -t " + w.Pane + " '" + strings.Join(w.Keys, "' '") + "' ; "
	}
	out, err := g.start(bytes.NewReader(w.Text), utf8Env, []string{"if-shell", "-F", "-t", w.Pane, termGuard,
		cmd + "display-message -p -t " + w.Pane + " 'W#{pane_in_mode}:#{pane_dead}:#{pane_input_off}'", "display-message -p R"})
	switch {
	case err != nil:
		return false, err
	case string(out) == "W0:0:0\n":
		return true, nil
	case string(out) == "R\n":
		return false, nil
	}
	return false, errors.New("the pane changed during the write")
}

// IgnoreSize switches whether the client on tty has a say in the size of the window.
func (g *Gate) IgnoreSize(tty string, on bool) error {
	f := "!ignore-size"
	if on {
		f = "ignore-size"
	}
	_, err := g.Run("refresh-client", "-t", tty, "-f", f)
	return err
}

// DetachClient detaches the client on tty, no other.
func (g *Gate) DetachClient(tty string) error {
	if !ttyRe.MatchString(tty) {
		return errors.New("not a client tty")
	}
	_, err := g.start(nil, utf8Env, []string{"detach-client", "-t", tty})
	return err
}

// Attached is a running tmux client of crd's.
type Attached struct{ cmd *exec.Cmd }

var sessionIDRe = regexp.MustCompile(`^\$[0-9]+$`)

// Attach starts a client of the session id ($N) on the terminal pts. -T sync makes tmux mark where a whole image
// begins and ends; without -E the attach would remove SSH_AUTH_SOCK from the session. The client ends when the other side
// of pts is closed, also when crd is killed; Pdeathsig would bind it to a thread of crd.
func (g *Gate) Attach(id string, pts *os.File, ignoreSize bool) (*Attached, error) {
	if !sessionIDRe.MatchString(id) {
		return nil, errors.New("not a session id")
	}
	if g.Allowed != nil && !g.Allowed(g.Sock) {
		return nil, errors.New("guarded socket outside the allowed root")
	}
	bin, err := binary()
	if err != nil {
		return nil, err
	}
	argv := []string{"-N", "-T", "sync", "-S", g.Sock, "attach-session", "-E", "-t", id}
	if ignoreSize {
		argv = append(argv, "-f", "ignore-size")
	}
	cmd := exec.Command(bin, argv...)
	cmd.Env = append(childEnv(), "TERM=xterm-256color", utf8Env[0])
	cmd.Stdin, cmd.Stdout, cmd.Stderr = pts, pts, pts
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true, Setctty: true}
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	return &Attached{cmd}, nil
}

// Pid of the client.
func (a *Attached) Pid() int64 { return int64(a.cmd.Process.Pid) }

// Winch makes tmux draw the whole screen again.
func (a *Attached) Winch() error { return a.cmd.Process.Signal(syscall.SIGWINCH) }

// Wait reaps the client.
func (a *Attached) Wait() { _ = a.cmd.Wait() }

func timedOut(ctx context.Context, err error) error {
	if err != nil && ctx.Err() != nil {
		return ErrTimeout
	}
	return err
}
