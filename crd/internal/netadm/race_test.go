package netadm

import (
	"io"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"
)

func readyNow(t testing.TB, dir string) bool {
	t.Helper()
	return field(want(t, dir, "listed", "", "list"), "CRD_NET_ENTRY") == "ready"
}

// closers are the two commands that close, and what they answer.
var closers = []string{"off", "reset"}

// Whatever step an `on` is at when somebody switches off: once off or reset has answered that it is done, the entry stays
// closed, also after the `on` came to its end.
func TestOffAtEveryStepOfOn(t *testing.T) {
	line := devLine(pinOfVec("device-1"), "phone-1", "x")
	for _, closer := range closers {
		for name, off := range map[string]string{"was on": "", "was off": "@off", "was off by hand": "by hand"} {
			t.Run(closer+", "+name, func(t *testing.T) {
				for n := 1; ; n++ {
					files := up(line)
					if off != "" {
						files[offFile] = off
					}
					dir := world(t, files)
					a, i := testAdmin(dir), 0
					answers := make(chan string, 1)
					reached := false
					a.step = func(string) error {
						if i++; i != n {
							return nil
						}
						reached = true
						go func() {
							b := testAdmin(dir)
							b.lockWait = time.Minute
							b.settle = time.Minute
							out, _ := command(b, "", closer)
							answers <- out
						}()
						// it switches off without waiting for us; only its answer has to
						within(t, 20*time.Second, "the switch", func() bool {
							m, _ := testAdmin(dir).switchMark()
							return isNonce(m) && m+"\n" != offText
						})
						return nil
					}
					out, _ := command(a, "", "on", "127.0.0.2:8443", "@")
					if !reached {
						break
					}
					inContract(t, "on", word(t, out))
					if got := word(t, <-answers); got != closer {
						t.Fatalf("step %d: %s answers %s", n, closer, got)
					}
					if readyNow(t, dir) {
						t.Fatalf("step %d: open after %s was done; on said %s", n, closer, out)
					}
					if look(t, dir)[offFile] != "@off" {
						t.Fatalf("step %d: the switch is gone", n)
					}
				}
			})
		}
	}
}

// An `on` that waits for the lock is overtaken by an off or a reset; it then changes nothing.
func TestOnOvertaken(t *testing.T) {
	for _, closer := range closers {
		for name, off := range map[string]string{"was on": "", "was off": "@off"} {
			t.Run(closer+", "+name, func(t *testing.T) {
				files := up(devLine(pinOfVec("device-1"), "phone-1", "x"))
				if off != "" {
					files[offFile] = off
				}
				dir := world(t, files)
				a := testAdmin(dir)
				var after map[string]string
				a.step = func(name string) error {
					if name == "after sync crd/" { // the last thing before the lock
						want(t, dir, closer, "", closer)
						after = look(t, dir)
					}
					return nil
				}
				out, _ := command(a, "", "on", "127.0.0.2:8443", "@")
				if word(t, out) != "refused changed" || after == nil || !reflect.DeepEqual(look(t, dir), after) || readyNow(t, dir) {
					t.Fatalf("%s%v", out, look(t, dir))
				}
				if closer == "off" {
					want(t, dir, "on", "", "on", addr, "@") // a new one opens
				}
			})
		}
	}
}

// An `on` that waits for the lock compares when it has it, not before: an off that came meanwhile leaves the address alone too.
func TestOnWaitsForTheLock(t *testing.T) {
	for name, off := range map[string]string{"was on": "", "was off": "@off"} {
		t.Run(name, func(t *testing.T) {
			files := up(devLine(pinOfVec("device-1"), "phone-1", "x"))
			if off != "" {
				files[offFile] = off
			}
			dir := world(t, files)
			release := holdLock(t, dir)
			before, _ := testAdmin(dir).switchMark()
			on := waiting(t, testAdmin(dir), "", "on", "127.0.0.2:8443", before)
			closed := waiting(t, testAdmin(dir), "", "off")
			release()
			if got := word(t, <-on); got != "refused changed" {
				t.Errorf("on: %s", got)
			}
			if got := word(t, <-closed); got != "off" {
				t.Errorf("off: %s", got)
			}
			files[offFile] = "@off"
			if got := look(t, dir); !reflect.DeepEqual(got, files) {
				t.Error(got)
			}
		})
	}
}

