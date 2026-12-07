package client

import (
	"encoding/json"
	"strings"
	"testing"
)

// TestPreludeForwardsEveryLC: the shim forwards PATH LANG TZ XDG_RUNTIME_DIR SSH_* and every LC_* (dodatek 1 A8),
// never TMUX, TMUX_PANE, SHLVL or a malformed LC_ name.
func TestPreludeForwardsEveryLC(t *testing.T) {
	line := Prelude([]string{"PATH=/bin", "LANG=cs_CZ.UTF-8", "LC_ALL=C.UTF-8", "LC_CTYPE=C", "LC_TIME=cs_CZ.UTF-8",
		"LC_MESSAGES=en_US.UTF-8", "LC_x=1", "LC_=2", "TMUX=/tmp/x,1,0", "TMUX_PANE=%1", "SHLVL=2", "TZ=", "HOME=/h"})
	s := strings.TrimSuffix(strings.TrimPrefix(string(line), "crd-shim 1 "), "\n")
	var p struct {
		Env map[string]string `json:"env"`
	}
	if err := json.Unmarshal([]byte(s), &p); err != nil {
		t.Fatal(err)
	}
	want := map[string]string{"PATH": "/bin", "LANG": "cs_CZ.UTF-8", "LC_ALL": "C.UTF-8", "LC_CTYPE": "C",
		"LC_TIME": "cs_CZ.UTF-8", "LC_MESSAGES": "en_US.UTF-8"}
	if len(p.Env) != len(want) {
		t.Fatalf("env %v, want %v", p.Env, want)
	}
	for k, v := range want {
		if p.Env[k] != v {
			t.Fatalf("env %v, want %v", p.Env, want)
		}
	}
}
