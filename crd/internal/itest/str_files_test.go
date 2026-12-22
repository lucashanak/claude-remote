package itest

// B1b celek S, files with a real daemon (dodatek 1 A4, zadání S2-S3): the watch limit refuses one SUB, a giant
// sparse last line rotates within the memory limit, and links switched in and out of the root while the daemon reads,
// rotates and polls transcripts leak nothing in or out.

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// N-3 (dodatek A4): the 129th watch of a connection is ERR{E_BUSY, re:"SUB", st:"tx", wid}; the connection, its 128
// watches and its other streams live on.
func TestStrTxWatchLimitRefusesTheSubOnly(t *testing.T) {
	r := testenv.NewRoot(t)
	writeFixture(t, r)
	writeTranscript(t, r, 2000)
	d := startDaemon(t, r)
	c := dial(t, r, hello("dev-limit", link1, 1, nil))
	for i := 0; i < 128; i++ {
		c.send(crp.SUB, crp.Obj{"st": "tx", "wid": "w" + strconv.Itoa(i), "uuid": uuidT, "off": int64(0)}, nil)
	}
	c.send(crp.SUB, crp.Obj{"st": "tx", "wid": "one-more", "uuid": uuidT, "off": int64(0)}, nil)
	tx, refused := map[string]bool{}, false
	deadline := time.Now().Add(10 * time.Second)
	for (len(tx) < 128 || !refused) && time.Now().Before(deadline) {
		f, err := c.next(time.Until(deadline))
		if err != nil {
			t.Fatalf("after %d TX, refused %v: %v", len(tx), refused, err)
		}
		switch f.Type {
		case crp.TX:
			w, _ := crp.Str(f.Header, "wid")
			tx[w] = true
			// the connection's cap is three pieces (crd 0.2.2): the next watch sends once this piece is acknowledged
			o, _ := crp.Int(f.Header, "o")
			c.send(crp.ACK, crp.Obj{"acks": crp.Obj{"tx": crp.Obj{w: o}}}, nil)
		case crp.ERR:
			if f.Header["code"] != crp.EBusy || f.Header["re"] != "SUB" || f.Header["st"] != "tx" || f.Header["wid"] != "one-more" {
				t.Fatalf("ERR %v", f.Header)
			}
			refused = true
		case crp.BYE:
			t.Fatalf("BYE %v", f.Header)
		}
	}
	if len(tx) != 128 || !refused || tx["one-more"] {
		t.Fatalf("%d watches streamed, refused %v", len(tx), refused)
	}
	c.send(crp.SUB, crp.Obj{"st": "ev"}, nil)
	c.expect(crp.SNAP, 5*time.Second)
	c.send(crp.PING, crp.Obj{"t": int64(2)}, nil)
	c.expect(crp.PONG, 3*time.Second)
	servesAnother(t, r, d, "dev-limit-alive")
}

// S-1 (zadání S3, B1a review ov3 S-1): events of 1001 lines, a 700 MiB hole and a newline (a giant sparse last line,
// free on the disk) is rotated at the start with the daemon's high-water mark under MemoryMax (256 MiB), and the
// daemon lives on. B1a held the kept tail and died of it in a restart loop.
func TestStrSparseGiantLastLineRotatesUnderTheMemoryLimit(t *testing.T) {
	r := testenv.NewRoot(t)
	fx := writeFixture(t, r)
	f, err := os.OpenFile(fx.events, os.O_WRONLY|os.O_APPEND, 0o600)
	must(t, err)
	for i := 0; i < 1001; i++ {
		fmt.Fprintf(f, "%s\n", evLine("work", "claude-server-sparse", 1793990000000+int64(i), i, ""))
	}
	st, _ := f.Stat()
	must(t, f.Truncate(st.Size()+700<<20))
	_, err = f.WriteString("\n")
	must(t, err)
	f.Close()
	var sst syscall.Stat_t
	must(t, syscall.Stat(fx.events, &sst))
	if sst.Blocks*512 > 64<<20 {
		t.Fatalf("events takes %d bytes on the disk: not sparse", sst.Blocks*512)
	}
	d := startDaemon(t, r)
	waitFor(t, 20*time.Second, "the rotation at the start", func() bool {
		st, err := os.Stat(fx.events)
		return err == nil && st.Size() < 1<<20
	})
	hwm := hwmKBOf(d.pid())
	t.Logf("daemon VmHWM %d KiB after rotating a 700 MiB sparse last line", hwm)
	if hwm <= 0 || hwm > 256<<10 {
		t.Fatalf("VmHWM %d KiB", hwm)
	}
	servesAnother(t, r, d, "dev-sparse-alive")
}

