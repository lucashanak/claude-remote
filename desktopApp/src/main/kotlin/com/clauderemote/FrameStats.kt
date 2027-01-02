package com.clauderemote

import com.clauderemote.util.FileLogger
import java.util.concurrent.atomic.AtomicLong

/**
 * How often the desktop window really draws. An open window with nothing going on should draw nothing: every frame on
 * Linux goes through XWayland, which on a 5 W laptop cost more than the app itself (2026-12-03: app 10–16 %, Xwayland
 * 30–40 % with the window idle).
 *
 * Counts two things: frames Compose renders (a wrapper around skiko's render delegate, so it counts exactly what goes
 * to the screen) and paints of the JediTerm panel (a separate Swing component). Logs one line per [periodMs] (a run of
 * all-zero periods once, then every 10 minutes), so a log mirrored from the laptop answers "how many frames while
 * idle" without asking for a measurement.
 * `-Dclauderemote.frameStatsSec=N` (or env `CR_FRAME_STATS_SEC`) shortens the period for a local measurement.
 */
internal object FrameStats {
    private val composeFrames = AtomicLong()
    private val termPaints = AtomicLong()
    private val reporting = java.util.concurrent.atomic.AtomicBoolean(false)

    private val periodMs: Long =
        ((System.getProperty("clauderemote.frameStatsSec") ?: System.getenv("CR_FRAME_STATS_SEC"))
            ?.toLongOrNull()?.takeIf { it > 0 } ?: 60L) * 1000L

    fun onTermPaint() { termPaints.incrementAndGet() }

    // The terminal's partial repaint (PartialRepaintTerminalPanel): full frames, partial ones, the rows they drew,
    // paints it could not use (it starts again from a full frame), and repaints that found nothing changed.
    private val termFull = AtomicLong()
    private val termPartial = AtomicLong()
    private val termRows = AtomicLong()
    private val termReset = AtomicLong()
    private val termSkipped = AtomicLong()

    fun onTermFrame(full: Boolean, rows: Int) {
        if (rows < 0) { termReset.incrementAndGet(); return }
        (if (full) termFull else termPartial).incrementAndGet()
        termRows.addAndGet(rows.toLong())
    }

    fun onTermFrameSkipped() { termSkipped.incrementAndGet() }

    /**
     * Wraps the window's skiko render delegate with a counting one. Idempotent; returns false while the layer or its
     * delegate is not there yet (the caller tries again later).
     */
    fun install(window: java.awt.Window): Boolean {
        findSkiaLayer(window)?.let { layer ->
            val inner = layer.renderDelegate ?: return false
            if (inner is Counting) return true
            layer.renderDelegate = Counting(inner)
            return true
        }
        val swingLayer = findSwingLayer(window) ?: return false
        return wrapSwingLayer(swingLayer)
    }

    /** Runs once, on the first frame a counted layer renders (native Wayland confirms its start with it). */
    @Volatile var onFirstFrame: (() -> Unit)? = null

    private class Counting(val inner: org.jetbrains.skiko.SkikoRenderDelegate) : org.jetbrains.skiko.SkikoRenderDelegate {
        override fun onRender(canvas: org.jetbrains.skia.Canvas, width: Int, height: Int, nanoTime: Long) {
            inner.onRender(canvas, width, height, nanoTime) // first: a frame that fails has drawn nothing
            composeFrames.incrementAndGet()
            onFirstFrame?.let { cb -> onFirstFrame = null; cb() }
        }
    }

    private fun findSkiaLayer(c: java.awt.Component): org.jetbrains.skiko.SkiaLayer? {
        if (c is org.jetbrains.skiko.SkiaLayer) return c
        if (c is java.awt.Container) for (child in c.components) findSkiaLayer(child)?.let { return it }
        return null
    }

    private fun findSwingLayer(c: java.awt.Component): org.jetbrains.skiko.swing.SkiaSwingLayer? {
        if (c is org.jetbrains.skiko.swing.SkiaSwingLayer) return c
        if (c is java.awt.Container) for (child in c.components) findSwingLayer(child)?.let { return it }
        return null
    }

