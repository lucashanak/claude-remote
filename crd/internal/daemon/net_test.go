package daemon

import (
	"bufio"
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/netin"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// hookRPC is an rpc handler that does what the test says and hands out the connections it saw.
type hookRPC struct {
	exec func(RPCConn, crp.Frame) error
	gone func(RPCConn)
	stop func()
}

func (h *hookRPC) Exec(c RPCConn, f crp.Frame) error { return h.exec(c, f) }
func (h *hookRPC) Gone(c RPCConn) {
	if h.gone != nil {
		h.gone(c)
	}
}
func (h *hookRPC) Stop() {
	if h.stop != nil {
		h.stop()
	}
}
func (h *hookRPC) Resume()                 {}
func (h *hookRPC) Heartbeat() time.Time    { return time.Now() }
func (h *hookRPC) Stats(func(k, v string)) {}

type netRig struct {
	t    *testing.T
	p    Paths
	stop func() int
	addr string
	key  *ecdsa.PrivateKey
	devs []*ecdsa.PrivateKey
}

func p256(t testing.TB) *ecdsa.PrivateKey {
	t.Helper()
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func pinOf(t testing.TB, k *ecdsa.PrivateKey) string {
	t.Helper()
	spki, err := x509.MarshalPKIXPublicKey(&k.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	pin, ok := netin.PinOf(spki)
	if !ok {
		t.Fatal("no pin")
	}
	return pin
}

func devName(i int) string { return fmt.Sprintf("dev-%02d", i) }

// newNetRig serves with rpc (nil: none) and opens the entry on 127.0.0.1 for n devices.
func newNetRig(t *testing.T, n int, rpc *hookRPC) *netRig {
	t.Helper()
	if rpc != nil {
		old := rpcFactory
		t.Cleanup(func() { rpcFactory = old })
		RegisterRPC(func(*RPCEnv) (RPCHandler, error) { return rpc, nil })
	}
	old := netLimits
	t.Cleanup(func() { netLimits = old })
	netLimits = netin.Limits{PerAddr: netin.Rate{PerSecond: 1e6, Burst: 1e6}, Total: netin.Rate{PerSecond: 1e6, Burst: 1e6}}
	r := &netRig{t: t, key: p256(t)}
	for range n {
		r.devs = append(r.devs, p256(t))
	}
	r.p, r.stop = serveInProcess(t)
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	r.addr = ln.Addr().String()
	ln.Close()
	if err := os.MkdirAll(filepath.Join(r.p.CR, "crd", "net"), 0o700); err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(r.key)
	if err != nil {
		t.Fatal(err)
	}
	r.put("crd/net/server.key", string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})))
	r.list(r.devs...)
	r.put("crd-net.on", "crd-net 1 "+r.addr+"\n")
	r.waitLog("ev=net-open", 5*time.Second)
	return r
}

func (r *netRig) put(name, text string) {
	r.t.Helper()
	p := filepath.Join(r.p.CR, name)
	if err := os.WriteFile(p+".tmp", []byte(text), 0o600); err != nil {
		r.t.Fatal(err)
	}
	if err := os.Rename(p+".tmp", p); err != nil {
		r.t.Fatal(err)
	}
}

// list puts these devices on the list; the names stay the ones of r.devs.
func (r *netRig) list(devs ...*ecdsa.PrivateKey) {
	r.t.Helper()
	text := ""
	for i, k := range r.devs {
		for _, d := range devs {
			if d == k {
				text += pinOf(r.t, k) + " " + devName(i) + " 1 SECRETNAME\n"
			}
		}
	}
	r.put("crd/net/devices", text)
}

func (r *netRig) log() string { b, _ := os.ReadFile(r.p.Log); return string(b) }

func (r *netRig) waitLog(what string, limit time.Duration) {
	r.t.Helper()
	for end := time.Now().Add(limit); !strings.Contains(r.log(), what); time.Sleep(10 * time.Millisecond) {
		if time.Now().After(end) {
			r.t.Fatalf("no %q in the log:\n%s", what, r.log())
		}
	}
}

