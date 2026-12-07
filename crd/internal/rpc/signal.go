package rpc

import (
	"errors"
	"os"
	"strings"
	"syscall"

	"github.com/lucashanak/claude-remote/crd/internal/daemon"
)

// target names a process crd may signal: its pid, the start time read when it was recorded, whether the signal goes
// to its process group (-pid), and the marker entries its environment must hold. reap marks a signal of the start-up
// reap, where a recorded process that is gone is the normal case after a crash (info, not CRITICAL).
type target struct {
	pid    int
	start  uint64
	group  bool
	marker []string
	reap   bool
}

var errRefused = errors.New("signal refused")

// killHook replaces the kill(2) of signal in tests (a spy counts what would have been sent). nil in production.
var killHook func(pid int, sig syscall.Signal)

// signal is the one function in crd that signals an rpc child, its group or an orphan of an earlier generation
// (dodatek 1 A7; crdlint allows a signal nowhere else in the product). Every check runs right before the kill;
// a refusal logs CRITICAL and sends nothing:
//   - pid ≤ 1, crd's own pid, crd's own process group;
//   - /proc/<pid>/stat unreadable, or its start time differs from the recorded one (the pid was reused);
//   - a group signal to a pid that is not the leader of its group (pgrp ≠ pid);
//   - comm starting with "tmux: server" (not for crd's own child, below), host.tmuxPid, a listener of the guarded
//     tmux socket;
//   - no marker in /proc/<pid>/environ (CRD_CHILD=<nonce>, in test mode also CRD_TEST_ROOT=<root>), or in
//     production a cgroup other than claude-remote-crd(-N)?.service of this uid — these and the comm check are
//     skipped for crd's own child: a process whose parent is crd, whose start time matches and which leads a running
//     job. crd has not reaped it, so its pid cannot have been reused, whatever its environment or name says now (an
//     `env -i` exec, a non-dumpable leader, a zombie or a leader still between fork and exec all read without the
//     marker; any process can name itself "tmux: server"). The guarded server is never crd's child, and the tmux pid
//     and the socket listener stay refused for it too. The marker stays for the reap and the fugitives, whose
//     processes are not crd's children.
//
// A record of the start-up reap whose process is gone is logged as info (reap-gone), not CRITICAL.
func (h *Handler) signal(t target, sig syscall.Signal) error {
	why := ""
	st, err := readStat(t.pid)
	own := err == nil && st.start == t.start && h.ownChild(t.pid, st)
	switch {
	case t.pid <= 1:
		why = "pid<=1"
	case t.pid == os.Getpid():
		why = "own-pid"
	case t.pid == syscall.Getpgrp():
		why = "own-pgid"
	case err != nil:
		why = "no-proc"
	case st.start != t.start:
		why = "start-time"
	case t.group && st.pgrp != t.pid:
		why = "not-group-leader"
	case !own && strings.HasPrefix(st.comm, "tmux: server"):
		why = "tmux-server"
	case h.isTmuxPid(t.pid):
		why = "tmux-pid"
	case holdsSocket(t.pid, listenerInodes(h.env.Paths.TmuxSock)):
		why = "socket-listener"
	case !own && !hasAll(environOf(t.pid), t.marker):
		why = "no-marker"
	case !own && !h.env.Paths.Test && !h.inCrdCgroup(t.pid):
		why = "cgroup"
	}
	if why == "no-proc" && t.reap {
		h.env.Log.Log("reap-gone", "pid", t.pid, "sig", int(sig), "group", t.group)
		return errRefused
	}
	if why != "" {
		h.env.Log.Log("CRITICAL", "signal-refused", why, "pid", t.pid, "sig", int(sig), "group", t.group)
		return errRefused
	}
	if killHook != nil {
		killHook(t.pid, sig)
		return nil
	}
	pid := t.pid
	if t.group {
		pid = -t.pid
	}
	return syscall.Kill(pid, sig)
}

// ownChild reports whether pid (stat st) is crd's own unreaped child that leads a running job.
func (h *Handler) ownChild(pid int, st procStat) bool {
	if st.ppid != os.Getpid() {
		return false
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for j := range h.jobs {
		if j.rec.pid == pid && j.rec.start == st.start {
			return true
		}
	}
	return false
}

func (h *Handler) isTmuxPid(pid int) bool {
	if h.env.TmuxPid == nil {
		return false
	}
	tp, ok := h.env.TmuxPid()
	return ok && tp > 0 && int64(pid) == tp
}

func (h *Handler) inCrdCgroup(pid int) bool {
	cg, err := daemon.CgroupOf(pid)
	return err == nil && daemon.IsCrdCgroup(cg)
}