    /**
     * The Swing-graphics layer (ComposePanel under native Wayland) has no settable delegate: skiko 0.8.18 keeps the
     * caller's in final fields of its private `renderDelegateWithClipping` (set through reflection, which a final
     * instance field of an ordinary class allows once accessible). Wrapped there, by reflection; false (frames
     * not counted, logged by the caller) when that shape is not found.
     */
    private fun wrapSwingLayer(layer: org.jetbrains.skiko.swing.SkiaSwingLayer): Boolean = runCatching {
        val holderField = org.jetbrains.skiko.swing.SkiaSwingLayer::class.java.getDeclaredField("renderDelegateWithClipping")
            .apply { isAccessible = true }
        val holder = holderField.get(layer) ?: return false
        // Both the `by` delegate and the captured one its onRender calls (`$$delegate_0`, `$renderDelegate`) hold it.
        val fields = holder.javaClass.declaredFields.filter {
            org.jetbrains.skiko.SkikoRenderDelegate::class.java.isAssignableFrom(it.type)
        }
        var counted = false
        for (f in fields) {
            f.isAccessible = true
            val inner = f.get(holder) as? org.jetbrains.skiko.SkikoRenderDelegate ?: continue
            if (inner !is Counting) f.set(holder, Counting(inner))
            counted = true
        }
        counted
    }.getOrDefault(false)

    /**
     * Who writes Compose state outside composition — the only thing that can start a frame in an idle window. Counted
     * per writer: the first frame of the writing thread's stack outside the runtime/coroutines/JDK plus the type of the
     * new value (class and size only — never the value: a server list holds private keys). Stacks are sampled (at most
     * [STACK_BUDGET] per period), the rest counts by value type alone.
     */
    private val writers = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()
    private val writes = AtomicLong()
    private val stackBudget = java.util.concurrent.atomic.AtomicInteger(STACK_BUDGET)
    private const val STACK_BUDGET = 400
    /** Writers are listed only when the window drew at least this many frames in a period (quiet logs when idle). */
    private const val WRITERS_MIN_FRAMES_PER_MIN = 30
    /** Periods between two logged all-zero lines in a row. */
    private val QUIET_EVERY: Int get() = (600_000L / periodMs).toInt().coerceAtLeast(1)

    /** `-Dclauderemote.frameStack=<part of a writer site>`: log the whole stack of the first few such writes. */
    private val stackProbe: String? = System.getProperty("clauderemote.frameStack")
    private val stackProbeLeft = java.util.concurrent.atomic.AtomicInteger(3)
    private val stackProbeSkip = java.util.concurrent.atomic.AtomicInteger(
        System.getProperty("clauderemote.frameStackSkip")?.toIntOrNull() ?: 0,
    )

    private fun installWriteSampler() {
        androidx.compose.runtime.snapshots.Snapshot.registerGlobalWriteObserver { obj ->
            writes.incrementAndGet()
            val site = if (stackBudget.getAndDecrement() > 0) writerSite() else "?"
            if (stackProbe != null && site.contains(stackProbe) && stackProbeSkip.getAndDecrement() <= 0 &&
                stackProbeLeft.getAndDecrement() > 0
            ) {
                FileLogger.log("FrameStats", "stack of a $site write:\n" + Throwable().stackTrace
                    .filterNot { e -> e.className.startsWith("java.") || e.className.startsWith("jdk.") }
                    .joinToString("\n") { "  ${it.className}.${it.methodName}:${it.lineNumber}" })
            }
            // Never an observed read: the observer runs inside whatever scope is writing (a lazy list's measure writes
            // its layoutInfoState), and reading the value there made that scope its own reader — a remeasure every
            // frame, 66 fps, caused by this counter alone (2026-12-03). A state list's size is a read as well.
            val type = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { valueType(obj) }
            val key = "$site $type"
            writers.computeIfAbsent(key) { AtomicLong() }.incrementAndGet()
        }
    }

