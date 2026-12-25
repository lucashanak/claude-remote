package rpc

import (
	"errors"
	"os"
	"strconv"
	"sync"
	"syscall"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// Limits of one rpc (spec §6.1, dodatek 1 A5).
const (
	maxStdout     = 8 << 20  // the largest TagRule.Stdout; E_OUTPUT starts at the tag's own
	maxHostBuffer = 32 << 20 // buffered stdout of all running rpcs together; over it the rpc that grows ends
	termGrace     = time.Second
	drainGrace    = 200 * time.Millisecond // stdout after the leader ended (a grandchild may hold it)
	killWait      = 500 * time.Millisecond // after KILL to what is left of a group, until the kernel has ended it
)

const choomPath = "/usr/bin/choom"

// start is the one place in package rpc that starts a process (crdlint allows the start nowhere else in rpc).
// os.StartProcess, not os/exec: no CommandContext (its cancel is Process.Kill, a signal outside h.signal), no copy
// goroutines that a grandchild holding the pipe could block, no Pdeathsig (dodatek 1 A7). Setpgid: the child leads
// its own group, which the timeout ends as a whole. fd 2 is /dev/null open for writing, never a closed fd that the
// child's first open would take (its diagnostics would land in a data file; parity with the exec channel, §6.4).
func start(argv, env []string, dir string, stdin, stdout *os.File) (*os.Process, error) {
	devnull, err := os.OpenFile(os.DevNull, os.O_WRONLY, 0)
	if err != nil {
		return nil, err
	}
	defer devnull.Close()
	return os.StartProcess(argv[0], argv, &os.ProcAttr{Dir: dir, Env: env,
		Files: []*os.File{stdin, stdout, devnull}, Sys: &syscall.SysProcAttr{Setpgid: true}})
}

// job is one running rpc.
type job struct {
	c     connKey
	id    int64
	tag   string
	sum   string
	ms    int64
	rec   childRec
	proc  *os.Process
	kill  chan string // closed reason: "busy", "gone", "stop"
	once  sync.Once
	why   string
	start time.Time
	buf   int64 // bytes of this job counted in h.hostBuf

	limits TagRule   // of tag; Stdout is where E_OUTPUT starts
	until  time.Time // a write of rpc.cmd ends here, counted from its admission; zero: ms from the start of the process
}

func (j *job) end(why string) {
	j.once.Do(func() { j.why = why; close(j.kill) })
}

// childUmask is the first line of every child's script: the umask of an exec channel (0022, sshd with pam_umask's
// default), while the daemon keeps 0077 for its own files (Serve). A line of the child's shell, not a process-wide
// syscall.Umask around the fork, which would open a window for the daemon's own files.
const childUmask = "umask 022\n"

// argv is `choom -n 1000 -- <shell> -c <umask line + cmd>` (pid and argv stay after choom's exec), or the shell alone
// when choom is missing; then the score is written after the start (an admitted window, see docs/crd.md).
func (h *Handler) argv(cmd string) ([]string, bool) {
	script := childUmask + cmd
	if h.choom {
		return []string{choomPath, "-n", "1000", "--", h.shell, "-c", script}, true
	}
	return []string{h.shell, "-c", script}, false
}

// run starts and supervises one child; it always ends with result (frames sent unless the connection is gone).
func (h *Handler) run(j *job, cmd string, stdinBlob []byte, env []string) {
	defer h.finish(j)
	inR, inW, err := os.Pipe()
	if err != nil {
		h.reply(j, errFrame(j.id, crp.EBusy, "", nil), "start-failed")
		return
	}
	outR, outW, err := os.Pipe()
	if err != nil {
		inR.Close()
		inW.Close()
		h.reply(j, errFrame(j.id, crp.EBusy, "", nil), "start-failed")
		return
	}
	if !j.until.IsZero() && time.Until(j.until) <= 0 { // too late already: a write never starts behind its exp
		inR.Close()
		inW.Close()
		outR.Close()
		outW.Close()
		h.reply(j, errFrame(j.id, crp.EExpired, "", nil), "expired")
		return
	}
	argv, viaChoom := h.argv(cmd)
	proc, err := start(argv, env, h.env.Paths.Home, inR, outW)
	inR.Close()
	outW.Close()
	if err != nil {
		inW.Close()
		outR.Close()
		h.env.Log.Log("rpc-start-failed", "conn", j.c.ID(), "id", j.id, "err", err)
		h.reply(j, errFrame(j.id, crp.EBusy, "", nil), "start-failed")
		return
	}
	j.proc = proc
	st, serr := readStat(proc.Pid)
	h.mu.Lock()
	if serr == nil {
		j.rec = childRec{pid: proc.Pid, pgid: proc.Pid, start: st.start, nonce: h.nonce}
		h.writeChildren()
	}
	h.mu.Unlock()
	if !viaChoom {
		// fallback: the score after the start; the child may already be gone (ESRCH/ENOENT are fine)
		if err := os.WriteFile("/proc/"+strconv.Itoa(proc.Pid)+"/oom_score_adj", []byte("1000"), 0); err != nil &&
			!errors.Is(err, syscall.ESRCH) && !errors.Is(err, os.ErrNotExist) {
			h.env.Log.Log("rpc-oom-score", "err", err)
		}
	}
	var closeIn sync.Once
	go func() {
		_, _ = inW.Write(stdinBlob) // EPIPE when the child does not read: fine
		closeIn.Do(func() { inW.Close() })
	}()
	var out []byte
	overflow, readDone := false, make(chan struct{})
	go func() {
		defer close(readDone)
		b := make([]byte, 64<<10)
		busy := false
		for {
			n, err := outR.Read(b)
			if n > 0 {
				switch {
				case overflow, busy:
				case len(out)+n > j.limits.Stdout:
					overflow = true // read on and drop until the child ends or ms (vector 40)
					h.release(j)
					out = nil
				case !h.reserve(j, int64(n)):
					busy = true // read on and drop: a later chunk must not refill a reset buffer
					j.end("busy")
					out = nil
				default:
					out = append(out, b[:n]...)
				}
			}
			if err != nil {
				return
			}
		}
	}()
	left := time.Duration(j.ms) * time.Millisecond
	if !j.until.IsZero() {
		left = time.Until(j.until)
	}
	timer := time.NewTimer(left)
	defer timer.Stop()
	timedOut, why := false, ""
	exited := h.waitExit(j, timer.C, &timedOut, &why)
	t := target{pid: j.rec.pid, start: j.rec.start, group: true, marker: h.markerFor(h.nonce)}
	if !exited && j.rec.pid > 0 {
		// ms passed, or the rpc must end (busy, connection gone, SIGTERM/crd.off): TERM to the group, up to 1 s for
		// the leader, then KILL to the group (a grandchild that ignores TERM ends with it)
		_ = h.signal(t, syscall.SIGTERM)
		h.waitZombie(proc.Pid, termGrace)
		_ = h.signal(t, syscall.SIGKILL)
	}
	// stdout after the leader ended (a grandchild may still hold the pipe): until EOF, at most drainGrace
	closeIn.Do(func() { inW.Close() })
	_ = outR.SetReadDeadline(time.Now().Add(drainGrace))
	<-readDone
	outR.Close()
	if exited && j.rec.pid > 0 {
		// the leader ended by itself, its group may live on (`cmd &` without setsid): TERM, up to 1 s while a member
		// lives, KILL. The leader stays an unreaped zombie until then, so its pid still anchors the group.
		h.endGroup(t, proc.Pid)
	}
	ps, werr := proc.Wait()
	rc := int64(-1)
	if werr == nil {
		if ws, ok := ps.Sys().(syscall.WaitStatus); ok && !ws.Signaled() {
			rc = int64(ws.ExitStatus())
		}
	}
	h.mu.Lock()
	j.rec = childRec{}
	h.writeChildren()
	h.mu.Unlock()
	if why == "" {
		// an end requested after the leader ended (busy from reserve on the last chunks, the connection gone,
		// SIGTERM/crd.off) wins over a result: never ok:true with a partial stdout (§6.1)
		select {
		case <-j.kill:
			why = j.why
		default:
		}
	}
	switch {
	case why == "busy":
		if j.limits.Feature { // E_BUSY tells a client of rpc.cmd that nothing was started
			h.reply(j, errFrame(j.id, crp.EOutput, "", &rc), "busy-buffer")
			return
		}
		h.reply(j, errFrame(j.id, crp.EBusy, "", nil), "busy-buffer")
	case why != "":
		h.reply(j, nil, why) // connection gone or SIGTERM/crd.off: no answer (BYE follows, dodatek 1 A6)
	case overflow:
		h.reply(j, errFrame(j.id, crp.EOutput, "", &rc), "output")
	case timedOut:
		m1 := int64(-1)
		h.reply(j, errFrame(j.id, crp.ETimeout, "", &m1), "timeout")
	default:
		h.replyOK(j, rc, out)
	}
}

// waitExit waits for the leader to end (a zombie, not yet reaped: its pid anchors the group signal) or for the
// timer or an end request. It reports true when the leader ended by itself.
func (h *Handler) waitExit(j *job, timer <-chan time.Time, timedOut *bool, why *string) bool {
	iv := 2 * time.Millisecond
	tick := time.NewTimer(iv)
	defer tick.Stop()
	for {
		if st, err := readStat(j.proc.Pid); err != nil || st.state == 'Z' || st.state == 'X' {
			return true
		}
		select {
		case <-timer:
			*timedOut = true
			return false
		case <-j.kill:
			*why = j.why
			return false
		case <-tick.C:
			if iv < 50*time.Millisecond {
				iv *= 2
			}
			tick.Reset(iv)
		}
	}
}

// endGroup ends what is left of the group of a leader that ended by itself (a zombie, not reaped yet): nothing when
// no other member lives, else TERM to the group, up to termGrace while a member lives, then KILL to the group and
// a short wait until the kernel has ended them (the answer follows only then). The wait polls the members it last
// saw every 20 ms, one stat each, and scans /proc again only when none of them is left (one may have forked
// meanwhile): a scan costs ~20 ms of CPU on a box with ~800 processes, and a scan per poll took 6.7 CPU-s for 16
// rpcs whose member ignored TERM (L4).
func (h *Handler) endGroup(t target, leader int) {
	members := groupMembers(leader)
	waitGone := func(d time.Duration) bool {
		for deadline := time.Now().Add(d); ; time.Sleep(20 * time.Millisecond) {
			if !anyInGroup(members, leader) {
				if members = groupMembers(leader); len(members) == 0 {
					return true
				}
			}
			if !time.Now().Before(deadline) {
				return false
			}
		}
	}
	if len(members) == 0 {
		return
	}
	_ = h.signal(t, syscall.SIGTERM)
	if waitGone(termGrace) {
		return
	}
	_ = h.signal(t, syscall.SIGKILL)
	waitGone(killWait)
}

func (h *Handler) waitZombie(pid int, d time.Duration) {
	deadline := time.Now().Add(d)
	for time.Now().Before(deadline) {
		if st, err := readStat(pid); err != nil || st.state == 'Z' || st.state == 'X' {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// reserve counts n buffered bytes of j against the host's 32 MiB; false = over (the rpc gets E_BUSY).
func (h *Handler) reserve(j *job, n int64) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.hostBuf+n > maxHostBuffer {
		h.hostBuf -= j.buf
		j.buf = 0
		return false
	}
	h.hostBuf += n
	j.buf += n
	return true
}

func (h *Handler) release(j *job) {
	h.mu.Lock()
	h.hostBuf -= j.buf
	j.buf = 0
	h.mu.Unlock()
}
