package netin

import (
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

func addrN(n int) netip.Addr { return netip.AddrFrom4([4]byte{10, 0, byte(n >> 8), byte(n)}) }

// passed asks n times at one moment.
func passed(t *throttle, a netip.Addr, n int, now time.Time) (ok int) {
	for range n {
		if t.allow(a, now) {
			ok++
		}
	}
	return ok
}

func TestRatePerAddressAndTotal(t *testing.T) {
	now := time.Now()
	th := newThrottle(Limits{})
	if n := passed(th, addrN(1), 1000, now); n != 10 {
		t.Fatalf("burst of one address: %d", n)
	}
	if n := passed(th, addrN(1), 1000, now.Add(time.Second)); n != 5 {
		t.Fatalf("one address in a second: %d", n)
	}
	if n := passed(th, addrN(1), 1000, now.Add(time.Hour)); n != 10 {
		t.Fatalf("one address after an hour: %d", n)
	}
	th = newThrottle(Limits{})
	all := func(now time.Time) (n int) {
		for a := range 20 {
			n += passed(th, addrN(a), 10, now)
		}
		return n
	}
	if n := all(now); n != 20 { // a third: the tunnel and the remembered ones have the rest
		t.Fatalf("burst of all: %d", n)
	}
	if n := all(now.Add(time.Second)); n != 10 {
		t.Fatalf("all in a second: %d", n)
	}
	if n := th.refused.Load(); n != 370 {
		t.Fatalf("%d refusals counted", n)
	}
}

// What one address is refused does not count against the others.
func TestRateRefusedAddressCostsTheOthersNothing(t *testing.T) {
	now := time.Now()
	th := newThrottle(Limits{})
	passed(th, addrN(1), 100000, now)
	if n := passed(th, addrN(2), 10, now); n != 10 {
		t.Fatalf("the other address got %d of 10", n)
	}
}

func TestRateMemoryIsBounded(t *testing.T) {
	now := time.Now()
	th := newThrottle(Limits{Total: Rate{1e9, 1e9}})
	for a := range 10000 {
		now = now.Add(time.Microsecond)
		th.allow(addrN(a), now)
		th.allow(addrN(60000), now) // seen all the time: never the one that is forgotten
	}
	if len(th.addrs) != maxAddrs {
		t.Fatalf("%d addresses remembered", len(th.addrs))
	}
	if passed(th, addrN(60000), 1, now) != 0 {
		t.Fatal("a busy address was forgotten and got a new burst")
	}
}

// A third of the total is kept for addresses a listed key came from in the last day.
func TestRateKeepsAThirdForFriends(t *testing.T) {
	now := time.Now()
	th := newThrottle(Limits{})
	th.passed(addrN(1), "a", now)
	crowd := func(now time.Time) (n int) {
		for a := range 100 {
			n += passed(th, addrN(100+a), 10, now)
		}
		return n
	}
	if n := crowd(now); n != 20 {
		t.Fatalf("strangers got %d", n)
	}
	if n := passed(th, addrN(1), 20, now); n != 10 {
		t.Fatalf("the friend got %d of its 10", n)
	}
	now = now.Add(friendFor - time.Second)
	crowd(now)
	if n := passed(th, addrN(1), 1, now); n != 1 {
		t.Fatal("forgotten within the day")
	}
	now = now.Add(2 * time.Second)
	crowd(now)
	if n := passed(th, addrN(1), 1, now); n != 0 {
		t.Fatal("still a friend after a day")
	}
}

// An address is remembered for its key: when that leaves the list, the address has no claim on what is kept.
func TestRateRevokedKeyIsForgotten(t *testing.T) {
	f, from := rated(t, Limits{})
	for i, a := range []string{"192.168.9.1", "192.168.9.2", "192.168.9.3"} {
		from.Store(a)
		mustConnect(t, f.addr(), deviceConfig(t, []string{"device-1", "device-2", "device-1"}[i])).echoes(t)
	}
	known := func(a string) bool { return f.s.rate.known(netip.MustParseAddr(a), time.Now()) }
	if !known("192.168.9.1") || !known("192.168.9.2") || !known("192.168.9.3") {
		t.Fatal("not remembered")
	}
	f.put(devicesFile, onlySecond())
	eventually(t, 2*time.Second, "the addresses of the revoked key forgotten", func() bool { return !known("192.168.9.1") && !known("192.168.9.3") })
	if !known("192.168.9.2") {
		t.Fatal("the address of the other device is forgotten too")
	}
}

// Of two devices behind one address the last one that came counts.
func TestRateTwoKeysBehindOneAddress(t *testing.T) {
	now := time.Now()
	for last, stays := range map[string]bool{"kept": true, "revoked": false} {
		th := newThrottle(Limits{})
		for _, pin := range []string{"kept", "revoked", last} {
			th.passed(addrN(1), pin, now)
		}
		if th.revoked(map[string]string{"kept": "d"}); th.known(addrN(1), now) != stays {
			t.Errorf("%s came last: known %v", last, !stays)
		}
	}
}

func TestRateFriendsAreBounded(t *testing.T) {
	now := time.Now()
	th := newThrottle(Limits{})
	for a := range 1000 {
		now = now.Add(time.Second)
		th.passed(addrN(a), "a", now)
		th.passed(addrN(5000), "a", now)
	}
	if len(th.friends) != maxFriends || !th.friend(addrN(5000), now) || !th.friend(addrN(999), now) || th.friend(addrN(1), now) {
		t.Fatalf("%d friends", len(th.friends))
	}
}

var tunnelAddr = netip.MustParseAddr("127.0.0.1")

// The tunnel and the direct addresses have shares of their own: whoever uses up one takes nothing from the other, also
// after a device came through the tunnel. Everybody in the tunnel has one address, so it has no limit but the share.
func TestRateTunnelAndDirectAreApart(t *testing.T) {
	now := time.Now()
	if !tunneled(tunnelAddr) || !tunneled(netip.MustParseAddr("127.9.9.9")) || tunneled(addrN(1)) {
		t.Fatal("the tunnel is loopback, all of it and nothing else")
	}
	for _, came := range []bool{false, true} {
		th := newThrottle(Limits{})
		th.passed(addrN(1), "a", now)
		if came {
			th.passed(tunnelAddr, "a", now)
		}
		if n := passed(th, tunnelAddr, 1000, now); n != 20 {
			t.Fatalf("the tunnel got %d", n)
		}
		if n := passed(th, tunnelAddr, 1000, now.Add(time.Second)); n != 10 {
			t.Fatalf("the tunnel got %d in a second", n)
		}
		if n := passed(th, addrN(2), 20, now); n != 10 {
			t.Fatalf("a new direct address got %d beside a flood in the tunnel", n)
		}
		if n := passed(th, addrN(1), 10, now); n != 10 {
			t.Fatalf("a remembered one got %d", n)
		}
		if n := passed(th, tunnelAddr, 100, now.Add(time.Hour)); n != 20 {
			t.Fatalf("the tunnel got %d after an hour", n)
		}
		if len(th.friends) != 1 {
			t.Fatal("loopback is remembered")
		}
		th = newThrottle(Limits{})
		th.passed(addrN(1), "a", now)
		passed(th, addrN(1), 10, now) // out of what is kept, so both others are whole
		strangers := 0
		for a := range 100 {
			strangers += passed(th, addrN(100+a), 10, now)
		}
		if strangers != 20 {
			t.Fatalf("strangers got %d beside a remembered address", strangers)
		}
		if th.exhausted(tunnelAddr, now) || passed(th, tunnelAddr, 100, now) != 20 {
			t.Fatal("a flood of direct addresses took from the tunnel")
		}
	}
}

// rated is an entry with the limits l; every connection seems to come from the address in from.
func rated(t *testing.T, l Limits) (*fix, *atomic.Value) {
	from := &atomic.Value{}
	from.Store("192.168.7.1")
	return start(t, func(f *fix) {
		f.s = withLimits(f, l)
		listen := f.s.listen
		f.s.listen = func(addr string) (net.Listener, error) { ln, err := listen(addr); return fromListener{ln, from}, err }
	}), from
}

func (f *fix) eventuallyIn(t *testing.T, limit time.Duration, cfg *tls.Config) {
	t.Helper()
	var c *client
	eventually(t, limit, "a listed device in", func() bool {
		var err error
		c, err = connect(t, f.addr(), cfg)
		return err == nil
	})
	c.echoes(t)
	_ = c.Close()
}

// Connections that say nothing use up none of the limits, not even those of their own address.
func TestRateSilentOnesCostNothing(t *testing.T) {
	f, _ := rated(t, Limits{})
	cfg := deviceConfig(t, "device-1")
	for i := range 200 {
		c, err := net.Dial("tcp4", f.addr())
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		if i%2 == 0 {
			_, _ = c.Write([]byte{22, 3, 1, 1, 0, 1}) // the beginning of a ClientHello
		}
	}
	for range 5 {
		mustConnect(t, f.addr(), cfg).echoes(t)
	}
	if n := f.s.Status().Throttled; n != 0 {
		t.Fatalf("%d refused", n)
	}
}

// A refused one ends with a reset and hears nothing before it, no alert either: nothing of it stays in the kernel.
func TestRateRefusedEndsWithAReset(t *testing.T) {
	f := start(t, func(f *fix) { f.s = withLimits(f, Limits{Total: Rate{1e-6, 6}}) })
	h := clientHello(t)
	var all []net.Conn
	for i := range 6 {
		all = append(all, silent(t, f.addr()))
		f.waitUnknown(i + 1)
	}
	ends := func(i int, c net.Conn, refused bool) {
		t.Helper()
		_ = c.SetReadDeadline(time.Now().Add(time.Second))
		n, err := c.Read(make([]byte, 1))
		if refused != (n == 0) || refused && !errors.Is(err, syscall.ECONNRESET) {
			t.Fatalf("number %d: %d bytes, %v", i, n, err)
		}
	}
	for i, c := range all {
		if _, err := c.Write(h); err != nil {
			t.Fatal(err)
		}
		ends(i, c, i >= 2)
	}
	// nothing is left: it need not even speak, and the reset may come before Dial is done
	if c, err := net.Dial("tcp4", f.addr()); err == nil {
		defer c.Close()
		ends(6, c, true)
	} else if !errors.Is(err, syscall.ECONNRESET) {
		t.Fatal(err)
	}
	if n := f.s.Status().Throttled; n != 5 || f.rejected(rejTLS) != 0 {
		t.Fatalf("%d refused, %d counted as an error of TLS", n, f.rejected(rejTLS))
	}
}

// Looking whether anything is left takes nothing. An address answers for its own limit, the tunnel for its share.
func TestRateLookTakesNothing(t *testing.T) {
	now := time.Now()
	th := newThrottle(Limits{})
	stranger, friend, tunnel := addrN(1), addrN(2), tunnelAddr
	th.passed(friend, "a", now)
	passed(th, friend, 1, now)
	look := func(want ...bool) {
		t.Helper()
		for i, a := range []netip.Addr{stranger, friend, tunnel} {
			for range 50 {
				if th.exhausted(a, now) != want[i] {
					t.Fatalf("%v: want %v", a, want[i])
				}
			}
		}
	}
	look(false, false, false)
	if n := passed(th, stranger, 20, now); n != 10 {
		t.Fatalf("%d after the looks", n)
	}
	look(true, false, false)
	passed(th, tunnel, 20, now)
	look(true, false, true)
	if n := passed(th, friend, 20, now); n != 9 { // it had one before
		t.Fatalf("the friend got %d", n)
	}
	look(true, true, true)
	now = now.Add(time.Second)
	look(false, false, false)
}

// The third that is kept is for whoever proved a key here before, not for a device that comes for the first time.
func TestRateRemembersWhereAKeyCameFrom(t *testing.T) {
	f, from := rated(t, Limits{Total: Rate{1e-6, 9}})
	from.Store("192.168.9.9")
	cfg := deviceConfig(t, "device-1")
	mustConnect(t, f.addr(), cfg).echoes(t)
	from.Store("192.168.7.2")
	k, _ := newKey(t)
	for range 8 {
		connect(t, f.addr(), clientConfig(certOf(t, k)))
	}
	from.Store("192.168.9.10")
	if _, err := connect(t, f.addr(), deviceConfig(t, "device-2")); err == nil {
		t.Error("a new address was let in from the kept third")
	}
	from.Store("192.168.9.9")
	mustConnect(t, f.addr(), cfg).echoes(t)
}

// Whole ClientHellos over the limit leave no line of their own in the log; a device of another address gets in within a second, and at once when its key passed before.
func TestRateDeviceGetsInBesideAttackers(t *testing.T) {
	f, from := rated(t, Limits{})
	cfg := deviceConfig(t, "device-1")
	from.Store("192.168.9.9")
	mustConnect(t, f.addr(), cfg).echoes(t)
	k, _ := newKey(t)
	bad := clientConfig(certOf(t, k))
	for i := range 90 { // six addresses, far over what each may
		from.Store(fmt.Sprintf("192.168.7.%d", 2+i%6))
		if _, err := connect(t, f.addr(), bad); err == nil {
			t.Fatal("a stranger is in")
		}
	}
	if n := f.s.Status().Throttled; n < 20 {
		t.Fatalf("%d refused", n)
	}
	from.Store("192.168.9.9")
	mustConnect(t, f.addr(), cfg).echoes(t)
	from.Store("192.168.9.10")
	f.eventuallyIn(t, time.Second, deviceConfig(t, "device-2"))
	if l := strings.Join(f.logged(), "\n"); strings.Contains(l, "throttle") || strings.Contains(l, "over the limit") {
		t.Fatalf("log:\n%s", l)
	}
}

// Strangers that send a ClientHello and stop there: they have places of their own, and lose their own.
func TestRateStalledHandshakes(t *testing.T) {
	f, from := rated(t, Limits{PerAddr: Rate{1e6, 1e6}, Total: Rate{1e6, 1e6}})
	h := clientHello(t)
	stall := func(n int) (all []net.Conn) {
		for range n {
			c := silent(t, f.addr())
			if _, err := c.Write(h); err != nil {
				t.Fatal(err)
			}
			_ = c.SetReadDeadline(time.Now().Add(time.Second))
			_, _ = io.ReadFull(c, make([]byte, 100)) // the server's answer: it is on its place, or refused
			all = append(all, c)
		}
		return all
	}
	all := stall(maxPerAddr + 2)
	if n := f.s.Status().Unknown; n != maxPerAddr || f.rejected(rejFull) != 2 {
		t.Fatalf("%d of one address, %d closed", n, f.rejected(rejFull))
	}
	if !ended(all[0]) || !ended(all[1]) || ended(all[2]) {
		t.Fatal("not the oldest gave way")
	}
	from.Store("127.0.0.1")
	stall(32)
	if n := f.s.Status().Unknown; n != maxPerAddr+32 || f.rejected(rejFull) != 2 {
		t.Fatalf("%d with the tunnel, %d closed", n, f.rejected(rejFull))
	}
	f.s.locked(func() {
		for _, u := range f.s.unknown {
			u.since = time.Now()
		}
	})
	late := silent(t, f.addr())
	f.waitUnknown(maxPerAddr + maxGreeted + 1) // the silent ones have others
	f.s.locked(func() { f.s.unknown[maxPerAddr+maxGreeted].since = time.Now().Add(-time.Hour) })
	if _, err := late.Write(h); err != nil {
		t.Fatal(err)
	}
	_ = late.SetReadDeadline(time.Now().Add(2 * time.Second))
	if n, err := late.Read(make([]byte, 1)); n != 0 || errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("a refused one got %d bytes, %v", n, err)
	}
	silent(t, f.addr())
	f.waitUnknown(maxPerAddr + maxGreeted + 1)
	f.s.locked(func() { f.s.unknown[maxPerAddr].since = time.Now().Add(-minStay) }) // the tunnel's oldest had its time
	last := silent(t, f.addr())
	f.waitUnknown(maxPerAddr + maxGreeted + 2)
	f.s.locked(func() { f.s.unknown[maxPerAddr+maxGreeted+1].since = time.Now().Add(-time.Hour) })
	if _, err := last.Write(h); err != nil {
		t.Fatal(err)
	}
	f.waitRejected(rejFull, 4)
	f.s.locked(func() {
		if u := f.s.unknown[len(f.s.unknown)-1]; !u.hello || time.Since(u.since) > time.Minute {
			t.Error("the time behind the ClientHello does not start with it")
		}
	})
	if n := f.s.Status().Unknown; n != maxPerAddr+maxGreeted+1 || f.rejected(rejFull) != 4 {
		t.Fatalf("%d after one more, %d closed", n, f.rejected(rejFull))
	}
	from.Store("192.168.7.2")
	mustConnect(t, f.addr(), deviceConfig(t, "device-1")).echoes(t)
}

