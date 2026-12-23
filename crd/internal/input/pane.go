package input

import (
	"bytes"
	"os"
	"regexp"
	"strconv"
	"strings"
)

// claudeComm is /proc/<pid>/comm of a claude, started by name or by the path of its version.
var claudeComm = regexp.MustCompile(`^(claude|[0-9]+\.[0-9]+\.[0-9]+)$`)

// ClaudeInFront reports that a claude runs in the foreground process group of the terminal of panePid (R5.2). The
// group, not its leader: in a session made by restore.sh claude runs under the pane's bash and in its group, where tmux
// shows "bash" as the pane's command (critique K3). A claude stopped with Ctrl+Z is in another group.
func ClaudeInFront(panePid int64) bool {
	_, tpgid, ok := procGroups(strconv.FormatInt(panePid, 10))
	if !ok || tpgid <= 0 {
		return false
	}
	leader := strconv.FormatInt(tpgid, 10)
	if isClaude(leader) {
		if g, _, ok := procGroups(leader); ok && g == tpgid {
			return true
		}
	}
	d, err := os.Open("/proc")
	if err != nil {
		return false
	}
	names, _ := d.Readdirnames(-1)
	d.Close()
	for _, n := range names {
		if n[0] < '0' || n[0] > '9' || !isClaude(n) {
			continue
		}
		if g, _, ok := procGroups(n); ok && g == tpgid {
			return true
		}
	}
	return false
}

func isClaude(pid string) bool {
	b, err := os.ReadFile("/proc/" + pid + "/comm")
	return err == nil && claudeComm.MatchString(strings.TrimSuffix(string(b), "\n"))
}

// procGroups are pgrp and tpgid of /proc/<pid>/stat.
func procGroups(pid string) (pgrp, tpgid int64, ok bool) {
	b, err := os.ReadFile("/proc/" + pid + "/stat")
	if err != nil {
		return 0, 0, false
	}
	// after "pid (comm)": state ppid pgrp session tty_nr tpgid …
	f := strings.Fields(string(b[bytes.LastIndexByte(b, ')')+1:]))
	if len(f) < 6 {
		return 0, 0, false
	}
	pgrp, e1 := strconv.ParseInt(f[2], 10, 64)
	tpgid, e2 := strconv.ParseInt(f[5], 10, 64)
	return pgrp, tpgid, e1 == nil && e2 == nil
}
