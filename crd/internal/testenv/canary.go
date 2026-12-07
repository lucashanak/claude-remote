package testenv

import (
	"bufio"
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
)

// canary is a read-only fingerprint of the live box taken before and after a test binary (D-H7): never a
// connect(), never a tmux command, only stat/readlink/read of /proc. Paths come from the real home in /etc/passwd,
// not from the redirected HOME.
type canary struct {
	ci          bool
	sock, dir   fileID
	serverPid   int
	serverStart string
	children    map[int]string
	live        liveFiles
	legacy      fileID
	events      fileID
	notify      fileID
	rotated     fileID
	eventsLines int
	notifyLines int
}

type fileID struct {
	ok    bool
	dev   uint64
	ino   uint64
	size  int64
	mtime int64
}

func statID(p string) fileID {
	var st syscall.Stat_t
	if err := syscall.Lstat(p, &st); err != nil {
		return fileID{}
	}
	return fileID{ok: true, dev: uint64(st.Dev), ino: st.Ino, size: st.Size, mtime: st.Mtim.Sec*1e9 + st.Mtim.Nsec}
}

// liveFiles is "the test wrote nothing" for crd's live paths (dodatek 2 KH-6): an installed crd on the box is no
// reason to fail, a test that wrote there is. dev+inode, size and mtime of every entry under ~/.claude-remote/crd
// (lstat only, never followed) and of crd.off are compared before and after the package.
type liveFiles struct {
	crdDir   bool
	root     string            // ~/.claude-remote/crd
	tree     map[string]fileID // relative to ~/.claude-remote/crd
	off      fileID
	rotTemps map[string]bool
	children map[string]bool // record lines of state/children
}

// daemonOwned are the paths an installed live crd itself rewrites while tests run: they may change or appear,
// but only when ~/.claude-remote/crd existed at the start (no live crd = nobody may write there). What they gain is
// still read (review 1 K10): a new crd.log line of a test-mode daemon (test=true), with this run's tag, or with
// pid=<a process of this run>, and a new state/children record whose pid is a process of this run, fail the canary.
func daemonOwned(rel string) bool {
	switch {
	case rel == "crd.log", rel == "crd.log.cut", rel == "run", rel == "state":
		return true
	case strings.HasPrefix(rel, "run/"), strings.HasPrefix(rel, "state/"):
		return true
	}
	return false
}

func takeLive(home string) liveFiles {
	cr := filepath.Join(home, ".claude-remote")
	root := filepath.Join(cr, "crd")
	l := liveFiles{root: root, tree: map[string]fileID{}, rotTemps: map[string]bool{}, children: map[string]bool{},
		off: statID(filepath.Join(cr, "crd.off"))}
	if fi, err := os.Lstat(root); err == nil && fi.IsDir() {
		l.crdDir = true
		if lines := strings.Split(string(readRegular(filepath.Join(root, "state", "children"), 1<<20)), "\n"); len(lines) > 2 {
			for _, ln := range lines[2:] {
				if ln != "" {
					l.children[ln] = true
				}
			}
		}
		_ = filepath.WalkDir(root, func(p string, _ os.DirEntry, err error) error {
			if err != nil || p == root {
				return nil
			}
			rel, _ := filepath.Rel(root, p)
			l.tree[rel] = statID(p)
			return nil
		})
	} else if err == nil {
		l.tree["."] = statID(root) // a file or link in its place
	}
	for _, d := range []string{cr, filepath.Join(home, ".cache", "claude-remote")} {
		ents, _ := os.ReadDir(d)
		for _, e := range ents {
			if strings.Contains(e.Name(), ".rot.crd.") {
				l.rotTemps[filepath.Join(d, e.Name())] = true
			}
		}
	}
	return l
}

