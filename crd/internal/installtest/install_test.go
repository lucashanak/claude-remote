package installtest

import (
	"crypto/sha256"
	"encoding/hex"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

const gen1 = "claude-remote-crd.service"

// installed: a box with crd-<app> installed and running (the common start of most scenarios).
func installed(t *testing.T, app string) (*box, string) {
	t.Helper()
	b := newBox(t)
	sha := b.fake(app)
	r := b.install("install", app, sha, url(app))
	must(t, r.head() == "CRD_INSTALLED", "first install: %v", r.tokens)
	return b, sha
}

// final checks what every successful run must leave: the result kept, no temp files, nothing forbidden called.
func (b *box) final(r result) {
	b.t.Helper()
	must(b.t, r.marker && len(r.tokens) > 0 && r.tokens[len(r.tokens)-1] == "CRD_END", "no CRD_END before the marker: %q", r.out)
	must(b.t, len(b.temps()) == 0, "temp files left: %v", b.temps())
	b.checkCalls()
}

func TestFirstInstallWithoutUnitDirectory(t *testing.T) {
	t.Parallel()
	b := newBox(t)
	must(t, !exists(b.unitDir()), "unit directory must not exist before")
	sha := b.fake("1.0.1")
	r := b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	must(t, r.head() == "CRD_INSTALLED" && r.status == 0, "tokens %v status %d", r.tokens, r.status)
	must(t, r.value("CRD_VERSION") == "1.0.1" && r.value("CRD_ACTIVE") == "1" && r.value("CRD_RESTARTS") == "0" &&
		r.value("CRD_UNIT") == gen1, "report %v", r.tokens)
	tmpl, _ := os.ReadFile(templatePath())
	must(t, b.readFile(".config/systemd/user/"+gen1) == string(tmpl), "unit file is not the template")
	must(t, b.link("crd") == "crd-1.0.1" && b.link("crd.prev") == "", "links crd=%q prev=%q", b.link("crd"), b.link("crd.prev"))
	must(t, b.runs(gen1) == "crd-1.0.1", "runs %q", b.runs(gen1))
	w := b.wants()
	must(t, len(w) == 1 && w[gen1] == filepath.Join(b.unitDir(), gen1), "wants %v", w)
	// the unit was asked for while it did not exist, then written, then started (never a reload)
	calls := strings.Join(b.calls(), "\n")
	must(t, strings.Contains(calls, "restart --no-block "+gen1), "no restart --no-block: %s", calls)
	must(t, strings.Contains(b.readFile(".claude-remote/crd/install.last"), "CRD_INSTALLED"), "install.last: %q", b.readFile(".claude-remote/crd/install.last"))
	st, _ := os.Stat(filepath.Join(b.bin, "crd-1.0.1"))
	must(t, st.Mode().Perm() == 0o755, "binary mode %v", st.Mode())
	// the selftest ran before the binary ever served
	runs := b.fakeRuns()
	must(t, len(runs) >= 3 && runs[0] == "1.0.1 version" && runs[1] == "1.0.1 selftest" && runs[2] == "1.0.1 serve", "fake runs %v", runs)
}

func TestSameVersionAgainIsOKWithoutRestart(t *testing.T) {
	t.Parallel()
	b, sha := installed(t, "1.0.1")
	pid := b.unitState(gen1, "pid")
	n := len(b.calls())
	r := b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	must(t, r.head() == "CRD_OK", "tokens %v", r.tokens)
	for _, c := range b.calls()[n:] {
		must(t, !strings.Contains(c, "restart") && !strings.Contains(c, "start "), "second run started something: %q", c)
	}
	must(t, b.unitState(gen1, "pid") == pid, "main process changed")
}

func TestUpgradeSwapsAndChecksTheRunningBinary(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	sha2 := b.fake("1.0.2")
	n := len(b.calls())
	r := b.install("upgrade", "1.0.2", sha2, url("1.0.2"))
	b.final(r)
	must(t, r.head() == "CRD_UPGRADED" && r.value("CRD_VERSION") == "1.0.2", "tokens %v", r.tokens)
	must(t, b.link("crd") == "crd-1.0.2" && b.link("crd.prev") == "crd-1.0.1", "links %q %q", b.link("crd"), b.link("crd.prev"))
	must(t, b.runs(gen1) == "crd-1.0.2", "runs %q", b.runs(gen1))
	// reset-failed, then the base read, then restart without waiting for the job
	calls := b.calls()[n:]
	iReset, iRestart := index(calls, "reset-failed "+gen1), index(calls, "restart --no-block "+gen1)
	must(t, iReset >= 0 && iRestart > iReset, "order reset-failed/restart wrong: %v", calls)
	must(t, b.unitState(gen1, "nrestarts") == "0", "NRestarts %q", b.unitState(gen1, "nrestarts"))
}

func TestUpgradeWithABinaryFailingItsSelftestChangesNothing(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	pid := b.unitState(gen1, "pid")
	sha2 := b.fake("1.0.2", "selftest=fail")
	r := b.install("upgrade", "1.0.2", sha2, url("1.0.2"))
	b.final(r)
	must(t, r.head() == "CRD_FAILED selftest" && r.status == 1, "tokens %v", r.tokens)
	must(t, b.link("crd") == "crd-1.0.1" && b.unitState(gen1, "pid") == pid, "something moved")
	for _, run := range b.fakeRuns() {
		must(t, run != "1.0.2 serve", "the failing binary served")
	}
}

// `crd version` must print exactly "crd <CRD_VER>" (KK-05: the crd semver, nothing of the app); another version
// and the B1a form "crd 0.1.0 app <ver>" are refused before the binary serves.
func TestUpgradeWithABinaryNamingAnotherVersionChangesNothing(t *testing.T) {
	for name, opts := range map[string][]string{"other": {"version=1.0.3"}, "app-form": {"vout=legacy"}} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			b, _ := installed(t, "1.0.1")
			sha2 := b.fake("1.0.2", opts...)
			r := b.install("upgrade", "1.0.2", sha2, url("1.0.2"))
			b.final(r)
			must(t, r.head() == "CRD_FAILED version", "tokens %v", r.tokens)
			must(t, b.link("crd") == "crd-1.0.1", "link moved")
			for _, run := range b.fakeRuns() {
				must(t, run != "1.0.2 serve", "the refused binary served")
			}
		})
	}
}

