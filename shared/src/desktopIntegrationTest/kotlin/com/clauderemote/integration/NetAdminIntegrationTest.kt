package com.clauderemote.integration

import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.crp.carrier.CarrierException
import com.clauderemote.session.service.crp.carrier.TcpDial
import com.clauderemote.session.service.crp.carrier.TlsCrpTransport
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.pair.ComparedSsh
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.FileDeviceKeys
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.NetAction
import com.clauderemote.session.service.crp.pair.NetAdmin
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetExec
import com.clauderemote.session.service.crp.pair.NetInput
import com.clauderemote.session.service.crp.pair.NetOutcome
import com.clauderemote.session.service.crp.pair.NetReason
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.NetSent
import com.clauderemote.session.service.crp.pair.PairEnd
import com.clauderemote.session.service.crp.pair.PairQuestions
import com.clauderemote.session.service.crp.pair.Pairing
import com.clauderemote.session.service.crp.pair.PairingCheck
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.session.service.crp.pair.PairingStore
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** A server with crd (`CRD_BIN`), administered over a real sshd by the app's pairing code; [entry] opens its network entry (`NETPEER_BIN`). */
internal class NetAdminRig : Closeable {
    private val fx = CrdFixture.start()
    private val f = fx.f
    private val cr = File(f.home, ".claude-remote")
    private val sessions = CopyOnWriteArrayList<Session>()
    private var peer: Process? = null
    val at = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { "127.0.0.1:${it.localPort}" }

    /** The connection every command goes over, and the SSH key the app holds the server to. */
    var ssh: Session = connect()
    var saved: String = keyOf(ssh)
    val net = Net()

