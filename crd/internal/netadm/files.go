package netadm

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

const (
	onFile      = "crd-net.on"
	offFile     = "crd-net.off"
	netDir      = "crd/net"
	keyFile     = "crd/net/server.key"
	devicesFile = "crd/net/devices"
	lockFile    = "crd/net/lock"
	tmpExt      = ".tmp" // written only under the lock, so one name is enough and nothing piles up

	maxFile = 64 << 10 // netin reads no more
)

// What a file is good for.
const (
	ok      = "ok"
	missing = "missing"
	bad     = "bad"
)

func stateOf(err error, good bool) string {
	switch {
	case errors.Is(err, syscall.ENOENT):
		return missing
	case err != nil || !good:
		return bad
	}
	return ok
}

func (a *admin) addr() (string, string) {
	b, err := netin.ReadPrivate(a.path(onFile))
	addr, good := netin.ParseOn(b)
	return addr, stateOf(err, good)
}

func (a *admin) key() (*ecdsa.PrivateKey, string) {
	b, err := a.readNet(keyFile)
	k, good := netin.ParseKey(b)
	return k, stateOf(err, good)
}

func (a *admin) devices() ([]byte, []netin.Device, string) {
	b, err := a.readNet(devicesFile)
	list, good := netin.ParseDevices(b)
	return b, list, stateOf(err, good)
}

// readNet reads a file of crd/net; what lies in a directory others can write to says nothing.
func (a *admin) readNet(name string) ([]byte, error) {
	if err := netin.CheckDirs(a.cr); err != nil {
		return nil, err
	}
	return netin.ReadPrivate(a.path(name))
}

// without is the list without the line of dev; comments and the other lines stay as they are.
func without(text []byte, dev string) []byte {
	var out []byte
	for line := range bytes.Lines(text) {
		if f := strings.SplitN(string(line), " ", 3); line[0] != '#' && len(f) == 3 && f[1] == dev {
			continue
		}
		out = append(out, line...)
	}
	if len(out) > 0 && out[len(out)-1] != '\n' {
		out = append(out, '\n')
	}
	return out
}

func isDir(path string) bool {
	st, err := os.Lstat(path)
	return err == nil && st.IsDir()
}

func newKey() (*ecdsa.PrivateKey, error) { return ecdsa.GenerateKey(elliptic.P256(), rand.Reader) }

func keyText(k *ecdsa.PrivateKey) ([]byte, error) {
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		return nil, err
	}
	return pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}), nil
}

// pinOf is the pin of a P-256 key; the key was checked when it was read or made.
func pinOf(k *ecdsa.PrivateKey) string {
	spki, err := x509.MarshalPKIXPublicKey(&k.PublicKey)
	if err != nil {
		return "-"
	}
	pin, _ := netin.PinOf(spki)
	return pin
}

// absent: only ENOENT says so. A dangling link is there.
func absent(path string) (bool, error) {
	_, err := os.Lstat(path)
	if errors.Is(err, syscall.ENOENT) {
		return true, nil
	}
	return false, err
}

// do is one change on the disk. The tests stop or fail it on either side.
func (a *admin) do(name string, f func() error) error {
	if err := a.step("before " + name); err != nil {
		return err
	}
	if err := f(); err != nil {
		return err
	}
	return a.step("after " + name)
}

// replace writes a file whole: beside the old one, synced, renamed over it, the directory synced. When the text is there
// already, only the directory is synced: a command killed after its rename is finished by the next one.
func (a *admin) replace(name string, old, text []byte) error {
	dir := ""
	if strings.HasPrefix(name, netDir+"/") {
		dir = netDir
	}
	if old != nil && bytes.Equal(old, text) {
		a.touched = true // it is in force; only the disk is not certain
		return a.syncDir(dir)
	}
	tmp := name + tmpExt
	if err := a.do("clear "+tmp, func() error { return unlink(a.path(tmp)) }); err != nil {
		return err
	}
	renamed := false
	defer func() {
		if !renamed { // it may hold a new key
			_ = unlink(a.path(tmp))
		}
	}()
	if err := a.do("write "+tmp, func() error { return a.writeNew(a.path(tmp), text) }); err != nil {
		return err
	}
	if err := a.sync(tmp); err != nil {
		return err
	}
	if err := a.do("rename "+name, func() error {
		if err := a.inTime(); err != nil {
			return err
		}
		if err := os.Rename(a.path(tmp), a.path(name)); err != nil {
			return err
		}
		renamed, a.touched = true, true
		return nil
	}); err != nil {
		return err
	}
	return a.syncDir(dir)
}