// switchLink moves dir aside and puts a link to target in its place; back undoes it.
func switchLink(t *testing.T, dir, target string) {
	must(t, os.Rename(dir, dir+".orig"))
	testenv.SafeSymlink(t, target, dir)
}

func switchBack(t *testing.T, dir string) {
	must(t, testenv.SafeRemoveAll(dir))
	must(t, os.Rename(dir+".orig", dir))
}

func snapshotDir(t *testing.T, dir string) map[string]string {
	t.Helper()
	out := map[string]string{}
	es, err := os.ReadDir(dir)
	must(t, err)
	for _, e := range es {
		b, _ := os.ReadFile(filepath.Join(dir, e.Name()))
		out[e.Name()] = string(b)
	}
	return out
}

// R-4 (zadání S2): for 3 s the directory of the ev sources and the transcript's project directory flip between
// themselves and links to directories outside the root that hold events, notify and the transcript full of VICTIM
// lines, while the daemon follows, rotates every 50 ms and polls the transcript: no VICTIM line in any EV or TX,
// the files outside unchanged, no file created there.
func TestStrSwitchedLinksLeakNothing(t *testing.T) {
	r := testenv.NewRoot(t)
	fx := writeFixture(t, r)
	var own bytes.Buffer
	for i := 0; i < 1200; i++ {
		own.WriteString(evLine("work", "claude-server-own", 1793990000000+int64(i), i, "") + "\n")
	}
	must(t, os.WriteFile(fx.events, own.Bytes(), 0o600))
	tp := writeTranscript(t, r, 4000)
	out := testenv.NewRoot(t)
	vcache, vproj := filepath.Join(out.Dir, "vc"), filepath.Join(out.Dir, "vp")
	var vb bytes.Buffer
	for i := 0; i < 1500; i++ {
		fmt.Fprintf(&vb, "VICTIM-%d\n", i)
	}
	for _, p := range []string{filepath.Join(vcache, "events"), filepath.Join(vcache, "notify"), filepath.Join(vproj, uuidT+".jsonl")} {
		must(t, os.MkdirAll(filepath.Dir(p), 0o700))
		must(t, os.WriteFile(p, vb.Bytes(), 0o600))
	}
	beforeC, beforeP := snapshotDir(t, vcache), snapshotDir(t, vproj)
	startDaemon(t, r, "CRD_TEST_ROTATE_MS=50")
	c := dial(t, r, hello("dev-links", link1, 1, nil))
	c.send(crp.SUB, crp.Obj{"st": "ev"}, nil)
	c.send(crp.SUB, crp.Obj{"st": "tx", "wid": "w", "uuid": uuidT, "off": int64(0)}, nil)
	var mu sync.Mutex
	leaked, frames := 0, 0
	stop := make(chan struct{})
	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		for {
			select {
			case <-stop:
				return
			default:
			}
			f, err := c.next(200 * time.Millisecond)
			if err != nil {
				continue
			}
			mu.Lock()
			frames++
			if bytes.Contains(f.Blob, []byte("VICTIM")) {
				leaked++
			}
			mu.Unlock()
		}
	}()
	cache, proj := filepath.Dir(fx.events), filepath.Dir(tp)
	flips := 0
	for end := time.Now().Add(3 * time.Second); time.Now().Before(end); flips++ {
		switchLink(t, cache, vcache)
		switchLink(t, proj, vproj)
		time.Sleep(3 * time.Millisecond)
		switchBack(t, cache)
		switchBack(t, proj)
		time.Sleep(3 * time.Millisecond)
	}
	time.Sleep(300 * time.Millisecond)
	close(stop)
	<-readerDone
	mu.Lock()
	defer mu.Unlock()
	t.Logf("%d flips, %d frames read", flips, frames)
	if leaked != 0 {
		t.Fatalf("%d frames carried lines from outside the root", leaked)
	}
	for _, x := range []struct {
		dir    string
		before map[string]string
	}{{vcache, beforeC}, {vproj, beforeP}} {
		after := snapshotDir(t, x.dir)
		if len(after) != len(x.before) {
			t.Fatalf("files outside the root: %d before, %d after", len(x.before), len(after))
		}
		for n, b := range x.before {
			if after[n] != b {
				t.Fatalf("%s outside the root changed", n)
			}
		}
	}
}
