package installtest

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// The installer can be cut off anywhere (the exec dies with the box's connection only if something kills it: the
// body ignores SIGPIPE and SIGHUP). These tests kill its whole process group at every traced call (systemctl,
// curl, ln, mv) of a reference run, then run status (it must only read and name a transaction left behind), then
// run it again and require the end state of an uninterrupted run.

var interruptSlots = make(chan struct{}, 6)

type interruptCase struct {
	name  string
	prep  func(t *testing.T) (*box, func() result) // a box ready for the step, and the step itself
	check func(t *testing.T, b *box, r result)     // the end state after the second, uninterrupted run
}

func upgradeCase() interruptCase {
	return interruptCase{
		name: "upgrade",
		prep: func(t *testing.T) (*box, func() result) {
			b, _ := installed(t, "1.0.1")
			sha := b.fake("1.0.2")
			return b, func() result { return b.install("upgrade", "1.0.2", sha, url("1.0.2")) }
		},
		check: func(t *testing.T, b *box, r result) {
			must(t, r.head() == "CRD_UPGRADED" || r.head() == "CRD_OK", "tokens %v", r.tokens)
			must(t, b.link("crd") == "crd-1.0.2" && b.link("crd.prev") == "crd-1.0.1", "links %q %q", b.link("crd"), b.link("crd.prev"))
			must(t, b.runs(gen1) == "crd-1.0.2", "runs %q", b.runs(gen1))
			must(t, len(b.wants()) == 1 && b.wants()[gen1] != "", "wants %v", b.wants())
		},
	}
}

func firstInstallCase() interruptCase {
	return interruptCase{
		name: "first-install",
		prep: func(t *testing.T) (*box, func() result) {
			b := newBox(t)
			sha := b.fake("1.0.1")
			return b, func() result { return b.install("install", "1.0.1", sha, url("1.0.1")) }
		},
		check: func(t *testing.T, b *box, r result) {
			must(t, r.head() == "CRD_INSTALLED" || r.head() == "CRD_OK", "tokens %v", r.tokens)
			must(t, b.link("crd") == "crd-1.0.1" && b.runs(gen1) == "crd-1.0.1", "link %q runs %q", b.link("crd"), b.runs(gen1))
			must(t, len(b.wants()) == 1 && b.wants()[gen1] != "", "wants %v", b.wants())
		},
	}
}

func generationCase() interruptCase {
	return interruptCase{
		name: "generation",
		prep: func(t *testing.T) (*box, func() result) {
			b, sha := installed(t, "1.0.1")
			b.script, _ = variant(t, b.script, "6")
			return b, func() result { return b.install("install", "1.0.1", sha, url("1.0.1")) }
		},
		check: func(t *testing.T, b *box, r result) {
			gen2 := "claude-remote-crd-2.service"
			must(t, r.head() == "CRD_OK", "tokens %v", r.tokens)
			must(t, b.runs(gen2) == "crd-1.0.1" && b.runs(gen1) == "", "runs gen1 %q gen2 %q", b.runs(gen1), b.runs(gen2))
			w := b.wants()
			must(t, len(w) == 1 && w[gen2] != "", "wants %v", w)
		},
	}
}

// traceOn numbers the calls of the next runs; killAt > 0 kills the installer at that call.
func (b *box) traceOn(killAt, hupAt int) {
	b.t.Helper()
	for _, n := range []string{"n", "log", "signalled", "kill-at", "hup-at"} {
		_ = os.WriteFile(filepath.Join(b.trace, n), nil, 0o600)
	}
	if killAt > 0 {
		_ = os.WriteFile(filepath.Join(b.trace, "kill-at"), []byte(strconv.Itoa(killAt)), 0o600)
	}
	if hupAt > 0 {
		_ = os.WriteFile(filepath.Join(b.trace, "hup-at"), []byte(strconv.Itoa(hupAt)), 0o600)
	}
	if err := os.WriteFile(filepath.Join(b.trace, "on"), nil, 0o600); err != nil {
		b.t.Fatal(err)
	}
}

func (b *box) traceOff() {
	b.t.Helper()
	if err := testenv.SafeRemoveAll(filepath.Join(b.trace, "on")); err != nil {
		b.t.Fatal(err)
	}
}

