package tmuxgate

import (
	"cmp"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/lucashanak/claude-remote/crd/internal/crp"
	"github.com/lucashanak/claude-remote/crd/internal/testenv"
)

// noBox are the recorded screens without Claude's input box; every other one shows it, also with a dialog put aside above it.
var noBox = strings.Fields(`ask_question ask_question_own_answer help_panel model_dialog narrow_ask_question_10x40
	narrow_ask_question_10x5 narrow_edit_file_10x5 narrow_edit_file_24x10 narrow_help_panel_24x10 narrow_model_dialog_10x5
	narrow_permission_10x40 narrow_permission_10x5 narrow_permission_15x30 narrow_permission_24x10 permission permission_again
	small_permission transcript_view trust_folder v2_1_339_permission`)

var (
	sizeInName = regexp.MustCompile(`(\d+)x(\d+)$`)
	sgrOrLink  = regexp.MustCompile(`\x1b\[[0-9;]*m|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)`)
)

// dialogs are the recorded screens with a dialog that has the keys and shows its sign, and what the client says of each: rows
// above the options and some of the options. In a very
// narrow pane, or in the question about a folder, there is no sign on an option: nothing is said of those.
var dialogs = map[string]string{
	"ask_question":            "Ask Colour\nWhich colour\n2 Blue\n3 Type something else",
	"ask_question_own_answer": "Ask Colour\nWhich colour\n1 Red\n2 Blue",
	"model_dialog":            "Select model\nYour pick is the default for new sessions For other models use model\n5 Haiku Haiku 5 5 Fastest for quick answers 0 10 0 50 per Mtok 0 50 2 50 for prompts",
	"permission":              "Bash command\nmake file\ntouch srv demo APPROVED\nDo you want to proceed\n4 No",
	"permission_again":        "Bash command\nmake file\ntouch srv demo APPROVED\nDo you want to proceed\n4 No",
	"small_permission":        "Do you want to proceed\n4 No", // its top edge is out of sight
	"v2_1_339_permission":     "Bash command\nDo you want to proceed\n4 No",
}

// A key goes into the pane exactly when a recorded screen of Claude shows what the user saw; one that says nothing always does.
func TestBoxOfTheRecordedScreens(t *testing.T) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "s")
	do := func(args ...string) string {
		t.Helper()
		out, err := testenv.Tmux(t, sock, args...)
		if err != nil {
			t.Fatal(args, out)
		}
		return strings.TrimSpace(out)
	}
	files, _ := filepath.Glob("../input/testdata/screens/*.txt")
	if len(files) != 59 {
		t.Fatalf("%d screens", len(files))
	}
	g, sums := &Gate{Sock: sock}, map[string]string{}
	for i, f := range files {
		name := strings.TrimSuffix(filepath.Base(f), ".txt")
		raw, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		_, body, _ := strings.Cut(string(raw), "\n")
		rows := strings.Split(strings.TrimSuffix(body, "\n"), "\n")
		w, h := 10, max(len(rows), 3)
		for _, l := range rows {
			w = max(w, len([]rune(sgrOrLink.ReplaceAllString(l, ""))))
		}
		if m := sizeInName.FindStringSubmatch(name); m != nil {
			_, _ = fmt.Sscan(m[1]+" "+m[2], &w, &h)
		}
		if len(rows) > h {
			rows = rows[:h]
		}
		scr, in := filepath.Join(r.Dir, "scr"), filepath.Join(r.Dir, fmt.Sprint("in", i))
		if err := os.WriteFile(scr, []byte(strings.Join(rows, "\r\n")), 0o600); err != nil {
			t.Fatal(err)
		}
		ses := fmt.Sprint("s", i)
		do("new-session", "-d", "-s", ses, "-x", fmt.Sprint(w), "-y", fmt.Sprint(h+1), "bash -c 'stty raw -echo; cat "+scr+"; exec cat > "+in+"'")
		until(t, name, func() bool { _, err := os.Stat(in); return err == nil })
		whole, sum := DialogSum(strings.Split(sgrOrLink.ReplaceAllString(strings.Join(rows, "\n"), ""), "\n"))
		if _, dialog := dialogs[name]; (sum != "") != dialog || (whole == crp.SeePart) != (name == "small_permission") {
			t.Errorf("%s: %s %q", name, whole, sum)
		}
		sums[name] = sum
		whole = cmp.Or(whole, crp.SeeDialog)
		half := map[string]string{crp.SeeDialog: crp.SeePart, crp.SeePart: crp.SeeDialog}[whole]
		var seen []bool
		for _, see := range [][2]string{{crp.SeeBox}, {crp.SeeNone}, {whole, cmp.Or(dialogs[name], dialogs["permission"])},
			{half, cmp.Or(dialogs[name], dialogs["permission"])}, {whole, "Bash command\nmake file\ntouch srv demo OTHER\nDo you want to proceed"}, {}} {
			ok, err := g.TermWrite(TermWrite{Pane: do("display-message", "-p", "-t", ses+":", "#{pane_id}"), Buf: "crp-in-0123456789abcdef",
				Text: []byte("1"), See: see[0], Saw: see[1], Sum: map[bool]string{true: sum}[see[1] != ""]})
			if err != nil && !(see[0] != "" && errors.Is(err, ErrNotSeen)) {
				t.Fatal(name, err)
			}
			seen = append(seen, ok)
		}
		_, dialog := dialogs[name]
		if want := []bool{!slices.Contains(noBox, name), !dialog, sum != "", false, false, true}; !slices.Equal(seen, want) {
			t.Errorf("%s: typed %v, want %v (box, none, its dialog, as if it were whole or cut the other way, another one, nothing said)", name, seen, want)
		}
		want := strings.Repeat("1", len(slices.DeleteFunc(slices.Clone(seen), func(b bool) bool { return !b })))
		until(t, name+" typed", func() bool { b, _ := os.ReadFile(in); return string(b) == want })
	}
	if out := do("list-buffers"); out != "" {
		t.Error("buffers", out)
	}
	if sums["ask_question"] != sums["ask_question_own_answer"] {
		t.Error("the pointer or an answer of one's own makes another dialog of it")
	}
}

