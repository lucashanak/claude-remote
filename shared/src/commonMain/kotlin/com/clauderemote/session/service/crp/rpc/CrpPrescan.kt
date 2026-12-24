package com.clauderemote.session.service.crp.rpc

import com.clauderemote.session.service.crp.codec.CrpJson
import kotlinx.serialization.json.JsonObject

/**
 * What one tag of `rpc exec` may send (gen.py `TAG_RULES`, vector 65): the largest [stdin] and [stdout] in bytes, whether its
 * command must match a [template], whether the header must carry `exp`, and whether it needs the [feature] `rpc.cmd`.
 */
internal data class TagRule(val stdin: Int, val stdout: Int, val template: Boolean, val exp: Boolean, val feature: Boolean)

/**
 * The client's check before a tagged call goes over CRP (B0-spec §2.6, §6.2; dodatek D4 KH-12): the daemon's
 * pre-checks of B1b in Go's order (`crd/internal/rpc/handler.go`: `m:<m>`, then `size`: header over 32 KiB or stdin
 * over 256 KiB, then `nul` in `cmd`; RK-10), then the same [DenyScan], then the stdin and the template of the tag ([RULES],
 * [CmdTemplates]), then whether the frame fits the negotiated `maxFrame` (`frame`). A refused call is sent untagged over Stage A, so a daemon `E_DENIED` can only mean that the two
 * implementations disagree.
 *
 * What this guarantees (RA-4): the tag is on an allowlist and `cmd` holds none of the denied texts, command words or
 * tmux verbs/flags as [DenyScan] reads them; a write of `rpc.cmd` is one of the exact texts of [CmdTemplates]. It is a net against client bugs, not a sandbox: a quote splits a denied
 * word (`system''ctl`), `kill` behind a prefix (`timeout 3 kill`) passes, and the stdin blob is checked for its size
 * only — its content is never scanned.
 */
internal object CrpPrescan {
    const val MAX_HEADER = 32 * 1024
    const val MAX_STDIN = 256 * 1024

    /** §2.6: an RPC's stdout is at most 8 MiB (the daemon answers `E_OUTPUT`); the client holds no more (P4, RA-1). */
    const val MAX_STDOUT = 8 * 1024 * 1024

    /** §2.6: the blob of one RPCPART/RPCRES is at most 48 KiB (`gen.py: PIECE`, sized to fit the minimum maxFrame). */
    const val MAX_PIECE = 48 * 1024
    val METHODS = setOf("exec")

    private val OLD = TagRule(stdin = MAX_STDIN, stdout = MAX_STDOUT, template = false, exp = false, feature = false)
    private val READ = TagRule(stdin = 0, stdout = 128 * 1024, template = false, exp = false, feature = true)
    private val WRITE = TagRule(stdin = 0, stdout = 128 * 1024, template = true, exp = true, feature = true)

    val RULES: Map<String, TagRule> = DenyScan.RPC_TAGS.associateWith { tag ->
        when (tag) {
            "reconcile", "git.status", "health", "redraw", "probe.has-session", "probe.transcript", "remote.scroll", "flags" -> OLD
            "fav.write", "fav.move" -> WRITE
            "claudemd.save" -> WRITE.copy(stdin = 32 * 1024)
            "logship" -> WRITE.copy(stdin = 16 * 1024)
            else -> READ
        }
    }

    /** null = the call may go over CRP; otherwise the rule. [header] = the RPC header as it would be sent. */
    fun check(tag: String, cmd: String, m: String, header: JsonObject, stdin: ByteArray?, maxFrame: Int): String? {
        if (m !in METHODS) return "m:$m"
        val hlen = CrpJson.canonicalHeader(header).size
        if (hlen > MAX_HEADER || (stdin?.size ?: 0) > MAX_STDIN) return "size"
        if ('\u0000' in cmd) return "nul"
        DenyScan.scan(tag, cmd)?.let { return it }
        val rule = RULES.getValue(tag)
        if ((stdin?.size ?: 0) > rule.stdin) return if (rule.stdin == 0) "stdin" else "stdin-size"
        if (rule.template && !CmdTemplates.matches(tag, cmd)) return "template"
        // the length field = type, flags, hlen (4) + header + blob
        if (4L + hlen + (stdin?.size ?: 0) > maxFrame) return "frame"
        return null
    }
}

