package com.clauderemote.session.service.crp.transport

import com.clauderemote.session.service.ExecLease
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The command of the CRP channel (B2a, KC-11): the shim of the installed daemon (`docs/crd.md` "Modes": `crd --stdio`,
 * creates no files). `exec` so no shell sits between the channel and the shim; `$HOME/.claude-remote/crd/bin/crd` is the
 * link the installer keeps on the current version. A missing binary is exit 127 before any byte ⇒ `absent`; one that is
 * not executable is 126 ⇒ `eof` and the backoff (an accepted limit: the next bootstrap or install fixes it).
 */
internal object CrdCommand {
    const val STDIO = "exec \"\$HOME/.claude-remote/crd/bin/crd\" --stdio"
}

/**
 * JSch's remote window of a channel (B2a E1a): `Channel.rwsize`, a package-private `volatile long` of JSch 0.2.21, read by
 * reflection — an explicit decision of the lead (dodatek B2a-1 E1a) with a gate:
 * `JschCrpPipeTest.jschIsTheVersionWhoseFieldsTheCodeReads` checks the JSch version on the classpath and the field's
 * existence and type, `CrdIntegrationTest.ourOwnDataInFlightStaysAtTheWindowLimitAgainstARealSshd` the behaviour against a
 * real sshd. When the field cannot be read — found missing at start, or a read failing at run time (dodatek B2a-2 P4) — CRP
 * is Off for the server with one log line (`CrpLayer`, cause `jsch-window`), never a write without the limit.
 */
internal object JschWindow {
    private val rwsize: java.lang.reflect.Field? = try {
        com.jcraft.jsch.Channel::class.java.getDeclaredField("rwsize")
            .takeIf { it.type == java.lang.Long.TYPE }
            ?.apply { isAccessible = true }
    } catch (_: Throwable) {
        null
    }

    /** Whether the remote window can be read (the gate of E1a). */
    val readable: Boolean get() = rwsize != null

    /** Bytes the peer still accepts on [ch]; null = unreadable. */
    fun remoteWindow(ch: com.jcraft.jsch.Channel): Long? = try { rwsize?.getLong(ch) } catch (_: Throwable) { null }
}

/** What [JschCrpPipe] needs of an exec channel; production = [JschExecChannel], tests a fake with a window of its own. */
internal interface CrpExecChannel {
    val input: InputStream
    val output: OutputStream

    /** The remote exit status, -1 while unknown. */
    fun exitStatus(): Int

    /** JSch's close flag: sshd closed the channel, or we did. */
    fun isClosed(): Boolean

    /** Bytes the peer still accepts (its window); null = unreadable. */
    fun remoteWindow(): Long?

    /** The command's output ended (sshd sent EOF): sshd closes the channel itself once it reaped the command. */
    fun outputEnded(): Boolean

    /** Disconnect the channel (`ChannelOpen.disconnect`); may block on the transport's lock (always called detached). */
    fun disconnect()
}

internal class JschExecChannel(val ch: com.jcraft.jsch.ChannelExec, override val input: InputStream, override val output: OutputStream) : CrpExecChannel {
    override fun exitStatus(): Int = ch.exitStatus
    override fun isClosed(): Boolean = ch.isClosed
    override fun remoteWindow(): Long? = JschWindow.remoteWindow(ch)
    override fun outputEnded(): Boolean = try { ch.isEOF } catch (_: Exception) { false }
    override fun disconnect() = com.clauderemote.connection.ChannelOpen.disconnect(ch)
}