// dial opens the TLS connection of device i, without a HELLO. rcvbuf > 0 makes a client whose kernel holds little.
func (r *netRig) dial(i, rcvbuf int) *tls.Conn {
	r.t.Helper()
	k := r.devs[i]
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1)}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &k.PublicKey, k)
	if err != nil {
		r.t.Fatal(err)
	}
	raw, err := net.DialTimeout("tcp4", r.addr, 5*time.Second)
	if err != nil {
		r.t.Fatal(err)
	}
	if rcvbuf > 0 {
		_ = raw.(*net.TCPConn).SetReadBuffer(rcvbuf)
	}
	c := tls.Client(raw, &tls.Config{MinVersion: tls.VersionTLS13, InsecureSkipVerify: true, NextProtos: []string{netin.ALPN},
		Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: k}}})
	r.t.Cleanup(func() { raw.Close() })
	_ = c.SetDeadline(time.Now().Add(20 * time.Second))
	if err := c.Handshake(); err != nil {
		r.t.Fatal(err)
	}
	return c
}

func helloOf(dev string, link int) crp.Frame {
	return crp.NewFrame(crp.HELLO, crp.Obj{"proto": []any{int64(1)}, "dev": dev, "link": fmt.Sprintf("%016x", link), "att": int64(1),
		"ie": "0000000000000000", "app": "t", "feats": []any{"rpc.exec"}, "maxFrame": int64(crp.DefaultMaxFrame)}, nil)
}

func rpcFrame(id int64) crp.Frame {
	return crp.NewFrame(crp.RPC, crp.Obj{"id": id, "m": "exec", "tag": "health", "cmd": "true", "ms": int64(1000), "kind": "short"}, nil)
}

// greet says HELLO on c and returns the reader and the first frame.
func greet(t *testing.T, c net.Conn, hello crp.Frame) (*crp.Reader, crp.Frame) {
	t.Helper()
	if _, err := c.Write([]byte(crp.Magic)); err != nil {
		t.Fatal(err)
	}
	writeFrame(t, c, hello)
	br := bufio.NewReader(c)
	if err := crp.ReadMagic(br); err != nil {
		t.Fatal(err)
	}
	rd := crp.NewReader(br, crp.S2C)
	f, err := rd.Next()
	if err != nil {
		t.Fatal(err)
	}
	return rd, f
}

// open is a served connection of device i.
func (r *netRig) open(i, link, rcvbuf int) (*tls.Conn, *crp.Reader) {
	r.t.Helper()
	c := r.dial(i, rcvbuf)
	rd, f := greet(r.t, c, helloOf(devName(i), link))
	if f.Type != crp.WELCOME {
		r.t.Fatalf("first frame %s %v", f.Type.Name(), f.Header)
	}
	return c, rd
}

func (r *netRig) unix() net.Conn {
	r.t.Helper()
	c, err := net.Dial("unix", r.p.Sock)
	if err != nil {
		r.t.Fatal(err)
	}
	r.t.Cleanup(func() { c.Close() })
	_ = c.SetDeadline(time.Now().Add(20 * time.Second))
	if _, err := fmt.Fprintf(c, "crd-shim 1 {\"uid\":%d,\"env\":{\"LANG\":\"x\"}}\n", os.Getuid()); err != nil {
		r.t.Fatal(err)
	}
	return c
}

// lastBye reads to the end and returns the code of the last frame when it was a BYE.
func lastBye(rd *crp.Reader) (string, error) {
	code := ""
	for {
		f, err := rd.Next()
		if err != nil {
			return code, err
		}
		if code = ""; f.Type == crp.BYE {
			code, _ = crp.Str(f.Header, "code")
		}
	}
}

func bulkFrame() crp.Frame {
	return crp.NewFrame(crp.EV, crp.Obj{"st": "ev", "ep": "e", "seq": int64(1)}, make([]byte, 60<<10))
}