    fun file(name: String) = File(cr, name)
    fun mode(f: File, m: String) { Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString(m)) }
    fun connect(): Session = f.openRawSession().also { sessions += it }
    fun keyOf(s: Session) = PinnedHostKey(s.hostKey.type, s.hostKey.key).fingerprint
    fun changeHostKey() = f.replaceHostKey()
    fun withoutCrd(block: () -> Unit) { fx.removeShim(); try { block() } finally { fx.restoreShim() } }

    fun entry() {
        val bin = System.getenv(NetPeer.BIN)?.let(::File)?.takeIf { it.canExecute() }
        if (bin == null) {
            if (System.getenv("CI") != null) fail("${NetPeer.BIN} is not set or not executable: CI must build netpeer for this test (tests.yml)")
            assumeTrue("${NetPeer.BIN} not set (go build ./internal/netin/netpeer in crd/)", false)
        }
        file("netpeer-test").writeText("")
        peer = ProcessBuilder(bin!!.path, cr.path, at)
            .redirectOutput(File(f.root, "netpeer.log")).redirectError(File(f.root, "netpeer.err")).start()
    }

    /** One exec channel of [ssh] per command, and only when [ssh] was made under the key it is meant for. */
    inner class Net(private val before: String = "") : NetExec {
        val sent = CopyOnWriteArrayList<String>()
        val outs = CopyOnWriteArrayList<String>()
        var loses: (Int) -> Boolean = { false }
        /** Sends over [ssh] whatever key it was given, as an exec that forgot to look. */
        var careless = false

        override suspend fun run(serverId: String, hostKey: String, cmd: String, stdin: ByteArray?, totalMs: Long): NetSent = withContext(Dispatchers.IO) {
            val over = ssh
            if (keyOf(over) != hostKey && !careless) return@withContext NetSent.OtherHostKey
            sent += cmd.removePrefix(NetAdmin.CRD + " net ")
            val n = sent.size
            val ch = over.openChannel("exec") as ChannelExec
            ch.setCommand(before + cmd)
            val from = ch.inputStream
            val to = ch.outputStream
            try {
                ch.connect(10_000)
                if (stdin != null) { to.write(stdin); to.flush() } // and left open: nobody has to close it
                val out = async { from.readBytes().decodeToString() }
                val end = System.nanoTime() + totalMs * 1_000_000
                while (!ch.isClosed) { if (System.nanoTime() > end) throw ExecUnavailable(ExecUnavailableReason.TIMEOUT); delay(10) }
                outs += out.await()
                if (loses(n)) throw ExecUnavailable(ExecUnavailableReason.IO)
                NetSent.Answered(ExecResult(outs.last(), ch.exitStatus), keyOf(over))
            } finally {
                ch.disconnect()
            }
        }
    }

    fun admin(over: NetExec = net) = NetAdmin(ComparedSsh("s", saved, ComparedWith.CONSOLE, 1), { saved }, over)
    /**
     * The first `pair` has begun at the server (its CRD_NET_BEGIN is here) when [between] runs; its input goes only then, so
     * what [between] does comes first at the server's lock. Everything else goes over [net].
     */
    inner class Held(private val between: suspend () -> Unit) : NetExec {
        private var held = false

        override suspend fun run(serverId: String, hostKey: String, cmd: String, stdin: ByteArray?, totalMs: Long): NetSent = withContext(Dispatchers.IO) {
            if (stdin == null || held) return@withContext net.run(serverId, hostKey, cmd, stdin, totalMs)
            held = true
            val over = ssh
            val ch = over.openChannel("exec") as ChannelExec
            ch.setCommand(cmd)
            val from = ch.inputStream
            val to = ch.outputStream
            try {
                ch.connect(10_000)
                val begin = from.readNBytes("CRD_NET_BEGIN\n".length).decodeToString()
                assertEquals("CRD_NET_BEGIN\n", begin)
                delay(300) // BEGIN is written before the files are looked at
                between()
                to.write(stdin); to.flush()
                val out = begin + from.readBytes().decodeToString()
                while (!ch.isClosed) delay(10)
                NetSent.Answered(ExecResult(out, ch.exitStatus), keyOf(over))
            } finally {
                ch.disconnect()
            }
        }
    }

    suspend fun list() = admin().list()

    /** As the screen does it: a list, the user's word, and `on` with that list. */
    suspend fun on(over: NetExec = net): NetOutcome = admin(over).on(at, list())

    /** [server]: one app pairs with one server only once at a time, so phones that pair at once have it under ids of their own. */
    inner class Phone(val name: String, install: String = "install-1", val net: NetExec = this@NetAdminRig.net, private val server: String = "s") {
        val keys = FileDeviceKeys(File(f.root, "phones/$name/net-device.key").toPath())
        val records = PairingStore(InMemoryKeyValueStore(), install) { saved }
        val steps = CopyOnWriteArrayList<String>()
        var replaces: Boolean? = true
        var agrees = true
        var whileSettling: suspend () -> Unit = {}
        private val ask = object : PairQuestions {
            override suspend fun compared(fingerprint: String) = ComparedWith.CONSOLE
            override suspend fun newKey(why: KeyFail) = true
            override suspend fun name(name: String): String? = "Good"
            override suspend fun replacesOld(old: NetDevice): Boolean? { steps += "replaces ${old.name}/${old.dev}"; return replaces }
            override suspend fun pairAnyway(now: NetAnswer): Boolean { steps += "anyway"; return agrees }
        }

        suspend fun pair() = Pairing(keys, records, { saved }, net, ask, { _, _, dev -> steps += "settle $dev"; whileSettling(); keyOf(ssh) }).run(server, name)
        suspend fun paired(): PairingRecord = assertIs<PairEnd.Paired>(pair()).record
        fun key() = keys.read() as DeviceKeyState.Ready
        fun record() = records.paired(server, keys.read())

        suspend fun open(): CrpPipe {
            val r = record()!!
            val (host, port) = r.addr.split(':')
            return TlsCrpTransport(TcpDial(host, port.toInt()), setOf(r.pin), key().identity).open()
        }

        /** "magic" = let in, otherwise how it ended. */
        suspend fun connects(): String = try {
            val p = open()
            try { if (p.read()?.take(4) == Crp.MAGIC.take(4)) "magic" else "end" } finally { p.close() }
        } catch (e: CarrierException) { e.fail.wire } catch (_: java.io.IOException) { "io" }

        suspend fun awaitIn() = await("let in") { connects() == "magic" }
        suspend fun awaitOut() = await("kept out") { connects() != "magic" }
    }

    suspend fun await(what: String, ok: suspend () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!ok()) { if (System.nanoTime() > end) fail("not $what within 10 s"); delay(100) }
    }

    override fun close() {
        peer?.let { p ->
            runCatching { p.outputStream.close() } // the end of its stdin ends it
            if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroyForcibly().waitFor()
        }
        sessions.forEach { runCatching { it.disconnect() } }
        fx.close()
    }

    companion object {
        fun case(ms: Long = 150_000, block: suspend CoroutineScope.(NetAdminRig) -> Unit) =
            NetAdminRig().use { r -> runBlocking { withTimeout(ms) { block(r) } } }
    }
}

/**
 * The app's `crd net` client and pairing against the real `crd net`: the two were written apart from one set of vectors
 * (`protocol/crp/net/admin.json`), here they meet, over a real sshd and with the device then connecting through crd's entry.
 */
