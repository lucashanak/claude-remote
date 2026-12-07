package rpc

import "testing"

// TestDenyScanRedirectionIsNotCommandPosition pins KK-01 (dodatek 2 bod 1): a redirection operator at command
// position and its target are never the command word. Before the fix these three shapes were refused as cmdvar.
func TestDenyScanRedirectionIsNotCommandPosition(t *testing.T) {
	for _, c := range []struct{ cmd, rule string }{
		{`while IFS= read -r c; do echo "$c"; done <"$CR_F"`, ""},
		{`if true; then echo; fi 2>"$E"`, ""},
		{`{ echo; } >"$F"`, ""},
		{`{ echo; } >>"$F" 2>&1`, ""},
		{`done &>"$F"`, ""},
		{`> "$F" echo`, ""},
		{`<<<"$X" cat`, ""},
		// the command word after a redirection is still checked
		{`> x eval y`, "cmd:eval"},
		{`>"$F" eval y`, "cmd:eval"},
		{`2>/dev/null $X`, "cmdvar"},
		{`>'' eval y`, "cmd:eval"},
		// a quoted `>` is a word, not a redirection
		{`'>' x`, ""},
		{`">"$X y`, "cmdvar"},
		{`\>$X y`, "cmdvar"},
		// the target is still scanned for tmux and forbidden text
		{`> "$(tmux new -d)" echo`, "tmux-verb:new"},
		{`> /tmp/kill-server echo`, "text:kill-server"},
	} {
		if got := DenyScan("redraw", c.cmd); got != c.rule {
			t.Errorf("%q: %q, want %q", c.cmd, got, c.rule)
		}
	}
}