/**
 * [CrpPipe] over one exec channel running [CrdCommand.STDIO] (B2a C2, E1a, VK-03, P2):
 *  - [read]: bytes of the channel's stdout; at its end it waits (at most [exitWaitMs]) for the exit status or the channel's
 *    close before it returns null — OpenSSH sends EOF and `exit-status` in no fixed order, and 127 before the magic is
 *    what tells `absent` from `eof` (VK-03);
 *  - [write] hands the bytes to JSch, then waits ([awaitRoom]) until the data of this channel that sshd has not yet
 *    acknowledged (`peak window − JSch's rwsize`) is at most [limit] (128 KiB, E1a). sshd acknowledges only after more
 *    than 3 × 32 KiB consumed (WINDOW_ADJUST, measured on 9.2p1), so a limit below ~112 KiB would wait forever; 128 KiB at
 *    7 KB/s is 18.7 s, below the 35 s dead limit. The window is end to end, so the limit holds through Cloudflare too;
 *  - [awaitRoom] is the same wait, called by the writer BEFORE a frame's first byte (KHC-06): a PING then "goes out"
 *    only once at most [limit] of our own data lies in front of it. A window that cannot be read (P4) ends the pipe with
 *    an [IOException] and tells [onWindowUnreadable] — never a write without the limit;
 *  - [stuckInTransportMs] says how long the write in progress has sat inside JSch's write to the transport while the
 *    channel's window was NOT exhausted (dodatek B2a-3 Q2): our own wait for the window ([awaitRoom]) and JSch's own wait
 *    for it inside `Session.write` (`rwsize` below the piece — a small window such as dropbear's 24 KiB — while the writing
 *    thread waits; dodatek B2a-5 S2) are the channel's matter (`window-stall`), only the rest — the thread in the socket
 *    write or on the session's lock, also after a partial packet set `rwsize` to 0 — is the transport's (`write-stall`,
 *    E3 `closeStuck`);
 *  - [close] ends every wait at once; detached it sends EOF and waits at most [closeWaitMs] for the end of the shim (its
 *    output ended, its exit status came, or sshd closed the channel). Then it disconnects through `ChannelOpen` — which
 *    leaves such a channel to sshd's CLOSE — and gives the lease back ([onClosed]), whose permit returns once the channel
 *    settled (P5). A shim that does not end within [closeWaitMs] (a daemon that stopped reading: the shim hangs in its write
 *    to the socket, sshd keeps its session — dodatek B2a-3 Q1) is sshd's session all the same: [onShimStuck] says so once
 *    (shim-held) and the lease is held until the shim ended after all or the transport is gone ([transportGone]) — never
 *    given back while sshd may still count the session. The transport is NOT closed for it (dodatek B2a-4 R1: a stuck shim
 *    is the daemon's fault; only a write stalled in the transport closes it, E3). When the transport went while the shim
 *    still ran, the lease goes back at once and the disconnect runs on its own (dodatek B2a-5 S3: it may wait for JSch's
 *    lock behind a write stuck in the dead socket); idempotent.
 */
