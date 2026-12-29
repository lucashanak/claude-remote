package tmuxgate

import (
	"crypto/sha256"
	"encoding/hex"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
)

var (
	dialogFocusRe  = regexp.MustCompile(`^ +❯ *[0-9]{1,3}[.] `) // termDialog
	dialogOptionRe = regexp.MustCompile(`^ +(?:❯ *)?([0-9]{1,3})[.] `)
	dialogAmendRe  = regexp.MustCompile(`^ [ ❯] 1[.] Yes,`)
	dialogCheckRe  = regexp.MustCompile(`^( +(?:❯ *)?[0-9]{1,3}[.] )\[[^A-Za-z0-9\]]*\] `)
)

// optionAt is the number of the option whose number begins in that column of row; 0 = none.
func optionAt(row string, column int) (n int) {
	if m := dialogOptionRe.FindStringSubmatchIndex(row); m != nil && utf8.RuneCountInString(row[:m[2]]) == column {
		n, _ = strconv.Atoi(row[m[2]:m[3]])
	}
	return n
}

// DialogSum is the SHA-256 of the dialog of Claude on the screen rows, as dialogSigns has them: from its top edge (SeeDialog), or from the
// top of the screen when the edge is out of sight (SeePart), down to its last option. What the user changes himself is not in it: the
// pointer, the check boxes, the last option (in a question and a plan it holds his own words), and what Tab lets him add behind the first
// "Yes" of a permission. "" = there is no dialog, or nothing to tell it by. ClaudeInputBox.seen reads the display of the client by the
// same rules; the screens both must agree on are in vector 70.
func DialogSum(rows []string) (see, sum string) {
	last := func(until int, f func(string) bool) int {
		for until--; until >= 0 && !f(rows[until]); until-- {
		}
		return until
	}
	focus := last(len(rows), dialogFocusRe.MatchString)
	if focus < 0 {
		return "", ""
	}
	column := utf8.RuneCountInString(rows[focus][:dialogOptionRe.FindStringSubmatchIndex(rows[focus])[2]])
	first := last(focus+1, func(r string) bool { return optionAt(r, column) == 1 })
	end := focus
	for i := focus + 1; i < len(rows); i++ {
		if optionAt(rows[i], column) == optionAt(rows[end], column)+1 {
			end = i
		}
	}
	edge := last(max(first, 0), func(r string) bool { return strings.HasPrefix(r, "─") || strings.HasPrefix(r, "▔▔▔") })
	var about []string
	added := false // the rows of what is added behind "Yes"
	for i := edge + 1; i < end; i++ {
		r := rows[i]
		switch {
		case i < first:
		case i == first && dialogAmendRe.MatchString(r):
			r, added = "1. Yes", true
		case added && optionAt(r, column) != 2:
			continue
		default:
			r, added = dialogCheckRe.ReplaceAllString(r, "$1"), false
		}
		if s := dialogSigns(r); s != "" {
			about = append(about, s)
		}
	}
	if len(about) == 0 {
		return "", ""
	}
	if see = crp.SeeDialog; edge < 0 {
		see = crp.SeePart
	}
	hash := sha256.Sum256([]byte(strings.Join(about, "\n")))
	return see, hex.EncodeToString(hash[:])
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