func until(t *testing.T, what string, f func() bool) {
	t.Helper()
	for end := time.Now().Add(10 * time.Second); !f(); time.Sleep(2 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatal("timed out: " + what)
		}
	}
}

// A pane that is not ready is told apart from another screen, whatever is on it.
func TestNotSeenIsNotNotReady(t *testing.T) {
	testenv.RequireTmux(t)
	sock := testenv.NewRoot(t).GuardedSocket()
	testenv.StartTmux(t, sock, "s")
	g := &Gate{Sock: sock}
	w := TermWrite{Pane: "%0", Keys: []string{"Enter"}, See: crp.SeeBox}
	if ok, err := g.TermWrite(w); ok || !errors.Is(err, ErrNotSeen) {
		t.Fatal(ok, err)
	}
	if out, err := testenv.Tmux(t, sock, "select-pane", "-d", "-t", "%0"); err != nil {
		t.Fatal(out)
	}
	if ok, err := g.TermWrite(w); ok || err != nil {
		t.Fatal(ok, err)
	}
}

// The text is in tmux before the question: load-buffer waits for stdin, and behind the question the pane would go on drawing.
func TestTheTextIsLoadedBeforeTheQuestion(t *testing.T) {
	out := filepath.Join(t.TempDir(), "argv")
	fakeTmux(t, "tmux 3.5a", `printf '%s\n' "$@" > `+out+"\necho W0:0:0")
	g := &Gate{Sock: testenv.NewRoot(t).GuardedSocket()}
	for _, see := range []string{"", crp.SeeBox} {
		if ok, err := g.TermWrite(TermWrite{Pane: "%1", Buf: "crp-in-0123456789abcdef", Text: []byte("x"), Keys: []string{"Enter"}, See: see}); !ok || err != nil {
			t.Fatal(ok, err)
		}
		b, _ := os.ReadFile(out)
		argv := strings.Split(strings.TrimSpace(string(b)), "\n")
		at := slices.Index(argv, "load-buffer")
		if at < 0 || len(argv) != at+12 || strings.Join(argv[at:at+9], " ") != "load-buffer -b crp-in-0123456789abcdef - ; if-shell -F -t %1" ||
			strings.Contains(argv[at+10], "load-buffer") || strings.Contains(argv[at+9], "C/r") != (see != "") ||
			!strings.HasPrefix(argv[at+10], "paste-buffer ") || !strings.HasPrefix(argv[at+11], "delete-buffer -b crp-in-0123456789abcdef ; ") {
			t.Errorf("%q", argv)
		}
	}
}

