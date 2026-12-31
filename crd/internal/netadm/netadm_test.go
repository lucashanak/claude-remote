package netadm

import (
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"
	"unicode"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

func TestFlows(t *testing.T) {
	seen := map[string]bool{"incomplete": true, "bad-input": true, "bad-name": true} // TestPairInput
	seenOf := map[string]bool{}
	for _, f := range vectors().Flows {
		t.Run(f.Name, func(t *testing.T) {
			dir := world(t, f.Files)
			for i, s := range f.Steps {
				a := testAdmin(dir)
				a.nonce = func() string { return fmt.Sprintf("0ff%013x", i+1) }
				out, code := command(a, s.Stdin, s.Argv[1:]...)
				if out != s.Stdout || code != s.Exit {
					t.Fatalf("step %d %v: exit %d\n%swant %d\n%s", i, s.Argv, code, out, s.Exit, s.Stdout)
				}
				if got := lookRaw(t, dir); !reflect.DeepEqual(got, s.Files) {
					t.Fatalf("step %d %v: files %v, want %v", i, s.Argv, got, s.Files)
				}
				w := word(t, out)
				seen[strings.TrimPrefix(w, "refused ")] = true
				if len(s.Argv) > 1 {
					inContract(t, s.Argv[1], w)
					seenOf[s.Argv[1]+" "+w] = true
				}
			}
		})
	}
	n := 0
	for cmd, c := range vectors().Commands {
		for _, w := range c.Results {
			n++
			if !seenOf[cmd+" "+w] {
				t.Errorf("no flow has %s answer %s", cmd, w)
			}
		}
	}
	if n+2 != len(vectors().Results) { // refused, unknown
		t.Errorf("%d results of commands, %d results", n, len(vectors().Results))
	}
	for r := range vectors().Reasons {
		if !seen[r] && !slices.Contains([]string{"no-home", "bad-dir", "busy", "io"}, r) { // these have tests of their own
			t.Errorf("no flow ends in %s", r)
		}
	}
}

func TestLimitsAreTheContract(t *testing.T) {
	l := vectors().Limits
	if l.Input != maxInput || l.Name != maxName || time.Duration(l.InputS)*time.Second != inputWait ||
		time.Duration(l.LockS)*time.Second != lockWait || time.Duration(l.SettleS)*time.Second != settle {
		t.Fatalf("%+v", l)
	}
	dir := world(t, up(""))
	for i := range l.Devices + 1 {
		answer := "paired"
		if i == l.Devices {
			answer = "refused full"
		}
		n := strconv.Itoa(100 + i)
		want(t, dir, answer, input(strings.Repeat("0", 61)+n, "d"+n, "x", ""), "pair")
	}
}

func TestPairInput(t *testing.T) {
	for _, v := range vectors().PairInput {
		b, err := hex.DecodeString(v.Hex)
		if err != nil {
			t.Fatal(err)
		}
		q, err := readRequest(strings.NewReader(string(b)), time.Now(), 5*time.Second)
		if v.Refused != "" {
			if err == nil || err.Error() != v.Refused {
				t.Errorf("%s: %v, want %s", v.Name, err, v.Refused)
			}
			continue
		}
		if want := (request{v.Pair["pin"], v.Pair["dev"], v.Pair["name"], v.Pair["replace"]}); err != nil || q != want {
			t.Errorf("%s: %+v %v, want %+v", v.Name, q, err, want)
		}
	}
}

func TestHiddenCharacters(t *testing.T) {
	in := func(table [][]string, r rune) bool {
		return slices.ContainsFunc(table, func(x []string) bool {
			a, _ := strconv.ParseInt(x[0], 16, 32)
			b, _ := strconv.ParseInt(x[1], 16, 32)
			return rune(a) <= r && r <= rune(b)
		})
	}
	for r := rune(0); r <= unicode.MaxRune; r++ {
		if hidden(r) != in(vectors().Hidden, r) {
			t.Fatalf("U+%04X: hidden %v", r, hidden(r))
		}
		if slices.Contains(blank, r) != in(vectors().Blank, r) || in(vectors().Blank, r) && !unicode.In(r, unicode.L, unicode.S) {
			t.Fatalf("U+%04X: blank %v", r, slices.Contains(blank, r))
		}
	}
}

// Every cut of a good input, also one in front of the last LF, changes nothing.
func TestEveryCutOfTheInput(t *testing.T) {
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	dir := world(t, up(devLine(d1, "phone-1", "My phone")))
	before := look(t, dir)
	for _, full := range []string{input(d2, "phone-1", "New phone", d1), input(d2, "mac.1", "Mac", "")} {
		for n := range len(full) {
			want(t, dir, "refused incomplete", full[:n], "pair")
		}
	}
	if got := look(t, dir); !reflect.DeepEqual(got, before) {
		t.Fatalf("changed: %v", got)
	}
	want(t, dir, "replaced", input(d2, "phone-1", "New phone", d1), "pair")
}

func TestInputOfAnOpenChannel(t *testing.T) {
	dir := world(t, up(""))
	run := func(text string, limit time.Duration) (string, time.Duration) {
		r, w, err := os.Pipe()
		if err != nil {
			t.Fatal(err)
		}
		defer r.Close()
		defer w.Close()
		if _, err := w.WriteString(text); err != nil {
			t.Fatal(err)
		}
		a := testAdmin(dir)
		a.stdin = limit
		answer := make(chan string, 1)
		from := time.Now()
		go func() {
			var out strings.Builder
			a.run([]string{"pair"}, r, &out)
			answer <- out.String()
		}()
		select {
		case out := <-answer:
			return word(t, out), time.Since(from)
		case <-time.After(30 * time.Second):
			t.Fatal("no answer")
			return "", 0
		}
	}
	good := input(pinOfVec("device-1"), "phone-1", "x", "")
	if got, _ := run(good[:len(good)-1], 100*time.Millisecond); got != "refused incomplete" {
		t.Fatal(got)
	}
	if got, took := run(good, time.Minute); got != "paired" || took > 20*time.Second {
		t.Fatal(got, took)
	}
}

type scenario struct {
	name  string
	files map[string]string
	args  []string
	stdin string
	again string // the answer to the command after one that was killed at its end
}

func scenarios() []scenario {
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	two := up(devLine(d1, "phone-1", "My phone") + devLine(d2, "mac.1", "Mac"))
	closed := up(devLine(d1, "phone-1", "My phone"))
	closed[offFile] = ""
	return []scenario{
		{"first on", nil, []string{"on", addr, "@"}, "", "on"},
		{"on again at another address", closed, []string{"on", "127.0.0.2:8444", "@"}, "", "on"},
		{"off", two, []string{"off"}, "", "off"},
		{"first pair", map[string]string{onFile: onText, keyFile: "@server-1"}, []string{"pair"}, input(d1, "phone-1", "My phone", ""), "paired"},
		{"pair while off", closed, []string{"pair"}, input(d2, "mac.1", "Mac", ""), "paired"},
		{"replace", two, []string{"pair"}, input(strings.Repeat("3", 64), "phone-1", "New", d1), "paired"},
		{"revoke", two, []string{"revoke", "phone-1", d1}, "", "gone"},
		{"reset", two, []string{"reset"}, "", "reset"},
	}
}

// sound: every file is either whole and old or whole and new, the entry is not open unless it was or `on` ran, and there
// is no list without its key.
func (s scenario) sound(t *testing.T, dir string, before, after map[string]string) {
	t.Helper()
	got := look(t, dir)
	for name, text := range got {
		if strings.HasSuffix(name, tmpExt) {
			continue
		}
		b, wasThere := before[name]
		a, willBe := after[name]
		if !(wasThere && text == b) && !(willBe && text == a) {
			t.Fatalf("%s is neither old nor new: %q", name, text)
		}
	}
	if _, listed := got[devicesFile]; listed && got[keyFile] == "" {
		t.Fatalf("a list without its key: %v", got)
	}
	list, _ := command(testAdmin(dir), "", "list")
	ready := strings.Contains(list, "CRD_NET_ENTRY ready\n")
	if _, off := before[offFile]; off && ready && (s.args[0] != "on" || !strings.Contains(list, "CRD_NET_ADDR "+s.args[1]+"\n")) {
		t.Fatalf("open without on, or at the old address:\n%s", list)
	}
}

func (s scenario) finished(t *testing.T) map[string]string {
	t.Helper()
	dir := world(t, s.files)
	if out, code := command(testAdmin(dir), s.stdin, s.args...); code != 0 {
		t.Fatal(out)
	}
	return look(t, dir)
}

// A real process is killed before and after every change on the disk; the same command then finishes the work.
func TestKilledAtEveryStep(t *testing.T) {
	for _, s := range scenarios() {
		t.Run(s.name, func(t *testing.T) {
			after := s.finished(t)
			n := 1
			for ; ; n++ {
				dir := world(t, s.files)
				before := look(t, dir)
				at, reached := runChild(t, dir, s.stdin, s.args, n)
				if !reached {
					if got := look(t, dir); word(t, at) == "" || !reflect.DeepEqual(got, after) {
						t.Fatalf("not killed: %s%v", at, got)
					}
					break
				}
				s.sound(t, dir, before, after)
				out, code := command(testAdmin(dir), s.stdin, s.args...)
				if got := look(t, dir); code != 0 || !reflect.DeepEqual(got, after) {
					t.Fatalf("after a kill %sthe same command gave %s%v\nwant %v", at, out, got, after)
				}
			}
			if n < 4 {
				t.Fatalf("only %d steps", n-1)
			}
			dir := world(t, after)
			want(t, dir, s.again, s.stdin, s.args...)
		})
	}
}

// An error at every step: `refused io` only when nothing was changed, otherwise unknown, never success.
func TestErrorAtEveryStep(t *testing.T) {
	for _, s := range scenarios() {
		t.Run(s.name, func(t *testing.T) {
			after := s.finished(t)
			refused, unknown := 0, 0
			for n := 1; ; n++ {
				dir := world(t, s.files)
				before := look(t, dir)
				a, i, at := testAdmin(dir), 0, ""
				a.step = func(name string) error {
					if i++; i == n {
						at = name
						return errInjected
					}
					return nil
				}
				out, _ := command(a, s.stdin, s.args...)
				if at == "" {
					break
				}
				if strings.HasSuffix(at, " switch "+offFile) { // closes in another way: TestOffOnAFullDisk
					continue
				}
				got := look(t, dir)
				for name := range got {
					if strings.HasSuffix(name, tmpExt) {
						t.Errorf("%s: %s is left", at, name)
					}
				}
				inContract(t, s.args[0], word(t, out))
				switch w := word(t, out); w {
				case "refused io":
					refused++
					if !reflect.DeepEqual(got, before) {
						t.Fatalf("%s: refused, but %v became %v", at, before, got)
					}
				case "unknown io":
					unknown++
				default:
					t.Fatalf("%s: %s", at, w)
				}
				s.sound(t, dir, before, after)
				if out, code := command(testAdmin(dir), s.stdin, s.args...); code != 0 || !reflect.DeepEqual(look(t, dir), after) {
					t.Fatalf("after an error %s: %s", at, out)
				}
			}
			if closes := slices.Contains(closers, s.args[0]); (refused == 0) != closes || unknown == 0 {
				t.Fatalf("%d refused, %d unknown", refused, unknown)
			}
		})
	}
}

// What must be on the disk before the answer: the text before its name, the name before the answer.
func TestSyncedBeforeTheAnswer(t *testing.T) {
	steps := func(s scenario) (out []string) {
		a := testAdmin(world(t, s.files))
		a.step = func(name string) error {
			if name, ok := strings.CutPrefix(name, "after "); ok {
				out = append(out, name)
			}
			return nil
		}
		if text, code := command(a, s.stdin, s.args...); code != 0 {
			t.Fatal(text)
		}
		return out
	}
	list := []string{"clear crd/net/devices.tmp", "write crd/net/devices.tmp", "sync crd/net/devices.tmp", "rename crd/net/devices", "sync crd/net/"}
	key := []string{"clear crd/net/server.key.tmp", "write crd/net/server.key.tmp", "sync crd/net/server.key.tmp", "rename crd/net/server.key", "sync crd/net/"}
	on := []string{"clear crd-net.on.tmp", "write crd-net.on.tmp", "sync crd-net.on.tmp", "rename crd-net.on", "sync /", "open", "sync /"}
	dirs := []string{"mkdir crd", "sync /", "mkdir crd/net", "sync crd/"}
	wants := map[string][]string{
		"first on": slices.Concat(dirs, key, on), "on again at another address": slices.Concat(dirs, on),
		"off": {"switch crd-net.off", "sync /"}, "first pair": list, "pair while off": list, "replace": list, "revoke": list,
		"reset": {"switch crd-net.off", "sync /", "remove crd/net/devices", "remove crd/net/devices.tmp", "sync crd/net/",
			"remove crd/net/server.key", "remove crd/net/server.key.tmp", "sync crd/net/"},
	}
	for _, s := range scenarios() {
		if got := steps(s); !slices.Equal(got, wants[s.name]) {
			t.Errorf("%s: %q, want %q", s.name, got, wants[s.name])
		}
	}
	// after a kill behind the rename the directory still has to be synced
	d1 := pinOfVec("device-1")
	for _, s := range []scenario{
		{files: up(devLine(d1, "phone-1", "x")), args: []string{"pair"}, stdin: input(d1, "phone-1", "x", "")},
		{files: up(""), args: []string{"revoke", "phone-1", d1}},
	} {
		if got := steps(s); !slices.Equal(got, []string{"sync crd/net/"}) {
			t.Errorf("%v again: %q", s.args, got)
		}
	}
	for _, closer := range closers { // without crd/net
		if got := steps(scenario{args: []string{closer}}); !slices.Equal(got, []string{"switch crd-net.off", "sync /"}) {
			t.Errorf("%s of nothing: %q", closer, got)
		}
	}
}

// The kernel cuts the write itself, as a full disk does.
func TestWriteThatDoesNotFit(t *testing.T) {
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	dir := world(t, up(devLine(d1, "phone-1", "My phone")))
	before := look(t, dir)
	out, _ := runChild(t, dir, input(d2, "mac.1", "Mac", ""), []string{"pair"}, 0, "NETADM_FSIZE=100")
	if word(t, out) != "refused io" || !reflect.DeepEqual(look(t, dir), before) {
		t.Fatalf("%s%v", out, look(t, dir))
	}
	dir = world(t, nil)
	out, _ = runChild(t, dir, "", []string{"on", addr, "@"}, 0, "NETADM_FSIZE=100")
	if word(t, out) != "refused io" || len(look(t, dir)) != 0 {
		t.Fatalf("%s%v", out, look(t, dir))
	}
}

func TestManyAtOnce(t *testing.T) {
	dir := world(t, up(""))
	var wg sync.WaitGroup
	for i := range 24 {
		wg.Go(func() {
			a := testAdmin(dir)
			a.lockWait = time.Minute
			a.step = func(string) error { time.Sleep(time.Millisecond); return nil }
			n := strconv.Itoa(i)
			for {
				out, _ := command(a, input(strings.Repeat("0", 64-len(n))+n, "d"+n, "x", ""), "pair")
				if w := word(t, out); w == "paired" {
					return
				} else if w != "refused changed" { // another one was written meanwhile: ask again
					t.Error(out)
					return
				}
				a = testAdmin(dir)
				a.lockWait = time.Minute
			}
		})
	}
	wg.Wait()
	list, ok := netin.ParseDevices([]byte(look(t, dir)[devicesFile]))
	if !ok || len(list) != 24 {
		t.Fatalf("%d of 24 on the list, valid %v", len(list), ok)
	}
}

func TestBusy(t *testing.T) {
	d1 := pinOfVec("device-1")
	dir := world(t, up(devLine(d1, "phone-1", "x")))
	unlock, err := testAdmin(dir).lock()
	if err != nil {
		t.Fatal(err)
	}
	defer unlock()
	before := look(t, dir)
	busy := func(answer string, args ...string) {
		t.Helper()
		a := testAdmin(dir)
		a.lockWait = 50 * time.Millisecond
		if out, _ := command(a, input(d1, "phone-1", "y", ""), args...); word(t, out) != answer {
			t.Errorf("%v: %s", args, out)
		}
		inContract(t, args[0], answer)
	}
	busy("refused busy", "pair")
	busy("refused busy", "on", addr, "@")
	busy("refused busy", "revoke", "phone-1", d1)
	if !reflect.DeepEqual(look(t, dir), before) {
		t.Fatal("changed without the lock")
	}
	want(t, dir, "listed", "", "list")                    // reading waits for nobody
	for _, args := range [][]string{{"off"}, {"reset"}} { // they switch off at once, only the certainty has to wait
		if err := unlink(filepath.Join(dir, offFile)); err != nil {
			t.Fatal(err)
		}
		busy("unknown busy", args...)
		before[offFile] = "@off"
		if got := look(t, dir); !reflect.DeepEqual(got, before) {
			t.Fatalf("%v: %v", args, got)
		}
	}
}

// spoil puts something in the place of a file; each one must read as bad and stay as it is.
var spoil = map[string]func(t *testing.T, p string){
	"link": func(t *testing.T, p string) {
		if err := os.Rename(p, p+".real"); err != nil {
			t.Fatal(err)
		}
		testenv.SafeSymlink(t, p+".real", p)
	},
	"fifo": func(t *testing.T, p string) {
		if err := os.Rename(p, p+".real"); err != nil {
			t.Fatal(err)
		}
		if err := syscall.Mkfifo(p, 0o600); err != nil {
			t.Fatal(err)
		}
	},
	"directory": func(t *testing.T, p string) {
		if err := os.Rename(p, p+".real"); err != nil {
			t.Fatal(err)
		}
		if err := os.Mkdir(p, 0o700); err != nil {
			t.Fatal(err)
		}
	},
	"readable by others": func(t *testing.T, p string) { chmod(t, p, 0o644) },
	"not readable":       func(t *testing.T, p string) { chmod(t, p, 0) },
	"too big": func(t *testing.T, p string) {
		b, err := os.ReadFile(p)
		if err != nil {
			t.Fatal(err)
		}
		pad := "\n#" + strings.Repeat("x", maxFile) + "\n"
		if strings.HasSuffix(p, ".key") {
			pad = strings.Repeat("\n", maxFile)
		}
		if err := os.WriteFile(p, append(b, pad...), 0o600); err != nil {
			t.Fatal(err)
		}
	},
}

func chmod(t *testing.T, p string, m os.FileMode) {
	if err := os.Chmod(p, m); err != nil {
		t.Fatal(err)
	}
}

func inode(t *testing.T, p string) (uint64, os.FileMode, int64) {
	t.Helper()
	st, err := os.Lstat(p)
	if err != nil {
		t.Fatal(err)
	}
	return st.Sys().(*syscall.Stat_t).Ino, st.Mode(), st.Size()
}

func TestSpoiledFilesAreNotTouched(t *testing.T) {
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	for how, f := range spoil {
		for _, name := range []string{keyFile, devicesFile} {
			t.Run(filepath.Base(name)+" "+how, func(t *testing.T) {
				dir := world(t, up(devLine(d1, "phone-1", "x")))
				p := filepath.Join(dir, name)
				f(t, p)
				ino, mode, size := inode(t, p)
				reason, field := "refused bad-key", "key=bad"
				if name == devicesFile {
					reason, field = "refused bad-list", "devices=bad"
				}
				if how == "directory" {
					reason = "refused bad-file"
				}
				if name == devicesFile {
					want(t, dir, reason, "", "revoke", "phone-1", d1)
				}
				want(t, dir, reason, input(d2, "mac.1", "Mac", ""), "pair")
				want(t, dir, reason, "", "on", "127.0.0.2:1", "@")
				if out := want(t, dir, "listed", "", "list"); !strings.Contains(out, field) ||
					strings.Contains(out, "CRD_NET_DEVICE") != (name == keyFile) || strings.Contains(out, "ready") {
					t.Error(out)
				}
				if i, m, s := inode(t, p); i != ino || m != mode || s != size {
					t.Error("touched")
				}
				chmod(t, filepath.Join(dir, keyFile), 0o600)
				if b, _ := os.ReadFile(filepath.Join(dir, onFile)); string(b) != onText {
					t.Errorf("crd-net.on %q", b)
				}
			})
		}
	}
}

func TestDirectoriesOfOthers(t *testing.T) {
	d1 := pinOfVec("device-1")
	refused := func(t *testing.T, dir string) {
		t.Helper()
		want(t, dir, "refused bad-dir", input(d1, "phone-1", "x", ""), "pair")
		want(t, dir, "refused bad-dir", "", "on", addr, "@")
		want(t, dir, "refused bad-dir", "", "revoke", "phone-1", d1)
		out := want(t, dir, "listed", "", "list")
		if field(out, "CRD_NET_ENTRY") != "closed bad-dir" || !strings.Contains(out, " dir=bad key=bad devices=bad") || strings.Contains(out, "DEVICE") {
			t.Error(out)
		}
		want(t, dir, "unknown io", "", "off") // it closes, but cannot be certain
		inContract(t, "off", "unknown io")
		if look(t, dir)[offFile] != "@off" {
			t.Error("off did not switch off")
		}
		if err := unlink(filepath.Join(dir, offFile)); err != nil {
			t.Fatal(err)
		}
		want(t, dir, "unknown bad-dir", "", "reset")
		inContract(t, "reset", "unknown bad-dir")
		if look(t, dir)[offFile] != "@off" {
			t.Error("reset did not switch off")
		}
	}
	for _, sub := range []string{"crd", netDir} {
		t.Run(sub+" writable by the group", func(t *testing.T) {
			dir := world(t, up(""))
			chmod(t, filepath.Join(dir, sub), 0o770)
			refused(t, dir)
		})
		t.Run(sub+" is a link", func(t *testing.T) {
			dir := world(t, up(""))
			p := filepath.Join(dir, sub)
			if err := os.Rename(p, p+"2"); err != nil {
				t.Fatal(err)
			}
			testenv.SafeSymlink(t, p+"2", p)
			refused(t, dir)
		})
	}
	t.Run("lock is a link", func(t *testing.T) {
		dir := world(t, up(""))
		testenv.SafeSymlink(t, filepath.Join(dir, "elsewhere"), filepath.Join(dir, lockFile))
		want(t, dir, "refused io", input(d1, "phone-1", "x", ""), "pair")
		if _, err := os.Lstat(filepath.Join(dir, "elsewhere")); err == nil {
			t.Fatal("made a file through the link")
		}
	})
}

// A link in the place of a switch or of a temp file goes; what it points to stays.
func TestLinksAreNotFollowed(t *testing.T) {
	dir := world(t, map[string]string{keyFile: "@server-1", devicesFile: "", "victim": "precious"})
	victim := filepath.Join(dir, "victim")
	for _, n := range []string{onFile, onFile + tmpExt, offFile, devicesFile + tmpExt} {
		testenv.SafeSymlink(t, victim, filepath.Join(dir, n))
	}
	want(t, dir, "on", "", "on", addr, "@") // the link at crd-net.off goes
	testenv.SafeSymlink(t, victim, filepath.Join(dir, offFile))
	want(t, dir, "off", "", "off")
	if b, err := os.ReadFile(victim); string(b) != "precious" {
		t.Fatal(string(b), err)
	}
	want(t, dir, "on", "", "on", addr, "@")
	want(t, dir, "paired", input(pinOfVec("device-1"), "phone-1", "x", ""), "pair")
	got := look(t, dir)
	if got["victim"] != "precious" || got[onFile] != onText || got[devicesFile] != devLine(pinOfVec("device-1"), "phone-1", "x") || len(got) != 4 {
		t.Fatalf("%v", got)
	}
	testenv.SafeSymlink(t, filepath.Join(dir, "nowhere"), filepath.Join(dir, offFile)) // dangling: off for netin
	if out := want(t, dir, "listed", "", "list"); !strings.Contains(out, "closed crd-net.off") {
		t.Fatal(out)
	}
	want(t, dir, "off", "", "off")
	want(t, dir, "reset", "", "reset")
	if look(t, dir)["victim"] != "precious" {
		t.Fatal("reset followed a link")
	}
}

func TestRights(t *testing.T) {
	for _, mask := range []int{0, 0o277} {
		dir := world(t, nil)
		old := syscall.Umask(mask)
		if mask != 0 { // directories are made under the umask of the user; only the files are at stake here
			syscall.Umask(0o077)
			if err := os.MkdirAll(filepath.Join(dir, netDir), 0o700); err != nil {
				t.Fatal(err)
			}
			syscall.Umask(mask)
		}
		a, _ := command(testAdmin(dir), "", "on", addr, "@")
		b, _ := command(testAdmin(dir), input(pinOfVec("device-1"), "phone-1", "x", ""), "pair")
		c, _ := command(testAdmin(dir), "", "off")
		syscall.Umask(old)
		if word(t, a) != "on" || word(t, b) != "paired" || word(t, c) != "off" {
			t.Fatalf("umask %o: %s%s%s", mask, a, b, c)
		}
		for _, n := range []string{onFile, keyFile, devicesFile} {
			if _, m, _ := inode(t, filepath.Join(dir, n)); m != 0o600 {
				t.Errorf("umask %o: %s has %o", mask, n, m)
			}
		}
		for _, n := range []string{"crd", netDir} {
			if _, m, _ := inode(t, filepath.Join(dir, n)); m != os.ModeDir|0o700 {
				t.Errorf("umask %o: %s has %v", mask, n, m)
			}
		}
	}
}

// A real key: every server gets its own, and no answer holds any part of it.
func TestNoAnswerHoldsTheKey(t *testing.T) {
	dir := world(t, nil)
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	var all strings.Builder
	run := func(stdin string, args ...string) {
		Run(dir, confirmed(testAdmin(dir), args), strings.NewReader(stdin), &all)
	}
	run("", "on", addr, "@")
	b, err := os.ReadFile(filepath.Join(dir, keyFile))
	if err != nil {
		t.Fatal(err)
	}
	k, ok := netin.ParseKey(b)
	if !ok {
		t.Fatal("no key was made")
	}
	run(input(d1, "phone-1", "x", ""), "pair")
	run(input(d2, "phone-1", "x", ""), "pair")
	run(string(b), "pair")
	run("", "list")
	run("", "revoke", "phone-1", d1)
	put(t, dir, keyFile, strings.Replace(string(b), "PRIVATE", "EVIL", 1))
	run("", "on", addr, "@")
	run("", "list")
	put(t, dir, keyFile, string(b))
	put(t, dir, devicesFile, string(b))
	run("", "list")
	run("", "on", addr, "@")
	run("", "reset")
	out := all.String()
	if n := strings.Count(out, "CRD_NET_PIN "+pinOf(k)+"\n"); n != 4 {
		t.Errorf("the pin stands there %d times:\n%s", n, out)
	}
	raw, err := k.Bytes()
	if err != nil {
		t.Fatal(err)
	}
	secrets := []string{hex.EncodeToString(raw), base64.StdEncoding.EncodeToString(raw), "-----BEGIN", "KEY-"}
	for _, l := range strings.Split(string(b), "\n") {
		if len(l) > 8 {
			secrets = append(secrets, l)
		}
	}
	for _, x := range secrets {
		if strings.Contains(out, x) {
			t.Errorf("an answer holds %q", x)
		}
	}
	other := world(t, nil)
	Run(other, []string{"on", addr, "-"}, strings.NewReader(""), io.Discard)
	if b2, _ := os.ReadFile(filepath.Join(other, keyFile)); string(b2) == string(b) || len(b2) == 0 {
		t.Error("two servers have one key")
	}
}

func TestFileIsNotMadeTooBig(t *testing.T) {
	d1 := pinOfVec("device-1")
	dir := world(t, up("#"+strings.Repeat("x", maxFile-60)+"\n"))
	before := look(t, dir)
	want(t, dir, "refused full", input(d1, "phone-1", "x", ""), "pair")
	if !reflect.DeepEqual(look(t, dir), before) {
		t.Fatal("changed")
	}
}

// A panic must not end as code 2 without an answer: that means "no such command here, nothing changed".
func TestPanicIsAnAnswer(t *testing.T) {
	for at, answer := range map[string]string{"before write crd/net/devices.tmp": "refused io", "after rename crd/net/devices": "unknown io"} {
		a := testAdmin(world(t, up("")))
		a.step = func(name string) error {
			if name == at {
				panic(name)
			}
			return nil
		}
		if out, _ := command(a, input(pinOfVec("device-1"), "phone-1", "x", ""), "pair"); word(t, out) != answer {
			t.Errorf("%s: %s", at, out)
		}
	}
}

// Every reason the contract promises for a command does come, and no other. Flows and pair_input say most of them.
func TestEveryPromisedReasonComes(t *testing.T) {
	d1 := pinOfVec("device-1")
	seen := map[string]map[string]bool{}
	saw := func(cmd, answer string) {
		if seen[cmd] == nil {
			seen[cmd] = map[string]bool{}
		}
		seen[cmd][answer] = true
	}
	for _, f := range vectors().Flows {
		for _, s := range f.Steps {
			if len(s.Argv) > 1 {
				saw(s.Argv[1], word(t, s.Stdout))
			}
		}
	}
	for _, p := range vectors().PairInput {
		if p.Refused != "" {
			saw("pair", "refused "+p.Refused)
		}
	}
	calls := map[string][]string{"pair": {"pair"}, "on": {"on", "127.0.0.2:1", "@"}, "off": {"off"}, "list": {"list"},
		"revoke": {"revoke", "phone-1", d1}, "reset": {"reset"}}
	if len(calls) != len(vectors().Commands) {
		t.Fatal("another command")
	}
	for cmd, args := range calls {
		run := func(prepare func(dir string, a *admin)) {
			dir := world(t, up(devLine(d1, "phone-1", "x")))
			put(t, dir, lockFile, "")
			a := testAdmin(dir)
			prepare(dir, a)
			out, _ := command(a, input(d1, "phone-1", "y", ""), args...)
			saw(cmd, word(t, out))
		}
		run(func(dir string, _ *admin) { chmod(t, filepath.Join(dir, netDir), 0o770) })
		run(func(_ string, a *admin) { a.step = func(string) error { return errInjected } })
		run(func(dir string, a *admin) {
			a.lockWait = 0
			unlock, err := testAdmin(dir).lock()
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(unlock)
		})
		for name, f := range map[string]func(dir string, a *admin) error{
			"before sync crd/net/":    func(string, *admin) error { return errInjected },
			"after sync /":            func(string, *admin) error { return errInjected },
			"after rename crd-net.on": func(string, *admin) error { return errInjected },
			"before open":             func(_ string, a *admin) error { a.start = time.Now().Add(-time.Hour); return nil },
			"after sync crd-net.on.tmp": func(dir string, _ *admin) error {
				put(t, dir, offFile, "@off")
				return nil
			},
		} {
			run(func(dir string, a *admin) {
				a.step = func(at string) error {
					if at == name {
						return f(dir, a)
					}
					return nil
				}
			})
		}
	}
	for cmd, c := range vectors().Commands {
		promised := map[string]bool{"refused usage": true}
		for _, r := range c.Refusals {
			promised["refused "+r] = true
		}
		for _, r := range c.Unknowns {
			promised["unknown "+r] = true
		}
		for a := range promised {
			if !seen[cmd][a] && a != "refused usage" {
				t.Errorf("%s never answers %q", cmd, a)
			}
		}
		for a := range seen[cmd] {
			if strings.Contains(a, " ") && !promised[a] {
				t.Errorf("%s answers %q", cmd, a)
			}
		}
	}
}

// settle counts from the end of the input: a slow user is not a command that was held up.
func TestSlowInput(t *testing.T) {
	dir := world(t, up(""))
	a := testAdmin(dir)
	a.settle, a.stdin = 2*time.Second, time.Minute
	var out strings.Builder
	a.run([]string{"pair"}, &overtaken{strings.NewReader(input(pinOfVec("device-1"), "phone-1", "x", "")),
		func() { time.Sleep(2100 * time.Millisecond) }}, &out)
	if word(t, out.String()) != "paired" {
		t.Fatal(out.String())
	}
}