class NetAdminIntegrationTest {
    @Test
    fun aWholeLife() = NetAdminRig.case { r ->
        r.entry()
        val a = r.Phone("Pixel Ž 📱")
        val b = r.Phone("Second")
        val c = r.Phone("Third")
        r.list().let { assertEquals("closed crd-net.on", it.entry); assertTrue(it.devicesKnown); assertNull(it.pin); assertNotNull(it.switch) }
        assertEquals(NetReason.NOT_SET_UP, assertIs<PairEnd.Stopped>(a.pair()).answer.reason)
        val on = r.on()
        assertEquals(NetResult.ON, on.answer.result)
        assertEquals("closed devices", on.now!!.entry)
        val ra = a.paired()
        assertEquals(on.answer.pin to r.at, ra.pin to ra.addr)
        a.awaitIn()
        assertEquals(ra.pin, a.paired().pin, "a repeated pairing changes nothing")
        assertEquals(1, r.list().devices.size)

        b.replaces = false
        val rb = b.paired()
        assertEquals(listOf("replaces Pixel Ž 📱/install-1", "settle install-1"), b.steps.toList())
        b.awaitIn(); a.awaitIn()
        val rc = c.paired()
        assertEquals("install-1", rc.dev)
        c.awaitIn(); a.awaitOut()
        assertEquals(setOf("Second", "Third"), r.list().devices.map { it.name }.toSet())
        assertEquals(PairingCheck.HOLDS, c.records.refresh("s", c.keys.read(), r.list()))

        assertEquals(NetReason.CHANGED, r.admin().revoke(rb.dev, rc.ownPin).answer.reason)
        val pipe = b.open()
        pipe.read()
        assertEquals(NetResult.REVOKED, r.admin().revoke(rb.dev, rb.ownPin).answer.result)
        withTimeout(5_000) { runCatching { while (pipe.read() != null) Unit } }
        pipe.close()
        assertEquals(NetResult.GONE, r.admin().revoke(rb.dev, rb.ownPin).answer.result)
        assertEquals(PairingCheck.NOT_LISTED, b.records.refresh("s", b.keys.read(), r.list()))
        assertEquals(rb, b.record(), "the record is the user's to end")

        assertEquals(NetResult.OFF, r.admin().off().answer.result)
        c.awaitOut()
        assertEquals("closed crd-net.off", r.list().entry)
        b.paired()
        assertEquals("closed crd-net.off", r.list().entry, "a pairing opens nothing that is switched off")
        assertEquals("ready", r.on().now!!.entry)
        c.awaitIn()

        assertEquals(NetResult.RESET, r.admin().reset().answer.result)
        r.list().let { assertNull(it.pin); assertEquals(PairingCheck.OTHER_KEY, c.records.refresh("s", c.keys.read(), it)) }
        assertNotEquals(on.answer.pin, r.on().answer.pin)
        a.paired(); a.awaitIn()
        assertEquals("pin-mismatch", c.connects())
    }

    @Test
    fun aSwitchOffWinsOverAnOlderConfirmation() = NetAdminRig.case { r ->
        r.on()
        r.admin().off()
        val seen = r.list()
        r.on()
        r.admin().off()
        r.net.sent.clear()
        assertEquals(NetReason.CHANGED, r.admin().on(r.at, seen).answer.reason)
        assertEquals(1, r.net.sent.size, "and it is not sent again")
        assertEquals("closed crd-net.off", r.list().entry)
        assertEquals(NetResult.ON, r.on().answer.result)
    }

    @Test
    fun aConnectionUnderTheOldHostKeyIsNotUsed() = NetAdminRig.case { r ->
        r.on()
        val sent = r.net.sent.size
        r.changeHostKey()
        val fresh = r.connect()
        assertNotEquals(r.saved, r.keyOf(fresh))
        r.saved = r.keyOf(fresh) // the user compared and accepted it; the open connection is still the old one
        assertEquals(NetResult.OTHER_HOST_KEY, r.list().result)
        assertEquals(NetResult.OTHER_HOST_KEY, assertIs<PairEnd.Stopped>(r.Phone("A").pair()).answer.result)
        assertEquals(sent, r.net.sent.size)
        // an exec that sends all the same: the server does list the device, but nothing that came back this way is believed
        r.net.careless = true
        val b = r.Phone("B")
        assertEquals(NetResult.UNKNOWN, r.list().result)
        assertEquals(NetAction.UNKNOWN, assertIs<PairEnd.Stopped>(b.pair()).answer.action)
        assertNull(b.record())
        r.net.careless = false
        r.ssh = fresh
        assertEquals(listOf("B"), r.list().devices.map { it.name })
        assertEquals("install-1", b.paired().dev)
    }