// The rows a client names are the second bar: compared by their words, whatever is between them. The whole dialog is right here.
func TestRowsOfADialog(t *testing.T) {
	g, show, _ := shown(t)
	rows := []string{"────", " │ Příkaz: rm -rf ./x │", " ● Which, one? ✔", "     1. No", "   ❯ 2. [✔] Yes"}
	show(rows)
	_, sum := DialogSum(rows)
	_, below := DialogSum(rows[2:])
	write := func(saw, sum string) (bool, error) {
		return g.TermWrite(TermWrite{Pane: "%0", Keys: []string{"Enter"}, See: crp.SeeDialog, Saw: saw, Sum: sum})
	}
	for saw, want := range map[string]bool{
		"P kaz rm rf x\nWhich one": true, "Which one": true, "2 Yes": true, "rm rf x": false, "P kaz rm rf": false, "Which": false,
		"Which one\nno such row": false, "which one": false, "1 No": true,
	} {
		if ok, err := write(saw, sum); ok != want || !want && !errors.Is(err, ErrNotSeen) {
			t.Errorf("%q: %v %v", saw, ok, err)
		}
	}
	for _, other := range []string{"", below, strings.Repeat("0", 64)} {
		if ok, err := write("Which one", other); ok || !errors.Is(err, ErrNotSeen) {
			t.Errorf("sum %q: %v %v", other, ok, err)
		}
	}
	for _, bad := range [][2]string{{"x"}, {crp.SeeDialog}, {crp.SeeDialog, "a}b"}, {crp.SeeDialog, "a#b"}, {crp.SeeDialog, "a  b"}, {crp.SeeDialog, "a\n"},
		{crp.SeeDialog, "a,b"}, {crp.SeeDialog, strings.Repeat("a", crp.MaxTermSaw+1)}, {crp.SeeDialog, strings.Repeat("a\n", crp.MaxTermSawRows) + "a"}} {
		if ok, err := g.TermWrite(TermWrite{Pane: "%0", Keys: []string{"Enter"}, See: bad[0], Saw: bad[1], Sum: sum}); ok || !errors.Is(err, errTermWrite) {
			t.Errorf("%q: %v %v", bad, ok, err)
		}
	}
	for _, long := range []string{strings.Repeat("a ", crp.MaxTermSaw/2-1) + "a", strings.TrimSuffix(strings.Repeat("a\n", crp.MaxTermSawRows), "\n")} {
		if ok, err := write(long, sum); ok || !errors.Is(err, ErrNotSeen) {
			t.Errorf("the longest: %v %v", ok, err)
		}
	}
	if ok, err := g.TermWrite(TermWrite{Pane: "%9", Keys: []string{"Enter"}, See: crp.SeeDialog, Saw: "x", Sum: sum}); ok || err != nil {
		t.Error("no such pane:", ok, err)
	}
}

// A letter and its marks apart in tmux (NFD, as macOS writes names of files), one sign on the display of the client.
func TestALetterAndItsMarksApart(t *testing.T) {
	g, show, got := shown(t)
	dialog := func(row string) []string {
		return []string{"────", " Bash command", " │ " + row, " Do you want to proceed?", " ❯ 1. Yes", "   2. No"}
	}
	write := func(row, saw string) error {
		w := TermWrite{Pane: "%0", Buf: "crp-in-0123456789abcdef", Text: []byte("1"), Saw: saw}
		w.See, w.Sum = DialogSum(dialog(row))
		ok, err := g.TermWrite(w)
		if ok != (err == nil) {
			t.Fatal(ok, err)
		}
		return err
	}
	show(dialog("rm pr\u030ci\u0301loha e\u0302\u0301 a.txt"))
	for _, other := range [][2]string{{"rm priloha e a.txt", "rm priloha e a txt"}, {"rm příloha ê a.txt", "rm p loha a txt"}, {"rm příloha ế a.txt", "rm p loha b txt"},
		{"rm příloha ế a.txt", "rm pr i loha e a txt\nno such row"}} {
		if err := write(other[0], other[1]); !errors.Is(err, ErrNotSeen) {
			t.Errorf("%q: %v", other, err)
		}
	}
	if err := write("rm příloha ế a.txt", "Bash command\nrm p loha a txt\nDo you want to proceed"); err != nil {
		t.Error(err)
	}
	until(t, "typed", func() bool { return got() == "1" })
	show(dialog("rm příloha ế a.txt"))
	if err := write("rm příloha ế a.txt", "rm p loha a txt"); err != nil {
		t.Error("one letter in tmux as well:", err)
	}
	if as := sawAs("e x\np loha\nrest", []string{"e\u0301 x", " pr\u030ci\u0301loha", "příloha 2"}); as != "e x\npr i loha\nrest" {
		t.Errorf("%q", as)
	}
}