func TestNetConnectionIsServedLikeOneOfTheSocket(t *testing.T) {
	t.Setenv("LC_ALL", "")
	t.Setenv("LC_CTYPE", "")
	t.Setenv("LANG", "C")
	var mu sync.Mutex
	seen := map[string]map[string]string{}
	r := newNetRig(t, 1, &hookRPC{exec: func(c RPCConn, f crp.Frame) error {
		mu.Lock()
		defer mu.Unlock()
		seen[c.Dev()] = c.PreludeEnv()
		c.Send(crp.NewFrame(crp.RPCRES, crp.Obj{"id": f.Header["id"], "ok": true}, nil))
		return nil
	}})
	c, rd := r.open(0, 1, 0)
	pingAlive(t, c, rd, 7)
	u := r.unix()
	urd, f := greet(t, u, helloOf("dev-unix", 2))
	if f.Type != crp.WELCOME {
		t.Fatalf("unix: %s", f.Type.Name())
	}
	for _, x := range []struct {
		c  net.Conn
		rd *crp.Reader
	}{{c, rd}, {u, urd}} {
		writeFrame(t, x.c, rpcFrame(1))
		if f, err := x.rd.Next(); err != nil || f.Type != crp.RPCRES {
			t.Fatalf("%s %v", f.Type.Name(), err)
		}
	}
	mu.Lock()
	if e, ok := seen["dev-00"]; !ok || len(e) != 1 || e["LANG"] != "C.UTF-8" || seen["dev-unix"]["LANG"] != "x" {
		t.Fatalf("environments %v", seen)
	}
	mu.Unlock()
	c.Close()
	u.Close()
	r.waitLog("ev=conn-close conn=c-0001", 3*time.Second)
	r.waitLog("ev=conn-close conn=c-0002", 3*time.Second)
	via := " via=net pin=" + pinOf(t, r.devs[0])[:16]
	for _, l := range strings.Split(r.log(), "\n") {
		for _, ev := range []string{"ev=conn-open", "ev=conn-close"} {
			if strings.Contains(l, ev) && strings.Contains(l, "c-0001") != strings.HasSuffix(l, via) {
				t.Fatalf("line %q", l)
			}
		}
	}
	if l := r.log(); strings.Contains(l, "SECRETNAME") || strings.Contains(l, pinOf(t, r.devs[0])) {
		t.Fatalf("a name or a whole pin in the log:\n%s", l)
	}
}

func TestNetEnvironmentKeepsLettersWhole(t *testing.T) {
	for _, u := range []struct {
		unit map[string]string
		want string
	}{
		{map[string]string{}, "LANG"},
		{map[string]string{"LANG": "C"}, "LANG"},
		{map[string]string{"LANG": "C.UTF-8", "LC_ALL": "C"}, "LC_ALL"},
		{map[string]string{"LANG": "C.UTF-8", "LC_CTYPE": "POSIX"}, "LC_CTYPE"},
		{map[string]string{"LC_CTYPE": "C", "LC_ALL": "C"}, "LC_ALL"},
		{map[string]string{"LANG": "cs_CZ.UTF-8"}, ""},
		{map[string]string{"LANG": "C", "LC_ALL": "en_US.utf8"}, ""},
	} {
		got := netEnv(func(k string) string { return u.unit[k] })
		if (u.want == "" && got != nil) || (u.want != "" && (len(got) != 1 || got[u.want] != "C.UTF-8")) {
			t.Fatalf("unit %v: %v", u.unit, got)
		}
		env := []string{"PATH=" + os.Getenv("PATH")}
		for _, m := range []map[string]string{u.unit, got} { // the later one wins, like in an rpc child
			for k, v := range m {
				if v != "en_US.utf8" && v != "cs_CZ.UTF-8" { // may not be installed here
					env = append(env, k+"="+v)
				}
			}
		}
		if u.want == "" {
			continue
		}
		out, err := testenv.Command(t, env, "/bin/sh", "-c", `printf 'žluť\n' | sed 's/^.//'`).Output()
		if err != nil || string(out) != "luť\n" {
			t.Fatalf("unit %v: %q %v", u.unit, out, err)
		}
	}
}

func TestNetHelloWithAnotherDevIsRefused(t *testing.T) {
	r := newNetRig(t, 2, nil)
	c := r.dial(0, 0)
	_, f := greet(t, c, helloOf(devName(1), 1))
	if f.Type != crp.BYE || f.Header["code"] != crp.EProto {
		t.Fatalf("%s %v", f.Type.Name(), f.Header)
	}
	if l := r.log(); strings.Contains(l, "ev=conn-open") || !strings.Contains(l, "ev=conn-dev-refused via=net pin=") {
		t.Fatalf("log:\n%s", l)
	}
}

func TestNetReplacesTheSameDeviceOfTheSocket(t *testing.T) {
	r := newNetRig(t, 1, nil)
	u := r.unix()
	urd, _ := greet(t, u, helloOf(devName(0), 1))
	h := helloOf(devName(0), 1)
	h.Header["att"] = int64(2)
	c := r.dial(0, 0)
	rd, f := greet(t, c, h)
	if f.Type != crp.WELCOME {
		t.Fatalf("%s %v", f.Type.Name(), f.Header)
	}
	if code, err := lastBye(urd); code != crp.Superseded {
		t.Fatalf("the replaced one: %q %v", code, err)
	}
	pingAlive(t, c, rd, 1)
}