// holdLock takes the lock that lies there now, or makes one.
func holdLock(t *testing.T, dir string) (release func()) {
	t.Helper()
	f, err := os.OpenFile(filepath.Join(dir, lockFile), os.O_RDONLY|os.O_CREATE, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		t.Fatal(err)
	}
	return func() { _ = f.Close() }
}

// opened counts how often this process has the lock of dir open, the file that has the name now.
func opened(t *testing.T, dir string) (n int) {
	t.Helper()
	fds, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		t.Fatal(err)
	}
	for _, fd := range fds {
		if to, err := os.Readlink("/proc/self/fd/" + fd.Name()); err == nil && to == filepath.Join(dir, lockFile) {
			n++
		}
	}
	return n
}

// waiting starts a command while the lock is held and comes back when it waits for that lock.
func waiting(t *testing.T, a *admin, stdin string, args ...string) (answer chan string) {
	t.Helper()
	answer = make(chan string, 1)
	before := opened(t, a.cr)
	a.lockWait, a.settle = time.Minute, time.Minute
	go func() {
		out, _ := command(a, stdin, args...)
		answer <- out
	}()
	within(t, 20*time.Second, "the wait for the lock", func() bool { return opened(t, a.cr) > before })
	return answer
}

// Somebody deletes the lock while a command waits for it. What it then gets is no lock: it has to wait for the new one.
func TestLockDeletedWhileWaiting(t *testing.T) {
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	line := devLine(d1, "phone-1", "x")
	for name, c := range map[string]struct {
		stdin, answer string
		args          []string
	}{
		"pair":   {input(d2, "mac.1", "x", ""), "paired", []string{"pair"}},
		"revoke": {"", "revoked", []string{"revoke", "phone-1", d1}},
		"on":     {"", "on", []string{"on", addr, "@"}},
		"off":    {"", "off", []string{"off"}},
		"reset":  {"", "reset", []string{"reset"}},
	} {
		t.Run(name, func(t *testing.T) {
			dir := world(t, up(line))
			lock := filepath.Join(dir, lockFile)
			first := holdLock(t, dir)
			answer := waiting(t, testAdmin(dir), c.stdin, c.args...)
			if err := unlink(lock); err != nil {
				t.Fatal(err)
			}
			second := holdLock(t, dir)
			first()
			// it finds out and opens the new one, or it goes on without a lock and answers
			within(t, 20*time.Second, "the move to the new lock", func() bool { return opened(t, dir) > 1 || len(answer) > 0 })
			if len(answer) > 0 {
				t.Fatalf("worked beside the one that has the lock: %s", <-answer)
			}
			second()
			if got := word(t, <-answer); got != c.answer {
				t.Fatal(got)
			}
		})
	}
	t.Run("deleted and not made again", func(t *testing.T) {
		dir := world(t, up(line))
		first := holdLock(t, dir)
		a, held := testAdmin(dir), 0
		a.step = func(name string) error { // whoever comes while it works has to find the lock it holds
			if name == "before rename "+devicesFile {
				held = opened(t, dir)
			}
			return nil
		}
		answer := waiting(t, a, "", "revoke", "phone-1", d1)
		if err := unlink(filepath.Join(dir, lockFile)); err != nil {
			t.Fatal(err)
		}
		first()
		if got := word(t, <-answer); got != "revoked" || held != 1 {
			t.Fatal(got, held)
		}
	})
	t.Run("one limit for all of them", func(t *testing.T) {
		dir := world(t, up(line))
		first := holdLock(t, dir)
		a := testAdmin(dir)
		a.lockWait = 5 * time.Second
		answer, begun := make(chan string, 1), time.Now()
		go func() {
			out, _ := command(a, "", "revoke", "phone-1", d1)
			answer <- out
		}()
		within(t, 4*time.Second, "the wait for the lock", func() bool { return opened(t, dir) > 1 })
		if err := unlink(filepath.Join(dir, lockFile)); err != nil {
			t.Fatal(err)
		}
		second := holdLock(t, dir)
		defer second()
		time.Sleep(time.Until(begun.Add(4 * time.Second)))
		first()
		got := word(t, <-answer)
		if d := time.Since(begun); got != "refused busy" || d > 8500*time.Millisecond {
			t.Fatalf("%s after %v", got, d)
		}
	})
}

