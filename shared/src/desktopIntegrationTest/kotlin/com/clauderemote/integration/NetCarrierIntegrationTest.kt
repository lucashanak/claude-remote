package com.clauderemote.integration

import com.clauderemote.integration.NetClient.Companion.REFUSED
import com.clauderemote.integration.NetClient.Companion.ending
import com.clauderemote.integration.NetClient.Companion.pattern
import com.clauderemote.session.service.crp.carrier.SocketDial
import com.clauderemote.session.service.crp.carrier.TcpDial
import com.clauderemote.session.service.crp.carrier.TlsCrpTransport
import com.clauderemote.session.service.crp.carrier.WebSocketDial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The app's network carrier ([TlsCrpTransport]) against crd's network entry (Go, `crd/internal/netin`): the two were written apart
 * from one contract (Q1/22 §3), here they meet. Every case runs over plain TCP ([NetCarrierTcpIntegrationTest]) and through a
 * WebSocket ([NetCarrierWsIntegrationTest]). What each side saw is printed as `NET` lines.
 */
abstract class NetCarrierCases internal constructor() {
    internal abstract val way: String
    internal abstract fun dial(peer: NetPeer): SocketDial

    /** What a client gets while the entry is closed: nobody listens, or the tunnel answers for the missing service. */
    internal abstract val closedDoor: String

    internal val server1 = NetVectorKey.of("server-1")
    internal val server2 = NetVectorKey.of("server-2")
    internal val phone = NetVectorKey.of("device-1")
    internal val mac = NetVectorKey.of("device-2")

    private val peers = CopyOnWriteArrayList<NetPeer>()

    /** A pipe's read and write do not hear a cancellation: past [ms] the peers are closed, which ends them, and the test fails. */
    internal fun case(ms: Long = 90_000, block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) {
        try { soon(ms, block) } finally { peers.forEach { it.close() } }
    }

    /** [block] within [ms], without waiting for one that hangs. */
    internal suspend fun <T> soon(ms: Long, block: suspend CoroutineScope.() -> T): T {
        val job = CoroutineScope(Dispatchers.Default).async(block = block)
        return withTimeout(ms) { job.await() }
    }

    internal suspend fun withPeer(vararg devices: Pair<NetVectorKey, String> = arrayOf(phone to "phone-1"), block: suspend (NetPeer) -> Unit) {
        val peer = NetPeer.start(server1, *devices)
        peers += peer
        peer.use { block(it) }
    }

    internal suspend fun open(peer: NetPeer, me: NetVectorKey = phone, vararg pins: NetVectorKey = arrayOf(server1)) =
        NetClient(TlsCrpTransport(dial(peer), pins.map { it.pin }.toSet(), me).open())

    /** Opens and reads once: "bytes" when the server spoke, otherwise how the attempt ended. */
    internal suspend fun attempt(peer: NetPeer, me: NetVectorKey = phone, vararg pins: NetVectorKey = arrayOf(server1)): String {
        var first = ""
        val opening = ending { val c = open(peer, me, *pins); try { first = c.first() } finally { c.pipe.close() } }
        return first.ifEmpty { opening }
    }

    internal fun note(what: String) = println("NET $way | $what")
    internal fun msSince(t: Long) = (System.nanoTime() - t) / 1_000_000
    internal fun PeerEvent.msAfter(t: Long) = (at - t) / 1_000_000

    @Test
    fun aListedDeviceGetsTheMagicAndItsBytesBack() = case {
        withPeer { peer ->
            val c = open(peer).talk("echo")
            c.echoes("hello")
            val conn = peer.await("conn") { it.ev == "conn" }
            assertEquals("phone-1", conn.str("dev"))
            assertEquals(phone.pin, conn.str("pin"))
            assertEquals(1, peer.status().int("known"))
            c.pipe.close()
            val end = peer.await("end") { it.ev == "end" }
            peer.awaitKnown(0)
            assertEquals(emptyList(), peer.log().filter { it.str("line") != "net-open" }.map { "$it" })
            note("1 good key: client magic+echo; server $conn; after close() $end; log ${peer.log()}")
        }
    }

