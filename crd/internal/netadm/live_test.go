package netadm

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

func freeAddr(t *testing.T) string {
	t.Helper()
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	return l.Addr().String()
}

// entry runs the real network entry on dir until the test ends.
func entry(t *testing.T, dir string) *netin.Server {
	t.Helper()
	s := netin.New(netin.Config{Dir: dir, Log: func(string, ...any) {}, Handle: func(c *netin.Conn) {
		_, _ = c.Write([]byte("hi"))
		_, _ = c.Read(make([]byte, 1))
	}})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { defer close(done); _ = s.Run(ctx) }()
	t.Cleanup(func() { cancel(); <-done })
	return s
}

func within(t *testing.T, limit time.Duration, what string, ok func() bool) {
	t.Helper()
	for end := time.Now().Add(limit); !ok(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatalf("not within %v: %s", limit, what)
		}
	}
}

// dial connects as a device of the vectors to the server with that pin and waits for the greeting of the handler.
func dial(t *testing.T, at, device, pin string) (*tls.Conn, error) {
	t.Helper()
	k := keys()[device].key
	c := &x509.Certificate{SerialNumber: big.NewInt(1)}
	der, err := x509.CreateCertificate(rand.Reader, c, c, &k.PublicKey, k)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := tls.DialWithDialer(&net.Dialer{Timeout: 5 * time.Second}, "tcp4", at, &tls.Config{MinVersion: tls.VersionTLS13,
		InsecureSkipVerify: true, NextProtos: []string{netin.ALPN}, ServerName: "crd.invalid",
		Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: k}}})
	if err != nil {
		return nil, err
	}
	t.Cleanup(func() { conn.Close() })
	if got, _ := netin.PinOf(conn.ConnectionState().PeerCertificates[0].RawSubjectPublicKeyInfo); got != pin {
		t.Fatalf("the server shows %s, pair said %s", got, pin)
	}
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := conn.Read(make([]byte, 2)); err != nil {
		return nil, err
	}
	return conn, nil
}

func field(out, name string) string {
	_, rest, _ := strings.Cut(out, "\n"+name+" ")
	v, _, _ := strings.Cut(rest, "\n")
	return v
}

