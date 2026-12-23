package itest

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// B7: the switch of the bulk cap in crd.env reaches the tx stream of a running daemon. Two watches that nobody
// acknowledges get the cap together: 144 KiB as before without the variable or with one the daemon refuses, 48 KiB
// with CRD_BULK_CAP_KB=48.
func TestTheBulkCapOfCrdEnv(t *testing.T) {
	for _, c := range []struct {
		name string
		env  []string
		want int
		log  string
	}{
		{"unset", nil, 144 << 10, ""},
		{"lowered", []string{"CRD_BULK_CAP_KB=48"}, 48 << 10, "ev=bulk-cap kb=48"},
		{"refused", []string{"CRD_BULK_CAP_KB=16384"}, 144 << 10, "ev=bulk-cap-refused name=CRD_BULK_CAP_KB"},
	} {
		t.Run(c.name, func(t *testing.T) {
			r := testenv.NewRoot(t)
			dir := filepath.Join(r.Home, ".claude", "projects", "-x")
			must(t, os.MkdirAll(dir, 0o700))
			d := startDaemon(t, r, c.env...)
			cl := dial(t, r, hello("android-706cbd7b", link1, 1, nil))
			for i := 1; i <= 2; i++ {
				uuid := fmt.Sprintf("00000000-0000-4000-8000-%012d", i)
				must(t, os.WriteFile(filepath.Join(dir, uuid+".jsonl"), bytes.Repeat([]byte(strings.Repeat("b", 999)+"\n"), 300), 0o600))
				cl.send(crp.SUB, crp.Obj{"st": "tx", "wid": fmt.Sprintf("w%d", i), "uuid": uuid, "off": int64(1), "enc": "none"}, nil)
			}
			got := 0
			for { // over two polls of the daemon without a frame: nothing more comes
				f, err := cl.next(2500 * time.Millisecond)
				if err != nil {
					break
				}
				if f.Type == crp.TX {
					got += len(f.Blob)
				}
			}
			if got != c.want {
				t.Fatalf("%d bytes in flight without an ACK, want %d", got, c.want)
			}
			if has := strings.Contains(d.log(), "ev=bulk-cap"); has != (c.log != "") || !strings.Contains(d.log(), c.log) {
				t.Fatalf("log: want %q\n%s", c.log, d.log())
			}
		})
	}
}
