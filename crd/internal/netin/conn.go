package netin

import (
	"crypto/tls"
	"errors"
	"net"
	"os"
	"slices"
	"sync"
	"sync/atomic"
	"time"
)

// Reasons of a refusal, as they stand in the log. Never the text of an error: Go quotes what the peer sent.
const (
	rejTLS     = "tls"
	rejALPN    = "alpn"
	rejKeyType = "key-type"
	rejUnknown = "unknown-key"
	rejTimeout = "timeout"
	rejTooBig  = "too-big"
	rejFull    = "full"
	rejHanging = "handlers" // the device's replaced connections still have handlers running

	logReplaced = "replaced" // no refusal: the oldest connection of the device gave way to a new one
)

// Conn is a connection whose peer proved the key of a listed device. Dev is the name the list gives that key; a HELLO
// with another one must be refused by the handler.
type Conn struct {
	net.Conn
	Dev, Pin string
	raw      *rawConn
}

// Kill closes the TCP connection under TLS at once and drops what is still queued. It never waits, not even for a
// write that is stuck.
func (c *Conn) Kill() { c.raw.kill() }

// Done is closed as the first thing Kill does. A handler that buffers what it reads must look at it before it acts on
// anything out of its buffer: the device may have been revoked meanwhile.
func (c *Conn) Done() <-chan struct{} { return c.raw.done }

// Read gives nothing once the connection was killed. TLS alone would go on with the records it has in memory.
func (c *Conn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	select {
	case <-c.raw.done:
		return 0, net.ErrClosed
	default:
		return n, err
	}
}

var errTooBig = errors.New("too many bytes before the peer is known")

// rawConn counts what the peer sends before it is known.
type rawConn struct {
	net.Conn
	known  atomic.Bool
	n      int // bytes read so far; the handshake is the only reader until known is set
	tooBig bool

	once sync.Once
	done chan struct{} // closed when kill begins
}

func newRaw(c net.Conn) *rawConn { return &rawConn{Conn: c, done: make(chan struct{})} }

func (r *rawConn) Read(p []byte) (int, error) {
	if r.known.Load() {
		return r.Conn.Read(p)
	}
	if r.tooBig {
		return 0, errTooBig
	}
	if left := maxUnknownBytes - r.n + 1; len(p) > left {
		p = p[:left]
	}
	n, err := r.Conn.Read(p)
	if r.n += n; r.n > maxUnknownBytes {
		r.tooBig = true
		return 0, errTooBig
	}
	return n, err
}

func (r *rawConn) kill() {
	r.once.Do(func() {
		close(r.done)
		if t, ok := r.Conn.(*net.TCPConn); ok {
			_ = t.SetLinger(0)
		}
		_ = r.Conn.Close()
	})
}

// authenticate runs the handshake on raw and returns the pin of the key the peer has PROVED to hold, or the reason of
// the refusal. The key is read only after Handshake returned nil: Go calls VerifyConnection before it checks the
// client's signature, so there anybody could show the certificate of a listed device.
func authenticate(raw *rawConn, cert tls.Certificate) (c *tls.Conn, pin, reject string) {
	_ = raw.SetDeadline(time.Now().Add(handshakeTime)) // for the whole handshake, never prolonged
	wrongALPN := false
	c = tls.Server(raw, &tls.Config{
		MinVersion:   tls.VersionTLS13,
		MaxVersion:   tls.VersionTLS13,
		NextProtos:   []string{ALPN},
		ClientAuth:   tls.RequireAnyClientCert,
		Certificates: []tls.Certificate{cert},
		GetConfigForClient: func(h *tls.ClientHelloInfo) (*tls.Config, error) {
			wrongALPN = !slices.Contains(h.SupportedProtos, ALPN) // only names the class; the check is below
			return nil, nil
		},
		SessionTicketsDisabled: true,
	})
	if err := c.Handshake(); err != nil {
		switch {
		case raw.tooBig:
			return nil, "", rejTooBig
		case errors.Is(err, os.ErrDeadlineExceeded):
			return nil, "", rejTimeout
		case wrongALPN:
			return nil, "", rejALPN
		}
		return nil, "", rejTLS
	}
	st := c.ConnectionState()
	if st.NegotiatedProtocol != ALPN { // a client without ALPN gets through the handshake
		return nil, "", rejALPN
	}
	if len(st.PeerCertificates) != 1 {
		return nil, "", rejKeyType
	}
	pin, ok := PinOf(st.PeerCertificates[0].RawSubjectPublicKeyInfo)
	if !ok {
		return nil, "", rejKeyType
	}
	return c, pin, ""
}
