package com.clauderemote.session.service

/**
 * Claude's input box read from `tmux capture-pane -p -e` by awk: one rule for the shells this app sends ([ReplyGuard],
 * [CloseFactsCommands], [OwnerDialog]). `tools/jarvis/jarvismail.py` (`screen_facts`) reads it the same way; the screens
 * both must agree on are `tools/jarvis/fixtures/input-box.json`.
 *
 * The box is the LAST row that starts with `❯`+NBSP, with a rule above and a rule below it. The rule above starts with
 * `─`, or (F6a, Claude 2.1.357) the session's name covers all of it: ` <name>… ─`. Such a row is taken for the rule only
 * when all of this holds: a blank before the name, ` ─` at the end, that `─` in the colour of the rule below and not in
 * the default one, nothing but `─` in the rule below, and at least half as many characters as it (a character takes two
 * columns at most). Anything else is "no box": a false "the box is empty" would press Enter blindly.
 *
 * tmux writes only the changes of the attributes, so dim, reverse and the colour carry over from row to row. Dim
 * characters (the placeholder "Try …") were not typed, nor was a reversed one (the cursor) with dim ones after it in its
 * row; whatever else is left in the box was, the character under the cursor too.
 */
internal object InputBoxAwk {

    /**
     * The awk program; under `LC_ALL=C` (it counts bytes). Prints `-` = no box, `0` = an empty box, `1` = a draft.
     * Arrays by row: `P` the plain text, `T` the typed one, `R` what is under the cursor, `F`/`G` the colour of the first and the last character that is
     * no blank. State: `D` dim, `V` reverse, `C` the colour. Kept short: it rides in ReplyGuard's exec request (4 KB,
     * `ExecArgumentSizeTest`), so the box characters are written as they are and not as octal escapes.
     */
    private const val PROGRAM =
        "function u(x,n){n=NR;if(x~/[^ ]/){if(!(n in F))F[n]=C;G[n]=C;if(D)R[n]=\"\"}P[n]=P[n] x;" +
            "if(!D)if(V)R[n]=R[n] x;else T[n]=T[n] x}" +
            "function g(q,a,n,i,v){n=split(q,a,\";\");do{v=a[++i]+0;if(!v){D=V=0;C=\"\"}" +
            "if(v~/^2?2§/)D=v<9;if(v~/^2?7§/)V=v<9;if(v~/^[39][0-79]§/)C=v==39?\"\":v;" +
            "if(v~/^[345]8§/){if(v==38)C=a[i+1]\" \"a[i+2]\" \"a[i+3]\" \"a[i+4];i+=a[i+1]==5?2:4}}while(i<n)}" +
            "function l(s){gsub(/[\\200-\\277]/,\"\",s);return length(s)}" +
            "{s=§0;while(match(s,/\\033\\[[0-9;]*m/)){u(substr(s,1,RSTART-1));g(substr(s,RSTART+2,RLENGTH-3));s=substr(s,RSTART+RLENGTH)}u(s);" +
            "if(P[NR]~/^❯\u00a0/)c=NR}" +
            "END{for(b=c+1;b<=NR&&P[b]!~/^─/;b++);t=P[c-1];w=P[b];sub(/ +§/,\"\",t);gsub(/─| +§/,\"\",w);" +
            "if(b>NR||!(t~/^─/||t~/^ .* ─§/&&w==\"\"&&F[b]!=\"\"&&F[b]==G[c-1]&&2*l(t)>=l(P[b]))){print\"-\";exit}" +
            "for(i=c;i<b;i++)x=x T[i] R[i];gsub(/^❯|\u00a0|[ \\t]/,\"\",x);print(x==\"\"?0:1)}"

    /** The awk command for a pipe behind `capture-pane -p -e` (`§` in [PROGRAM] is `$`). */
    fun command(): String = "LC_ALL=C awk '$PROGRAM'".replace('§', '$')
}
