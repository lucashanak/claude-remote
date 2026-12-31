package netin

import (
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

// Rate is a token bucket: Burst at once, then PerSecond.
type Rate struct{ PerSecond, Burst float64 }

// Limits bound how many connections get as far as the cryptography of the TLS handshake. It costs the daemon a signature
// and a check of another one, and strangers can ask for a thousand in a second. Total is three equal shares that never
// lend to each other: one for the tunnel, one for direct addresses, and one kept for direct addresses a listed key came
// from lately. So a flood on one way in takes nothing from the other. A zero Rate is the default.
type Limits struct{ PerAddr, Total Rate }

// One address can use up its burst at once and leaves as much of the share to the others.
var defaultLimits = Limits{PerAddr: Rate{5, 10}, Total: Rate{30, 60}}

// The addresses a listed key came from: how many are remembered, and for how long.
const (
	maxFriends = 64
	friendFor  = 24 * time.Hour
)

// maxAddrs bounds the addresses remembered; over it the one not seen for the longest is forgotten.
const maxAddrs = 256

type bucket struct {
	left float64
	at   time.Time
}

func (b *bucket) take(r Rate, now time.Time) bool {
	if d := now.Sub(b.at); d > 0 {
		b.left, b.at = min(r.Burst, b.left+d.Seconds()*r.PerSecond), now
	}
	if b.left < 1 {
		return false
	}
	b.left--
	return true
}

func (b bucket) has(r Rate, now time.Time) bool { return b.take(r, now) } // b is a copy

// tunneled: a tunnel hands everybody over from loopback. The address says nothing about who it is, so it has no limit
// of its own and is never remembered.
func tunneled(from netip.Addr) bool { return from.IsLoopback() }

// throttle decides about a connection whose ClientHello came.
type throttle struct {
	l       Limits
	refused atomic.Int64

	mu      sync.Mutex
	tunnel  bucket // for all of loopback
	open    bucket // for every direct address
	kept    bucket // for friends, all of them direct
	addrs   map[netip.Addr]*bucket
	friends map[netip.Addr]friend
}

// friend is the last listed key that came from an address.
type friend struct {
	pin string
	at  time.Time
}

func newThrottle(l Limits) *throttle {
	if l.PerAddr == (Rate{}) {
		l.PerAddr = defaultLimits.PerAddr
	}
	if l.Total == (Rate{}) {
		l.Total = defaultLimits.Total
	}
	full := bucket{left: l.share().Burst}
	return &throttle{l: l, tunnel: full, open: full, kept: full,
		addrs: map[netip.Addr]*bucket{}, friends: map[netip.Addr]friend{}}
}

// share is a third of Total.
func (l Limits) share() Rate { return Rate{l.Total.PerSecond / 3, l.Total.Burst / 3} }

// allow asks the address first: what one address has too much of costs the others nothing.
func (t *throttle) allow(from netip.Addr, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	ok := false
	if tunneled(from) {
		ok = t.tunnel.take(t.l.share(), now)
	} else if t.allowAddr(from, now) {
		ok = t.friend(from, now) && t.kept.take(t.l.share(), now) || t.open.take(t.l.share(), now)
	}
	if !ok {
		t.refused.Add(1)
	}
	return ok
}

// exhausted is asked about a new connection, before anything is read from it: with nothing left its ClientHello would be
// read and parsed for nothing, and in a flood that is what costs the most. It takes nothing. An address answers for its
// own limit only: a stranger that had to find something left for direct addresses twice, here and in allow, would hardly
// get in beside many attackers. The tunnel has no limit but its share, so there the share decides.
func (t *throttle) exhausted(from netip.Addr, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	left := true
	if tunneled(from) {
		left = t.tunnel.has(t.l.share(), now)
	} else if b := t.addrs[from]; b != nil {
		left = b.has(t.l.PerAddr, now)
	}
	if !left {
		t.refused.Add(1)
	}
	return !left
}

func (t *throttle) allowAddr(from netip.Addr, now time.Time) bool {
	b := t.addrs[from]
	if b == nil {
		if len(t.addrs) >= maxAddrs {
			t.forgetOldest()
		}
		b = &bucket{left: t.l.PerAddr.Burst, at: now}
		t.addrs[from] = b
	}
	return b.take(t.l.PerAddr, now)
}

func (t *throttle) friend(from netip.Addr, now time.Time) bool {
	f, ok := t.friends[from]
	return ok && now.Sub(f.at) < friendFor
}

// known: a listed key came from this address lately.
func (t *throttle) known(from netip.Addr, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.friend(from, now)
}

// revoked forgets the addresses whose key is no longer on the list: its device has no claim on what is kept.
func (t *throttle) revoked(devices map[string]string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for a, f := range t.friends {
		if _, ok := devices[f.pin]; !ok {
			delete(t.friends, a)
		}
	}
}

// passed notes that the listed key pin came from this address. Never from the tunnel: every stranger there has the address of
// the device.
func (t *throttle) passed(from netip.Addr, pin string, now time.Time) {
	if tunneled(from) {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if _, ok := t.friends[from]; !ok && len(t.friends) >= maxFriends {
		var old netip.Addr
		for a, f := range t.friends {
			if !old.IsValid() || f.at.Before(t.friends[old].at) {
				old = a
			}
		}
		delete(t.friends, old)
	}
	t.friends[from] = friend{pin, now}
}

func (t *throttle) forgetOldest() {
	var old netip.Addr
	var at time.Time
	for a, b := range t.addrs {
		if !old.IsValid() || b.at.Before(at) {
			old, at = a, b.at
		}
	}
	delete(t.addrs, old)
}