    @Test
    fun theNameTheServerKnowsTheKeyUnderIsTakenOver() = NetAdminRig.case { r ->
        r.on()
        val a = r.Phone("A")
        a.keys.create()
        assertEquals(NetResult.PAIRED, r.admin().pair(a.key().pin, "other", "A").answer.result)
        r.net.sent.clear()
        assertEquals("other", a.paired().dev)
        assertEquals(listOf("settle install-1"), a.steps.toList())
        assertEquals(listOf("pair", "list", "pair"), r.net.sent.toList())
        assertEquals("other", r.list().devices.single().dev)
    }

    @Test
    fun aDeviceRemovedDuringTheSettlingIsNotBroughtBackUnasked() = NetAdminRig.case { r ->
        r.on()
        val a = r.Phone("A")
        a.keys.create()
        r.admin().pair(a.key().pin, "other", "A")
        a.whileSettling = { assertEquals(NetResult.REVOKED, r.admin().revoke("other", a.key().pin).answer.result) }
        a.agrees = false
        assertEquals(PairEnd.Cancelled, a.pair())
        assertEquals(listOf("settle install-1", "anyway"), a.steps.toList())
        assertTrue(r.list().devices.isEmpty())
    }

    @Test
    fun theFirstSwitchingOnDuringAPairingIsAskedAbout() = NetAdminRig.case { r ->
        val a = r.Phone("A", net = r.Held { assertEquals(NetResult.ON, r.on().answer.result) })
        val record = a.paired()
        assertEquals(listOf("anyway"), a.steps.toList())
        assertEquals(r.list().pin, record.pin)
    }

    @Test
    fun aResetDuringAPairingIsAskedAbout() = NetAdminRig.case { r ->
        val old = r.on().answer.pin
        for (agrees in listOf(false, true)) {
            val a = r.Phone("A$agrees", net = r.Held { r.admin().reset(); assertEquals(NetResult.ON, r.on().answer.result) })
            a.agrees = agrees
            val end = a.pair()
            assertEquals(listOf("anyway"), a.steps.toList())
            if (agrees) {
                assertNotEquals(old, assertIs<PairEnd.Paired>(end).record.pin)
                assertEquals(r.list().pin, a.record()!!.pin)
            } else {
                assertEquals(PairEnd.Cancelled, end)
                assertTrue(r.list().devices.isEmpty())
                assertNull(a.record())
            }
        }
    }

    @Test
    fun aRevokeDuringAPairingIsNotUndoneUnasked() = NetAdminRig.case { r ->
        r.on()
        val first = r.Phone("A").paired()
        val again = r.Phone("A", net = r.Held { assertEquals(NetResult.REVOKED, r.admin().revoke(first.dev, first.ownPin).answer.result) })
        again.agrees = false
        assertEquals(PairEnd.Cancelled, again.pair())
        assertTrue(r.list().devices.isEmpty())
    }

    @Test
    fun aServerForgottenDuringItsFirstPairingStaysForgotten() = NetAdminRig.case { r ->
        r.on()
        lateinit var a: NetAdminRig.Phone
        a = r.Phone("A", net = r.Held { a.records.forget("s") })
        assertEquals(PairEnd.Overtaken(sent = true), a.pair())
        assertNull(a.record())
        assertEquals(1, r.list().devices.size)
    }

    @Test
    fun aDirectoryOthersMayWriteToIsRefused() = NetAdminRig.case { r ->
        r.on()
        val a = r.Phone("A")
        val ra = a.paired()
        val dir = r.file("crd/net")
        val was = Files.getPosixFilePermissions(dir.toPath())
        r.mode(dir, "rwxrwxr-x")
        r.list().let {
            assertFalse(it.devicesKnown)
            assertEquals("bad", it.files["dir"])
            assertEquals(PairingCheck.UNKNOWN, a.records.refresh("s", a.keys.read(), it))
        }
        assertEquals(NetReason.BAD_DIR, assertIs<PairEnd.Stopped>(a.pair()).answer.reason)
        assertEquals(NetReason.BAD_DIR, r.on().answer.reason)
        assertEquals(NetReason.BAD_DIR, r.admin().revoke(ra.dev, ra.ownPin).answer.reason)
        r.admin().off().let { // the switch is written, but the lock beside the key cannot be had
            assertEquals(NetAction.UNKNOWN to NetReason.IO, it.answer.action to it.answer.detail)
            assertFalse(it.now!!.entry == "ready")
        }
        assertTrue(r.file("crd-net.off").exists())
        Files.setPosixFilePermissions(dir.toPath(), was)
        assertEquals("ready", r.on().now!!.entry)
    }

