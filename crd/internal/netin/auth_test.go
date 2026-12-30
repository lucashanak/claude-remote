package netin

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"io"
	"net"
	"os"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

func TestListedDeviceGetsIn(t *testing.T) {
	got := make(chan *Conn, 1)
	f := start(t, func(f *fix) { f.s.c.Handle = func(c *Conn) { got <- c; echo(c) } })
	_, _, serverPin := vecKey("server-1")
	_, key, pin := vecKey("device-1")
	cfg := clientConfig(certOf(t, key))
	cache := &countingCache{}
	cfg.ClientSessionCache = cache
	c := mustConnect(t, f.addr(), cfg)
	c.echoes(t)
	st := c.ConnectionState()
	if p, ok := PinOf(st.PeerCertificates[0].RawSubjectPublicKeyInfo); !ok || p != serverPin || len(st.PeerCertificates) != 1 {
		t.Errorf("the server shows pin %q", p)
	}
	if st.Version != tls.VersionTLS13 || st.NegotiatedProtocol != "crp/1" || cache.puts.Load() != 0 {
		t.Errorf("version %x, alpn %q, %d tickets", st.Version, st.NegotiatedProtocol, cache.puts.Load())
	}
	if s := <-got; s.Pin != pin || s.Dev != "phone-1" {
		t.Errorf("the handler got %q %q", s.Dev, s.Pin)
	}
	if st := f.s.Status(); !st.Open || st.Why != "" || st.Known != 1 || st.Unknown != 0 || st.Devices != 2 {
		t.Errorf("status %+v", st)
	}
	if time.Since(f.s.Heartbeat()) > 2*time.Second {
		t.Error("the heartbeat stands still")
	}
}

type countingCache struct{ puts atomic.Int32 }

func (c *countingCache) Get(string) (*tls.ClientSessionState, bool) { return nil, false }
func (c *countingCache) Put(_ string, s *tls.ClientSessionState) {
	if s != nil {
		c.puts.Add(1)
	}
}

// recordGate lets only the first n TLS records of the client through and swallows the rest.
type recordGate struct {
	net.Conn
	left int
	buf  []byte
}

func (g *recordGate) Write(p []byte) (int, error) {
	g.buf = append(g.buf, p...)
	for len(g.buf) >= 5 {
		n := 5 + int(g.buf[3])<<8 + int(g.buf[4])
		if len(g.buf) < n {
			break
		}
		if g.left > 0 {
			g.left--
			if _, err := g.Conn.Write(g.buf[:n]); err != nil {
				return 0, err
			}
		}
		g.buf = g.buf[n:]
	}
	return len(p), nil
}

// TestCertificateWithoutItsKey: who only knows the certificate of a listed device neither reaches the handler nor
// takes a place of that device, not even while the proof is still missing.
func TestCertificateWithoutItsKey(t *testing.T) {
	f := start(t, nil)
	addr := f.addr()
	stolen := certOf(t, devKey("device-1"))
	forged := tls.Certificate{Certificate: stolen.Certificate, PrivateKey: devKey("device-2")}

	if _, err := connect(t, addr, clientConfig(forged)); err == nil {
		t.Fatal("a certificate with a foreign key got in")
	}

	// four that stop right after the certificate: ClientHello, ChangeCipherSpec, Certificate, and no CertificateVerify
	for range maxPerDev {
		raw, err := net.Dial("tcp4", addr)
		if err != nil {
			t.Fatal(err)
		}
		defer raw.Close()
		c := tls.Client(&recordGate{Conn: raw, left: 3}, clientConfig(forged))
		if err := c.Handshake(); err != nil {
			t.Fatal(err)
		}
	}
	time.Sleep(200 * time.Millisecond)
	if st := f.s.Status(); st.Known != 0 || st.Unknown != maxPerDev {
		t.Errorf("unproved connections took a place: %+v", st)
	}
	if n := f.handlerCalls(); n != 0 {
		t.Errorf("the handler ran %d times", n)
	}
	var own []*client
	for range maxPerDev {
		own = append(own, mustConnect(t, addr, clientConfig(stolen)))
	}
	f.waitRejected(rejTLS, 1)
	// nor does it replace one of the device's connections
	if _, err := connect(t, addr, clientConfig(forged)); err == nil {
		t.Fatal("a certificate with a foreign key got in")
	}
	f.waitRejected(rejTLS, 2)
	for _, c := range own {
		c.echoes(t)
	}
}

