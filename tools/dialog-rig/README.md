# dialog-rig

Runs the real Claude Code against a fake API and drives its dialogs with the script the app sends from a dialog card
(`BODY` in `DialogScript.kt`) and with the "Yes" and the free text of a notification (`ReplyGuard.serverCommand`). A manual check, not part of any test task: **run it when a new Claude Code version comes**,
before the app is trusted to answer its dialogs, and after every change of the script or the command.

    python3 -B tools/dialog-rig/check.py            # everything, ~60 minutes
    python3 -B tools/dialog-rig/check.py permission plan

The last line is `ALL OK`, or `FAILED` with the cases. No model is called and nothing of the user's is touched: every run has
its own tmux socket, `HOME`, `CLAUDE_CONFIG_DIR` and a made-up API key, and the only address Claude can reach is `mock.py`.

| Variable | Meaning |
|---|---|
| `RIG_CLAUDE` | the binary to check (default: the newest one in `~/.local/share/claude/versions`) |
| `RIG_DIR` | where the runs live (default: a new directory in the temp dir; its path must stay short, tmux sockets end at 108 bytes) |
| `RIG_SCRIPT` | a script file to check instead of the one in `DialogScript.kt` (mutations, prototypes) |
| `RIG_CRD` | a directory with crd's `common.sh`, `read.sh` and `step.sh`: the cards are checked with those templates instead |
| `RIG_REPLY` | a directory with other `reply-*.sh` to check |

- `mock.py` — the API: a prompt `SCEN=<name>` makes the model "call" the tools of that scenario; every tool result goes to
  `results.log`.
- `rig.py` — `Rig` (one Claude in one pane), the scenarios, `Card` (what the app holds of a dialog; `do` runs the script).
- `reply-perm.sh`, `reply-ask.sh` — the commands of a notification's "Yes" for a session `claude-server-rig` and an event at
  `1234567890123`; the cases put their own in. `reply-text.sh`, `reply-answer.sh` — a free text, and a typed answer to a
  question; `reply-voice.sh`, a message of the voice assistant with the id `rig-1`. `ReplyServerCommandTest` fails when they are not what the app sends; write them
  again with `UPDATE_GOLDEN=1` in its environment and run the rig.
- `check.py` — the cases: what each step does on every kind of dialog, the findings of the design's critique
  (`h_a*`, `p_a1`; P-A2, a question's step on a permission, is part of `h_a6`), and those of the code review:

| Case | What must hold |
|---|---|
| `u1_hidden_content` | a file or an edit Claude shows only a part of takes No and no Yes |
| `u2_twins_right_before_the_key` | another dialog that differs in one letter, a bracket or a longer end gets no key, also when it comes right before it |
| `u3_arrow_right_before_the_key` | an arrow in the terminal right before the Enter: nothing is approved, least of all for good |
| `u4_resize_is_no_answer` | a pane made narrower (a turned phone) while Claude stands still is no sign of an answer, and the mark holds in any width |
| `u5_every_width` | every kind is read in all widths from 30 to 200 columns |
| `u6_long_own_answer` | an own answer goes whole, or is refused before it is typed, or stands there and is said not to be sent |
| `u7_backslash_at_the_end` | a text ending with a backslash is refused (Claude makes the Enter a new line) |
| `u8_a_step_cut_off_before_its_key` | a step whose channel closed or shell was ended by TERM, HUP, INT or PIPE leaves the dialog free; after the key its mark stays (as after a SIGKILL, which no case tries) |
| `kd1_a_message_half_written` | with a message in Claude's input box the dialog is neither gone nor answerable |
| `j1_a_long_name_over_the_input_box` | a session with a name, short or covering the whole rule: the rule with it under a dialog and over the input box hides neither |
| `v3_a_row_that_repeats` | a dialog with a row that stands there twice takes the Yes; its twin that differs in another row does not |
| `k1_a_big_dialog` | 246x75 full of text: Yes and No go, with quotes and every other sign in it, and an arrow right before the long check still stops the Yes |
| `k1_no_always_goes` | a dialog cut off by the pane can be refused, never approved; the trust dialog gets no key |
| `t1_yes_only_to_the_agent_that_asked` | two agents ask at once, 45 to 100 columns: the notification's Yes never goes to the other one |
| `u10_yes_before_the_next_hook` | the next dialog stands there and its hook has not written yet: no Yes |
| `reply_to_each_tool` | which tools a notification's Yes still works for, at 45 and 100 columns; a tab in the command; a text the hook cut proves nothing |
| `v1_a_path_after_cd` | after `cd` Claude shows paths from another folder: a file is told by the end of its path |
| `v2_one_agent_the_same_file_twice` | an agent's second edit of one file gets its Yes where the header has room for `1 of 2` (in 45 columns it has not) |
| `w1_two_agents_files_of_one_name` | two agents write files of one name in a narrow pane: the notification's Yes goes to neither |
| `x1_an_agent_that_compacts_its_context` | its `start` event between two agents' questions does not hide the first one from the check |
| `v4_*_right_before_the_yes_of_a_notification` | a next dialog that says the same, or an arrow, right before the notification's Enter: no key |
| `w2_a_text_never_answers_a_dialog` | a free text (`1`, `2`, words) on a permission whose hook has not written, and around the moment one comes: nothing approved |
| `w2_a_spoken_text_never_answers_a_dialog` | the same with the voice assistant's message while the log says the session is idle: refused, nothing approved, and the claim stays free |
| `w3_a_spoken_text_arrives_once` | refused over a draft and in the transcript view it can still be sent; sent, it is not typed again |
| `w5_a_text_to_a_claude_held_up` | Claude stopped for 0.15 to 1 s right before the paste: the text and its Enter are read apart, nothing stays a draft |
| `w6_a_text_that_is_gone_is_not_said_to_stand_there` | a question swallowed the text of a Claude that stood still: nobody says it stands in the box; an answer too long for the pane is still said to |
| `w3_a_text_arrives` | commands, shell mode, several rows, a long text, a draft, a low pane, a session at work: all get in; in copy mode and the transcript view it is refused and nothing was typed |
| `w4_a_typed_answer` | a typed answer reaches the question whole, digits too, also one whose header a low pane cuts off; never the permission that took its place |

When a case fails after an update, look at the dialog first (`dialog(r.scr())`): the script accepts only shapes it knows, so a
changed dialog normally ends as `KIND none` — the card then says to open the terminal and sends nothing.
