package tmuxgate

import (
	"crypto/sha256"
	"encoding/hex"
	"regexp"
	"slices"
	"strings"
	"unicode"
)

var (
	dialogFocusRe = regexp.MustCompile(`^ +❯ *[0-9]+[.] `) // termDialog
	dialogFirstRe = regexp.MustCompile(`^ +(❯ *)?1[.] `)
)

// DialogSum is the SHA-256 of the dialog of Claude on the screen rows: all of its rows between the top edge and the first option, as
// dialogSigns has them. "" = there is none, or not the whole of it is on the screen. ClaudeInputBox.seen reads the display of the client
// by the same rules; the screens both must agree on are in vector 70.
func DialogSum(rows []string) string {
	last := func(until int, f func(string) bool) int {
		for until--; until >= 0 && !f(rows[until]); until-- {
		}
		return until
	}
	focus := last(len(rows), dialogFocusRe.MatchString)
	first := last(focus+1, dialogFirstRe.MatchString)
	edge := last(first, func(r string) bool { return strings.HasPrefix(r, "─") || strings.HasPrefix(r, "▔▔▔") })
	if edge < 0 {
		return ""
	}
	var about []string
	for _, r := range rows[edge+1 : first] {
		about = append(about, dialogSigns(r))
	}
	about = slices.DeleteFunc(about, func(s string) bool { return s == "" })
	if len(about) == 0 {
		return ""
	}
	sum := sha256.Sum256([]byte(strings.Join(about, "\n")))
	return hex.EncodeToString(sum[:])
}

// dialogSigns is what a terminal cannot draw otherwise than tmux holds it: the signs of ASCII, and the letters and digits of the
// basic plane. Of a wide sign some terminals show a second half and some have none for it, so white space counts only between two ASCII signs.
func dialogSigns(row string) string {
	var b strings.Builder
	space, before := false, false
	for _, r := range row {
		ascii := r > ' ' && r < 0x7f
		switch {
		case unicode.IsMark(r):
			continue
		case r <= ' ' || r == 0x7f || unicode.IsSpace(r):
			space = true
			continue
		case space && before && ascii:
			b.WriteByte(' ')
		}
		space, before = false, ascii
		if ascii || r <= 0xffff && (unicode.IsLetter(r) || unicode.IsDigit(r)) {
			b.WriteRune(r)
		}
	}
	return b.String()
}
