package rpc

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

// state/children (spec §7.2 KillMode=process, dodatek 1 A7): the running rpc children, so the next start can end
// the ones a crash or SIGKILL left behind.
//
//	crd-children 1
//	boot <boot_id>
//	<pid> <pgid> <start time> <nonce>
//
// Written whole through os.Root on the state directory (temp + rename), never followed out of it.
const childrenHeader = "crd-children 1"

type childRec struct {
	pid, pgid int
	start     uint64
	nonce     string
}

var nonceRe = regexp.MustCompile(`^[0-9a-f]{16}$`)

// parseChildren reads the file's content. bad = a newer or unreadable version (moved aside by the reap; selftest
// only reports it).
func parseChildren(b []byte) (boot string, recs []childRec, bad bool) {
	lines := strings.Split(strings.TrimRight(string(b), "\n"), "\n")
	if len(lines) < 2 || lines[0] != childrenHeader {
		return "", nil, true
	}
	boot, ok := strings.CutPrefix(lines[1], "boot ")
	if !ok || boot == "" {
		return "", nil, true
	}
	for _, l := range lines[2:] {
		x := strings.Fields(l)
		if len(x) != 4 || !nonceRe.MatchString(x[3]) {
			return "", nil, true
		}
		pid, e1 := strconv.Atoi(x[0])
		pgid, e2 := strconv.Atoi(x[1])
		start, e3 := strconv.ParseUint(x[2], 10, 64)
		if e1 != nil || e2 != nil || e3 != nil {
			return "", nil, true
		}
		recs = append(recs, childRec{pid, pgid, start, x[3]})
	}
	return boot, recs, false
}

// ParseChildrenFile is the read-only check `crd selftest` runs: "" when the file is absent or well formed, else why.
func ParseChildrenFile(path string) string {
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return ""
	}
	if err != nil {
		return err.Error()
	}
	if _, _, bad := parseChildren(b); bad {
		return "unreadable or newer version"
	}
	return ""
}

func formatChildren(boot string, recs []childRec) []byte {
	var b strings.Builder
	b.WriteString(childrenHeader + "\nboot " + boot + "\n")
	for _, r := range recs {
		fmt.Fprintf(&b, "%d %d %d %s\n", r.pid, r.pgid, r.start, r.nonce)
	}
	return []byte(b.String())
}

// writeChildren replaces state/children with the running records (h.mu held).
func (h *Handler) writeChildren() {
	recs := make([]childRec, 0, len(h.jobs))
	for j := range h.jobs {
		if j.rec.pid > 0 {
			recs = append(recs, j.rec)
		}
	}
	sort.Slice(recs, func(a, b int) bool { return recs[a].pid < recs[b].pid })
	if err := h.replaceState("children", formatChildren(h.boot, recs)); err != nil {
		h.env.Log.Log("children-write-failed", "err", err)
	}
}

// replaceState writes name in the state directory via os.Root: temp, fsync-free rename (a lost update after a power
// cut only leaves fewer records, and the boot id drops them anyway).
func (h *Handler) replaceState(name string, b []byte) error {
	root, err := os.OpenRoot(h.env.Paths.State)
	if err != nil {
		return err
	}
	defer root.Close()
	tmp := name + ".tmp"
	f, err := root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC|syscall.O_NOFOLLOW, 0o600)
	if err != nil {
		return err
	}
	_, werr := f.Write(b)
	cerr := f.Close()
	if werr != nil || cerr != nil {
		return errors.Join(werr, cerr)
	}
	return root.Rename(tmp, name)
}

