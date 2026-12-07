package testenv

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

// Dodatek 5 bod 6 (L7/N7; reviewer probe TestOv2CanaryLogCutBetweenStatAndRead): crd.log cut by the live daemon
// between the canary's stat (same inode, grown) and its read is shorter than the old size. The canary does not
// panic and stays fail-closed: every line of the new log, and what crd.log.cut holds past the old size, is read.
func TestCanaryLogCutBetweenStatAndRead(t *testing.T) {
	dir := NewRoot(t).Dir
	log := filepath.Join(dir, "crd.log")
	if err := os.WriteFile(log, []byte("short\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	id := statID(log)
	tree := func(size int64) map[string]fileID {
		return map[string]fileID{"crd.log": {ok: true, dev: id.dev, ino: id.ino, size: size}}
	}
	b, a := liveFiles{root: dir, tree: tree(1000)}, liveFiles{root: dir, tree: tree(2000)}
	if got := newLogLines(b, a); !reflect.DeepEqual(got, []string{"short"}) {
		t.Fatalf("lines %q, want the whole new log", got)
	}
	// the cut file holds the old 1000 bytes and what came after them
	old := make([]byte, 1000)
	for i := range old {
		old[i] = 'o'
	}
	old[999] = '\n'
	if err := os.WriteFile(filepath.Join(dir, "crd.log.cut"), append(old, "late\n"...), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := newLogLines(b, a); !reflect.DeepEqual(got, []string{"late", "short"}) {
		t.Fatalf("lines %q, want the cut file's tail and the new log", got)
	}
	// another inode: crd.log.cut said (stat) it is the old file and longer, the read finds it shorter
	cutID := statID(filepath.Join(dir, "crd.log.cut"))
	b2 := liveFiles{root: dir, tree: map[string]fileID{"crd.log": {ok: true, dev: cutID.dev, ino: cutID.ino, size: 4000}}}
	a2 := liveFiles{root: dir, tree: map[string]fileID{"crd.log": {ok: true, dev: id.dev, ino: id.ino, size: 6},
		"crd.log.cut": {ok: true, dev: cutID.dev, ino: cutID.ino, size: 5000}}}
	if got := newLogLines(b2, a2); !reflect.DeepEqual(got, []string{"short"}) {
		t.Fatalf("lines %q, want the new log", got)
	}
}
