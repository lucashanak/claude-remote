package itest

import (
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// rpcCall sends RPC id and returns its RPCRES and the stdout of its pieces; other frames are skipped (and returned).
func rpcCall(t *testing.T, c *tconn, id int64, tag, cmd string, ms int64) (crp.Obj, []byte, []crp.Frame) {
	t.Helper()
	c.send(crp.RPC, crp.Obj{"id": id, "m": "exec", "tag": tag, "cmd": cmd, "ms": ms, "kind": "short"}, nil)
	var out []byte
	var other []crp.Frame
	deadline := time.Now().Add(time.Duration(ms)*time.Millisecond + 5*time.Second)
	for {
		f, err := c.next(time.Until(deadline))
		if err != nil {
			t.Fatalf("rpc %d: %v", id, err)
		}
		switch f.Type {
		case crp.RPCPART:
			out = append(out, f.Blob...)
		case crp.RPCRES:
			if fid, _ := crp.Int(f.Header, "id"); fid != id {
				t.Fatalf("RPCRES of %d while waiting for %d", fid, id)
			}
			return f.Header, append(out, f.Blob...), other
		default:
			other = append(other, f)
		}
	}
}

// rpc exec over the socket: WELCOME offers rpc.exec, an allowed call runs in the login shell with the prelude's
// environment, a refused one is E_DENIED; the log has one line per rpc and the stats line the rpc fields.
func TestRPCOverTheSocket(t *testing.T) {
	r := testenv.NewRoot(t)
	d := startDaemon(t, r, "CRD_TEST_STATS_MS=300")
	c := dial(t, r, hello("android-rpc", link1, 1, nil))
	res, out, _ := rpcCall(t, c, 1, "health", `echo "pong $CRD_RPC_TAG"; echo noise >&2`, 5000)
	if res["ok"] != true || string(out) != "pong health\n" {
		t.Fatalf("%v %q", res, out)
	}
	res, _, _ = rpcCall(t, c, 2, "redraw", "tmux kill-server", 5000)
	if res["code"] != crp.EDenied || res["rule"] != "text:kill-server" {
		t.Fatalf("%v", res)
	}
	waitFor(t, 3*time.Second, "stats with rpc fields", func() bool {
		return strings.Contains(d.log(), " rpc=2 ") && strings.Contains(d.log(), " denied=1 ")
	})
	if lg := d.log(); strings.Contains(lg, "pong") || strings.Contains(lg, "noise") || strings.Count(lg, "ev=rpc ") != 2 {
		t.Fatalf("log:\n%s", lg)
	}
}

// §8.4.1 in the scope of B1b: 1000 random SUB/UNSUB/ACK/PING/RPC operations (allowed and refused rpc) leave the private
// tmux server alone: same pid, same sessions. A refused rpc never runs: each carries a command that would leave a
// file behind (counted on the disk, not by time).
func TestRandomOpsWithRPCLeaveTmuxAlone(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "claude-server-a", "claude-server-b")
	pid0 := testenv.TmuxPid(t, sock)
	list := func() string {
		out, err := testenv.Tmux(t, sock, "list-sessions", "-F", "#{session_name} #{session_created}")
		if err != nil {
			t.Fatal(err, out)
		}
		return out
	}
	before := list()
	d := startDaemon(t, r)
	t.Cleanup(func() {
		if t.Failed() {
			t.Logf("crd log:\n%s", d.log())
		}
	})
	c := dial(t, r, hello("android-ops", link1, 1, nil))
	_ = c.nc.SetWriteDeadline(time.Now().Add(2 * time.Minute)) // dial's 5 s deadline is shorter than the run
	seed := time.Now().UnixNano()
	t.Logf("seed %d", seed)
	rnd := rand.New(rand.NewSource(seed))
	refused := []string{"tmux kill-server; touch \"$HOME/ran-%d\"", "tmux new -d -s x; touch \"$HOME/ran-%d\"",
		"eval touch \"$HOME/ran-%d\"", "tmux -L x ls; touch \"$HOME/ran-%d\"", "touch \"$HOME/ran-%d\" | tmux set -g x 1"}
	var ep string
	var seq int64
	id, rpcs, denied := int64(0), 0, 0
	for i := 0; i < 1000; i++ {
		switch k := rnd.Intn(10); {
		case k < 2:
			c.send(crp.PING, crp.Obj{"t": int64(i)}, nil)
		case k < 4:
			c.send(crp.SUB, crp.Obj{"st": "ev"}, nil)
		case k < 5:
			c.send(crp.UNSUB, crp.Obj{"st": "ev"}, nil)
		case k < 6:
			if ep != "" {
				c.send(crp.ACK, crp.Obj{"acks": crp.Obj{"ev": crp.Obj{"ep": ep, "seq": seq}}}, nil)
			}
		default:
			id++
			rpcs++
			if rnd.Intn(2) == 0 {
				res, _, other := rpcCall(t, c, id, "probe.has-session", "tmux has-session -t '=claude-server-a' 2>/dev/null && echo YES", 5000)
				if res["ok"] != true {
					t.Fatalf("allowed rpc: %v", res)
				}
				for _, f := range other {
					if f.Type == crp.EV || f.Type == crp.SNAP {
						ep, _ = crp.Str(f.Header, "ep")
						seq, _ = crp.Int(f.Header, "seq")
					}
				}
			} else {
				denied++
				res, _, _ := rpcCall(t, c, id, "redraw", fmt.Sprintf(refused[rnd.Intn(len(refused))], id), 5000)
				if res["code"] != crp.EDenied {
					t.Fatalf("refused rpc answered %v", res)
				}
			}
		}
	}
	res, out, _ := rpcCall(t, c, id+1, "health", "echo done", 5000)
	if res["ok"] != true || string(out) != "done\n" {
		t.Fatalf("connection after the ops: %v", res)
	}
	// control: the same marker command, allowed, does leave its file (the check below can see a run)
	if res, _, _ := rpcCall(t, c, id+2, "health", `touch "$HOME/control"`, 5000); res["ok"] != true {
		t.Fatalf("control rpc: %v", res)
	}
	if _, err := os.Stat(filepath.Join(r.Home, "control")); err != nil {
		t.Fatalf("control marker: %v", err)
	}
	ran, _ := filepath.Glob(filepath.Join(r.Home, "ran-*"))
	if len(ran) != 0 {
		t.Fatalf("refused rpcs ran: %v", ran)
	}
	if pid := testenv.TmuxPid(t, sock); pid != pid0 || list() != before {
		t.Fatalf("tmux changed: pid %d -> %d, sessions %q -> %q", pid0, pid, before, list())
	}
	t.Logf("%d rpc (%d refused)", rpcs, denied)
}

