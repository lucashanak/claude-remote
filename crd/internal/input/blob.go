// Package input serves the feature in.once (batch B6): one IN frame is one whole message with its Enter, or one
// Escape, typed into the claude of a tmux session at most once and never sent again. The daemon reads the pane before
// it writes, before Enter and after it (R5), so it never answers a dialog and never says "applied" for a text that
// stayed in the input box.
//
// The content of a message is never logged, never in an argv and never in an error.
package input

import (
	"unicode"
	"unicode/utf8"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

// CheckBlob is the shape rule of vector 47: "" when blob is `<text>` CR or exactly ESC, else the refusal code.
// The order is size, UTF-8, shape.
func CheckBlob(blob []byte) string {
	if len(blob) > crp.MaxInBlob {
		return crp.EInSize
	}
	if !utf8.Valid(blob) {
		return crp.EInUTF8
	}
	if isEscape(blob) {
		return ""
	}
	n := len(blob) - 1
	if n < 1 || blob[n] != '\r' {
		return crp.EInUnsupport
	}
	blank := true
	for _, r := range string(blob[:n]) {
		if unicode.IsControl(r) && r != '\n' && r != '\t' {
			return crp.EInUnsupport
		}
		if !unicode.IsSpace(r) {
			blank = false
		}
	}
	if blank {
		return crp.EInUnsupport
	}
	return ""
}

func isEscape(blob []byte) bool { return len(blob) == 1 && blob[0] == 0x1b }
