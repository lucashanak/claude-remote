package netin

import (
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

func deviceConfig(t testing.TB, name string) *tls.Config {
	return clientConfig(certOf(t, devKey(name)))
}

// onlySecond is the list without device-1.
func onlySecond() string {
	_, _, p2 := vecKey("device-2")
	return line(p2, "laptop1")
}

const promised = time.Second // the contract's limit for a revocation and for the switches

// TestSwitchesAndRevocationWithinASecond: whatever closes the entry or strikes a device ends its idle connection
// within a second, without a BYE and without the polite end of TLS.
func TestSwitchesAndRevocationWithinASecond(t *testing.T) {
	_, _, p1 := vecKey("device-1")
	for name, do := range map[string]func(*fix){
		"crd-net.off":      func(f *fix) { f.put("crd-net.off", "") },
		"on removed":       func(f *fix) { f.del(onFile) },
		"on broken":        func(f *fix) { f.put(onFile, "crd-net 1 0.0.0.0:1\n") },
		"key removed":      func(f *fix) { f.del(keyFile) },
		"list broken":      func(f *fix) { f.put(devicesFile, twoDevices()+"x\n") },
		"list empty":       func(f *fix) { f.put(devicesFile, "") },
		"list open to all": func(f *fix) { os.Chmod(f.path(devicesFile), 0o644) },
		"line removed":     func(f *fix) { f.put(devicesFile, onlySecond()) },
		"line renamed":     func(f *fix) { f.put(devicesFile, onlySecond()+line(p1, "phone-9")) },
		"other address":    func(f *fix) { f.put(onFile, "crd-net 1 127.0.0.1:8444\n") },
		"other key":        func(f *fix) { k, _, _ := vecKey("server-2"); f.put(keyFile, k) },
	} {
		t.Run(name, func(t *testing.T) {
			f := start(t, nil)
			c := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
			do(f)
			err, took := c.ends(t, 3*time.Second)
			if took > promised {
				t.Errorf("ended after %v", took)
			}
			if errors.Is(err, io.EOF) {
				t.Error("the connection got a polite end, so the server wrote to it")
			}
		})
	}
}

func TestRevocationLeavesTheOthers(t *testing.T) {
	f := start(t, nil)
	c1, c2 := mustConnect(t, f.addr(), deviceConfig(t, "device-1")), mustConnect(t, f.addr(), deviceConfig(t, "device-2"))
	f.put(devicesFile, onlySecond())
	c1.ends(t, 3*time.Second)
	c2.echoes(t)
	if _, err := connect(t, f.addr(), deviceConfig(t, "device-1")); err == nil {
		t.Error("a revoked device got in")
	}
	mustConnect(t, f.addr(), deviceConfig(t, "device-2")).echoes(t)
}

// TestSameSizeAndTimeIsRead: the list changes, its size and mtime do not.
func TestSameSizeAndTimeIsRead(t *testing.T) {
	f := start(t, nil)
	_, _, p1 := vecKey("device-1")
	_, other := newKey(t)
	when := time.Unix(1798329600, 0)
	f.put(devicesFile, line(p1, "phone-1"))
	os.Chtimes(f.path(devicesFile), when, when)
	c := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	time.Sleep(2 * tick)
	c.echoes(t)
	before, _ := os.Stat(f.path(devicesFile))
	w, err := os.OpenFile(f.path(devicesFile), os.O_WRONLY, 0) // in place: the same inode too
	if err != nil {
		t.Fatal(err)
	}
	w.WriteString(line(other, "phone-1"))
	w.Close()
	os.Chtimes(f.path(devicesFile), when, when)
	if after, _ := os.Stat(f.path(devicesFile)); after.Size() != before.Size() || !after.ModTime().Equal(before.ModTime()) {
		t.Fatal("the test did not keep size and mtime")
	}
	if _, took := c.ends(t, 3*time.Second); took > promised {
		t.Errorf("ended after %v", took)
	}
}

// jamListener hands out connections whose Write waits for Close once they are jammed: a full send buffer, whatever the
// kernel still squeezes in.
type jamListener struct{ net.Listener }

type jamConn struct {
	net.Conn
	jam    atomic.Bool
	closed chan struct{}
	once   sync.Once
}

func (l jamListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	return &jamConn{Conn: c, closed: make(chan struct{})}, nil
}

func (c *jamConn) Write(b []byte) (int, error) {
	if c.jam.Load() {
		<-c.closed
		return 0, net.ErrClosed
	}
	return c.Conn.Write(b)
}

func (c *jamConn) Close() error {
	c.once.Do(func() { close(c.closed) })
	return c.Conn.Close()
}

// TestRevokedWhileWritingIsStuck: the peer reads nothing. Three connections are stuck in Write over a full kernel
// buffer; three wait in Read with nothing more to be sent, where the polite end of TLS would wait for its alert.
func TestRevokedWhileWritingIsStuck(t *testing.T) {
	var stuck, ended atomic.Int32
	var last atomic.Int64
	f := start(t, func(f *fix) {
		listen := f.s.listen
		f.s.listen = func(addr string) (net.Listener, error) { ln, err := listen(addr); return jamListener{ln}, err }
		f.s.c.Handle = func(c *Conn) {
			c.Write([]byte(magic))
			b := make([]byte, 64<<10)
			if c.Dev == "laptop1" {
				c.raw.Conn.(*jamConn).jam.Store(true)
				stuck.Add(1)
				c.Read(b)
			} else {
				time.AfterFunc(time.Second, func() { stuck.Add(1) })
				for err := error(nil); err == nil; {
					_, err = c.Write(b)
				}
			}
			last.Store(time.Now().UnixNano())
			ended.Add(1)
		}
	})
	for range 3 {
		mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
		mustConnect(t, f.addr(), deviceConfig(t, "device-2"))
	}
	eventually(t, 5*time.Second, "six stuck connections", func() bool { return stuck.Load() == 6 })
	if n := ended.Load(); n != 0 {
		t.Fatalf("%d ended by themselves", n)
	}
	from := time.Now()
	_, pin := newKey(t)
	f.put(devicesFile, line(pin, "new"))
	eventually(t, 8*time.Second, "the end of all six", func() bool { return ended.Load() == 6 })
	if took := time.Unix(0, last.Load()).Sub(from); took > promised {
		t.Errorf("the last one ended after %v", took)
	}
}

// TestRevokedBetweenHandshakeAndRegistration: the key was good during the handshake and is struck before the
// connection is registered.
func TestRevokedBetweenHandshakeAndRegistration(t *testing.T) {
	for name, strike := range map[string]func(f *fix) (done func() bool){
		"line removed": func(f *fix) func() bool {
			f.put(devicesFile, onlySecond())
			return func() bool { return f.s.Status().Devices == 1 }
		},
		"entry closed": func(f *fix) func() bool {
			f.put("crd-net.off", "")
			return func() bool { return !f.s.Status().Open }
		},
		"closed and opened again": func(f *fix) func() bool {
			f.put(onFile, "crd-net 1 127.0.0.1:8444\n")
			old := f.s.Status().Addr
			return func() bool { st := f.s.Status(); return st.Open && st.Addr != old }
		},
	} {
		t.Run(name, func(t *testing.T) {
			f := start(t, func(f *fix) {
				f.s.verified = func() { eventually(t, 3*time.Second, "the change in force", strike(f)) }
			})
			if _, err := connect(t, f.addr(), deviceConfig(t, "device-1")); err == nil {
				t.Error("got in")
			}
			time.Sleep(100 * time.Millisecond)
			if n, st := f.handlerCalls(), f.s.Status(); n != 0 || st.Known != 0 || st.Unknown != 0 {
				t.Errorf("handler ran %d times, %+v", n, st)
			}
		})
	}
}

// TestCrdOffLeavesTimeForBye: crd.off closes the listener at once; a live connection may still be told, for offGrace.
func TestCrdOffLeavesTimeForBye(t *testing.T) {
	bye := make(chan struct{})
	f := start(t, func(f *fix) {
		f.s.c.Handle = func(c *Conn) {
			c.Write([]byte(magic))
			<-bye
			c.Write([]byte("BYE\n"))
			c.Read(make([]byte, 1))
		}
	})
	addr := f.addr()
	c := mustConnect(t, addr, deviceConfig(t, "device-1"))
	silent, err := net.Dial("tcp4", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	eventually(t, time.Second, "the silent one", func() bool { return f.s.Status().Unknown == 1 })
	from := time.Now()
	f.put("crd.off", "")
	eventually(t, promised, "a closed entry", func() bool { return !f.s.Status().Open })
	if _, err := net.Dial("tcp4", addr); err == nil {
		t.Error("the listener still accepts")
	}
	silent.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	if _, err := silent.Read(make([]byte, 1)); errors.Is(err, os.ErrDeadlineExceeded) {
		t.Error("an unknown connection survived crd.off")
	}
	time.Sleep(time.Until(from.Add(4500 * time.Millisecond)))
	close(bye)
	if s, err := c.r.ReadString('\n'); s != "BYE\n" {
		t.Fatalf("got %q, %v", s, err)
	}
	f.del("crd.off") // the way back does not save who has been told to go
	c.ends(t, 3*time.Second)
	if took := time.Since(from); took < offGrace-100*time.Millisecond || took > offGrace+time.Second {
		t.Errorf("ended after %v", took)
	}
	mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
}

func TestCrdOffIsNoGraceForOthers(t *testing.T) {
	f := start(t, nil)
	c1, c2 := mustConnect(t, f.addr(), deviceConfig(t, "device-1")), mustConnect(t, f.addr(), deviceConfig(t, "device-2"))
	f.put(devicesFile, onlySecond())
	f.put("crd.off", "")
	if _, took := c1.ends(t, 3*time.Second); took > promised {
		t.Errorf("a revoked device ended after %v", took)
	}
	f.put("crd-net.off", "")
	if _, took := c2.ends(t, 3*time.Second); took > promised {
		t.Errorf("crd-net.off after crd.off took %v", took)
	}
}

// TestSilentCrowd: more connections than there are places do not keep a device out for longer than 2 s
// when none of them says anything.
func TestSilentCrowd(t *testing.T) {
	f := start(t, nil)
	addr := f.addr()
	for range maxSilent + 100 {
		c, err := net.Dial("tcp4", addr)
		if errors.Is(err, syscall.ECONNRESET) { // refused before Dial was done
			continue
		}
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
	}
	if n := f.s.Status().Unknown; n > maxSilent {
		t.Errorf("%d unknown connections at once", n)
	}
	cfg := deviceConfig(t, "device-1")
	var c *client
	took := eventually(t, 2*time.Second, "a listed device in", func() bool {
		var err error
		c, err = connect(t, addr, cfg)
		return err == nil
	})
	c.echoes(t)
	t.Logf("in after %v", took)
	if f.rejected(rejFull) < 100 {
		t.Errorf("%d refused for want of a place", f.rejected(rejFull))
	}
}

func TestPlacesOfKnownDevices(t *testing.T) {
	var list string
	var cfgs []*tls.Config
	for i := range 5 {
		k, pin := newKey(t)
		list += line(pin, fmt.Sprintf("d%d", i))
		cfgs = append(cfgs, clientConfig(certOf(t, k)))
	}
	f := start(t, func(f *fix) { f.put(devicesFile, list) })
	var first *client
	var ofFirst []*client
	for i := range maxKnown {
		c := mustConnect(t, f.addr(), cfgs[i/maxPerDev])
		if i == 0 {
			first = c
		}
		if i < maxPerDev {
			ofFirst = append(ofFirst, c)
		}
		if i == maxPerDev-1 {
			// the fifth one takes the place of the oldest and of no other
			fifth := mustConnect(t, f.addr(), cfgs[0])
			if _, took := first.ends(t, 3*time.Second); took > promised {
				t.Errorf("the oldest ended after %v", took)
			}
			f.waitRejected(logReplaced, 1)
			for _, c := range append(ofFirst[1:], fifth) {
				c.echoes(t)
			}
			first = fifth
		}
	}
	if _, err := connect(t, f.addr(), cfgs[4]); err == nil {
		t.Error("a 17th connection got in")
	}
	f.waitRejected(rejFull, 1)
	last := mustConnect(t, f.addr(), cfgs[3]) // in a full house a device still replaces its own
	last.echoes(t)
	if n := f.s.Status().Known; n != maxKnown {
		t.Errorf("%d known connections", n)
	}
	for _, c := range append(ofFirst[1:], first) { // older than any of that device
		c.echoes(t)
	}
	first.Close()
	eventually(t, 2*time.Second, "a free place", func() bool { return f.s.Status().Known == maxKnown-1 })
	mustConnect(t, f.addr(), cfgs[4]).echoes(t)
}

// TestHandlerThatHangs: neither the switch nor the revocation nor the end of Run waits for it, and its place is free.
func TestHandlerThatHangs(t *testing.T) {
	release := make(chan struct{})
	t.Cleanup(func() { close(release) })
	f := start(t, func(f *fix) {
		f.s.c.Handle = func(c *Conn) {
			if c.Dev == "phone-1" {
				c.Write([]byte(magic))
				<-release
				return
			}
			echo(c)
		}
	})
	var hung []*client
	for range maxPerDev {
		hung = append(hung, mustConnect(t, f.addr(), deviceConfig(t, "device-1")))
	}
	other := mustConnect(t, f.addr(), deviceConfig(t, "device-2"))
	f.put(devicesFile, onlySecond())
	if _, took := hung[0].ends(t, 5*time.Second); took > promised {
		t.Errorf("the revocation took %v", took)
	}
	other.echoes(t)
	f.put(devicesFile, twoDevices())
	eventually(t, 2*time.Second, "the list back", func() bool { return f.s.Status().Devices == 2 })
	again := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	f.put("crd-net.off", "")
	if _, took := again.ends(t, 5*time.Second); took > promised {
		t.Errorf("crd-net.off took %v", took)
	}
	from := time.Now()
	f.stop()
	if took := time.Since(from); took > 2*stopWait {
		t.Errorf("Run ended after %v", took)
	}
}

func TestHandlerThatPanics(t *testing.T) {
	f := start(t, func(f *fix) {
		f.s.c.Handle = func(c *Conn) {
			if c.Dev == "phone-1" {
				panic("EVILTEXT")
			}
			echo(c)
		}
	})
	other := mustConnect(t, f.addr(), deviceConfig(t, "device-2"))
	for range 2 * maxPerDev {
		if _, err := connect(t, f.addr(), deviceConfig(t, "device-1")); err == nil {
			t.Fatal("greeted by a handler that panics")
		}
	}
	other.echoes(t)
	eventually(t, 2*time.Second, "its places free", func() bool { return f.s.Status().Known == 1 })
	eventually(t, 2*time.Second, "the log line", func() bool {
		return slices.ContainsFunc(f.logged(), func(l string) bool {
			return strings.HasPrefix(l, "net-panic in handler n ") && strings.Contains(l, "TestHandlerThatPanics")
		})
	})
	if all := strings.Join(f.logged(), "\n"); strings.Contains(all, "EVILTEXT") {
		t.Errorf("the text of the panic is in the log:\n%s", all)
	}
}

// TestLogThatHangs: the watcher does not wait for the log either.
func TestLogThatHangs(t *testing.T) {
	release := make(chan struct{})
	t.Cleanup(func() { close(release) })
	f := start(t, func(f *fix) { f.s.rep.log = func(string, ...any) { <-release } })
	c := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	f.put("crd-net.off", "")
	if _, took := c.ends(t, 5*time.Second); took > promised {
		t.Errorf("crd-net.off took %v", took)
	}
}

// TestWatcherThatPanics: the entry closes and comes back once the reason is gone.
func TestWatcherThatPanics(t *testing.T) {
	var bad atomic.Bool
	f := start(t, func(f *fix) {
		f.s.lstat = func(p string) (os.FileInfo, error) {
			if bad.Load() {
				panic("lstat")
			}
			return os.Lstat(p)
		}
	})
	c := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	bad.Store(true)
	if _, took := c.ends(t, 3*time.Second); took > promised {
		t.Errorf("ended after %v", took)
	}
	if st := f.s.Status(); st.Open || st.Why != whyPanic {
		t.Errorf("status %+v", st)
	}
	bad.Store(false)
	mustConnect(t, f.addr(), deviceConfig(t, "device-1")).echoes(t)
}

type badListener struct {
	net.Listener
	bad *atomic.Bool
}

func (l badListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if l.bad.Swap(false) {
		c.Close()
		panic("accept")
	}
	return c, err
}

// TestListenerComesBack: a failed listen is tried again, and an accept loop that panicked is replaced without a loss
// of the live connections.
func TestListenerComesBack(t *testing.T) {
	var fails, bad atomic.Bool
	fails.Store(true)
	f := start(t, func(f *fix) {
		listen := f.s.listen
		f.s.listen = func(addr string) (net.Listener, error) {
			if addr != "127.0.0.1:8443" {
				t.Errorf("asked to listen on %q", addr)
			}
			if fails.Load() {
				return nil, errors.New("no such address")
			}
			ln, err := listen(addr)
			return badListener{ln, &bad}, err
		}
	})
	eventually(t, 2*time.Second, "a failed listen", func() bool { return f.s.Status().Why == whyListen })
	fails.Store(false)
	first := f.addr()
	c := mustConnect(t, first, deviceConfig(t, "device-1"))
	bad.Store(true)
	connect(t, first, deviceConfig(t, "device-1"))
	eventually(t, 2*time.Second, "another listener", func() bool { a := f.s.Status().Addr; return a != "" && a != first })
	c.echoes(t)
	mustConnect(t, f.addr(), deviceConfig(t, "device-1")).echoes(t)
	if _, err := net.Dial("tcp4", first); err == nil {
		t.Error("the old listener still accepts")
	}
}

func tree(t *testing.T, dir string) (names []string) {
	filepath.WalkDir(dir, func(p string, _ fs.DirEntry, err error) error {
		if err != nil {
			t.Error(err)
		}
		names = append(names, p)
		return nil
	})
	return names
}

// TestMissingKeyIsNotMade: a new key would look like an attack to every device, so the entry stays closed.
func TestMissingKeyIsNotMade(t *testing.T) {
	f := start(t, func(f *fix) { f.del(keyFile) })
	before := tree(t, f.dir)
	time.Sleep(3 * tick)
	if st := f.s.Status(); st.Open || st.Why != whyKey {
		t.Errorf("status %+v", st)
	}
	if after := tree(t, f.dir); !slices.Equal(before, after) || slices.Contains(after, f.path(keyFile)) {
		t.Errorf("files before %q, after %q", before, after)
	}
}

// TestThousandRefusals: one line per class in 10 s, whatever comes, with nothing in it that the peer chose.
func TestThousandRefusals(t *testing.T) {
	f := start(t, nil)
	addr := f.addr()
	k, _ := newKey(t)
	stranger := clientConfig(certOf(t, k))
	stranger.ServerName = "eviltext.invalid"
	alpn := clientConfig(certOf(t, k))
	alpn.NextProtos = []string{"EVILTEXT"}
	from := time.Now()
	for i := range 1000 {
		switch i % 4 {
		case 0:
			connect(t, addr, stranger)
		case 1, 2:
			connect(t, addr, alpn)
		case 3:
			if raw, err := net.Dial("tcp4", addr); err == nil {
				raw.Write([]byte("EVILTEXT / HTTP/1.1\r\n\r\n"))
				io.Copy(io.Discard, raw)
				raw.Close()
			}
		}
	}
	time.Sleep(3 * tick)
	windows := 1 + int(time.Since(from)/logEvery)
	per := map[string]int{}
	for _, l := range f.logged() {
		if strings.Contains(strings.ToLower(l), "evil") {
			t.Errorf("the peer's text is in the log: %q", l)
		}
		if w := strings.Fields(l); w[0] == "net-reject" {
			per[w[2]]++
		}
	}
	for _, class := range []string{rejUnknown, rejALPN, rejTLS} {
		if per[class] < 1 || per[class] > windows {
			t.Errorf("%d lines of class %s in %d windows", per[class], class, windows)
		}
	}
	if len(f.logged()) > 1+4*windows {
		t.Errorf("%d lines", len(f.logged()))
	}
	eventually(t, 3*time.Second, "all counted", func() bool {
		return f.rejected(rejUnknown)+f.rejected(rejALPN)+f.rejected(rejTLS)+f.rejected(rejFull) == 1000
	})
}

// TestNothingIsLeft: after Run no goroutine and no descriptor stays, whatever state the connections were in.
func TestNothingIsLeft(t *testing.T) {
	fds := func() int {
		d, err := os.ReadDir("/proc/self/fd")
		if err != nil {
			t.Fatal(err)
		}
		return len(d)
	}
	runtime.GC()
	time.Sleep(50 * time.Millisecond)
	goroutines, files := runtime.NumGoroutine(), fds()
	f := start(t, nil)
	var mine []io.Closer
	live := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	mine = append(mine, live)
	struck := mustConnect(t, f.addr(), deviceConfig(t, "device-2"))
	mine = append(mine, struck)
	k, _ := newKey(t)
	connect(t, f.addr(), clientConfig(certOf(t, k)))
	_, _, p1 := vecKey("device-1")
	f.put(devicesFile, line(p1, "phone-1"))
	struck.ends(t, 2*time.Second)
	silent, err := net.Dial("tcp4", f.addr())
	if err != nil {
		t.Fatal(err)
	}
	mine = append(mine, silent)
	f.put("crd.off", "") // live waits for the end of its grace when Run ends
	eventually(t, 2*time.Second, "a closed entry", func() bool { return !f.s.Status().Open })
	from := time.Now()
	f.stop()
	if took := time.Since(from); took > stopWait/2 {
		t.Errorf("Run ended after %v", took)
	}
	live.ends(t, time.Second)
	for _, c := range mine {
		c.Close()
	}
	eventually(t, 2*time.Second, "no descriptor left", func() bool { return fds() <= files })
	defer func() {
		if t.Failed() {
			b := make([]byte, 1<<20)
			t.Logf("%s", b[:runtime.Stack(b, true)])
		}
	}()
	eventually(t, 2*time.Second, "no goroutine left", func() bool { return runtime.NumGoroutine() <= goroutines })
}

func TestRunRefusesNonsense(t *testing.T) {
	if Run(t.Context(), Config{Dir: "/x"}) == nil || Run(t.Context(), Config{Handle: echo}) == nil {
		t.Error("ran without Dir or Handle")
	}
	f := start(t, nil)
	f.addr()
	if f.s.Run(t.Context()) == nil {
		t.Error("ran twice")
	}
}
