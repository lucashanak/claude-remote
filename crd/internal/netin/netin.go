// Package netin is crd's entry from the network: a TLS 1.3 listener that lets in only devices whose key is on the list
// of the owner (shared vectors: protocol/crp/net). It knows nothing of CRP; a connection reaches the handler only after
// its peer proved a listed key.
//
// It reads ~/.claude-remote/{crd-net.on,crd-net.off,crd.off} and crd/net/{server.key,devices} and never writes. Any
// doubt about one of them closes the entry and every connection.
package netin

import (
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"math/big"
	"net"
	"net/netip"
	"os"
	"slices"
	"sync"
	"sync/atomic"
	"time"
)

// ALPN is the only application protocol of the entry.
const ALPN = "crp/1"

const (
	handshakeTime   = 5 * time.Second
	maxUnknownBytes = 16 << 10
	maxUnknown      = 8
	evictAge        = time.Second // an unknown connection older than this gives way to a new one
	maxPerAddr      = 3           // unknown ones from one address, but for loopback
	maxPerDev       = 4           // one more replaces the oldest of the same device
	maxHanging      = 4           // replaced connections of one device whose handler has not returned
	maxKnown        = 16
	tick            = 500 * time.Millisecond
	offGrace        = 2 * time.Second // after crd.off the daemon may still say BYE E_OFF
	stopWait        = time.Second     // how long Run waits for handlers when it ends
	closeWait       = time.Second     // for the end of TLS after the handler returned
	logEvery        = 10 * time.Second
)

// Config of the entry. Dir is ~/.claude-remote.
//
// Handle serves one connection and owns it until it returns; then the connection is closed. It may hang or panic
// without harm to the others, but a goroutine it starts must recover by itself. Log gets names, counts, classes and
// cut pins only.
type Config struct {
	Dir    string
	Handle func(*Conn)
	Log    func(ev string, kv ...any)
}

// Status of the entry now. Why is empty when it is open.
type Status struct {
	Open    bool
	Why     string
	Addr    string
	Devices int
	Unknown int
	Known   int
}

// Run serves until ctx ends.
func Run(ctx context.Context, c Config) error { return New(c).Run(ctx) }

// Server is one entry; it runs once.
type Server struct {
	c    Config
	rep  *reporter
	beat atomic.Int64
	ran  atomic.Bool
	wg   sync.WaitGroup

	// seams of the tests
	lstat    func(string) (os.FileInfo, error)
	listen   func(addr string) (net.Listener, error)
	verified func() // between the handshake and the registration

	last gate // of the watcher only

	// mu guards what follows and is never held over a call that can wait.
	mu      sync.Mutex
	why     string
	door    *door
	unknown []*unknown // oldest first
	known   map[*entry]struct{}
	hanging map[string]int // pin -> replaced connections whose handler still runs
	seq     int
}

// door is one opening of the listener. A new address or a new key is a new door.
type door struct {
	ln      net.Listener
	addr    string
	cert    tls.Certificate
	devices map[string]string
	dead    atomic.Bool // its accept loop ended
}

type unknown struct {
	raw   *rawConn
	from  netip.Addr
	since time.Time
}

type entry struct {
	conn     *Conn
	seq      int         // order of registration
	replaced bool        // counted in hanging until the handler returns
	grace    *time.Timer // set by crd.off
}

// New prepares an entry; Run starts it.
func New(c Config) *Server {
	return &Server{
		c: c, rep: newReporter(c.Log), why: whyStart, known: map[*entry]struct{}{}, hanging: map[string]int{},
		lstat:    os.Lstat,
		listen:   func(addr string) (net.Listener, error) { return net.Listen("tcp4", addr) },
		verified: func() {},
	}
}

// Heartbeat is the last turn of the watcher.
func (s *Server) Heartbeat() time.Time { return time.Unix(0, s.beat.Load()) }

// Status reports the state after the last turn of the watcher.
func (s *Server) Status() Status {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := Status{Open: s.door != nil, Why: s.why, Unknown: len(s.unknown), Known: len(s.known)}
	if s.door != nil {
		st.Addr, st.Devices = s.door.ln.Addr().String(), len(s.door.devices)
	}
	return st
}

// Run watches the files and serves until ctx ends. Then it closes everything and returns, at the latest after stopWait
// even when a handler hangs.
func (s *Server) Run(ctx context.Context) error {
	if s.c.Dir == "" || s.c.Handle == nil {
		return errors.New("netin: Dir and Handle are required")
	}
	if s.ran.Swap(true) {
		return errors.New("netin: a Server runs once")
	}
	logStop, logDone := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(logDone)
		s.rep.run(logStop)
	}()
	t := time.NewTicker(tick)
	defer t.Stop()
	for ctx.Err() == nil {
		s.turn()
		select {
		case <-ctx.Done():
		case <-t.C:
		}
	}
	s.shut(whyStopped)

	end := time.NewTimer(stopWait)
	defer end.Stop()
	served := make(chan struct{})
	go func() { s.wg.Wait(); close(served) }()
	select {
	case <-served:
	case <-end.C:
		s.rep.line("net-handler-hangs")
		end.Reset(stopWait)
	}
	close(logStop)
	select {
	case <-logDone:
	case <-end.C:
	}
	return nil
}

