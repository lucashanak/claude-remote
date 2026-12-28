package netin

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// TestNothingIsReadAfterTheEnd: the device sent thousands of short commands ahead and the handler lags behind. TLS has
// them in memory already, but after a revocation or a switch-off the handler gets none of them.
func TestNothingIsReadAfterTheEnd(t *testing.T) {
	for name, end := range map[string]func(*fix){
		"revoked":     func(f *fix) { f.put(devicesFile, onlySecond()) },
		"crd-net.off": func(f *fix) { f.put("crd-net.off", "") },
	} {
		t.Run(name, func(t *testing.T) {
			lagging, goOn := make(chan struct{}), make(chan struct{})
			type result struct {
				n    int
				err  error
				done bool
			}
			after := make(chan result, 1)
			f := start(t, func(f *fix) {
				f.s.c.Handle = func(c *Conn) {
					c.Write([]byte(magic))
					time.Sleep(200 * time.Millisecond) // everything is in the kernel's buffer now
					b := make([]byte, 16<<10)
					io.ReadFull(c, b)
					io.ReadFull(c, b[:10])
					close(lagging)
					<-goOn
					var r result
					select {
					case <-c.Done():
						r.done = true
					default:
					}
					for r.err == nil {
						var n int
						n, r.err = c.Read(b)
						r.n += n
					}
					after <- r
				}
			})
			c := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
			c.Write(make([]byte, 16<<10))
			for range 1000 {
				c.Write([]byte("command 1\n"))
			}
			<-lagging
			end(f)
			eventually(t, 2*time.Second, "the end", func() bool { return f.s.Status().Known == 0 })
			close(goOn)
			if r := <-after; r.n != 0 || !r.done || r.err == nil {
				t.Errorf("after the end the handler read %d bytes, Done closed: %v, error %v", r.n, r.done, r.err)
			}
		})
	}
}

type closeProbe struct {
	memConn
	onClose func()
}

func (p *closeProbe) Close() error { p.onClose(); return nil }

// TestDoneComesFirst: whoever sees the connection closed sees Done closed too.
func TestDoneComesFirst(t *testing.T) {
	var c *Conn
	closes := 0
	c = &Conn{raw: newRaw(&closeProbe{onClose: func() {
		closes++
		select {
		case <-c.Done():
		default:
			t.Error("TCP was closed before Done")
		}
	}})}
	select {
	case <-c.Done():
		t.Error("Done is closed on a live connection")
	default:
	}
	c.Kill()
	c.Kill()
	if closes != 1 {
		t.Errorf("closed %d times", closes)
	}
}

// TestDeadConnectionsDoNotLockOut: a phone whose old connections hang gets in every time, also when their handlers
// never end, but those left behind are bounded. All that makes one line in the log.
func TestDeadConnectionsDoNotLockOut(t *testing.T) {
	t.Run("handlers end", func(t *testing.T) {
		f := start(t, nil)
		for range 5 * maxPerDev {
			mustConnect(t, f.addr(), deviceConfig(t, "device-1")).echoes(t)
		}
		f.waitRejected(logReplaced, 4*maxPerDev)
		time.Sleep(3 * tick)
		if n := strings.Count(strings.Join(f.logged(), "\n"), "class replaced"); n != 1 {
			t.Errorf("%d lines", n)
		}
		eventually(t, 2*time.Second, "no handler left behind", func() bool {
			f.s.mu.Lock()
			defer f.s.mu.Unlock()
			return len(f.s.hanging) == 0 && len(f.s.known) == maxPerDev
		})
	})
	t.Run("handlers hang", func(t *testing.T) {
		release := make(chan struct{})
		free := sync.OnceFunc(func() { close(release) })
		t.Cleanup(free)
		var running atomic.Int32
		f := start(t, func(f *fix) {
			f.s.c.Handle = func(c *Conn) {
				running.Add(1)
				defer running.Add(-1)
				c.Write([]byte(magic))
				<-release
			}
		})
		for range maxPerDev + maxHanging {
			mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
		}
		for range 3 {
			if _, err := connect(t, f.addr(), deviceConfig(t, "device-1")); err == nil {
				t.Error("handlers pile up without a bound")
			}
		}
		f.waitRejected(rejHanging, 3)
		if n := running.Load(); n != maxPerDev+maxHanging {
			t.Errorf("%d handlers run", n)
		}
		mustConnect(t, f.addr(), deviceConfig(t, "device-2")) // another device is not concerned
		free()
		eventually(t, 2*time.Second, "all handlers ended", func() bool { return running.Load() == 0 })
		mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	})
}

