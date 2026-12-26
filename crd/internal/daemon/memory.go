package daemon

import (
	"math"
	"runtime/debug"
	"strconv"
)

// The daemon's memory budget (review R-6, dodatek 1 A10). The unit has MemoryMax=256M (spec §7.2); 64 MiB of it stay
// for the rpc children and the B3 attach clients that live in the same cgroup. The Go runtime gets a soft limit
// above everything crd holds by design and below that rest:
//
//	host queue budget (64 MiB) + rpc stdout buffers (32 MiB) + terminal (24 MiB) + baseline (32 MiB)
//	  < GoMemLimit (160 MiB)
//	GoMemLimit ≤ MemoryMax (256 MiB) − reserve (64 MiB) = 192 MiB
//
// The baseline is the heap of an idle daemon with its rings and indexes (rss_kb ≈ 14 MB in the B1a measurements)
// doubled for GC headroom. Verification 3 measured an HWM of 291–300 MB with the old 128 MiB queue budget and no
// limit, which under MemoryMax would have been an OOM kill of the unit; the budget is therefore 64 MiB now. The
// HWM under MemoryMax is checked by the acceptance run in the container.
const (
	MemoryMax       = 256 << 20
	MemoryReserve   = 64 << 20
	RPCBufferBudget = 32 << 20 // rpc.maxHostBuffer
	MemoryBaseline  = 32 << 20
	GoMemLimit      = 160 << 20
	TermBudget      = 24 << 20 // images and pastes of all terminals (package term)
)

// memoryLimit is the soft limit Serve gives the runtime: GoMemLimit in production, none (0) in test mode, where many
// daemons share one test process tree and the tests measure the queues themselves — unless the test sets
// CRD_TEST_MEM_LIMIT_MB to see that Serve applies a limit at all.
func memoryLimit(p Paths, getenv func(string) string) int64 {
	if p.Test {
		if mb, err := strconv.ParseInt(getenv("CRD_TEST_MEM_LIMIT_MB"), 10, 64); err == nil && mb > 0 && mb < 1<<20 {
			return mb << 20
		}
		return 0
	}
	return GoMemLimit
}

// memLimitKB is the runtime's soft memory limit now (crd stats mem_limit_kb; 0 = none): what Serve set, or
// GOMEMLIMIT from the environment.
func memLimitKB() int64 {
	lim := debug.SetMemoryLimit(-1) // -1 reads the limit without changing it
	if lim == math.MaxInt64 {
		return 0
	}
	return lim >> 10
}
