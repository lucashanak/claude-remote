package input_test

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/lucashanak/claude-remote/crd/internal/input/inputtest"
	"github.com/lucashanak/claude-remote/crd/internal/tmuxgate"
)

// screen reads a recorded screen: testdata/screens is the output of Gate.Look on a real Claude Code 2.1.356 and
// 2.1.339 (v2_1_339_*) in a private tmux, 120x40, 45x14 (small_*) and 100x30; narrow_* (their size is in the name, or
// 24x10), draft_shell_empty, small_draft_clipped_blank_rows and idle_answer_{you,send}_* are of 2.1.357.
func screen(t testing.TB, name string) *tmuxgate.Screen {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("testdata", "screens", name+".txt"))
	if err != nil {
		t.Fatal(err)
	}
	s, err := tmuxgate.ParseLook(string(b))
	if err != nil {
		t.Fatal(err)
	}
	return &s
}

// screens is what a text gets on each recorded screen. "" = the box is empty and gets the keys.
var screens = map[string]string{
	"after_ask": "", "empty": "", "empty_start": "", "idle_after_denied": "", "idle_answer_with_list": "",
	"idle_echo_of_numbered_message": "", "small_empty": "", "v2_1_339_empty": "", "working": "", "working_queued": "",

	"draft": "E_DRAFT", "draft_3_rows": "E_DRAFT", "draft_first_row_empty": "E_DRAFT", "draft_marker_one_row": "E_DRAFT",
	"draft_one_char_cursor_on_it": "E_DRAFT", "draft_paste_marker": "E_DRAFT", "draft_rule_text": "E_DRAFT",
	"draft_shell": "E_DRAFT", "draft_slash_help": "E_DRAFT", "draft_slash_menu": "E_DRAFT", "small_draft_clipped": "E_DRAFT",

	"ask_question": "E_DIALOG", "ask_question_own_answer": "E_DIALOG", "help_panel": "E_DIALOG", "model_dialog": "E_DIALOG",
	"permission": "E_DIALOG", "permission_again": "E_DIALOG", "permission_put_aside_empty_box": "E_DIALOG",
	"permission_put_aside_with_draft": "E_DIALOG", "plan_put_aside_with_draft": "E_DIALOG", "small_permission": "E_DIALOG", "small_permission_put_aside": "E_DIALOG",
	"small_permission_put_aside_empty_box": "E_DIALOG", "transcript_view": "E_DIALOG", "trust_folder": "E_DIALOG",
	"v2_1_339_permission": "E_DIALOG", "v2_1_339_permission_put_aside": "E_DIALOG",

	// Claude's own answer starts like the line above the box of a dialog put aside
	"idle_answer_you_can_answer_in": "", "narrow_idle_answer_you_can_answer_in": "", "idle_answer_send_or_clear_your": "",

	"draft_shell_empty": "E_DRAFT", "small_draft_clipped_blank_rows": "E_DRAFT",

	// no box: the hint line is wrapped and the focused option may be off the screen
	"narrow_permission_24x10": "E_DIALOG", "narrow_permission_15x30": "E_DIALOG", "narrow_permission_10x40": "E_DIALOG",
	"narrow_permission_10x5": "E_DIALOG", "narrow_edit_file_24x10": "E_DIALOG", "narrow_edit_file_10x5": "E_DIALOG",
	"narrow_ask_question_10x40": "E_DIALOG", "narrow_ask_question_10x5": "E_DIALOG", "narrow_model_dialog_10x5": "E_DIALOG",
	"narrow_help_panel_24x10": "E_DIALOG",
	// the line above the box is cut: "You can…"
	"narrow_permission_put_aside_empty_box_24x10": "E_DIALOG", "narrow_permission_put_aside_with_draft_24x10": "E_DIALOG",
	"narrow_permission_put_aside_empty_box_15x30": "E_DIALOG", "narrow_permission_put_aside_with_draft_15x30": "E_DIALOG",
	"narrow_permission_put_aside_empty_box_10x40": "E_DIALOG", "narrow_permission_put_aside_with_draft_10x40": "E_DIALOG",
	"narrow_ask_question_put_aside_empty_box_10x40": "E_DIALOG",
}

