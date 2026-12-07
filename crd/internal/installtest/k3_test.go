package installtest

import (
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// Round 3 (dodatek 5, author B): the lock, status and the hang-up test.

// installWithin is b.install bounded by d (ov2 test nit 4: a run hanging on the open of a FIFO lock held the test
// binary until the package's timeout, which left the processes it started behind). At d the FIFO at lk is opened
// for reading and writing without blocking (that ends an open waiting for either side), the run is awaited and
// the test fails.
func (b *box) installWithin(d time.Duration, lk, mode, ver, sha, src string) result {
	b.t.Helper()
	done := make(chan result, 1)
	go func() { done <- b.install(mode, ver, sha, src) }()
	select {
	case r := <-done:
		return r
	case <-time.After(d):
	}
	if f, err := os.OpenFile(lk, os.O_RDWR|syscall.O_NONBLOCK, 0); err == nil { // let the run go on
		defer f.Close()
	}
	select {
	case <-done:
	case <-time.After(30 * time.Second):
	}
	b.t.Fatalf("%s hangs on the lock's open (%v)", mode, d)
	return result{}
}

// Dodatek 5 bod 12 (ov2 test N12b): status where ~/.claude-remote/crd and its bin/ exist but no lock creates
// nothing, not the lock either (a run never took it there, so nothing is installed).
func TestStatusWithTheDirectoryButNoLockCreatesNothing(t *testing.T) {
	t.Parallel()
	b := newBox(t)
	must(t, os.MkdirAll(b.bin, 0o700) == nil, "mkdir")
	before := b.tree()
	r := b.install("status", "", "", "")
	b.final(r)
	must(t, r.head() == "CRD_OK" && r.value("CRD_ACTIVE") == "0" && r.value("CRD_VERSION") == "", "tokens %v", r.tokens)
	d := diffTrees(before, b.tree())
	must(t, len(d) == 0, "status changed HOME: %v", d)
	must(t, !exists(filepath.Join(b.home, ".claude-remote", "crd", "install.lock")), "status created the lock")
}

// Dodatek 5 bod 13 (ov2 kód N8): an install.lock that is a symlink (to a regular file, or dangling) is never
// followed: every mode, status too, ends with CRD_FAILED fs; the target is neither read under a lock nor created,
// nothing is called or changed.
func TestLockThatIsASymlinkFailsFs(t *testing.T) {
	for _, kind := range []string{"to-file", "dangling"} {
		t.Run(kind, func(t *testing.T) {
			t.Parallel()
			b, sha := installed(t, "1.0.1")
			lk := filepath.Join(b.home, ".claude-remote", "crd", "install.lock")
			target := filepath.Join(b.home, "lock-target")
			if kind == "to-file" {
				must(t, os.WriteFile(target, []byte("x\n"), 0o600) == nil, "write")
			}
			must(t, testenv.SafeRemoveAll(lk) == nil, "remove the lock")
			testenv.SafeSymlink(t, target, lk)
			before := b.tree()
			n := len(b.calls())
			for _, mode := range []string{"upgrade", "status"} {
				var r result
				if mode == "status" {
					r = b.installWithin(20*time.Second, lk, "status", "", "", "")
				} else {
					r = b.installWithin(20*time.Second, lk, "upgrade", "1.0.1", sha, url("1.0.1"))
				}
				must(t, strings.Join(r.tokens, " ") == "CRD_FAILED fs CRD_END" && r.marker && r.status == 1, "%s: tokens %v", mode, r.tokens)
				must(t, len(b.calls()) == n, "%s: systemctl called: %v", mode, b.calls()[n:])
				d := diffTrees(before, b.tree())
				must(t, len(d) == 0, "%s changed HOME: %v", mode, d)
			}
			must(t, exists(target) == (kind == "to-file"), "the target of the dangling symlink was created")
		})
	}
}

var hupOnce sync.Once

// hupDefaultForChildren makes SIGHUP's disposition in the children of this test binary the default one (ov2 test
// nález 3): a binary started with SIGHUP ignored (nohup, some CI runners) hands the ignore down to every child, and
// bash cannot take an ignore it inherited back; a signal the Go runtime catches is reset to the default at exec.
// Nothing changes when SIGHUP is not ignored here.
func hupDefaultForChildren() {
	hupOnce.Do(func() {
		if signal.Ignored(syscall.SIGHUP) {
			signal.Notify(make(chan os.Signal, 1), syscall.SIGHUP)
		}
	})
}
