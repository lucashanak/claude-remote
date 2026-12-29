package input

import (
	"regexp"
	"slices"
	"strconv"
	"strings"
	"unicode"
)

// The reading of Claude Code's screen, on the rules of ReplyGuard.kt (DRAFT_AWK and the numbered options) and on
// screens recorded from Claude 2.1.339 and 2.1.356 (testdata/screens). A screen it does not know is refused.

// cell is one character of the pane with the two attributes that tell a placeholder from typed text, and its colour.
type cell struct {
	r rune
	sgrState
}

type sgrState struct {
	dim, rev bool
	fg       string // "" = the default one
}

// parseRows turns `capture-pane -p -e` into rows of cells. The attributes carry over from row to row as tmux writes
// them; everything else (the background, hyperlinks, charset shifts) is dropped.
func parseRows(s string) [][]cell {
	rows := [][]cell{nil}
	var at sgrState
	rs := []rune(s)
	for i := 0; i < len(rs); i++ {
		switch r := rs[i]; {
		case r == '\n':
			rows = append(rows, nil)
		case r == 0x1b && i+1 < len(rs) && rs[i+1] == '[':
			j := i + 2
			for j < len(rs) && (rs[j] < 0x40 || rs[j] > 0x7e) {
				j++
			}
			if j < len(rs) && rs[j] == 'm' {
				at.sgr(string(rs[i+2 : j]))
			}
			i = j
		case r == 0x1b && i+1 < len(rs) && rs[i+1] == ']': // OSC up to BEL or ESC \
			j := i + 2
			for j < len(rs) && rs[j] != 0x07 && rs[j] != 0x1b {
				j++
			}
			if j < len(rs) && rs[j] == 0x1b {
				j++
			}
			i = j
		case r < 0x20 || r == 0x7f:
		default:
			rows[len(rows)-1] = append(rows[len(rows)-1], cell{r, at})
		}
	}
	return rows
}

var plainColour = regexp.MustCompile(`^[39][0-7]$`)

// sgr applies one SGR sequence.
func (a *sgrState) sgr(params string) {
	p := strings.Split(params, ";")
	for i := 0; i < len(p); i++ {
		switch p[i] {
		case "", "0":
			*a = sgrState{}
		case "2":
			a.dim = true
		case "22":
			a.dim = false
		case "7":
			a.rev = true
		case "27":
			a.rev = false
		case "39":
			a.fg = ""
		case "38", "48", "58":
			from := i
			if i+1 < len(p) && p[i+1] == "5" {
				i += 2
			} else if i+1 < len(p) && p[i+1] == "2" {
				i += 4
			}
			if p[from] == "38" {
				a.fg = strings.Join(p[from:min(i+1, len(p))], ";")
			}
		default:
			if plainColour.MatchString(p[i]) {
				a.fg = p[i]
			}
		}
	}
}

func plain(row []cell) string {
	var b strings.Builder
	for _, c := range row {
		b.WriteRune(c.r)
	}
	return b.String()
}

// typed is what somebody typed into the input box: its characters without the dim placeholder or completion and
// without the reversed cursor that stands on the first character of one.
func typed(cells []cell) string {
	var b strings.Builder
	for i, c := range cells {
		if c.dim || (c.rev && i+1 < len(cells) && cells[i+1].dim) {
			continue
		}
		b.WriteRune(c.r)
	}
	return b.String()
}

// view is what one screen says.
type view struct {
	box     bool   // the input box is on the screen and the cursor is in it
	shell   bool   // its prompt is "!", not "❯"
	clipped bool   // it is taller than the pane lets it be: only its last rows show
	text    string // typed text in it, white space dropped
	dialog  bool   // a question waits for an answer, with or without the box
}

func (v view) empty() bool { return v.box && !v.shell && !v.clipped && v.text == "" }

var (
	focusRe   = regexp.MustCompile(`^\s*❯ *[0-9]+\. `)    // ReplyGuard: the focused option of a dialog
	optionRe  = regexp.MustCompile(`^\s+(❯ *)?[0-9]+\. `) // any option
	moreRe    = regexp.MustCompile(`^ [↑↓] [0-9]+ m`)     // "more lines", also cut: "↑ 23 mor…"
	clippedRe = regexp.MustCompile(`^─+ ↑ [0-9]+ more ─`)

	// hintRe is the hint line of a dialog, read over the whole screen without white space: a narrow pane wraps it, a very
	// narrow one in the middle of a word.
	hintRe = regexp.MustCompile(`(?i)enterto(confirm|select|submit|save|continue)|escto(cancel|decline|close|exit|goback)|tonavigate`)
)

