package term

import (
	"io"
	"os"
	"path/filepath"
	"regexp"
	"syscall"
)

// The marker ~/.claude-remote/clients/<device>-<session> holds the tty of the device's client; the next attach of the
// device, over crd or over SSH, detaches that one (TmuxProbes.singleClientPreamble).

var markerRe = regexp.MustCompile(`^(/dev/pts/[0-9]+)\n?$`)

func (a *attach) markerPath() (dir, path string, ok bool) {
	dir = filepath.Join(a.h.paths.CR, "clients")
	path = filepath.Join(dir, a.g.Marker)
	return dir, path, a.h.paths.UnderRoot(dir) && a.h.paths.UnderRoot(path)
}

// detachOld detaches the client the marker names, if it is on this very session and not another device's.
func (a *attach) detachOld() {
	_, path, ok := a.markerPath()
	if !ok {
		return
	}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return
	}
	defer f.Close()
	if st, err := f.Stat(); err != nil || !st.Mode().IsRegular() {
		return
	}
	b, _ := io.ReadAll(io.LimitReader(f, 64))
	m := markerRe.FindSubmatch(b)
	if m == nil {
		return
	}
	tty := string(m[1])
	// The new client writes its own tty over this one: a client left here, because tmux did not answer in time, nobody would find again.
	for range detachTries {
		look, err := a.h.tm.TermLook()
		if err != nil {
			continue
		}
		if c, ok := look.Client(tty); !ok || c.Key != a.ses.Key || a.h.foreign(tty, a.g.Marker) || a.h.tm.DetachClient(tty) == nil {
			return
		}
	}
	a.h.log("term-marker", "conn", a.g.Conn, "why", "tmux does not answer")
}

const detachTries = 3

// writeMarker replaces the marker by rename: a link in its place is replaced, not followed. The temporary file has one
// name a marker, so a crash leaves no more than that one.
func (a *attach) writeMarker(tty string) {
	dir, path, ok := a.markerPath()
	if !ok || os.MkdirAll(dir, 0o700) != nil {
		return
	}
	tmp := filepath.Join(dir, "."+a.g.Marker+".crd")
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0o600)
	if err != nil {
		return
	}
	_, werr := f.WriteString(tty)
	if cerr := f.Close(); werr == nil && cerr == nil {
		_ = os.Rename(tmp, path)
	}
}