    @Test
    fun brokenFilesAreNamedAndLeftAlone() = NetAdminRig.case { r ->
        r.on()
        val a = r.Phone("A")
        a.paired()
        val devices = r.file("crd/net/devices")
        val good = devices.readText()
        devices.writeText(good + "rubbish\n")
        r.list().let { assertFalse(it.devicesKnown); assertTrue(it.devices.isEmpty()); assertNotNull(it.pin) }
        assertEquals(NetReason.BAD_LIST, assertIs<PairEnd.Stopped>(a.pair()).answer.reason)
        assertEquals(NetReason.BAD_LIST, r.on().answer.reason)
        assertEquals(good + "rubbish\n", devices.readText())
        devices.writeText(good)
        val key = r.file("crd/net/server.key")
        val text = key.readText()
        key.writeText("x")
        assertEquals(NetReason.BAD_KEY, assertIs<PairEnd.Stopped>(a.pair()).answer.reason)
        assertTrue(key.delete())
        assertEquals(NetReason.KEY_LOST, r.on().answer.reason)
        key.writeText(text)
        r.mode(key, "rw-------")
        assertEquals("ready", r.on().now!!.entry)
    }

    @Test
    fun lostAnswers() = NetAdminRig.case { r ->
        r.on()
        val net = r.Net().apply { loses = { it <= 2 } }
        val a = r.Phone("A", net = net)
        a.paired()
        assertEquals(listOf("pair", "pair", "list"), net.sent.toList())
        val revoke = r.Net().apply { loses = { it == 1 } }
        assertEquals(NetResult.GONE, r.admin(revoke).revoke("install-1", a.key().pin).answer.result)
        val off = r.Net().apply { loses = { it == 1 } }
        assertEquals(NetResult.OFF, r.admin(off).off().answer.result)
        val on = r.Net().apply { loses = { it == 1 } }
        r.on(on).let { assertEquals(NetAction.UNKNOWN, it.answer.action); assertEquals(r.at, it.now!!.addr) }
        assertEquals(listOf("on", "list"), on.sent.map { it.substringBefore(' ') }, "`on` is never sent again by itself")
    }

    @Test
    fun aServerWithoutCrdAndOneThatTalks() = NetAdminRig.case { r ->
        r.withoutCrd { runBlocking { assertEquals(NetResult.UNSUPPORTED, r.admin().off().answer.result) } }
        val noisy = r.Net("echo Welcome; echo CRD_NETWORK is up; printf 'no line end'; ")
        assertEquals(NetResult.ON, r.on(noisy).answer.result)
        assertEquals(NetResult.LISTED, r.admin(noisy).list().result)
        assertIs<PairEnd.Paired>(r.Phone("N", net = noisy).pair())
    }

    @Test
    fun namesAndTheFullList() = NetAdminRig.case { r ->
        r.on()
        val names = listOf("ž".repeat(64), "replace " + "a".repeat(64), "end", "CRD_END", "CRD_NET off", "Můj telefon 📱", "a  b", "\"x\"; `id` 'q'")
        val want = (1..32).map { "%064x".format(it) to names[it % names.size] }
        for ((i, w) in want.withIndex()) assertEquals(NetResult.PAIRED, r.admin().pair(w.first, "d$i", w.second).answer.result, w.second)
        assertEquals(want, r.list().devices.map { it.pin to it.name })
        assertEquals(NetReason.FULL, assertIs<PairEnd.Stopped>(r.Phone("A").pair()).answer.reason)
        for (raw in listOf("\u202Eevil", " \u00A0Pixel\t9 ", "👨‍👩‍👧 rodina", "\u3164", "x".repeat(300), "é".repeat(100), "\u0301", "a\u0085")) {
            val name = NetInput.cleanName(raw)
            assertEquals(NetResult.PAIRED, r.admin().pair(want[0].first, "d0", name).answer.result, name)
        }
    }

    @Test
    fun twoPairingsAtOnce() = NetAdminRig.case { r ->
        r.on()
        repeat(8) { i ->
            val phones = listOf("A", "B").map { r.Phone("$it$i", "inst-$i", r.Net(), "s-$it") }.onEach { it.replaces = false; it.keys.create() }
            val ends = phones.map { p -> async(Dispatchers.IO) { p.pair() } }.awaitAll()
            assertTrue(ends.all { it is PairEnd.Paired }, ends.toString())
            val listed = r.list().devices
            for (p in phones) assertEquals(p.name, listed.single { it.dev == p.records.dev("s-" + p.name.take(1)) && it.pin == p.key().pin }.name)
            for (p in phones) r.admin().revoke(p.records.dev("s-" + p.name.take(1)), p.key().pin)
        }
    }
}