// waiting are the lines Claude puts above the box while a dialog waits and the box takes the keys, white space dropped.
var waiting = []string{"Sendorclearyourmessagetoanswer", "Youcananswerinamoment",
	"Claudehasaquestionforyou.Itshowsonceyousendorclearwhatyou'retyping."} // a plan

// waitingTail may follow the first of them.
const waitingTail = "·ctrl+stostash"

// noticeRows is how many rows of notices Claude draws between the waiting line and the box (recorded: the effort, the
// undo hint, the end of a wrapped line).
const noticeRows = 3

// asideRows is how far above the box a waiting line is looked for: wrapped in a pane of 10 columns the longest takes 11 rows.
const asideRows = 11 + noticeRows

// asideAbove reports that a dialog is put aside: rows, the non-blank ones above the box, hold a whole waiting line close
// to the box. A narrow pane wraps it or cuts it with "…"; the start of the sentence alone is Claude's own prose.
func asideAbove(rows []string) bool {
	for i := range rows {
		line := ""
		for k := i; k < len(rows); k++ {
			line += squeeze(rows[k])
			if len(rows)-1-k > noticeRows {
				continue
			}
			start, cut := strings.CutSuffix(line, "…")
			for _, w := range waiting {
				if line == w || strings.HasPrefix(line, w+"·") || cut && start != "" && strings.HasPrefix(w+waitingTail, start) {
					return true
				}
			}
		}
	}
	return false
}

// dialogRow reports a row only a dialog or a panel has: an option, the count of the rows that do not fit, the top edge of
// a panel such as /model.
func dialogRow(row string) bool {
	return optionRe.MatchString(row) || focusRe.MatchString(row) || moreRe.MatchString(row) || strings.HasPrefix(row, "▔▔▔")
}

func isRule(row string) bool { return strings.HasPrefix(row, "─") }

// coveredRule reports that row is the upper rule of the box with the name of the session over the whole of it, " a long na… ─" (Claude
// 2.1.357), and below the lower one. The rule of InputBoxAwk.kt and jarvismail.screen_facts, on the same screens
// (tools/jarvis/fixtures/input-box.json): a blank before the name, " ─" at the end in the colour of the lower rule, which is not the default
// one, nothing but "─" in the lower rule, and half of its length (a letter takes two columns at most). Only the row right above the sign
// of the box may be one.
func coveredRule(row, below []cell) bool {
	row, below = trimBlank(row), trimBlank(below)
	n := len(row)
	return n >= 3 && row[0].r == ' ' && row[n-1].r == '─' && row[n-2].r == ' ' && len(below) > 0 && strings.Trim(plain(below), "─") == "" &&
		below[0].fg != "" && below[0].fg == row[n-1].fg && 2*n >= len(below)
}

func trimBlank(row []cell) []cell {
	for len(row) > 0 && row[len(row)-1].r == ' ' {
		row = row[:len(row)-1]
	}
	return row
}

