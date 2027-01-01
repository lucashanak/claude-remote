N=$(printf '%s' 'claude-server-rig' | base64 -w0); E="$HOME/.cache/claude-remote/events"; OK=0; W=STALE; rd() { L=''; SZ=$(stat -c %s "$E" 2>/dev/null || echo 0); if [ ! -f "$HOME/.claude-remote/hookev.off" ] && [ "$SZ" -lt 20969472 ]; then L=$(tac "$E" 2>/dev/null | awk -v n="$N" '$1=="claude-remote-ev" && $3==n {print $2" "$4; exit}'); fi; }; rd; L0=$L; M=$(cat "$HOME/.cache/claude-remote/notify" '/tmp/claude-notify' 2>/dev/null | awk -v n='claude-server-rig' '$1=="claude-remote-notify" && $2==n && $3+0>m {m=$3+0} END{if (m) print m}'); if [ -z "$L" ]; then W=NOHOOKS; elif [ "$L" = 'ask 1234567890123' ]; then OK=1; else W=STALE; fi; if [ "$OK" = 1 ]; then P=$(timeout -k 1 2 tmux -u list-panes -s -t '=claude-server-rig:' -F '#{pane_id}' 2>/dev/null | head -n 1); if [ -z "$P" ]; then echo 'CR_REPLY NOPANE'; else echo 'CR_REPLY SENDING'; 
t() { timeout -k 1 2 tmux -u "$@" 2>/dev/null; }
# The rows the text goes into; empty when they are not on the screen
spot() { t capture-pane -p -t "$P" | LC_ALL=C awk '/^  ❯ / {on = 1; s = ""} on {s = s "\n" $0} END {print s}'; }
if set -- $(tac "$E" 2>/dev/null | awk -v n="$N" '$1=="claude-remote-ev" && $3==n {if (($2=="start" && index($6,"c291cmNlPXN0YXJ0")==1) || $2=="end" || ($2=="stop" && $6!="Ymc=")) exit; e=$2; if (e=="perm" || e=="ask") {if (!c++) x=$6; if ($6==x) s++} else d=1; if (e=="ask" && !d) a++} END {print a+0, s+0}'); [ "$1" -gt 1 ]; then echo CR_REPLY QUEUED
else
  B=crr$$; A=0; n=0
  while [ "$A" = 0 ] && [ $((n += 1)) -le 5 ]; do
    [ $n = 1 ] || sleep 0.1
    X=$(spot); [ -n "$X" ] || continue
    A=$(printf '%s' 'TEXT OF THE USER' | t load-buffer -b "$B" - \; if-shell -F -t "$P" '#{&&:#{==:#{pane_in_mode},0},#{&&:#{||:#{C/r:^  Ask( ·|  )},#{C/r:^ ↑ [0-9]+ more line}},#{C/r:^  ❯ }}}' "paste-buffer -p -r -d -b $B -t $P ; display-message -p 1" "delete-buffer -b $B ; display-message -p 0")
  done
  case "$A" in
  0) echo CR_REPLY NOBOX;;
  1) n=0
    while sleep 0.1; Y=$(spot); [ -z "$Y" ] || [ "$Y" = "$X" ]; do [ $((n += 1)) -lt 20 ] || break; done
    A=0; [ $n -lt 20 ] && n=4 || n=9
    while [ "$A" = 0 ] && [ $((n += 1)) -le 9 ]; do
      rd; [ "$L" = "$L0" ] || break
      A=$(t if-shell -F -t "$P" '#{&&:#{==:#{pane_in_mode},0},#{&&:#{||:#{C/r:^  Ask( ·|  )},#{C/r:^ ↑ [0-9]+ more line}},#{&&:#{C/r:^  ❯ },#{==:#{C/r:^  ❯ 1[.]},0}}}}' "send-keys -t $P Enter ; display-message -p 1" "display-message -p 0")
      [ "$A" != 0 ] || sleep 0.1
    done
    # anything else = nobody knows whether it went, or where the text is: SENDING stays the last word
    case "$A" in 1) echo CR_REPLY SENT;; 0) Y=$(spot); if [ "$Y" != "$X" ] && t capture-pane -p -t "$P" | LC_ALL=C awk '/^  ❯ |^ ↑ [0-9]+ more line/ {on = 1} on && /^  (.* )?enter to (submit|confirm)/ {r = 1} END {exit !r}'; then echo CR_REPLY STALE_TYPED; fi;; esac;;
  # a buffer that is still there was not pasted
  *) if t delete-buffer -b "$B"; then echo CR_REPLY FAILED; fi;;
  esac
fi; fi; else echo "CR_REPLY $W"; fi