    @Test
    fun aForeignDeviceIsClosedBeforeTheMagic() = case {
        withPeer { peer ->
            val seen = HashMap<String, Int>()
            repeat(20) { i ->
                seen.merge(ending {
                    val c = open(peer, mac)
                    try {
                        // half of them write first and may meet the broken connection there; what kind of end it was, read says
                        if (i % 2 == 0) ending { repeat(20) { c.pipe.write(ByteArray(1024)); delay(1) } }
                        check(c.pipe.read() == null) { "bytes for a device that is not listed" }
                    } finally { c.pipe.close() }
                }, 1, Int::plus)
            }
            assertEquals(emptySet(), seen.keys - REFUSED, "$seen")
            var n = 0
            peer.await("20 refusals", ms = 15_000) { _ -> n = rejects(peer, "unknown-key").sumOf { it.int("n") }; n >= 20 }
            assertEquals(20, n)
            assertTrue(rejects(peer, "unknown-key").all { it.str("pin") == mac.pin.take(16) })
            assertTrue(peer.log().count { it.str("line") == "net-reject" } <= 3, "${peer.log()}")
            assertEquals(0, peer.all().count { it.ev == "conn" })
            note("2 foreign device, 20x: client $seen; log ${peer.log().drop(1)}")
        }
    }

    private fun rejects(peer: NetPeer, cls: String, from: Int = 0) = peer.log(from).filter { it.str("line") == "net-reject" && it.str("class") == cls }

    @Test
    fun aForeignServerIsAPinMismatchAndSeesNoDevice() = case {
        withPeer { peer ->
            assertEquals("pin-mismatch", attempt(peer, phone, server2))
            assertEquals(0, phone.used.get(), "the device key was used")
            val line = peer.awaitLog("net-reject")
            assertEquals("tls", line.str("class"))
            assertEquals("", line.str("pin"))
            note("2 foreign server pin: client pin-mismatch; log $line")
        }
    }

    @Test
    fun aRevokedDeviceIsCutOffAndTheOtherStays() = case {
        withPeer(phone to "phone-1", mac to "mac.1") { peer ->
            val gone = open(peer).talk("echo").apply { echoes("a") }
            val stays = open(peer, mac).talk("echo").apply { echoes("b") }
            val m = peer.mark()
            val t = System.nanoTime()
            peer.devices(mac to "mac.1")
            assertEquals("end", soon(5_000) { gone.end() })
            val ms = msSince(t)
            val line = peer.awaitLog("net-revoked", m)
            assertEquals(1, line.int("conns"))
            val next = attempt(peer)
            assertTrue(next in REFUSED, next)
            val again = peer.awaitLog("net-reject", m) { it.str("class") == "unknown-key" }
            stays.echoes("still here")
            peer.devices(phone to "phone-1", mac to "mac.1")
            val back = comesBack(peer)
            note("3 revoked: live client 'end' after $ms ms; log $line; next attempt $next, log $again; row back: in after $back ms")
            assertTrue(ms < 1_000, "cut off after $ms ms")
            stays.pipe.close()
        }
    }

    /** Attempts until one gets the magic; the ms it took. */
    internal suspend fun comesBack(peer: NetPeer, vararg pins: NetVectorKey = arrayOf(server1)): Long {
        val t = System.nanoTime()
        soon(10_000) {
            while (true) {
                if (ending { open(peer, phone, *pins).talk("echo").apply { echoes("again"); pipe.close() } } == "end") break
                delay(50)
            }
        }
        return msSince(t)
    }

    @Test
    fun revokingTheOnlyDeviceClosesTheDoor() = case {
        withPeer { peer ->
            val c = open(peer).talk("echo").apply { echoes("a") }
            val m = peer.mark()
            val t = System.nanoTime()
            peer.write("crd/net/devices", "")
            assertEquals("end", soon(5_000) { c.end() })
            val ms = msSince(t)
            val line = peer.awaitLog("net-closed", m)
            assertEquals("no-devices", line.str("why"))
            val next = attempt(peer)
            note("3 last device revoked: live client 'end' after $ms ms; log $line; next attempt $next")
            assertEquals(closedDoor, next)
            assertTrue(ms < 1_000, "cut off after $ms ms")
        }
    }