// procStart is field 22 of /proc/<pid>/stat.
func procStart(t *testing.T, pid int) string {
	t.Helper()
	b, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
	if err != nil {
		t.Fatal(err)
	}
	s := string(b)
	return strings.Fields(s[strings.LastIndexByte(s, ')')+2:])[19]
}

func bootID(t *testing.T) string {
	b, err := os.ReadFile("/proc/sys/kernel/random/boot_id")
	if err != nil {
		t.Fatal(err)
	}
	return strings.TrimSpace(string(b))
}

// §8.4.3: a children record that points at the private tmux server (pid + start time match) is never signalled at
// the start-up reap; the log says CRITICAL.
func TestReapNeverSignalsTheTmuxServer(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "claude-server-a")
	tp := testenv.TmuxPid(t, sock)
	state := filepath.Join(r.Home, ".claude-remote", "crd", "state")
	must(t, os.MkdirAll(state, 0o700))
	rec := fmt.Sprintf("crd-children 1\nboot %s\n%d %d %s 0123456789abcdef\n", bootID(t), tp, tp, procStart(t, tp))
	must(t, os.WriteFile(filepath.Join(state, "children"), []byte(rec), 0o600))
	d := startDaemon(t, r)
	waitFor(t, 5*time.Second, "the reap's refusal", func() bool { return strings.Contains(d.log(), "ev=CRITICAL") })
	if !strings.Contains(d.log(), "signal-refused=tmux-server pid="+strconv.Itoa(tp)) {
		t.Fatalf("log:\n%s", d.log())
	}
	if testenv.TmuxPid(t, sock) != tp {
		t.Fatal("tmux server replaced")
	}
}

