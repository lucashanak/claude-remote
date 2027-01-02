package com.clauderemote.session.service.crp.path

import com.clauderemote.connection.HostKeyLinks
import com.clauderemote.session.service.crp.carrier.CarrierException
import com.clauderemote.session.service.crp.carrier.CarrierFail
import com.clauderemote.session.service.crp.carrier.DeviceIdentity
import com.clauderemote.session.service.crp.carrier.TcpDial
import com.clauderemote.session.service.crp.carrier.TlsCrpTransport
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.session.service.crp.pair.PairingStore
import com.clauderemote.storage.KeyValueStore
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Names one pairing: another key or a new pairing is another one. */
internal fun PairingRecord.pairing(): String = "$pin@$comparedAt"

/** The pairing whose server key did not match, kept over a restart of the app: it must not be tried again unasked. */
internal class RefusedPairings(private val store: KeyValueStore) {
    fun of(serverId: String): String? = store.getString(key(serverId), "").ifEmpty { null }
    fun set(serverId: String, pairing: String?) = store.putStringOrThrow(key(serverId), pairing.orEmpty())

    private fun key(serverId: String) = "crp.path.refused." + CrpIds.link(serverId)
}

/**
 * The transport of one server's CRP connection: directly to crd's network entry when this device is paired and [policy] lets it,
 * otherwise [ssh]. Direct counts only once the daemon's magic is here. Whatever goes wrong before that leads to SSH within the
 * same [open], and nothing of the attempt stays. After the magic a loss is a loss, as on SSH: nothing is sent again here.
 *
 * One path at a time: a direct pipe still open is closed before anything else is opened, and an SSH channel is opened only once
 * the one before is gone ([awaitReleased], asked again in [open]); a direct attempt waits for neither. Only [probe] holds a second one, which has said nothing yet.
 */