// KK-05: CRD_VER is the crd semver, so the same version with other bytes (sources changed without a new
// crd/VERSION) is possible; the pinned SHA decides, never the name.
func TestSameVersionWithOtherBytesIsReplaced(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	pid := b.unitState(gen1, "pid")
	sha2 := b.fake("1.0.1", "rebuild=2")
	r := b.install("install", "1.0.1", sha2, url("1.0.1"))
	b.final(r)
	must(t, r.head() == "CRD_UPGRADED" && r.value("CRD_VERSION") == "1.0.1", "tokens %v", r.tokens)
	must(t, b.unitState(gen1, "pid") != pid, "the old bytes still run")
	must(t, sha256File(t, filepath.Join(b.bin, "crd-1.0.1")) == sha2, "crd-1.0.1 is not the pinned binary")
	again := b.install("install", "1.0.1", sha2, url("1.0.1"))
	must(t, again.head() == "CRD_OK", "again: %v", again.tokens)
}

func TestUpgradeThatCrashesRollsBack(t *testing.T) {
	for _, mode := range []string{"crash", "crash-later"} {
		t.Run(mode, func(t *testing.T) {
			t.Parallel()
			b, _ := installed(t, "1.0.1")
			sha2 := b.fake("1.0.2")
			r := b.install("upgrade", "1.0.2", sha2, url("1.0.2"))
			must(t, r.head() == "CRD_UPGRADED", "tokens %v", r.tokens)
			sha3 := b.fake("1.0.3", "serve="+mode)
			r = b.install("upgrade", "1.0.3", sha3, url("1.0.3"))
			b.final(r)
			must(t, strings.HasPrefix(r.head(), "CRD_ROLLED_BACK ") && r.status == 1, "tokens %v", r.tokens)
			must(t, r.value("CRD_VERSION") == "1.0.2" && r.value("CRD_ACTIVE") == "1", "report %v", r.tokens)
			must(t, b.link("crd") == "crd-1.0.2" && b.link("crd.prev") == "crd-1.0.1", "links %q %q", b.link("crd"), b.link("crd.prev"))
			must(t, b.runs(gen1) == "crd-1.0.2", "runs %q", b.runs(gen1))
		})
	}
}

// A crash loop is ActiveState=failed (systemd 252 reports Result=exit-code, never start-limit-hit). Here the unit
// sits failed at its start limit and the reset-failed before the upgrade's restart fails once, so the restart is
// refused: NRestarts never grows and only ActiveState=failed tells the installer at once (else it waits out 15 s).
func TestCrashLoopIsSeenAsFailedNotByItsResult(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	if pid, err := strconv.Atoi(b.unitState(gen1, "pid")); err == nil && pid > 0 {
		testenv.Signal(t, pid, syscall.SIGKILL)
		for i := 0; i < 200 && alive(pid); i++ {
			time.Sleep(10 * time.Millisecond)
		}
	}
	now := strconv.FormatInt(time.Now().Unix(), 10)
	b.writeFile("../st/u/"+gen1+"/starts", strings.Repeat(now+"\n", 10), 0o600)
	b.writeFile("../st/u/"+gen1+"/active", "failed\n", 0o600)
	b.writeFile("../st/u/"+gen1+"/result", "exit-code\n", 0o600)
	b.writeFile("../st/u/"+gen1+"/pid", "0\n", 0o600)
	b.writeFile("../st/reset-fails-once", "", 0o600)
	sha2 := b.fake("1.0.2")
	start := time.Now()
	r := b.install("upgrade", "1.0.2", sha2, url("1.0.2"))
	b.final(r)
	must(t, r.head() == "CRD_ROLLED_BACK failed", "tokens %v", r.tokens)
	must(t, time.Since(start) < 12*time.Second, "took %v: the failed state was not seen", time.Since(start))
	must(t, b.runs(gen1) == "crd-1.0.1" && b.link("crd") == "crd-1.0.1", "runs %q link %q", b.runs(gen1), b.link("crd"))
}