// The entry closes the connection when the handler returns, so the handler has to wait for the writer.
func TestNetLastByeArrives(t *testing.T) {
	r := newNetRig(t, 1, &hookRPC{exec: func(c RPCConn, _ crp.Frame) error {
		for range 100 {
			c.Send(bulkFrame())
		}
		return nil
	}})
	check := func(i int, c net.Conn, rd *crp.Reader) {
		t.Helper()
		writeFrame(t, c, helloOf(devName(0), 1)) // a second HELLO
		if code, err := lastBye(rd); code != crp.EProto {
			t.Fatalf("round %d: last frame %q, then %v", i, code, err)
		}
		c.Close()
	}
	for i := range 300 {
		c, rd := r.open(0, i, 0)
		check(i, c, rd)
	}
	for i := range 20 { // the writer is in the middle of a frame
		c, rd := r.open(0, 1000+i, 64<<10)
		writeFrame(t, c, rpcFrame(1))
		if _, err := rd.Next(); err != nil {
			t.Fatal(err)
		}
		check(i, c, rd)
	}
}

// A client that closed its side and takes the queue slowly never meets the deadline of one write, but it does not hold the handler
// longer than WriteTimeout.
func TestNetHandlerNeverWaitsLongerThanWriteTimeout(t *testing.T) {
	t.Setenv("CRD_TEST_WRITE_MS", "1000")
	r := newNetRig(t, 1, &hookRPC{exec: func(c RPCConn, _ crp.Frame) error {
		c.Send(crp.NewFrame(crp.EV, crp.Obj{"st": "ev", "ep": "e", "seq": int64(1)}, bytes.Repeat([]byte("x"), 900<<10)))
		return nil
	}})
	c, _ := r.open(0, 1, 64<<10)
	for id := range int64(16) {
		writeFrame(t, c, rpcFrame(id+1))
	}
	if err := c.CloseWrite(); err != nil { // the end of the client's side: what is queued still goes out
		t.Fatal(err)
	}
	stop := make(chan struct{})
	defer close(stop)
	go func() {
		b := make([]byte, 64<<10)
		for {
			select {
			case <-stop:
				return
			case <-time.After(20 * time.Millisecond):
				_, _ = c.NetConn().Read(b)
			}
		}
	}()
	r.waitLog("ev=conn-close", 3*time.Second)
	start := time.Now()
	for handlers("handleNet") > 0 {
		if time.Since(start) > 2500*time.Millisecond {
			t.Fatal("the handler still waits")
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// handlers counts the goroutines that are inside the method.
func handlers(method string) int {
	b := make([]byte, 4<<20)
	return strings.Count(string(b[:runtime.Stack(b, true)]), "daemon.(*Server)."+method+"(")
}

func TestNetRevokedDeviceRunsNothingMore(t *testing.T) {
	var calls atomic.Int32
	var early atomic.Bool
	running := make(chan struct{})
	var busy atomic.Bool
	r := newNetRig(t, 2, &hookRPC{exec: func(c RPCConn, _ crp.Frame) error {
		if calls.Add(1) == 1 {
			busy.Store(true)
			close(running)
			select {
			case <-c.Done(): // what a running command is ended by
			case <-time.After(8 * time.Second):
			}
			time.Sleep(200 * time.Millisecond)
			busy.Store(false)
		}
		return nil
	}, gone: func(RPCConn) {
		if busy.Load() {
			early.Store(true) // the clean-up ran beside the reader
		}
	}})
	c, rd := r.open(0, 1, 0)
	other, ord := r.open(1, 1, 0)
	var all []byte
	for id := range int64(51) {
		b, err := crp.Encode(rpcFrame(id + 1))
		if err != nil {
			t.Fatal(err)
		}
		all = append(all, b...)
	}
	if _, err := c.Write(all); err != nil {
		t.Fatal(err)
	}
	<-running
	start := time.Now()
	r.list(r.devs[1])
	if _, err := rd.Next(); err == nil {
		t.Fatal("a frame after the end")
	}
	if d := time.Since(start); d > 1500*time.Millisecond {
		t.Fatalf("the end came after %v", d)
	}
	r.waitLog("cause=net-gone via=net", 3*time.Second)
	if d := time.Since(start); d > 2500*time.Millisecond {
		t.Fatalf("a running command learnt it after %v", d)
	}
	if n := calls.Load(); n != 1 {
		t.Fatalf("%d commands started, 50 of them after the device was revoked", n)
	}
	if early.Load() {
		t.Fatal("the connection was cleaned up while its reader was in a command")
	}
	pingAlive(t, other, ord, 3)
}

// goneConn is a connection of the network whose end watchGone has not noticed yet.
func goneConn(s *Server) *conn {
	done := make(chan struct{})
	close(done)
	c := &conn{s: s, id: "x", origin: origin{net: true, done: done, kill: func() {}}, done: make(chan struct{}), feats: map[string]bool{}}
	c.w = newWriter(&recW{}, crp.DefaultMaxFrame, func() {})
	return c
}

// The check in front of dispatch asks the entry itself: dead comes later, from another goroutine.
func TestNetDispatchAsksTheEntryItself(t *testing.T) {
	s := testServer(t, nil)
	ran := 0
	s.rpc = &hookRPC{exec: func(RPCConn, crp.Frame) error { ran++; return nil }}
	h, _ := crp.Encode(helloOf("d", 1))
	b, _ := crp.Encode(rpcFrame(1))
	for _, gone := range []bool{true, false} {
		c := goneConn(s)
		if !gone {
			c.origin.done = make(chan struct{})
		}
		c.feats["rpc.exec"] = true
		srv, _ := socketPair(t)
		c.nc = srv
		ran = 0
		rd := crp.NewReader(bytes.NewReader(append(h, b...)), crp.C2S)
		if _, err := rd.Next(); err != nil {
			t.Fatal(err)
		}
		c.readLoop(rd)
		if want := map[bool]int{true: 0, false: 1}[gone]; ran != want {
			t.Fatalf("gone=%v: %d commands ran", gone, ran)
		}
		if want := map[bool]string{true: "net-gone", false: "eof"}[gone]; c.cause() != want {
			t.Fatalf("gone=%v: cause %s", gone, c.cause())
		}
	}
}

func TestNetDoneSaysWhatDispatchSays(t *testing.T) {
	c := goneConn(testServer(t, nil))
	if !closed(c.Done()) {
		t.Fatal("Done is open although the entry gave the connection up")
	}
	c.closeDone() // closeConn after it
	c.origin, c.done, c.doneOnce = origin{}, make(chan struct{}), sync.Once{}
	if closed(c.Done()) {
		t.Fatal("Done of a live connection of the socket is closed")
	}
}

func TestNetWatcherEndsWithItsConnection(t *testing.T) {
	// a connection that ended by itself, before the entry gave it up
	s := testServer(t, nil)
	own := goneConn(s)
	own.origin.done = make(chan struct{})
	own.closeDone()
	ended := make(chan struct{})
	go func() { s.watchGone(own); close(ended) }()
	select {
	case <-ended:
	case <-time.After(3 * time.Second):
		t.Fatal("the watcher waits for the entry only")
	}
	r := newNetRig(t, 1, nil)
	c, rd := r.open(0, 1, 0)
	pingAlive(t, c, rd, 1)
	if n := handlers("watchGone"); n != 1 {
		t.Fatalf("%d watchers", n)
	}
	c.Close()
	r.waitLog("ev=conn-close", 3*time.Second)
	for end := time.Now().Add(3 * time.Second); handlers("watchGone")+handlers("handleNet") > 0; time.Sleep(10 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("a goroutine of the closed connection is left")
		}
	}
}

func TestNetPanicClosesOnlyItsConnection(t *testing.T) {
	r := newNetRig(t, 1, &hookRPC{exec: func(RPCConn, crp.Frame) error { panic("SECRETNAME") }})
	c, rd := r.open(0, 1, 0)
	other, ord := r.open(0, 2, 0)
	writeFrame(t, c, rpcFrame(1))
	if _, err := rd.Next(); err == nil {
		t.Fatal("still served")
	}
	r.waitLog("ev=conn-close conn=c-0001", 3*time.Second)
	if l := r.log(); !strings.Contains(l, "ev=CRITICAL panic=") || strings.Contains(l, "SECRETNAME") {
		t.Fatalf("log:\n%s", l)
	}
	pingAlive(t, other, ord, 2)
}

// The two ways in have separate limits: 64 of the socket and 16 of the network at once, and connections of the network
// that never say HELLO take no handshake place of the socket.
func TestNetAndSocketHaveSeparateLimits(t *testing.T) {
	r := newNetRig(t, 4, nil)
	var silent []*tls.Conn
	for i := range 16 {
		silent = append(silent, r.dial(i/4, 0))
	}
	u := r.unix()
	urd, f := greet(t, u, helloOf("first", 1))
	if f.Type != crp.WELCOME {
		t.Fatalf("beside 16 silent ones: %s %v", f.Type.Name(), f.Header)
	}
	if l := r.log(); strings.Contains(l, "hs-evicted") || strings.Contains(l, "conn-limit") {
		t.Fatalf("log:\n%s", l)
	}
	type served struct {
		c  net.Conn
		rd *crp.Reader
	}
	all := []served{{u, urd}}
	for i, c := range silent {
		rd, f := greet(t, c, helloOf(devName(i/4), i))
		if f.Type != crp.WELCOME {
			t.Fatalf("net %d: %s %v", i, f.Type.Name(), f.Header)
		}
		all = append(all, served{c, rd})
	}
	for i := 1; i < MaxConnsHost; i++ {
		c := r.unix()
		rd, f := greet(t, c, helloOf(fmt.Sprintf("unix-%02d", i/4), i))
		if f.Type != crp.WELCOME {
			t.Fatalf("unix %d: %s %v", i, f.Type.Name(), f.Header)
		}
		all = append(all, served{c, rd})
	}
	over, err := net.Dial("unix", r.p.Sock) // says nothing: the answer comes, and the end, before anything is read
	if err != nil {
		t.Fatal(err)
	}
	defer over.Close()
	if _, f := greetRefused(t, over); f.Header["code"] != crp.EBusy {
		t.Fatalf("one too many on the socket: %s %v", f.Type.Name(), f.Header)
	}
	for i, x := range all {
		pingAlive(t, x.c, x.rd, int64(i))
	}
}

// greetRefused reads the answer of a server that refuses before it reads the HELLO.
func greetRefused(t *testing.T, c net.Conn) (*crp.Reader, crp.Frame) {
	t.Helper()
	_ = c.SetDeadline(time.Now().Add(10 * time.Second))
	br := bufio.NewReader(c)
	if err := crp.ReadMagic(br); err != nil {
		t.Fatal(err)
	}
	rd := crp.NewReader(br, crp.S2C)
	f, err := rd.Next()
	if err != nil {
		t.Fatal(err)
	}
	return rd, f
}

func TestNetQueuesHaveTheirOwnBudget(t *testing.T) {
	if netQueueBudget != 16<<20 {
		t.Fatalf("netQueueBudget %d", netQueueBudget)
	}
	defer func(n, h int64) { netQueueBudget, hostQueueBudget = n, h }(netQueueBudget, hostQueueBudget)
	r := newShedRig(t)
	netQueueBudget, hostQueueBudget = int64(10*r.fs), int64(100*r.fs)
	mk := func(id string, net bool, frames int, age time.Duration) (*conn, *int) {
		c, killed := r.conn(id, 0)
		c.origin.net = net
		for range frames {
			c.Send(r.frame)
		}
		stall(c, age)
		return c, killed
	}
	_, unix := mk("u", false, 30, time.Hour)
	_, slow := mk("n1", true, 3, time.Minute)
	greedy, greedyKilled := mk("n2", true, 7, time.Second)
	if *unix+*slow+*greedyKilled != 0 {
		t.Fatal("closed within the budget")
	}
	greedy.Send(r.frame)
	if *unix != 0 || *slow != 0 || *greedyKilled == 0 { // the slow one has stood longer, but holds less than its share
		t.Fatalf("closed: socket %d, slow %d, greedy %d", *unix, *slow, *greedyKilled)
	}
	if b, _ := os.ReadFile(r.s.Log.path); !strings.Contains(string(b), "conn=n2 scope=net") {
		t.Fatalf("log %q", b)
	}
	// of several over their share the longest stalled
	_, old := mk("n3", true, 0, 0)
	for _, id := range []string{"n3", "n4"} {
		_, k := mk(id, true, 4, time.Hour)
		if id == "n3" {
			old = k
		} else if *k != 0 {
			t.Fatal("the fresh one went")
		}
	}
	if *old == 0 || *slow != 0 {
		t.Fatalf("closed: slow %d, stalled %d", *slow, *old)
	}
	// over the budget of the host the rule is the old one: the longest stalled, wherever it came from
	hostQueueBudget = r.s.qTotal.Load() + 1
	c, _ := r.conn("u2", 0)
	c.Send(r.frame)
	if *unix == 0 || *slow != 0 {
		t.Fatalf("host budget: socket %d, slow %d", *unix, *slow)
	}
}

func TestNetByeOfAShutdown(t *testing.T) {
	r := newNetRig(t, 1, nil)
	var rds []*crp.Reader
	for i := range 4 {
		_, rd := r.open(0, i, 0)
		rds = append(rds, rd)
	}
	if rc := r.stop(); rc != 0 {
		t.Fatalf("rc %d", rc)
	}
	for i, rd := range rds {
		if code, err := lastBye(rd); code != crp.EShutdown {
			t.Fatalf("connection %d: %q %v", i, code, err)
		}
	}
	if handlers("handleNet") != 0 {
		t.Fatal("a handler outlived Serve")
	}
	if c, err := net.DialTimeout("tcp4", r.addr, time.Second); err == nil {
		c.Close()
		t.Fatal("the port outlived Serve")
	}
}

func TestShutdownWithTwoThatDoNotRead(t *testing.T) {
	r := newNetRig(t, 1, &hookRPC{exec: func(c RPCConn, _ crp.Frame) error {
		for range 120 {
			c.Send(bulkFrame())
		}
		return nil
	}})
	for i := range 2 {
		c, _ := r.open(0, i, 4096)
		writeFrame(t, c, rpcFrame(1))
	}
	time.Sleep(300 * time.Millisecond)
	start := time.Now()
	if rc := r.stop(); rc != 0 {
		t.Fatalf("rc %d", rc)
	}
	if d := time.Since(start); d < time.Second || d > 6*time.Second {
		t.Fatalf("the stop took %v (below 1 s the clients did read)", d)
	}
}

func TestStopNetKillsOnlyTheNetwork(t *testing.T) {
	s := testServer(t, nil)
	n, u := 0, 0
	s.stopNet([]*conn{{origin: origin{net: true, kill: func() { n++ }}}, {origin: origin{kill: func() { u++ }}}})
	if n != 1 || u != 0 {
		t.Fatalf("killed: network %d, socket %d", n, u)
	}
}

func TestNetSwitches(t *testing.T) {
	r := newNetRig(t, 1, nil)
	u := r.unix()
	urd, _ := greet(t, u, helloOf("dev-unix", 9))
	_, rd := r.open(0, 1, 0)
	start := time.Now()
	r.put("crd-net.off", "")
	if f, err := rd.Next(); err == nil {
		t.Fatalf("%s after crd-net.off", f.Type.Name())
	}
	if d := time.Since(start); d > 1500*time.Millisecond {
		t.Fatalf("closed after %v", d)
	}
	pingAlive(t, u, urd, 1)
	if err := testenv.SafeRemoveAll(filepath.Join(r.p.CR, "crd-net.off")); err != nil {
		t.Fatal(err)
	}
	for end := time.Now().Add(5 * time.Second); strings.Count(r.log(), "ev=net-open") < 2; time.Sleep(20 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("not open again")
		}
	}
	_, rd = r.open(0, 2, 0)
	r.put("crd.off", "")
	if code, err := lastBye(rd); code != crp.EOff {
		t.Fatalf("crd.off: %q %v", code, err)
	}
}

func TestServeOpensNothingByItself(t *testing.T) {
	p, _ := serveInProcess(t)
	time.Sleep(700 * time.Millisecond)
	for _, name := range []string{"crd-net.on", "crd/net"} {
		if _, err := os.Lstat(filepath.Join(p.CR, name)); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("%s: %v", name, err)
		}
	}
	if b, _ := os.ReadFile(p.Log); strings.Contains(string(b), "net-open") {
		t.Fatalf("log:\n%s", b)
	}
}