// The number and the time of a file may come again, so its content counts as well.
func TestMarkHoldsTheContent(t *testing.T) {
	dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
	for name, text := range lookRaw(t, dir) {
		if k, ok := strings.CutPrefix(text, "@"); ok {
			text = string(keys()[k].pem)
		}
		if m := testAdmin(dir).mark(name); !strings.HasSuffix(m, text) {
			t.Errorf("%s: %q", name, m)
		}
	}
}

// The switch that appears between the lock and the opening stays, and the answer does not claim that nothing happened.
func TestOnMeetsAFreshSwitch(t *testing.T) {
	dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
	a := testAdmin(dir)
	a.step = func(name string) error {
		if name == "before open" {
			put(t, dir, offFile, "@off")
		}
		return nil
	}
	if out, _ := command(a, "", "on", "127.0.0.2:8443", "@"); word(t, out) != "unknown changed" || look(t, dir)[offFile] != "@off" {
		t.Fatalf("%s%v", out, look(t, dir))
	}
}

// The same when the user saw no switch at all: one made by hand in the last moment is not theirs to delete.
func TestOnDeletesOnlyWhatWasSeen(t *testing.T) {
	dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
	a := testAdmin(dir)
	a.step = func(name string) error {
		if name == "between the look and the deletion" {
			put(t, dir, offFile, "by hand")
		}
		return nil
	}
	out, _ := command(a, "", "on", addr, noSwitch)
	inContract(t, "on", word(t, out))
	if look(t, dir)[offFile] != "by hand" || readyNow(t, dir) {
		t.Fatalf("%s%v", out, look(t, dir))
	}
}

// An off that cannot get the lock has switched off, and says that it is not certain.
func TestOffsAtOnce(t *testing.T) {
	dir := world(t, up(""))
	done := make(chan string, 8)
	for range cap(done) {
		go func() {
			a := testAdmin(dir)
			a.lockWait = time.Minute
			out, _ := command(a, "", "off")
			done <- out
		}()
	}
	for range cap(done) {
		if out := <-done; word(t, out) != "off" {
			t.Error(out)
		}
	}
	if left, _ := filepath.Glob(filepath.Join(dir, "*"+tmpExt)); len(left) > 0 || look(t, dir)[offFile] != "@off" {
		t.Fatal(left, look(t, dir))
	}
}

func TestSweep(t *testing.T) {
	dir := world(t, up(""))
	put(t, dir, offFile+".old"+tmpExt, "")
	put(t, dir, offFile+".new"+tmpExt, "")
	old := time.Now().Add(-time.Hour)
	if err := os.Chtimes(filepath.Join(dir, offFile+".old"+tmpExt), old, old); err != nil {
		t.Fatal(err)
	}
	want(t, dir, "off", "", "off")
	left, _ := filepath.Glob(filepath.Join(dir, offFile+".*"))
	if len(left) != 1 || !strings.HasSuffix(left[0], ".new"+tmpExt) {
		t.Fatal(left)
	}
}