// turn is one round of the watcher: read the files, then make the entry match them.
func (s *Server) turn() {
	defer func() {
		if recover() != nil {
			s.rep.panicked("watch")
			s.last = gate{}
			s.shut(whyPanic)
		}
	}()
	g := s.readGate()
	s.last = g
	s.apply(g)
	s.beat.Store(time.Now().UnixNano())
}

// locked runs f under mu and gives mu back even when f panics: the watcher must be able to close the entry after that.
func (s *Server) locked(f func()) {
	s.mu.Lock()
	defer s.mu.Unlock()
	f()
}

func (s *Server) apply(g gate) {
	if g.soft() {
		s.drain(g)
		return
	}
	if g.why != "" {
		s.shut(g.why)
		return
	}
	d := s.door // only this goroutine sets it
	if d != nil && (d.addr != g.addr || !g.key.Equal(d.cert.PrivateKey)) {
		s.shut(whyChanged)
		d = nil
	}
	if d == nil || d.dead.Load() {
		if d = s.open(g); d == nil {
			return
		}
	}
	s.setDevices(d, g.devices)
}

// open starts a door; nil when the address or the certificate fails, to be tried again in the next turn.
func (s *Server) open(g gate) *door {
	cert, err := serverCert(g.key)
	if err != nil {
		s.shut(whyKey)
		return nil
	}
	ln, err := s.listen(g.addr)
	if err != nil {
		s.shut(whyListen)
		return nil
	}
	d := &door{ln: ln, addr: g.addr, cert: cert, devices: g.devices}
	s.locked(func() { s.door, s.why = d, "" })
	s.rep.line("net-open", "addr", ln.Addr().String(), "devices", len(g.devices))
	s.wg.Add(1)
	go s.accept(d)
	return d
}

// setDevices puts the new list in force and drops everyone who is no longer on it. The registration reads the list
// under the same lock, so nobody slips in between.
func (s *Server) setDevices(d *door, devices map[string]string) {
	n := 0
	s.locked(func() {
		d.devices = devices
		for e := range s.known {
			if dev, ok := devices[e.conn.Pin]; !ok || dev != e.conn.Dev {
				s.drop(e)
				n++
			}
		}
	})
	if n > 0 {
		s.rep.line("net-revoked", "conns", n)
	}
}

// closeDoor ends the listener and everyone not known yet. Called with mu held.
func (s *Server) closeDoor(why string) (changed bool) {
	changed = s.why != why
	s.why = why
	if s.door != nil {
		_ = s.door.ln.Close()
		s.door = nil
	}
	for _, u := range s.unknown {
		u.raw.kill()
	}
	s.unknown = nil
	return changed
}

// shut closes everything now, without a BYE.
func (s *Server) shut(why string) {
	n, changed := 0, false
	s.locked(func() {
		n, changed = len(s.known), s.closeDoor(why)
		for e := range s.known {
			s.drop(e)
		}
	})
	if changed || n > 0 {
		s.rep.line("net-closed", "why", why, "conns", n)
	}
}

// drain is crd.off: no new connection, and the live ones have offGrace for the daemon's BYE. A revoked device has none.
func (s *Server) drain(g gate) {
	n, changed := 0, false
	s.locked(func() {
		n, changed = len(s.known), s.closeDoor(g.why)
		for e := range s.known {
			if g.devices[e.conn.Pin] != e.conn.Dev {
				s.drop(e)
			} else if e.grace == nil {
				e.grace = time.AfterFunc(offGrace, func() { s.locked(func() { s.drop(e) }) })
			}
		}
	})
	if changed {
		s.rep.line("net-closed", "why", g.why, "conns", n)
	}
}

// drop kills a connection and frees its place, even when its handler hangs. Called with mu held.
func (s *Server) drop(e *entry) {
	e.conn.Kill()
	s.forget(e)
}

// forget frees the place of a connection. Called with mu held.
func (s *Server) forget(e *entry) {
	if e.grace != nil {
		e.grace.Stop()
	}
	delete(s.known, e)
}

func (s *Server) accept(d *door) {
	defer s.wg.Done()
	defer func() { // the next turn opens a new door, unless this one was closed on purpose
		_ = d.ln.Close()
		d.dead.Store(true)
	}()
	defer func() {
		if recover() != nil {
			s.rep.panicked("accept")
		}
	}()
	for {
		c, err := d.ln.Accept()
		if errors.Is(err, net.ErrClosed) {
			return
		}
		if err != nil { // no descriptor left, or the peer is gone already
			time.Sleep(50 * time.Millisecond)
			continue
		}
		u := &unknown{raw: newRaw(c), from: addrOf(c), since: time.Now()}
		if !s.admit(d, u) {
			_ = c.Close()
			continue
		}
		s.wg.Add(1)
		go s.serve(d, u)
	}
}