// The running version comes from /proc/<MainPID>/exe, never from the crd link: with crd moved to 1.0.2 by hand
// (as a cut after the swap leaves it, here without a transaction) while 1.0.1 still runs, installing 1.0.2 must
// restart the unit, not report it as running.
func TestRunningVersionIsReadFromProcNotTheLink(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	pid := b.unitState(gen1, "pid")
	data := fakeBytes(t, "1.0.2")
	b.writeFile(".claude-remote/crd/bin/crd-1.0.2", string(data), 0o755)
	sha := sha256File(t, filepath.Join(b.bin, "crd-1.0.2"))
	tmp := filepath.Join(b.home, "newlink")
	testenv.SafeSymlink(t, filepath.Join(b.bin, "crd-1.0.2"), tmp)
	must(t, os.Rename(tmp, filepath.Join(b.bin, "crd")) == nil, "rename")
	must(t, b.runs(gen1) == "crd-1.0.1", "setup: runs %q", b.runs(gen1))
	r := b.install("install", "1.0.2", sha, url("1.0.2"))
	b.final(r)
	must(t, r.head() == "CRD_OK" || r.head() == "CRD_UPGRADED", "tokens %v", r.tokens)
	must(t, b.runs(gen1) == "crd-1.0.2" && b.unitState(gen1, "pid") != pid, "still runs %q (pid %s)", b.runs(gen1), pid)
	must(t, r.value("CRD_VERSION") == "1.0.2", "reported %q", r.value("CRD_VERSION"))
}

func TestNewerInstalledVersionIsNotReplaced(t *testing.T) {
	for _, c := range []struct{ have, want, head string }{
		{"1.0.10", "1.0.9", "CRD_NEWER"},
		{"1.10.0", "1.9.0", "CRD_NEWER"},
		{"2.0.0", "1.99.99", "CRD_NEWER"},
		{"1.0.9", "1.0.10", "CRD_UPGRADED"},
		{"1.9.0", "1.10.0", "CRD_UPGRADED"},
		{"1.0.1", "1.0.1", "CRD_OK"},
	} {
		t.Run(c.have+"_"+c.want, func(t *testing.T) {
			t.Parallel()
			b, _ := installed(t, c.have)
			sha := b.fake(c.want)
			r := b.install("install", c.want, sha, url(c.want))
			b.final(r)
			must(t, r.head() == c.head, "%s over %s: tokens %v", c.want, c.have, r.tokens)
			if c.head == "CRD_NEWER" {
				must(t, b.link("crd") == "crd-"+c.have && len(b.lines(filepath.Join(b.state, "curl-calls"))) == 1,
					"NEWER fetched or moved something")
			}
		})
	}
}

func TestExplicitRollbackGoesToPrevOnly(t *testing.T) {
	t.Parallel()
	b, sha1 := installed(t, "1.0.1")
	sha2 := b.fake("1.0.2")
	must(t, b.install("upgrade", "1.0.2", sha2, url("1.0.2")).head() == "CRD_UPGRADED", "upgrade")
	r := b.install("rollback", "1.0.3", "", "")
	must(t, r.head() == "CRD_FAILED no-prev", "rollback to a version that is not crd.prev: %v", r.tokens)
	r = b.install("rollback", "1.0.1", sha1, "")
	b.final(r)
	must(t, r.head() == "CRD_UPGRADED" && r.value("CRD_VERSION") == "1.0.1", "tokens %v", r.tokens)
	must(t, b.link("crd") == "crd-1.0.1" && b.link("crd.prev") == "crd-1.0.2", "links %q %q", b.link("crd"), b.link("crd.prev"))
	must(t, b.runs(gen1) == "crd-1.0.1", "runs %q", b.runs(gen1))
	// an install of the lower version is refused: only rollback goes down
	b2, _ := installed(t, "1.0.2")
	sha := b2.fake("1.0.1")
	must(t, b2.install("install", "1.0.1", sha, url("1.0.1")).head() == "CRD_NEWER", "downgrade by install")
	must(t, b2.install("rollback", "", "", "").head() == "CRD_FAILED no-prev", "rollback without crd.prev")
}

// variant returns the installer with another unit template (a changed Nice= line) and that template.
func variant(t *testing.T, script, nice string) (string, string) {
	t.Helper()
	tmpl, err := os.ReadFile(templatePath())
	must(t, err == nil, "%v", err)
	nt := strings.Replace(string(tmpl), "Nice=5\n", "Nice="+nice+"\n", 1)
	must(t, nt != string(tmpl), "template has no Nice=5")
	s := strings.Replace(script, string(tmpl), nt, 1)
	must(t, s != script, "the script does not carry the template")
	return s, nt
}

func TestChangedTemplateGoesToTheNextGeneration(t *testing.T) {
	t.Parallel()
	b, sha := installed(t, "1.0.1")
	orig := b.script
	gen1Bytes := b.readFile(".config/systemd/user/" + gen1)
	var tmpl2 string
	b.script, tmpl2 = variant(t, orig, "6")
	n := len(b.calls())
	r := b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	gen2 := "claude-remote-crd-2.service"
	must(t, r.has("CRD_UNIT_NEW "+gen2) && r.head() == "CRD_OK" && r.value("CRD_UNIT") == gen2, "tokens %v", r.tokens)
	must(t, b.readFile(".config/systemd/user/"+gen1) == gen1Bytes, "generation 1 file changed in place")
	must(t, b.readFile(".config/systemd/user/"+gen2) == tmpl2, "generation 2 file is not the new template")
	w := b.wants()
	must(t, len(w) == 1 && w[gen2] == filepath.Join(b.unitDir(), gen2), "wants %v", w)
	must(t, b.runs(gen2) == "crd-1.0.1" && b.runs(gen1) == "", "runs gen1 %q gen2 %q", b.runs(gen1), b.runs(gen2))
	calls := b.calls()[n:]
	iStop, iStart := index(calls, "stop "+gen1), index(calls, "restart --no-block "+gen2)
	must(t, iStop >= 0 && iStart > iStop, "generation switch must stop the old unit before starting the new: %v", calls)
	must(t, b.unitState(gen2, "nrestarts") == "0", "generation 2 restarted (lock): %q", b.unitState(gen2, "nrestarts"))

	// the same template again: nothing new
	r = b.install("install", "1.0.1", sha, url("1.0.1"))
	must(t, r.head() == "CRD_OK" && !strings.Contains(strings.Join(r.tokens, " "), "CRD_UNIT_NEW"), "tokens %v", r.tokens)
	// a third template: generation 3
	var tmpl3 string
	b.script, tmpl3 = variant(t, orig, "7")
	r = b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	gen3 := "claude-remote-crd-3.service"
	must(t, r.has("CRD_UNIT_NEW "+gen3) && b.readFile(".config/systemd/user/"+gen3) == tmpl3, "tokens %v", r.tokens)
	must(t, b.runs(gen3) == "crd-1.0.1" && b.runs(gen2) == "", "gen3 not running alone")
	w = b.wants()
	must(t, len(w) == 1 && w[gen3] != "", "wants %v", w)
}

