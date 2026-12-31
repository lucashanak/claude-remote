package main

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"sync"
	"time"
)

// tunnel stands in for the edge with cloudflared behind it: binary messages of a WebSocket become the raw bytes of one TCP
// connection to the service and back. The service is dialed before the upgrade is answered; without it the answer is 502.
// Pings are answered. This is a model: what the real edge does was not measured with it.
type tunnel struct {
	ln net.Listener
	to string

	mu   sync.Mutex
	live map[*session]struct{}
}

type session struct {
	ws, tcp *net.TCPConn
	wmu     sync.Mutex // one frame at a time
	once    sync.Once
	ended   chan struct{}
	frozen  chan struct{}
	freeze  sync.Once
}

func newTunnel(to string) (*tunnel, error) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	t := &tunnel{ln: ln, to: to, live: map[*session]struct{}{}}
	go func() { _ = http.Serve(ln, t) }()
	return t, nil
}

func (t *tunnel) addr() string { return t.ln.Addr().String() }

// all does what to every live session: cut = both sockets end, the client's with a RST; close = a close frame first;
// freeze = nothing passes any more in any direction and both sockets stay open.
func (t *tunnel) all(what string) int {
	t.mu.Lock()
	var ss []*session
	for s := range t.live {
		ss = append(ss, s)
	}
	t.mu.Unlock()
	for _, s := range ss {
		switch what {
		case "cut":
			_ = s.ws.SetLinger(0)
			s.end()
		case "close":
			_ = s.frame(8, []byte{0x03, 0xe9}) // 1001, going away
			s.end()
		case "freeze":
			s.freeze.Do(func() { close(s.frozen) })
		}
	}
	return len(ss)
}

func (t *tunnel) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	to, err := net.DialTimeout("tcp4", t.to, 2*time.Second)
	if err != nil {
		event("tunnel-refused", "status", http.StatusBadGateway)
		w.WriteHeader(http.StatusBadGateway)
		return
	}
	c, rw, err := w.(http.Hijacker).Hijack()
	if err != nil {
		_ = to.Close()
		return
	}
	s := &session{ws: c.(*net.TCPConn), tcp: to.(*net.TCPConn), ended: make(chan struct{}), frozen: make(chan struct{})}
	t.mu.Lock()
	t.live[s] = struct{}{}
	t.mu.Unlock()
	defer func() {
		s.end()
		t.mu.Lock()
		delete(t.live, s)
		t.mu.Unlock()
	}()
	sum := sha1.Sum([]byte(r.Header.Get("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	_, err = io.WriteString(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "+
		base64.StdEncoding.EncodeToString(sum[:])+"\r\n\r\n")
	if err != nil {
		return
	}
	go s.fromService()
	s.fromClient(rw.Reader)
}

func (s *session) end() {
	s.once.Do(func() {
		close(s.ended)
		_ = s.ws.Close()
		_ = s.tcp.Close()
	})
}

// pass is false once nothing may pass; a frozen session waits here for its end.
func (s *session) pass() bool {
	select {
	case <-s.frozen:
		<-s.ended
		return false
	default:
		return true
	}
}

func (s *session) fromService() {
	defer s.end()
	b := make([]byte, 16<<10)
	for {
		n, err := s.tcp.Read(b)
		if !s.pass() {
			return
		}
		if n > 0 && s.frame(2, b[:n]) != nil {
			return
		}
		if errors.Is(err, io.EOF) {
			_ = s.frame(8, []byte{0x03, 0xe8}) // 1000; a service that was reset ends the socket without a word
		}
		if err != nil {
			return
		}
	}
}

func (s *session) frame(op byte, p []byte) error {
	h := []byte{0x80 | op, byte(len(p))}
	if len(p) > 125 {
		h = binary.BigEndian.AppendUint16([]byte{0x80 | op, 126}, uint16(len(p)))
	}
	s.wmu.Lock()
	defer s.wmu.Unlock()
	_, err := s.ws.Write(append(h, p...))
	return err
}

func (s *session) fromClient(r *bufio.Reader) {
	defer s.end()
	for {
		var h [14]byte
		if _, err := io.ReadFull(r, h[:2]); err != nil {
			return
		}
		size := uint64(h[1] & 0x7f)
		if ext := map[uint64]int{126: 2, 127: 8}[size]; ext > 0 {
			if _, err := io.ReadFull(r, h[2:2+ext]); err != nil {
				return
			}
			if size = binary.BigEndian.Uint64(h[2:10]); ext == 2 {
				size = uint64(binary.BigEndian.Uint16(h[2:4]))
			}
		}
		if size > 1<<20 || h[1]&0x80 == 0 {
			return // a client masks, and ours sends 16 KiB at most
		}
		var mask [4]byte
		p := make([]byte, size)
		if _, err := io.ReadFull(r, mask[:]); err != nil {
			return
		}
		if _, err := io.ReadFull(r, p); err != nil {
			return
		}
		for i := range p {
			p[i] ^= mask[i&3]
		}
		if !s.pass() {
			return
		}
		switch h[0] & 0x0f {
		case 0, 2:
			if _, err := s.tcp.Write(p); err != nil {
				return
			}
		case 9:
			if s.frame(10, p) != nil {
				return
			}
		case 8:
			_ = s.frame(8, p)
			return
		}
	}
}