// The words of a tall dialog are longer in tmux than TIN.saw may be: its lowest rows are asked for, as many as fit. Never none.
func TestATallDialogOfLettersAndMarksApart(t *testing.T) {
	g, show, got := shown(t)
	// a pane wide enough for a row that is too long alone: %1, in the place of the one of shown
	for _, args := range [][]string{{"rename-session", "-t", "s:", "narrow"}, {"new-session", "-d", "-s", "s", "-x", "1300", "-y", "50", "sleep 3600"}} {
		if out, err := testenv.Tmux(t, g.Sock, args...); err != nil {
			t.Fatal(out)
		}
	}
	// n times 2 B for the client, 4 B in tmux
	both := func(n int) string { return strings.Repeat("e\u0301e ", n) }
	words := func(row string) string { return strings.Join(dialogWordRe.FindAllString(composed(row), -1), " ") }
	for name, tc := range map[string]struct {
		about      []string
		wrong      int // this row of saw is not on the screen
		want, long bool
	}{
		"11 rows":                                   {slices.Repeat([]string{both(24)}, 11), -1, true, true},
		"16 rows":                                   {slices.Repeat([]string{both(24)}, 16), -1, true, true},
		"a wrong row that has no room":              {slices.Repeat([]string{both(24)}, 11), 0, true, true},
		"the first wrong row that has room":         {slices.Repeat([]string{both(24)}, 11), 1, false, true},
		"a wrong lowest row":                        {slices.Repeat([]string{both(24)}, 11), 10, false, true},
		"just what fits, 1024 B":                    {[]string{strings.Repeat("a ", 256), both(126) + "ab"}, -1, true, false},
		"just what fits, a wrong top row":           {[]string{strings.Repeat("a ", 256), both(126) + "ab"}, 0, false, false},
		"a row too long over one that fits":         {[]string{both(300), both(24)}, -1, true, true},
		"only a row too long":                       {[]string{both(300)}, -1, false, true},
		"a lowest row too long, others that do fit": {[]string{both(24), both(300)}, -1, false, true},
	} {
		var rows, saw, held []string
		for i, r := range tc.about {
			rows = append(rows, fmt.Sprint(" ", i+10, " ", strings.TrimSpace(r)))
			saw, held = append(saw, words(rows[i])), append(held, strings.Join(dialogWordRe.FindAllString(rows[i], -1), " "))
		}
		if tc.wrong >= 0 {
			saw[tc.wrong] = saw[tc.wrong][:len(saw[tc.wrong])-1] + "x"
		}
		w := TermWrite{Pane: "%1", Buf: "crp-in-0123456789abcdef", Text: []byte("1"), Saw: strings.Join(saw, "\n")}
		if len(w.Saw) > crp.MaxTermSaw || len(strings.Join(held, "\n")) > crp.MaxTermSaw != tc.long {
			t.Fatal(name, len(w.Saw), len(strings.Join(held, "\n")))
		}
		rows = append(append([]string{"────"}, rows...), " ❯ 1. Yes", "   2. No")
		w.See, w.Sum = DialogSum(rows)
		show(rows)
		if ok, err := g.TermWrite(w); ok != tc.want || !ok && !errors.Is(err, ErrNotSeen) {
			t.Errorf("%s: %v %v", name, ok, err)
		}
		typed := ""
		if tc.want {
			typed = "1"
		}
		until(t, name, func() bool { return got() == typed })
	}
}

// shown is a pane that shows rows; got is what was typed into it.
func shown(t *testing.T) (g *Gate, show func([]string), got func() string) {
	testenv.RequireTmux(t)
	r := testenv.NewRoot(t)
	sock := r.GuardedSocket()
	testenv.StartTmux(t, sock, "s")
	scr, in, n := filepath.Join(r.Dir, "scr"), "", 0
	return &Gate{Sock: sock}, func(rows []string) {
			t.Helper()
			n++
			in = filepath.Join(r.Dir, fmt.Sprint("in", n))
			end := fmt.Sprint("end of screen ", n)
			if err := os.WriteFile(scr, []byte(strings.Join(append(slices.Clone(rows), end), "\r\n")), 0o600); err != nil {
				t.Fatal(err)
			}
			if out, err := testenv.Tmux(t, sock, "respawn-pane", "-k", "-t", "s:", "bash -c 'stty raw -echo; cat "+scr+"; exec cat > "+in+"'"); err != nil {
				t.Fatal(out)
			}
			until(t, "the screen", func() bool {
				out, _ := testenv.Tmux(t, sock, "capture-pane", "-p", "-t", "s:")
				_, err := os.Stat(in)
				return err == nil && strings.Contains(out, end)
			})
		}, func() string {
			b, _ := os.ReadFile(in)
			return string(b)
		}
}