func TestForeignGenerationFileIsNeverOverwritten(t *testing.T) {
	t.Parallel()
	b, sha := installed(t, "1.0.1")
	foreign := "[Unit]\nDescription=not ours\n"
	b.writeFile(".config/systemd/user/claude-remote-crd-2.service", foreign, 0o644)
	b.script, _ = variant(t, b.script, "6")
	r := b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	must(t, r.has("CRD_UNIT_NEW claude-remote-crd-3.service"), "tokens %v", r.tokens)
	must(t, b.readFile(".config/systemd/user/claude-remote-crd-2.service") == foreign, "foreign file overwritten")
}

func TestChangedLoadedUnitFileIsNeedsReload(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	b.writeFile(".config/systemd/user/"+gen1, b.readFile(".config/systemd/user/"+gen1)+"# changed\n", 0o644)
	sha2 := b.fake("1.0.2")
	n := len(b.calls())
	r := b.install("upgrade", "1.0.2", sha2, url("1.0.2"))
	b.final(r)
	must(t, r.head() == "CRD_FAILED needs-reload", "tokens %v", r.tokens)
	for _, c := range b.calls()[n:] {
		f := strings.Fields(c)
		must(t, len(f) > 1 && f[1] != "start" && f[1] != "restart", "started despite NeedDaemonReload: %q", c)
	}
}

func TestRemoveThenInstallAgain(t *testing.T) {
	t.Parallel()
	b, sha := installed(t, "1.0.1")
	unitBefore := b.tree()[".config/systemd/user/"+gen1]
	r := b.install("remove", "", "", "")
	b.final(r)
	must(t, r.head() == "CRD_OK" && r.value("CRD_ACTIVE") == "0", "tokens %v", r.tokens)
	must(t, len(b.wants()) == 0, "wants left: %v", b.wants())
	must(t, b.unitState(gen1, "active") == "inactive", "still %q", b.unitState(gen1, "active"))
	must(t, exists(filepath.Join(b.unitDir(), gen1)) && exists(filepath.Join(b.bin, "crd-1.0.1")), "remove deleted the unit or the binary")
	r = b.install("upgrade", "1.0.1", sha, url("1.0.1"))
	must(t, r.head() == "CRD_FAILED not-installed", "upgrade after remove: %v", r.tokens)
	r = b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	must(t, r.head() == "CRD_INSTALLED" && b.runs(gen1) == "crd-1.0.1", "tokens %v", r.tokens)
	must(t, b.tree()[".config/systemd/user/"+gen1] == unitBefore, "unit file rewritten")
	must(t, len(b.wants()) == 1, "wants %v", b.wants())
}

// The network entry is opened by the owner alone: no mode creates crd-net.on, and remove takes it away, so that a later
// install does not open the port by itself. What was paired stays.
func TestRemoveClosesTheNetworkEntry(t *testing.T) {
	t.Parallel()
	b, sha := installed(t, "1.0.1")
	const on, devices = ".claude-remote/crd-net.on", ".claude-remote/crd/net/devices"
	must(t, !exists(filepath.Join(b.home, on)), "install made crd-net.on")
	b.writeFile(on, "crd-net 1 127.0.0.1:1\n", 0o600)
	b.writeFile(devices, "# none\n", 0o600)
	must(t, b.install("upgrade", "1.0.1", sha, url("1.0.1")).head() != "", "upgrade")
	must(t, b.readFile(on) != "", "an upgrade took crd-net.on away")
	r := b.install("remove", "", "", "")
	b.final(r)
	must(t, r.head() == "CRD_OK" && !exists(filepath.Join(b.home, on)), "tokens %v, crd-net.on left: %v", r.tokens, exists(filepath.Join(b.home, on)))
	must(t, exists(filepath.Join(b.home, devices)), "remove took the paired devices away")
	r = b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	must(t, r.head() == "CRD_INSTALLED" && !exists(filepath.Join(b.home, on)), "the entry is open after a new install: %v", r.tokens)
}

func TestRemoveStopsEveryGeneration(t *testing.T) {
	t.Parallel()
	b, sha := installed(t, "1.0.1")
	b.script, _ = variant(t, b.script, "6")
	must(t, b.install("install", "1.0.1", sha, url("1.0.1")).has("CRD_UNIT_NEW claude-remote-crd-2.service"), "gen2")
	// someone started generation 1 again by hand: remove stops both
	b.guard()
	// the double by its absolute path: a bare name would be looked up on the test process's PATH
	cmd := testenv.Command(t, b.env(), filepath.Join(b.shims, "systemctl"), "--user", "start", gen1)
	must(t, cmd.Run() == nil, "start gen1")
	r := b.install("remove", "", "", "")
	b.final(r)
	must(t, b.unitState(gen1, "active") == "inactive" && b.unitState("claude-remote-crd-2.service", "active") == "inactive",
		"left running: %q %q", b.unitState(gen1, "active"), b.unitState("claude-remote-crd-2.service", "active"))
}