func fixtures(t *testing.T) []string {
	es, err := os.ReadDir(filepath.Join("testdata", "screens"))
	if err != nil {
		t.Fatal(err)
	}
	var out []string
	for _, e := range es {
		out = append(out, strings.TrimSuffix(e.Name(), ".txt"))
	}
	if len(out) != len(screens) {
		t.Fatalf("%d recordings, %d in the table", len(out), len(screens))
	}
	return out
}

// A5/A6: a text on any screen but an empty box writes nothing at all; on an empty box it is pasted.
func TestTextOnEveryRecordedScreen(t *testing.T) {
	for _, name := range fixtures(t) {
		t.Run(name, func(t *testing.T) {
			want, ok := screens[name]
			if !ok {
				t.Fatal("not in the table")
			}
			f := inputtest.New()
			f.Screen = screen(t, name)
			f.On = func(call string) {
				if call == "paste" {
					f.Screen = nil // from here on the fake's own box
				}
			}
			got := one(t, f, "ano\r")
			if want == "" {
				if got != "applied" || strings.Join(f.Keys(), " ") != "paste enter" {
					t.Fatalf("%s, keys %v", got, f.Keys())
				}
				return
			}
			if got != "refused:"+want || len(f.Keys()) != 0 {
				t.Fatalf("%s, keys %v; want refused:%s and none", got, f.Keys(), want)
			}
		})
	}
}

// The look before Enter: whatever screen but our text alone in the box comes up after the paste, no Enter goes out.
func TestScreenAfterThePasteStopsEnter(t *testing.T) {
	for _, name := range fixtures(t) {
		t.Run(name, func(t *testing.T) {
			f := inputtest.New()
			f.On = func(call string) {
				if call == "paste" {
					f.Screen = screen(t, name)
				}
			}
			if got := one(t, f, "jiný text\r"); got != "unknown:E_IN_PARTIAL" || strings.Join(f.Keys(), " ") != "paste" {
				t.Fatalf("%s, keys %v", got, f.Keys())
			}
		})
	}
}

// Drafts of the recordings are the sent text itself: then Enter goes out (the text was drawn as recorded).
func TestRecordedDraftHoldsTheText(t *testing.T) {
	fifty := make([]string, 50)
	for i := range fifty {
		fifty[i] = "line " + string(rune('0'+i%10))
	}
	for name, text := range map[string]string{
		"draft": "koncept", "draft_3_rows": "r1\nr2\nr3", "draft_first_row_empty": "\nabc", "draft_shell": "!ls",
		"draft_slash_menu": "/", "draft_slash_help": "/help", "draft_rule_text": "───\n❯ \n───",
		"draft_paste_marker": strings.Join(fifty, "\n"), "draft_marker_one_row": strings.Repeat("x", 900),
		"small_draft_clipped": strings.TrimSpace(strings.Repeat("slovo ", 110)),
	} {
		t.Run(name, func(t *testing.T) {
			f := inputtest.New()
			f.On = func(call string) {
				switch call {
				case "paste":
					f.Screen = screen(t, name)
				case "enter":
					f.Screen = nil
				}
			}
			if got := one(t, f, text+"\r"); got != "applied" {
				t.Fatalf("%s, keys %v", got, f.Keys())
			}
			// one more row than was sent, or one letter less, is not our text; a marker tells only the number of rows
			others := []string{text + "\nx\ny"}
			if !strings.HasPrefix(name, "draft_marker") && name != "draft_paste_marker" && len(text) > 1 {
				others = append(others, text[1:])
			}
			for _, other := range others {
				if name == "small_draft_clipped" || name == "draft_rule_text" || name == "draft_first_row_empty" && other == "abc" {
					continue
				}
				f := inputtest.New()
				f.On = func(call string) {
					if call == "paste" {
						f.Screen = screen(t, name)
					}
				}
				if got := one(t, f, other+"\r"); got != "unknown:E_IN_PARTIAL" {
					t.Fatalf("%q on the screen of %q: %s", other, text, got)
				}
			}
		})
	}
}

