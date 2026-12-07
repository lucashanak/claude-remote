package installtest

import (
	"bufio"
	"bytes"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// goEnv is what a child `go` needs under the private HOME: the toolchain of this test and the build cache of the
// user (a cold cache would rebuild the standard library).
func goEnv(t *testing.T) []string {
	t.Helper()
	cache := os.Getenv("GOCACHE")
	if cache == "" {
		cache = filepath.Join(passwdHome(t), ".cache", "go-build")
	}
	return []string{"GO=" + filepath.Join(runtime.GOROOT(), "bin", "go"), "GOCACHE=" + cache}
}

func passwdHome(t *testing.T) string {
	t.Helper()
	f, err := os.Open("/etc/passwd")
	must(t, err == nil, "%v", err)
	defer f.Close()
	uid := strconv.Itoa(os.Getuid())
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		p := strings.Split(sc.Text(), ":")
		if len(p) >= 6 && p[2] == uid {
			return p[5]
		}
	}
	t.Fatal("uid not in /etc/passwd")
	return ""
}

// copyTree copies the regular files of src (without dist/) to dst.
func copyTree(t *testing.T, src, dst string) {
	t.Helper()
	err := filepath.WalkDir(src, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(src, p)
		if d.IsDir() {
			if d.Name() == "dist" {
				return filepath.SkipDir
			}
			return os.MkdirAll(filepath.Join(dst, rel), 0o700)
		}
		if !d.Type().IsRegular() {
			return nil
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		data, err := os.ReadFile(p)
		if err != nil {
			return err
		}
		return os.WriteFile(filepath.Join(dst, rel), data, info.Mode().Perm())
	})
	must(t, err == nil, "copy: %v", err)
}

func build(t *testing.T, crdDir, out string, env ...string) string {
	t.Helper()
	var so, se bytes.Buffer
	cmd := testenv.Command(t, append(goEnv(t), env...), "bash", filepath.Join(crdDir, "build.sh"), out)
	cmd.Stdout, cmd.Stderr = &so, &se
	must(t, cmd.Run() == nil, "build.sh in %s: %v\n%s%s", crdDir, cmd.ProcessState, so.String(), se.String())
	sum, err := os.ReadFile(filepath.Join(out, "crd-linux-amd64.sha256"))
	must(t, err == nil, "%v", err)
	return strings.Fields(string(sum))[0]
}

// gitEnv keeps git off the user's configuration and hooks.
var gitEnv = []string{"GIT_CONFIG_GLOBAL=/dev/null", "GIT_CONFIG_NOSYSTEM=1", "GIT_AUTHOR_DATE=2026-01-01T00:00:00Z",
	"GIT_COMMITTER_DATE=2026-01-01T00:00:00Z"}

func git(t *testing.T, dir string, args ...string) string {
	t.Helper()
	var so, se bytes.Buffer
	cmd := testenv.Command(t, gitEnv, "git", append([]string{"-C", dir, "-c", "user.name=crd-test",
		"-c", "user.email=crd-test@example.invalid", "-c", "commit.gpgsign=false"}, args...)...)
	cmd.Stdout, cmd.Stderr = &so, &se
	must(t, cmd.Run() == nil, "git %v: %v\n%s", args, cmd.ProcessState, se.String())
	return strings.TrimSpace(so.String())
}

var reSemverOut = regexp.MustCompile(`^crd (0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)( |\n)`)