    private val skipPrefixes = listOf(
        "java.", "jdk.", "sun.", "kotlin.", "kotlinx.", "androidx.compose.runtime.", "com.clauderemote.FrameStats",
    )

    private fun writerSite(): String {
        val st = Throwable().stackTrace
        val f = st.firstOrNull { e -> skipPrefixes.none { e.className.startsWith(it) } } ?: return "(runtime)"
        return "${f.className.substringAfterLast('.')}.${f.methodName}:${f.lineNumber}"
    }

    /** Sizes in powers of two (0, 1, ≤2, ≤4, ≤8 …): a growing list must not make one map key per write. */
    private fun bucket(n: Int): String = if (n <= 1) "$n" else "≤${Integer.highestOneBit(n - 1) shl 1}"

    private fun valueType(obj: Any): String {
        val v = when (obj) {
            is androidx.compose.runtime.snapshots.SnapshotStateList<*> -> return "StateList[${bucket(obj.size)}]"
            is androidx.compose.runtime.snapshots.SnapshotStateMap<*, *> -> return "StateMap[${bucket(obj.size)}]"
            is androidx.compose.runtime.State<*> -> runCatching { obj.value }.getOrNull()
            else -> return obj.javaClass.simpleName
        }
        return when (v) {
            null -> "null"
            is Collection<*> -> "${v.javaClass.simpleName}[${bucket(v.size)}]"
            is Map<*, *> -> "${v.javaClass.simpleName}[${bucket(v.size)}]"
            is Number, is Boolean -> v.javaClass.simpleName
            is CharSequence -> "String"
            else -> v.javaClass.name.substringAfterLast('.')
        }
    }

    /** Starts the reporter thread once; [state] describes the window for the log line (focus, minimized). */
    fun startReporting(state: () -> String) {
        if (!reporting.compareAndSet(false, true)) return
        installWriteSampler()
        Thread({
            var lastF = 0L
            var lastT = 0L
            var quietPeriods = 0
            while (true) {
                try { Thread.sleep(periodMs) } catch (_: InterruptedException) { return@Thread }
                val f = composeFrames.get()
                val t = termPaints.get()
                val df = f - lastF
                val dt = t - lastT
                lastF = f; lastT = t
                val secs = periodMs / 1000.0
                val w = writes.getAndSet(0)
                // Taken every period, also one whose line is left out below: a later line never carries old counts.
                val full = termFull.getAndSet(0)
                val partial = termPartial.getAndSet(0)
                val rows = termRows.getAndSet(0)
                val reset = termReset.getAndSet(0)
                val skipped = termSkipped.getAndSet(0)
                val top = writers.entries.sortedByDescending { it.value.get() }.take(8)
                    .map { "${it.value.get()}× ${it.key}" }
                writers.clear()
                stackBudget.set(STACK_BUDGET)
                // An idle window logs its zero line once and then every 10 minutes, not every period.
                quietPeriods = if (df == 0L && dt == 0L) quietPeriods + 1 else 0
                if (quietPeriods > 1 && (quietPeriods - 1) % QUIET_EVERY != 0) continue
                val split = if (full + partial + skipped + reset == 0L) "" else
                    " (full=$full partial=$partial rows/frame=%.1f nothing=$skipped reset=$reset)".format(rows.toDouble() / (full + partial).coerceAtLeast(1))
                FileLogger.log(
                    "FrameStats",
                    "frames/${periodMs / 1000}s: compose=$df (%.1f/s) term=$dt (%.1f/s)%s stateWrites=$w %s".format(df / secs, dt / secs, split, state()),
                )
                if (df * 60_000 / periodMs >= WRITERS_MIN_FRAMES_PER_MIN && top.isNotEmpty()) {
                    FileLogger.log("FrameStats", "writers: ${top.joinToString(" | ")}")
                }
            }
        }, "frame-stats").apply { isDaemon = true }.start()
    }
}