// A stuck entry shows in the stats line and never stops the watchdog's ping.
func TestNetIsNoReasonToRestart(t *testing.T) {
	s := testServer(t, nil)
	s.hbAcc.Store(time.Now().UnixNano())
	s.net = netin.New(netin.Config{Dir: t.TempDir(), Handle: s.handleNet, Log: s.Log.Log}) // never ran: no heartbeat
	if !s.Healthy() {
		t.Fatal("the entry decides about the health of the daemon")
	}
	if l := s.StatsLine(); !strings.Contains(l, " net_open=0 net_conns=0 net_throttled=0 net_beat_s=-1 ") {
		t.Fatalf("stats %q", l)
	}
}

// A replaced connection that does not read is gone within a second or so, not after the deadline of its write.
func TestNetReplacedConnectionThatHangs(t *testing.T) {
	r := newNetRig(t, 1, &hookRPC{exec: func(c RPCConn, _ crp.Frame) error {
		for range 120 {
			c.Send(bulkFrame())
		}
		return nil
	}})
	c, _ := r.open(0, 1, 4096)
	writeFrame(t, c, rpcFrame(1))
	time.Sleep(300 * time.Millisecond)
	h := helloOf(devName(0), 1)
	h.Header["att"] = int64(2)
	start := time.Now()
	c2 := r.dial(0, 0)
	rd, _ := greet(t, c2, h)
	r.waitLog("ev=conn-close conn=c-0001", 4*time.Second)
	if d := time.Since(start); d > 2500*time.Millisecond {
		t.Fatalf("it held on for %v", d)
	}
	for handlers("handleNet") > 1 {
		if time.Since(start) > 2500*time.Millisecond {
			t.Fatal("its handler still runs")
		}
		time.Sleep(10 * time.Millisecond)
	}
	pingAlive(t, c2, rd, 1)
}