// createNew never follows a link: O_EXCL refuses whatever has the name.
func (a *admin) createNew(path string) (*os.File, error) {
	if err := a.create(path); err != nil {
		return nil, err
	}
	return os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_CLOEXEC, 0o600)
}

func (a *admin) writeNew(path string, text []byte) error {
	f, err := a.createNew(path)
	if err != nil {
		return err
	}
	_, err = f.Write(text)
	return errors.Join(err, f.Chmod(0o600), f.Close()) // Chmod: the umask may have taken our own rights
}

// inTime: a command that was held up for long must not undo what the user did meanwhile. Asked right before each change.
func (a *admin) inTime() error {
	if time.Since(a.start) > a.settle {
		return refuse("busy")
	}
	return nil
}

func (a *admin) remove(name string) error {
	return a.do("remove "+name, func() error {
		if err := a.inTime(); err != nil {
			return err
		}
		if err := unlink(a.path(name)); err != nil {
			return err
		}
		a.touched = true
		return nil
	})
}

// unlink removes one name, never what a link points to and never a directory. Gone already is fine.
func unlink(path string) error {
	if err := syscall.Unlink(path); err != nil && !errors.Is(err, syscall.ENOENT) {
		return err
	}
	return nil
}

func (a *admin) syncDir(dir string) error { return a.sync(dir + "/") }

func (a *admin) sync(name string) error {
	return a.do("sync "+name, func() error {
		f, err := os.Open(a.path(name))
		if err != nil {
			return err
		}
		return errors.Join(f.Sync(), f.Close())
	})
}

// makeDirs creates crd and crd/net. The parent is synced even when they are there: the one who made them may have died.
func (a *admin) makeDirs() error {
	for _, d := range [][2]string{{"crd", ""}, {netDir, "crd"}} {
		if err := a.do("mkdir "+d[0], func() error {
			if err := os.Mkdir(a.path(d[0]), 0o700); err != nil && !errors.Is(err, os.ErrExist) {
				return err
			}
			return nil
		}); err != nil {
			return err
		}
		if err := a.checkDirs(); err != nil && !errors.Is(err, syscall.ENOENT) {
			return err
		}
		if err := a.syncDir(d[1]); err != nil {
			return err
		}
	}
	return nil
}

// checkDirs keeps ENOENT apart: there is nothing yet.
func (a *admin) checkDirs() error {
	if err := netin.CheckDirs(a.cr); err == nil || errors.Is(err, syscall.ENOENT) {
		return err
	}
	return refuse("bad-dir")
}

// lock keeps the commands apart: two pairings at once must both be on the list. ErrNotExist = crd/net is not there. No
// command deletes the file, or two could hold two locks. When somebody else did while this one waited, the lock it got is
// worth nothing, and it takes the one that lies there now.
func (a *admin) lock() (unlock func(), err error) {
	if err := a.checkDirs(); err != nil {
		return nil, err
	}
	for end := time.Now().Add(a.lockWait); ; {
		f, err := a.lockUntil(end)
		if err != nil {
			return nil, err
		}
		mine, err := f.Stat()
		there, err2 := os.Lstat(a.path(lockFile))
		if err == nil && err2 == nil && os.SameFile(mine, there) {
			return func() { _ = f.Close() }, nil
		}
		_ = f.Close()
		if time.Now().After(end) {
			return nil, refuse("busy")
		}
	}
}

// lockUntil locks the file that has the name when it begins.
func (a *admin) lockUntil(end time.Time) (*os.File, error) {
	f, err := os.OpenFile(a.path(lockFile), os.O_RDONLY|os.O_CREATE|syscall.O_NOFOLLOW|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0o600)
	if errors.Is(err, os.ErrNotExist) { // the directory went away; for the callers as if it had never been
		return nil, err
	} else if err != nil {
		return nil, refuse("io")
	}
	for ; ; time.Sleep(20 * time.Millisecond) {
		err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
		if err == nil {
			return f, nil
		}
		if !errors.Is(err, syscall.EWOULDBLOCK) && !errors.Is(err, syscall.EINTR) || time.Now().After(end) {
			_ = f.Close()
			if errors.Is(err, syscall.EWOULDBLOCK) {
				return nil, refuse("busy")
			}
			return nil, refuse("io")
		}
	}
}

