package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamHandler
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/**
 * A [CrpStreamHandler] that records every call and checks the order the KDoc of the interface promises (K0.11): per attempt
 * `onUp` → frames → exactly one `onDown`; attempts strictly increase; nothing of attempt n after the `onDown` of n; never two
 * calls at once (the connection's event loop only). Whatever breaks a promise is a line in [violations]; [assertClean] fails on it.
 */
internal class FakeStreamHandler(
    override val st: String,
    override val feats: List<String>,
    private val resume: () -> JsonObject? = { null },
) : CrpStreamHandler {
    val calls = CopyOnWriteArrayList<String>()
    val ups = CopyOnWriteArrayList<CrpStreamUp>()
    val downs = CopyOnWriteArrayList<CrpStreamDown>()
    val frames = CopyOnWriteArrayList<Pair<Long, CrpFrame>>()
    val refusals = CopyOnWriteArrayList<Pair<Long, CrpFrame>>()
    val violations = CopyOnWriteArrayList<String>()

    /** What to do in `onUp` (a handler subscribes there; the test hands the link on). */
    @Volatile var onUpHook: (CrpStreamUp) -> Unit = {}

    /** A handler that throws: the event loop must live on. */
    @Volatile var throwOnFrame = false

    /** What `onFrame` throws when [throwOnFrame] (RKK-6: an `Error` too). */
    @Volatile var frameError: () -> Throwable = { IllegalStateException("handler failed") }

    /** RTK-2: `onUp`/`onDown`/`onSubRefused` throw `NotImplementedError` (an `Error`, K8) after recording the call. */
    @Volatile var throwOnUp = false
    @Volatile var throwOnDown = false
    @Volatile var throwOnRefused = false

    /** Runs inside `onDown` (a test looks at the layer from there). */
    @Volatile var onDownHook: (CrpStreamDown) -> Unit = {}

    private var open: Long? = null
    private var last = 0L
    private val inside = AtomicInteger()

    private inline fun <T> serial(op: String, block: () -> T): T {
        if (inside.incrementAndGet() != 1) violations += "$op: two calls at once"
        try { return block() } finally { inside.decrementAndGet() }
    }

    override fun helloResume(): JsonObject? = serial("helloResume") { resume() }

    override fun onUp(up: CrpStreamUp) = serial("onUp") {
        calls += "up:${up.attempt}"
        ups += up
        if (open != null) violations += "onUp ${up.attempt} while ${open} is open (no onDown)"
        if (up.attempt <= last) violations += "attempt ${up.attempt} does not increase (last $last)"
        open = up.attempt
        last = up.attempt
        onUpHook(up)
        if (throwOnUp) throw NotImplementedError("handler failed in onUp")
    }

    override fun onFrame(attempt: Long, f: CrpFrame) = serial("onFrame") {
        calls += "frame:$attempt:${f.type}"
        frames += attempt to f
        if (open != attempt) violations += "frame of attempt $attempt while the open one is $open"
        if (throwOnFrame) throw frameError()
    }

    override fun onSubRefused(attempt: Long, f: CrpFrame) = serial("onSubRefused") {
        calls += "refused:$attempt:${f.str("re")}"
        refusals += attempt to f
        if (open != attempt) violations += "refusal of attempt $attempt while the open one is $open"
        if (throwOnRefused) throw NotImplementedError("handler failed in onSubRefused")
    }

    override fun onDown(down: CrpStreamDown) = serial("onDown") {
        calls += "down:${down.attempt}:${down.cause.wire}:${down.end}"
        downs += down
        if (open != down.attempt) violations += "onDown ${down.attempt} while the open one is $open"
        open = null
        onDownHook(down)
        if (throwOnDown) throw NotImplementedError("handler failed in onDown")
    }

    fun assertClean() = assertEquals(emptyList(), violations.toList(), "the order of the KDoc")

    /** The attempt `onUp` announced and no `onDown` closed yet. */
    val openAttempt: Long? get() = open
}
