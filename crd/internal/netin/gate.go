package netin

import (
	"bytes"
	"crypto/ecdsa"
	"errors"
	"path/filepath"
	"syscall"
)

// Why the entry is closed (Status.Why and the log).
const (
	whyStart     = "starting"
	whyNetOff    = "crd-net.off"
	whyOff       = "crd.off"
	whySwitch    = "switch-error" // a switch-off file whose absence is not certain
	whyOn        = "crd-net.on"
	whyDir       = "bad-dir"
	whyKey       = "server.key"
	whyDevices   = "devices"
	whyNoDevices = "no-devices"
	whyListen    = "listen"
	whyChanged   = "changed" // another address or key: closed and opened again
	whyPanic     = "panic"
	whyStopped   = "stopped"
)

// gate is what the files said in one turn of the watcher. The entry is open only when why is empty.
type gate struct {
	why     string
	addr    string
	keyPEM  []byte
	key     *ecdsa.PrivateKey
	devices map[string]string // pin -> dev
}

// soft: everything but crd.off is in order, so the daemon may still say BYE E_OFF.
func (g gate) soft() bool { return g.why == whyOff }

// readGate reads all files, every time: contents, not mtimes. Any doubt closes.
func (s *Server) readGate() gate {
	no := func(why string) gate { return gate{why: why} }
	if gone, err := s.absent("crd-net.off"); err != nil {
		return no(whySwitch)
	} else if !gone {
		return no(whyNetOff)
	}
	notOff, err := s.absent("crd.off")
	if err != nil {
		return no(whySwitch)
	}
	b, err := ReadPrivate(filepath.Join(s.c.Dir, "crd-net.on"))
	if err != nil {
		return no(whyOn)
	}
	g := gate{devices: map[string]string{}}
	var ok bool
	if g.addr, ok = ParseOn(b); !ok {
		return no(whyOn)
	}
	// a missing one is a missing key
	if err := CheckDirs(s.c.Dir); err != nil && !errors.Is(err, syscall.ENOENT) {
		return no(whyDir)
	}
	if g.keyPEM, err = ReadPrivate(filepath.Join(s.c.Dir, "crd", "net", "server.key")); err != nil {
		return no(whyKey)
	}
	if s.last.key != nil && bytes.Equal(g.keyPEM, s.last.keyPEM) {
		g.key = s.last.key
	} else if g.key, ok = ParseKey(g.keyPEM); !ok {
		return no(whyKey)
	}
	if b, err = ReadPrivate(filepath.Join(s.c.Dir, "crd", "net", "devices")); err != nil {
		return no(whyDevices)
	}
	list, ok := ParseDevices(b)
	if !ok {
		return no(whyDevices)
	}
	if len(list) == 0 {
		return no(whyNoDevices)
	}
	for _, d := range list {
		g.devices[d.Pin] = d.Dev
	}
	if !notOff {
		g.why = whyOff
	}
	return g
}

// absent reports whether a switch-off file is certainly not there: only ENOENT says so. Lstat, so that a dangling link
// counts as there.
func (s *Server) absent(name string) (bool, error) {
	_, err := s.lstat(filepath.Join(s.c.Dir, name))
	if err == nil {
		return false, nil
	}
	if errors.Is(err, syscall.ENOENT) {
		return true, nil
	}
	return false, err
}