// mark tells one file from any other that ever takes its name.
func (a *admin) mark(name string) string {
	st, err := os.Lstat(a.path(name))
	if err != nil {
		return err.Error()
	}
	var ino uint64
	var ctim syscall.Timespec
	if sys, ok := st.Sys().(*syscall.Stat_t); ok {
		ino, ctim = sys.Ino, sys.Ctim
	}
	b, _ := netin.ReadPrivate(a.path(name)) // an inode number may come again
	return fmt.Sprintf("%d %d.%d %s", ino, ctim.Sec, ctim.Nsec, b)
}

// The switch crd-net.off. `on` runs under the lock, `off` must work at once whatever the others do. So every off puts a
// new file with a new nonce there, and `on` deletes only the one the user saw when they decided. list shows them the
// nonce, or one of these:
const (
	noSwitch   = "-"
	someSwitch = "?" // cannot be read, or is none of ours
)

func newNonce() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func isNonce(s string) bool {
	return len(s) == 16 && strings.Trim(s, "0123456789abcdef") == ""
}

// switchMark is the mark of the switch and its state for CRD_NET_FILES, both from one look.
func (a *admin) switchMark() (mark, state string) {
	if state = a.switchOff(offFile); state == "absent" {
		return noSwitch, state
	}
	b, err := netin.ReadPrivate(a.path(offFile))
	if errors.Is(err, syscall.ENOENT) { // deleted just now
		return noSwitch, "absent"
	}
	if s, whole := strings.CutSuffix(string(b), "\n"); err == nil && whole && isNonce(s) {
		return s, state
	}
	return someSwitch, state
}

// close puts a new switch there and returns its mark.
func (a *admin) close() (mark string, err error) {
	mark = a.nonce()
	tmp := offFile + "." + mark + tmpExt // its own name: two offs may run at once
	err = a.do("switch "+offFile, func() error {
		err := a.writeNew(a.path(tmp), []byte(mark+"\n"))
		if err == nil {
			err = os.Rename(a.path(tmp), a.path(offFile))
		}
		if err != nil {
			_ = unlink(a.path(tmp))
			mark = someSwitch
			err = a.closeWithout(err)
		}
		a.touched = a.touched || err == nil
		return err
	})
	return mark, err
}

// closeWithout closes when no new switch can be written (why: a full disk, no inodes, a directory in its place). What is left
// there is someSwitch, so an `on` that names a nonce or noSwitch is void.
func (a *admin) closeWithout(why error) error {
	switch m, _ := a.switchMark(); m {
	case someSwitch:
		return nil
	case noSwitch:
		f, err := a.createNew(a.path(offFile))
		if err == nil {
			return f.Close()
		} else if errors.Is(err, os.ErrExist) { // another off
			return a.closeWithout(why)
		}
		if isDir(a.path(onFile)) {
			err = syscall.ENOENT // no address either
		} else {
			err = os.Rename(a.path(onFile), a.path(offFile)) // needs no space; the address is lost
		}
		if errors.Is(err, syscall.ENOENT) { // closed, but an `on` that waits would find what the user saw: not certain
			a.touched = true
			return why
		}
		return err
	}
	if err := a.step("between the look and the emptying"); err != nil {
		return err
	}
	f, err := os.OpenFile(a.path(offFile), os.O_WRONLY|os.O_TRUNC|syscall.O_NOFOLLOW|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if errors.Is(err, syscall.ENOENT) { // an `on` has just deleted it
		return a.closeWithout(why)
	} else if err != nil {
		a.touched = true // closed as well, and not certain
		return err
	}
	return f.Close()
}

// sweep removes what a killed off left behind; a young one may still be at work.
func (a *admin) sweep() {
	names, _ := filepath.Glob(a.path(offFile + ".*" + tmpExt))
	for _, n := range names {
		if st, err := os.Lstat(n); err == nil && time.Since(st.ModTime()) > time.Minute {
			_ = unlink(n)
		}
	}
}