// A command that was held up may not undo what came after it.
func TestTooLate(t *testing.T) {
	d1 := pinOfVec("device-1")
	line := devLine(d1, "phone-1", "x")
	for name, c := range map[string]struct {
		at, answer string
		files      map[string]string
		stdin      string
		args       []string
	}{
		"pair":   {"before rename crd/net/devices", "refused busy", up(""), input(d1, "phone-1", "x", ""), []string{"pair"}},
		"revoke": {"before rename crd/net/devices", "refused busy", up(line), "", []string{"revoke", "phone-1", d1}},
		"on":     {"before rename crd-net.on", "refused busy", up(line), "", []string{"on", "127.0.0.2:1", "@"}},
		"on, opening": {"before open", "unknown busy",
			map[string]string{onFile: onText, offFile: "@off", keyFile: "@server-1", devicesFile: line}, "", []string{"on", "127.0.0.2:1", "@"}},
		"reset": {"before remove crd/net/devices", "unknown busy", up(line), "", []string{"reset"}},
	} {
		t.Run(name, func(t *testing.T) {
			dir := world(t, c.files)
			before := look(t, dir)
			a := testAdmin(dir)
			a.settle = 300 * time.Millisecond
			a.step = func(name string) error {
				if name == c.at {
					a.start = time.Now().Add(-time.Second)
				}
				return nil
			}
			out, _ := command(a, c.stdin, c.args...)
			if word(t, out) != c.answer {
				t.Fatal(out)
			}
			inContract(t, c.args[0], c.answer)
			got := look(t, dir)
			if strings.HasPrefix(c.answer, "refused") && !reflect.DeepEqual(got, before) || got[devicesFile] != before[devicesFile] ||
				before[offFile] != "" && got[offFile] == "" {
				t.Fatalf("%v became %v", before, got)
			}
		})
	}
}

// overtaken lets something happen between the beginning of a pair and its lock.
type overtaken struct {
	io.Reader
	first func()
}

func (r *overtaken) Read(p []byte) (int, error) {
	if r.first != nil {
		r.first()
		r.first = nil
	}
	return r.Reader.Read(p)
}