// refusedWithoutAByte: the handshake may even look complete to the client, but nothing comes and the handler never runs.
func refusedWithoutAByte(t *testing.T, f *fix, cfg *tls.Config, class string) {
	t.Helper()
	raw, err := net.Dial("tcp4", f.addr())
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	raw.SetDeadline(time.Now().Add(3 * time.Second))
	c := tls.Client(raw, cfg)
	if err := c.Handshake(); err == nil {
		b, err := io.ReadAll(c)
		if len(b) > 0 {
			t.Errorf("got %q", b)
		}
		if ne, ok := err.(net.Error); ok && ne.Timeout() {
			t.Error("the connection stayed open")
		}
	}
	f.waitRejected(class, 1)
	if n := f.handlerCalls(); n != 0 {
		t.Errorf("the handler ran %d times", n)
	}
}

func TestUnknownKeyGetsNoByte(t *testing.T) {
	f := start(t, nil)
	k, pin := newKey(t)
	refusedWithoutAByte(t, f, clientConfig(certOf(t, k)), rejUnknown)
	eventually(t, 3*time.Second, "the log line", func() bool { return len(f.logged()) >= 2 })
	if l := f.logged()[1]; l != "net-reject class unknown-key n 1 pin "+pin[:16] {
		t.Errorf("logged %q", l)
	}
}

func TestProtocolIsRequired(t *testing.T) {
	cert := certOf(t, devKey("device-1"))
	for name, c := range map[string]struct {
		set   func(*tls.Config)
		class string
	}{
		"no ALPN":        {func(c *tls.Config) { c.NextProtos = nil }, rejALPN},
		"h2":             {func(c *tls.Config) { c.NextProtos = []string{"h2"} }, rejALPN},
		"crp/2":          {func(c *tls.Config) { c.NextProtos = []string{"crp/2", "crp/11"} }, rejALPN},
		"TLS 1.2":        {func(c *tls.Config) { c.MinVersion, c.MaxVersion = tls.VersionTLS12, tls.VersionTLS12 }, rejTLS},
		"no certificate": {func(c *tls.Config) { c.Certificates = nil }, rejTLS},
	} {
		t.Run(name, func(t *testing.T) {
			cfg := clientConfig(cert)
			c.set(cfg)
			refusedWithoutAByte(t, start(t, nil), cfg, c.class)
		})
	}
}

func TestOnlyOneP256Certificate(t *testing.T) {
	rk, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	p384, _ := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	edPub, ed, _ := ed25519.GenerateKey(rand.Reader)
	one, two := certOf(t, devKey("device-1")), certOf(t, devKey("device-2"))
	for name, cert := range map[string]tls.Certificate{
		"RSA":              selfSigned(t, &rk.PublicKey, rk, 0),
		"P-384":            selfSigned(t, &p384.PublicKey, p384, 0),
		"Ed25519":          selfSigned(t, edPub, ed, 0),
		"two certificates": {Certificate: [][]byte{one.Certificate[0], two.Certificate[0]}, PrivateKey: one.PrivateKey},
	} {
		t.Run(name, func(t *testing.T) { refusedWithoutAByte(t, start(t, nil), clientConfig(cert), rejKeyType) })
	}
}

// TestSixteenKiBBeforeKnown: a device on the list with a certificate over the limit is refused; one below it gets in.
func TestSixteenKiBBeforeKnown(t *testing.T) {
	k := devKey("device-1")
	t.Run("17 KiB", func(t *testing.T) {
		refusedWithoutAByte(t, start(t, nil), clientConfig(selfSigned(t, &k.PublicKey, k, 17<<10)), rejTooBig)
	})
	t.Run("12 KiB", func(t *testing.T) {
		mustConnect(t, start(t, nil).addr(), clientConfig(selfSigned(t, &k.PublicKey, k, 12<<10))).echoes(t)
	})
	t.Run("no limit once known", func(t *testing.T) {
		c := mustConnect(t, start(t, nil).addr(), clientConfig(certOf(t, k)))
		sent := bytes.Repeat([]byte("0123456789abcde\n"), 64<<10) // 1 MiB
		go c.Write(sent)
		c.SetReadDeadline(time.Now().Add(20 * time.Second))
		got := make([]byte, len(sent))
		if _, err := io.ReadFull(c.r, got); err != nil || !bytes.Equal(got, sent) {
			t.Fatalf("1 MiB did not come back: %v", err)
		}
	})
}

// TestLimitToTheByte: the count is of bytes, whatever the records of TLS are.
func TestLimitToTheByte(t *testing.T) {
	for n, want := range map[int]error{16 << 10: nil, 16<<10 + 1: errTooBig} {
		got, err := io.ReadAll(newRaw(&memConn{r: bytes.NewReader(make([]byte, n))}))
		if err != want || err == nil && len(got) != n {
			t.Errorf("%d bytes: read %d, %v", n, len(got), err)
		}
	}
}