// readScreen finds the input box, the lowest one, and any dialog. The box is a rule, a row that starts with "❯" and a
// no-break space, and a rule below it (ReplyGuard); the cursor must be in it, so a box in some printed text is none.
// Claude indents everything but its own rules, so another rule at column 0 above the box is the top of a panel. A long name of the
// session may cover the upper rule of the box, only that one (coveredRule).
func readScreen(rows string, curY int) view {
	cells := parseRows(rows)
	lines := make([]string, len(cells))
	for i, c := range cells {
		lines[i] = plain(c)
	}
	top, bottom := -1, -1
	var v view
	for i := len(lines) - 2; i >= 0 && top < 0; i-- {
		covered := !isRule(lines[i])
		clip := clippedRe.MatchString(lines[i])
		shell := strings.HasPrefix(lines[i+1], "!\u00a0")
		if !clip && !shell && !strings.HasPrefix(lines[i+1], "❯\u00a0") {
			continue
		}
		for j := i + 1; j < len(lines); j++ {
			if isRule(lines[j]) {
				if curY > i && curY < j && (!covered || coveredRule(cells[i], cells[j])) {
					top, bottom = i, j
					v = view{box: true, shell: shell, clipped: clip}
				}
				break
			}
		}
	}
	if !v.box {
		v.dialog = hintRe.MatchString(squeeze(strings.Join(lines, ""))) || slices.ContainsFunc(lines, dialogRow)
		return v
	}
	var in []cell
	for i := top + 1; i < bottom; i++ {
		row := cells[i]
		if i == top+1 && !v.clipped {
			row = row[2:]
		}
		in = append(in, row...)
	}
	v.text = squeeze(typed(in))
	var above []string // the non-blank rows between the box and the next rule above it, the nearest first
	panel, ruled := false, false
	for i := top - 1; i >= 0 && !ruled; i-- {
		if strings.TrimSpace(lines[i]) == "" {
			continue
		}
		ruled = isRule(lines[i])
		above = append(above, lines[i])
		panel = panel || optionRe.MatchString(lines[i]) || moreRe.MatchString(lines[i]) || strings.HasPrefix(lines[i], "╌╌╌")
	}
	above = above[:min(len(above), asideRows)]
	slices.Reverse(above)
	v.dialog = ruled && panel || asideAbove(above)
	return v
}

func squeeze(s string) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsSpace(r) {
			return -1
		}
		return r
	}, s)
}

// pastedRe is the marker the box shows for a long paste, white space dropped.
var pastedRe = regexp.MustCompile(`^\[Pastedtext#[0-9]+(?:\+([0-9]+)lines?)?\]$`)

// markerMin: Claude shows a text of one row as a marker when it is longer than about 800 characters (measured: 660 are
// shown, 900 are not). The marker says nothing else about it, so a short text is never taken for one.
const markerMin = 400

// holds reports that the box shows exactly text and nothing else.
func (v view) holds(text string) bool {
	if !v.box || v.text == "" && !v.shell {
		return false
	}
	shown := v.text
	if v.shell { // a "!" at the start became the prompt of the box
		shown = "!" + shown
	}
	if m := pastedRe.FindStringSubmatch(shown); m != nil {
		n := 0
		if m[1] != "" {
			n, _ = strconv.Atoi(m[1])
		}
		if n == strings.Count(text, "\n") && (n > 0 || len(text) >= markerMin) {
			return true
		}
	}
	want, got := fold(text, shown)
	if v.clipped {
		return got != "" && strings.HasSuffix(want, got)
	}
	return got == want
}

// left reports that text is no longer in the box: the box is empty, or it shows something else (a draft Claude had put
// aside comes back after a message went out). A part of the text is not something else: after a "\" at its end Enter
// is a new line in the box, and the backslash is gone from it.
func (v view) left(text string) bool {
	if !v.box || v.shell || v.clipped {
		return false
	}
	if v.text == "" {
		return true
	}
	want, got := fold(text, v.text)
	return !v.holds(text) && want != "" && got != "" && !strings.Contains(got, want) && !strings.Contains(want, got)
}

// fold makes the sent text and the shown one comparable: letters, digits, punctuation and the +<=>$ kind of symbols
// only. Emoji, marks and invisible characters are dropped, their cells differ between terminals. Claude composes
// what it shows (NFC), so when the sent text holds something that composition changes, only ASCII is compared.
func fold(sent, shown string) (string, string) {
	ascii := strings.ContainsFunc(sent, composes)
	f := func(s string) string {
		var b strings.Builder
		rs := []rune(s)
		for i, r := range rs {
			if ascii && (r > unicode.MaxASCII || i+1 < len(rs) && composes(rs[i+1])) {
				continue
			}
			if unicode.In(r, unicode.L, unicode.N, unicode.P, unicode.Sm, unicode.Sc) {
				b.WriteRune(r)
			}
		}
		return b.String()
	}
	return f(sent), f(shown)
}

// composes reports a character NFC joins with its neighbour or replaces.
func composes(r rune) bool {
	return unicode.In(r, unicode.Mn, unicode.Mc) || r >= 0x1100 && r <= 0x11ff || r == 0x2126 || r == 0x212a ||
		r == 0x212b || r >= 0xf900 && r <= 0xfaff
}