func TestPairOvertaken(t *testing.T) {
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	line := devLine(d1, "phone-1", "x")
	renew := func(dir string) { // everything is void, and the entry is open again with a new key
		want(t, dir, "reset", "", "reset")
		want(t, dir, "on", "", "on", addr, "@")
	}
	for name, c := range map[string]struct {
		list    string // "-" = none
		between func(dir string)
		answer  string
		shows   string
	}{
		"revoked": {line, func(dir string) { want(t, dir, "revoked", "", "revoke", "phone-1", d1) }, "refused changed", ""},
		"revoked and paired with another key": {line, func(dir string) {
			want(t, dir, "replaced", input(d2, "phone-1", "x", d1), "pair")
		}, "refused changed", d2},
		"moved to another dev": {line, func(dir string) {
			want(t, dir, "revoked", "", "revoke", "phone-1", d1)
			want(t, dir, "paired", input(d1, "phone-2", "x", ""), "pair")
		}, "refused changed", d1},
		"the same pairing came first": {"", func(dir string) { want(t, dir, "paired", input(d1, "phone-1", "x", ""), "pair") }, "paired", ""},
		"the same pairing came first and was revoked": {"", func(dir string) {
			want(t, dir, "paired", input(d1, "phone-1", "x", ""), "pair")
			want(t, dir, "revoked", "", "revoke", "phone-1", d1)
		}, "refused changed", ""},
		"replaced there and back": {devLine(d2, "phone-1", "x"), func(dir string) {
			want(t, dir, "replaced", input(d1, "phone-1", "x", d2), "pair")
			want(t, dir, "replaced", input(d2, "phone-1", "x", d1), "pair")
		}, "refused changed", d2},
		"another device":             {line, func(dir string) { want(t, dir, "paired", input(d2, "mac.1", "x", ""), "pair") }, "paired", ""},
		"another device, not listed": {"", func(dir string) { want(t, dir, "paired", input(d2, "mac.1", "x", ""), "pair") }, "refused changed", ""},
		"reset, no list before":      {"-", func(dir string) { renew(dir) }, "refused changed", ""},
		"the same pairing came first, then reset, no list before": {"-", func(dir string) {
			want(t, dir, "paired", input(d1, "phone-1", "x", ""), "pair")
			renew(dir)
		}, "refused changed", ""},
		"reset": {line, func(dir string) { renew(dir) }, "refused changed", ""},
		"reset, then another device": {"-", func(dir string) {
			renew(dir)
			want(t, dir, "paired", input(d2, "mac.1", "x", ""), "pair")
		}, "refused changed", ""},
		"reset, then the same pairing": {"-", func(dir string) {
			renew(dir)
			want(t, dir, "paired", input(d1, "phone-1", "x", ""), "pair")
		}, "paired", ""},
	} {
		t.Run(name, func(t *testing.T) {
			files := up(c.list)
			if c.list == "-" {
				delete(files, devicesFile)
			}
			dir := world(t, files)
			var after map[string]string
			var out strings.Builder
			replace := ""
			if strings.HasPrefix(c.list, d2) {
				replace = d2
			}
			testAdmin(dir).run([]string{"pair"}, &overtaken{strings.NewReader(input(d1, "phone-1", "x", replace)), func() {
				c.between(dir)
				after = look(t, dir)
			}}, &out)
			if word(t, out.String()) != c.answer || !strings.HasPrefix(field(out.String(), "CRD_NET_DEVICE"), c.shows) ||
				c.shows == "" && strings.Contains(out.String(), "DEVICE") {
				t.Fatal(out.String())
			}
			got := look(t, dir)
			if c.answer == "paired" { // its line moves to the end
				sorted := func(s string) string { return strings.Join(slices.Sorted(strings.Lines(s)), "") }
				got[devicesFile], after[devicesFile] = sorted(got[devicesFile]), sorted(after[devicesFile])
			}
			if !reflect.DeepEqual(got, after) {
				t.Fatalf("%v became %v", after, got)
			}
		})
	}
}

// Input that is complete only after the limit is refused, also when both are ready at once.
func TestLateInput(t *testing.T) {
	good := input(pinOfVec("device-1"), "phone-1", "x", "")
	for range 50 {
		dir := world(t, up(""))
		a := testAdmin(dir)
		a.stdin = 50 * time.Millisecond
		a.start = time.Now().Add(-time.Second)
		if out, _ := command(a, good, "pair"); word(t, out) != "refused incomplete" || look(t, dir)[devicesFile] != "" {
			t.Fatal(out)
		}
	}
}

// The disk that cannot sync: the repeated command finds its state in force and must not say that nothing changed.
func TestRepeatOnABadDisk(t *testing.T) {
	d1 := pinOfVec("device-1")
	for name, c := range map[string]struct {
		files map[string]string
		stdin string
		args  []string
	}{
		"pair":   {up(""), input(d1, "phone-1", "x", ""), []string{"pair"}},
		"revoke": {up(devLine(d1, "phone-1", "x")), "", []string{"revoke", "phone-1", d1}},
	} {
		t.Run(name, func(t *testing.T) {
			dir := world(t, c.files)
			for i := range 3 {
				a := testAdmin(dir)
				a.step = func(name string) error {
					if name == "before sync crd/net/" {
						return errInjected
					}
					return nil
				}
				if out, _ := command(a, c.stdin, c.args...); word(t, out) != "unknown io" {
					t.Fatalf("time %d: %s", i, out)
				}
			}
		})
	}
}

// full makes every new file impossible, as a disk without space or inodes: a directory without the right to write would
// also forbid the deletion.
func full(a *admin) { a.create = func(string) error { return syscall.ENOSPC } }