// TestHandshakeTimeIsForTheWhole: a client that sends a byte now and then ends after 5 s all the same.
func TestHandshakeTimeIsForTheWhole(t *testing.T) {
	f := start(t, nil)
	raw, err := net.Dial("tcp4", f.addr())
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	from := time.Now()
	ended := make(chan struct{})
	go func() { defer close(ended); io.Copy(io.Discard, raw) }()
	hello := append([]byte{22, 3, 1, 0x20, 0, 1, 0, 0x1f, 0xfc, 3, 3}, make([]byte, 8<<10)...)
	for i := 0; ; i++ {
		select {
		case <-ended:
			if took := time.Since(from); took < 4500*time.Millisecond {
				t.Errorf("ended after %v already", took)
			}
			f.waitRejected(rejTimeout, 1)
			return
		case <-time.After(100 * time.Millisecond):
			if time.Since(from) > 6500*time.Millisecond {
				t.Fatal("still open after 6.5 s")
			}
			raw.Write(hello[i : i+1])
		}
	}
}

// memConn feeds fixed bytes and swallows what the server says.
type memConn struct {
	r    *bytes.Reader
	read int
}

func (m *memConn) Read(p []byte) (int, error)       { n, err := m.r.Read(p); m.read += n; return n, err }
func (m *memConn) Write(p []byte) (int, error)      { return len(p), nil }
func (m *memConn) Close() error                     { return nil }
func (m *memConn) LocalAddr() net.Addr              { return &net.TCPAddr{} }
func (m *memConn) RemoteAddr() net.Addr             { return &net.TCPAddr{} }
func (m *memConn) SetDeadline(time.Time) error      { return nil }
func (m *memConn) SetReadDeadline(time.Time) error  { return nil }
func (m *memConn) SetWriteDeadline(time.Time) error { return nil }

func testServerCert(t testing.TB) tls.Certificate {
	c, err := serverCert(devKey("server-1"))
	if err != nil {
		t.Fatal(err)
	}
	return c
}

type helloCatcher struct {
	memConn
	sent []byte
}

func (h *helloCatcher) Write(p []byte) (int, error) {
	h.sent = append(h.sent, p...)
	return len(p), nil
}

// FuzzHandshake feeds raw bytes into the handshake (authenticate has no recover, so a panic fails the target). Nobody
// proves a key that way, and no more than the limit is read.
func FuzzHandshake(f *testing.F) {
	h := &helloCatcher{memConn: memConn{r: bytes.NewReader(nil)}}
	_ = tls.Client(h, clientConfig()).Handshake()
	f.Add(h.sent)
	f.Add(h.sent[:len(h.sent)/2])
	f.Add([]byte("GET / HTTP/1.1\r\n\r\n"))
	f.Add([]byte{22, 3, 1, 0, 4, 1, 0, 0xff, 0xff})
	f.Add(bytes.Repeat([]byte{22, 3, 3, 0, 1, 1}, 4000))
	cert := testServerCert(f)
	f.Fuzz(func(t *testing.T, b []byte) {
		m := &memConn{r: bytes.NewReader(b)}
		c, pin, reject := authenticate(newRaw(m), cert, func() bool { return true })
		if c != nil || pin != "" || reject == "" {
			t.Fatalf("let in: pin %q", pin)
		}
		if m.read > 16<<10+1 {
			t.Fatalf("read %d bytes", m.read)
		}
	})
}

// socketPair is a connected pair with a buffer (over net.Pipe two alerts would wait for each other until the deadline).
func socketPair(t testing.TB) (a, b net.Conn) {
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM|syscall.SOCK_CLOEXEC, 0)
	if err != nil {
		t.Fatal(err)
	}
	conn := func(fd int) net.Conn {
		f := os.NewFile(uintptr(fd), "pair")
		defer f.Close()
		c, err := net.FileConn(f)
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	return conn(fds[0]), conn(fds[1])
}

// FuzzClientCertificate sends any bytes as the certificate, signed with the key of device-1. Whoever gets through has
// the pin of that key and no other.
func FuzzClientCertificate(f *testing.F) {
	_, key, want := vecKey("device-1")
	f.Add(certOf(f, key).Certificate[0])
	f.Add(certOf(f, devKey("device-2")).Certificate[0])
	f.Add([]byte{0x30, 0x82, 0xff, 0xff})
	cert := testServerCert(f)
	f.Fuzz(func(t *testing.T, der []byte) {
		a, b := socketPair(t)
		done := make(chan struct{})
		go func() {
			defer close(done)
			c := tls.Client(b, clientConfig(tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}))
			if c.Handshake() == nil {
				io.Copy(io.Discard, c)
			}
			b.Close()
		}()
		_, pin, reject := authenticate(newRaw(a), cert, func() bool { return true })
		a.Close()
		<-done
		if (reject == "") != (pin != "") || reject == "" && pin != want {
			t.Fatalf("pin %q, refusal %q", pin, reject)
		}
	})
}