func (b *box) traceLog() []string { return b.lines(filepath.Join(b.trace, "log")) }

// points names the four interruption points of dodatek B in a reference trace (1-based call numbers).
func points(log []string) map[string]int {
	out := map[string]int{}
	for i, l := range log {
		f := strings.Fields(l)
		if len(f) < 2 {
			continue
		}
		last := f[len(f)-1]
		switch {
		case f[1] == "mv" && strings.HasSuffix(last, "/crd-1.0.2"):
			out["after-download"] = i + 2
		case f[1] == "mv" && strings.HasSuffix(last, "/bin/crd.prev"):
			out["after-crd.prev"] = i + 2
		case f[1] == "mv" && strings.HasSuffix(last, "/bin/crd"):
			out["after-swap"] = i + 2
		case f[1] == "systemctl" && len(f) > 3 && f[3] == "restart":
			if _, ok := out["after-restart"]; !ok {
				out["after-restart"] = i + 2
			}
		}
	}
	return out
}

func runInterrupted(t *testing.T, c interruptCase) {
	ref, step := c.prep(t)
	ref.traceOn(0, 0)
	r := step()
	ref.traceOff()
	c.check(t, ref, r)
	log := ref.traceLog()
	n := len(log)
	must(t, n > 5, "reference trace too short: %v", log)
	label := map[int]string{}
	if c.name == "upgrade" {
		p := points(log)
		for _, name := range []string{"after-download", "after-crd.prev", "after-swap", "after-restart"} {
			k, ok := p[name]
			must(t, ok && k >= 1 && k <= n, "point %s not in the reference trace: %v", name, log)
			label[k] = name
		}
	}
	for k := 1; k <= n; k++ {
		f := strings.Fields(log[k-1])
		name := fmt.Sprintf("%02d-%s", k, f[1])
		if l, ok := label[k]; ok {
			name += "-" + l
		}
		k := k
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			interruptSlots <- struct{}{}
			defer func() { <-interruptSlots }()
			b, step := c.prep(t)
			b.traceOn(k, 0)
			r := step()
			b.traceOff()
			if len(b.lines(filepath.Join(b.trace, "signalled"))) == 0 {
				// this run made fewer calls than the reference (a poll loop ended sooner): it was not cut, the
				// second run below still has to find the end state
				t.Logf("call %d not reached (run made %d calls)", k, len(b.traceLog()))
			} else {
				must(t, !r.marker, "a killed run printed the marker: %q", r.out)
				// tokens are printed only at the end: a run cut anywhere before shows no result at all
				must(t, len(r.tokens) == 0, "a killed run printed tokens: %q", r.out)
			}
			pending := b.statusOnlyReads()
			if pending != "" {
				t.Logf("status after the cut: CRD_PENDING %s", pending)
			}
			r = step()
			b.final(r)
			c.check(t, b, r)
			must(t, r.prefixed("CRD_RECOVERED ") == (pending != ""), "pending %q before, tokens %v", pending, r.tokens)
			must(t, !exists(filepath.Join(b.home, ".claude-remote", "crd", "install.txn")), "transaction left")
			last := b.readFile(".claude-remote/crd/install.last")
			must(t, strings.Contains(last, r.head()), "install.last %q does not hold %q", last, r.head())
		})
	}
}

func TestInterruptedUpgradeEndsConsistent(t *testing.T)      { runInterrupted(t, upgradeCase()) }
func TestInterruptedFirstInstallEndsConsistent(t *testing.T) { runInterrupted(t, firstInstallCase()) }
func TestInterruptedGenerationEndsConsistent(t *testing.T)   { runInterrupted(t, generationCase()) }

// stamp is what status must leave alone: every path under the installer's two directories (and the directories
// themselves) with type, mode, content hash or link target, and mtime. state/ is left out: it is crd serve's own,
// and a restart job the cut run queued may start a main process while status asks the manager.
func (b *box) stamp() map[string]string {
	out := map[string]string{}
	for _, top := range []string{".claude-remote/crd", ".config/systemd/user"} {
		_ = filepath.WalkDir(filepath.Join(b.home, top), func(p string, d fs.DirEntry, err error) error {
			if err != nil {
				return nil
			}
			rel, _ := filepath.Rel(b.home, p)
			if rel == ".claude-remote/crd/state" {
				return filepath.SkipDir
			}
			info, err := os.Lstat(p)
			if err != nil {
				return nil
			}
			v := fmt.Sprintf("%s %d", info.Mode(), info.ModTime().UnixNano())
			switch {
			case info.Mode()&fs.ModeSymlink != 0:
				t, _ := os.Readlink(p)
				v += " -> " + t
			case info.Mode().IsRegular():
				data, _ := os.ReadFile(p)
				sum := sha256.Sum256(data)
				v += " " + hex.EncodeToString(sum[:])
			}
			out[rel] = v
			return nil
		})
	}
	return out
}