// §8.4.4: SIGKILL of the daemon in the middle of an rpc leaves the child behind; the next daemon's reap ends it
// (start time matches), and the tmux server and its panes stay.
func TestReapAfterSigkillMidRPC(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "claude-server-a")
	tp := testenv.TmuxPid(t, sock)
	panes := func() string {
		out, err := testenv.Tmux(t, sock, "list-panes", "-a", "-F", "#{pane_pid}")
		if err != nil {
			t.Fatal(err, out)
		}
		return out
	}
	panes0 := panes()
	d := startDaemon(t, r)
	c := dial(t, r, hello("android-kill", link1, 1, nil))
	c.send(crp.RPC, crp.Obj{"id": int64(1), "m": "exec", "tag": "health", "cmd": "sleep 30; echo late", "ms": int64(60000),
		"kind": "short"}, nil)
	children := filepath.Join(r.Home, ".claude-remote", "crd", "state", "children")
	child := 0
	waitFor(t, 5*time.Second, "the child's record", func() bool {
		b, _ := os.ReadFile(children)
		l := strings.Split(strings.TrimSpace(string(b)), "\n")
		if len(l) < 3 {
			return false
		}
		child, _ = strconv.Atoi(strings.Fields(l[2])[0])
		return child > 1
	})
	d.signal(syscall.SIGKILL)
	d.wait(5 * time.Second)
	if _, err := os.Stat(fmt.Sprintf("/proc/%d", child)); err != nil {
		t.Fatal("the child died with the daemon (no orphan to reap)")
	}
	d2 := startDaemon(t, r)
	waitFor(t, 5*time.Second, "the orphan ended by the reap", func() bool {
		b, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", child))
		return err != nil || strings.Contains(string(b), ") Z ")
	})
	if !strings.Contains(d2.log(), "ev=reap records=1") {
		t.Fatalf("log:\n%s", d2.log())
	}
	if testenv.TmuxPid(t, sock) != tp || panes() != panes0 {
		t.Fatal("tmux server or panes changed")
	}
}

// zadání bod 6: `crd probe -rpc-every` sends its mix through the shim every interval and prints one line per rpc;
// on the host only synthetic allowed commands and one refused (dodatek 1 bod 16), never the soak's default mix.
func TestProbeRPCMix(t *testing.T) {
	r := testenv.NewRoot(t)
	startDaemon(t, r)
	cmd := crdCmd(t, r, nil, "probe", "-sub", "", "-for", "1500ms", "-rpc-every", "400ms",
		"-rpc", "health=echo pong", "-rpc", "git.status=head -c 70000 /dev/zero", "-rpc", "redraw=tmux kill-server")
	out, err := cmd.Output()
	if err != nil {
		t.Fatalf("probe: %v %s", err, out)
	}
	lines := strings.Split(strings.TrimSpace(string(out)), "\n")
	n := map[string]int{}
	for _, l := range lines[1:] {
		f := strings.Fields(l)
		switch {
		case len(f) == 5 && f[0] == "rpc" && f[1] == "health" && f[2] == "rc=0" && f[4] == "parts=1":
			n["health"]++
		case len(f) == 5 && f[0] == "rpc" && f[1] == "git.status" && f[2] == "rc=0" && f[4] == "parts=2": // 70000 B = 2 pieces
			n["big"]++
		case l == "rpcerr redraw E_DENIED text:kill-server":
			n["denied"]++
		default:
			t.Fatalf("probe line %q", l)
		}
		if f[0] == "rpc" && !strings.HasPrefix(f[3], "ms=") {
			t.Fatalf("probe line %q", l)
		}
	}
	if n["health"] < 2 || n["big"] < 2 || n["denied"] < 2 {
		t.Fatalf("rounds %v in %q", n, out)
	}
}