// The whole life against the running entry: switch on, pair, connect, revoke, replace, switch off.
func TestAgainstTheRunningEntry(t *testing.T) {
	dir := world(t, nil)
	s := entry(t, dir)
	open := func() bool { return s.Status().Open }
	at := freeAddr(t)
	pin := field(want(t, dir, "on", "", "on", at, "@"), "CRD_NET_PIN")
	d1, d2 := pinOfVec("device-1"), pinOfVec("device-2")
	ended := func(c *tls.Conn, what string) {
		t.Helper()
		from := time.Now()
		_ = c.SetReadDeadline(from.Add(5 * time.Second))
		_, err := c.Read(make([]byte, 1))
		if took := time.Since(from); err == nil || took > time.Second {
			t.Fatalf("%s: %v after %v", what, err, took)
		}
	}
	alive := func(c *tls.Conn) {
		t.Helper()
		_ = c.SetReadDeadline(time.Now().Add(700 * time.Millisecond))
		if _, err := c.Read(make([]byte, 1)); err == nil || !err.(net.Error).Timeout() {
			t.Fatalf("the other device: %v", err)
		}
	}
	must := func(device string) *tls.Conn {
		t.Helper()
		c, err := dial(t, at, device, pin)
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	listed := func(n int) func() bool { return func() bool { return s.Status().Devices == n } }

	time.Sleep(700 * time.Millisecond)
	if open() {
		t.Fatal("open without a device")
	}
	if got := field(want(t, dir, "paired", input(d1, "phone-1", "x", ""), "pair"), "CRD_NET_ADDR"); got != at {
		t.Fatal(got)
	}
	within(t, 3*time.Second, "open", open)
	must("device-1")
	if _, err := dial(t, at, "device-2", pin); err == nil {
		t.Fatal("a device that was not paired got in")
	}
	want(t, dir, "paired", input(d2, "mac.1", "x", ""), "pair")
	within(t, 3*time.Second, "two devices", listed(2))
	mac := must("device-2")

	phone := must("device-1")
	want(t, dir, "revoked", "", "revoke", "phone-1", d1)
	ended(phone, "revoked")
	if _, err := dial(t, at, "device-1", pin); err == nil {
		t.Fatal("the revoked device got in again")
	}
	alive(mac)

	want(t, dir, "replaced", input(d1, "mac.1", "x", d2), "pair")
	_ = mac.SetReadDeadline(time.Time{})
	mac2, err := dial(t, at, "device-2", pin) // may still be let in before the entry read the new list
	if err == nil {
		ended(mac2, "replaced, second connection")
	}
	within(t, 3*time.Second, "the new key", func() bool { _, err := dial(t, at, "device-1", pin); return err == nil })
	mac = must("device-1")
	want(t, dir, "off", "", "off")
	ended(mac, "off")
	within(t, time.Second, "closed", func() bool { return !open() })
	want(t, dir, "paired", input(d2, "phone-1", "x", ""), "pair")
	time.Sleep(700 * time.Millisecond)
	if open() {
		t.Fatal("pair opened what was off")
	}
	want(t, dir, "on", "", "on", at, "@")
	within(t, 3*time.Second, "open again", open)
	want(t, dir, "reset", "", "reset")
	within(t, time.Second, "closed by reset", func() bool { return !open() })
}

// Without a free inode crd-net.on is renamed to crd-net.off: the running entry ends its connections and stays closed.
func TestRenamedAddressClosesTheRunningEntry(t *testing.T) {
	for _, closer := range closers {
		t.Run(closer, func(t *testing.T) {
			at := freeAddr(t)
			files := up(devLine(pinOfVec("device-1"), "phone-1", "x"))
			files[onFile] = "crd-net 1 " + at + "\n"
			dir := world(t, files)
			s := entry(t, dir)
			within(t, 5*time.Second, "open", func() bool { return s.Status().Open })
			c, err := dial(t, at, "device-1", pinOfVec("server-1"))
			if err != nil {
				t.Fatal(err)
			}
			a := testAdmin(dir)
			full(a)
			if out, _ := command(a, "", closer); word(t, out) != closer {
				t.Fatal(out)
			}
			if got := look(t, dir); got[offFile] != files[onFile] || got[onFile] != "" {
				t.Fatalf("not renamed: %v", got)
			}
			from := time.Now()
			_ = c.SetReadDeadline(from.Add(5 * time.Second))
			_, err = c.Read(make([]byte, 1))
			if took := time.Since(from); err == nil || took > time.Second {
				t.Fatalf("the connection: %v after %v", err, took)
			}
			time.Sleep(700 * time.Millisecond)
			if st := s.Status(); st.Open || st.Why != offFile {
				t.Fatalf("%+v", st)
			}
			if _, err := dial(t, at, "device-1", pinOfVec("server-1")); err == nil {
				t.Fatal("got in again")
			}
		})
	}
}

// list must say of the files exactly what the entry itself makes of them.
func TestListSaysWhatNetinSees(t *testing.T) {
	d1 := pinOfVec("device-1")
	line := devLine(d1, "phone-1", "x")
	type change map[string]string // "-" = the file is not there
	cases := map[string]change{
		"ready": {}, "off": {offFile: ""}, "crd.off": {"crd.off": ""}, "no on": {onFile: "-"}, "bad on": {onFile: "crd-net 1 8.8.8.8:1\n"},
		"no key": {keyFile: "-"}, "bad key": {keyFile: "x"}, "text before the key": {keyFile: "x\n" + string(keys()["server-1"].pem)},
		"key twice":   {keyFile: strings.Repeat(string(keys()["server-1"].pem), 2)},
		"another PEM": {keyFile: strings.ReplaceAll(string(keys()["server-1"].pem), "PRIVATE KEY", "EC PRIVATE KEY")},
		"no list":     {devicesFile: "-"}, "bad list": {devicesFile: line + "x\n"}, "empty list": {devicesFile: "# none\n"},
		"crd.off and off": {"crd.off": "", offFile: ""}, "crd.off and no list": {"crd.off": "", devicesFile: "-"},
		"no key and no on": {keyFile: "-", onFile: "-"}, "switch of an off": {offFile: "@off"}, "bad key and bad list": {keyFile: "x", devicesFile: "x"},
	}
	check := func(t *testing.T, dir string) {
		t.Helper()
		s := entry(t, dir)
		within(t, 5*time.Second, "a turn", func() bool { return !s.Heartbeat().Before(time.Unix(1, 0)) })
		st, says := s.Status(), field(want(t, dir, "listed", "", "list"), "CRD_NET_ENTRY")
		if st.Open != (says == "ready") || !st.Open && says != "closed "+st.Why {
			t.Errorf("list says %q, the entry %+v", says, st)
		}
	}
	base := func(t *testing.T) string {
		files := up(line)
		files[onFile] = "crd-net 1 " + freeAddr(t) + "\n"
		return world(t, files)
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			dir := base(t)
			for f, text := range c {
				if text == "-" {
					if err := unlink(filepath.Join(dir, f)); err != nil {
						t.Fatal(err)
					}
				} else {
					put(t, dir, f, text)
				}
			}
			check(t, dir)
		})
	}
	for how, f := range spoil {
		for _, name := range []string{onFile, keyFile, devicesFile} {
			t.Run(filepath.Base(name)+" "+how, func(t *testing.T) {
				dir := base(t)
				f(t, filepath.Join(dir, name))
				check(t, dir)
			})
		}
	}
	for _, d := range []string{"crd", netDir} {
		t.Run(d+" writable by the group", func(t *testing.T) {
			dir := base(t)
			chmod(t, filepath.Join(dir, d), 0o770)
			check(t, dir)
		})
		t.Run(d+" writable by the group and no on", func(t *testing.T) {
			dir := base(t)
			chmod(t, filepath.Join(dir, d), 0o770)
			if err := unlink(filepath.Join(dir, onFile)); err != nil {
				t.Fatal(err)
			}
			check(t, dir)
		})
		t.Run(d+" is a link", func(t *testing.T) {
			dir := base(t)
			p := filepath.Join(dir, d)
			if err := os.Rename(p, p+"2"); err != nil {
				t.Fatal(err)
			}
			testenv.SafeSymlink(t, p+"2", p)
			check(t, dir)
		})
		t.Run(d+" is missing", func(t *testing.T) {
			dir := base(t)
			if err := os.Rename(filepath.Join(dir, d), filepath.Join(dir, "away")); err != nil {
				t.Fatal(err)
			}
			check(t, dir)
		})
	}
	t.Run("the switches cannot be looked at", func(t *testing.T) {
		dir := base(t)
		chmod(t, dir, 0)
		defer chmod(t, dir, 0o755)
		check(t, dir)
	})
	if os.Getuid() == 0 {
		t.Log("root reads everything: the cases about rights say little")
	}
}