internal class JschCrpPipe(
    private val chan: CrpExecChannel,
    private val limit: Long = IN_FLIGHT_MAX,
    private val pollMs: Long = 20,
    private val exitWaitMs: Long = 5_000,
    private val onClosed: () -> Unit = {},
    private val closeWaitMs: Long = com.clauderemote.connection.ChannelOpen.tuning.closeWaitMs,
    private val onWindowUnreadable: () -> Unit = {},
    /** Q1/R1: the shim did not end within [closeWaitMs] after our EOF: its lease stays held (shim-held), once per pipe. */
    private val onShimStuck: () -> Unit = {},
    /** Q1: the transport of this channel is gone (replaced, a new generation): a lease held for a stuck shim may go. */
    private val transportGone: () -> Boolean = { false },
) : CrpPipe {
    companion object {
        /** E1a: our own unacknowledged bytes on the channel at most (2 MiB window − rwsize). */
        const val IN_FLIGHT_MAX = 128L * 1024

        /** Q1: how often a lease held for a stuck shim looks whether the shim ended or the transport is gone. */
        const val STUCK_POLL_MS = 250L

        /** Where pipes close (a socket write, a bounded wait): never the caller's thread. */
        private val CLOSER = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @Volatile private var closed = false
    private val buf = ByteArray(32 * 1024)
    @Volatile private var peak = 0L

    /** Q2: when the write in progress entered JSch (nanoTime), 0 = no write inside JSch now. */
    @Volatile private var inTransportSince = 0L

    /** Q2: the last moment a write in progress was seen waiting for the window inside JSch (nanoTime), 0 = never. */
    @Volatile private var windowShortAt = 0L

    /** Q2: the size of the piece in JSch now, and whether the window was below it when the piece went in. */
    @Volatile private var pieceLen = 0
    @Volatile private var startedShort = false

    /** S2 (dodatek B2a-5): the thread inside JSch's write now, null = none — whose state tells a window wait from the transport. */
    @Volatile private var writer: Thread? = null

    // the window before our first byte (the pipe is made right after the open's confirmation): else the first piece
    // would count as acknowledged and the limit would be one piece too generous
    init { inFlight() }

    /** Our bytes sshd has not acknowledged yet; null = the window cannot be read. */
    fun inFlight(): Long? {
        val w = chan.remoteWindow() ?: return null
        if (w > peak) peak = w
        return peak - w
    }

    // KBK-18: the read blocks for the life of the connection — on LongReads, never on Dispatchers.IO (incident v1.0.569)
    override suspend fun read(): ByteArray? = withContext(com.clauderemote.connection.LongReads) {
        val n = try {
            chan.input.read(buf)
        } catch (e: IOException) {
            if (closed) -1 else throw e
        }
        if (n >= 0) return@withContext buf.copyOf(n)
        // VK-03: EOF first — wait for the exit status (127 = absent) or the close, bounded
        var waited = 0L
        while (chan.exitStatus() < 0 && !chan.isClosed() && !closed && waited < exitWaitMs) {
            delay(10); waited += 10
        }
        null
    }

    override suspend fun write(bytes: ByteArray) {
        if (closed) throw IOException("crp pipe closed")
        // Q2: JSch waits for the window inside its write only while `rwsize` is below what it still has to send; with the
        // whole piece covered when it goes in, JSch takes it at once and any time spent in the write is the transport's
        pieceLen = bytes.size
        startedShort = chan.remoteWindow()?.let { it < bytes.size } ?: false
        windowShortAt = 0L
        inTransportSince = System.nanoTime()
        try {
            coroutineScope {
                val sampler = if (startedShort) launch { while (true) { sampleWindow(); delay(pollMs) } } else null
                try {
                    withContext(Dispatchers.IO) {
                        writer = Thread.currentThread()
                        try {
                            chan.output.write(bytes)
                            chan.output.flush()
                        } finally {
                            writer = null
                        }
                    }
                } finally {
                    sampler?.cancel()
                }
            }
        } finally {
            inTransportSince = 0L
        }
        awaitRoom()
    }

    /**
     * Q2 + S2: the piece in JSch waits for the window now — it went in short, the window is still below it, AND the writing
     * thread waits (JSch 0.2.21 `Session.write` waits for the window in `Object.wait(100)`, TIMED_WAITING; rekey's
     * `Thread.sleep(10)` alike). A thread that writes to the socket (RUNNABLE) or waits for the session's lock behind another
     * write (BLOCKED) is in the transport even with the window at 0: JSch sends a partial packet when `0 < rwsize < length`
     * and sets `rwsize` to 0 BEFORE that `_write` — on a small window (dropbear's 24 KiB) a socket stuck in it would
     * otherwise read as a window wait forever. Over Cloudflare `_write` only queues (`WebSocket.send` never blocks), so
     * the proxy makes no write-stall of its queue; that is the busy seam's (E1d).
     */
    private fun sampleWindow(now: Long = System.nanoTime()) {
        if (!startedShort) return
        val w = chan.remoteWindow() ?: return
        if (w < pieceLen && waitsInJsch()) windowShortAt = now
    }

    private fun waitsInJsch(): Boolean = when (writer?.state) {
        Thread.State.TIMED_WAITING, Thread.State.WAITING -> true
        else -> false
    }

    override suspend fun awaitRoom() {
        while (true) {
            if (closed) throw IOException("crp pipe closed")
            val f = inFlight()
            if (f == null) {
                // P4 (E1a): the window cannot be read now — no write without the limit, CRP goes Off for the server
                onWindowUnreadable()
                throw IOException("crp pipe: jsch window unreadable")
            }
            if (f <= limit) return
            delay(pollMs)
        }
    }

    /**
     * Q2: how long the write in progress has been inside JSch's write since the window last held it (0 = no write in
     * JSch now, or it waits for the window this moment). Our own wait for the window ([awaitRoom]) is never in it.
     */
    override fun stuckInTransportMs(): Long {
        val t = inTransportSince
        if (t == 0L) return 0L
        val now = System.nanoTime()
        sampleWindow(now)
        val since = maxOf(t, windowShortAt)
        return ((now - since) / 1_000_000).coerceAtLeast(0)
    }

    override fun exitStatus(): Int? = chan.exitStatus().takeIf { it >= 0 }

    override fun close() {
        if (closed) return
        closed = true
        CLOSER.launch(NonCancellable) {
            // the EOF on its own: a write stuck in the transport holds JSch's lock, and the wait below must run all the same
            CLOSER.launch { try { chan.output.close() } catch (_: Exception) {} }
            // P5: the shim ends on EOF; once its output ended ChannelOpen leaves the channel to sshd's own CLOSE
            var waited = 0L
            while (!shimEnded() && waited < closeWaitMs) { delay(10); waited += 10 }
            if (!shimEnded() && !gone()) {
                // Q1: sshd still runs the shim (it hangs in its write to a daemon that does not read): its session counts
                // against MaxSessions whatever we send. R1: no closeStuck for it — the lease stays held (shim-held) until
                // the shim ended after all or the transport is gone (a gone transport ends every session of it in sshd)
                runCatching { onShimStuck() }
                while (!shimEnded() && !gone()) delay(STUCK_POLL_MS)
            }
            if (!shimEnded() && gone()) {
                // S3 (dodatek B2a-5): the transport went with the shim still running — sshd's session belongs to the dead
                // connection and the gate ignores the old generation's return: the lease goes back NOW, and the disconnect
                // (which may wait for JSch's lock behind a write stuck in the old socket) runs on its own
                CLOSER.launch { try { chan.disconnect() } catch (_: Exception) {} }
                onClosed()
                return@launch
            }
            try { chan.disconnect() } catch (_: Exception) {}
            onClosed()
        }
    }

    /** The shim ended: its output ended, its exit status came, or the channel is closed (sshd's CLOSE, the transport's end). */
    private fun shimEnded(): Boolean = chan.outputEnded() || chan.exitStatus() >= 0 || chan.isClosed()

    private fun gone(): Boolean = runCatching { transportGone() }.getOrDefault(false)

}

/**
 * The [CrpTransport] of one server: per attempt a CRP lease ([lease], `GatedExecChannels.leaseCrp`: exec transport only),
 * one exec channel with [CrdCommand.STDIO] opened through `ChannelOpen` (floor, detached open, a late confirmation
 * closed), and the pipe over it; the lease goes back when the pipe closes or the open fails. [onOpen] learns the lease of
 * the attempt (the layer's busy check and `closeStuck` use its transport and generation). A shim that outlives its pipe
 * (Q1) keeps the lease until it ended or [transportGone]; [onShimStuck]/[onShimReleased] mark that stretch, and
 * [awaitReleased] keeps the next attempt from opening until the lease went back (dodatek B2a-4 R1: no closeStuck for it).
 */
/**
 * Dodatek B2a-4 R1: the CRP leases of ONE server whose channel has not given them back yet ([out]: opened and not closed
 * to its end) and, of those, the channels whose shim did not end `closeWaitMs` after our EOF ([stuck], shim-held).
 */
internal class CrpLeaseHold {
    val out = MutableStateFlow(0)
    val stuck = MutableStateFlow(0)

    /** Wait until no lease is out; [onHeld] once if a stuck shim holds one meanwhile (or already does). */
    suspend fun awaitReleased(onHeld: () -> Unit) {
        if (out.value <= 0) return
        coroutineScope {
            val watch = launch { stuck.first { it > 0 }; onHeld() }
            out.first { it <= 0 }
            watch.cancel()
        }
    }
}

internal class JschCrpTransport(
    private val lease: suspend () -> ExecLease,
    private val onOpen: (ExecLease, JschCrpPipe) -> Unit = { _, _ -> },
    private val connectMs: Long = 5_000,
    /** P4: the window of an open channel could not be read (the layer switches CRP Off for the server). */
    private val onWindowUnreadable: () -> Unit = {},
    /** R1: the shim of [ExecLease]'s channel did not end after our EOF: its lease is held (shim-held). Never a closeStuck. */
    private val onShimStuck: (ExecLease) -> Unit = {},
    /** R1: the lease held for a stuck shim went back (the shim ended, or its transport is gone). */
    private val onShimReleased: (ExecLease) -> Unit = {},
    /** Q1: the transport of [ExecLease] is gone (disconnected, or a newer generation runs). */
    private val transportGone: (ExecLease) -> Boolean = { !it.session.isConnected },
    /** R1: the server's leases not given back yet; the layer keeps one per server, so a new connection object sees them. */
    private val hold: CrpLeaseHold = CrpLeaseHold(),
) : CrpTransport {
    override suspend fun awaitReleased(onHeld: () -> Unit) = hold.awaitReleased(onHeld)

    /** What the last open got; it stays through an open that got none. */
    @Volatile private var last: ExecLease? = null

    override suspend fun awaitReplaced(awaitUp: suspend () -> Unit) {
        while (true) {
            // "up" may still be said of the transport that has just died, so what runs is looked at after it
            awaitUp()
            if (last?.replaced?.invoke() == true) return
            delay(REPLACED_POLL_MS)
        }
    }

    /**
     * P3 (RK-3, RA-2): the open runs to its end even when the caller is cancelled meanwhile (CRP switched off, the layer
     * released): a confirmed channel the cancellation dropped would stay open on sshd, outside every count. A cancelled
     * caller's channel is closed right away — the lease comes back once it settled (P5) — and the cancellation goes on.
     */
    override suspend fun open(): CrpPipe {
        val l = lease()
        last = l
        // the pipe never travels as withContext's RESULT: a caller cancelled meanwhile gets a CancellationException in its
        // place (prompt cancellation, also with NonCancellable) and the confirmed channel would be lost
        var made: JschCrpPipe? = null
        try {
            withContext(Dispatchers.IO + NonCancellable) {
                val ch = l.session.openChannel("exec") as com.jcraft.jsch.ChannelExec
                ch.setCommand(CrdCommand.STDIO)
                val out = ch.outputStream
                ch.inputStream = null
                val input = ch.inputStream
                try {
                    com.clauderemote.connection.ChannelOpen.connect(ch, connectMs, com.clauderemote.connection.ChannelUse("crp"))
                } catch (e: Throwable) {
                    com.clauderemote.connection.ChannelOpen.disconnect(ch)
                    throw e
                }
                val stuck = java.util.concurrent.atomic.AtomicBoolean(false)
                hold.out.update { it + 1 }
                made = JschCrpPipe(
                    JschExecChannel(ch, input, out),
                    onClosed = {
                        // R1: the lease first (its permit comes back once the channel settled), then the next attempt may open
                        l.close()
                        if (stuck.compareAndSet(true, false)) { hold.stuck.update { it - 1 }; onShimReleased(l) }
                        hold.out.update { it - 1 }
                    },
                    onWindowUnreadable = onWindowUnreadable,
                    onShimStuck = { if (stuck.compareAndSet(false, true)) { hold.stuck.update { it + 1 }; onShimStuck(l) } },
                    transportGone = { transportGone(l) },
                )
            }
            currentCoroutineContext().ensureActive()
        } catch (e: Throwable) {
            // opened, but the caller is gone: close the channel; its pipe gives the lease back once the channel settled
            made?.close() ?: l.close()
            throw e
        }
        val pipe = made!!
        onOpen(l, pipe)
        return pipe
    }

    private companion object {
        /** Local looks only (the transport's generation, a permit): nothing goes over the network. */
        const val REPLACED_POLL_MS = 250L
    }
}
