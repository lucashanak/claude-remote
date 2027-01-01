package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpDecoder
import com.clauderemote.session.service.crp.codec.CrpDir
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpAttemptStore
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The daemon side of [com.clauderemote.session.service.crp.conn.CrpConnection] in tests (B0-spec §9.4, dodatek D3 KK-13):
 * every [CrpTransport.open] hands out a [Conn]; a test REPLAYS the s2c direction of a golden vector (or single frames)
 * into it and checks the client's REACTION (frames it sent, decoded with the codec; its state), never the c2s bytes of the
 * vector (B2's HELLO has its own `feats`/`dev`/`att`).
 */
internal class FakeCrd : CrpTransport {
    /** Opens that fail (no exec transport / no permit): the next [failOpens] calls throw. */
    var failOpens = 0

    val opened = Channel<Conn>(Channel.UNLIMITED)
    val all = ArrayList<Conn>()

    override suspend fun open(): CrpPipe {
        if (failOpens > 0) { failOpens--; throw IllegalStateException("no channel") }
        val c = Conn(all.size + 1)
        all += c
        opened.send(c)
        return c.pipe
    }

    suspend fun next(timeoutMs: Long = 60_000): Conn = withTimeout(timeoutMs) { opened.receive() }

    class Conn(val n: Int) {
        private val toClient = Channel<ByteArray?>(Channel.UNLIMITED)
        private val decoder = CrpDecoder(CrpDir.C2S) // the client must start with the magic and a HELLO
        val fromClient = Channel<CrpFrame>(Channel.UNLIMITED)
        val sent = ArrayList<CrpFrame>()
        private val contract = CrpTermContract()

        /** The frame of a terminal the real daemon would have ended the connection for, as this one does then, and why. */
        @Volatile var violation: String? = null
            private set
        @Volatile var closedByClient = false
        @Volatile var exit: Int? = 0

        /** Model of a jsch stream that still hands out buffered bytes after the client closed it (supersede race). */
        @Volatile var leakAfterClose = false

        /**
         * Model of a write stuck in the transport (full channel window, black-holed TCP; dodatek 2 P2): every write blocks,
         * deaf to cancellation, until the client closes the pipe — then it throws, as a JSch write does.
         */
        @Volatile var hangWrites = false

        /** Every write throws (the channel broke under a write). */
        @Volatile var failWrites = false

        /** Model of a slow uplink: every write call (one piece of a frame) takes this long. */
        @Volatile var writeDelayMs = 0L

        /**
         * Model of a JSch `Channel.close()` stuck behind the session lock a blocked write holds (VA-1): [close] is only
         * counted ([closeCalls]) and changes nothing until the test calls [releaseClose].
         */
        @Volatile var closeIgnored = false

        /** Model of a `close()` that blocks its caller's THREAD until this latch opens (real-time tests only). */
        @Volatile var closeBlocks: java.util.concurrent.CountDownLatch? = null

        @Volatile var closeCalls = 0

        /** Bytes the client wrote and the length of every write call (pieces). */
        val writeSizes = ArrayList<Int>()
        private val released = CompletableDeferred<Unit>()

        /** The close the client asked for takes effect now (see [closeIgnored]). */
        fun releaseClose() {
            closedByClient = true
            released.complete(Unit)
            if (!leakAfterClose) toClient.trySend(null)
        }

        val pipe = object : CrpPipe {
            override suspend fun read(): ByteArray? {
                if (closedByClient && !leakAfterClose) return null
                val b = toClient.receive() ?: return null
                return b
            }

            override suspend fun write(bytes: ByteArray) {
                if (closedByClient || failWrites) throw java.io.IOException("closed")
                if (hangWrites) {
                    withContext(NonCancellable) { released.await() }
                    throw java.io.IOException("closed under a blocked write")
                }
                if (writeDelayMs > 0) delay(writeDelayMs)
                writeSizes += bytes.size
                for (f in decoder.feed(bytes)) {
                    sent += f; fromClient.send(f)
                    if (violation == null) contract.client(f)?.let { why ->
                        violation = "$why: ${f.type} ${f.header}"
                        frame(CrpType.BYE, buildJsonObject { put("code", "E_PROTO"); put("msg", why) })
                        eof()
                    }
                }
            }

            override fun exitStatus(): Int? = exit

            override fun close() {
                closeCalls++
                if (closeIgnored) return
                closeBlocks?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                releaseClose()
            }
        }

        fun raw(b: ByteArray) { toClient.trySend(b) }

        fun hex(h: String) = raw(CrpGolden.hex(h))

        fun frame(type: CrpType, header: JsonObject, blob: ByteArray? = null) {
            contract.daemon(CrpFrame(type, type.code, header, blob))
            raw(CrpCodec.encode(type, header, blob))
        }

        /** End of stream (the shim/daemon closed; [exitStatus] is what jsch reports). */
        fun eof(exitStatus: Int? = 0) { exit = exitStatus; toClient.trySend(null) }

        /** The next frame the client sent. */
        suspend fun expect(type: CrpType, timeoutMs: Long = 60_000): CrpFrame {
            val f = withTimeout(timeoutMs) { fromClient.receive() }
            assertEquals(type, f.type, "client sent ${f.type} ${f.header}, expected $type")
            return f
        }

        fun nothingMoreSent() {
            val f = fromClient.tryReceive().getOrNull()
            assertTrue(f == null, "the client sent an unexpected ${f?.type} ${f?.header}")
        }

        /** Replay the recorded s2c stream of [conn] of [vector] (magic, junk and every frame, in one write). */
        fun replayS2c(vector: JsonObject, conn: String = "A") {
            val s = CrpGolden.streams(vector).single { it.conn == conn && it.dir == "s2c" }
            require(!s.excerpt) { "an excerpt stream starts after a handshake: use replayFrames after a WELCOME" }
            hex(s.hex)
        }

        /** Only the frames of [vector]'s s2c stream of [conn] whose type is in [types], in order. */
        fun replayFrames(vector: JsonObject, conn: String = "A", types: Set<String>) {
            for (f in CrpGolden.frames(vector)) if (f.conn == conn && f.dir == "s2c" && f.typeName in types) hex(f.hex)
        }
    }
}

/** In-memory [CrpAttemptStore]: `att` and `ie` per serverId; [log] records every durable write in order. */
internal class FakeAttemptStore(private val ieOf: (String) -> String = { "5f1c0e9a7b3d2c41" }) : CrpAttemptStore {
    val att = HashMap<String, Long>()
    val log = ArrayList<String>()

    override suspend fun nextAttempt(serverId: String): Long {
        val n = (att[serverId] ?: 0L) + 1
        att[serverId] = n
        log += "att $serverId $n"
        return n
    }

    override suspend fun inputEpoch(serverId: String): String = ieOf(serverId)
}

internal fun failNow(msg: String): Nothing = fail(msg)

/**
 * [ms] of virtual time in 1 s steps with a daemon as §2.4 has it: it never pings on its own and answers every PING with a
 * PONG the moment the PING arrived (VK-02: a daemon that sends PONGs regardless masks a PING stuck in the writer).
 * Returns every other frame the client sent, in order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.answerPings(c: FakeCrd.Conn, ms: Long): List<CrpFrame> {
    val other = ArrayList<CrpFrame>()
    repeat((ms / 1_000).toInt()) {
        advanceTimeBy(1_000); runCurrent()
        while (true) {
            val f = c.fromClient.tryReceive().getOrNull() ?: break
            if (f.type == CrpType.PING) c.frame(CrpType.PONG, buildJsonObject { put("t", f.int("t")!!) }) else other += f
        }
        runCurrent()
    }
    return other
}

// ---- K0.11: the daemon's streams, generally (not the vectors of B2b/B2c): WELCOME with feats/streams/resumed, EV/SNAP/TX/ERR ----

/** The s2c bytes of a daemon's answer to HELLO: magic + WELCOME offering [feats], with `streams`/`resumed` as given. */
internal fun welcomeBytes(
    feats: List<String>,
    now: Long? = 1_793_990_000_000,
    streams: JsonObject = buildJsonObject {},
    resumed: JsonObject? = null,
    maxFrame: Int = 1 shl 20,
): ByteArray = Crp.MAGIC + CrpCodec.encode(
    CrpType.WELCOME,
    buildJsonObject {
        put("proto", 1)
        put("conn", "c-0001")
        put("srv", "crd 0.2.0")
        put("feats", kotlinx.serialization.json.JsonArray(feats.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("maxFrame", maxFrame)
        if (now != null) put("now", now) // null: a WELCOME without `now` (RTK-9)
        put("host", buildJsonObject { put("id", "9f2c41aa"); put("boot", "b-77e1"); put("tmuxPid", 3167208) })
        put("streams", streams)
        if (resumed != null) put("resumed", resumed)
        put("inGen", "6e2a91f0")
    },
)

internal fun FakeCrd.Conn.welcomeWith(
    feats: List<String>, now: Long? = 1_793_990_000_000, streams: JsonObject = buildJsonObject {}, resumed: JsonObject? = null,
    maxFrame: Int = 1 shl 20,
) = raw(welcomeBytes(feats, now, streams, resumed, maxFrame))

internal fun FakeCrd.Conn.evLine(ep: String, seq: Long, text: String, src: String = "events") =
    frame(CrpType.EV, buildJsonObject { put("st", "ev"); put("ep", ep); put("seq", seq); put("src", src); put("at", 1_793_990_000_000) }, text.toByteArray())

internal fun FakeCrd.Conn.snap(ep: String, seq: Long, from: Long = 1, reason: String = "new") =
    frame(CrpType.SNAP, buildJsonObject { put("st", "ev"); put("ep", ep); put("seq", seq); put("from", from); put("reason", reason) })

internal fun FakeCrd.Conn.txPiece(wid: String, f: Long, o: Long, text: String, u: String = "0f8e2c1a-1111-4222-8333-944455556666") =
    frame(CrpType.TX, buildJsonObject { put("wid", wid); put("u", u); put("f", f); put("o", o); put("enc", "none") }, text.toByteArray())

internal fun FakeCrd.Conn.err(re: String, st: String?, code: String = "E_BUSY") =
    frame(CrpType.ERR, buildJsonObject { put("code", code); put("re", re); if (st != null) put("st", st) })