// An off that can write no new switch still closes, keeps the address where it can, and voids every `on` confirmed before.
func TestOffOnAFullDisk(t *testing.T) {
	line := devLine(pinOfVec("device-1"), "phone-1", "x")
	noSpace := func(a *admin) { // an inode is there, but nothing fits in
		a.create = func(path string) error {
			if strings.HasSuffix(path, tmpExt) {
				return syscall.ENOSPC
			}
			return nil
		}
	}
	for name, c := range map[string]struct {
		disk      func(*admin)
		off       string // before
		on, after string // crd-net.on and crd-net.off after
	}{
		"no inodes":              {full, "", "", onText},
		"no inodes, was off":     {full, "@off", onText, ""},
		"no inodes, off by hand": {full, "by hand", onText, "by hand"},
		"no space":               {noSpace, "", onText, ""},
		"no space, was off":      {noSpace, "@off", onText, ""},
		"no space, off by hand":  {noSpace, "by hand", onText, "by hand"},
		"no inodes, a directory": {full, "@dir", onText, "@dir"},
		"another off came meanwhile": {func(a *admin) {
			a.create = func(path string) error {
				if strings.HasSuffix(path, tmpExt) {
					return syscall.ENOSPC
				}
				return os.WriteFile(path, []byte(offText), 0o600)
			}
		}, "", onText, ""},
	} {
		for _, closer := range closers {
			t.Run(closer+", "+name, func(t *testing.T) {
				files := up(line)
				if c.off != "" {
					files[offFile] = c.off
				}
				dir := world(t, files)
				seen, _ := testAdmin(dir).switchMark()
				for range 2 { // and again
					a := testAdmin(dir)
					c.disk(a)
					out, _ := command(a, "", closer)
					got := look(t, dir)
					if off, there := got[offFile]; word(t, out) != closer || !there || off != c.after || got[onFile] != c.on || readyNow(t, dir) {
						t.Fatalf("%s%v", out, got)
					}
					if s := field(want(t, dir, "listed", "", "list"), "CRD_NET_SWITCH"); s != "?" {
						t.Fatalf("switch %s", s)
					}
				}
				if seen != someSwitch {
					want(t, dir, "refused changed", "", "on", addr, seen)
				}
				if closer == "off" && c.after != "@dir" {
					want(t, dir, "on", "", "on", addr, "?")
				}
			})
		}
	}
	for name, on := range map[string]string{"no address": "", "a directory for the address": "@dir"} { // nothing to rename
		files := map[string]string{keyFile: "@server-1", devicesFile: line}
		if on != "" {
			files[onFile] = on
		}
		for _, closer := range closers {
			dir := world(t, files)
			a := testAdmin(dir)
			full(a)
			if out, _ := command(a, "", closer); word(t, out) != "unknown io" || !reflect.DeepEqual(look(t, dir), files) {
				t.Errorf("%s, %s: %s%v", closer, name, out, look(t, dir))
			}
		}
	}
	// the kernel refuses the write itself
	dir := world(t, up(line))
	if out, _ := runChild(t, dir, "", []string{"off"}, 0, "NETADM_FSIZE=0"); word(t, out) != "off" {
		t.Fatal(out)
	}
	if got := look(t, dir); got[onFile] != onText || got[offFile] != "" || readyNow(t, dir) {
		t.Fatal(got)
	}
	if left, _ := filepath.Glob(filepath.Join(dir, "*"+tmpExt)); len(left) > 0 { // each one would take an inode
		t.Fatal(left)
	}
	// an `on` deletes the switch right before it is emptied: there is nothing to empty, and off closes in the next way
	for name, disk := range map[string]func(*admin){"no inodes": full, "no space": noSpace} {
		for _, closer := range closers {
			dir := world(t, up(line))
			put(t, dir, offFile, "@off")
			a, met := testAdmin(dir), 0
			disk(a)
			a.step = func(name string) error {
				if name == "between the look and the emptying" {
					met++
					want(t, dir, "on", "", "on", addr, "@")
				}
				return nil
			}
			out, _ := command(a, "", closer)
			if mark, _ := a.switchMark(); word(t, out) != closer || met != 1 || mark != someSwitch || readyNow(t, dir) {
				t.Errorf("%s, %s: %d, %s%v", closer, name, met, out, look(t, dir))
			}
		}
	}
}

