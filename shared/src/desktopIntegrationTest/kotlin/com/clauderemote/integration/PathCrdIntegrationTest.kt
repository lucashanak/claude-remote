package com.clauderemote.integration

import com.clauderemote.connection.HostKeyLinks
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.crp.carrier.TcpDial
import com.clauderemote.session.service.crp.carrier.TlsCrpTransport
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.pair.ComparedSsh
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.FileDeviceKeys
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.NetAdmin
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.PairEnd
import com.clauderemote.session.service.crp.pair.PairQuestions
import com.clauderemote.session.service.crp.pair.Pairing
import com.clauderemote.session.service.crp.pair.PairingStore
import com.clauderemote.session.service.crp.pair.SshNetExec
import com.clauderemote.session.service.crp.path.CrpPath
import com.clauderemote.session.service.crp.path.PathActivity
import com.clauderemote.session.service.crp.path.PathCrpTransport
import com.clauderemote.session.service.crp.path.PathPolicy
import com.clauderemote.session.service.crp.path.RefusedPairings
import com.clauderemote.session.service.crp.path.pairing
import com.clauderemote.session.service.crp.rpc.CrpRemoteExec
import com.clauderemote.session.service.crp.transport.JschCrpTransport
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The choice of the path against the real crd (`CRD_BIN`) behind a real sshd: this device pairs with it by the app's own code,
 * crd opens its network entry on 127.0.0.1, and the CRP connection of today runs over [PathCrpTransport] unchanged.
 */
class PathCrdIntegrationTest {
    private val server = "s"
    private lateinit var crd: CrdFixture
    private lateinit var ssh: Session
    private lateinit var registry: ConnectionRegistry
    private lateinit var records: PairingStore
    private lateinit var key: DeviceKeyState.Ready
    private lateinit var admin: NetAdmin
    private lateinit var proxy: Cuttable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = InMemoryKeyValueStore()
    private val policy = PathPolicy()
    private val conns = CopyOnWriteArrayList<CrpConnection>()

    /** The way between the app and crd's entry, which can fall at any moment: both sides get a reset. [stuck]: it takes everything and brings nothing on. */
    internal class Cuttable(private val to: Int, at: Int = 0) {
        private val listener = ServerSocket(at, 50, InetAddress.getByName("127.0.0.1"))
        val port = listener.localPort
        val live = CopyOnWriteArrayList<Socket>()
        @Volatile var refuses = false
        @Volatile var stuck = false

        init {
            thread(isDaemon = true) {
                while (true) {
                    val a = try { listener.accept() } catch (_: Exception) { return@thread }
                    if (refuses) { a.setSoLinger(true, 0); a.close(); continue }
                    val b = try { Socket("127.0.0.1", to) } catch (_: Exception) { a.close(); continue }
                    live += a; live += b
                    for ((from, into) in listOf(a to b, b to a)) thread(isDaemon = true) {
                        try {
                            val buf = ByteArray(16 * 1024)
                            while (true) { val n = from.inputStream.read(buf); if (n < 0) break; while (stuck && !into.isClosed) Thread.sleep(5); into.outputStream.write(buf, 0, n) }
                        } catch (_: Exception) {
                        } finally {
                            a.close(); b.close(); live -= a; live -= b
                        }
                    }
                }
            }
        }

        fun cut() = live.forEach { runCatching { it.setSoLinger(true, 0); it.close() } }
        fun close() { listener.close(); cut() }
    }

