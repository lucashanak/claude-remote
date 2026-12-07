package itest

import (
	"crypto/md5"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// treeSum is the md5 of every path, mode, size, mtime and content under dir (links are not followed).
func treeSum(t *testing.T, dir string) string {
	t.Helper()
	h := md5.New()
	err := filepath.WalkDir(dir, func(p string, e fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		fi, err := os.Lstat(p)
		if err != nil {
			return err
		}
		fmt.Fprintf(h, "%s %v %d %d\n", p, fi.Mode(), fi.Size(), fi.ModTime().UnixNano())
		if fi.Mode().IsRegular() {
			b, err := os.ReadFile(p)
			if err != nil {
				return err
			}
			h.Write(b)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return fmt.Sprintf("%x", h.Sum(nil))
}

// dodatek 1 bod 12 (H-N15): selftest only reads: a children file of a newer version is reported, not moved to
// children.bad.<ts>, and the HOME tree is byte for byte the same afterwards.
func TestSelftestIsReadOnly(t *testing.T) {
	r := testenv.NewRoot(t)
	state := filepath.Join(r.Home, ".claude-remote", "crd", "state")
	must(t, os.MkdirAll(state, 0o700))
	for _, tc := range []struct{ body, warn string }{
		{"crd-children 1\nboot b\n123 123 456 0123456789abcdef\n", ""},
		{"crd-children 2\nboot b\n", "unreadable or newer version"},
	} {
		must(t, os.WriteFile(filepath.Join(state, "children"), []byte(tc.body), 0o600))
		before := treeSum(t, r.Home)
		out, err := crdCmd(t, r, nil, "selftest").CombinedOutput()
		if err != nil || !strings.Contains(string(out), "selftest ok") {
			t.Fatalf("selftest: %v %s", err, out)
		}
		if tc.warn != "" && !strings.Contains(string(out), tc.warn) || tc.warn == "" && strings.Contains(string(out), "warning") {
			t.Fatalf("selftest output %q, want warning %q", out, tc.warn)
		}
		if after := treeSum(t, r.Home); after != before {
			ents, _ := os.ReadDir(state)
			t.Fatalf("selftest changed the tree (state now %v)", ents)
		}
	}
}
