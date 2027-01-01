package com.clauderemote.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.NetAction
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetInput
import com.clauderemote.session.service.crp.pair.NetList
import com.clauderemote.session.service.crp.pair.NetOutcome
import com.clauderemote.session.service.crp.pair.NetPaired
import com.clauderemote.session.service.crp.pair.NetPairingService
import com.clauderemote.session.service.crp.pair.NetPairingState
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.PairQuestions
import com.clauderemote.session.service.crp.pair.PairTexts
import com.clauderemote.session.service.crp.pair.PairingCheck
import com.clauderemote.session.service.crp.pair.void
import com.clauderemote.session.service.crp.path.NetPathWhy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.CoroutineContext

/** What an address the user typed for a server's entry leads to. */
internal enum class EntryAddr {
    /** In a home network. */
    HOME,

    /** 100.64.0.0/10, in practice a whole Tailscale network: wider than "at home", so asked about apart. */
    TAILSCALE,

    /** 127.0.0.0/8. crd would take it, but no other device could ever connect. */
    LOOPBACK,

    /** No address with a port, or one of the internet. */
    BAD;

    companion object {
        fun of(addr: String): EntryAddr {
            if (!NetInput.isAddr(addr)) return BAD
            val (a, b) = addr.split('.').map { it.substringBefore(':').toInt() }
            return when {
                a == 127 -> LOOPBACK
                a == 100 && b in 64..127 -> TAILSCALE
                a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) -> HOME
                else -> BAD
            }
        }
    }
}

private const val ENTRY_PORT = 8443

/** The address offered for the entry: the one the server has, else [host] of the saved server when that is an address of a home network. */
internal fun entryAddrOffered(list: NetAnswer?, host: String): String =
    list?.addr ?: "$host:$ENTRY_PORT".takeIf { EntryAddr.of(it) == EntryAddr.HOME }.orEmpty()

/** How a result reads: never [GOOD] unless it is certain. */
internal enum class NetTone { GOOD, UNSURE, BAD }

internal fun toneOf(answer: NetAnswer): NetTone = when (answer.action) {
    NetAction.DONE -> NetTone.GOOD
    NetAction.UNKNOWN -> NetTone.UNSURE
    else -> NetTone.BAD
}

/** A switch that is on and an entry that stays closed all the same is not [NetTone.GOOD]. */
internal fun toneOf(outcome: NetOutcome): NetTone {
    val now = outcome.now?.takeIf { it.devicesKnown } // else the text does not speak of it
    val shut = outcome.answer.result == NetResult.ON && now != null && now.entry != "ready" && !PairTexts.waits(now)
    return toneOf(outcome.answer).let { if (shut && it == NetTone.GOOD) NetTone.UNSURE else it }
}

/** What this device can do with its pairing. */
internal data class PairOffers(
    /** The label of the button that pairs; null = not offered. */
    val pair: String?,
    /** The switch, and where it stands; null = no pairing that counts, so there is nothing that could be said to be on. */
    val switch: Boolean?,
    /** Switching off alone, where it is not known whether the pairing is on or whether it counts. */
    val off: Boolean,
    val forget: Boolean,
)

internal fun offersOf(now: NetPairingState): PairOffers = when {
    now.void -> PairOffers("Pair again", null, off = now.record?.on == true, forget = true)
    else -> when (now.paired) {
        NetPaired.NO -> PairOffers("Pair this device", null, off = false, forget = false)
        NetPaired.YES -> PairOffers(null, now.record?.on == true, off = false, forget = true)
        NetPaired.LAPSED -> PairOffers("Pair again", null, off = true, forget = true)
        NetPaired.UNCHECKED -> PairOffers(null, null, off = true, forget = true)
        NetPaired.UNSUPPORTED -> PairOffers(null, null, off = false, forget = false)
    }
}

/** Another machine answered at the address, but the server itself still has the paired key: that was a foreign network, and the user may lift the refusal. */
internal fun mayTryAgain(why: NetPathWhy, list: NetList?): Boolean = why == NetPathWhy.OTHER_KEY && list?.check == PairingCheck.HOLDS

/** Whether a close of the entry would change anything; when that is not certain, it is offered. */
internal fun mayClose(list: NetAnswer?): Boolean =
    list?.result != NetResult.LISTED || !(list.files["off"] == "present" || (list.entry == "closed crd-net.on" && list.files["on"] == "missing"))

/** The way to the screen of direct connections is shown: they are enabled for the server, or there is a pairing to look after. */
internal fun directOffered(service: NetPairingService?, serverId: String, crdNet: Boolean): Boolean = crdNet || service?.saved(serverId) == true

/** There is a pairing here that the server may list. Without a saved one the device's key is not read. */
internal suspend fun stillPaired(service: NetPairingService?, serverId: String): Boolean =
    service != null && service.saved(serverId) && service.state(serverId).paired in setOf(NetPaired.YES, NetPaired.LAPSED, NetPaired.UNCHECKED)

/** The day a device was added, [epochS] as the server wrote it down. */
internal fun addedOn(epochS: Long, zone: ZoneId = ZoneId.systemDefault()): String = try {
    "added " + Instant.ofEpochSecond(epochS).atZone(zone).toLocalDate()
} catch (_: DateTimeException) {
    "added at an unknown time"
}

/** A question of a pairing that is under way; the answer null = cancelled. */
internal sealed interface PairQuestion {
    class Compare(val fingerprint: String, val answer: CompletableDeferred<ComparedWith?>) : PairQuestion
    class NewKey(val answer: CompletableDeferred<Boolean>) : PairQuestion
    class Name(val name: String, val answer: CompletableDeferred<String?>) : PairQuestion
    class ReplacesOld(val old: NetDevice, val answer: CompletableDeferred<Boolean?>) : PairQuestion
    class PairAnyway(val now: NetAnswer, val answer: CompletableDeferred<Boolean>) : PairQuestion
}

/** Puts the questions of a pairing, which come on a background thread, on the screen ([ui]) and waits. */
internal class PairAsking(private val ui: CoroutineContext) : PairQuestions {
    var question by mutableStateOf<PairQuestion?>(null)
        private set

    /** The user would not say that the fingerprint is the server's: then the pairing ended before anything was sent. */
    var notCompared = false

    private suspend fun <T> put(question: (CompletableDeferred<T>) -> PairQuestion): T = withContext(ui) {
        val answer = CompletableDeferred<T>()
        this@PairAsking.question = question(answer)
        try { answer.await() } finally { this@PairAsking.question = null }
    }

    override suspend fun compared(fingerprint: String) = put { PairQuestion.Compare(fingerprint, it) }.also { notCompared = it == null }
    override suspend fun newKey(why: KeyFail) = put { PairQuestion.NewKey(it) }
    override suspend fun name(name: String) = put { PairQuestion.Name(name, it) }
    override suspend fun replacesOld(old: NetDevice) = put { PairQuestion.ReplacesOld(old, it) }
    override suspend fun pairAnyway(now: NetAnswer) = put { PairQuestion.PairAnyway(now, it) }
}