/**
 * The exact texts of the four writes of `rpc.cmd` (gen.py `RPC_TEMPLATES`, vector 66). A hole is `{{NAME}}`, every other byte
 * must be the same, and a hole that stands twice holds the same text twice. The daemon runs nothing else, so a builder that
 * changes needs a new template there first; until then its command goes over Stage A.
 *  - `Q1`, `Q2`: one single-quoted string, not empty, a quote inside only as `'\''`; no NUL, CR, LF;
 *  - `P`: such a string, or `~/` outside the quotes and the string right behind it; the last part of the path, read without the
 *    quotes, is `CLAUDE.md`. A quoted `~/` is not the home directory, so it is refused;
 *  - `H1`: 64 lower-case hex digits; `H0`: the same or `-`;
 *  - `L`: a log file, an install id `[A-Za-z0-9._-]{1,64}`, not `.` or `..`, and `.log`.
 */
internal object CmdTemplates {
    // § stands for the shell's dollar sign
    val ALL: Map<String, List<String>> = mapOf(
        "fav.write" to listOf(
            """N={{Q1}}
      D="§HOME/.claude-remote"; mkdir -p "§D" 2>/dev/null; F="§D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "§F" ] || [ -L "§F" ]; then [ -f "§F" ] && [ ! -L "§F" ] && [ -r "§F" ] || exit 1; fi
        T=§(mktemp "§D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "§F" ]; then tr -d '\r' < "§F" | LC_ALL=C grep -aqxF -- "§N"; G=§?; else G=1; fi; [ "§G" -le 1 ] || exit 1
if [ "§G" = 1 ]; then { [ -e "§F" ] && tr -d '\r' < "§F" | awk 'length'; printf '%s\n' "§N"; } | tail -n 500 > "§T" && mv -f "§T" "§F" || exit 1; fi
        ); S=§?; rm -f "§T"; [ "§S" = 0 ] || exit "§S"
        echo __CR_FAV_BEGIN__
        [ -e "§F" ] && tr -d '\r' < "§F" | awk 'length { print "FAV " §0 }'
        exit 0
      ) 9<>"§D/favorites.lock"; R=§?; echo; echo "__CR_FAV__ rc=§R"""",
            """N={{Q1}}
      D="§HOME/.claude-remote"; mkdir -p "§D" 2>/dev/null; F="§D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "§F" ] || [ -L "§F" ]; then [ -f "§F" ] && [ ! -L "§F" ] && [ -r "§F" ] || exit 1; fi
        T=§(mktemp "§D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "§F" ]; then tr -d '\r' < "§F" | LC_ALL=C grep -aqxF -- "§N"; G=§?; else G=1; fi; [ "§G" -le 1 ] || exit 1
if [ "§G" = 0 ]; then tr -d '\r' < "§F" | LC_ALL=C grep -avxF -- "§N" | awk 'length' | tail -n 500 > "§T" && mv -f "§T" "§F" || exit 1; fi
        ); S=§?; rm -f "§T"; [ "§S" = 0 ] || exit "§S"
        echo __CR_FAV_BEGIN__
        [ -e "§F" ] && tr -d '\r' < "§F" | awk 'length { print "FAV " §0 }'
        exit 0
      ) 9<>"§D/favorites.lock"; R=§?; echo; echo "__CR_FAV__ rc=§R"""",
        ),
        "fav.move" to listOf(
            """O={{Q1}}; N={{Q2}}
      D="§HOME/.claude-remote"; mkdir -p "§D" 2>/dev/null; F="§D/favorites"
      ( flock -w 3 -x 9 || exit 75
        if [ -e "§F" ] || [ -L "§F" ]; then [ -f "§F" ] && [ ! -L "§F" ] && [ -r "§F" ] || exit 1; fi
        T=§(mktemp "§D/favorites.tmp.XXXXXX") || exit 1
        ( if [ -e "§F" ]; then tr -d '\r' < "§F" | LC_ALL=C grep -aqxF -- "§O"; G=§?; else G=1; fi; [ "§G" -le 1 ] || exit 1
if [ "§G" = 0 ]; then { tr -d '\r' < "§F" | LC_ALL=C grep -avxF -e "§O" -e "§N"; printf '%s\n' "§N"; } | awk 'length' | tail -n 500 > "§T" && mv -f "§T" "§F" || exit 1; fi
        ); S=§?; rm -f "§T"; [ "§S" = 0 ] || exit "§S"
        echo __CR_FAV_BEGIN__
        [ -e "§F" ] && tr -d '\r' < "§F" | awk 'length { print "FAV " §0 }'
        exit 0
      ) 9<>"§D/favorites.lock"; R=§?; echo; echo "__CR_FAV__ rc=§R"""",
        ),
        "claudemd.save" to listOf(
            """h() { sha256sum < "§1" | cut -d' ' -f1; }; f=§(readlink -f -- {{P}}) || exit 1; [ ! -e "§f" ] || [ -f "§f" ] || exit 1; t=§(mktemp "§f.XXXXXX") || exit 1; trap 'rm -f -- "§t"' EXIT; if [ -e "§f" ]; then cp -p -- "§f" "§t"; else chmod =rw "§t"; fi || exit 1; cat > "§t" && [ "§(h "§t")" = {{H1}} ] || exit 1; c=-; [ ! -e "§f" ] || c=§(h "§f"); [ "§c" != {{H1}} ] || exit 0; [ "§c" = {{H0}} ] || exit 9; mv -f -- "§t" "§f"""",
        ),
        "logship" to listOf(
            """D="§HOME/.claude-remote/logs"; mkdir -p "§D"; F="§D/{{L}}"; if [ -f "§F" ] && [ "§(wc -c < "§F")" -gt 41943040 ]; then tail -c 37748736 "§F" | tail -n +2 > "§F.tmp" && mv "§F.tmp" "§F"; fi; cat >> "§F"""",
        ),
    ).mapValues { (_, texts) -> texts.map { it.replace('§', '$') } }