// The second press of a "1" meant for the dialog before (measured with Claude 2.1.358): all that it names is still on the screen, but
// another dialog has the keys.
func TestADigitForTheDialogBefore(t *testing.T) {
	g, show, got := shown(t)
	bar, opts := strings.Repeat("─", 60), []string{"", " Do you want to proceed?", " ❯ 1. Yes", "   2. No"}
	script := func(first string) []string {
		rows := []string{bar, " Bash command", " │ " + first}
		for i := range 12 {
			rows = append(rows, fmt.Sprint(" │ echo ", i))
		}
		return append(rows, opts...)
	}
	edit := func(new string) []string {
		return append([]string{bar, " Edit file", " a.txt", " 1 -x", " 1 +" + new}, opts...)
	}
	question := func(first string) []string {
		return []string{bar, "  Ask · Data", "", "  Which data?", "  ❯ 1. " + first, "    2. Cancel", "    3. Type something else"}
	}
	for name, tc := range map[string]struct {
		before, now []string
		saw         string
	}{
		"an edit of the same file, the first one in the history": {edit("one"), append(edit("one")[1:5], edit("two")...),
			"Edit file\na txt\n1 x\n1 one\nDo you want to proceed\n2 No"},
		"a question that differs only in its first option": {question("Keep"), question("Delete"), "Which data\n2 Cancel"},
		"a cut script, another row in sight":               {script("x")[3:], script("x")[4:], "echo 11\nDo you want to proceed"},
		"a cut script, now all of it in sight":             {script("x")[3:], script("x"), "echo 11\nDo you want to proceed"},
		"a script with another first row":                  {script("touch a"), script("touch b"), "echo 11\nDo you want to proceed\n2 No"},
	} {
		w := TermWrite{Pane: "%0", Buf: "crp-in-0123456789abcdef", Text: []byte("1"), Saw: tc.saw}
		w.See, w.Sum = DialogSum(tc.before)
		show(tc.now)
		if ok, err := g.TermWrite(w); ok || !errors.Is(err, ErrNotSeen) {
			t.Errorf("%s: %v %v", name, ok, err)
		}
		show(tc.before)
		if ok, err := g.TermWrite(w); !ok || err != nil {
			t.Errorf("%s: its own dialog: %v %v", name, ok, err)
		}
		until(t, "typed", func() bool { return got() == "1" })
	}
}

// A long name covers the upper rule of the box: the question does not hang on that rule, and a list above the box is no dialog.
func TestTheBoxOfALongName(t *testing.T) {
	g, show, got := shown(t)
	list := []string{"● Pick one:", "  1. First thing", "  2. Second thing", ""}
	top := " Another Claude session sent a message: <teammate-message… ─"
	write := func(see string) error {
		ok, err := g.TermWrite(TermWrite{Pane: "%0", Buf: "crp-in-0123456789abcdef", Text: []byte("1"), See: see})
		if ok != (err == nil) {
			t.Fatal(ok, err)
		}
		return err
	}
	show(append(slices.Clone(list), top, "❯\u00a0", strings.Repeat("─", 60)))
	if err := write(crp.SeeBox); err != nil {
		t.Error(err)
	}
	until(t, "typed", func() bool { return got() == "1" })
	show(append(slices.Clone(list), strings.Repeat("─", 60), " Bash command", " Do you want to proceed?", " ❯ 1. Yes", "   2. No", top))
	for _, see := range []string{crp.SeeBox, crp.SeeNone} {
		if err := write(see); !errors.Is(err, ErrNotSeen) {
			t.Errorf("a dialog, %s: %v", see, err)
		}
	}
}

// Every pane of the window is known, and apart the active one whose program asks for every move of the mouse.
func TestThePaneThatWantsTheMoves(t *testing.T) {
	for last, want := range map[string]int{"0": 0, "1": 1} {
		fakeTmux(t, "tmux 3.5a", "echo 'C:/dev/pts/1:10:20:30:$1:40:%2:off:0:0:0::80:24:80:24:0:0:0:off:bottom:0 0 39 23 0;41 0 79 23 "+last+";'")
		look, err := (&Gate{Sock: testenv.NewRoot(t).GuardedSocket()}).TermLook()
		if err != nil || len(look.Clients) != 1 {
			t.Fatal(look, err)
		}
		c := look.Clients[0]
		if len(c.Panes) != 2 || len(c.Moves) != want || want == 1 && c.Moves[0] != [4]int{41, 0, 79, 23} {
			t.Errorf("%s: %v %v", last, c.Panes, c.Moves)
		}
	}
}