    @Test
    fun crdNetOffClosesAtOnceAndItsRemovalOpensAgain() = case {
        withPeer { peer ->
            val c = open(peer).talk("echo").apply { echoes("a") }
            val m = peer.mark()
            val t = System.nanoTime()
            peer.write("crd-net.off", "")
            assertEquals("end", soon(5_000) { c.end() })
            val ms = msSince(t)
            val line = peer.awaitLog("net-closed", m)
            assertEquals("crd-net.off", line.str("why"))
            val next = attempt(peer)
            peer.remove("crd-net.off")
            val back = comesBack(peer)
            note("3 crd-net.off: live client 'end' after $ms ms; log $line; next attempt $next; file gone: in after $back ms")
            assertEquals(closedDoor, next)
            assertTrue(ms < 1_000, "closed after $ms ms")
        }
    }

    @Test
    fun crdOffLeavesFiveSecondsForTheBye() = case {
        withPeer { peer ->
            val c = open(peer).talk("echo").apply { echoes("a") }
            val m = peer.mark()
            val t = System.nanoTime()
            peer.write("crd.off", "")
            val line = peer.awaitLog("net-closed", m)
            assertEquals("crd.off", line.str("why"))
            val next = attempt(peer)
            peer.command("say BYE")
            assertContentEquals("BYE\n".toByteArray(), c.take(4))
            assertEquals("end", soon(8_000) { c.end() })
            val lived = (System.nanoTime() - line.at) / 1_000_000
            val ms = msSince(t)
            peer.remove("crd.off")
            val back = comesBack(peer)
            note("3 crd.off: log $line after ${line.msAfter(t)} ms; next attempt $next; BYE read; live client 'end' $lived ms after the line ($ms ms after the file); file gone: in after $back ms")
            assertEquals(closedDoor, next)
            assertTrue(line.msAfter(t) < 1_000, "closed after ${line.msAfter(t)} ms")
            assertTrue(lived in 4_500..6_000, "a live connection ended $lived ms after the door closed")
        }
    }

    @Test
    fun aMegabyteEachWayAtTheSameTime() = case {
        withPeer { peer ->
            val size = 1 shl 20
            val c = open(peer).talk("duplex $size")
            val mine = pattern(size, 'C')
            val t = System.nanoTime()
            val firstIn = AtomicLong()
            val got = async { val head = c.take(1); firstIn.set(System.nanoTime()); head + c.take(size - 1) }
            c.pipe.write(mine)
            val written = System.nanoTime()
            assertContentEquals(pattern(size, 'S'), got.await())
            val sha = MessageDigest.getInstance("SHA-256").digest(mine).joinToString("") { "%02x".format(it) }
            assertEquals("ok $sha\n", String(c.take(68)))
            assertTrue(firstIn.get() < written, "the server's bytes came only after ours were out")
            note("4 1 MiB each way: ${msSince(t)} ms, contents equal on both sides")
            c.pipe.close()
        }
    }

    /** Writes until the server's side is full; the job ends with the failure of the stuck write. */
    internal suspend fun CoroutineScope.fill(c: NetClient) = async {
        ending { while (true) c.pipe.write(ByteArray(16 * 1024)) }
    }.also { w ->
        soon(20_000) { while ((c.pipe.stuckInTransportMs() ?: 0) < 500) { check(w.isActive) { "the write ended" }; delay(10) } }
    }

    @Test
    fun closeEndsAWriteTheServerDoesNotRead() = case {
        withPeer { peer ->
            val c = open(peer).talk("hold")
            val writer = fill(c)
            val reader = async { c.end() }
            delay(100)
            val t = System.nanoTime()
            launch(Dispatchers.IO) { c.pipe.close() }
            val w = soon(10_000) { writer.await() }
            val r = soon(10_000) { reader.await() }
            val ms = msSince(t)
            val held = peer.status()
            peer.command("release")
            val end = peer.await("end") { it.ev == "end" }
            peer.awaitKnown(0)
            note("5 server does not read, client closes: write '$w', read '$r' within $ms ms; server meanwhile $held; when it reads $end")
            assertTrue(ms < 1_000, "ended $ms ms after close")
        }
    }

    @Test
    fun crdNetOffEndsAClientWhoseWriteIsStuck() = case {
        withPeer { peer ->
            val c = open(peer).talk("hold")
            val writer = fill(c)
            val t = System.nanoTime()
            peer.write("crd-net.off", "")
            val w = soon(10_000) { writer.await() }
            val ms = msSince(t)
            note("5 server does not read, crd-net.off: write '$w' after $ms ms; log ${peer.awaitLog("net-closed")}")
            c.pipe.close()
            peer.command("release")
            assertTrue(ms < 1_000, "ended after $ms ms")
        }
    }

