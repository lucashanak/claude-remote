package netin

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

func TestMain(m *testing.M) { testenv.Main(m, testenv.Options{}) }

const magic = "CRP-MAGIC\n"

type vectorFile struct {
	ALPN string `json:"alpn"`
	SNI  string `json:"sni"`
	Keys []struct {
		Name   string `json:"name"`
		PKCS8  string `json:"pkcs8_b64"`
		SPKI   string `json:"spki_hex"`
		PinHex string `json:"pin"`
	} `json:"keys"`
	Devices []struct {
		Name    string `json:"name"`
		Text    string `json:"text"`
		Valid   bool   `json:"valid"`
		Devices []struct {
			Pin, Dev, Name string
			Added          int64
		} `json:"devices"`
	} `json:"devices"`
	DevicesHex []struct {
		Name  string `json:"name"`
		Hex   string `json:"hex"`
		Valid bool   `json:"valid"`
	} `json:"devices_hex"`
	On []struct {
		Text  string `json:"text"`
		Valid bool   `json:"valid"`
		Addr  string `json:"addr"`
	} `json:"on"`
}

var vectors = sync.OnceValue(func() (v vectorFile) {
	b, err := os.ReadFile("../../../protocol/crp/net/vectors.json")
	if err == nil {
		err = json.Unmarshal(b, &v)
	}
	if err != nil {
		panic(err)
	}
	return v
})

// vecKey is a key of the shared vectors: its PEM file, the key and its pin.
func vecKey(name string) (pemText string, key *ecdsa.PrivateKey, pin string) {
	for _, k := range vectors().Keys {
		if k.Name == name {
			der, _ := base64.StdEncoding.DecodeString(k.PKCS8)
			a, err := x509.ParsePKCS8PrivateKey(der)
			if err != nil {
				panic(err)
			}
			return string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})), a.(*ecdsa.PrivateKey), k.PinHex
		}
	}
	panic("no key " + name)
}

func devKey(name string) *ecdsa.PrivateKey { _, k, _ := vecKey(name); return k }

func newKey(t testing.TB) (*ecdsa.PrivateKey, string) {
	t.Helper()
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return k, pinOfKey(t, k)
}

func pinOfKey(t testing.TB, k *ecdsa.PrivateKey) string {
	t.Helper()
	spki, err := x509.MarshalPKIXPublicKey(&k.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	pin, ok := PinOf(spki)
	if !ok {
		t.Fatal("a P-256 key has no pin")
	}
	return pin
}

// selfSigned wraps a key; pad adds an extension of that many bytes.
func selfSigned(t testing.TB, pub, key any, pad int) tls.Certificate {
	t.Helper()
	c := &x509.Certificate{SerialNumber: big.NewInt(7), Subject: pkix.Name{CommonName: "device EVILTEXT"}}
	if pad > 0 {
		c.ExtraExtensions = []pkix.Extension{{Id: []int{1, 3, 6, 1, 4, 1, 99999, 1}, Value: make([]byte, pad)}}
	}
	der, err := x509.CreateCertificate(rand.Reader, c, c, pub, key)
	if err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
}

func certOf(t testing.TB, k *ecdsa.PrivateKey) tls.Certificate {
	return selfSigned(t, &k.PublicKey, k, 0)
}

func clientConfig(certs ...tls.Certificate) *tls.Config {
	return &tls.Config{MinVersion: tls.VersionTLS13, InsecureSkipVerify: true, NextProtos: []string{"crp/1"},
		ServerName: "crd.invalid", Certificates: certs}
}

// fix is one running entry on a private directory.
type fix struct {
	t   testing.TB
	dir string
	s   *Server

	mu      sync.Mutex
	lines   []string
	handled int

	cancel context.CancelFunc
	done   chan struct{}
}

func (f *fix) path(name string) string { return filepath.Join(f.dir, name) }

// put replaces a file the way its owner must: a new file renamed into place.
func (f *fix) put(name, text string) {
	f.t.Helper()
	tmp := f.path(name + ".tmp")
	if err := os.WriteFile(tmp, []byte(text), 0o600); err != nil {
		f.t.Fatal(err)
	}
	if err := os.Rename(tmp, f.path(name)); err != nil {
		f.t.Fatal(err)
	}
}

func (f *fix) del(name string) {
	f.t.Helper()
	if err := testenv.SafeRemoveAll(f.path(name)); err != nil {
		f.t.Fatal(err)
	}
}

const (
	onFile      = "crd-net.on"
	keyFile     = "crd/net/server.key"
	devicesFile = "crd/net/devices"
	onText      = "crd-net 1 127.0.0.1:8443\n"
)

func line(pin, dev string) string { return pin + " " + dev + " 1 test\n" }

func twoDevices() string {
	_, _, p1 := vecKey("device-1")
	_, _, p2 := vecKey("device-2")
	return line(p1, "phone-1") + line(p2, "laptop1")
}

// files makes a valid directory: server-1, device-1 = phone-1, device-2 = laptop1.
func files(t testing.TB) *fix {
	t.Helper()
	f := &fix{t: t, dir: filepath.Join(testenv.NewRoot(t).Dir, "cr")}
	if err := os.MkdirAll(f.path("crd/net"), 0o700); err != nil {
		t.Fatal(err)
	}
	keyPEM, _, _ := vecKey("server-1")
	f.put(onFile, onText)
	f.put(keyFile, keyPEM)
	f.put(devicesFile, twoDevices())
	f.s = withLimits(f, Limits{PerAddr: Rate{1e6, 1e6}, Total: Rate{1e6, 1e6}}) // the tests knock fast, all from one address
	return f
}

func withLimits(f *fix, l Limits) *Server {
	s := New(Config{Dir: f.dir, Handle: echo, Log: f.log, Limits: l})
	listen := s.listen
	s.listen = func(addr string) (net.Listener, error) { return listen("127.0.0.1:0") }
	return s
}

// start runs the entry, after set had a chance to change it.
func start(t testing.TB, set func(*fix)) *fix {
	t.Helper()
	f := files(t)
	if set != nil {
		set(f)
	}
	handle := f.s.c.Handle
	f.s.c.Handle = func(c *Conn) {
		f.mu.Lock()
		f.handled++
		f.mu.Unlock()
		handle(c)
	}
	ctx, cancel := context.WithCancel(context.Background())
	f.cancel, f.done = cancel, make(chan struct{})
	go func() {
		defer close(f.done)
		if err := f.s.Run(ctx); err != nil {
			t.Error(err)
		}
	}()
	t.Cleanup(f.stop)
	return f
}

func (f *fix) stop() {
	f.cancel()
	select {
	case <-f.done:
	case <-time.After(5 * time.Second):
		f.t.Error("Run did not return")
	}
}

func (f *fix) log(ev string, kv ...any) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.lines = append(f.lines, strings.TrimSpace(ev+" "+fmt.Sprintln(kv...)))
}

