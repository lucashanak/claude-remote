package cli

import (
	"bytes"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// `crd net` goes through the mode table, takes its input from stdin and its directory from the checked HOME.
func TestNet(t *testing.T) {
	r := testenv.NewRoot(t)
	cr := filepath.Join(r.Home, ".claude-remote")
	if err := os.Mkdir(cr, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, kv := range r.Env() {
		k, v, _ := strings.Cut(kv, "=")
		t.Setenv(k, v)
	}
	pin := strings.Repeat("a", 64)
	stdin := stdinOf
	defer func() { stdinOf = stdin }()
	stdinOf = func() io.Reader { return strings.NewReader("crd-pair 1\n" + pin + "\nphone-1\nMy phone\nend\n") }
	run := func(code int, first string, args ...string) string {
		t.Helper()
		var out, errs bytes.Buffer
		got := modes["net"](args, &out, &errs)
		if got != code || !strings.HasPrefix(out.String(), "CRD_NET_BEGIN\nCRD_NET "+first+"\n") || !strings.HasSuffix(out.String(), "\nCRD_END\n") || errs.Len() > 0 {
			t.Fatalf("%v: exit %d, %s%s", args, got, out.String(), errs.String())
		}
		return out.String()
	}
	run(2, "refused usage")
	run(1, "refused not-set-up", "pair")
	run(0, "on", "on", "127.0.0.1:8443", "-")
	run(0, "paired", "pair")
	if out := run(0, "listed", "list"); !strings.Contains(out, "\nCRD_NET_DEVICE "+pin+" phone-1 ") || !strings.Contains(out, "\nCRD_NET_ENTRY ready\n") {
		t.Fatal(out)
	}
	if _, err := os.Stat(filepath.Join(cr, "crd", "net", "devices")); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HOME", "/")
	run(1, "refused no-home", "off")
	t.Setenv("CRD_TEST_ROOT", "")
	run(1, "refused no-home", "off")
}
