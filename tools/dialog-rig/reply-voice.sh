no() { if [ -d "$HOME/.claude-remote/voice/sends/rig-1" ]; then echo 'CR_REPLY CLAIMED'; else echo "CR_REPLY $1"; fi; }; if [ -d "$HOME/.claude-remote/voice/sends/rig-1" ]; then echo 'CR_REPLY CLAIMED'; else N=$(printf '%s' 'claude-server-rig' | base64 -w0); E="$HOME/.cache/claude-remote/events"; OK=0; W=STALE; rd() { L=''; SZ=$(stat -c %s "$E" 2>/dev/null || echo 0); if [ ! -f "$HOME/.claude-remote/hookev.off" ] && [ "$SZ" -lt 20969472 ]; then L=$(tac "$E" 2>/dev/null | awk -v n="$N" '$1=="claude-remote-ev" && $3==n {print $2" "$4; exit}'); fi; }; rd; L0=$L; M=$(cat "$HOME/.cache/claude-remote/notify" '/tmp/claude-notify' 2>/dev/null | awk -v n='claude-server-rig' '$1=="claude-remote-notify" && $2==n && $3+0>m {m=$3+0} END{if (m) print m}'); case "$L" in 'stop '*|'start '*) OK=1;; '') W=NOHOOKS;; *) W=STALE;; esac; if [ "$OK" = 1 ]; then P=$(timeout -k 1 2 tmux -u list-panes -s -t '=claude-server-rig:' -F '#{pane_id}' 2>/dev/null | head -n 1); if [ -z "$P" ]; then no NOPANE; elif D=$(timeout -k 1 2 tmux -u capture-pane -p -e -t "$P" 2>/dev/null | LC_ALL=C awk 'function u(x,n){n=NR;if(x~/[^ ]/){if(!(n in F))F[n]=C;G[n]=C;if(D)R[n]=""}P[n]=P[n] x;if(!D)if(V)R[n]=R[n] x;else T[n]=T[n] x}function g(q,a,n,i,v){n=split(q,a,";");do{v=a[++i]+0;if(!v){D=V=0;C=""}if(v~/^2?2$/)D=v<9;if(v~/^2?7$/)V=v<9;if(v~/^[39][0-79]$/)C=v==39?"":v;if(v~/^[345]8$/){if(v==38)C=a[i+1]" "a[i+2]" "a[i+3]" "a[i+4];i+=a[i+1]==5?2:4}}while(i<n)}function l(s){gsub(/[\200-\277]/,"",s);return length(s)}{s=$0;while(match(s,/\033\[[0-9;]*m/)){u(substr(s,1,RSTART-1));g(substr(s,RSTART+2,RLENGTH-3));s=substr(s,RSTART+RLENGTH)}u(s);if(P[NR]~/^❯ /)c=NR}END{for(b=c+1;b<=NR&&P[b]!~/^─/;b++);t=P[c-1];w=P[b];sub(/ +$/,"",t);gsub(/─| +$/,"",w);if(b>NR||!(t~/^─/||t~/^ .* ─$/&&w==""&&F[b]!=""&&F[b]==G[c-1]&&2*l(t)>=l(P[b]))){print"-";exit}for(i=c;i<b;i++)x=x T[i] R[i];gsub(/^❯| |[ \t]/,"",x);print(x==""?0:1)}'); [ "$D" != 0 ]; then if [ "$D" = 1 ]; then no DRAFT; else no NOBOX; fi; else echo 'CR_REPLY SENDING'; 
t() { timeout -k 1 2 tmux -u "$@" 2>/dev/null; }
# The rows the text goes into; empty when they are not on the screen
spot() { t capture-pane -p -t "$P" | LC_ALL=C awk '/^((❯|!) |─.* ↑ [0-9]+ more )/ {on = 1; s = $0; next} on && /^─/ {on = 0; r = s "|"} on {s = s "\n" $0} END {print on ? s : r}'; }
if false; then no QUEUED
else
  B=crr$$; A=0; n=0; CL=
  while [ "$A" = 0 ] && [ $((n += 1)) -le 5 ]; do
    [ $n = 1 ] || sleep 0.1
    X=$(spot); [ -n "$X" ] || continue
    if [ -z "$CL" ]; then CL="$HOME/.claude-remote/voice/sends/rig-1"; (umask 077; mkdir -p "${CL%/*}") 2>/dev/null; mkdir "$CL" 2>/dev/null || { A=C; break; }; fi
    A=$(printf '%s' 'TEXT OF THE USER' | t load-buffer -b "$B" - \; if-shell -F -t "$P" '#{&&:#{==:#{pane_in_mode},0},#{&&:#{C/r:^((❯|!) |─.* ↑ [0-9]+ more )},#{||:#{==:#{C/r:^ +❯ *[0-9]+[.] },0},#{e|<:#{C/r:^ +❯ *[0-9]+[.] },#{C/r:^((❯|!) |─.* ↑ [0-9]+ more )}}}}}' "paste-buffer -p -r -d -b $B -t $P ; display-message -p 1" "delete-buffer -b $B ; display-message -p 0")
  done
  case "$A" in
  0) rmdir "$CL" 2>/dev/null; no NOBOX;;
  C) if [ -d "$CL" ]; then echo CR_REPLY CLAIMED; else echo CR_REPLY NOCLAIM; fi;;
  1) n=0
    while sleep 0.1; Y=$(spot); [ -z "$Y" ] || [ "$Y" = "$X" ]; do [ $((n += 1)) -lt 20 ] || break; done
    A=0; [ $n -lt 20 ] && n=4 || n=9
    while [ "$A" = 0 ] && [ $((n += 1)) -le 9 ]; do
      rd; [ "$L" = "$L0" ] || break
      T=$(date +%s%3N 2>/dev/null); A=$(t if-shell -F -t "$P" '#{&&:#{==:#{pane_in_mode},0},#{&&:#{C/r:^((❯|!) |─.* ↑ [0-9]+ more )},#{||:#{==:#{C/r:^ +❯ *[0-9]+[.] },0},#{e|<:#{C/r:^ +❯ *[0-9]+[.] },#{C/r:^((❯|!) |─.* ↑ [0-9]+ more )}}}}}' "send-keys -t $P Enter ; display-message -p 1" "display-message -p 0")
      [ "$A" != 0 ] || sleep 0.1
    done
    # anything else = nobody knows whether it went, or where the text is: SENDING stays the last word
    case "$A" in 1) echo CR_REPLY SENT "$T";; 0) Y=$(spot); if [ "$Y" != "$X" ] && [ -n "$Y" ]; then echo CR_REPLY STALE_TYPED; fi;; esac;;
  # a buffer that is still there was not pasted
  *) if t delete-buffer -b "$B"; then rmdir "$CL" 2>/dev/null; no FAILED; fi;;
  esac
fi; fi; else no "$W"; fi; fi
