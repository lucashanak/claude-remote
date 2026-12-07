package stream

import (
	"bytes"
	"os"
	"testing"
)

// wcl is `wc -l` of p read whole (the tests' own count; the daemon's countLines stops early).
func wcl(t *testing.T, p string) int {
	t.Helper()
	b, err := os.ReadFile(p)
	if err != nil {
		return 0
	}
	return bytes.Count(b, []byte{'\n'})
}

// fakeCmds is a sessProvider.cmdFn for fake listings: the command of each pane pid, never a read of /proc.
func fakeCmds(m map[int64]string) func(int64) string {
	return func(pid int64) string { return m[pid] }
}