    private inner class Manager : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = ssh.takeIf { it.isConnected }
        override suspend fun await(serverId: String, ms: Long): Session? = session(serverId)
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = false
    }

    private lateinit var channels: GatedExecChannels
    private val fingerprint get() = HostKeyLinks.fingerprintOf(ssh)!!

    @Before fun setUp() {
        CommFlags.resetForTest()
        crd = CrdFixture.start()
        ssh = crd.f.openRawSession()
        channels = GatedExecChannels(Manager(), crdOn = { true })
        registry = ConnectionRegistry(ServerStorage(InMemoryKeyValueStore()), TabManager())
        registry.execSessions = Manager()
        registry.execChannels = channels
        registry.remoteExec = PooledRemoteExec(channels)
        runBlocking { pair() }
    }

    @After fun tearDown() {
        conns.forEach { it.stop("test") }
        scope.cancel()
        if (::proxy.isInitialized) proxy.close()
        if (::ssh.isInitialized) runCatching { ssh.disconnect() }
        if (::crd.isInitialized) crd.close()
        CommFlags.resetForTest()
    }

    private suspend fun pair() {
        val exec = SshNetExec(registry)
        val sshNow = { _: String -> fingerprint }
        val at = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        admin = NetAdmin(ComparedSsh(server, fingerprint, ComparedWith.CONSOLE, 1), sshNow, exec)
        assertEquals(NetResult.ON, admin.on("127.0.0.1:$at", admin.list()).answer.result)
        val keys = FileDeviceKeys(File(crd.f.root, "phone/net-device.key").toPath())
        records = PairingStore(prefs, "install-1", sshNow)
        val ask = object : PairQuestions {
            override suspend fun compared(fingerprint: String) = ComparedWith.CONSOLE
            override suspend fun newKey(why: KeyFail) = true
            override suspend fun name(name: String): String? = null
            override suspend fun replacesOld(old: NetDevice): Boolean? = null
            override suspend fun pairAnyway(now: NetAnswer) = false
        }
        val end = Pairing(keys, records, sshNow, exec, ask, { _, _, _ -> null }).run(server, "Phone")
        assertEquals("127.0.0.1:$at", assertIs<PairEnd.Paired>(end).record.addr)
        key = keys.read() as DeviceKeyState.Ready
        proxy = Cuttable(at)
        waitUntil(15_000, "crd's entry open") { runCatching { Socket("127.0.0.1", at).close() }.isSuccess }
    }

    private fun path(policy: PathPolicy = this.policy) = PathCrpTransport(
        server, records, { key }, JschCrpTransport(lease = { channels.leaseCrp(server) }), policy, RefusedPairings(prefs), log = {},
        carrier = { r, id -> TlsCrpTransport(TcpDial("127.0.0.1", proxy.port), setOf(r.pin), id) },
    )

    private fun connection(path: PathCrpTransport, ended: (com.clauderemote.session.service.crp.conn.CrpCause) -> Unit = {}) = CrpConnection(
        server,
        object : com.clauderemote.session.service.crp.conn.CrpTransport by path {
            override fun ended(cause: com.clauderemote.session.service.crp.conn.CrpCause) { ended(cause); path.ended(cause) }
        },
        CrpKeyValueStore(read = { prefs.getString(it, "").ifEmpty { null } }, writeSync = prefs::putStringSync),
        dev = records.dev(server), app = "1.0.600", scope = scope, log = {},
    ).also { conns += it; it.start() }

    private suspend fun CrpConnection.up(ms: Long = 15_000) =
        withTimeoutOrNull(ms) { state.first { it is CrpState.Up } } ?: error("not up within $ms ms: ${state.value}")

    @Test(timeout = 120_000)
    fun aPairedDeviceTalksToCrdDirectlyAndOverSshOnceTheEntryIsClosed() = runBlocking {
        val path = path()
        val conn = connection(path)
        conn.up()
        assertEquals(CrpPath.DIRECT, path.path)
        val exec = CrpRemoteExec(conn, log = {})
        assertEquals("pong", exec.rpc("health", "echo pong").stdout.trim())
        assertEquals(0, crd.sshdOpenSessions(), "no channel of SSH is used for it")
        conn.stop("test")

        assertEquals(NetResult.OFF, admin.off().answer.result)
        delay(1_500)
        policy.networkChanged()
        val second = path()
        val conn2 = connection(second)
        conn2.up()
        assertEquals(CrpPath.SSH, second.path)
        assertEquals("pong", CrpRemoteExec(conn2, log = {}).rpc("health", "echo pong").stdout.trim())
    }

    @Test(timeout = 120_000)
    fun aRevokedDeviceComesInOverSshInTheSameOpen() = runBlocking {
        val own = admin.list().devices.single()
        assertEquals(NetResult.REVOKED, admin.revoke(own.dev, own.pin).answer.result)
        delay(1_500)
        val path = path()
        val pairing = records.paired(server, key)!!.pairing()
        val pipe = path.open()
        assertEquals(CrpPath.SSH, path.path)
        assertTrue(!policy.mayOpen(pairing, System.nanoTime() / 1_000_000), "and the direct path rests")
        pipe.close()
    }

    @Test(timeout = 120_000)
    fun aProbedConnectionTakesOverFromSsh() = runBlocking {
        policy.foreground(false)
        val path = path()
        val conn = connection(path)
        conn.up()
        assertEquals(CrpPath.SSH, path.path)
        policy.foreground(true)
        assertTrue(path.probe { PathActivity(0, 0, terminalUnacked = false, terminalWaiting = false, dialogOpen = false, lastKeyAt = null) })
        conn.stop("test")
        val next = connection(path)
        next.up(4_000) // the proved connection still waits: crd has not given up on it
        assertEquals(CrpPath.DIRECT, path.path)
        assertEquals("pong", CrpRemoteExec(next, log = {}).rpc("health", "echo pong").stdout.trim())
    }

    /**
     * The quiet moment comes late and the connection asks for the pipe later still. crd hangs up 10 s after its magic, so the
     * pipe is either taken while crd waits or not at all: the HELLO goes through, on whichever path.
     */
    @Test(timeout = 180_000)
    fun aLateMoveNeverGetsAPipeCrdHasGivenUp() = runBlocking {
        for ((quietAfter, openAfter) in listOf(4_500L to 3_000L, 4_500L to 7_000L, 0L to 9_900L, 7_000L to 4_000L)) {
            val policy = PathPolicy(foreground = false)
            val path = path(policy)
            path.open().close()
            policy.foreground(true)
            val t0 = System.nanoTime()
            val handed = path.probe {
                PathActivity(if ((System.nanoTime() - t0) / 1_000_000 < quietAfter) 1 else 0, 0, false, false, false, null)
            }
            assertEquals(quietAfter < 5_000, handed, "quiet after $quietAfter ms")
            delay(openAfter)
            val ends = CopyOnWriteArrayList<com.clauderemote.session.service.crp.conn.CrpCause>()
            val conn = connection(path) { ends += it }
            conn.up(8_000)
            assertEquals(emptyList(), ends.toList(), "$quietAfter/$openAfter: the first attempt came up, over ${path.path}")
            conn.stop("test")
            delay(1_500)
        }
    }

    /** One command under [n]; it writes down that it ran, then takes a while. Production's rule: only "nothing was sent" goes to SSH. */
    private suspend fun once(exec: CrpRemoteExec, n: Int): String {
        val cmd = "sh \"\$HOME/once.sh\" $n"
        return try {
            exec.rpc("health", cmd, totalMs = 10_000)
            "done"
        } catch (e: ExecUnavailable) {
            if (e.reason != ExecUnavailableReason.NOT_UP) return e.reason.name
            registry.execRun(server, cmd)!!
            "over-ssh"
        }
    }

    private fun counts(): Map<Int, Int> = File(crd.f.home, "ran").readTextOrEmpty().lines().filter { it.isNotEmpty() }.groupingBy { it.toInt() }.eachCount()

    private fun script() = File(crd.f.home, "once.sh").writeText("echo \"\$1\" >> \"\$HOME/ran\"\nsleep 0.01\necho ok\n")

    /** The way falls at a random moment around the sending. Executions are counted on the server. */
    @Test(timeout = 500_000)
    fun aCommandNeverRunsTwiceWhenTheDirectWayFalls() = runBlocking {
        script()
        val random = java.util.Random(11)
        val outcomes = java.util.TreeMap<String, Int>()
        val ended = arrayOfNulls<String>(ATTEMPTS)
        var direct = 0
        for (n in 0 until ATTEMPTS) {
            val t0 = System.nanoTime()
            val path = path(PathPolicy()) // the falls of the attempts before would soon keep it on SSH
            val conn = connection(path)
            conn.up()
            if (path.path == CrpPath.DIRECT) direct++
            val exec = CrpRemoteExec(conn, log = {})
            // every fourth time the way falls first and the command comes up to 5 ms later, whether or not the loss is known by then
            val before = n % 4 == 0
            if (before) proxy.cut()
            if (before) java.util.concurrent.locks.LockSupport.parkNanos(random.nextInt(5_000) * 1_000L)
            val call = async(Dispatchers.IO) { once(exec, n) }
            // up to 30 ms: the frame on its way, the command running, the answer coming back, all done
            if (!before) java.util.concurrent.locks.LockSupport.parkNanos(random.nextInt(30_000) * 1_000L)
            if (!before) proxy.cut()
            val how = withTimeout(20_000) { call.await() }
            ended[n] = how
            outcomes.merge(how, 1, Int::plus)
            conn.stop("test")
            // crd lets whoever comes from loopback in ten times a second
            delay((PACE_MS - (System.nanoTime() - t0) / 1_000_000).coerceAtLeast(0))
        }
        delay(1_000)
        val ran = counts()
        println("falls of the direct way: $ATTEMPTS attempts, $direct direct, $outcomes, ran ${ran.size}, load ${File("/proc/loadavg").readText().trim()}")
        assertEquals(emptyMap(), ran.filterValues { it != 1 }, "commands that ran more than once")
        for (n in 0 until ATTEMPTS) if (ended[n] in setOf("done", "over-ssh")) assertEquals(1, ran[n], "$n ended ${ended[n]}")
        assertTrue(direct > ATTEMPTS * 95 / 100, "the direct way was hardly used: $direct")
        assertTrue((outcomes["IO"] ?: 0) > ATTEMPTS / 20, "hardly any fell after the sending: $outcomes")
        assertTrue((outcomes["over-ssh"] ?: 0) > 0, "none fell before the sending: $outcomes")
    }

    /** The same connection comes back over SSH by itself; the command it lost does not come back with it. */
    @Test(timeout = 120_000)
    fun theConnectionThatComesBackOverSshBringsNoLostCommand() = runBlocking {
        script()
        File(crd.f.home, "once.sh").appendText("sleep 1\n")
        val path = path()
        val conn = connection(path)
        conn.up()
        val exec = CrpRemoteExec(conn, log = {})
        val call = async(Dispatchers.IO) { once(exec, 1) }
        waitUntil(5_000, "the command runs") { counts()[1] == 1 }
        proxy.refuses = true
        proxy.cut()
        assertEquals("IO", call.await())
        withTimeout(30_000) { conn.state.first { it !is CrpState.Up } }
        conn.up(30_000)
        assertEquals(CrpPath.SSH, path.path)
        assertEquals("done", once(exec, 2))
        delay(1_500)
        assertEquals(mapOf(1 to 1, 2 to 1), counts())
    }

    private companion object {
        const val ATTEMPTS = 1_000
        const val PACE_MS = 115L
    }
}