// KK-05: the release binary depends only on the sources under crd/. Two commits of a repository that differ
// outside crd/ build the same bytes (a build that stamped VCS data would differ here), so does a copy without VCS
// data in another directory and the checkout itself; a change inside crd/ changes them.
func TestReleaseBuildIsReproducible(t *testing.T) {
	t.Parallel()
	r := testenv.NewRoot(t)
	defer testenv.SafeRemoveAll(r.Dir)
	repoCrd := filepath.Join(testenv.RepoRoot(), "crd")
	g := filepath.Join(r.Dir, "repo")
	copyTree(t, repoCrd, filepath.Join(g, "crd"))
	git(t, g, "init", "-q")
	git(t, g, "add", "--all")
	git(t, g, "commit", "-q", "-m", "a")
	revA := git(t, g, "rev-parse", "HEAD")
	a := build(t, filepath.Join(g, "crd"), filepath.Join(r.Dir, "a"))
	must(t, os.MkdirAll(filepath.Join(g, "docs"), 0o700) == nil, "mkdir")
	must(t, os.WriteFile(filepath.Join(g, "docs", "note.md"), []byte("outside crd/\n"), 0o600) == nil, "write")
	git(t, g, "add", "--all")
	git(t, g, "commit", "-q", "-m", "b")
	revB := git(t, g, "rev-parse", "HEAD")
	must(t, revA != revB, "no second commit")
	b := build(t, filepath.Join(g, "crd"), filepath.Join(r.Dir, "b"))
	must(t, a == b, "commit %s built %s, commit %s built %s: the binary depends on more than crd/", revA, a, revB, b)

	cp := filepath.Join(r.Dir, "elsewhere", "crd")
	copyTree(t, repoCrd, cp)
	c := build(t, cp, filepath.Join(r.Dir, "c"))
	must(t, c == a, "copy without VCS data built %s, the repository %s", c, a)
	d := build(t, repoCrd, filepath.Join(r.Dir, "d"))
	must(t, d == a, "checkout built %s, its copy %s", d, a)
	// dodatek 4 bod 14 (advB B1): the user's go env file (go env -w) changes nothing either
	goenv := filepath.Join(r.Dir, "goenv")
	must(t, os.WriteFile(goenv, []byte("GOEXPERIMENT=arenas\n"), 0o600) == nil, "write")
	ge := build(t, cp, filepath.Join(r.Dir, "goenv-out"), "GOENV="+goenv)
	must(t, ge == a, "with a go env file setting GOEXPERIMENT the copy built %s, without %s", ge, a)
	// dodatek 5 bod 14 (ov2 L6): nor does GOFIPS140 in the environment
	fips := build(t, cp, filepath.Join(r.Dir, "fips-out"), "GOFIPS140=latest")
	must(t, fips == a, "with GOFIPS140=latest the copy built %s, without %s", fips, a)
	// dodatek 6 bod 3 (ov3 N3): nor does a workspace file, named by GOWORK or found in a directory above crd/, whose
	// godebug line would change the binary's default GODEBUG
	goVer, err := os.ReadFile(filepath.Join(repoCrd, "go.version"))
	must(t, err == nil, "%v", err)
	work := func(dir, use string) string {
		p := filepath.Join(dir, "go.work")
		body := "go " + strings.TrimSpace(string(goVer)) + "\n\nuse " + use + "\n\ngodebug fips140=on\n"
		must(t, os.WriteFile(p, []byte(body), 0o600) == nil, "write")
		return p
	}
	gw := build(t, cp, filepath.Join(r.Dir, "gowork-out"), "GOWORK="+work(r.Dir, cp))
	must(t, gw == a, "with GOWORK naming a file with godebug fips140=on the copy built %s, without %s", gw, a)
	ws := filepath.Join(r.Dir, "ws")
	copyTree(t, repoCrd, filepath.Join(ws, "crd"))
	work(ws, "./crd")
	gu := build(t, filepath.Join(ws, "crd"), filepath.Join(r.Dir, "goworkup-out"))
	must(t, gu == a, "with a go.work above crd/ (godebug fips140=on) the copy built %s, without %s", gu, a)

	data, err := os.ReadFile(filepath.Join(r.Dir, "a", "crd-linux-amd64"))
	must(t, err == nil, "%v", err)
	for _, s := range []string{g, repoCrd, "vcs.revision", "vcs.time", revA} {
		must(t, !bytes.Contains(data, []byte(s)), "%q in the binary", s)
	}
	var out bytes.Buffer
	cmd := testenv.Command(t, nil, filepath.Join(r.Dir, "a", "crd-linux-amd64"), "version")
	cmd.Stdout = &out
	must(t, cmd.Run() == nil, "version: %v", cmd.ProcessState)
	must(t, reSemverOut.MatchString(out.String()), "version %q", out.String())
	if v, err := os.ReadFile(filepath.Join(repoCrd, "VERSION")); err == nil {
		must(t, out.String() == "crd "+strings.TrimSpace(string(v))+"\n", "version %q, crd/VERSION %q", out.String(), v)
	} else {
		t.Logf("no crd/VERSION in this tree; version prints %q", out.String())
	}

	marker := "package main\n\nimport \"os\"\n\nfunc init() {\n\tif os.Getenv(\"CRD_BUILD_TEST_MARKER\") == \"x\" {\n\t\tos.Exit(3)\n\t}\n}\n"
	must(t, os.WriteFile(filepath.Join(g, "crd", "cmd", "crd", "zz_marker.go"), []byte(marker), 0o600) == nil, "write")
	e := build(t, filepath.Join(g, "crd"), filepath.Join(r.Dir, "e"))
	must(t, e != a, "a change inside crd/ gave the same bytes")
}

func TestReleaseBuildRefusesAnotherGoAndAVersionArgument(t *testing.T) {
	t.Parallel()
	r := testenv.NewRoot(t)
	defer testenv.SafeRemoveAll(r.Dir)
	repoCrd := filepath.Join(testenv.RepoRoot(), "crd")
	fakeGo := filepath.Join(r.Dir, "go")
	must(t, os.WriteFile(fakeGo, []byte("#!/bin/sh\n[ \"$1 $2\" = \"env GOVERSION\" ] && echo go1.0.0 && exit 0\nexit 3\n"), 0o700) == nil, "write")
	o := filepath.Join(r.Dir, "o")
	for _, c := range []struct {
		env  []string
		args []string
		code int
	}{
		{[]string{"GO=" + fakeGo}, []string{o}, 1},
		{goEnv(t), []string{"1.0.590", o}, 2}, // the former build.sh <appVersion> [outdir]
		{goEnv(t), []string{"1.0.590"}, 2},
		{goEnv(t), []string{o, o}, 2},
	} {
		cmd := testenv.Command(t, c.env, "bash", append([]string{filepath.Join(repoCrd, "build.sh")}, c.args...)...)
		_ = cmd.Run()
		must(t, cmd.ProcessState.ExitCode() == c.code, "%v %v: exit %d", c.env, c.args, cmd.ProcessState.ExitCode())
		must(t, !exists(filepath.Join(o, "crd-linux-amd64")) && !exists(filepath.Join(repoCrd, "1.0.590")), "built anyway")
	}
}
