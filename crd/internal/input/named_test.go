package input_test

import (
	"encoding/json"
	"os"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/input/inputtest"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// The session's name in the upper rule of the box, on the screens the app and Jarvis read by the same rule (InputBoxAwkTest,
// test_jarvismail.py): what is a box there is one here, and nothing else.
func TestTheNameInTheUpperRule(t *testing.T) {
	b, err := os.ReadFile("../../../tools/jarvis/fixtures/input-box.json")
	if err != nil {
		t.Fatal(err)
	}
	var all []struct {
		Name, Screen, Text string
		Box                bool
	}
	if err := json.Unmarshal(b, &all); err != nil || len(all) < 65 {
		t.Fatal(len(all), err)
	}
	for _, v := range all {
		want := "applied"
		if v.Text != "" {
			want = "refused:E_DRAFT"
		}
		f := inputtest.New()
		f.Screen = named(v.Screen)
		f.On = func(call string) {
			if call == "paste" {
				f.Screen = nil
			}
		}
		got := one(t, f, "ano\r")
		if v.Box && got != want || !v.Box && (!strings.HasPrefix(got, "refused:") || len(f.Keys()) != 0) {
			t.Errorf("%s: %s, box %v", v.Name, got, v.Box)
		}
	}
}

// named is rows with the cursor behind the last sign of a box.
func named(rows string) *tmuxgate.Screen {
	return &tmuxgate.Screen{Rows: rows + "\n", CurX: 2, CurY: strings.Count(rows[:max(0, strings.LastIndex(rows, "❯"))], "\n")}
}

const (
	grey    = "\x1b[38;5;244m"
	longTop = "\x1b[38;5;114m " + grey + "Another Claude session sent a message: <teammate-message… ─\n"
	bottom  = grey + "────────────────────────────────────────────────────────────\n\x1b[39m"
	list    = "\x1b[39m● Pick one:\n\n  1. First thing\n  2. Second thing\n\n"
)

// From use (27. 12. 2026): a long name, and a numbered list in the answer above it, were taken for a dialog. A real dialog, a draft and a
// text that only looks like the box are still none.
func TestAListAboveTheBoxOfALongName(t *testing.T) {
	const ask = "● Quoted:\n" + longTop + "\x1b[39m❯\u00a0\n" + bottom + "────────────────────\n Bash command\n touch x\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n esc to cancel\n"
	for name, tc := range map[string]struct{ rows, want string }{
		"empty":      {list + longTop + "\x1b[39m❯\u00a0\n" + bottom, "applied"},
		"shell":      {list + longTop + "\x1b[39m!\u00a0\n" + bottom, "refused:E_DRAFT"},
		"draft":      {list + longTop + "\x1b[39m❯\u00a0rozepsáno\n" + bottom, "refused:E_DRAFT"},
		"put aside":  {list + "  You can answer in a moment\n\n" + longTop + "\x1b[39m❯\u00a0\n" + bottom, "refused:E_DIALOG"},
		"dialog":     {list + "────────────────────\n Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n esc to cancel\n" + longTop, "refused:E_DIALOG"},
		"imitated":   {ask, "refused:E_DIALOG"},
		"no colours": {list + " Another Claude session sent a message… ─\n❯\u00a0\n────────────────────\n", "refused:E_DIALOG"},
		// the name excuses the rule of the box only: another one above it is still the top of a panel
		"panel":              {"────────────────────\n  1. a\n  2. b\n" + longTop + "\x1b[39m❯\u00a0\n" + bottom, "refused:E_DIALOG"},
		"a name over a list": {longTop + list + "\x1b[39m" + bottom + "❯\u00a0\n" + bottom, "applied"},
	} {
		f := inputtest.New()
		f.Screen = named(tc.rows)
		if name == "shell" {
			f.Screen.CurY = strings.Count(tc.rows[:strings.Index(tc.rows, "!")], "\n")
		}
		f.On = func(call string) {
			if call == "paste" {
				f.Screen = nil
			}
		}
		if got := one(t, f, "ano\r"); got != tc.want {
			t.Errorf("%s: %s, want %s", name, got, tc.want)
		}
	}
}
