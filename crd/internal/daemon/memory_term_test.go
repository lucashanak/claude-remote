package daemon

import (
	"os"
	"strconv"
	"syscall"
	"testing"
)

// B7: everything crd holds by design, with the terminals, stays under the limit of the runtime.
func TestMemoryWithTheTerminal(t *testing.T) {
	if sum := MaxHostQueueBytes + RPCBufferBudget + TermBudget + MemoryBaseline; sum != 152<<20 || sum >= GoMemLimit {
		t.Fatalf("%d MiB of %d", sum>>20, GoMemLimit>>20)
	}
}

func TestFreePTYs(t *testing.T) {
	const m = "24 23 0:21 / /dev rw - tmpfs none rw\n" +
		"25 24 0:22 / /dev/pts rw,nosuid shared:3 - devpts devpts rw,gid=5,mode=620,ptmxmode=666,max=1026\n" +
		"26 24 0:23 / /x/dev/pts rw - devpts devpts rw,max=7\n"
	if n := ptyLimit(m); n != 1026 {
		t.Fatal(n)
	}
	if n := ptyLimit("25 24 0:22 / /dev/pts rw - devpts devpts rw,gid=5\n"); n != 0 {
		t.Fatal(n)
	}
	es, err := os.ReadDir("/dev/pts")
	if err != nil {
		t.Skip(err)
	}
	used := 0
	for _, e := range es {
		if _, err := strconv.Atoi(e.Name()); err == nil {
			used++
		}
	}
	b, _ := os.ReadFile("/proc/self/mountinfo")
	limit := ptyLimit(string(b))
	if limit == 0 {
		t.Skip("no max= here")
	}
	if n := FreePTYs(); n < limit-used-40 || n > limit-used+40 { // others open and close theirs
		t.Fatal(n, limit, used)
	}
}

func TestNoCore(t *testing.T) {
	var l syscall.Rlimit
	if err := NoCore(); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Getrlimit(syscall.RLIMIT_CORE, &l); err != nil || l.Cur != 0 || l.Max != 0 {
		t.Fatal(l, err)
	}
}
