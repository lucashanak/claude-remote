package netin

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"io"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"unicode/utf8"
)

const (
	maxFile    = 64 << 10
	maxDevices = 32
	onPrefix   = "crd-net 1 "
)

// spkiPrefix starts the SubjectPublicKeyInfo of every P-256 key; the uncompressed point (64 bytes) follows.
var spkiPrefix, _ = hex.DecodeString("3059301306072a8648ce3d020106082a8648ce3d03010703420004")

const spkiLen = 91

// PinOf is the pin of a key: SHA-256 of its whole SPKI in DER, in lower-case hex. ok is false for anything but P-256.
func PinOf(spki []byte) (pin string, ok bool) {
	if len(spki) != spkiLen || !bytes.HasPrefix(spki, spkiPrefix) {
		return "", false
	}
	sum := sha256.Sum256(spki)
	return hex.EncodeToString(sum[:]), true
}

// Device is one line of crd/net/devices.
type Device struct {
	Pin   string
	Dev   string
	Added int64
	Name  string
}

var (
	pinRe = regexp.MustCompile(`^[0-9a-f]{64}$`)
	devRe = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)
	numRe = regexp.MustCompile(`^[0-9]+$`)
)

// ParseDevices reads the device list. One bad line makes the whole list invalid: nobody gets in on half a list. An
// empty list is valid.
func ParseDevices(b []byte) ([]Device, bool) {
	if bytes.IndexByte(b, '\r') >= 0 {
		return nil, false
	}
	var out []Device
	pins, devs := map[string]bool{}, map[string]bool{}
	for line := range strings.SplitSeq(string(b), "\n") {
		if line == "" || line[0] == '#' {
			continue
		}
		f := strings.SplitN(line, " ", 4)
		if len(f) != 4 || !pinRe.MatchString(f[0]) || !devRe.MatchString(f[1]) || !numRe.MatchString(f[2]) ||
			f[3] == "" || f[3][0] == ' ' || !printable(f[3]) {
			return nil, false
		}
		added, err := strconv.ParseInt(f[2], 10, 64)
		if err != nil || pins[f[0]] || devs[f[1]] || len(out) == maxDevices {
			return nil, false
		}
		pins[f[0]], devs[f[1]] = true, true
		out = append(out, Device{Pin: f[0], Dev: f[1], Added: added, Name: f[3]})
	}
	return out, true
}

// printable: UTF-8 without control characters (C0, DEL, C1), so that a console may show it.
func printable(s string) bool {
	return utf8.ValidString(s) && !strings.ContainsFunc(s, func(r rune) bool { return r < 0x20 || r >= 0x7f && r <= 0x9f })
}

var allowedNets = []netip.Prefix{
	netip.MustParsePrefix("127.0.0.0/8"), netip.MustParsePrefix("10.0.0.0/8"), netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.168.0.0/16"), netip.MustParsePrefix("100.64.0.0/10"),
}

// ParseOn reads crd-net.on, the single line `crd-net 1 <IPv4>:<port>`, and returns the address to listen on.
func ParseOn(b []byte) (addr string, ok bool) {
	s, ok := strings.CutPrefix(strings.TrimSuffix(string(b), "\n"), onPrefix)
	if !ok {
		return "", false
	}
	ap, err := netip.ParseAddrPort(s)
	// the round trip refuses every second spelling of an address (leading zeros, blanks)
	if err != nil || ap.String() != s || ap.Port() == 0 {
		return "", false
	}
	for _, n := range allowedNets {
		if n.Contains(ap.Addr()) {
			return s, true
		}
	}
	return "", false
}

// ParseKey reads the server key: one PKCS#8 PEM block with a P-256 key and nothing around it.
func ParseKey(b []byte) (*ecdsa.PrivateKey, bool) {
	// pem.Decode skips whatever stands before the first good block
	if b = bytes.TrimSpace(b); !bytes.HasPrefix(b, []byte("-----BEGIN ")) || bytes.Count(b, []byte("-----BEGIN ")) != 1 {
		return nil, false
	}
	blk, rest := pem.Decode(b)
	if blk == nil || blk.Type != "PRIVATE KEY" || len(rest) != 0 {
		return nil, false
	}
	k, err := x509.ParsePKCS8PrivateKey(blk.Bytes)
	if err != nil {
		return nil, false
	}
	ec, ok := k.(*ecdsa.PrivateKey)
	return ec, ok && ec.Curve == elliptic.P256()
}

// ErrDir: crd or crd/net is not to be trusted.
var ErrDir = errors.New("not a private directory of ours")

// CheckDirs looks at crd and crd/net below dir (~/.claude-remote): directories, no links, owned by this user, and nobody
// else may write to them, or he could put his own key and list there. ENOENT when one of them is missing.
func CheckDirs(dir string) error {
	for _, d := range []string{"crd", "crd/net"} {
		st, err := os.Lstat(filepath.Join(dir, d))
		if errors.Is(err, syscall.ENOENT) {
			return err
		}
		if err != nil {
			return ErrDir
		}
		sys, ok := st.Sys().(*syscall.Stat_t)
		if !ok || !st.IsDir() || st.Mode().Perm()&0o022 != 0 || int(sys.Uid) != os.Getuid() {
			return ErrDir
		}
	}
	return nil
}

var errFile = errors.New("not a private regular file")

// ReadPrivate reads a file of ours: regular, no link, owned by this user, closed to group and others, at most maxFile.
// O_NONBLOCK keeps a FIFO in its place from holding up the watcher.
func ReadPrivate(path string) ([]byte, error) {
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, err
	}
	sys, ok := st.Sys().(*syscall.Stat_t)
	if !ok || !st.Mode().IsRegular() || st.Mode().Perm()&0o077 != 0 || int(sys.Uid) != os.Getuid() {
		return nil, errFile
	}
	b, err := io.ReadAll(io.LimitReader(f, maxFile+1))
	if err != nil {
		return nil, err
	}
	if len(b) > maxFile {
		return nil, errFile
	}
	return b, nil
}