    private val HOLE = Regex("\\{\\{([A-Z][0-9]?)\\}\\}")
    private val HEX = Regex("[0-9a-f]{64}")
    private val LOG = Regex("[A-Za-z0-9._-]{1,64}\\.log")

    fun matches(tag: String, cmd: String): Boolean = ALL[tag].orEmpty().any { matchOne(it, cmd) }

    private fun matchOne(template: String, cmd: String): Boolean {
        val seen = HashMap<String, String>()
        var t = 0
        var i = 0
        for (hole in HOLE.findAll(template)) {
            val same = hole.range.first - t
            if (!cmd.regionMatches(i, template, t, same)) return false
            i += same
            val name = hole.groupValues[1]
            val end = holeEnd(name, cmd, i)
            if (end < 0) return false
            val text = cmd.substring(i, end)
            if (seen.getOrPut(name) { text } != text) return false
            i = end
            t = hole.range.last + 1
        }
        return cmd.length - i == template.length - t && cmd.regionMatches(i, template, t, template.length - t)
    }

    /** The end of the hole [name] that begins at [i], or -1. */
    private fun holeEnd(name: String, s: String, i: Int): Int = when (name) {
        "Q1", "Q2" -> quotedEnd(s, i).let { if (it == i + 2) -1 else it }
        "P" -> {
            val from = if (s.startsWith("~/", i)) i + 2 else i
            val end = quotedEnd(s, from)
            val path = if (end < 0) "" else s.substring(from + 1, end - 1).replace("'\\''", "'")
            if (path.substringAfterLast('/') != "CLAUDE.md" || (from == i && path.startsWith("~/"))) -1 else end
        }
        "H0", "H1" -> if (name == "H0" && s.startsWith("-", i)) i + 1 else HEX.matchAt(s, i)?.let { it.range.last + 1 } ?: -1
        "L" -> LOG.matchAt(s, i)?.takeIf { it.value != "..log" && it.value != "...log" }?.let { it.range.last + 1 } ?: -1
        else -> -1
    }

    private fun quotedEnd(s: String, i: Int): Int {
        if (!s.startsWith("'", i)) return -1
        var j = i + 1
        while (j < s.length) {
            when (s[j]) {
                '\'' -> if (s.startsWith("\\''", j + 1)) j += 4 else return j + 1
                '\u0000', '\r', '\n' -> return -1
                else -> j++
            }
        }
        return -1
    }
}
