N=$(printf '%s' 'claude-server-rig' | base64 -w0); E="$HOME/.cache/claude-remote/events"; OK=0; W=STALE; rd() { L=''; SZ=$(stat -c %s "$E" 2>/dev/null || echo 0); if [ ! -f "$HOME/.claude-remote/hookev.off" ] && [ "$SZ" -lt 20969472 ]; then L=$(tac "$E" 2>/dev/null | awk -v n="$N" '$1=="claude-remote-ev" && $3==n {print $2" "$4; exit}'); fi; }; rd; L0=$L; M=$(cat "$HOME/.cache/claude-remote/notify" '/tmp/claude-notify' 2>/dev/null | awk -v n='claude-server-rig' '$1=="claude-remote-notify" && $2==n && $3+0>m {m=$3+0} END{if (m) print m}'); if [ -z "$L" ]; then W=NOHOOKS; elif [ "$L" = 'perm 1234567890123' ]; then OK=1; else W=STALE; fi; if [ "$OK" = 1 ]; then P=$(timeout -k 1 2 tmux -u list-panes -s -t '=claude-server-rig:' -F '#{pane_id}' 2>/dev/null | head -n 1); if [ -z "$P" ]; then echo 'CR_REPLY NOPANE'; else echo 'CR_REPLY SENDING'; 
t() { timeout -k 1 2 tmux -u "$@" 2>/dev/null; }
# In a session with a name Claude draws a rule with it in the last row of the screen, under the dialog too: that one bounds nothing
below() { LC_ALL=C awk '{ a[NR] = $0; if (/[^ ]/) k = NR } END { if (a[k] ~ /^( |─).* ─ *$/) a[k] = ""; for (i = 1; i <= NR; i++) print a[i] }'; }
# R = the rows of the dialog: what stands below the last rule. G = tmux's own condition that they still stand there, whole and in their
# places: the header and the options, then as many of the others as one call takes; empty when it would not notice a moved pointer.
look() {
  C=$(t display-message -p -t "$P" '#{pane_in_mode} #{pane_width}' \; capture-pane -p -t "$P"); MD=${C%%$'\n'*}; WD=${MD#* }; MD=${MD%% *}
  I=$(printf '%s\n' "$C" | below | LC_ALL=C awk '
    function row(i,  s) { s = l[i]
      gsub(/[\\^$.\[|()*+?{]/, "\\\\&", s); gsub(/#/, "##", s); gsub(/,/, "#,", s); gsub(/}/, "#}", s)
      return "#{==:#{C/r:^" s "$}," ln[i] "}" }
    function add(i,  s) { s = row(i); if (used[i]++ || len + length(s) > 12000) return; len += length(s) + 6; q[++nq] = s }
    function all(a, b,  m) { if (a >= b) return q[a]; m = int((a + b) / 2); return "#{&&:" all(a, m) "," all(m + 1, b) "}" }
    NR == 1 { next }
    { sub(/[ \t]+$/, ""); if (!($0 in at)) at[$0] = NR - 1 }
    /^(────|▔▔▔▔)/ { n = 0; next }
    /[^ ]/ { ln[n] = NR - 1; l[n++] = $0 }
    END { i = 0; if (l[0] ~ /^  Planning: /) while (i < n && l[i] !~ /^  Ask/) i++
      for (j = i; j < n; j++) { print "R" l[j]; if (l[j] ~ /^ *❯ *1[.] /) o = j }
      # tmux tells only the first line a text stands in. A pointer that moves changes its own row and that of another option
      for (j = o; j < n; j++) if (l[j] ~ /^ *(❯ *)?[0-9]+[.] /) { if (at[l[j]] == ln[j]) add(j); else if (j == o) twin = 1; else miss = 1 }
      if (twin && miss) exit
      for (j = i; j < n; j++) if (at[l[j]] == ln[j]) add(j)
      print "G" all(1, nq) }')
  R=$(printf '%s\n' "$I" | sed -n 's/^R//p'); G=$(printf '%s\n' "$I" | sed -n 's/^G//p'); }
# Has another edit of the turn a file of the same name? Then the path on the screen may be the end of that one: a path
# always ends with the name, whatever folder it is shown from. The first text is the newest event's; one nobody can read
# counts, and so does a log that no longer goes back to the beginning of the turn (it is cut to its last rows now and then).
namesake() { B=; U=$(tac "$E" 2>/dev/null | awk -v n="$N" '$1=="claude-remote-ev" && $3==n {if (($2=="start" && index($6,"c291cmNlPXN0YXJ0")==1) || $2=="end" || ($2=="stop" && $6!="Ymc=")) {z=1; exit}; if ($2=="perm" && !($6 in u)) {u[$6]; print ($6=="" ? "-" : $6); if (++c>40) exit}} END {if (!z) print "-"}')
  [ "$(printf '%s\n' "$U" | wc -l)" -le 40 ] || return 0
  for u in $U; do
    if [ "$u" = - ] || [ ${#u} -ge 796 ]; then [ -n "$B" ]; return; fi
    u=$(printf '%s' "$u" | base64 -d 2>/dev/null); u="${u%%: *}/${u##*/}"
    if [ -z "$B" ]; then case "$u" in Edit/*|Write/*) B=$u;; *) return 1;; esac
    elif [ "$u" = "$B" ]; then return 0; fi
  done; return 1; }
look; R0=$R
if ! printf '%s\n' "$R" | grep -a '❯' | tail -n 1 | grep -Eq '❯ *1\. Yes[[:space:]]*$'; then echo CR_REPLY STALE
elif { set -- $(tac "$E" 2>/dev/null | awk -v n="$N" '$1=="claude-remote-ev" && $3==n {if (($2=="start" && index($6,"c291cmNlPXN0YXJ0")==1) || $2=="end" || ($2=="stop" && $6!="Ymc=")) exit; e=$2; if (e=="perm" || e=="ask") {if (!c++) x=$6; if ($6==x) s++} else d=1; if (e=="ask" && !d) a++} END {print a+0, s+0}'); H=$(printf '%s\n' "$R" | head -n 1); printf '%s\n' "$H" | grep -Eq '^  Ask( ·|  )| [0-9]+ of [0-9]+ *$' || { printf '%s\n' "$H" | LC_ALL=C awk -v w="$WD" '/ · from / {s = $0; z = gsub(/[\343-\355\357-\364]/, "&", s); gsub(/[\200-\277]/, "", s); f = s !~ / agent$/ || length(s) + z + 11 > w} END {exit !f}' && { [ "$2" -gt 1 ] || namesake; }; }; }; then echo CR_REPLY QUEUED
else
  # what the user was shown = the text of that very event; the hook cuts it after 600 bytes
  X=$(tac "$E" 2>/dev/null | awk -v n="$N" -v w='perm 1234567890123' '$1=="claude-remote-ev" && $3==n && $2" "$4==w {print $6; exit}')
  CUT=${X%%=*}; [ ${#CUT} -ge 796 ] || CUT=
  X=$(printf '%s' "$X" | base64 -d 2>/dev/null)
  V=$(printf '%s\n' "$R" | X="$X" CUT="$CUT" LC_ALL=C awk '
    function eat(s, r) { sub(/^ +(│ ?)?/, "", r); if (r == "") return s; if (tabs) gsub(/ +/, " ", r)
  if (index(s, r) != 1) { sub(/^[ \t\n]+/, "", s); sub(/^ +/, "", r); if (index(s, r) != 1) return "\001" }
  return substr(s, length(r) + 1) }
BEGIN { x = ENVIRON["X"]; tabs = gsub(/\t/, " ", x); if (tabs) gsub(/ +/, " ", x) }

function is(s, a, b) { if (a >= b) return 0; for (; a < b; a++) s = eat(s, l[a]); return s ~ /^[ \t\n]*$/ }
# Claude shows a path from the folder it stands in, which `cd` moved and nobody else knows: past its `../` it must be the end of the event`s path
function path(p, a, b,  s, o, i, k) { for (i = a; i < b; i++) s = s l[i]; gsub(/ /, "", s); while (index(s, "../") == 1) { s = substr(s, 4); o = o "../" }
  for (;;) { if (is(o p, a, b)) return 1; if (!(k = index(p, "/"))) return 0; p = substr(p, k + 1) } }
{ l[n++] = $0; if (/^ *↑ [0-9]+ more line/) cut = 1; if (/^ *╌╌╌╌/) { if (!f) f = n - 1; g = n - 1 } }
END { k = index(x, ": "); t = substr(x, 1, k - 1); x = substr(x, k + 2); h = l[0]; i = 1
  if (cut || ENVIRON["CUT"] || g <= f || t !~ /^(Bash|Read|Edit|Write)$/) { print "UNPROVEN"; exit }
  if (h ~ / · from /) while (i < f && l[i] !~ /│/ && l[i] ~ /  +[^ ]/) i++
  if (t == "Bash" && h ~ /^ Bash /) ok = is(x, i, f) || is("Run shell command", i, f) && is(x, f + 1, g)
  if (t == "Read" && h ~ /^ Read /) { sub(/ · lines [0-9-]+\)$/, ")", l[g-1]); ok = is("Read(" x ")", f + 1, g) }
  if (t == "Edit" && h ~ /^ Edit / || t == "Write" && h ~ /^ (Create|Overwrite) /) ok = path(x, i, f)
  print ok ? "SAME" : "STALE" }')
  { [ "$MD" = 0 ] && [ -n "$G" ]; } || [ "$V" != SAME ] || V=UNPROVEN
  if [ "$V" != SAME ]; then echo CR_REPLY "${V:-UNPROVEN}"
  else
    sleep 0.3; look; rd
    if [ "$L" != "$L0" ] || [ "$R" != "$R0" ] || [ "$MD" != 0 ] || [ -z "$G" ]; then echo CR_REPLY STALE
    else
      A=$(t if-shell -F -t "$P" "#{&&:#{==:#{pane_in_mode},0},$G}" "send-keys -t $P Enter ; display-message -p 1" "display-message -p 0")
      # anything else = nobody knows whether it went: SENDING stays the last word
      case "$A" in 1) echo CR_REPLY SENT;; 0) echo CR_REPLY STALE;; esac
    fi
  fi
fi; fi; else echo "CR_REPLY $W"; fi