// reap runs once at start (spec §7.2): TERM to the recorded groups that still match (pid + start time + marker),
// and to fugitives that carry a crd marker (any generation; in production in a crd cgroup), then KILL to the ones
// still there after 1 s. Every signal goes through h.signal. Records of another boot are dropped without a signal;
// a newer or unreadable file is moved to children.bad.<ts>. Returns the number of processes signalled.
func (h *Handler) reap() int {
	b, err := h.readState("children")
	var recs []childRec
	switch {
	case errors.Is(err, os.ErrNotExist):
	case err != nil:
		h.env.Log.Log("children-read-failed", "err", err)
	default:
		boot, rs, bad := parseChildren(b)
		switch {
		case bad:
			bad := fmt.Sprintf("children.bad.%d", time.Now().Unix())
			h.env.Log.Log("children-bad", "moved", bad)
			if root, err := os.OpenRoot(h.env.Paths.State); err == nil {
				_ = root.Rename("children", bad)
				root.Close()
			}
		case boot != h.boot:
			h.env.Log.Log("children-other-boot", "records", len(rs))
		default:
			recs = rs
		}
	}
	// the recorded groups first; then the fugitives that are not one of them (a marked process whose record no
	// longer matches is reached here, as a single process, never as a group)
	sent, done, tried := []target{}, map[int]bool{}, 0
	for _, r := range recs {
		if r.pgid != r.pid {
			h.env.Log.Log("CRITICAL", "children-record", "pgid-not-pid", "pid", r.pid)
			continue
		}
		t := target{pid: r.pid, start: r.start, group: true, marker: h.markerFor(r.nonce), reap: true}
		tried++
		if !done[t.pid] && h.signal(t, syscall.SIGTERM) == nil {
			sent, done[t.pid] = append(sent, t), true
		}
	}
	fugs, skipped := h.fugitives()
	for _, t := range fugs {
		if !done[t.pid] {
			tried++
			if h.signal(t, syscall.SIGTERM) == nil {
				sent, done[t.pid] = append(sent, t), true
			}
		}
	}
	deadline := time.Now().Add(time.Second)
	for _, t := range sent {
		for time.Now().Before(deadline) {
			if st, err := readStat(t.pid); err != nil || st.start != t.start || st.state == 'Z' {
				break
			}
			time.Sleep(20 * time.Millisecond)
		}
		if st, err := readStat(t.pid); err == nil && st.start == t.start && st.state != 'Z' {
			_ = h.signal(t, syscall.SIGKILL)
		}
	}
	h.mu.Lock()
	h.writeChildren()
	h.mu.Unlock()
	if tried > 0 || skipped > 0 {
		h.env.Log.Log("reap", "records", len(recs), "targets", tried, "signalled", len(sent), "skipped", skipped)
	}
	return len(sent)
}

func (h *Handler) readState(name string) ([]byte, error) {
	root, err := os.OpenRoot(h.env.Paths.State)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	return root.ReadFile(name)
}

// markerFor is the environment a child of the instance with this nonce carries.
func (h *Handler) markerFor(nonce string) []string {
	m := []string{"CRD_CHILD=" + nonce}
	if h.env.Paths.Test {
		m = append(m, "CRD_TEST_ROOT="+h.env.Paths.Root)
	}
	return m
}

// fugitives are processes of this uid with a crd marker (a child of any generation, also one that left its group);
// in production only those in a crd cgroup (h.signal checks it again), in test mode only those of this test root.
// A tmux server and everything below one (its ppid chain reaches a tmux server or the guarded server's pid) is
// skipped and counted: a server an rpc child started passes the marker (and the crd cgroup) to every pane, and the
// reap must never end the sessions that live in it.
func (h *Handler) fugitives() (out []target, skipped int) {
	ents, err := os.ReadDir("/proc")
	if err != nil {
		return nil, 0
	}
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil || pid <= 1 || pid == os.Getpid() {
			continue
		}
		var marker []string
		for _, kv := range environOf(pid) {
			if n, ok := strings.CutPrefix(kv, "CRD_CHILD="); ok && nonceRe.MatchString(n) {
				marker = h.markerFor(n)
				break
			}
		}
		if marker == nil || !hasAll(environOf(pid), marker) {
			continue
		}
		if !h.env.Paths.Test {
			if cg, err := daemon.CgroupOf(pid); err != nil || !daemon.IsCrdCgroup(cg) {
				continue
			}
		}
		st, err := readStat(pid)
		if err != nil {
			continue
		}
		if h.underTmuxServer(pid) {
			skipped++
			continue
		}
		out = append(out, target{pid: pid, start: st.start, marker: marker, reap: true})
	}
	return out, skipped
}

// underTmuxServer reports whether pid is a tmux server or one of its descendants (ppid chain, at most 64 steps). A
// tmux server is the guarded server's pid, or a process named "tmux: server" whose executable is tmux: a name alone
// is anyone's (prctl PR_SET_NAME, a copy of sleep), and a fugitive below such a parent is reaped. The walk ends at
// crd itself: what lives below crd is crd's own, whatever runs above it (a daemon of the test suite runs inside a
// tmux pane; under systemd nothing does).
func (h *Handler) underTmuxServer(pid int) bool {
	tp, tok := int64(0), false
	if h.env.TmuxPid != nil {
		tp, tok = h.env.TmuxPid()
	}
	for i := 0; i < 64 && pid > 1 && pid != os.Getpid(); i++ {
		st, err := readStat(pid)
		if err != nil {
			return false
		}
		if (strings.HasPrefix(st.comm, "tmux: server") && exeIsTmux(pid)) || (tok && tp > 0 && int64(pid) == tp) {
			return true
		}
		pid = st.ppid
	}
	return false
}

// exeIsTmux reports whether /proc/<pid>/exe names a file called tmux (" (deleted)" after a package upgrade under a
// running server is still tmux). An unreadable link is not tmux.
func exeIsTmux(pid int) bool {
	exe, err := os.Readlink("/proc/" + strconv.Itoa(pid) + "/exe")
	return err == nil && filepath.Base(strings.TrimSuffix(exe, " (deleted)")) == tmuxWord
}