// compareLive lists what a test wrote. A rotation temp `.rot.crd.<pid>` that appeared counts only when its pid is
// gone (a leftover) or carries this run's CRD_TEST_TAG: the live crd's own rotation in flight is not ours.
// rotate.lock is not compared (the live app and crd take it).
func compareLive(b, a liveFiles, runTag string) []string {
	var d []string
	if b.off != a.off {
		d = append(d, "~/.claude-remote/crd.off changed during the run")
	}
	var keys []string
	for k := range a.tree {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, rel := range keys {
		was, ok := b.tree[rel]
		switch {
		case b.crdDir && daemonOwned(rel):
		case !ok:
			d = append(d, "new file under ~/.claude-remote/crd during the run: "+rel)
		case was != a.tree[rel]:
			d = append(d, "~/.claude-remote/crd/"+rel+" changed during the run (dev/inode, size or mtime)")
		}
	}
	for rel := range b.tree {
		if _, ok := a.tree[rel]; !ok && !(b.crdDir && daemonOwned(rel)) {
			d = append(d, "~/.claude-remote/crd/"+rel+" vanished during the run")
		}
	}
	var rots []string
	for p := range a.rotTemps {
		if !b.rotTemps[p] && rotTempOurs(p, runTag) {
			rots = append(rots, p)
		}
	}
	if len(rots) > 0 {
		sort.Strings(rots)
		d = append(d, "crd rotation temp files appeared: "+strings.Join(rots, ","))
	}
	if b.crdDir {
		for _, ln := range newLogLines(b, a) {
			if logLineOurs(ln, runTag) {
				d = append(d, "live crd.log got a line of this run: "+truncLine(ln))
			}
		}
		var recs []string
		for ln := range a.children {
			if f := strings.Fields(ln); !b.children[ln] && len(f) > 0 && pidOurs(f[0], runTag) {
				recs = append(recs, ln)
			}
		}
		if len(recs) > 0 {
			sort.Strings(recs)
			d = append(d, "live state/children got a record of this run: "+strings.Join(recs, "; "))
		}
	}
	return d
}

// readRegular reads at most max bytes of p when p is a regular file (never a FIFO or a link: the canary must not
// block or follow).
func readRegular(p string, max int64) []byte {
	fi, err := os.Lstat(p)
	if err != nil || !fi.Mode().IsRegular() {
		return nil
	}
	f, err := os.Open(p)
	if err != nil {
		return nil
	}
	defer f.Close()
	b := make([]byte, min(fi.Size(), max))
	n, _ := f.ReadAt(b, 0)
	return b[:n]
}

// newLogLines is what crd.log gained between b and a: the bytes past the old size when it is the same file, else
// the tail of crd.log.cut past the old size (the old log cut away) and the whole new crd.log.
func newLogLines(b, a liveFiles) []string {
	was, now := b.tree["crd.log"], a.tree["crd.log"]
	log := filepath.Join(a.root, "crd.log")
	var tail []byte
	switch {
	case !now.ok:
	case was.ok && was.dev == now.dev && was.ino == now.ino:
		if now.size > was.size {
			b := readRegular(log, 64<<20)
			if int64(len(b)) >= was.size {
				tail = b[was.size:]
			} else {
				// cut between the stat and the read (or unreadable): the old bytes are in crd.log.cut now, every line
				// of the new crd.log is new; fail-closed, never a slice past the buffer
				tail = append(past(readRegular(filepath.Join(a.root, "crd.log.cut"), 64<<20), was.size), b...)
			}
		}
	default:
		if cut := a.tree["crd.log.cut"]; was.ok && cut.ok && cut.dev == was.dev && cut.ino == was.ino && cut.size > was.size {
			tail = past(readRegular(filepath.Join(a.root, "crd.log.cut"), 64<<20), was.size)
		}
		tail = append(tail, readRegular(log, 64<<20)...)
	}
	var out []string
	for _, ln := range strings.Split(string(tail), "\n") {
		if ln != "" {
			out = append(out, ln)
		}
	}
	return out
}

// past is b after its first off bytes (nil when b is not longer: a file read shorter than its stat said).
func past(b []byte, off int64) []byte {
	if int64(len(b)) <= off {
		return nil
	}
	return b[off:]
}

// logLineOurs: a line a test-mode daemon wrote (test=true), one with this run's tag, or one naming the pid of a
// process of this run.
func logLineOurs(ln, runTag string) bool {
	if strings.Contains(ln, " test=true") || runTag != "" && strings.Contains(ln, runTag) {
		return true
	}
	for _, f := range strings.Fields(ln) {
		if v, ok := strings.CutPrefix(f, "pid="); ok && pidOurs(v, runTag) {
			return true
		}
	}
	return false
}

// pidOurs: the pid is a process of this run, alive with its CRD_TEST_TAG or killed by the sweep.
func pidOurs(s, runTag string) bool {
	pid, err := strconv.Atoi(s)
	if err != nil || pid <= 1 {
		return false
	}
	if swept[pid] {
		return true
	}
	env, err := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
	return err == nil && runTag != "" && bytes.Contains(append([]byte{0}, env...), []byte("\x00CRD_TEST_TAG="+runTag+"\x00"))
}

func truncLine(s string) string {
	if len(s) > 200 {
		return s[:200] + "…"
	}
	return s
}

// rotTempOurs: the pid after ".rot.crd." is dead, or it is a process of this test run.
func rotTempOurs(p, runTag string) bool {
	_, after, _ := strings.Cut(filepath.Base(p), ".rot.crd.")
	pid, err := strconv.Atoi(strings.SplitN(after, ".", 2)[0])
	if err != nil || pid <= 0 {
		return true
	}
	env, err := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
	if err != nil {
		return true // gone (or not readable: not ours to tolerate)
	}
	return runTag != "" && bytes.Contains(append([]byte{0}, env...), []byte("\x00CRD_TEST_TAG="+runTag+"\x00"))
}

func liveDir() string { return filepath.Join(realTmp(), "tmux-"+strconv.Itoa(os.Getuid())) }

func takeCanary() *canary {
	c := &canary{ci: os.Getenv("CI") == "true", children: map[int]string{}}
	c.dir = statID(liveDir())
	c.sock = statID(filepath.Join(liveDir(), "default"))
	if c.sock.ok {
		c.serverPid = listenerPid(c.sock.ino, filepath.Join(liveDir(), "default"))
		if c.serverPid > 0 {
			c.serverStart = startTime(c.serverPid)
			c.children = childrenOf(c.serverPid)
		}
	}
	cache := filepath.Join(realHome, ".cache", "claude-remote")
	c.live = takeLive(realHome)
	c.legacy = statID("/tmp/claude-notify")
	c.events = statID(filepath.Join(cache, "events"))
	c.notify = statID(filepath.Join(cache, "notify"))
	c.rotated = statID(filepath.Join(cache, "events.rotated"))
	c.eventsLines = countLines(filepath.Join(cache, "events"))
	c.notifyLines = countLines(filepath.Join(cache, "notify"))
	return c
}

func (b *canary) compare(a *canary) []string {
	var d []string
	if !b.sock.ok {
		if !b.ci {
			d = append(d, "live tmux socket "+filepath.Join(liveDir(), "default")+" missing at start: cannot guard (outside CI this is a failure)")
		}
	} else {
		if !a.sock.ok || a.sock.ino != b.sock.ino {
			d = append(d, "live tmux socket inode changed or vanished (check the sockheal log; rerun once)")
		}
		if !a.dir.ok || a.dir.ino != b.dir.ino {
			d = append(d, "live socket directory "+liveDir()+" inode changed or vanished")
		}
		if b.serverPid > 0 && (a.serverPid != b.serverPid || a.serverStart != b.serverStart) {
			d = append(d, fmt.Sprintf("live tmux server identity changed: pid %d->%d", b.serverPid, a.serverPid))
		}
		var gone []string
		for pid, st := range b.children {
			if a.children[pid] != st {
				gone = append(gone, strconv.Itoa(pid))
			}
		}
		if len(gone) > 0 {
			sort.Strings(gone)
			d = append(d, "pane processes of the live server gone: "+strings.Join(gone, ",")+" (the user may have closed a session; check before blaming the test)")
		}
	}
	d = append(d, compareLive(b.live, a.live, tag)...)
	if b.legacy != a.legacy {
		d = append(d, "/tmp/claude-notify changed")
	}
	if b.events.ok && (a.events.ino != b.events.ino) && !(a.rotated.mtime != b.rotated.mtime && a.eventsLines >= 200) {
		d = append(d, "live events file replaced without an app rotation stamp")
	}
	if b.notify.ok && a.notify.ino != b.notify.ino && a.notifyLines < 200 {
		d = append(d, "live notify file replaced and shorter than 200 lines")
	}
	return d
}

func countLines(p string) int {
	b, err := os.ReadFile(p)
	if err != nil {
		return 0
	}
	return bytes.Count(b, []byte{'\n'})
}

// listenerPid maps the live socket's listener to its pid: inode from /proc/net/unix, then the process whose fd
// table holds socket:[inode] (read only).
func listenerPid(_ uint64, path string) int {
	f, err := os.Open("/proc/net/unix")
	if err != nil {
		return 0
	}
	defer f.Close()
	var inode string
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		fl := strings.Fields(sc.Text())
		if len(fl) >= 8 && fl[7] == path {
			flags, _ := strconv.ParseUint(fl[3], 16, 32)
			if flags&0x10000 != 0 {
				inode = fl[6]
			}
		}
	}
	if inode == "" {
		return 0
	}
	want := "socket:[" + inode + "]"
	ents, _ := os.ReadDir("/proc")
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil {
			continue
		}
		fds, err := os.ReadDir(fmt.Sprintf("/proc/%d/fd", pid))
		if err != nil {
			continue
		}
		for _, fd := range fds {
			if l, err := os.Readlink(fmt.Sprintf("/proc/%d/fd/%s", pid, fd.Name())); err == nil && l == want {
				return pid
			}
		}
	}
	return 0
}

func startTime(pid int) string {
	st, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
	if err != nil {
		return ""
	}
	i := bytes.LastIndexByte(st, ')')
	if i < 0 {
		return ""
	}
	f := strings.Fields(string(st[i+1:]))
	if len(f) < 20 {
		return ""
	}
	return f[19] // field 22 of stat(5): starttime
}

func childrenOf(ppid int) map[int]string {
	out := map[int]string{}
	ents, _ := os.ReadDir("/proc")
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil {
			continue
		}
		st, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
		if err != nil {
			continue
		}
		i := bytes.LastIndexByte(st, ')')
		if i < 0 {
			continue
		}
		f := strings.Fields(string(st[i+1:]))
		if len(f) > 19 && f[1] == strconv.Itoa(ppid) {
			out[pid] = f[19]
		}
	}
	return out
}