// Only the switch the user saw is deleted, however the `on` was held up: here it is not even started yet.
func TestOnConfirmedBeforeTheLastOff(t *testing.T) {
	for _, closer := range closers {
		dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
		seen := func() string { return field(want(t, dir, "listed", "", "list"), "CRD_NET_SWITCH") }
		marks := []string{seen()}
		for range 3 {
			want(t, dir, closer, "", closer)
			marks = append(marks, seen())
		}
		last := marks[len(marks)-1]
		for _, m := range append(marks[:len(marks)-1], "?") {
			if m == last {
				t.Fatalf("two switches are %s", m)
			}
			want(t, dir, "refused changed", "", "on", addr, m)
			if seen() != last {
				t.Fatalf("on with %s took the switch away", m)
			}
		}
		want(t, dir, "on", "", "on", addr, last)
	}
}

// A user confirms the switch of an off that is still waiting for the lock. When that off then says that it is done, it is.
func TestOnBetweenTheSwitchAndTheAnswer(t *testing.T) {
	for _, closer := range closers {
		dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
		a, once := testAdmin(dir), true
		a.step = func(name string) error {
			if name == "after switch "+offFile && once {
				once = false
				want(t, dir, "on", "", "on", addr, "@")
			}
			return nil
		}
		if out, _ := command(a, "", closer); word(t, out) != closer || look(t, dir)[offFile] != "@off" || readyNow(t, dir) {
			t.Errorf("%s%v", out, look(t, dir))
		}
	}
}

// Of two offs at once the later answer counts as well: an `on` confirmed after the first one is void after the second.
func TestOffAfterAnotherOff(t *testing.T) {
	for _, closer := range closers {
		dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
		a, between := testAdmin(dir), ""
		a.step = func(name string) error {
			if name == "after switch "+offFile && between == "" {
				want(t, dir, "off", "", "off")
				between, _ = testAdmin(dir).switchMark()
			}
			return nil
		}
		if out, _ := command(a, "", closer); word(t, out) != closer {
			t.Fatal(out)
		}
		want(t, dir, "refused changed", "", "on", addr, between)
	}
}

// A switch that was written and never reads as written: an end, and no claim.
func TestOffThatCannotReadItsSwitch(t *testing.T) {
	for _, closer := range closers {
		dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
		a := testAdmin(dir)
		a.nonce = func() string { return "none of ours" }
		if out, _ := command(a, "", closer); word(t, out) != "unknown io" || readyNow(t, dir) {
			t.Errorf("%s%v", out, look(t, dir))
		}
	}
}

// The lock becomes unusable while an `on` that has it is about to delete the switch: off cannot wait for it, so it must
// not say that it is done.
func TestOffWithoutTheLock(t *testing.T) {
	if os.Getuid() == 0 {
		t.Skip("root opens everything")
	}
	for name, spoil := range map[string]func(t *testing.T, dir string){
		"lock without rights":     func(t *testing.T, dir string) { chmod(t, filepath.Join(dir, lockFile), 0) },
		"directory of the group":  func(t *testing.T, dir string) { chmod(t, filepath.Join(dir, netDir), 0o770) },
		"directory not writeable": func(t *testing.T, dir string) { chmod(t, filepath.Join(dir, netDir), 0) },
	} {
		t.Run(name, func(t *testing.T) {
			dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
			put(t, dir, offFile, "@off")
			a, said := testAdmin(dir), ""
			a.step = func(at string) error {
				if at == "between the look and the deletion" {
					spoil(t, dir)
					out, _ := command(testAdmin(dir), "", "off")
					said = word(t, out)
				}
				return nil
			}
			command(a, "", "on", addr, "@")
			chmod(t, filepath.Join(dir, netDir), 0o700)
			if said != "unknown io" {
				t.Fatalf("off said %q", said)
			}
		})
	}
}

