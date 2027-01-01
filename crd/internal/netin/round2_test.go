package netin

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"slices"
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

// TestPlacesOfTheSilent: a direct address with too many silent ones loses its oldest, and no other does.
func TestPlacesOfTheSilent(t *testing.T) {
	f, from := rated(t, Limits{})
	from.Store("198.51.100.8")
	addr := f.addr()
	known := mustConnect(t, addr, deviceConfig(t, "device-1"))
	other := silent(t, addr) // the oldest of all
	f.waitUnknown(1)
	from.Store("198.51.100.9")
	own := f.silents(1, maxPerAddr)
	next := silent(t, addr)
	f.waitRejected(rejFull, 1)
	if stillOpen(own[0]) || !stillOpen(own[1]) || !stillOpen(next) || !stillOpen(other) {
		t.Error("not the oldest of its own address gave way")
	}
	if n := f.s.Status().Unknown; n != 1+maxPerAddr {
		t.Errorf("%d unknown connections", n)
	}
	from.Store("198.51.100.10")
	mustConnect(t, addr, deviceConfig(t, "device-1")).echoes(t)
	known.echoes(t)
}

// silents opens n connections that say nothing beside the have others.
func (f *fix) silents(have, n int) (all []net.Conn) {
	f.t.Helper()
	for range n {
		all = append(all, silent(f.t.(*testing.T), f.addr()))
	}
	f.waitUnknown(have + n)
	return all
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

// TestFullTunnel: in the tunnel the oldest silent one goes, but not before it had its time; until then new ones are refused.
func TestFullTunnel(t *testing.T) {
	f := start(t, nil)
	all := f.silents(0, maxSilent)
	stay := func(d time.Duration) { // all of them came so long ago, the first one d
		f.s.locked(func() {
			for _, u := range f.s.unknown {
				u.since = time.Now()
			}
			f.s.unknown[0].since = time.Now().Add(-d)
		})
	}
	stay(300 * time.Millisecond)
	c, err := net.Dial("tcp4", f.addr()) // the reset may come before Dial is done
	if err == nil {
		defer c.Close()
	}
	if err == nil && stillOpen(c) || !stillOpen(all[0]) {
		t.Error("a young one gave way")
	}
	stay(500 * time.Millisecond) // a second would refuse a device from 256 silent ones a second on
	if !stillOpen(silent(t, f.addr())) || stillOpen(all[0]) || !stillOpen(all[1]) || !stillOpen(all[maxSilent-1]) {
		t.Error("not the oldest gave way")
	}
	if n := f.s.Status().Unknown; n != maxSilent {
		t.Errorf("%d unknown connections", n)
	}
}

// TestTunnelAndDirectPlacesAreApart: a full tunnel costs the direct addresses no place, nor the other way round.
func TestTunnelAndDirectPlacesAreApart(t *testing.T) {
	f, from := rated(t, Limits{})
	from.Store("127.0.0.1")
	f.silents(0, maxSilent)
	for i := range maxSilent / maxPerAddr {
		from.Store(fmt.Sprintf("198.51.100.%d", 1+i))
		f.silents(maxSilent+i*maxPerAddr, maxPerAddr)
	}
	if n := f.rejected(rejFull); n != 0 {
		t.Fatalf("%d closed", n)
	}
	from.Store("192.0.2.9")
	mustConnect(t, f.addr(), deviceConfig(t, "device-1")).echoes(t)
	f.s.locked(func() { f.s.unknown[0].since = time.Now().Add(-minStay) })
	from.Store("127.0.0.1")
	mustConnect(t, f.addr(), deviceConfig(t, "device-2")).echoes(t)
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

// TestSilentOnesFromManyAddresses: with all direct places taken the address that holds the most loses its oldest one, at
// any age; one that holds a single older one keeps it.
func TestSilentOnesFromManyAddresses(t *testing.T) {
	f, from := rated(t, Limits{})
	single := f.silents(0, 1)[0]
	var first net.Conn
	for i := range 17 {
		from.Store(fmt.Sprintf("203.0.113.%d", 1+i))
		if c := f.silents(1+15*i, 15)[0]; i == 0 {
			first = c
		}
	}
	from.Store("198.51.100.99")
	next := silent(t, f.addr())
	f.waitRejected(rejFull, 1)
	if n := f.s.Status().Unknown; n != maxSilent {
		t.Errorf("%d unknown connections", n)
	}
	if stillOpen(first) || !stillOpen(single) || !stillOpen(next) {
		t.Error("not the oldest of the address with the most gave way")
	}
}

// dribble is a socket whose peer reads slowly: every write takes a while, then the deadline is over and take(i) bytes went.
type dribble struct {
	memConn
	take   func(i int) int
	got    []byte
	writes int
	fresh  bool // a deadline was set since the last write
	end    time.Time
}

func (d *dribble) SetWriteDeadline(time.Time) error { d.fresh = true; return nil }

func (d *dribble) Write(p []byte) (int, error) {
	if !d.fresh || time.Now().After(d.end) { // the first write without a new deadline fails, and no test hangs
		return 0, net.ErrClosed
	}
	time.Sleep(20 * time.Millisecond)
	d.fresh = false
	d.writes++
	n := min(d.take(d.writes), len(p))
	d.got = append(d.got, p[:n]...)
	if n == len(p) {
		return n, nil
	}
	return n, os.ErrDeadlineExceeded
}

// TestSlowReaderIsNotCutOff: a write goes on as long as the peer takes a little now and then, sends every byte once, and
// ends when nothing went for the whole time. The time of the test is far from both limits: a busy box may slow it down.
func TestSlowReaderIsNotCutOff(t *testing.T) {
	said := make([]byte, 5000)
	for i := range said {
		said[i] = byte(i % 251)
	}
	write := func(wait time.Duration, take func(i int) int) (*dribble, int, error, time.Duration) {
		d := &dribble{take: take, end: time.Now().Add(20 * time.Second)}
		raw := newRaw(d)
		_ = raw.SetWriteDeadline(time.Now().Add(wait))
		from := time.Now()
		n, err := raw.Write(said)
		return d, n, err, time.Since(from)
	}
	slowly := func(i int) int { return 100 * (i % 2) } // nothing every other time: 100 writes, 2 s
	if d, n, err, took := write(1500*time.Millisecond, slowly); err != nil || n != len(said) || !bytes.Equal(d.got, said) || took < 1500*time.Millisecond {
		t.Errorf("a slow reader: %d bytes, %v after %v, %d of them arrived", n, err, took, len(d.got))
	}
	stops := func(i int) int { return 100 * max(0, 4-i) } // 600 bytes, then nothing
	if d, n, err, took := write(300*time.Millisecond, stops); !errors.Is(err, os.ErrDeadlineExceeded) || n != 600 || len(d.got) != 600 || took < 300*time.Millisecond {
		t.Errorf("one that stopped: %d bytes, %v after %v", n, err, took)
	}
	d := &dribble{take: slowly, end: time.Now().Add(20 * time.Second)}
	raw := newRaw(d)
	_ = raw.SetWriteDeadline(time.Now().Add(time.Minute))
	_ = raw.SetWriteDeadline(time.Time{}) // no limit: the error of the socket is the caller's
	if n, err := raw.Write(said); n != 100 || !errors.Is(err, os.ErrDeadlineExceeded) || d.writes != 1 {
		t.Errorf("without a limit: %d bytes, %v, %d writes", n, err, d.writes)
	}
}

// TestKnownAddressesDoNotTakeAllPlaces: one that holds more than a device may is passed over no longer, so a new device
// behind its ClientHello stays.
func TestKnownAddressesDoNotTakeAllPlaces(t *testing.T) {
	s := New(Config{})
	s.rate.passed(addrN(1), "a", time.Now())
	s.rate.passed(addrN(2), "b", time.Now())
	put := func(from netip.Addr) *unknown {
		u := &unknown{raw: newRaw(&memConn{}), from: from, hello: true}
		if !s.place(u) {
			t.Fatal("refused")
		}
		return u
	}
	device := put(addrN(3))
	first := put(addrN(1))
	for range maxPerAddr - 1 {
		put(addrN(1))
	}
	for len(s.unknown) < maxGreeted {
		put(addrN(2))
	}
	put(addrN(2))
	if len(s.unknown) != maxGreeted || !slices.Contains(s.unknown, device) || slices.Contains(s.unknown, first) {
		t.Fatalf("%d places, the device has its own: %v, the oldest of the crowd too: %v", len(s.unknown),
			slices.Contains(s.unknown, device), slices.Contains(s.unknown, first))
	}
}

// TestKnownAddressKeepsItsPlace: many strangers with one connection each do not push out a device that waits, whoever is
// older. When every address is known, the oldest connection goes.
func TestKnownAddressKeepsItsPlace(t *testing.T) {
	for _, all := range []bool{false, true} {
		f, from := rated(t, Limits{})
		from.Store("192.0.2.9")
		mustConnect(t, f.addr(), deviceConfig(t, "device-1")).echoes(t)
		device := f.silents(0, maxPerDev)
		var strangers []net.Conn
		for i := range maxSilent - maxPerDev {
			from.Store(fmt.Sprintf("198.51.100.%d", i))
			strangers = append(strangers, f.silents(maxPerDev+i, 1)...)
		}
		if all {
			f.s.rate.mu.Lock()
			for _, u := range f.s.unknown {
				f.s.rate.friends[u.from] = friend{"a", time.Now()}
			}
			f.s.rate.mu.Unlock()
		}
		from.Store("203.0.113.1")
		next := silent(t, f.addr())
		f.waitRejected(rejFull, 1)
		if stillOpen(device[0]) == all || !stillOpen(device[1]) || !stillOpen(device[2]) || stillOpen(strangers[0]) != all || !stillOpen(strangers[1]) || !stillOpen(next) {
			t.Errorf("all known %v: the wrong one gave way", all)
		}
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