internal class PathCrpTransport(
    private val serverId: String,
    private val records: PairingStore,
    /** This device's key; blocks. Only [DeviceKeyState.Ready] may come from memory. */
    private val keys: () -> DeviceKeyState,
    private val ssh: CrpTransport,
    private val policy: PathPolicy,
    private val refused: RefusedPairings,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val magicMs: Long = MAGIC_MS,
    /** The direct path is switched on for this server, beside the pairing's own switch. */
    private val enabled: () -> Boolean = { true },
    /** crd may go over SSH; false leaves only the direct path. */
    private val sshAllowed: () -> Boolean = { true },
    private val log: (String) -> Unit = { FileLogger.log("CRP", it) },
    private val carrier: (PairingRecord, DeviceIdentity) -> CrpTransport = ::direct,
    /** For the store, the key and the reads (tests: the test scheduler). */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : CrpTransport {
    private class Way(val record: PairingRecord, val key: DeviceKeyState.Ready)

    private val background = CoroutineScope(SupervisorJob() + io)
    private val live = AtomicReference<DirectPipe?>()
    private val ready = AtomicReference<DirectPipe?>()
    private val probing = AtomicReference<Deferred<Boolean>?>()

    /** Every direct pipe from its magic to its close, so that whoever ends the direct path finds also one nobody has got yet. */
    private val pipes: MutableSet<DirectPipe> = ConcurrentHashMap.newKeySet()
    private val ends = AtomicInteger()
    private val opening = AtomicInteger()

    /** The path of the pipe [open] returned last. */
    @Volatile var path: CrpPath = CrpPath.SSH
        private set

    override val way: String get() = path.name.lowercase()

    override suspend fun open(): CrpPipe {
        opening.incrementAndGet() // before the look at probing: a probe looks the other way round
        try {
            probing.get()?.cancelAndJoin()
            live.getAndSet(null)?.close()
            val pipe = takeReady() ?: tryDirect { policy.mayOpen(it, clock()) }
            if (pipe != null) {
                live.set(pipe)
                if (stands(pipe)) return opened(CrpPath.DIRECT, pipe)
                live.set(null)
                pipe.close()
            }
            path = CrpPath.SSH
            if (!sshAllowed()) throw java.io.IOException("crp: no path")
            // one that never comes back: whoever waits for it outside sees also the direct path come back
            withTimeoutOrNull(RELEASE_MS) { ssh.awaitReleased {} ; true } ?: throw java.io.IOException("crp: the channel before is still held")
            return opened(CrpPath.SSH, ssh.open())
        } finally {
            opening.decrementAndGet()
        }
    }

    /** The pipe a probe has left, if everything it was made on still holds and the daemon still waits for its HELLO. */
    private suspend fun takeReady(): DirectPipe? {
        val pipe = ready.getAndSet(null) ?: return null
        pipe.taken = true
        var good = false
        try {
            good = stands(pipe) && clock() - pipe.since < PROBE_LIFE_MS && withContext(io) {
                val pairing = pipe.way.record.pairing()
                try {
                    records.paired(serverId, pipe.way.key) == pipe.way.record && policy.refused != pairing && refused.of(serverId) != pairing
                } catch (_: Exception) {
                    false
                }
            }
        } finally {
            if (!good) pipe.close()
        }
        return pipe.takeIf { good }
    }

    /** A pipe a [probe] has left is here and good for the next [open], as far as anybody can tell now. */
    val waits: Boolean get() = ready.get()?.let { stands(it) && clock() - it.since < PROBE_LIFE_MS } == true

    /** Nothing has ended [p] since its attempt began, and the app has not been in the background. */
    private fun stands(p: DirectPipe): Boolean = !p.closed && policy.left == p.left

    private fun opened(path: CrpPath, pipe: CrpPipe): CrpPipe {
        this.path = path
        policy.opened(path, clock())
        return pipe
    }

    /** Also as soon as the direct path may be tried: that needs nothing of [ssh], which may be down or stuck. */
    override suspend fun awaitReady(ssh: suspend () -> Unit) {
        if (waitMs() == 0L) return
        coroutineScope {
            val overSsh = launch { ssh() }
            val direct = launch {
                while (true) {
                    val ms = waitMs() ?: awaitCancellation() // only an event helps, and the connection asks again after one
                    if (ms == 0L) break
                    delay(ms)
                }
                overSsh.cancel()
            }
            overSsh.join()
            direct.cancel()
        }
    }

    /** [PathPolicy.waitMs] of the pairing that counts now, null also without one. */
    private suspend fun waitMs(): Long? = way()?.let { policy.waitMs(it.record.pairing(), clock()) }

    override suspend fun awaitReleased(onHeld: () -> Unit) = ssh.awaitReleased(onHeld)

    /** What SSH opened last says nothing about a direct connection that fell: its backoff is not cut. */
    override suspend fun awaitReplaced(awaitUp: suspend () -> Unit) {
        if (path == CrpPath.DIRECT) awaitCancellation()
        ssh.awaitReplaced(awaitUp)
    }

    /**
     * A direct connection that only stopped answering was closed by us, so no read has told of it. It is a fall, and already
     * after the first one the next [open] takes SSH: a way that swallows everything looks well up to its magic every time. The same
     * when the daemon there does not get along with this app or refuses it: over SSH it may, and only that counts.
     */
    override fun ended(cause: CrpCause) {
        when (cause) {
            CrpCause.HUNG, CrpCause.TIMEOUT, CrpCause.TERM_SILENT -> live.get()?.silent()
            CrpCause.BUSY, CrpCause.DAEMON_DOWN -> live.get()?.rest(CarrierFail.UNREACHABLE)
            CrpCause.PROTO, CrpCause.VERSION, CrpCause.ABSENT -> live.get()?.rest(CarrierFail.CLOSED_BEFORE_MAGIC)
            else -> Unit
        }
    }

    /**
     * SSH carries the connection: look whether it could go directly, and wait for a moment when it may move. True = a direct
     * pipe waits for the next [open], until [PROBE_LIFE_MS] after its magic; the caller ends its connection right now, with nothing sent since
     * [activity] was asked last. False = stay; nothing is left open.
     */
    suspend fun probe(activity: () -> PathActivity): Boolean = coroutineScope {
        val job = async(start = CoroutineStart.LAZY) { prepare(activity) }
        if (!probing.compareAndSet(null, job)) {
            job.cancel()
            return@coroutineScope false
        }
        try {
            if (opening.get() > 0) {
                job.cancel()
                return@coroutineScope false
            }
            job.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false // an open() needed the turn
        } finally {
            probing.compareAndSet(job, null)
        }
    }

    private suspend fun prepare(activity: () -> PathActivity): Boolean {
        val pipe = tryDirect { policy.mayProbe(it, clock()) } ?: return false
        pipe.listen()
        var handed = false
        try {
            while (stands(pipe) && clock() - pipe.since < PROBE_QUIET_MS) {
                if (PathPolicy.quiet(activity(), clock())) {
                    handed = stands(pipe)
                    break
                }
                delay(POLL_MS)
            }
            if (handed) ready.getAndSet(pipe)?.close()
        } finally {
            if (!handed) pipe.close()
        }
        if (handed) background.launch {
            while (ready.get() === pipe && stands(pipe) && clock() - pipe.since < PROBE_LIFE_MS) delay(POLL_MS)
            if (ready.compareAndSet(pipe, null)) pipe.close()
        }
        return handed
    }

    /** The pairing may have changed (switched off, forgotten, paired again, another SSH key): a direct connection it no longer allows ends. */
    suspend fun recheck() {
        for (p in pipes) if (!counts(p.way)) p.close()
    }

    /**
     * The server no longer lists this device or has another key: end the direct connection whatever the saved pairing says, and
     * let the direct path rest as if the server had turned this device away. [pairing] = the saved one, null = none.
     */
    fun endDirect(pairing: String? = null) {
        policy.denied(pairing, clock())
        drop()
    }

    /** End the direct connection, one still being made too. It is no fall: the network under it is gone. */
    fun drop() {
        ends.incrementAndGet() // before the closing: an attempt still on its way to the magic compares it once its pipe is in the set
        pipes.forEach { it.close() }
    }

    /** The user has seen the key mismatch and wants the direct path back. Blocks. */
    fun userDecided() {
        refused.set(serverId, null)
        policy.userDecided()
    }

    private suspend fun way(): Way? = if (!enabled()) null else withContext(io) {
        try {
            val key = keys() as? DeviceKeyState.Ready ?: return@withContext null
            records.paired(serverId, key)?.takeIf { it.on && it.pairing() != refused.of(serverId) }?.let { Way(it, key) }
        } catch (_: Exception) {
            null
        }
    }

    /** By the key the way was found with: that the keystore cannot be read just now ends nothing. */
    private suspend fun counts(w: Way): Boolean = enabled() && withContext(io) { records.paired(serverId, w.key) == w.record }

    private suspend fun tryDirect(may: (String) -> Boolean): DirectPipe? {
        val end = ends.get()
        val left = policy.left
        val way = way() ?: return null
        val pairing = way.record.pairing()
        if (!may(pairing)) return null
        policy.tried(clock())
        val fail = try {
            return attempt(way, end, left)
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            CarrierFail.UNREACHABLE
        } catch (e: CarrierException) {
            e.fail
        } catch (_: Exception) {
            CarrierFail.UNREACHABLE
        }
        policy.failed(fail, pairing, clock(), way.record.addr)
        log("CRP $serverId direct failed cause=${fail.wire}")
        if (fail == CarrierFail.PIN_MISMATCH) withContext(io + NonCancellable) {
            try { refused.set(serverId, pairing) } catch (_: Exception) { log("CRP $serverId direct refusal not saved") }
        }
        return null
    }

    /** Null = the pairing or the direct path was ended meanwhile, or the app went to the background. */
    private suspend fun attempt(way: Way, end: Int, left: Int): DirectPipe? {
        val pipe = carrier(way.record, way.key.identity).open()
        var kept: DirectPipe? = null
        try {
            val since = clock() // the daemon says its magic after this, so its wait for the HELLO ends later than ours
            val made = DirectPipe(pipe, magic(pipe), way, since, left)
            made.hold()
            kept = made
            // whoever ends the pairing or accepts another SSH key does it first and then looks for what is open
            if (ends.get() == end && counts(way) && stands(made)) return made
            made.close()
            return null
        } catch (e: Throwable) {
            kept?.close() ?: pipe.close()
            throw e
        }
    }

    /** What came up to the end of the magic and right behind it. The read ends only with its pipe, so it runs apart and the caller closes. */
    private suspend fun magic(pipe: CrpPipe): ByteArray {
        val reader = background.async {
            var got = ByteArray(0)
            while (got.size < Crp.MAGIC.size) {
                got += pipe.read() ?: throw CarrierException(CarrierFail.CLOSED_BEFORE_MAGIC)
                val n = minOf(got.size, Crp.MAGIC.size)
                if (!got.copyOf(n).contentEquals(Crp.MAGIC.copyOf(n))) throw CarrierException(CarrierFail.CLOSED_BEFORE_MAGIC)
            }
            got
        }
        return withTimeoutOrNull(magicMs) { reader.await() } ?: throw CarrierException(CarrierFail.TIMEOUT)
    }

    /** An accepted direct pipe: gives [first] back to its first reader and tells the policy when it is lost. */
    private inner class DirectPipe(private val pipe: CrpPipe, first: ByteArray, val way: Way, val since: Long, val left: Int) : CrpPipe {
        private val first = AtomicReference<ByteArray?>(first)
        private val fell = AtomicBoolean(false)
        private var link: HostKeyLinks.Held? = null

        @Volatile var closed = false
            private set

        /** The read begun while nobody had the pipe yet; its first reader takes it over. */
        private val ahead = AtomicReference<Deferred<ByteArray?>?>()

        @Volatile var taken = false

        /** Only a read tells that the other end is gone: reads on while the pipe waits, and closes it then. */
        fun listen() = ahead.set(background.async {
            try {
                pipe.read().also { if (it == null && !taken) close() }
            } catch (e: java.io.IOException) {
                if (!taken) close()
                throw e
            }
        })

        override val direct get() = true
        override val dev get() = way.record.dev

        fun hold() {
            pipes += this
            link = HostKeyLinks.hold(serverId, way.record.ssh) { close() }
        }

        fun rest(why: CarrierFail) { if (!closed) policy.failed(why, way.record.pairing(), clock()) }

        fun silent() {
            if (closed) return
            rest(CarrierFail.TIMEOUT)
            if (fell.compareAndSet(false, true)) policy.fell(clock(), silent = true)
        }

        override suspend fun read(): ByteArray? {
            first.getAndSet(null)?.let { return it }
            val b = try {
                val begun = ahead.getAndSet(null)
                if (begun != null) begun.await() else pipe.read()
            } catch (e: java.io.IOException) {
                lost()
                throw e
            }
            if (b == null) lost()
            return b
        }

        override suspend fun write(bytes: ByteArray) = try {
            pipe.write(bytes)
        } catch (e: java.io.IOException) {
            lost()
            throw e
        }

        private fun lost() {
            if (!closed && fell.compareAndSet(false, true)) policy.fell(clock())
        }

        override suspend fun awaitRoom() = pipe.awaitRoom()

        /**
         * Never the transport's fault: a write stuck here ends with this pipe. Any other answer (also null, "unknown") would have
         * the SSH transport closed, which this pipe does not run on.
         */
        override fun stuckInTransportMs(): Long = 0

        override fun exitStatus(): Int? = pipe.exitStatus()

        override fun close() {
            closed = true
            pipes -= this
            link?.release()
            pipe.close()
        }
    }

    companion object {
        /** In a LAN somebody answers at once or nobody does; SSH waits behind these limits. */
        const val CONNECT_MS = 1_500L
        const val HANDSHAKE_MS = 3_000L
        const val MAGIC_MS = 2_000L

        /**
         * How old a probe's pipe may get while it waits for a quiet moment, and until the connection takes it. crd closes one that
         * has not said HELLO 10 s after the magic.
         */
        const val PROBE_QUIET_MS = 5_000L
        const val PROBE_LIFE_MS = 8_000L
        private const val POLL_MS = 100L

        /** How long an attempt waits for the SSH channel before: one that ends well needs up to 3 s. */
        const val RELEASE_MS = 5_000L

        fun direct(record: PairingRecord, identity: DeviceIdentity): CrpTransport = TlsCrpTransport(
            TcpDial(record.addr.substringBeforeLast(':'), record.addr.substringAfterLast(':').toInt()),
            setOf(record.pin), identity, connectMs = CONNECT_MS, handshakeMs = HANDSHAKE_MS,
        )
    }
}