func TestWrongSHAAndCutDownloadsRunNothing(t *testing.T) {
	for _, c := range []struct{ name, mode, sha, head string }{
		{"wrong-sha", "ok", strings.Repeat("ab", 32), "CRD_FAILED sha"},
		{"cut-transfer", "short", "", "CRD_FAILED download"},
		{"cut-file", "short0", "", "CRD_FAILED sha"},
		{"http-error", "fail", "", "CRD_FAILED download"},
	} {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()
			b, _ := installed(t, "1.0.1")
			sha := b.fake("1.0.2")
			if c.sha != "" {
				sha = c.sha
			}
			b.writeFile("../srv/mode", c.mode, 0o600)
			before := b.tree()
			r := b.install("upgrade", "1.0.2", sha, url("1.0.2"))
			b.final(r)
			must(t, r.head() == c.head, "tokens %v", r.tokens)
			d := diffTrees(before, b.tree())
			for _, x := range d {
				must(t, strings.HasPrefix(x, ".claude-remote/crd/install.last"), "tree changed: %v", d)
			}
			for _, run := range b.fakeRuns() {
				must(t, !strings.HasPrefix(run, "1.0.2 "), "the unverified binary ran: %v", b.fakeRuns())
			}
		})
	}
}

func TestUploadedBinary(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	data := fakeBytes(t, "1.0.2")
	sha := b.fake("1.0.2")
	up := ".claude-remote/crd/bin/.upload-1.0.2"
	r := b.install("upgrade", "1.0.2", sha, "upload")
	must(t, r.head() == "CRD_FAILED upload", "missing upload: %v", r.tokens)
	// a symlink is refused even when it points at the right bytes
	b.writeFile("elsewhere", string(data), 0o600)
	testenv.SafeSymlink(t, filepath.Join(b.home, "elsewhere"), filepath.Join(b.home, up))
	r = b.install("upgrade", "1.0.2", sha, "upload")
	must(t, r.head() == "CRD_FAILED upload", "symlinked upload: %v", r.tokens)
	must(t, testenv.SafeRemoveAll(filepath.Join(b.home, up)) == nil, "rm")
	b.writeFile(up, string(data), 0o600)
	r = b.install("upgrade", "1.0.2", sha, "upload")
	b.final(r)
	must(t, r.head() == "CRD_UPGRADED" && b.runs(gen1) == "crd-1.0.2", "tokens %v", r.tokens)
	must(t, !exists(filepath.Join(b.home, up)), "upload left behind")
	must(t, len(b.lines(filepath.Join(b.state, "curl-calls"))) == 1, "upload used curl")
}

func TestHostileArgumentsRunNothing(t *testing.T) {
	sha := strings.Repeat("0", 64)
	long := strings.Repeat("1", 10*1024)
	for name, first := range map[string]string{
		"subst-ver":    line("install", "$(touch x)", sha, "upload"),
		"subst-sha":    line("install", "1.0.1", "$(touch x)", "upload"),
		"subst-src":    line("install", "1.0.1", sha, "https://h/$(touch x)"),
		"quote":        line("install", "1.0.1'", sha, "upload"),
		"dotdot-ver":   line("install", "../..", sha, "upload"),
		"dotdot-ver2":  line("install", "1.0.1/../../x", sha, "upload"),
		"empty-ver":    line("install", "", sha, "upload"),
		"empty-mode":   line("", "1.0.1", sha, "upload"),
		"long-ver":     line("install", long, sha, "upload"),
		"long-sha":     line("install", "1.0.1", long, "upload"),
		"long-src":     line("install", "1.0.1", sha, "https://h/"+long),
		"upper-sha":    line("install", "1.0.1", strings.ToUpper(strings.Repeat("ab", 32)), "upload"),
		"http":         line("install", "1.0.1", sha, "http://h/crd"),
		"newline-ver":  line("install", "1.0.1\n2.0.0", sha, "upload"),
		"leading-zero": line("install", "1.0.01", sha, "upload"),
		"mode":         line("reinstall", "1.0.1", sha, "upload"),
		"status-junk":  line("status", "x", "", ""),
		"no-line":      "",
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			b := newBox(t)
			before := b.tree()
			r := b.runLine(first)
			must(t, r.head() == "CRD_FAILED args" && r.marker && r.status == 1, "tokens %v out %q", r.tokens, r.out)
			must(t, len(b.calls()) == 0 && len(b.lines(filepath.Join(b.state, "curl-calls"))) == 0, "something was called")
			d := diffTrees(before, b.tree())
			must(t, len(d) == 0, "tree changed: %v", d)
			must(t, !exists(filepath.Join(b.home, "x")), "the substitution ran")
		})
	}
}

func TestCutStdinRunsNothingAndHasNoMarker(t *testing.T) {
	t.Parallel()
	b := newBox(t)
	sha := b.fake("1.0.1")
	before := b.tree()
	body := line("install", "1.0.1", sha, url("1.0.1")) + "\n" + b.script
	r := b.runStdin(body[:len(body)/2])
	must(t, !r.marker && r.exit == 97 && strings.Contains(r.out, "__CR_TRUNCATED__"), "out %q exit %d", r.out, r.exit)
	must(t, len(b.calls()) == 0 && len(diffTrees(before, b.tree())) == 0, "something ran")
}