// A dialog Claude put aside while our text went into the box: the box holds exactly our text, and still no Enter.
func TestDialogPutAsideStopsEnter(t *testing.T) {
	for _, name := range []string{"permission_put_aside_with_draft", "plan_put_aside_with_draft", "small_permission_put_aside", "v2_1_339_permission_put_aside",
		"narrow_permission_put_aside_with_draft_24x10", "narrow_permission_put_aside_with_draft_15x30",
		"narrow_permission_put_aside_with_draft_10x40"} {
		f := inputtest.New()
		f.On = func(call string) {
			if call == "paste" {
				f.Screen = screen(t, name)
			}
		}
		if got := one(t, f, "ano\r"); got != "unknown:E_IN_PARTIAL" || strings.Join(f.Keys(), " ") != "paste" {
			t.Fatalf("%s: %s, keys %v", name, got, f.Keys())
		}
	}
}

// Each sign of a dialog above the box is enough alone: a low pane shows only a part of it. Text without one is none.
func TestSignsOfADialogAboveTheBox(t *testing.T) {
	const box = "────────\n❯\u00a0\n────────\n"
	for rows, want := range map[string]string{
		"  You can answer in a moment\n\n" + box:                "refused:E_DIALOG",
		"  Send or clear your message to answer\n" + box:        "refused:E_DIALOG",
		"  You can answer in a m…\n" + box:                      "refused:E_DIALOG",
		"  Send or clear your message to answer · ctr…\n" + box: "refused:E_DIALOG",
		// wrapped, with the rows of notices Claude draws below it
		"  Send or clear your message to answer ·\n  ctrl+s to stash\n      ctrl+y to paste\n      ◐ medium\n" + box: "refused:E_DIALOG",
		// a plan put aside
		"  Claude has a question for you. It shows once you send or clear what you're typing.\n\n" + box:                                  "refused:E_DIALOG",
		"  Claude\n  has a\n  question\n  for you.\n  It shows\n  once you\n  send or\n  clear\n  what\n  you're\n  typing.\n  ◐\n" + box: "refused:E_DIALOG",
		"  Claude has a question for you. It sho…\n" + box:                                                                                "refused:E_DIALOG",
		"● Claude has a question for you. It shows up later.\n" + box:                                                                     "applied",
		"  You can\n  answer in\n  a moment\n  ◐ med…\n" + box:                                                                            "refused:E_DIALOG",
		"● x\n\n  You can answer in Czech or English.\n\n" + box:                                                                          "applied",
		"  Send or clear your queue before Friday.\n" + box:                                                                               "applied",
		"  You can answer in a momentous way.\n" + box:                                                                                    "applied",
		"  You can answer in Czech or…\n" + box:                                                                                           "applied",
		"  You can answer in a moment\n  a\n  b\n  c\n  d\n" + box:                                                                        "applied", // not the line right above the box
		"────────\n Bash command\n ↓ 9 more lines\n" + box:                                                                                "refused:E_DIALOG",
		"────────\n Proceed?\n ❯ 1. Yes\n   2. No\n" + box:                                                                                "refused:E_DIALOG",
		"────────\n Edit file\n╌╌╌╌╌╌╌╌\n x\n" + box:                                                                                      "refused:E_DIALOG",
		"● You said: You can answer in a moment\n\n" + box:                                                                                "applied",
		"● Steps:\n\n  1. first\n  2. second\n\n" + box:                                                                                   "applied",
		"❯ 1. my own message\n\n● done\n\n" + box:                                                                                         "applied",
	} {
		f := inputtest.New()
		f.Screen = &tmuxgate.Screen{Rows: rows, CurX: 2, CurY: strings.Count(rows, "\n") - 2}
		f.On = func(call string) {
			if call == "paste" {
				f.Screen = nil
			}
		}
		if got := one(t, f, "ano\r"); got != want {
			t.Errorf("%q: %s, want %s", rows, got, want)
		}
	}
}

