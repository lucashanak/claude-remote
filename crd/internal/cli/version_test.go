package cli

import (
	"bytes"
	"os"
	"regexp"
	"strings"
	"testing"
)

// TestVersionMatchesVersionFile: crd/VERSION is the one semver; `crd version` prints exactly "crd <semver>" and
// WELCOME.srv carries the same, with no app version (dodatek 2 bod 4).
func TestVersionMatchesVersionFile(t *testing.T) {
	b, err := os.ReadFile("../../VERSION")
	if err != nil {
		t.Fatal(err)
	}
	v := strings.TrimSuffix(string(b), "\n")
	if !regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+$`).MatchString(v) {
		t.Fatalf("crd/VERSION %q is not semver", v)
	}
	if v != Version {
		t.Fatalf("crd/VERSION %q, cli.Version %q", v, Version)
	}
	var out bytes.Buffer
	if rc := modes["version"](nil, &out, &out); rc != 0 || out.String() != "crd "+v+"\n" {
		t.Fatalf("crd version: rc %d %q", rc, out.String())
	}
	if Srv() != "crd "+v {
		t.Fatalf("Srv %q", Srv())
	}
}