    @Test
    fun closeEndsAServerWhoseClientDoesNotRead() = case {
        withPeer { peer ->
            val c = open(peer).talk("flood")
            peer.await("flood") { it.ev == "mode" }
            delay(1_500) // its buffers are full by now and the write is stuck
            assertEquals(0, peer.all().count { it.ev == "end" })
            val t = System.nanoTime()
            c.pipe.close()
            val closed = msSince(t)
            val end = peer.await("end") { it.ev == "end" }
            note("5 client does not read, client closes in $closed ms; server ${end.msAfter(t)} ms later: $end")
            assertTrue(closed < 1_000, "close took $closed ms")
            assertTrue(end.msAfter(t) < 1_000, "the server's write ended after ${end.msAfter(t)} ms")
            peer.awaitKnown(0)
        }
    }

    @Test
    fun revocationEndsAServerWhoseClientDoesNotRead() = case {
        withPeer(phone to "phone-1", mac to "mac.1") { peer ->
            val c = open(peer).talk("flood")
            peer.await("flood") { it.ev == "mode" }
            delay(1_500)
            val t = System.nanoTime()
            peer.devices(mac to "mac.1")
            val end = peer.await("end") { it.ev == "end" }
            val r = soon(10_000) { c.end() }
            note("5 client does not read, revoked: server ${end.msAfter(t)} ms after the file: $end; client reads what was under way, then '$r'")
            assertEquals("end", r)
            assertTrue(end.msAfter(t) < 1_000, "the server's write ended after ${end.msAfter(t)} ms")
            c.pipe.close()
        }
    }

    @Test
    fun theFifthConnectionOfADeviceReplacesItsOldest() = case {
        withPeer(phone to "phone-1", mac to "mac.1") { peer ->
            val other = open(peer, mac).talk("echo").apply { echoes("older than all") }
            val four = List(4) { open(peer).talk("echo").apply { echoes("n$it") } }
            val t = System.nanoTime()
            val fifth = open(peer).talk("echo").apply { echoes("fifth") }
            val inAfter = msSince(t)
            assertEquals("end", soon(5_000) { four[0].end() })
            val ms = msSince(t)
            val line = peer.awaitLog("net-reject")
            assertEquals("replaced", line.str("class"))
            assertEquals(1, line.int("n"))
            assertEquals(phone.pin.take(16), line.str("pin"))
            for (c in four.drop(1) + fifth + other) c.echoes("alive")
            assertEquals(5, peer.status().int("known"))
            note("6 fifth connection: in after $inAfter ms, the oldest 'end' after $ms ms; log $line; the others live on")
            (four + fifth + other).forEach { it.pipe.close() }
            assertTrue(ms < 1_000, "the oldest ended after $ms ms")
        }
    }

    @Test
    fun handlersThatHangLimitTheReplacements() = case {
        withPeer(phone to "phone-1", mac to "mac.1") { peer ->
            val held = List(8) { i -> open(peer).talk("hold").also { peer.await("hold $i") { e -> e.ev == "mode" && e.int("id") == i + 1 } } }
            val ninth = attempt(peer)
            val line = peer.awaitLog("net-reject", ms = 15_000) { it.str("class") == "handlers" }
            assertEquals("bytes", attempt(peer, mac), "another device")
            peer.command("release")
            val back = comesBack(peer)
            note("6 eight connections whose handlers hang: the ninth '$ninth'; log $line; another device gets in; handlers go on: in after $back ms")
            assertTrue(ninth in REFUSED, ninth)
            held.forEach { it.pipe.close() }
        }
    }

    @Test
    fun whatWasSentBeforeTheRevocationNeverReachesTheHandler() = case {
        for (how in listOf("revoked", "crd-net.off")) withPeer(phone to "phone-1", mac to "mac.1") { peer ->
            val c = open(peer).talk("sip")
            peer.await("sip") { it.ev == "mode" }
            c.pipe.write(ByteArray(64 * 1024)) // the first record is decoded for the sip, the rest waits below TLS
            assertEquals(0, peer.await("sipped") { it.ev == "sipped" }.int("buffered"))
            delay(200)
            if (how == "revoked") peer.devices(mac to "mac.1") else peer.write("crd-net.off", "")
            assertEquals("end", soon(5_000) { c.end() })
            peer.command("release")
            val end = peer.await("end") { it.ev == "end" }
            c.pipe.close()
            note("3 64 KiB sent just before $how, the handler reads after it: $end")
            assertEquals("0", end.str("bytes"))
            assertEquals("killed", end.str("err"))
            assertEquals("true", end.str("done"))
        }
    }

