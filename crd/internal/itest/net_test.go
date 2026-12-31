package itest

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/client"
	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/netin"
)

func init() { needTmuxLock = true }

// netDial opens the network entry for one device, whose name is the dev of the HELLO, and connects as that device.
func (g *tmuxRig) netDial(t *testing.T, dev string, h crp.Obj) *tconn {
	t.Helper()
	key := func() *ecdsa.PrivateKey {
		k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		must(t, err)
		return k
	}
	cr := filepath.Join(g.r.Home, ".claude-remote")
	put := func(name, text string) { must(t, os.WriteFile(filepath.Join(cr, name), []byte(text), 0o600)) }
	must(t, os.MkdirAll(filepath.Join(cr, "crd", "net"), 0o700))
	server, device := key(), key()
	der, err := x509.MarshalPKCS8PrivateKey(server)
	must(t, err)
	put("crd/net/server.key", string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})))
	spki, err := x509.MarshalPKIXPublicKey(&device.PublicKey)
	must(t, err)
	pin, _ := netin.PinOf(spki)
	put("crd/net/devices", pin+" "+dev+" 1 n\n")
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	must(t, err)
	addr := ln.Addr().String()
	ln.Close()
	put("crd-net.on", "crd-net 1 "+addr+"\n")
	waitFor(t, 5*time.Second, "the network entry", func() bool { return strings.Contains(g.d.log(), "ev=net-open") })
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1)}
	cert, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &device.PublicKey, device)
	must(t, err)
	nc, err := tls.Dial("tcp4", addr, &tls.Config{MinVersion: tls.VersionTLS13, InsecureSkipVerify: true, NextProtos: []string{netin.ALPN},
		Certificates: []tls.Certificate{{Certificate: [][]byte{cert}, PrivateKey: device}}})
	must(t, err)
	t.Cleanup(func() { nc.Close() })
	c, err := client.Handshake(nc, h)
	must(t, err)
	return &tconn{t: t, nc: nc, c: c}
}

// A message from the network waits for its turn while somebody presses Escape at a terminal; the entry is closed
// meanwhile. When the turn comes, nothing of the message reaches the pane.
func TestNetInputOfARevokedDeviceIsNotTyped(t *testing.T) {
	g := newTermRig(t)
	const sid = "claude-server-a"
	dir := g.claude(t, sid, "exec %s")
	gen := g.dial("local", link2).open(sid, 120, 40)
	c := g.netDial(t, "phone", inputHello("phone", link1))
	// a key right behind an Escape would be read as Alt, so each one holds the session's turn for 300 ms
	escapes := func(d time.Duration, done func() bool) {
		for end := time.Now().Add(d); time.Now().Before(end) && !done(); time.Sleep(100 * time.Millisecond) {
			gen.keys("\x1b")
		}
	}
	never := func() bool { return false }
	gone := func() bool { return strings.Contains(g.d.log(), "cause=net-gone via=net") }
	escapes(500*time.Millisecond, never)
	c.in(sid, 1, "REVOKED\r")
	escapes(500*time.Millisecond, never)
	must(t, os.WriteFile(filepath.Join(g.r.Home, ".claude-remote", "crd-net.off"), nil, 0o600))
	escapes(5*time.Second, gone)
	if !gone() || strings.Contains(g.d.log(), "ev=in ") {
		t.Fatalf("the input did not wait until the end of its connection:\n%s", g.d.log())
	}
	waitFor(t, 10*time.Second, "the end of the input", func() bool { return strings.Contains(g.d.log(), "ev=in ") })
	time.Sleep(500 * time.Millisecond)
	if strings.Contains(fileText(dir, "raw"), "REVOKED") || !strings.Contains(g.d.log(), "st=refused code="+crp.EInExpired) {
		t.Fatalf("typed after the end; sent %q, log\n%s", fileText(dir, "sent"), g.d.log())
	}
}

// Names with diacritics are the same over the network and over the socket, whatever the locale of the unit.
func TestNetSessionNamesKeepTheirLetters(t *testing.T) {
	const name = "žluťoučký"
	g := newTmuxRig(t, []string{name}, "LANG=C", "LC_ALL=", "LC_CTYPE=")
	c := g.netDial(t, "phone", hello("phone", link1, 1, nil))
	if _, out, _ := rpcCall(t, c, 1, "health", `tmux list-sessions -F '#{session_name}'`, 10000); string(out) != name+"\n" {
		t.Fatalf("over the network: %q", out)
	}
}