func TestStatusReportsTheLastResultAndKeepsIt(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	sha2 := b.fake("1.0.2")
	must(t, b.install("upgrade", "1.0.2", sha2, url("1.0.2")).head() == "CRD_UPGRADED", "upgrade")
	last := b.readFile(".claude-remote/crd/install.last")
	r := b.install("status", "", "", "")
	b.final(r)
	must(t, r.head() == "CRD_OK" && r.has("CRD_LAST CRD_UPGRADED") && r.value("CRD_VERSION") == "1.0.2", "tokens %v", r.tokens)
	must(t, b.readFile(".claude-remote/crd/install.last") == last, "status overwrote install.last")
}

// status where no run ever took the lock creates nothing, not even the lock or the bin directory.
func TestStatusOnAFreshBoxCreatesNothing(t *testing.T) {
	t.Parallel()
	b := newBox(t)
	before := b.tree()
	r := b.install("status", "", "", "")
	b.final(r)
	must(t, r.head() == "CRD_OK" && r.value("CRD_ACTIVE") == "0" && r.value("CRD_VERSION") == "" && !r.prefixed("CRD_PENDING"),
		"tokens %v", r.tokens)
	d := diffTrees(before, b.tree())
	must(t, len(d) == 0, "status changed HOME: %v", d)
}

// Dodatek 4 bod 11 (K8, advB I1): status after a remove, with the lock there and bin/ gone, creates nothing either
// (it took the lock through mkdir -p bin before) and still reports.
func TestStatusWithTheLockButNoBinCreatesNothing(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	must(t, b.install("remove", "", "", "").head() == "CRD_OK", "remove")
	must(t, testenv.SafeRemoveAll(b.bin) == nil, "rm bin")
	before := b.tree()
	r := b.install("status", "", "", "")
	b.final(r)
	must(t, r.head() == "CRD_OK" && r.value("CRD_ACTIVE") == "0" && r.value("CRD_VERSION") == "", "tokens %v", r.tokens)
	d := diffTrees(before, b.tree())
	must(t, len(d) == 0, "status changed HOME: %v", d)
}

// Dodatek 4 bod 12 (advB I2): an install.lock that is no regular file ends a run with CRD_FAILED fs at once (a FIFO
// blocked the open itself, before flock's timeout); status, which takes the lock only when it is a regular file,
// still reports. Nothing is called or changed.
func TestLockThatIsNoRegularFileFailsFast(t *testing.T) {
	for name, mk := range map[string]func(p string) error{
		"fifo": func(p string) error { return syscall.Mkfifo(p, 0o600) },
		"dir":  func(p string) error { return os.Mkdir(p, 0o700) },
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			b, sha := installed(t, "1.0.1")
			lk := filepath.Join(b.home, ".claude-remote", "crd", "install.lock")
			must(t, testenv.SafeRemoveAll(lk) == nil && mk(lk) == nil, "replace the lock")
			before := b.tree()
			n := len(b.calls())
			r := b.installWithin(20*time.Second, lk, "upgrade", "1.0.1", sha, url("1.0.1"))
			must(t, strings.Join(r.tokens, " ") == "CRD_FAILED fs CRD_END" && r.marker && r.status == 1, "tokens %v", r.tokens)
			must(t, len(b.calls()) == n, "systemctl called: %v", b.calls()[n:])
			must(t, len(diffTrees(before, b.tree())) == 0, "the run changed HOME: %v", diffTrees(before, b.tree()))
			st := b.installWithin(20*time.Second, lk, "status", "", "", "")
			must(t, st.head() == "CRD_OK" && st.value("CRD_VERSION") == "1.0.1", "status %v", st.tokens)
		})
	}
}

func TestAtMostThreeBinariesAndNeverTheOnesInUse(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	for _, v := range []string{"1.0.2", "1.0.3", "1.0.4", "1.0.5"} {
		sha := b.fake(v)
		r := b.install("upgrade", v, sha, url(v))
		must(t, r.head() == "CRD_UPGRADED", "%s: %v", v, r.tokens)
	}
	ents, _ := os.ReadDir(b.bin)
	var bins []string
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), "crd-") {
			bins = append(bins, e.Name())
		}
	}
	must(t, len(bins) <= 3, "binaries %v", bins)
	for _, l := range []string{"crd", "crd.prev"} {
		must(t, exists(filepath.Join(b.bin, b.link(l))), "%s points at a deleted binary", l)
	}
	// a rollback to crd.prev then an upgrade keeps what runs
	must(t, b.install("rollback", "", "", "").head() == "CRD_UPGRADED", "rollback")
	sha := b.fake("1.0.6")
	must(t, b.install("upgrade", "1.0.6", sha, url("1.0.6")).head() == "CRD_UPGRADED", "1.0.6")
	must(t, exists(filepath.Join(b.bin, b.runs(gen1))), "running binary deleted")
}

