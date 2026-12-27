package cli

import (
	"io"
	"syscall"
	"testing"
)

// The daemon's memory holds what users type: no core dump, whatever limit it was started with.
func TestServeForbidsCoreDumps(t *testing.T) {
	if runServe(nil, io.Discard, io.Discard) == 0 {
		t.Fatal("served outside systemd")
	}
	var l syscall.Rlimit
	if err := syscall.Getrlimit(syscall.RLIMIT_CORE, &l); err != nil || l.Cur != 0 || l.Max != 0 {
		t.Fatal(l, err)
	}
}
