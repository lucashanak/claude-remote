package term

import "github.com/lucashanak/claude-remote/crd/internal/tmuxgate"

// The parsers fuzz_test.go fuzzes (12 §6.4: that file knows none of their names).
func init() {
	fuzzed.Keys = func(b []byte) (out []fuzzPart, code string) {
		ops, code := parseKeys(b)
		for _, o := range ops {
			out = append(out, fuzzPart{Text: o.text, Name: o.key})
		}
		return out, code
	}
	fuzzed.Mouse = func(b []byte, cols, rows int) bool {
		_, ok := parseMouse(b, fuzzClient(cols, rows))
		return ok
	}
	fuzzed.Reply = func(b []byte) bool { return replyKind(b) != "" }
	fuzzed.Clean = cleanPaste
	fuzzed.Cut = func(reads [][]byte) (out []byte) {
		var p tap
		for _, r := range reads {
			p.feed(r, 40, func(k tapKind, d []byte) {
				if k == tapData {
					out = append(out, d...)
				}
			})
		}
		return append(out, p.held...)
	}
}

func fuzzClient(cols, rows int) *tmuxgate.TermClient {
	return &tmuxgate.TermClient{Cols: cols, Rows: rows, WinCols: cols, WinRows: rows - 1, StatusRows: 1,
		Panes: [][4]int{{0, 0, cols - 1, rows - 2}}}
}