func (r result) prefixed(p string) bool {
	for _, t := range r.tokens {
		if strings.HasPrefix(t, p) {
			return true
		}
	}
	return false
}

// statusOnlyReads runs status over whatever an earlier run left and requires that it changed nothing: systemctl
// was only asked (show, is-active), the installer's directories are the same to the byte and the mtime (stamp).
// It returns the kind of CRD_PENDING ("" = none) after checking it against install.txn: its first word when that
// is bin or gen, else unknown.
func (b *box) statusOnlyReads() string {
	b.t.Helper()
	before := b.stamp()
	n := len(b.calls())
	r := b.install("status", "", "", "")
	must(b.t, r.marker && r.status == 0 && len(r.tokens) > 0 && r.tokens[len(r.tokens)-1] == "CRD_END" && r.head() == "CRD_OK",
		"status: %q", r.out)
	for _, c := range b.calls()[n:] {
		f := strings.Fields(c)
		must(b.t, len(f) >= 2 && f[0] == "--user" && (f[1] == "show" || f[1] == "is-active"), "status called systemctl %q", c)
	}
	if d := diffTrees(before, b.stamp()); len(d) > 0 {
		b.t.Fatalf("status changed the installer's files:\n%s", strings.Join(d, "\n"))
	}
	want := ""
	if txn := filepath.Join(b.home, ".claude-remote", "crd", "install.txn"); exists(txn) {
		want = "unknown"
		if f := strings.Fields(b.readFile(".claude-remote/crd/install.txn")); len(f) > 0 && (f[0] == "bin" || f[0] == "gen") {
			want = f[0]
		}
	}
	var got []string
	for _, t := range r.tokens {
		if k, ok := strings.CutPrefix(t, "CRD_PENDING "); ok {
			got = append(got, k)
		}
	}
	must(b.t, (want == "" && len(got) == 0) || (len(got) == 1 && got[0] == want), "CRD_PENDING %v, transaction %q", got, want)
	return want
}

// A run cut after crd.prev, after the swap or after the restart leaves its transaction. status only reports it
// (CRD_PENDING bin, the installer's files and the units untouched) and what runs now; the next upgrade finishes
// it (CRD_RECOVERED) and ends where an uncut upgrade ends.
func TestStatusAfterACutUpgradeOnlyReports(t *testing.T) {
	ref, _ := installed(t, "1.0.1")
	sha := ref.fake("1.0.2")
	ref.traceOn(0, 0)
	ref.install("upgrade", "1.0.2", sha, url("1.0.2"))
	ref.traceOff()
	p := points(ref.traceLog())
	for _, name := range []string{"after-crd.prev", "after-swap", "after-restart"} {
		k := p[name]
		must(t, k > 0, "point %s not in %v", name, ref.traceLog())
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			interruptSlots <- struct{}{}
			defer func() { <-interruptSlots }()
			b, _ := installed(t, "1.0.1")
			sha := b.fake("1.0.2")
			b.traceOn(k, 0)
			cut := b.install("upgrade", "1.0.2", sha, url("1.0.2"))
			b.traceOff()
			must(t, len(b.lines(filepath.Join(b.trace, "signalled"))) == 1 && !cut.marker, "not cut: %q", cut.out)
			must(t, b.statusOnlyReads() == "bin", "no bin transaction after the cut at %s", name)
			st := b.install("status", "", "", "")
			runs := b.runs(gen1)
			must(t, runs != "" && st.value("CRD_VERSION") == strings.TrimPrefix(runs, "crd-"), "reported %q, runs %q", st.value("CRD_VERSION"), runs)
			r := b.install("upgrade", "1.0.2", sha, url("1.0.2"))
			b.final(r)
			must(t, r.prefixed("CRD_RECOVERED ") && (r.head() == "CRD_UPGRADED" || r.head() == "CRD_OK"), "tokens %v", r.tokens)
			must(t, !exists(filepath.Join(b.home, ".claude-remote", "crd", "install.txn")), "transaction left")
			must(t, b.link("crd") == "crd-1.0.2" && b.runs(gen1) == "crd-1.0.2" && r.value("CRD_VERSION") == "1.0.2",
				"crd -> %q, runs %q, reported %q", b.link("crd"), b.runs(gen1), r.value("CRD_VERSION"))
			must(t, strings.Contains(b.readFile(".claude-remote/crd/install.last"), r.head()), "install.last %q", b.readFile(".claude-remote/crd/install.last"))
		})
	}
}