func addrOf(c net.Conn) netip.Addr {
	a, _ := netip.ParseAddrPort(c.RemoteAddr().String())
	return a.Addr().Unmap()
}

// admit gives an unknown connection a place. When all are taken, the oldest one gives way if it had its time. An
// address has maxPerAddr places and makes room only among its own, so one machine in the LAN cannot shut out the
// others. Through a tunnel everybody comes from loopback, where this says nothing: there Access has to stand in front.
func (s *Server) admit(d *door, u *unknown) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.door != d {
		return false
	}
	rivals, full := s.unknown, len(s.unknown) >= maxUnknown
	if !u.from.IsLoopback() {
		var own []*unknown
		for _, o := range s.unknown {
			if o.from == u.from {
				own = append(own, o)
			}
		}
		if len(own) >= maxPerAddr {
			rivals, full = own, true
		}
	}
	if full {
		s.rep.reject(rejFull, "")
		old := rivals[0]
		if u.since.Sub(old.since) <= evictAge {
			return false
		}
		old.raw.kill()
		s.leave(old)
	}
	s.unknown = append(s.unknown, u)
	return true
}

// leave takes an unknown connection off its place; false when it was already taken from it.
func (s *Server) leave(u *unknown) bool {
	i := slices.Index(s.unknown, u)
	if i < 0 {
		return false
	}
	s.unknown = slices.Delete(s.unknown, i, i+1)
	return true
}

// serve carries one connection from the first byte to the end of its handler.
func (s *Server) serve(d *door, u *unknown) {
	defer s.wg.Done()
	where := "handshake"
	var e *entry
	defer func() {
		if recover() != nil {
			s.rep.panicked(where)
		}
		if e == nil {
			_ = u.raw.Close()
		} else {
			e.conn.Kill()
		}
		s.locked(func() {
			s.leave(u)
			if e != nil {
				s.forget(e)
				if e.replaced {
					if s.hanging[e.conn.Pin]--; s.hanging[e.conn.Pin] == 0 {
						delete(s.hanging, e.conn.Pin)
					}
				}
			}
		})
	}()
	c, pin, reject := authenticate(u.raw, d.cert)
	if reject == "" {
		s.verified()
		e, reject = s.register(d, u, c, pin)
	}
	if e == nil {
		mine := false
		s.locked(func() { mine = s.leave(u) }) // false: it was evicted or the door closed, no fault of the peer
		if mine && reject != "" {
			s.rep.reject(reject, pin)
		}
		return
	}
	where = "handler"
	s.c.Handle(e.conn)
	t := time.AfterFunc(closeWait, e.conn.Kill) // TLS itself would wait 5 s for a peer that does not read
	defer t.Stop()
	_ = e.conn.Close() // close_notify after what the handler wrote
}

// register makes a proved key a known connection. The list, the limits and the registration are one step under mu:
// a device revoked during its handshake is either refused here or found by setDevices. An empty reason is no fault of
// the peer: the entry was closed or opened anew meanwhile, or the place was given away (admit has counted that).
//
// One connection too many of a device replaces its oldest: after a change of network the old ones hang without a FIN,
// and only this key, already proved, can do it. The place is free at once, but the handlers left behind are bounded.
func (s *Server) register(d *door, u *unknown, c *tls.Conn, pin string) (*entry, string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.door != d || !slices.Contains(s.unknown, u) {
		return nil, ""
	}
	dev, listed := d.devices[pin]
	if !listed {
		return nil, rejUnknown
	}
	same := 0
	var oldest *entry
	for o := range s.known {
		if o.conn.Pin == pin {
			same++
			if oldest == nil || o.seq < oldest.seq {
				oldest = o
			}
		}
	}
	switch {
	case same < maxPerDev && len(s.known) >= maxKnown:
		return nil, rejFull
	case same >= maxPerDev && s.hanging[pin] >= maxHanging:
		return nil, rejHanging
	}
	if u.raw.SetDeadline(time.Time{}) != nil {
		return nil, rejTLS
	}
	if same >= maxPerDev {
		oldest.replaced = true
		s.hanging[pin]++
		s.drop(oldest)
		s.rep.reject(logReplaced, pin)
	}
	u.raw.known.Store(true)
	s.leave(u)
	s.seq++
	e := &entry{conn: &Conn{Conn: c, Dev: dev, Pin: pin, raw: u.raw}, seq: s.seq}
	s.known[e] = struct{}{}
	return e, ""
}

// serverCert wraps the key; clients look at nothing but the key.
func serverCert(key *ecdsa.PrivateKey) (tls.Certificate, error) {
	t := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "crd"},
		NotBefore: time.Unix(0, 0), NotAfter: time.Date(2100, 1, 1, 0, 0, 0, 0, time.UTC),
	}
	der, err := x509.CreateCertificate(rand.Reader, t, t, &key.PublicKey, key)
	if err != nil {
		return tls.Certificate{}, err
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, nil
}
