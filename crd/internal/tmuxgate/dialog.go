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

// oneLetter is letterMarks by the letter and its mark.
var oneLetter = func() map[[2]rune]rune {
	all := []rune(letterMarks)
	m := make(map[[2]rune]rune, len(all)/3)
	for i := 0; i < len(all); i += 3 {
		m[[2]rune{all[i], all[i+1]}] = all[i+2]
	}
	return m
}()

// composed is row with every letter and the marks behind it (NFD, as macOS writes names of files) as the one letter Unicode has for them, mark
// by mark: an emulator draws the one, tmux holds the others. A mark that does not fit stays, and what comes behind it stays with it.
func composed(row string) string {
	var out []rune
	for _, r := range row {
		if n := len(out); n > 0 {
			if one, ok := oneLetter[[2]rune{out[n-1], r}]; ok {
				out[n-1] = one
				continue
			}
		}
		out = append(out, r)
	}
	return string(out)
}

var dialogWordRe = regexp.MustCompile(`[A-Za-z0-9]+`)

// sawAs gives the rows of saw as tmux holds them: the client has one sign for a letter and its mark, so its row has no word of a letter
// that is ASCII without the mark.
func sawAs(saw string, rows []string) string {
	words := func(row string) string { return strings.Join(dialogWordRe.FindAllString(row, -1), " ") }
	as := map[string]string{}
	for _, r := range rows {
		if one := composed(r); one != r {
			as[words(one)] = words(r)
		}
	}
	all := strings.Split(saw, "\n")
	for i, s := range all {
		if r, ok := as[s]; ok {
			all[i] = r
		}
	}
	return strings.Join(all, "\n")
}

// dialogSigns is what a terminal cannot draw otherwise than tmux holds it: the signs of ASCII, and the letters and digits of the
// basic plane. Of a wide sign some terminals show a second half and some have none for it, so white space counts only between two ASCII signs.
// A mark that is no part of a letter does not count, but one of U+0300 to U+036F right behind a letter outside ASCII does: it tells that
// letter from the bare one.
func dialogSigns(row string) string {
	var b strings.Builder
	space, before := false, false
	last := ' ' // written
	for _, r := range composed(row) {
		ascii := r > ' ' && r < 0x7f
		switch {
		case unicode.IsMark(r):
			if r >= 0x300 && r <= 0x36f && !space && last > 0x7f && !unicode.IsDigit(last) {
				b.WriteRune(r)
			}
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
			last = r
		}
	}
	return b.String()
}
