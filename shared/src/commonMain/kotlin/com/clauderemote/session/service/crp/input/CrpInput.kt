package com.clauderemote.session.service.crp.input

import com.clauderemote.session.service.crp.codec.CrpInOnce

/** What became of one IN (`in.once`, batch B6). [word] is for the log: a code, never the content. */
internal sealed interface InOutcome {
    val word: String

    /** Not one byte of it left this device: the daemon cannot have typed it. */
    data object NotHanded : InOutcome { override val word = "not-handed" }

    /** The daemon saw the text leave Claude's input field (or typed the Escape). */
    data object Applied : InOutcome { override val word = "applied" }

    /** Nothing went into the pane, for good. Whether today's path may type it then: [CrpInOnce.REFUSED_STAGE_A]. */
    data class Refused(val code: String) : InOutcome { override val word get() = "refused:$code" }

    /** It may have been typed: never sent again, by no path. */
    data class Unknown(val why: String) : InOutcome { override val word get() = "unknown:$why" }
}

/** The chat's way into a session through crd. Neither call waits for a connection. */
internal interface CrpInput {
    /** crd-in is on for [serverId], its connection is up and speaks `in.once`. */
    fun ready(serverId: String): Boolean

    /** One message or one Escape for the tmux session named [sid], worth typing for [ttlMs] more; returns within 25 s. */
    suspend fun send(serverId: String, sid: String, blob: ByteArray, ttlMs: Long): InOutcome
}

/** The two shapes of an IN blob (contract B6 §2, golden vector 47 `expect.blobs`): `<text>\r` or one ESC byte. */
internal object CrpInputText {
    val ESCAPE: ByteArray get() = byteArrayOf(0x1b)

    fun isEscape(blob: ByteArray): Boolean = blob.size == 1 && blob[0] == 0x1b.toByte()

    /** Line ends become `\n`; every other control character (Cc: C0, DEL, C1) but the tab goes. */
    fun normalise(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n').filterNot { it.isISOControl() && it != '\n' && it != '\t' }

    /** The blob of a chat message, or null when it has no valid one (blank, or too long): today's path only. */
    fun blobOf(text: String): ByteArray? = (normalise(text) + "\r").encodeToByteArray().takeIf { refusal(it) == null }

    /** Why the daemon would refuse [blob] (its code), or null. Checked in the daemon's order: size, UTF-8, shape. */
    fun refusal(blob: ByteArray): String? {
        if (blob.size > CrpInOnce.MAX_BLOB) return "E_IN_SIZE"
        val s = try {
            blob.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return "E_IN_UTF8"
        }
        if (isEscape(blob)) return null
        val text = s.removeSuffix("\r")
        val ok = s.endsWith('\r') && text.isNotBlank() && text.none { it.isISOControl() && it != '\n' && it != '\t' }
        return if (ok) null else "E_IN_UNSUPPORTED"
    }
}