// Binaries newer than crd and crd.prev (here three that failed their selftest) never push the crd.prev target out:
// the way back stays installed whatever else lies in bin/.
func TestPruneKeepsTheWayBackBehindNewerBinaries(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	sha2 := b.fake("1.0.2")
	must(t, b.install("upgrade", "1.0.2", sha2, url("1.0.2")).head() == "CRD_UPGRADED", "1.0.2")
	for _, v := range []string{"1.0.7", "1.0.8", "1.0.9"} {
		sha := b.fake(v, "selftest=fail")
		r := b.install("upgrade", v, sha, url(v))
		must(t, r.head() == "CRD_FAILED selftest", "%s: %v", v, r.tokens)
	}
	r := b.install("install", "1.0.2", sha2, url("1.0.2"))
	must(t, r.head() == "CRD_OK", "tokens %v", r.tokens)
	must(t, b.link("crd") == "crd-1.0.2" && b.link("crd.prev") == "crd-1.0.1", "links %q %q", b.link("crd"), b.link("crd.prev"))
	for _, l := range []string{"crd", "crd.prev"} {
		must(t, exists(filepath.Join(b.bin, b.link(l))), "%s points at a deleted binary", l)
	}
	must(t, b.install("rollback", "", "", "").head() == "CRD_UPGRADED" && b.runs(gen1) == "crd-1.0.1", "rollback")
}

func TestWantsEntryPointingElsewhereIsReplaced(t *testing.T) {
	t.Parallel()
	b := newBox(t)
	b.writeFile("elsewhere/"+gen1, "[Unit]\n", 0o644)
	must(t, os.MkdirAll(b.wantsDir(), 0o700) == nil, "mkdir")
	testenv.SafeSymlink(t, filepath.Join(b.home, "elsewhere", gen1), filepath.Join(b.wantsDir(), gen1))
	sha := b.fake("1.0.1")
	// the entry names our unit: this is an installed (if odd) unit, upgrade proceeds and repairs the entry
	r := b.install("install", "1.0.1", sha, url("1.0.1"))
	b.final(r)
	must(t, r.has("CRD_INSTALLED") || r.has("CRD_UPGRADED") || r.head() == "CRD_OK", "tokens %v", r.tokens)
	w := b.wants()
	must(t, len(w) == 1 && w[gen1] == filepath.Join(b.unitDir(), gen1), "wants %v", w)
	must(t, b.readFile("elsewhere/"+gen1) == "[Unit]\n", "the other file changed")
	must(t, b.runs(gen1) == "crd-1.0.1", "runs %q", b.runs(gen1))
}

func TestLockedInstallFailsFastAndChangesNothing(t *testing.T) {
	t.Parallel()
	b, sha := installed(t, "1.0.1")
	f, err := os.OpenFile(filepath.Join(b.home, ".claude-remote", "crd", "install.lock"), os.O_RDWR, 0)
	must(t, err == nil, "%v", err)
	defer f.Close()
	must(t, syscall.Flock(int(f.Fd()), syscall.LOCK_EX) == nil, "flock")
	before := b.tree()
	n := len(b.calls())
	start := time.Now()
	r := b.install("install", "1.0.1", sha, url("1.0.1"))
	el := time.Since(start)
	must(t, r.head() == "CRD_FAILED locked" && r.marker, "tokens %v", r.tokens)
	must(t, el < 15*time.Second, "took %v", el)
	must(t, len(b.calls()) == n && len(diffTrees(before, b.tree())) == 0, "a locked run touched something")
}

func TestTwoInstallsAtOnceEndConsistent(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	sha2 := b.fake("1.0.2")
	b.writeFile("../srv/delay", "1", 0o600)
	res := make(chan result, 2)
	for i := 0; i < 2; i++ {
		go func() { res <- b.install("upgrade", "1.0.2", sha2, url("1.0.2")) }()
	}
	r1, r2 := <-res, <-res
	heads := r1.head() + " / " + r2.head()
	okHeads := map[string]bool{"CRD_UPGRADED / CRD_FAILED locked": true, "CRD_FAILED locked / CRD_UPGRADED": true,
		"CRD_UPGRADED / CRD_OK": true, "CRD_OK / CRD_UPGRADED": true}
	must(t, okHeads[heads], "heads %s", heads)
	must(t, b.link("crd") == "crd-1.0.2" && b.runs(gen1) == "crd-1.0.2" && len(b.temps()) == 0, "state after two runs: %q %v", b.runs(gen1), b.temps())
}

// KH-7: a runtime directory the environment sets is kept; only a missing one becomes /run/user/<uid>.
func TestRuntimeDirIsFilledInOnlyWhenMissing(t *testing.T) {
	t.Run("set", func(t *testing.T) {
		t.Parallel()
		b, _ := installed(t, "1.0.1")
		must(t, strings.TrimSpace(b.readFile("../st/xdg")) == b.xdg(), "XDG_RUNTIME_DIR %q, want %q", b.readFile("../st/xdg"), b.xdg())
	})
	t.Run("missing", func(t *testing.T) {
		t.Parallel()
		b := newBox(t)
		b.unguarded = true // /run/user/<uid> is outside every test root, so the guard would stop this run
		b.writeFile("../shims/id", "#!/bin/sh\n[ \"$1\" = -u ] && { echo 4242; exit 0; }\nexec /usr/bin/id \"$@\"\n", 0o700)
		b.extraEnv = []string{"XDG_RUNTIME_DIR="}
		sha := b.fake("1.0.1")
		r := b.install("install", "1.0.1", sha, url("1.0.1"))
		must(t, r.head() == "CRD_INSTALLED", "tokens %v", r.tokens)
		must(t, strings.TrimSpace(b.readFile("../st/xdg")) == "/run/user/4242", "XDG_RUNTIME_DIR %q", b.readFile("../st/xdg"))
	})
	// dodatek 4 bod 27 (I5): not in the environment at all (above it is set but empty, which is exported already):
	// the filled-in value must be exported, or systemctl runs without it
	t.Run("unset", func(t *testing.T) {
		t.Parallel()
		b := newBox(t)
		b.unguarded = true
		b.writeFile("../shims/id", "#!/bin/sh\n[ \"$1\" = -u ] && { echo 4242; exit 0; }\nexec /usr/bin/id \"$@\"\n", 0o700)
		b.writeFile("../shims/bash-unset-xdg", "#!/bin/sh\nunset XDG_RUNTIME_DIR\nexec bash \"$@\"\n", 0o700)
		b.shell = filepath.Join(b.shims, "bash-unset-xdg")
		sha := b.fake("1.0.1")
		r := b.install("install", "1.0.1", sha, url("1.0.1"))
		must(t, r.head() == "CRD_INSTALLED", "tokens %v", r.tokens)
		must(t, strings.TrimSpace(b.readFile("../st/xdg")) == "/run/user/4242", "XDG_RUNTIME_DIR %q", b.readFile("../st/xdg"))
	})
}