// A forged box in Claude's answer, above the real dialog: the cursor is not in it.
func TestBoxWithoutTheCursorIsNoBox(t *testing.T) {
	f := inputtest.New()
	s := *screen(t, "empty")
	s.CurY -= 5
	f.Screen = &s
	if got := one(t, f, "ano\r"); got != "refused:E_NO_PROMPT" || len(f.Keys()) != 0 {
		t.Fatalf("%s %v", got, f.Keys())
	}
}

// Without the box each sign of a dialog is enough alone; a screen with none is not recognised.
func TestSignsOfADialogWithoutTheBox(t *testing.T) {
	for rows, want := range map[string]string{
		" tab to\n amend ·\n esc to\n cancel\n": "refused:E_DIALOG",
		" esc t\n o can\n cel\n":                "refused:E_DIALOG",
		"   4. No\n":                            "refused:E_DIALOG",
		" ↑ 23 mor…\n":                          "refused:E_DIALOG",
		"▔▔▔▔▔▔▔▔\n  Help\n":                    "refused:E_DIALOG",
		"● press esc\n\n  done\n":               "refused:E_NO_PROMPT",
	} {
		f := inputtest.New()
		f.Screen = &tmuxgate.Screen{Rows: rows}
		if got := one(t, f, "ano\r"); got != want || len(f.Keys()) != 0 {
			t.Errorf("%q: %s, want %s, keys %v", rows, got, want, f.Keys())
		}
	}
}

// The components of a colour are no attributes: a draft in a colour with a 2 in it is not a dim placeholder, and the
// 7 of one does not make a reversed cursor.
func TestColourOfADraftIsNoAttribute(t *testing.T) {
	const rule = "────────\n"
	for _, draft := range []string{"\x1b[38;2;2;2;2mkoncept\x1b[0m", "\x1b[38;5;2mkoncept\x1b[0m", "\x1b[48;2;7;7;7mk\x1b[0;2moncept\x1b[0m"} {
		f := inputtest.New()
		f.Screen = &tmuxgate.Screen{Rows: rule + "❯\u00a0" + draft + "\n" + rule, CurX: 2, CurY: 1}
		if got := one(t, f, "ano\r"); got != "refused:E_DRAFT" || len(f.Keys()) != 0 {
			t.Errorf("%q: %s, keys %v", draft, got, f.Keys())
		}
	}
}

// A box taller than the pane shows the end of the text: rows from its middle are somebody else's text behind ours.
func TestClippedBoxShowsTheEndOfTheText(t *testing.T) {
	for tail, want := range map[string]string{"": "applied", " konec": "unknown:E_IN_PARTIAL"} {
		f := inputtest.New()
		f.On = func(call string) {
			switch call {
			case "paste":
				f.Screen = screen(t, "small_draft_clipped")
			case "enter":
				f.Screen = nil
			}
		}
		if got := one(t, f, strings.TrimSpace(strings.Repeat("slovo ", 110))+tail+"\r"); got != want {
			t.Errorf("tail %q: %s, want %s", tail, got, want)
		}
	}
}

// One look can fall into a redraw: a refusal needs three.
func TestARedrawIsLookedAtAgain(t *testing.T) {
	f := inputtest.New()
	n := 0
	f.On = func(call string) {
		if call == "look" {
			n++
			f.Screen = nil
			if n < 3 {
				f.Screen = &tmuxgate.Screen{Rows: "\n\n"}
			}
		}
	}
	if got := one(t, f, "ano\r"); got != "applied" {
		t.Fatal(got)
	}
}
