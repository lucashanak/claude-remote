package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.carrier.KeyPin

/** What the caller does with an answer of `crd net` (`protocol/crp/net/admin.json`, "actions"). */
internal enum class NetAction {
    /** The state asked for is in force. */
    DONE,

    /** Nothing was changed; tell the user. */
    SHOW,

    /** Nothing was changed; the user decides, then a changed command goes. */
    ASK,

    /** Nothing was changed; [NetAdmin] has already sent the command again. */
    RETRY,

    /** It may or may not have taken effect: never report success or failure. */
    UNKNOWN,
}

internal enum class NetResult(val word: String?, val action: NetAction?) {
    PAIRED("paired", NetAction.DONE),
    REPLACED("replaced", NetAction.DONE),
    ON("on", NetAction.DONE),
    OFF("off", NetAction.DONE),
    LISTED("listed", NetAction.DONE),
    REVOKED("revoked", NetAction.DONE),
    GONE("gone", NetAction.DONE),
    RESET("reset", NetAction.DONE),

    /** The [NetReason] decides the action. */
    REFUSED("refused", null),
    UNKNOWN("unknown", NetAction.UNKNOWN),

    /** This crd has no `net`, or there is no crd. */
    UNSUPPORTED(null, NetAction.SHOW),

    /** Not an answer: no SSH to send it over, so the server never saw it. */
    NOT_SENT(null, NetAction.SHOW),

    /** Not an answer: the server's saved SSH key is no longer the one the user compared; nothing was sent. */
    SSH_CHANGED(null, NetAction.SHOW),

    /** Not an answer: the open connection was made under another SSH key than the compared one; nothing was sent over it. */
    OTHER_HOST_KEY(null, NetAction.SHOW),
}

internal enum class NetReason(val word: String, val action: NetAction) {
    USAGE("usage", NetAction.SHOW),
    NO_HOME("no-home", NetAction.SHOW),
    INCOMPLETE("incomplete", NetAction.RETRY),
    BAD_INPUT("bad-input", NetAction.SHOW),
    BAD_NAME("bad-name", NetAction.ASK),
    BAD_ADDR("bad-addr", NetAction.ASK),
    NOT_SET_UP("not-set-up", NetAction.ASK),
    KEY_LOST("key-lost", NetAction.ASK),
    BAD_KEY("bad-key", NetAction.SHOW),
    BAD_LIST("bad-list", NetAction.SHOW),
    BAD_DIR("bad-dir", NetAction.SHOW),
    BAD_FILE("bad-file", NetAction.SHOW),
    DEV_TAKEN("dev-taken", NetAction.ASK),
    KEY_TAKEN("key-taken", NetAction.ASK),
    CHANGED("changed", NetAction.ASK),
    FULL("full", NetAction.ASK),
    BUSY("busy", NetAction.RETRY),
    IO("io", NetAction.SHOW),
}

/** One line of the server's list. */
internal data class NetDevice(val pin: String, val dev: String, val added: Long, val name: String)

