// Package netadm is `crd net ...`: it pairs and revokes the devices of crd's network entry (package netin, which only
// reads) and switches the entry on and off. It runs as a short command over SSH, beside the daemon and without it.
//
// The contract, every answer and every refusal, is protocol/crp/net/admin.json; the shape of the files is
// vectors.json there. Only `on` opens the entry. A file is written whole beside the old one, synced and renamed, so a
// command killed at any point leaves the old state or the new one, and the same command again finishes the work.
package netadm

import (
	"crypto/ecdsa"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

const (
	inputWait = 10 * time.Second
	lockWait  = 5 * time.Second
	settle    = 6 * time.Second // from the end of the input to the last change
)

// begin is written before any work: without it a client may take a crash of Go (exit code 2, no answer) for a crd that has
// no `net` at all.
const begin = "CRD_NET_BEGIN\n"

// Exit codes. They are for people: a client reads the answer.
const (
	exitDone    = 0
	exitRefused = 1
	exitUsage   = 2
	exitUnknown = 3
)

// refusal says that nothing was changed, and why. device is the line of the list the client has to see.
type refusal struct {
	reason string
	device *netin.Device
}

func (r refusal) Error() string { return r.reason }

func refuse(reason string) error { return refusal{reason: reason} }

// admin is one run of one command.
type admin struct {
	cr      string // ~/.claude-remote
	touched bool   // the real files are changed or were found changed: a failure is no refusal any more
	start   time.Time

	// seams of the tests
	now      func() time.Time
	newKey   func() (*ecdsa.PrivateKey, error)
	nonce    func() string
	step     func(name string) error // before and after every change on the disk
	create   func(path string) error // before a new file
	lockWait time.Duration
	settle   time.Duration
	stdin    time.Duration
}

func newAdmin(cr string) *admin {
	return &admin{cr: cr, now: time.Now, newKey: newKey, nonce: newNonce, step: func(string) error { return nil }, create: func(string) error { return nil },
		start: time.Now(), lockWait: lockWait, settle: settle, stdin: inputWait}
}

// Run does `crd net <args>` on the directory cr (~/.claude-remote) and writes one answer.
func Run(cr string, args []string, stdin io.Reader, stdout io.Writer) int {
	return newAdmin(cr).run(args, stdin, stdout)
}

// Refuse writes the refusal of a command that cannot even begin.
func Refuse(reason string, stdout io.Writer) int {
	_, _ = io.WriteString(stdout, begin)
	return respond(stdout, nil, refuse(reason))
}

func (a *admin) run(args []string, stdin io.Reader, stdout io.Writer) int {
	_, _ = io.WriteString(stdout, begin)
	lines, err := a.guarded(args, stdin)
	var r refusal
	if err != nil && !errors.As(err, &r) {
		r = refusal{reason: "io"}
		err = r
	}
	if err != nil && a.touched {
		return write(stdout, exitUnknown, "CRD_NET unknown "+r.reason)
	}
	return respond(stdout, lines, err)
}

// guarded: a panic would end the process with code 2 and no answer, which a client reads as "this crd has no net".
func (a *admin) guarded(args []string, stdin io.Reader) (lines []string, err error) {
	defer func() {
		if p := recover(); p != nil {
			err = errors.New("panic")
		}
	}()
	return a.command(args, stdin)
}

func respond(w io.Writer, lines []string, err error) int {
	if err == nil {
		return write(w, exitDone, lines...)
	}
	var r refusal
	errors.As(err, &r)
	lines, code := []string{"CRD_NET refused " + r.reason}, exitRefused
	if r.reason == "usage" {
		code = exitUsage
	}
	if r.device != nil {
		lines = append(lines, deviceLine(*r.device))
	}
	return write(w, code, lines...)
}

func write(w io.Writer, code int, lines ...string) int {
	_, _ = io.WriteString(w, strings.Join(lines, "\n")+"\nCRD_END\n")
	return code
}

func (a *admin) command(args []string, stdin io.Reader) ([]string, error) {
	switch {
	case len(args) == 1 && args[0] == "pair":
		return a.pair(stdin)
	case len(args) == 3 && args[0] == "on":
		return a.on(args[1], args[2])
	case len(args) == 1 && args[0] == "off":
		return []string{"CRD_NET off"}, a.off()
	case len(args) == 1 && args[0] == "list":
		return a.list(), nil
	case len(args) == 3 && args[0] == "revoke":
		return a.revoke(args[1], args[2])
	case len(args) == 1 && args[0] == "reset":
		return []string{"CRD_NET reset"}, a.reset()
	}
	return nil, refuse("usage")
}

func (a *admin) pair(stdin io.Reader) ([]string, error) {
	atStart := a.pairings() // before anything that can wait
	req, err := readRequest(stdin, a.start, a.stdin)
	if err != nil {
		return nil, err
	}
	a.start = time.Now()
	unlock, err := a.lock()
	if errors.Is(err, os.ErrNotExist) {
		return nil, refuse("not-set-up")
	} else if err != nil {
		return nil, err
	}
	defer unlock()

	key, keyState := a.key()
	if keyState == missing {
		if err := a.keyLost(); err != nil {
			return nil, err
		}
		return nil, refuse("not-set-up")
	} else if err := a.noDir(keyFile, devicesFile); err != nil {
		return nil, err
	} else if keyState != ok {
		return nil, refuse("bad-key")
	}
	addr, onState := a.addr()
	if onState != ok {
		return nil, refuse("not-set-up")
	}
	text, list, state := a.devices()
	if state == bad {
		return nil, refuse("bad-list")
	}

	// Held up here, this command may be older than a revocation, even one of a device paired after its beginning. So with
	// another list or key than at the beginning it only repeats what is in force already.
	if a.pairings() != atStart &&
		!slices.ContainsFunc(list, func(d netin.Device) bool { return d.Dev == req.dev && d.Pin == req.pin }) {
		for _, d := range list {
			if d.Dev == req.dev || d.Pin == req.pin {
				return nil, refusal{"changed", &d}
			}
		}
		return nil, refuse("changed")
	}

	word, added := "paired", a.now().Unix()
	var mine *netin.Device
	for i, d := range list {
		if d.Dev == req.dev {
			mine = &list[i]
		} else if d.Pin == req.pin {
			return nil, refusal{"key-taken", &d}
		}
	}
	switch {
	case mine == nil && req.replace != "":
		return nil, refuse("changed")
	case mine == nil:
	case mine.Pin == req.pin:
		added = mine.Added
	case mine.Pin != req.replace:
		return nil, refusal{"dev-taken", mine}
	default:
		word = "replaced"
	}
	line := fmt.Sprintf("%s %s %d %s\n", req.pin, req.dev, added, req.name)
	next := append(without(text, req.dev), line...)
	// The line itself is good and unique by now, so only the size can be wrong. A list netin refuses locks everybody out.
	if _, good := netin.ParseDevices(next); !good || len(next) > maxFile {
		return nil, refuse("full")
	}
	if err := a.replace(devicesFile, text, next); err != nil {
		return nil, err
	}
	return []string{"CRD_NET " + word, "CRD_NET_PIN " + pinOf(key), "CRD_NET_ADDR " + addr}, nil
}

// pairings tells whether anybody was paired or taken off. The list alone does not: it may have been missing at the beginning
// and be missing again after a reset, and only the key shows that everything is void since.
func (a *admin) pairings() string { return a.mark(devicesFile) + a.mark(keyFile) }

// noDir: a directory in the place of a file. Nothing here deletes one, so no other advice would help.
func (a *admin) noDir(names ...string) error {
	if slices.ContainsFunc(names, func(n string) bool { return isDir(a.path(n)) }) {
		return refuse("bad-file")
	}
	return nil
}

// keyLost is the refusal when server.key is missing beside a list: there once was a key, and a new one would look like
// an attack to the devices, so it is never made silently.
func (a *admin) keyLost() error {
	if gone, err := absent(a.path(devicesFile)); err != nil {
		return err
	} else if !gone {
		return refuse("key-lost")
	}
	return nil
}

// on opens the entry. confirmed is the switch the user saw when they decided, as list shows it: with any other one there,
// somebody switched off after that, and this command is void however late it comes.
func (a *admin) on(addr, confirmed string) ([]string, error) {
	line := []byte("crd-net 1 " + addr + "\n")
	if got, good := netin.ParseOn(line); !good || got != addr {
		return nil, refuse("bad-addr")
	}
	if confirmed != noSwitch && confirmed != someSwitch && !isNonce(confirmed) {
		return nil, refuse("bad-input")
	}
	if err := a.makeDirs(); err != nil {
		return nil, err
	}
	unlock, err := a.lock()
	if err != nil {
		return nil, err
	}
	defer unlock()
	if m, _ := a.switchMark(); m != confirmed {
		return nil, refuse("changed")
	}
	if err := a.noDir(offFile, onFile, keyFile, devicesFile); err != nil {
		return nil, err
	}

	key, state := a.key()
	if state == bad {
		return nil, refuse("bad-key")
	}
	if state == missing {
		if err := a.keyLost(); err != nil {
			return nil, err
		}
	}
	if _, _, s := a.devices(); s == bad {
		return nil, refuse("bad-list")
	}
	if state == missing {
		if key, err = a.newKey(); err != nil {
			return nil, err
		}
		text, err := keyText(key)
		if err != nil {
			return nil, err
		}
		if err := a.replace(keyFile, nil, text); err != nil {
			return nil, err
		}
	}
	old, _ := netin.ReadPrivate(a.path(onFile))
	if err := a.replace(onFile, old, line); err != nil {
		return nil, err
	}
	// Last: until here crd-net.off, if there was one, held the entry closed. An off that came meanwhile has put a new one
	// there; should it come between the look and the deletion, it waits for the lock and sees that its own is gone.
	if err := a.do("open", func() error {
		if m, _ := a.switchMark(); m != confirmed {
			return refuse("changed")
		}
		if err := a.step("between the look and the deletion"); err != nil {
			return err
		}
		if err := a.inTime(); err != nil {
			return err
		}
		if confirmed == noSwitch {
			return nil
		}
		return unlink(a.path(offFile))
	}); err != nil {
		return nil, err
	}
	if err := a.syncDir(""); err != nil {
		return nil, err
	}
	return []string{"CRD_NET on", "CRD_NET_PIN " + pinOf(key), "CRD_NET_ADDR " + addr}, nil
}

// off closes at once, without waiting for anybody and whatever state the rest is in. Then it takes the lock: an `on` that
// was just opening is over by then, and only now is it certain that the switch lies there for good.
func (a *admin) off() error {
	mine, err := a.close()
	if err != nil {
		return err
	}
	unlock, err := a.lock()
	if errors.Is(err, os.ErrNotExist) {
		// Without crd/net there is no lock and nobody who has it: an `on` makes the directory first and looks at the switch after.
		return a.settleClosed(mine)
	}
	var r refusal
	if errors.As(err, &r) && r.reason == "busy" {
		return err
	} else if err != nil { // a running `on` may have got the lock before it became unusable
		return errors.Join(refuse("io"), a.settleClosed(mine))
	}
	defer unlock()
	return a.settleClosed(mine)
}

// settleClosed makes sure that the switch this command wrote lies there. That holds for good only under the lock.
func (a *admin) settleClosed(mine string) (err error) {
	for n := 0; ; n++ {
		if m, _ := a.switchMark(); m == mine {
			break
		} else if n == 100 { // every off beside this one spoils at most one look; this is a file that cannot be read
			return refuse("io")
		}
		if mine, err = a.close(); err != nil {
			return err
		}
	}
	a.sweep()
	a.touched = true
	return a.syncDir("")
}

func (a *admin) revoke(dev, pin string) ([]string, error) {
	if !fits(pin, dev, "x") {
		return nil, refuse("bad-input")
	}
	gone := []string{"CRD_NET gone"}
	unlock, err := a.lock()
	if errors.Is(err, os.ErrNotExist) {
		return gone, nil
	} else if err != nil {
		return nil, err
	}
	defer unlock()

	if err := a.noDir(devicesFile); err != nil {
		return nil, err
	}
	text, list, state := a.devices()
	if state == missing {
		return gone, nil
	} else if state == bad {
		return nil, refuse("bad-list")
	}
	found := false
	for _, d := range list {
		if (d.Dev == dev) != (d.Pin == pin) { // the dev has another key now, or the key another dev
			return nil, refusal{"changed", &d}
		}
		found = found || d.Dev == dev
	}
	if !found {
		// a revocation killed between its rename and the end is finished here
		a.touched = true
		return gone, a.syncDir(netDir)
	}
	next := without(text, dev)
	if left, good := netin.ParseDevices(next); !good || len(left) != len(list)-1 {
		return nil, refuse("bad-list")
	}
	return []string{"CRD_NET revoked"}, a.replace(devicesFile, text, next)
}

// reset switches off first, whatever the rest looks like, and deletes the list before the key: half-way there is never a
// list without its key.
func (a *admin) reset() error {
	mine, err := a.close()
	if err != nil {
		return err
	}
	unlock, err := a.lock()
	if errors.Is(err, os.ErrNotExist) {
		return a.settleClosed(mine)
	} else if err != nil {
		return err
	}
	defer unlock()
	if err := a.settleClosed(mine); err != nil {
		return err
	}
	if err := a.noDir(devicesFile, keyFile); err != nil {
		return err
	}
	for _, names := range [][]string{{devicesFile, devicesFile + tmpExt}, {keyFile, keyFile + tmpExt}} {
		for _, n := range names {
			if err := a.remove(n); err != nil {
				return err
			}
		}
		if err := a.syncDir(netDir); err != nil {
			return err
		}
	}
	return nil
}

// list takes no lock and creates nothing, so it answers on a full disk too. Every file is read whole or not at all.
func (a *admin) list() []string {
	key, keyState := a.key()
	addr, onState := a.addr()
	_, devs, devState := a.devices()
	mark, off := a.switchMark()
	crdOff := a.switchOff("crd.off")
	dirState := ok
	if err := netin.CheckDirs(a.cr); err != nil && !errors.Is(err, os.ErrNotExist) {
		dirState = bad
	}

	// the order of netin's readGate
	why := ""
	switch {
	case off == "present":
		why = offFile
	case off != "absent" || crdOff == "error":
		why = "switch-error"
	case onState != ok:
		why = onFile
	case dirState != ok:
		why = "bad-dir"
	case keyState != ok:
		why = "server.key"
	case devState != ok:
		why = "devices"
	case len(devs) == 0:
		why = "no-devices"
	case crdOff == "present":
		why = "crd.off"
	}
	entry, pin := "ready", "-"
	if why != "" {
		entry = "closed " + why
	}
	if keyState == ok {
		pin = pinOf(key)
	}
	if onState != ok {
		addr = "-"
	}
	lines := []string{"CRD_NET listed", "CRD_NET_PIN " + pin, "CRD_NET_ADDR " + addr, "CRD_NET_SWITCH " + mark, "CRD_NET_ENTRY " + entry,
		fmt.Sprintf("CRD_NET_FILES on=%s off=%s crd-off=%s dir=%s key=%s devices=%s", onState, off, crdOff, dirState, keyState, devState)}
	for _, d := range devs {
		lines = append(lines, deviceLine(d))
	}
	return lines
}

func (a *admin) switchOff(name string) string {
	switch gone, err := absent(a.path(name)); {
	case err != nil:
		return "error"
	case gone:
		return "absent"
	}
	return "present"
}

func deviceLine(d netin.Device) string {
	return "CRD_NET_DEVICE " + d.Pin + " " + d.Dev + " " + strconv.FormatInt(d.Added, 10) + " " + shown(d.Name)
}

func (a *admin) path(name string) string { return filepath.Join(a.cr, name) }