// fromListener makes every connection come from the address set last.
type fromListener struct {
	net.Listener
	from *atomic.Value
}

type fromConn struct {
	net.Conn
	addr net.Addr
}

func (c fromConn) RemoteAddr() net.Addr { return c.addr }

func (l fromListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	return fromConn{c, &net.TCPAddr{IP: net.ParseIP(l.from.Load().(string)), Port: 1234}}, nil
}

func silent(t *testing.T, addr string) net.Conn {
	t.Helper()
	c, err := net.Dial("tcp4", addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

// stillOpen: the server has not closed c.
func stillOpen(c net.Conn) bool {
	c.SetReadDeadline(time.Now().Add(100 * time.Millisecond))
	_, err := c.Read(make([]byte, 1))
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

func (f *fix) waitUnknown(n int) {
	f.t.Helper()
	eventually(f.t, 2*time.Second, "unknown connections", func() bool { return f.s.Status().Unknown == n })
}

// TestOneAddressHasThreeUnknown: the fourth one is refused, or takes the place of the oldest of the same address; the
// places of others are not touched.
func TestOneAddressHasThreeUnknown(t *testing.T) {
	var from atomic.Value
	from.Store("192.168.7.8")
	f := start(t, func(f *fix) {
		listen := f.s.listen
		f.s.listen = func(addr string) (net.Listener, error) { ln, err := listen(addr); return fromListener{ln, &from}, err }
	})
	addr := f.addr()
	other := silent(t, addr)
	f.waitUnknown(1)
	from.Store("192.168.7.9")
	var own []net.Conn
	for i := range maxPerAddr {
		own = append(own, silent(t, addr))
		f.waitUnknown(2 + i)
	}
	if stillOpen(silent(t, addr)) {
		t.Error("a fourth unknown connection of one address was let in")
	}
	f.waitRejected(rejFull, 1)
	time.Sleep(evictAge)
	next := silent(t, addr)
	f.waitRejected(rejFull, 2)
	if stillOpen(own[0]) || !stillOpen(own[1]) || !stillOpen(own[2]) || !stillOpen(next) || !stillOpen(other) {
		t.Error("not the oldest of the same address gave way")
	}
	from.Store("192.168.7.10")
	mustConnect(t, addr, deviceConfig(t, "device-1")).echoes(t)
	if n := f.s.Status().Unknown; n != 1+maxPerAddr {
		t.Errorf("%d unknown connections", n)
	}
}

// TestLogThatPanics: each panic costs its own line.
func TestLogThatPanics(t *testing.T) {
	var calls atomic.Int32
	f := start(t, func(f *fix) {
		f.s.rep.log = func(ev string, kv ...any) {
			if calls.Add(1) <= 2 {
				panic("log")
			}
			f.log(ev, kv...)
		}
	})
	mustConnect(t, f.addr(), deviceConfig(t, "device-1")) // net-open is lost
	k, _ := newKey(t)
	connect(t, f.addr(), clientConfig(certOf(t, k))) // so is this summed line
	eventually(t, 2*time.Second, "two lost lines", func() bool { return calls.Load() == 2 })
	f.put("crd-net.off", "")
	eventually(t, 2*time.Second, "a line after the panics", func() bool {
		return strings.Contains(strings.Join(f.logged(), "\n"), "net-closed why crd-net.off")
	})
}

// TestPeerThatDoesNotReadTheEnd: the handler returned and the end of TLS cannot be sent. The place is free in a second.
func TestPeerThatDoesNotReadTheEnd(t *testing.T) {
	f := start(t, func(f *fix) {
		listen := f.s.listen
		f.s.listen = func(addr string) (net.Listener, error) { ln, err := listen(addr); return jamListener{ln}, err }
		f.s.c.Handle = func(c *Conn) {
			c.Write([]byte(magic))
			c.raw.Conn.(*jamConn).jam.Store(true)
		}
	})
	mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	eventually(t, 1500*time.Millisecond, "a free place", func() bool { return f.s.Status().Known == 0 })
}

// TestLastWords: what the handler wrote before it returned arrives, and after it the end of TLS, not a reset.
func TestLastWords(t *testing.T) {
	said := bytes.Repeat([]byte("bye\n"), 16<<10)
	f := start(t, func(f *fix) {
		f.s.c.Handle = func(c *Conn) {
			c.Write([]byte(magic))
			c.Write(said)
		}
	})
	c := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	time.Sleep(300 * time.Millisecond)
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	if b, err := io.ReadAll(c.r); err != nil || !bytes.Equal(b, said) {
		t.Errorf("%d bytes, %v", len(b), err)
	}
}

// TestSilenceOfAKnownDevice: the time limit of the handshake ends with the handshake.
func TestSilenceOfAKnownDevice(t *testing.T) {
	f := start(t, nil)
	c := mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	time.Sleep(handshakeTime + time.Second)
	c.echoes(t)
}

func TestYoungUnknownStay(t *testing.T) {
	f := start(t, nil)
	var all []net.Conn
	for i := range maxUnknown {
		all = append(all, silent(t, f.addr()))
		f.waitUnknown(i + 1)
	}
	if stillOpen(silent(t, f.addr())) {
		t.Error("a ninth unknown connection was let in")
	}
	// looked at together: one after the other they would grow old meanwhile
	if n := f.s.Status().Unknown; n != maxUnknown {
		t.Errorf("%d unknown connections", n)
	}
	for i, c := range all {
		if !stillOpen(c) {
			t.Errorf("number %d had to go within its first second", i)
		}
	}
}

func TestOldestUnknownGoes(t *testing.T) {
	f := start(t, nil)
	var all []net.Conn
	for i := range maxUnknown {
		all = append(all, silent(t, f.addr()))
		f.waitUnknown(i + 1)
	}
	time.Sleep(evictAge)
	if !stillOpen(silent(t, f.addr())) {
		t.Error("nobody gave way")
	}
	for i, c := range all {
		if stillOpen(c) != (i > 0) {
			t.Errorf("number %d: open %v", i, i == 0)
		}
	}
}

// TestPanicsAreSummed: a panic that peers can cause makes one line in 10 s, like a refusal.
func TestPanicsAreSummed(t *testing.T) {
	f := start(t, func(f *fix) { f.s.verified = func() { panic("EVILTEXT") } })
	for range 50 {
		if _, err := connect(t, f.addr(), deviceConfig(t, "device-1")); err == nil {
			t.Fatal("got in")
		}
	}
	eventually(t, 2*time.Second, "a line", func() bool { return strings.Contains(strings.Join(f.logged(), "\n"), "net-panic") })
	time.Sleep(2 * tick)
	if n := strings.Count(strings.Join(f.logged(), "\n"), "net-panic"); n != 1 {
		t.Errorf("%d lines for 50 panics", n)
	}
	if f.s.Status().Unknown != 0 {
		t.Error("a place was lost")
	}
}

// TestDoorReplacedDuringAHandshake: the accept loop died and the entry opened again while a device was proving its key.
// It has to come again, but nothing in the log says that places were short.
func TestDoorReplacedDuringAHandshake(t *testing.T) {
	var bad atomic.Bool
	var hold sync.Once
	f := start(t, func(f *fix) {
		listen := f.s.listen
		f.s.listen = func(addr string) (net.Listener, error) { ln, err := listen(addr); return badListener{ln, &bad}, err }
		f.s.verified = func() {
			hold.Do(func() {
				old := f.s.Status().Addr
				bad.Store(true)
				if c, err := net.Dial("tcp4", old); err == nil {
					defer c.Close()
				}
				eventually(t, 3*time.Second, "another listener", func() bool { return f.s.Status().Addr != old })
			})
		}
	})
	if _, err := connect(t, f.addr(), deviceConfig(t, "device-1")); err == nil {
		t.Error("got in through a door that is gone")
	}
	eventually(t, time.Second, "no unknown one", func() bool { return f.s.Status().Unknown == 0 })
	time.Sleep(50 * time.Millisecond)
	for _, reason := range []string{rejFull, rejUnknown, rejTLS} {
		if n := f.rejected(reason); n != 0 {
			t.Errorf("%d refusals of class %s", n, reason)
		}
	}
	mustConnect(t, f.addr(), deviceConfig(t, "device-1")).echoes(t)
}

// TestEndedHandlersGiveNoCredit: handlers that returned by themselves do not raise the bound for those that hang later.
func TestEndedHandlersGiveNoCredit(t *testing.T) {
	release := make(chan struct{})
	t.Cleanup(func() { close(release) })
	var hang atomic.Bool
	f := start(t, func(f *fix) {
		f.s.c.Handle = func(c *Conn) {
			c.Write([]byte(magic))
			if hang.Load() {
				<-release
			}
		}
	})
	for range 6 {
		mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
		eventually(t, 2*time.Second, "the end of the handler", func() bool { return f.s.Status().Known == 0 })
	}
	hang.Store(true)
	for range maxPerDev + maxHanging {
		mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	}
	if _, err := connect(t, f.addr(), deviceConfig(t, "device-1")); err == nil {
		t.Fatal("more handlers hang than the bound allows")
	}
	f.waitRejected(rejHanging, 1)
}

// TestEightUnknownFromTheLAN: the common limit holds for nine different addresses of the LAN too.
func TestEightUnknownFromTheLAN(t *testing.T) {
	var from atomic.Value
	from.Store("192.168.7.1")
	f := start(t, func(f *fix) {
		listen := f.s.listen
		f.s.listen = func(addr string) (net.Listener, error) { ln, err := listen(addr); return fromListener{ln, &from}, err }
	})
	addr := f.addr()
	for i := range maxUnknown {
		from.Store(fmt.Sprintf("192.168.7.%d", 1+i))
		silent(t, addr)
		f.waitUnknown(i + 1)
	}
	from.Store("192.168.7.99")
	silent(t, addr)
	// refused, or let in for the oldest when this took over a second: either way the limit was met and is kept
	f.waitRejected(rejFull, 1)
	if n := f.s.Status().Unknown; n != maxUnknown {
		t.Errorf("%d unknown connections", n)
	}
}

// TestPanicWithinAFlush: of two summed lines due at once, a log that panics loses one.
func TestPanicWithinAFlush(t *testing.T) {
	var got []string
	first := true
	r := newReporter(func(ev string, kv ...any) {
		if first {
			first = false
			panic("log")
		}
		got = append(got, ev)
	})
	r.reject(rejTLS, "")
	r.reject(rejALPN, "")
	r.flush(time.Now())
	if len(got) != 1 || got[0] != "net-reject" {
		t.Errorf("after the panic came %q", got)
	}
}

// TestDoneAfterTheHandler: Done is closed once the handler has returned, for the goroutines it left behind.
func TestDoneAfterTheHandler(t *testing.T) {
	got := make(chan *Conn, 1)
	f := start(t, func(f *fix) { f.s.c.Handle = func(c *Conn) { c.Write([]byte(magic)); got <- c } })
	mustConnect(t, f.addr(), deviceConfig(t, "device-1"))
	select {
	case <-(<-got).Done():
	case <-time.After(2 * time.Second):
		t.Error("Done is still open")
	}
}
