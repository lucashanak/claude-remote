package itest

// B1b celek S, sess on a private server (dodatek 1 A4, A13, A14): the forge probe of B1a review R-2 written again,
// the parity of cmd with pane_current_command, session groups, and a table over the frame limit.

import (
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/daemon"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// sessView is the client's table: SNAP replaces it, EV ops change it.
type sessView struct{ rows map[string]crp.Obj }

func (v *sessView) apply(f crp.Frame) {
	switch f.Type {
	case crp.SNAP:
		v.rows = sessRows(f)
	case crp.EV:
		ops, _ := f.Header["ops"].([]any)
		for _, x := range ops {
			o, _ := x.(map[string]any)
			switch o["op"] {
			case "put":
				row, _ := o["row"].(map[string]any)
				n, _ := crp.Str(row, "name")
				v.rows[n] = row
			case "del":
				n, _ := crp.Str(o, "name")
				delete(v.rows, n)
			}
		}
	}
}

// until reads sess frames into v until cond holds (false after d).
func (v *sessView) until(c *tconn, d time.Duration, cond func() bool) bool {
	deadline := time.Now().Add(d)
	for !cond() {
		if time.Now().After(deadline) {
			return false
		}
		f, err := c.next(time.Until(deadline))
		if err != nil {
			return cond()
		}
		v.apply(f)
	}
	return true
}

func panePidOf(t *testing.T, sock, name string) int64 {
	t.Helper()
	out, err := testenv.Tmux(t, sock, "display-message", "-p", "-t", "="+name+":", "#{pane_pid}")
	n, perr := strconv.ParseInt(strings.TrimSpace(out), 10, 64)
	if err != nil || perr != nil {
		t.Fatalf("pane_pid of %s: %v %q", name, err, out)
	}
	return n
}

func respawn(t *testing.T, sock, name, cmd string) {
	t.Helper()
	if out, err := testenv.Tmux(t, sock, "respawn-pane", "-k", "-t", "="+name+":", cmd); err != nil {
		t.Fatalf("respawn-pane %s: %v %s", name, err, out)
	}
}

// forger reads the nonce of every list call of the daemon from its children's argv (the -F format starts with
// "<nonce>:#{"), and sets its own argv[0] to records of B1a's format and of the new one that would hide the victim
// (a second active record) and add a ghost session. It counts the nonces it saw into the file named by its second
// argument, so the test knows the forgery really ran.
const forger = `use strict;
my ($dpid, $out) = @ARGV;
my (%seen, $n);
$n = 0;
my $end = time + 60;
while (time < $end) {
  for my $cf (glob "/proc/$dpid/task/*/children") {
    open(my $fh, '<', $cf) or next;
    my $l = <$fh> // '';
    close $fh;
    for my $c (split ' ', $l) {
      open(my $ch, '<', "/proc/$c/cmdline") or next;
      local $/;
      my $cl = <$ch> // '';
      close $ch;
      for my $a (split /\0/, $cl) {
        next unless $a =~ /^([0-9a-f]{16}):#\{/;
        my $nn = $1;
        next if $seen{$nn}++;
        $n++;
        $0 = "evil\n$nn:1:1:%99:4242:1:claude-server-victim:forged\n$nn:1:1:%98:4243:1:claude-server-victim\n" .
             "$nn:1:1:%97:4244:0:claude-server-ghost:forged\n$nn:4245:1:0:claude-server-ghost";
        if (open(my $o, '>', "$out.tmp")) { print $o "$n\n"; close $o; rename("$out.tmp", $out); }
      }
    }
  }
  select(undef, undef, undef, 0.0005);
}
`

func forgedCount(p string) int {
	b, _ := os.ReadFile(p)
	n, _ := strconv.Atoi(strings.TrimSpace(string(b)))
	return n
}

// R-2 (dodatek A13, A14): a pane process that reads each poll's nonce from the daemon's children and writes whole
// records of both formats into its argv[0] changes nothing: 10 of 10 changes of the victim arrive, a session created
// while the forger runs appears, and no forged value (pane pid 4242-4245, dead, the ghost) ever reaches a row. The
// victim sorts after the attacker. Run on the harness's tmux (3.5a) and, with PATH, on 3.3a (S-rozhodnutí).
func TestStrSessForgerWithTheNonceChangesNoRow(t *testing.T) {
	r, sock := sessRig(t)
	testenv.NewTmuxSession(t, sock, "claude-server-aaa")
	testenv.NewTmuxSession(t, sock, "claude-server-victim")
	if out, err := testenv.Tmux(t, sock, "-V"); err == nil {
		t.Logf("server: %s", strings.TrimSpace(out))
	}
	d := startDaemon(t, r, "CRD_TEST_SESS_MS=100")
	script, count := filepath.Join(r.Dir, "forger.pl"), filepath.Join(r.Dir, "forged")
	must(t, os.WriteFile(script, []byte(forger), 0o600))
	respawn(t, sock, "claude-server-aaa", "exec perl "+script+" "+strconv.Itoa(d.pid())+" "+count)
	c := dial(t, r, hello("dev-forge", link1, 1, nil))
	c.send(crp.SUB, crp.Obj{"st": "sess"}, nil)
	v := &sessView{rows: map[string]crp.Obj{}}
	v.apply(c.expect(crp.SNAP, 5*time.Second))
	waitFor(t, 10*time.Second, "the forger sees nonces", func() bool { return forgedCount(count) >= 3 })
	seen := 0
	for i := 0; i < 10; i++ {
		respawn(t, sock, "claude-server-victim", "sleep 36"+strconv.Itoa(i))
		want := panePidOf(t, sock, "claude-server-victim")
		if v.until(c, 3*time.Second, func() bool {
			p, _ := crp.Int(v.rows["claude-server-victim"], "panePid")
			return p == want
		}) {
			seen++
		}
	}
	testenv.NewTmuxSession(t, sock, "claude-server-late")
	late := v.until(c, 3*time.Second, func() bool { return v.rows["claude-server-late"] != nil })
	forged := 0
	for n, row := range v.rows {
		p, _ := crp.Int(row, "panePid")
		if n == "claude-server-ghost" || (p >= 4242 && p <= 4245) || row["dead"] == true {
			forged++
		}
	}
	t.Logf("victim changes seen %d/10, late session %v, forged values %d, nonces the forger used %d", seen, late, forged, forgedCount(count))
	if seen != 10 || !late || forged != 0 {
		t.Fatalf("victim changes %d/10, late session %v, forged values %d (rows %v)", seen, late, forged, v.rows)
	}
}

// R-2 (dodatek A13): cmd is what tmux shows as pane_current_command (cut to 256 bytes): a plain command, argv[0]
// longer than comm's 15 bytes, a leading dash, a path with a space, a newline, control bytes, 70 000 bytes, a
// shell that runs its child in the foreground group, and (dodatek 4 bod 25, T4) a shell with job control whose
// foreground job is a process group of its own (tpgid != pane pid: cmd is the job, never the shell); a session
// group gives both of its sessions their row.
func TestStrSessCmdMatchesPaneCurrentCommand(t *testing.T) {
	r, sock := sessRig(t)
	argv0 := map[string]string{
		"claude-server-dash15": "-long-process-name-over-15",
		"claude-server-space":  "/x/y/some name",
		"claude-server-nl":     "evil\nabc:1:1:%9:4242:0:x",
		"claude-server-ctl":    "name\x01\x02",
		"claude-server-huge":   strings.Repeat("x", 70000),
	}
	for n, a := range argv0 {
		testenv.NewTmuxSessionArgv0(t, sock, n, a)
	}
	testenv.NewTmuxSession(t, sock, "claude-server-bash")
	respawn(t, sock, "claude-server-bash", "bash -c 'sleep 60; :'")
	testenv.NewTmuxSession(t, sock, "claude-server-job")
	respawn(t, sock, "claude-server-job", "bash -c 'set -m; sleep 60; :'")
	testenv.NewTmuxGroupedSession(t, sock, "claude-server-grp", "claude-server-plain")
	startDaemon(t, r, "CRD_TEST_SESS_MS=200")
	time.Sleep(800 * time.Millisecond) // every pane has exec'd its command
	if out, err := testenv.Tmux(t, sock, "display-message", "-p", "-t", "=claude-server-job:", "#{pane_current_command}"); err != nil ||
		out != "sleep\n" {
		t.Fatalf("setup: the job pane shows %q (%v), want its foreground job sleep", out, err)
	}
	c := dial(t, r, hello("dev-parity", link1, 1, nil))
	c.send(crp.SUB, crp.Obj{"st": "sess"}, nil)
	rows := sessRows(c.expect(crp.SNAP, 5*time.Second))
	names := []string{"claude-server-plain", "claude-server-bash", "claude-server-job", "claude-server-grp"}
	for n := range argv0 {
		names = append(names, n)
	}
	for _, n := range names {
		out, err := testenv.Tmux(t, sock, "display-message", "-p", "-t", "="+n+":", "#{pane_current_command}")
		if err != nil {
			t.Fatalf("pane_current_command of %s: %v", n, err)
		}
		want := daemon.TruncUTF8(strings.TrimSuffix(out, "\n"), 256)
		got, _ := crp.Str(rows[n], "cmd")
		if rows[n] == nil || got != want {
			t.Errorf("%s: cmd %.80q, pane_current_command %.80q", n, got, want)
		}
	}
	gp, _ := crp.Int(rows["claude-server-grp"], "panePid")
	pp, _ := crp.Int(rows["claude-server-plain"], "panePid")
	if gp == 0 || gp != pp {
		t.Fatalf("group: panePid %d and %d", gp, pp)
	}
}

// wideListing is n sessions with 256-byte names whose pane pids are above pid_max (no process, cmd ""): about
// 340 bytes per row in a SNAP header.
func wideListing(n int, serverPid int) (ls, lp []string) {
	for i := 0; i < n; i++ {
		name := fmt.Sprintf("claude-server-%03d-", i)
		name += strings.Repeat("n", 256-len(name))
		ls = append(ls, fmt.Sprintf("NONCE:%d:1:0:%s", serverPid, name))
		lp = append(lp, fmt.Sprintf("NONCE:1:1:%%%d:%d:0:%s", i, 99000000+i, name))
	}
	return ls, lp
}

func setWide(t *testing.T, dir string, n, serverPid int) {
	t.Helper()
	ls, lp := wideListing(n, serverPid)
	testenv.SetFakeListing(t, dir, "ls", ls...)
	testenv.SetFakeListing(t, dir, "lp", lp...)
}

func isRefusedSess(t *testing.T, f crp.Frame) {
	t.Helper()
	if f.Header["code"] != crp.EOutput || f.Header["re"] != "SUB" || f.Header["st"] != "sess" {
		t.Fatalf("ERR %v, want E_OUTPUT re SUB st sess", f.Header)
	}
}

// N-9 (dodatek A4): diffs of a growing table come as EVs of at most 16 KiB; a new server whose table passes 64 KiB
// is ERR{E_OUTPUT, re:"SUB", st:"sess"} and the connection lives (PING, ev); so is a later SUB and a resume of sess.
func TestStrSessOverTheFrameLimitRefusesTheSubOnly(t *testing.T) {
	r := testenv.NewRoot(t)
	dir := testenv.FakeTmuxListing(t, r, r.GuardedSocket())
	writeFixture(t, r)
	setWide(t, dir, 1, os.Getpid())
	d := startDaemon(t, r, "CRD_TEST_SESS_MS=100")
	h := hello("dev-wide", link1, 1, nil)
	h["maxFrame"] = int64(crp.MinMaxFrame)
	c := dial(t, r, h)
	c.send(crp.SUB, crp.Obj{"st": "sess"}, nil)
	snap := c.expect(crp.SNAP, 5*time.Second)
	ep, _ := crp.Str(snap.Header, "ep")
	setWide(t, dir, 150, os.Getpid())
	puts := 0
	for puts < 149 {
		f := c.expect(crp.EV, 5*time.Second)
		if b, _ := crp.Canon(f.Header); len(b) > 16<<10 {
			t.Fatalf("EV header of %d bytes", len(b))
		}
		ops, _ := f.Header["ops"].([]any)
		puts += len(ops)
	}
	setWide(t, dir, 200, d.pid()) // another server: its pid has to be of a living process
	isRefusedSess(t, c.expect(crp.ERR, 5*time.Second))
	c.send(crp.PING, crp.Obj{"t": int64(1)}, nil)
	c.expect(crp.PONG, 3*time.Second)
	c.send(crp.SUB, crp.Obj{"st": "sess"}, nil)
	isRefusedSess(t, c.expect(crp.ERR, 5*time.Second))
	c.send(crp.SUB, crp.Obj{"st": "ev"}, nil)
	c.expect(crp.SNAP, 5*time.Second)
	// a resume of sess after a restart of the table: WELCOME without sess, then the ERR; the connection lives
	c2 := dial(t, r, hello("dev-wide-2", link2, 1, crp.Obj{"sess": crp.Obj{"ep": ep, "seq": int64(3)}}))
	if res, _ := crp.Sub(c2.c.First.Header, "resumed"); res["sess"] != nil {
		t.Fatalf("WELCOME.resumed %v", c2.c.First.Header["resumed"])
	}
	isRefusedSess(t, c2.expect(crp.ERR, 5*time.Second))
	servesAnother(t, r, d, "dev-wide-alive")
}