// KH-7: with CRD_TEST_ROOT set, a systemctl or a runtime directory outside it ends the run with CRD_FAILED
// test-guard before anything is called or written (the double still records any call, so a broken guard shows).
func TestTestGuardStopsBeforeAnything(t *testing.T) {
	cases := map[string]func(b *box){
		"runtime-dir-outside": func(b *box) { b.extraEnv = []string{"XDG_RUNTIME_DIR=" + filepath.Dir(b.root.Dir)} },
		"runtime-dir-empty":   func(b *box) { b.extraEnv = []string{"XDG_RUNTIME_DIR="} },
		"runtime-dir-missing": func(b *box) { b.extraEnv = []string{"XDG_RUNTIME_DIR=" + filepath.Join(b.root.Dir, "nope")} },
		"systemctl-outside": func(b *box) {
			sub := filepath.Join(b.root.Dir, "sub")
			must(b.t, os.Mkdir(sub, 0o700) == nil, "mkdir")
			b.extraEnv = []string{"CRD_TEST_ROOT=" + sub, "XDG_RUNTIME_DIR=" + sub}
		},
		"systemctl-symlink": func(b *box) {
			p := filepath.Join(b.shims, "systemctl")
			must(b.t, os.Rename(p, p+".real") == nil, "rename")
			testenv.SafeSymlink(b.t, p+".real", p)
		},
		"root-relative": func(b *box) { b.extraEnv = []string{"CRD_TEST_ROOT=xdg"} },
		"root-slash":    func(b *box) { b.extraEnv = []string{"CRD_TEST_ROOT=/"} },
		"root-empty":    func(b *box) { b.extraEnv = []string{"CRD_TEST_ROOT="} },
	}
	for name, set := range cases {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			b := newBox(t)
			sha := b.fake("1.0.1")
			set(b)
			r := b.install("install", "1.0.1", sha, url("1.0.1"))
			must(t, strings.Join(r.tokens, " ") == "CRD_FAILED test-guard CRD_END" && r.marker && r.status == 1, "tokens %v", r.tokens)
			must(t, len(b.calls()) == 0, "systemctl called: %v", b.calls())
			must(t, !exists(filepath.Join(b.home, ".claude-remote")) && !exists(b.unitDir()), "the run wrote: %v", b.tree())
			must(t, !exists(filepath.Join(b.state, "xdg")), "the double ran")
		})
	}
}

// KH-7: the body runs from an eval in other shells too (the lines before the bash part are POSIX); zsh only when
// the machine has it.
func TestBodyRunsFromEvalInOtherShells(t *testing.T) {
	shells := []string{"dash"}
	if p, err := lookPath("zsh"); err == nil {
		shells = append(shells, p)
	} else {
		t.Logf("no zsh on this machine: checked %v only", shells)
	}
	for _, sh := range shells {
		t.Run(filepath.Base(sh), func(t *testing.T) {
			t.Parallel()
			b := newBox(t)
			p, err := lookPath(sh)
			if err != nil {
				t.Fatalf("%s: %v", sh, err)
			}
			b.shell = p
			sha := b.fake("1.0.1")
			r := b.install("install", "1.0.1", sha, url("1.0.1"))
			b.final(r)
			must(t, r.head() == "CRD_INSTALLED" && b.runs(gen1) == "crd-1.0.1", "tokens %v", r.tokens)
			st := b.install("status", "", "", "")
			must(t, st.head() == "CRD_OK" && st.value("CRD_VERSION") == "1.0.1", "status %v", st.tokens)
		})
	}
}

func sha256File(t *testing.T, p string) string {
	t.Helper()
	data, err := os.ReadFile(p)
	must(t, err == nil, "%v", err)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// lookPath finds a program in /usr/bin or /bin (the PATH the installer runs with after the doubles).
func lookPath(name string) (string, error) {
	if filepath.IsAbs(name) {
		return name, nil
	}
	for _, d := range []string{"/usr/bin", "/bin"} {
		p := filepath.Join(d, name)
		if st, err := os.Stat(p); err == nil && !st.IsDir() && st.Mode()&0o111 != 0 {
			return p, nil
		}
	}
	return "", os.ErrNotExist
}

func index(list []string, sub string) int {
	for i, s := range list {
		if strings.Contains(s, sub) {
			return i
		}
	}
	return -1
}

func exists(p string) bool {
	_, err := os.Lstat(p)
	return err == nil
}