    @Test
    fun aRotatedServerKeyIsAcceptedByThePinPairOnly() = case {
        withPeer { peer ->
            val both = open(peer, phone, server1, server2).talk("echo").apply { echoes("a") }
            val m = peer.mark()
            val t = System.nanoTime()
            peer.serverKey(server2)
            assertEquals("end", soon(5_000) { both.end() })
            val ms = msSince(t)
            val line = peer.awaitLog("net-closed", m)
            assertEquals("changed", line.str("why"))
            val back = comesBack(peer, server1, server2)
            val old = attempt(peer, phone, server1)
            assertEquals("pin-mismatch", old)
            open(peer, phone, server2).talk("echo").apply { echoes("next only"); pipe.close() }
            note("7 rotation: live client 'end' after $ms ms; both pins: in after $back ms; the old pin alone: $old; log ${peer.log(m)}")
            assertTrue(ms < 1_000, "ended after $ms ms")
        }
    }
}

class NetCarrierTcpIntegrationTest : NetCarrierCases() {
    override val way = "tcp"
    override val closedDoor = "unreachable"
    override fun dial(peer: NetPeer): SocketDial = TcpDial("127.0.0.1", peer.port)
}

class NetCarrierWsIntegrationTest : NetCarrierCases() {
    override val way = "ws"
    override val closedDoor = "gate" // the stand-in's 502, as cloudflared answers for a dead service
    override fun dial(peer: NetPeer): SocketDial = WebSocketDial("ws://${peer.all().first { it.ev == "tunnel" }.str("addr")}/")

    private suspend fun tunnel(peer: NetPeer, what: String) { val m = peer.mark(); peer.command("tunnel $what"); peer.await(what, m) { it.ev == "tunnel-$what" } }

    @Test
    fun aWebSocketCutInTheMiddleEndsBothSides() = case {
        for (how in listOf("cut", "close")) withPeer { peer ->
            val c = open(peer).talk("echo")
            val writer = async { ending { while (true) c.pipe.write(ByteArray(16 * 1024)) } }
            c.take(256 * 1024)
            val reader = async { c.end() }
            val t = System.nanoTime()
            tunnel(peer, how)
            val r = soon(10_000) { reader.await() }
            val w = soon(10_000) { writer.await() }
            val ms = msSince(t)
            c.pipe.close()
            val end = peer.await("end") { it.ev == "end" }
            peer.awaitKnown(0)
            note("8 tunnel $how: client read '$r', write '$w' within $ms ms; server $end; log ${peer.log().drop(1)}")
            assertEquals("end", r)
            assertTrue(ms < 1_000, "ended after $ms ms")
            comesBack(peer)
        }
    }

    @Test
    fun aWebSocketCutInsideTheHandshakeIsNoPinMismatch() = case {
        withPeer { peer ->
            val seen = HashMap<String, Int>()
            repeat(30) { i ->
                val attempt = async { attempt(peer) }
                delay(i * 2L)
                while (attempt.isActive) { peer.command("tunnel cut"); delay(20) }
                seen.merge(attempt.await(), 1, Int::plus) // "bytes": the magic came before the cut
            }
            note("8 cut while opening, 30x: client $seen; log ${peer.log().drop(1)}")
            assertTrue(seen.keys.none { it == "pin-mismatch" || it == "alpn" || it == "end" }, "$seen")
        }
    }

    @Test
    fun fourDeadConnectionsDoNotLockTheDeviceOut() = case {
        withPeer { peer ->
            repeat(4) { open(peer).talk("echo").echoes("n$it") }
            tunnel(peer, "freeze")
            // the client gives up on them later; nobody tells the server at all
            val took = List(5) {
                val t = System.nanoTime()
                open(peer).talk("echo").echoes("again $it")
                msSince(t).also { tunnel(peer, "freeze") } // this one is dead too: every place is
            }
            assertEquals(4, peer.status().int("known"))
            peer.await("5 replaced", ms = 15_000) { replaced(peer) == 5 }
            note("6 four dead connections behind a frozen tunnel: five more, each in after $took ms; log ${peer.log().drop(1)}")
            assertTrue(took.all { it < 1_000 }, "$took")
        }
    }

