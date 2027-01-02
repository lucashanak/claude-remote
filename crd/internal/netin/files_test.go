package netin

import (
	"encoding/hex"
	"fmt"
	"io/fs"
	"net"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"testing"
	"unicode"
	"unicode/utf8"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

func TestVectorKeys(t *testing.T) {
	v := vectors()
	if v.ALPN != ALPN || len(v.Keys) != 4 {
		t.Fatalf("alpn %q, %d keys", v.ALPN, len(v.Keys))
	}
	for _, k := range v.Keys {
		spki, _ := hex.DecodeString(k.SPKI)
		if pin, ok := PinOf(spki); !ok || pin != k.PinHex {
			t.Errorf("%s: pin %q, want %q", k.Name, pin, k.PinHex)
		}
		pemText, key, _ := vecKey(k.Name)
		got, ok := ParseKey([]byte(pemText))
		if !ok || !got.Equal(key) || pinOfKey(t, got) != k.PinHex {
			t.Errorf("%s: the PEM file does not give the key of the vector", k.Name)
		}
		if _, ok := PinOf(spki[:90]); ok {
			t.Errorf("%s: a short SPKI has a pin", k.Name)
		}
		if _, ok := PinOf(append(slices.Clone(spki), 0)); ok {
			t.Errorf("%s: a long SPKI has a pin", k.Name)
		}
	}
}

func TestVectorDevices(t *testing.T) {
	for _, v := range vectors().Devices {
		got, ok := ParseDevices([]byte(v.Text))
		if ok != v.Valid {
			t.Errorf("%s: valid %v, want %v", v.Name, ok, v.Valid)
		}
		var want []Device
		for _, d := range v.Devices {
			want = append(want, Device{Pin: d.Pin, Dev: d.Dev, Added: d.Added, Name: d.Name})
		}
		if !slices.Equal(got, want) {
			t.Errorf("%s: %#v, want %#v", v.Name, got, want)
		}
	}
}

func TestVectorDevicesHex(t *testing.T) {
	if len(vectors().DevicesHex) == 0 {
		t.Fatal("no vectors")
	}
	for _, v := range vectors().DevicesHex {
		b, err := hex.DecodeString(v.Hex)
		if err != nil {
			t.Fatal(err)
		}
		if _, ok := ParseDevices(b); ok != v.Valid {
			t.Errorf("%s: valid %v, want %v", v.Name, ok, v.Valid)
		}
	}
}

// TestKeyFileHoldsOnlyTheKey: text on either side of the block is refused, blank space is not.
func TestKeyFileHoldsOnlyTheKey(t *testing.T) {
	k, _, _ := vecKey("server-1")
	other, _, _ := vecKey("server-2")
	for text, want := range map[string]bool{
		k: true, "\n" + k + "\n\n": true, strings.TrimSpace(k): true,
		"x\n" + k: false, k + "x\n": false, k + other: false, "# key\n" + k: false,
		"-----BEGIN PRIVATE KEY-----\n?\n" + k: false, "-----BEGIN X-----\n" + k: false,
	} {
		if _, ok := ParseKey([]byte(text)); ok != want {
			t.Errorf("%q: valid %v, want %v", text, ok, want)
		}
	}
}

func TestVectorOn(t *testing.T) {
	for _, v := range vectors().On {
		if got, ok := ParseOn([]byte(v.Text)); ok != v.Valid || got != v.Addr {
			t.Errorf("%q: %q %v, want %q %v", v.Text, got, ok, v.Addr, v.Valid)
		}
	}
}

func FuzzDevices(f *testing.F) {
	for _, v := range vectors().Devices {
		f.Add([]byte(v.Text))
	}
	for _, v := range vectors().DevicesHex {
		b, _ := hex.DecodeString(v.Hex)
		f.Add(b)
	}
	f.Fuzz(func(t *testing.T, b []byte) {
		list, ok := ParseDevices(b)
		if !ok {
			if list != nil {
				t.Fatal("an invalid list gave devices")
			}
			return
		}
		var lines []string
		for _, l := range strings.Split(string(b), "\n") {
			if l != "" && !strings.HasPrefix(l, "#") {
				lines = append(lines, l)
			}
		}
		if len(lines) != len(list) || len(list) > 32 {
			t.Fatalf("%d devices out of %d lines", len(list), len(lines))
		}
		seen := map[string]bool{}
		for i, d := range list {
			rest, found := strings.CutPrefix(lines[i], d.Pin+" "+d.Dev+" ")
			num, name, _ := strings.Cut(rest, " ")
			var n int64
			fmt.Sscanf(num, "%d", &n)
			if !found || name != d.Name || name == "" || n != d.Added || n < 0 || strings.Contains(lines[i], "\r") {
				t.Fatalf("%q read as %+v", lines[i], d)
			}
			if raw, err := hex.DecodeString(d.Pin); err != nil || len(raw) != 32 || strings.ToLower(d.Pin) != d.Pin {
				t.Fatalf("pin %q", d.Pin)
			}
			for _, r := range []rune(name) {
				if unicode.IsControl(r) {
					t.Fatalf("name %q", name)
				}
			}
			if !utf8.ValidString(name) {
				t.Fatalf("name %q", name)
			}
			if d.Dev == "" || len(d.Dev) > 64 || strings.ContainsAny(d.Dev, " /\x00") {
				t.Fatalf("dev %q", d.Dev)
			}
			if seen["p"+d.Pin] || seen["d"+d.Dev] {
				t.Fatal("a duplicate got through")
			}
			seen["p"+d.Pin], seen["d"+d.Dev] = true, true
		}
	})
}

func FuzzOn(f *testing.F) {
	for _, v := range vectors().On {
		f.Add([]byte(v.Text))
	}
	f.Fuzz(func(t *testing.T, b []byte) {
		addr, ok := ParseOn(b)
		if !ok {
			return
		}
		if s := "crd-net 1 " + addr; string(b) != s && string(b) != s+"\n" {
			t.Fatalf("%q gave %q", b, addr)
		}
		a, err := net.ResolveTCPAddr("tcp4", addr)
		if err != nil || a.Port < 1 || a.String() != addr {
			t.Fatalf("%q: %v %v", addr, a, err)
		}
		ip := a.IP.To4()
		if !ip.IsLoopback() && !ip.IsPrivate() && !(ip[0] == 100 && ip[1]&0xc0 == 64) {
			t.Fatalf("%q is not a private address", addr)
		}
	})
}

// TestGateNeedsEveryFile: the entry is open only when every file is there, ours and valid; whatever else is in its
// place closes it, and names the file.
func TestGateNeedsEveryFile(t *testing.T) {
	if g := files(t).s.readGate(); g.why != "" || g.addr != "127.0.0.1:8443" || len(g.devices) != 2 {
		t.Fatalf("a valid directory: %+v", g)
	}
	names := map[string]string{onFile: whyOn, keyFile: whyKey, devicesFile: whyDevices}
	breakIt := map[string]func(f *fix, name string){
		"missing": func(f *fix, name string) { f.del(name) },
		"EACCES": func(f *fix, name string) {
			if os.Getuid() == 0 {
				f.t.Skip("root reads everything")
			}
			os.Chmod(f.path(name), 0)
		},
		"group": func(f *fix, name string) { os.Chmod(f.path(name), 0o640) },
		"world": func(f *fix, name string) { os.Chmod(f.path(name), 0o604) },
		"link": func(f *fix, name string) {
			if err := os.Rename(f.path(name), f.path("real")); err != nil {
				f.t.Fatal(err)
			}
			testenv.SafeSymlink(f.t, f.path("real"), f.path(name))
		},
		"directory": func(f *fix, name string) { f.del(name); os.Mkdir(f.path(name), 0o700) },
		"fifo": func(f *fix, name string) {
			f.del(name)
			if err := syscall.Mkfifo(f.path(name), 0o600); err != nil {
				f.t.Fatal(err)
			}
		},
		"empty":  func(f *fix, name string) { f.put(name, "") },
		"broken": func(f *fix, name string) { f.put(name, "garbage\n") },
		"too big": func(f *fix, name string) {
			b, _ := os.ReadFile(f.path(name))
			f.put(name, string(b)+strings.Repeat("#"+strings.Repeat("x", 62)+"\n", 1024))
		},
	}
	for name, why := range names {
		for how, do := range breakIt {
			t.Run(filepath.Base(name)+" "+how, func(t *testing.T) {
				f := files(t)
				do(f, name)
				want := why
				if name == devicesFile && how == "empty" {
					want = whyNoDevices
				}
				if g := f.s.readGate(); g.why != want {
					t.Errorf("why %q, want %q", g.why, want)
				}
			})
		}
	}
	t.Run("a list of 64 KiB is read", func(t *testing.T) {
		f := files(t)
		s := twoDevices()
		f.put(devicesFile, s+"#"+strings.Repeat("x", 64<<10-len(s)-1))
		if g := f.s.readGate(); g.why != "" {
			t.Error(g.why)
		}
	})
}

// TestGateSwitchOff: a switch-off file closes in any shape, and so does every error but "it is not there".
func TestGateSwitchOff(t *testing.T) {
	for name, why := range map[string]string{"crd-net.off": whyNetOff, "crd.off": whyOff} {
		shapes := map[string]func(*fix){
			"file":          func(f *fix) { f.put(name, "") },
			"directory":     func(f *fix) { os.Mkdir(f.path(name), 0o700) },
			"dangling link": func(f *fix) { testenv.SafeSymlink(f.t, f.path("nowhere"), f.path(name)) },
			"unreadable":    func(f *fix) { f.put(name, ""); os.Chmod(f.path(name), 0) },
		}
		for how, do := range shapes {
			t.Run(name+" "+how, func(t *testing.T) {
				f := files(t)
				do(f)
				if g := f.s.readGate(); g.why != why {
					t.Errorf("why %q, want %q", g.why, why)
				}
			})
		}
		for _, e := range []error{syscall.EACCES, syscall.EIO, syscall.ELOOP, syscall.ENOTDIR, syscall.EMFILE} {
			t.Run(name+" "+e.Error(), func(t *testing.T) {
				f := files(t)
				f.s.lstat = func(p string) (os.FileInfo, error) {
					if filepath.Base(p) == name {
						return nil, &fs.PathError{Op: "lstat", Path: p, Err: e}
					}
					return os.Lstat(p)
				}
				if g := f.s.readGate(); g.why != whySwitch || g.soft() {
					t.Errorf("why %q, want %q", g.why, whySwitch)
				}
			})
		}
	}
	t.Run("crd.off beside a broken list gives no grace", func(t *testing.T) {
		f := files(t)
		f.put("crd.off", "")
		f.put(devicesFile, "garbage\n")
		if g := f.s.readGate(); g.soft() || g.why != whyDevices {
			t.Errorf("why %q", g.why)
		}
	})
	t.Run("directory without access", func(t *testing.T) {
		if os.Getuid() == 0 {
			t.Skip("root reads everything")
		}
		f := files(t)
		os.Chmod(f.dir, 0)
		defer os.Chmod(f.dir, 0o700)
		if g := f.s.readGate(); g.why != whySwitch {
			t.Errorf("why %q", g.why)
		}
	})
}

// TestGateNeedsItsDirectories: whoever can put another key and list in their place could let himself in.
func TestGateNeedsItsDirectories(t *testing.T) {
	for _, d := range []string{"crd", "crd/net"} {
		for how, mode := range map[string]os.FileMode{"group": 0o770, "world": 0o707, "closed": 0o700, "readable": 0o755} {
			t.Run(d+" "+how, func(t *testing.T) {
				f := files(t)
				if err := os.Chmod(f.path(d), mode); err != nil {
					t.Fatal(err)
				}
				want := ""
				if mode&0o022 != 0 {
					want = whyDir
				}
				if g := f.s.readGate(); g.why != want {
					t.Errorf("why %q, want %q", g.why, want)
				}
			})
		}
		t.Run(d+" link", func(t *testing.T) {
			f := files(t)
			if err := os.Rename(f.path(d), f.path("real")); err != nil {
				t.Fatal(err)
			}
			testenv.SafeSymlink(t, f.path("real"), f.path(d))
			if g := f.s.readGate(); g.why != whyDir {
				t.Errorf("why %q", g.why)
			}
		})
		t.Run(d+" file", func(t *testing.T) {
			f := files(t)
			f.del(d)
			f.put(d, "")
			if g := f.s.readGate(); g.why != whyDir {
				t.Errorf("why %q", g.why)
			}
		})
		t.Run(d+" missing", func(t *testing.T) {
			f := files(t)
			f.del(d)
			if g := f.s.readGate(); g.why != whyKey {
				t.Errorf("why %q", g.why)
			}
		})
	}
}