/** One answer of `crd net`, read exactly as `protocol/crp/net/admin.json` says. */
internal data class NetAnswer(
    val result: NetResult,
    val reason: NetReason? = null,
    /** The server's pin and address; null also for the `-` of a list. */
    val pin: String? = null,
    val addr: String? = null,
    val devices: List<NetDevice> = emptyList(),
    /** Which switch-off lies at the server (16 hex digits, `-` none, `?` cannot be told): what [NetAdmin.on] has to name. */
    val switch: String? = null,
    /** `ready` or `closed <why>`: what the files say, not whether the port answers. */
    val entry: String? = null,
    val files: Map<String, String> = emptyMap(),
    /** With `unknown <reason>` that reason: something to show, never something to act on. */
    val detail: NetReason? = null,
    /** The app's id of the server a list was read from ([NetAdmin.list]); null for everything else. */
    val server: String? = null,
    /** With [server]: the fingerprint of the SSH key it was read under. */
    val ssh: String? = null,
) {
    val action: NetAction get() = result.action ?: reason?.action ?: NetAction.UNKNOWN

    /** False = the server cannot read its list (or its directory): [devices] is not empty but unknown. */
    val devicesKnown: Boolean
        get() = result == NetResult.LISTED && files["devices"] in setOf("ok", "missing") && files["dir"] == "ok"

    companion object {
        val UNKNOWN = NetAnswer(NetResult.UNKNOWN)

        /**
         * [stdout] and [exit] (null = not known) of one command. Anything that is not whole and known is [UNKNOWN]:
         * a cut answer, two answers, a word or a shape this version does not know. Never throws.
         */
        fun read(stdout: String, exit: Int?): NetAnswer {
            if (stdout.length > MAX_CHARS) return UNKNOWN // the longest true answer is a list of 32 devices
            val lines = stdout.split('\n')
            val heads = lines.indices.filter { lines[it].startsWith(HEAD) }
            if (heads.isEmpty() && BEGIN !in stdout && exit in NO_NET) return NetAnswer(NetResult.UNSUPPORTED)
            val head = heads.singleOrNull() ?: return UNKNOWN
            val end = (head + 1 until lines.size).firstOrNull { lines[it] == END } ?: return UNKNOWN
            return body(lines[head].removePrefix(HEAD).split(' '), lines.subList(head + 1, end)) ?: UNKNOWN
        }

        private fun body(words: List<String>, lines: List<String>): NetAnswer? {
            val result = NetResult.entries.firstOrNull { it.word != null && it.word == words[0] } ?: return null
            val named = NetReason.entries.firstOrNull { it.word == words.getOrNull(1) }
            if (result == NetResult.UNKNOWN) return NetAnswer(NetResult.UNKNOWN, detail = named.takeIf { words.size == 2 })
            val reason = if (result == NetResult.REFUSED) named ?: return null else null
            if (words.size != if (reason == null) 1 else 2) return null

            // the value of the one line `CRD_NET_<key> `; a repeated line makes the answer unreadable
            fun all(key: String) = lines.filter { it.startsWith("$FIELD$key ") }.map { it.removePrefix("$FIELD$key ") }
            fun one(key: String) = all(key).also { if (it.size > 1) return null }.firstOrNull()

            val listed = result == NetResult.LISTED
            val pin = one("PIN")
            val addr = one("ADDR")
            if (pin != null && !KeyPin.isPin(pin) && !(listed && pin == NONE)) return null
            if (addr != null && !NetInput.isAddr(addr) && !(listed && addr == NONE)) return null
            if (result in WITH_SERVER && (pin == null || addr == null)) return null

            val switch = one("SWITCH")
            if (listed && (switch == null || !NetInput.isSwitch(switch))) return null
            val entry = one("ENTRY")
            val states = one("FILES")?.split(' ').orEmpty().map { it.substringBefore('=') to it.substringAfter('=', "") }
            val files = states.toMap()
            if (files.size != states.size || files.any { (key, state) -> FILES[key]?.contains(state) == false }) return null
            if (listed && !files.keys.containsAll(FILES.keys)) return null
            if (listed && (entry == null || (entry != "ready" && !CLOSED.matches(entry)))) return null
            val devices = all("DEVICE").map { device(it) ?: return null }
            if (devices.distinctBy { it.pin }.size != devices.size || devices.distinctBy { it.dev }.size != devices.size) return null
            // a refusal shows the one line it is about; `changed` has none when that device is gone
            if (result == NetResult.REFUSED && devices.size > 1) return null
            if ((reason == NetReason.DEV_TAKEN || reason == NetReason.KEY_TAKEN) && devices.isEmpty()) return null
            return NetAnswer(
                result, reason, pin.takeIf { it != NONE }, addr.takeIf { it != NONE },
                devices, switch, entry, files.filterKeys { it in FILES },
            )
        }

        private fun device(line: String): NetDevice? {
            val f = line.split(' ', limit = 4)
            if (f.size != 4 || !KeyPin.isPin(f[0]) || !NetInput.isDev(f[1])) return null
            if (!TIME.matches(f[2]) || f[3].isEmpty()) return null
            return NetDevice(f[0], f[1], f[2].toLong(), NetInput.shownName(f[3]))
        }

        private const val HEAD = "CRD_NET "

        /** The first thing a crd with `net` prints, maybe behind noise without a line end: whatever follows, it did run. */
        private const val BEGIN = "CRD_NET_BEGIN"
        private const val MAX_CHARS = 256 * 1024
        private val TIME = Regex("[0-9]{1,18}")
        private const val FIELD = "CRD_NET_"
        private const val END = "CRD_END"
        private const val NONE = "-"
        /** It is shown as it came. */
        private val CLOSED = Regex("closed [a-z.-]{1,32}")

        /** The files a list speaks of, each with the words it may use for them. */
        private val FILES = setOf("ok", "missing", "bad").let { file ->
            val switch = setOf("absent", "present", "error")
            mapOf("on" to file, "off" to switch, "crd-off" to switch, "dir" to setOf("ok", "bad"), "key" to file, "devices" to file)
        }
        private val NO_NET = setOf(2, 126, 127)
        private val WITH_SERVER = setOf(NetResult.PAIRED, NetResult.REPLACED, NetResult.ON, NetResult.LISTED)
    }
}