func TestOffThatCannotDoAnything(t *testing.T) {
	if os.Getuid() == 0 {
		t.Skip("root writes everywhere")
	}
	dir := world(t, up(devLine(pinOfVec("device-1"), "phone-1", "x")))
	before := look(t, dir)
	chmod(t, dir, 0o500)
	defer chmod(t, dir, 0o700)
	for _, closer := range closers {
		want(t, dir, "refused io", "", closer)
		inContract(t, closer, "refused io")
	}
	if !reflect.DeepEqual(look(t, dir), before) || !readyNow(t, dir) {
		t.Fatal(look(t, dir))
	}
}

type panics struct{}

func (panics) Read([]byte) (int, error) { panic("reader") }

func TestReaderThatPanics(t *testing.T) {
	var out strings.Builder
	testAdmin(world(t, up(""))).run([]string{"pair"}, panics{}, &out)
	if word(t, out.String()) != "refused io" {
		t.Fatal(out.String())
	}
}

// reset must not report a key as deleted that still lies there.
func TestResetThatCannotDelete(t *testing.T) {
	if os.Getuid() == 0 {
		t.Skip("root deletes everything")
	}
	dir := world(t, up(""))
	want(t, dir, "off", "", "off") // makes the lock
	chmod(t, filepath.Join(dir, netDir), 0o500)
	want(t, dir, "unknown io", "", "reset")
	chmod(t, filepath.Join(dir, netDir), 0o700)
	if look(t, dir)[keyFile] != "@server-1" {
		t.Fatal("deleted after all")
	}
	// a directory with something in it, and nothing else is deleted either
	put(t, dir, devicesFile+"2/x", "")
	if err := unlink(filepath.Join(dir, devicesFile)); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(filepath.Join(dir, devicesFile+"2"), filepath.Join(dir, devicesFile)); err != nil {
		t.Fatal(err)
	}
	want(t, dir, "unknown bad-file", "", "reset")
	if got := look(t, dir); got[keyFile] != "@server-1" || got[devicesFile] != "@dir" {
		t.Fatal(got)
	}
}

// The first line stands there before the command does or waits for anything.
func TestBeginComesFirst(t *testing.T) {
	r, w := io.Pipe()
	in, feed := io.Pipe()
	defer feed.Close()
	a := testAdmin(world(t, up("")))
	a.stdin = time.Hour
	go func() {
		a.run([]string{"pair"}, in, w)
		w.Close()
	}()
	first := make(chan string, 1)
	go func() {
		b := make([]byte, len(begin))
		_, _ = io.ReadFull(r, b)
		first <- string(b)
	}()
	select {
	case b := <-first:
		if b != begin {
			t.Fatalf("%q", b)
		}
	case <-time.After(20 * time.Second):
		t.Fatal("nothing while the command waits for its input")
	}
	feed.Close()
	rest, _ := io.ReadAll(r)
	if string(rest) != "CRD_NET refused incomplete\nCRD_END\n" {
		t.Fatalf("%q", rest)
	}
	var out strings.Builder
	Refuse("no-home", &out)
	word(t, out.String())
}

// A lock nobody can open stops the others, never the switch.
func TestLockWithoutRights(t *testing.T) {
	if os.Getuid() == 0 {
		t.Skip("root opens everything")
	}
	dir := world(t, up(""))
	put(t, dir, lockFile, "")
	chmod(t, filepath.Join(dir, lockFile), 0)
	want(t, dir, "refused io", input(pinOfVec("device-1"), "phone-1", "x", ""), "pair")
	want(t, dir, "refused io", "", "on", addr, "@")
	want(t, dir, "unknown io", "", "off")
	if look(t, dir)[offFile] != "@off" {
		t.Fatal("not switched off")
	}
	want(t, dir, "unknown io", "", "reset")
}
