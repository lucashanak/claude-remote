package daemon

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// ErrOutsideRoot is OpenBeneath's answer in test mode for a path that is not strictly below the test root.
var ErrOutsideRoot = errors.New("path is not below the test root")

// beneathFlags are added to every open of OpenBeneath: a final link is never followed (ELOOP), the open of a FIFO
// or a device never blocks, and the descriptor never reaches a child.
const beneathFlags = syscall.O_NOFOLLOW | syscall.O_NONBLOCK | syscall.O_CLOEXEC

// OpenBeneath opens path like os.OpenFile(path, flag|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC, perm): never through a final
// link, never blocking on a FIFO. It is the one opener of the files the daemon and the streams read or write by
// path (log, lock, ev sources, events.rotated, transcripts).
//
// In test mode (p.Test) the directory part is resolved inside an os.Root on p.Root, so no link on the way and no
// directory swapped for a link while the open runs can lead it out of the root (the TOCTOU of a check-then-open);
// links that stay inside the root are followed there like in production. The last component is opened with
// openat(2) on that directory with the flags above: os.Root itself follows a final link inside the root even with
// O_NOFOLLOW (os/root_unix.go), so it never opens the last component. A path that is not absolute or not strictly
// below p.Root is ErrOutsideRoot; nothing is opened.
//
// In production the path is opened as it is, with the same flags (the unit's home has no root to stay in).
//
// Regular files ignore O_NONBLOCK for reads and writes. A caller that needs only regular files checks f.Stat().
func OpenBeneath(p Paths, path string, flag int, perm os.FileMode) (*os.File, error) {
	if !p.Test {
		return os.OpenFile(path, flag|beneathFlags, perm)
	}
	clean := filepath.Clean(path)
	rel, err := filepath.Rel(p.Root, clean)
	if !filepath.IsAbs(path) || p.Root == "" || err != nil || rel == "." || rel == ".." || strings.HasPrefix(rel, "../") {
		return nil, &os.PathError{Op: "open", Path: path, Err: ErrOutsideRoot}
	}
	root, err := os.OpenRoot(p.Root)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	d, err := root.Open(filepath.Dir(rel))
	if err != nil {
		return nil, err
	}
	defer d.Close()
	fd, err := openat(d, filepath.Base(rel), flag|beneathFlags, perm)
	if err != nil {
		return nil, &os.PathError{Op: "openat", Path: path, Err: err}
	}
	return os.NewFile(uintptr(fd), clean), nil
}

// openat opens name relative to the open directory d (EINTR retried like os.OpenFile does).
func openat(d *os.File, name string, flag int, perm os.FileMode) (int, error) {
	rc, err := d.SyscallConn()
	if err != nil {
		return -1, err
	}
	fd := -1
	var oerr error
	cerr := rc.Control(func(dfd uintptr) {
		for {
			fd, oerr = syscall.Openat(int(dfd), name, flag, uint32(perm.Perm()))
			if oerr != syscall.EINTR {
				return
			}
		}
	})
	if cerr != nil {
		return -1, cerr
	}
	return fd, oerr
}