// A transaction file whose first word is neither bin nor gen (or an empty one) is named unknown and left by status;
// the next install drops it and converges.
func TestStatusNamesAnUnknownTransaction(t *testing.T) {
	for name, txn := range map[string]string{"other-word": "zzz " + gen1 + " 1.0.1 1.0.2 -\n", "empty": ""} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			b, sha := installed(t, "1.0.1")
			b.writeFile(".claude-remote/crd/install.txn", txn, 0o600)
			must(t, b.statusOnlyReads() == "unknown", "not unknown")
			r := b.install("install", "1.0.1", sha, url("1.0.1"))
			b.final(r)
			must(t, r.head() == "CRD_OK" && !exists(filepath.Join(b.home, ".claude-remote", "crd", "install.txn")), "tokens %v", r.tokens)
		})
	}
}

// A lost connection closes the exec's stdout and stderr: the run must still finish the upgrade (SIGPIPE is
// ignored, so a write to the dead channel fails instead of killing the step) and keep its result.
func TestLostChannelStillFinishesTheUpgrade(t *testing.T) {
	t.Parallel()
	b, _ := installed(t, "1.0.1")
	sha := b.fake("1.0.2")
	b.writeFile("../st/warn", "", 0o600) // every systemctl call writes to stderr
	b.guard()
	pr, pw, err := os.Pipe()
	must(t, err == nil, "%v", err)
	pr.Close()
	wait := b.start(line("upgrade", "1.0.2", sha, url("1.0.2"))+"\n"+b.script+"\n"+stdinEnd+"\n", pw, pw)
	pw.Close()
	wait()
	b.checkViolations()
	must(t, b.link("crd") == "crd-1.0.2" && b.runs(gen1) == "crd-1.0.2", "link %q runs %q", b.link("crd"), b.runs(gen1))
	must(t, strings.Contains(b.readFile(".claude-remote/crd/install.last"), "CRD_UPGRADED"), "install.last %q", b.readFile(".claude-remote/crd/install.last"))
	r := b.install("status", "", "", "")
	must(t, r.has("CRD_LAST CRD_UPGRADED"), "status %v", r.tokens)
}

// SIGHUP to the whole group at the restart: the launcher dies (no marker), the body finishes the upgrade. The
// launcher gets SIGHUP's default disposition even when this binary was started with it ignored (nohup).
func TestHangupDuringUpgradeStillFinishes(t *testing.T) {
	hupDefaultForChildren()
	t.Parallel()
	ref, _ := installed(t, "1.0.1")
	sha := ref.fake("1.0.2")
	ref.traceOn(0, 0)
	ref.install("upgrade", "1.0.2", sha, url("1.0.2"))
	k := points(ref.traceLog())["after-swap"]
	must(t, k > 0, "no swap in %v", ref.traceLog())
	b, _ := installed(t, "1.0.1")
	sha = b.fake("1.0.2")
	b.traceOn(0, k)
	r := b.install("upgrade", "1.0.2", sha, url("1.0.2"))
	b.traceOff()
	must(t, len(b.lines(filepath.Join(b.trace, "signalled"))) == 1, "no hangup sent")
	must(t, !r.marker && r.head() == "CRD_UPGRADED", "out %q", r.out)
	must(t, b.link("crd") == "crd-1.0.2" && b.runs(gen1) == "crd-1.0.2", "link %q runs %q", b.link("crd"), b.runs(gen1))
	must(t, len(b.temps()) == 0, "temps %v", b.temps())
}
