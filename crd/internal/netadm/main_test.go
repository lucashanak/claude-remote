package netadm

import (
	"bufio"
	"bytes"
	"crypto/ecdsa"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/signal"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/netin"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The child is one real process with one command, to be killed. It stops for ever at its step number NETADM_STOP, or
// may write no file longer than NETADM_FSIZE.
func TestMain(m *testing.M) {
	if dir := os.Getenv("NETADM_CHILD"); dir != "" {
		os.Exit(child(dir))
	}
	testenv.Main(m, testenv.Options{})
}

func child(dir string) int {
	if n, err := strconv.ParseUint(os.Getenv("NETADM_FSIZE"), 10, 64); err == nil {
		signal.Ignore(syscall.SIGXFSZ)
		if err := syscall.Setrlimit(syscall.RLIMIT_FSIZE, &syscall.Rlimit{Cur: n, Max: n}); err != nil {
			return 9
		}
	}
	stop, _ := strconv.Atoi(os.Getenv("NETADM_STOP"))
	a := testAdmin(dir)
	n := 0
	a.step = func(name string) error {
		if n++; n == stop {
			fmt.Println("at " + name)
			select {}
		}
		return nil
	}
	return a.run(strings.Fields(os.Getenv("NETADM_ARGS")), os.Stdin, os.Stdout)
}

type contract struct {
	Now    int64      `json:"now"`
	Hidden [][]string `json:"hidden"`
	Limits struct {
		Input   int `json:"input_bytes"`
		InputS  int `json:"input_wait_s"`
		LockS   int `json:"lock_wait_s"`
		SettleS int `json:"settle_s"`
		Name    int `json:"name_bytes"`
		Devices int `json:"devices"`
	} `json:"limits"`
	Blank    [][]string `json:"blank"`
	Commands map[string]struct {
		Results  []string `json:"results"`
		Refusals []string `json:"refusals"`
		Unknowns []string `json:"unknowns"`
	} `json:"commands"`
	Results   map[string]any `json:"results"`
	Reasons   map[string]any `json:"reasons"`
	PairInput []struct {
		Name    string            `json:"name"`
		Hex     string            `json:"hex"`
		Refused string            `json:"refused"`
		Pair    map[string]string `json:"pair"`
	} `json:"pair_input"`
	Flows []struct {
		Name  string            `json:"name"`
		Files map[string]string `json:"files"`
		Steps []struct {
			Argv   []string          `json:"argv"`
			Stdin  string            `json:"stdin"`
			Stdout string            `json:"stdout"`
			Exit   int               `json:"exit"`
			Files  map[string]string `json:"files"`
		} `json:"steps"`
	} `json:"flows"`
}

type vecKey struct {
	pem []byte
	key *ecdsa.PrivateKey
	pin string
}

func readJSON(name string, v any) {
	b, err := os.ReadFile("../../../protocol/crp/net/" + name)
	if err == nil {
		err = json.Unmarshal(b, v)
	}
	if err != nil {
		panic(err)
	}
}

var vectors = sync.OnceValue(func() (c contract) { readJSON("admin.json", &c); return c })

var keys = sync.OnceValue(func() map[string]vecKey {
	var v struct {
		Keys []struct {
			Name  string `json:"name"`
			PKCS8 string `json:"pkcs8_b64"`
			Pin   string `json:"pin"`
		} `json:"keys"`
	}
	readJSON("vectors.json", &v)
	out := map[string]vecKey{}
	for _, k := range v.Keys {
		der, _ := base64.StdEncoding.DecodeString(k.PKCS8)
		text := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
		key, ok := netin.ParseKey(text)
		if !ok {
			panic(k.Name)
		}
		out[k.Name] = vecKey{text, key, k.Pin}
	}
	return out
})

func pinOfVec(name string) string { return keys()[name].pin }

func testAdmin(dir string) *admin {
	a := newAdmin(dir)
	a.now = func() time.Time { return time.Unix(vectors().Now, 0) }
	a.newKey = func() (*ecdsa.PrivateKey, error) {
		if _, err := os.Lstat(filepath.Join(dir, keyFile)); err == nil {
			return keys()["server-2"].key, nil // there is a key: one more must be seen in the files
		}
		return keys()["server-1"].key, nil
	}
	return a
}

// world makes a ~/.claude-remote with the files; the value @<name> is a key of the vectors.
func world(t testing.TB, files map[string]string) string {
	t.Helper()
	dir := filepath.Join(testenv.NewRoot(t).Dir, "cr")
	if err := os.Mkdir(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	for name, text := range files {
		put(t, dir, name, text)
	}
	return dir
}

func put(t testing.TB, dir, name, text string) {
	t.Helper()
	p := filepath.Join(dir, name)
	if text == "@dir" {
		if err := os.MkdirAll(p, 0o700); err != nil {
			t.Fatal(err)
		}
		return
	}
	if text == "@off" {
		text = offText
	} else if k, ok := strings.CutPrefix(text, "@"); ok {
		text = string(keys()[k].pem)
	}
	if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(text), 0o600); err != nil {
		t.Fatal(err)
	}
}

// look is every file but the lock, in the way of the vectors; the random content of a switch is @off.
func look(t testing.TB, dir string) map[string]string {
	t.Helper()
	out := lookRaw(t, dir)
	if s, ok := strings.CutSuffix(out[offFile], "\n"); ok && isNonce(s) {
		out[offFile] = "@off"
	}
	return out
}

func lookRaw(t testing.TB, dir string) map[string]string {
	t.Helper()
	out := map[string]string{}
	err := filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		name, _ := filepath.Rel(dir, p)
		if d.IsDir() {
			if slices.Contains([]string{onFile, offFile, keyFile, devicesFile}, name) {
				out[name] = "@dir"
			}
			return nil
		}
		if name == lockFile || strings.HasPrefix(name, offFile+".") {
			return nil
		}
		if !d.Type().IsRegular() {
			out[name] = d.Type().String()
			return nil
		}
		b, err := os.ReadFile(p)
		out[name] = string(b)
		for k, v := range keys() {
			if bytes.Equal(b, v.pem) {
				out[name] = "@" + k
			}
		}
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	return out
}

// offText is a switch of an earlier off.
const offText = "00112233445566ff\n"

// confirmed replaces the argument "@" by the switch that lies there now: what a client does that reads the list first.
func confirmed(a *admin, args []string) []string {
	args = slices.Clone(args)
	if i := slices.Index(args, "@"); i >= 0 {
		args[i], _ = a.switchMark()
	}
	return args
}

func command(a *admin, stdin string, args ...string) (string, int) {
	var out bytes.Buffer
	code := a.run(confirmed(a, args), strings.NewReader(stdin), &out)
	return out.String(), code
}

// word is the result of an answer that is whole; it must be one the contract lists.
func word(t testing.TB, out string) string {
	t.Helper()
	rest, begun := strings.CutPrefix(out, begin)
	first, _, _ := strings.Cut(rest, "\n")
	if !begun || !strings.HasPrefix(first, "CRD_NET ") || !strings.HasSuffix(out, "\nCRD_END\n") {
		t.Fatalf("no answer: %q", out)
	}
	return strings.TrimPrefix(first, "CRD_NET ")
}

func want(t testing.TB, dir, answer, stdin string, args ...string) string {
	t.Helper()
	out, _ := command(testAdmin(dir), stdin, args...)
	if got := word(t, out); got != answer {
		t.Fatalf("%v: %q, want %q", args, got, answer)
	}
	return out
}

func input(pin, dev, name, replace string) string {
	s := "crd-pair 1\n" + pin + "\n" + dev + "\n" + name + "\n"
	if replace != "" {
		s += "replace " + replace + "\n"
	}
	return s + "end\n"
}

func devLine(pin, dev, name string) string {
	return fmt.Sprintf("%s %s %d %s\n", pin, dev, vectors().Now, name)
}

const addr = "127.0.0.1:8443"

const onText = "crd-net 1 " + addr + "\n"

func up(devices string) map[string]string {
	return map[string]string{onFile: onText, keyFile: "@server-1", devicesFile: devices}
}

// runChild runs a command in its own process. With stop > 0 it is killed at that step; reached is false when the command
// ended before it.
func runChild(t testing.TB, dir, stdin string, args []string, stop int, env ...string) (out string, reached bool) {
	t.Helper()
	cmd := testenv.Command(t, append(env, "NETADM_CHILD="+dir, "NETADM_ARGS="+strings.Join(confirmed(testAdmin(dir), args), " "),
		"NETADM_STOP="+strconv.Itoa(stop)), os.Args[0])
	cmd.Stdin = strings.NewReader(stdin)
	pipe, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	r := bufio.NewReader(pipe)
	for {
		line, err := r.ReadString('\n')
		if strings.HasPrefix(line, "at ") {
			testenv.Signal(t, cmd.Process.Pid, syscall.SIGKILL)
			_ = cmd.Wait()
			return line, true
		}
		out += line
		if err != nil {
			_ = cmd.Wait()
			return out, false
		}
	}
}

var errInjected = errors.New("injected")

// inContract: the answer of a command is one its entry in the contract lists.
func inContract(t testing.TB, cmd, answer string) {
	t.Helper()
	c, ok := vectors().Commands[cmd]
	kind, reason, more := strings.Cut(answer, " ")
	switch {
	case answer == "refused usage" || answer == "refused no-home":
		return
	case kind == "refused":
		ok = ok && slices.Contains(c.Refusals, reason)
	case kind == "unknown":
		ok = ok && slices.Contains(c.Unknowns, reason)
	default:
		ok = ok && !more && slices.Contains(c.Results, kind) && vectors().Results[kind] != nil
	}
	if !ok {
		t.Errorf("%s answers %q: not in the contract", cmd, answer)
	}
}