func (f *fix) logged() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.lines...)
}

func (f *fix) handlerCalls() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.handled
}

// rejected is how many refusals of a class were counted so far, logged or not.
func (f *fix) rejected(reason string) int {
	n := 0
	for _, l := range f.logged() {
		var k int
		if _, err := fmt.Sscanf(l, "net-reject class "+reason+" n %d", &k); err == nil {
			n += k
		}
	}
	f.s.rep.mu.Lock()
	defer f.s.rep.mu.Unlock()
	if t := f.s.rep.sums[class{"net-reject", reason}]; t != nil {
		n += t.n
	}
	return n
}

func (f *fix) waitRejected(reason string, n int) {
	f.t.Helper()
	eventually(f.t, 3*time.Second, fmt.Sprintf("%d refusals of class %s", n, reason), func() bool { return f.rejected(reason) >= n })
}

func eventually(t testing.TB, limit time.Duration, what string, ok func() bool) time.Duration {
	t.Helper()
	from := time.Now()
	for !ok() {
		if time.Since(from) > limit {
			t.Fatalf("not within %v: %s", limit, what)
		}
		time.Sleep(5 * time.Millisecond)
	}
	return time.Since(from)
}

// addr waits for the entry to be open.
func (f *fix) addr() string {
	f.t.Helper()
	eventually(f.t, 3*time.Second, "open entry", func() bool { return f.s.Status().Open })
	return f.s.Status().Addr
}

// echo greets and sends back what it reads.
func echo(c *Conn) {
	if _, err := c.Write([]byte(magic)); err != nil {
		return
	}
	b := make([]byte, 4096)
	for {
		n, err := c.Read(b)
		if err != nil {
			return
		}
		if _, err := c.Write(b[:n]); err != nil {
			return
		}
	}
}

type client struct {
	*tls.Conn
	r *bufio.Reader
}

// connect dials and waits for the greeting; err is any failure on the way.
func connect(t testing.TB, addr string, cfg *tls.Config) (*client, error) {
	t.Helper()
	raw, err := net.DialTimeout("tcp4", addr, 2*time.Second)
	if err != nil {
		return nil, err
	}
	t.Cleanup(func() { raw.Close() })
	return greet(raw, cfg)
}

func greet(raw net.Conn, cfg *tls.Config) (*client, error) {
	raw.SetDeadline(time.Now().Add(8 * time.Second))
	c := &client{Conn: tls.Client(raw, cfg)}
	c.r = bufio.NewReader(c.Conn)
	if err := c.Handshake(); err != nil {
		raw.Close()
		return nil, err
	}
	s, err := c.r.ReadString('\n')
	if s != magic {
		raw.Close()
		return nil, fmt.Errorf("greeting %q: %v", s, err)
	}
	raw.SetDeadline(time.Time{})
	return c, nil
}

func mustConnect(t testing.TB, addr string, cfg *tls.Config) *client {
	t.Helper()
	c, err := connect(t, addr, cfg)
	if err != nil {
		t.Fatal(err)
	}
	return c
}

func (c *client) echoes(t testing.TB) {
	t.Helper()
	c.SetDeadline(time.Now().Add(3 * time.Second))
	defer c.SetDeadline(time.Time{})
	if _, err := c.Write([]byte("ping\n")); err != nil {
		t.Fatal(err)
	}
	if s, err := c.r.ReadString('\n'); s != "ping\n" {
		t.Fatalf("echo %q: %v", s, err)
	}
}

// ends waits for the end of the connection and returns how it ended and after what time.
func (c *client) ends(t testing.TB, limit time.Duration) (error, time.Duration) {
	t.Helper()
	from := time.Now()
	c.SetReadDeadline(from.Add(limit))
	for {
		if _, err := c.r.ReadByte(); err != nil {
			if took := time.Since(from); took < limit {
				return err, took
			}
			t.Fatalf("still connected after %v", limit)
		}
	}
}