// hangConn is a connection whose Close waits for the kill, like TLS for a peer that does not read.
type hangConn struct {
	net.Conn
	killed chan struct{}
}

func (h *hangConn) Close() error { <-h.killed; return nil }

func TestNetEndDoesNotWaitForThePeer(t *testing.T) {
	h := &hangConn{killed: make(chan struct{})}
	o := origin{net: true, kill: func() { close(h.killed) }}
	done := make(chan struct{})
	go func() { o.end(h); close(done) }()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("still waiting for the end of TLS")
	}
}

// The way back over SSH is open to a device whose four places of the network are taken, and the other way round.
func TestNetAndSocketCountADeviceApart(t *testing.T) {
	r := newNetRig(t, 1, nil)
	for i := range MaxConnsPerDev {
		r.open(0, i, 0)
	}
	for i := range MaxConnsPerDev + 1 {
		_, f := greet(t, r.unix(), helloOf(devName(0), 100+i))
		if want := map[bool]crp.Type{true: crp.WELCOME, false: crp.BYE}[i < MaxConnsPerDev]; f.Type != want {
			t.Fatalf("number %d on the socket: %s %v", i, f.Type.Name(), f.Header)
		}
	}
}

// A device revoked while its HELLO was read takes the place of nobody.
func TestNetRevokedBeforeRegistration(t *testing.T) {
	s := testServer(t, nil)
	for _, gone := range []bool{false, true} {
		srv, cl := socketPair(t)
		done := make(chan struct{})
		if gone {
			close(done)
		}
		h := helloOf("d", 1)
		h.Header["att"] = map[bool]int64{false: 1, true: 2}[gone]
		b, _ := crp.Encode(h)
		if _, err := cl.Write(append([]byte(crp.Magic), b...)); err != nil {
			t.Fatal(err)
		}
		o := origin{net: true, dev: "d", done: done, kill: func() { srv.Close() }}
		ended := make(chan struct{})
		go func() { s.converse(srv, bufio.NewReader(srv), nil, o, func() {}); close(ended) }()
		if !gone {
			for end := time.Now().Add(3 * time.Second); s.Conns() != 1 && time.Now().Before(end); {
				time.Sleep(5 * time.Millisecond)
			}
			continue
		}
		<-ended
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.conns) != 1 || s.conns["c-0001"] == nil || s.conns["c-0001"].dead.Load() {
		t.Fatalf("the live connection was replaced: %v", s.conns)
	}
}

// crd.off: the work may take its three seconds to end, and the BYE still comes.
func TestNetByeOfASlowOff(t *testing.T) {
	r := newNetRig(t, 1, &hookRPC{stop: func() { time.Sleep(3 * time.Second) }})
	_, rd := r.open(0, 1, 0)
	start := time.Now()
	r.put("crd.off", "")
	if code, err := lastBye(rd); code != crp.EOff {
		t.Fatalf("%q %v after %v", code, err, time.Since(start))
	}
}

// crd.off: a connection that does not read is cut off a second after its BYE, long before the entry's own limit.
func TestNetOffCutsAConnectionThatHangs(t *testing.T) {
	r := newNetRig(t, 1, &hookRPC{exec: func(c RPCConn, _ crp.Frame) error {
		for range 120 {
			c.Send(bulkFrame())
		}
		return nil
	}})
	c, _ := r.open(0, 1, 4096)
	writeFrame(t, c, rpcFrame(1))
	time.Sleep(300 * time.Millisecond)
	start := time.Now()
	r.put("crd.off", "")
	for handlers("handleNet") > 0 {
		if time.Since(start) > 4*time.Second {
			t.Fatal("its handler still runs")
		}
		time.Sleep(10 * time.Millisecond)
	}
}
