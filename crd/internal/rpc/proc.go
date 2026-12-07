package rpc

import (
	"bufio"
	"bytes"
	"errors"
	"os"
	"strconv"
	"strings"
)

// procStat is what crd reads of /proc/<pid>/stat.
type procStat struct {
	comm  string
	state byte
	ppid  int
	pgrp  int
	start uint64 // field 22, clock ticks since boot: with the pid, the identity of a process (pid reuse)
}

func readStat(pid int) (procStat, error) {
	b, err := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/stat")
	if err != nil {
		return procStat{}, err
	}
	i, j := bytes.IndexByte(b, '('), bytes.LastIndexByte(b, ')')
	if i < 0 || j < i || j+2 > len(b) {
		return procStat{}, errors.New("stat: no comm")
	}
	f := strings.Fields(string(b[j+2:])) // from field 3 (state)
	if len(f) < 20 {
		return procStat{}, errors.New("stat: short")
	}
	st := procStat{comm: string(b[i+1 : j]), state: f[0][0]}
	var e1, e2, e3 error
	st.ppid, e1 = strconv.Atoi(f[1])
	st.pgrp, e2 = strconv.Atoi(f[2])
	st.start, e3 = strconv.ParseUint(f[19], 10, 64)
	if e1 != nil || e2 != nil || e3 != nil {
		return procStat{}, errors.New("stat: bad field")
	}
	return st, nil
}

// groupMembers are the live processes (not zombies) of process group pgid other than its leader pgid.
func groupMembers(pgid int) []int {
	ents, err := os.ReadDir("/proc")
	if err != nil {
		return nil
	}
	var out []int
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil || pid == pgid {
			continue
		}
		if st, err := readStat(pid); err == nil && st.pgrp == pgid && st.state != 'Z' && st.state != 'X' {
			out = append(out, pid)
		}
	}
	return out
}

// anyInGroup reports whether one of pids is still a live member of process group pgid (a pid reused by another
// group does not count).
func anyInGroup(pids []int, pgid int) bool {
	for _, pid := range pids {
		if st, err := readStat(pid); err == nil && st.pgrp == pgid && st.state != 'Z' && st.state != 'X' {
			return true
		}
	}
	return false
}

// environOf is /proc/<pid>/environ split at NUL (nil when it cannot be read: another uid, gone, a zombie).
func environOf(pid int) []string {
	b, err := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/environ")
	if err != nil || len(b) == 0 {
		return nil
	}
	return strings.Split(strings.TrimRight(string(b), "\x00"), "\x00")
}

// hasAll reports whether env holds every entry of want ("K=V", exact).
func hasAll(env, want []string) bool {
	if len(want) == 0 {
		return false
	}
	for _, w := range want {
		found := false
		for _, e := range env {
			if e == w {
				found = true
				break
			}
		}
		if !found {
			return false
		}
	}
	return true
}

// listenerInodes are the inodes of the listening unix sockets bound to path (/proc/net/unix, flag __SO_ACCEPTCON).
func listenerInodes(path string) map[string]bool {
	out := map[string]bool{}
	if path == "" {
		return out
	}
	f, err := os.Open("/proc/net/unix")
	if err != nil {
		return out
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		x := strings.Fields(sc.Text())
		if len(x) >= 8 && x[7] == path && x[3] == "00010000" {
			out[x[6]] = true
		}
	}
	return out
}

// holdsSocket reports whether pid has an open fd on one of the socket inodes.
func holdsSocket(pid int, inodes map[string]bool) bool {
	if len(inodes) == 0 {
		return false
	}
	dir := "/proc/" + strconv.Itoa(pid) + "/fd"
	ents, err := os.ReadDir(dir)
	if err != nil {
		return false
	}
	for _, e := range ents {
		l, err := os.Readlink(dir + "/" + e.Name())
		if err != nil {
			continue
		}
		if ino, ok := strings.CutPrefix(l, "socket:["); ok && inodes[strings.TrimSuffix(ino, "]")] {
			return true
		}
	}
	return false
}

// bootID is /proc/sys/kernel/random/boot_id.
func bootID() string {
	b, err := os.ReadFile("/proc/sys/kernel/random/boot_id")
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// pidsCurrent is pids.current of cgroup cg (-1 when unknown).
func pidsCurrent(cg string) int {
	b, err := os.ReadFile("/sys/fs/cgroup" + cg + "/pids.current")
	if err != nil {
		return -1
	}
	n, err := strconv.Atoi(strings.TrimSpace(string(b)))
	if err != nil {
		return -1
	}
	return n
}