    private fun replaced(peer: NetPeer) = peer.log().filter { it.str("class") == "replaced" }.sumOf { it.int("n") }

    @Test
    fun anIdleLinkLivesOnPingsAndAFrozenOneEndsOnThem() = case(150_000) {
        withPeer { peer ->
            val c = open(peer).talk("echo").apply { echoes("a") }
            delay(35_000) // two pings and their answers
            c.echoes("idle but alive")
            val end = async { c.end() }
            tunnel(peer, "freeze")
            val t = System.nanoTime()
            val r = soon(60_000) { end.await() }
            val ms = msSince(t)
            val held = peer.status()
            c.pipe.close()
            note("8 frozen: the client '$r' after $ms ms; server then $held")
            assertTrue(ms < 40_000, "a dead link ended after $ms ms")
        }
    }

    /** The tunnel behind a name whose first address is 127.0.0.2 ([first] prepares it, given the port), the second the real one. */
    private suspend fun overASecondAddress(what: String, first: (Int) -> Closeable) = withPeer { peer ->
        val port = peer.all().first { it.ev == "tunnel" }.str("addr").substringAfter(':').toInt()
        val dns = object : Dns {
            override fun lookup(hostname: String) = listOf("127.0.0.2", "127.0.0.1").map(InetAddress::getByName)
        }
        first(port).use {
            val t = System.nanoTime()
            val c = NetClient(TlsCrpTransport(WebSocketDial("ws://two.invalid:$port/", dns = dns), setOf(server1.pin), phone).open()).talk("echo")
            c.echoes("over the second address")
            val ms = msSince(t)
            c.pipe.close()
            assertEquals(1, peer.all().count { it.ev == "conn" })
            note("9 the first address $what: in over the second after $ms ms, server saw one connection; log ${peer.log().drop(1)}")
            assertTrue(ms < 10_000, "in after $ms ms")
        }
    }

    @Test
    fun aNameWhoseFirstAddressRefusesGetsInOverTheSecond() = case { overASecondAddress("refuses") { Closeable {} } }

    @Test
    fun aNameWhoseFirstAddressIsSilentGetsInOverTheSecond() = case {
        overASecondAddress("is silent") { port ->
            // a listener whose queue is full answers no SYN
            val listener = ServerSocket(port, 1, InetAddress.getByName("127.0.0.2"))
            val fill = ArrayList<Socket>()
            try {
                while (true) {
                    check(fill.size < 16) { "the queue of 127.0.0.2 does not fill" }
                    fill += Socket()
                    fill.last().connect(InetSocketAddress("127.0.0.2", port), 300)
                }
            } catch (_: SocketTimeoutException) {
            }
            Closeable { fill.forEach { it.close() }; listener.close() }
        }
    }

    @Test
    fun aWriteThatWaitsLongerThanTenSecondsKeepsItsConnection() = case {
        withPeer { peer ->
            val c = open(peer).talk("hold")
            val writer = fill(c)
            delay(12_000)
            note("5 server does not read for 12 s: the write ${if (writer.isActive) "still waits" else "ended: '${writer.await()}'"}")
            val waits = writer.isActive
            c.pipe.close()
            peer.command("release")
            assertTrue(waits, "the carrier ended the connection by itself")
        }
    }

    @Test
    fun aReaderThatWaitsLongerThanThePingsKeepsItsConnection() = case(150_000) {
        withPeer { peer ->
            val c = open(peer).talk("flood")
            val started = peer.await("flood") { it.ev == "mode" }.at
            delay(40_000)
            val ended = peer.all().firstOrNull { it.ev == "end" }
            note("5 client does not read for 40 s: server ${ended?.let { "ended after ${it.msAfter(started)} ms: $it" } ?: "still writing"}; client then reads '${soon(10_000) { if (ended == null) c.first() else c.end() }}'")
            c.pipe.close()
            assertEquals(null, ended, "the connection ended while the app only read slowly")
        }
    }
}
