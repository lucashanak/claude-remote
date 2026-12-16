package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import com.clauderemote.session.service.crp.ev.EvRig.Companion.evFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.snapFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.streamInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The fuzz of the round-3 verification (RA3EV-3, dodatek B2bc-6 §3) as a test: the real [CrpEvSourceImpl] against a model of
 * crd's `seqStream` (ring, subscription, window of 8, ACK guard; crd drops a SUB it already has without an answer). 60 random
 * steps (open, close, Up, Down, appended lines, frames, a restarted daemon) with link faults before or after the frame went
 * out, then a calm: one more open() and everything flows. The consumer of the calm must reach `Live` at the daemon's end and
 * have every line from its first on exactly once; the daemon never sees an ACK above what it sent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpEvSourceFuzzTest {
    private class Daemon(val window: Int) {
        var ep = "ep1"
        var last = 0L
        var sent = 0L
        var sub = false
        var proto = false
        var resume: CrpEvPos? = null
        val wire = ArrayDeque<CrpFrame>()
        private val items = ArrayList<Long>()
        private val unacked = ArrayDeque<Long>()
        private var paused = false
        private var ceiling = 0L

        fun reset() { sub = false; unacked.clear(); paused = false; wire.clear(); resume = null }

        fun restart() {
            reset()
            ep = "ep" + (ep.drop(2).toInt() + 1)
            val keep = items.takeLast(25).size
            items.clear(); last = 0
            repeat(keep) { items += ++last }
        }

        private fun snap(reason: String) {
            val back = items.takeLast(25)
            wire += snapFrame(last, back.firstOrNull() ?: (last + 1), reason, ep)
            for (q in back) { wire += evFrame(q, "$ep/$q", ep); unacked += q }
            sent = last; ceiling = maxOf(ceiling, last); paused = false
        }

        /** WELCOME.resumed for a HELLO.resume; "" = no answer (the subscription is already there) or a fresh one. */
        fun subscribe(p: CrpEvPos?): String {
            if (sub) return ""
            sub = true; unacked.clear(); paused = false
            ceiling = if (p?.ep == ep) p.seq else 0
            if (p != null && p.ep == ep && p.seq <= last && p.seq + 1 >= (items.firstOrNull() ?: 1)) {
                sent = p.seq; paused = true; drain()
                return "replay"
            }
            snap(if (p == null) "new" else if (p.ep != ep) "epoch" else "ahead")
            return if (p == null) "" else "snapshot"
        }

        private fun send(q: Long) { wire += evFrame(q, "$ep/$q", ep); unacked += q; sent = q; ceiling = maxOf(ceiling, q) }

        private fun drain() {
            while (paused && unacked.size < window) if (sent >= last) paused = false else send(sent + 1)
        }

        fun append() {
            items += ++last
            if (!sub) return
            if (paused || unacked.size >= window) paused = true else send(last)
        }

        fun ack(p: CrpEvPos) {
            if (!sub || p.ep != ep) return
            if (p.seq > ceiling) { proto = true; return }
            while (unacked.isNotEmpty() && unacked.first() <= p.seq) unacked.removeFirst()
            drain()
        }
    }

    /** A link whose calls fault by [faults], the frame then out or not at random. */
    private class FaultyLink(override val attempt: Long, val d: Daemon, val rnd: Random, val faults: () -> Boolean) : CrpStreamLink {
        override val feats = listOf("ev")
        override val maxFrame = 1 shl 20
        var failed: CrpCause? = null
        var ended = false

        private fun fault(): Throwable = if (rnd.nextBoolean()) IllegalStateException("f") else CancellationException("c")

        override suspend fun sub(st: String, hdr: JsonObject): Boolean {
            if (ended) return false
            val f = faults()
            if (!f || rnd.nextBoolean()) {
                d.subscribe(if ("ep" in hdr) CrpEvPos(hdr["ep"]!!.jsonPrimitive.content, hdr["seq"]!!.jsonPrimitive.long) else d.resume)
            }
            if (f) throw fault()
            return true
        }

        override suspend fun unsub(st: String, hdr: JsonObject): Boolean {
            if (ended) return false
            val f = faults()
            if (!f || rnd.nextBoolean()) d.sub = false
            if (f) throw fault()
            return true
        }

        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean {
            if (ended) return false
            if (faults()) throw CrpStreamInvalid("ack-ev")
            ev?.let { d.ack(it) }
            return true
        }

        override suspend fun barrier() = true
        override fun failAttempt(cause: CrpCause, code: String) { failed = cause }
    }

    /** What went wrong in the run of [seed]; empty = nothing. */
    private fun run(seed: Long): List<String> {
        val bad = ArrayList<String>()
        runTest {
            val rnd = Random(seed); val d = Daemon(8); var faulty = true
            val r = EvRig(backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
            var att = 0L; var l: FaultyLink? = null; var open = false
            fun up() {
                d.reset()
                val pos = r.src.helloResume()?.let { CrpEvPos(it["ep"]!!.jsonPrimitive.content, it["seq"]!!.jsonPrimitive.long) }
                val link = FaultyLink(++att, d, rnd) { faulty && rnd.nextInt(6) == 0 }.also { l = it }
                d.resume = pos
                val info = streamInfo(d.ep, d.last)
                r.src.onUp(CrpStreamUp(link, att, 1L, 1L, 1L, info, pos?.let { d.subscribe(it) }, link.feats))
            }
            fun down() { l?.ended = true; r.src.onDown(CrpStreamDown(att, CrpCause.EOF, CrpStreamEnd.RETRY)); l = null }
            fun frame() = r.src.onFrame(att, d.wire.removeFirst())
            repeat(60) {
                when (rnd.nextInt(12)) {
                    0 -> if (!open) { open = true; r.src.open(RecConsumer()) }
                    1 -> if (open) { open = false; r.src.close() }
                    2 -> if (l == null) up()
                    3 -> if (l != null && rnd.nextInt(4) == 0) down()
                    4, 5 -> repeat(rnd.nextInt(6)) { d.append() }
                    6, 7, 8 -> repeat(rnd.nextInt(12)) { if (l != null && d.wire.isNotEmpty()) frame() }
                    9 -> runCurrent()
                    10 -> { advanceTimeBy(1_100); runCurrent() }
                    11 -> if (rnd.nextInt(6) == 0) { if (l != null) down(); d.restart() }
                }
                if (l?.failed != null) { runCurrent(); down() }
            }
            faulty = false
            runCurrent()
            if (l?.failed != null) down()
            if (open) r.src.close()
            if (rnd.nextBoolean()) runCurrent()   // else close() and open() reach the worker together
            val c = RecConsumer(); r.src.open(c); runCurrent()
            repeat(12) {
                if (l?.failed != null) down()
                if (l == null) up()
                runCurrent()
                var n = 0
                while (d.wire.isNotEmpty() && n++ < 400) { frame(); if (n % 5 == 0) { advanceTimeBy(1_100); runCurrent() } }
                repeat(3) { d.append() }
                advanceTimeBy(1_100); runCurrent()
            }
            repeat(4) { while (d.wire.isNotEmpty()) frame(); advanceTimeBy(1_100); runCurrent() }
            if (d.proto) bad += "seed $seed: an ACK above what the daemon sent"
            if (r.src.phase.value !is EvPhase.Live || d.sent != d.last) bad += "seed $seed: stuck in ${r.src.phase.value}, sent ${d.sent} of ${d.last}"
            val got = c.texts().filter { it.startsWith(d.ep + "/") }.map { it.substringAfter('/').toLong() }
            if (got.size != got.toSet().size) bad += "seed $seed: lines twice: $got"
            if (got.isEmpty() || got.toSet() != (got.min()..d.last).toSet()) bad += "seed $seed: a hole before ${d.last}: $got"
        }
        return bad
    }

    @Test fun everyOpenAfterTheFaultsReachesLiveWithEveryLineOnce() {
        // 3563 is the seed whose second SNAP left a hole before RA3EV-3
        val bad = (SEEDS + 3563L).flatMap { run(it) }
        assertEquals(emptyList(), bad.take(5), "${bad.size} faults")
    }

    private companion object {
        val SEEDS = (0L until 1_000L).toList()
    }
}
