package rpc

import (
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// sleeperEnv turns a copy of this test binary into a plain sleeper (that many seconds) under any file name. A renamed
// copy of /bin/sleep is no sleeper everywhere: on Ubuntu 26.04 coreutils is one multicall binary that picks the tool
// by its own name, so a copy called "tmux" or "tmux: server" exits 1 at once (CI, 2026-12-08).
const sleeperEnv = "CRD_TEST_SLEEPER_S"

func TestMain(m *testing.M) {
	if s := os.Getenv(sleeperEnv); s != "" {
		n, _ := strconv.Atoi(s)
		time.Sleep(time.Duration(n) * time.Second)
		os.Exit(0)
	}
	testenv.Main(m, testenv.Options{})
}

// sleeperPath is this test binary, to be copied under the name a test needs and run with sleeperEnv set.
func sleeperPath(t *testing.T) string {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	if strings.ContainsAny(exe, "'\n") {
		t.Fatalf("test binary path %q cannot be single-quoted", exe)
	}
	return exe
}