// ended: the server closed c, whatever it said before.
func ended(c net.Conn) bool {
	_ = c.SetReadDeadline(time.Now().Add(100 * time.Millisecond))
	_, err := io.Copy(io.Discard, c)
	return !errors.Is(err, os.ErrDeadlineExceeded)
}

// clientHello is a whole one, as crypto/tls sends it.
func clientHello(t *testing.T) []byte {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	go func() { _ = tls.Client(a, clientConfig()).Handshake() }()
	_ = b.SetDeadline(time.Now().Add(5 * time.Second))
	head := make([]byte, 5)
	if _, err := io.ReadFull(b, head); err != nil {
		t.Fatal(err)
	}
	body := make([]byte, int(head[3])<<8|int(head[4]))
	if _, err := io.ReadFull(b, body); err != nil {
		t.Fatal(err)
	}
	return append(head, body...)
}

// After an outage a device comes back with its four connections, some only at the second try.
func TestRateDeviceReturnsWithFourConnections(t *testing.T) {
	f, _ := rated(t, Limits{})
	good := deviceConfig(t, "device-1")
	for i := range 10 {
		c := mustConnect(t, f.addr(), good)
		if i < 6 {
			_ = c.Close()
			continue
		}
		c.echoes(t)
	}
	if n := f.s.Status().Throttled; n != 0 {
		t.Fatalf("%d refused", n)
	}
}
