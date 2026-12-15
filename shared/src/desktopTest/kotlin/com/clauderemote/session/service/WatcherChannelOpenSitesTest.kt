package com.clauderemote.session.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B2b K2 (R15, KBH-8; D18 class a on `cfcfb31`, class c since — killed by the mutants "a bare `connect`", "a bare
 * `disconnect()` in the loop's `finally`", "stopStageA closes with `c.disconnect()`"): the watcher's exec channel is opened
 * and closed only through `ChannelOpen` (JSch 0.2.21 never sends CHANNEL_CLOSE for an open that timed out: a bare
 * `ch.connect(t)` leaks an sshd slot). Source test of the watcher's functions in `NotificationService.kt`, each counted on its
 * own (RTBA-3: a cut that starts after `stopStageA` never saw it); the behaviour (a late confirmation is closed, the open is
 * tracked, `stopStageA` closes off the caller) is in `EventSinkSeamTest`. The text of the watcher's command stays byte for
 * byte (`WatcherCharacterizationTest.theHooksCommandIsTheBytesCfcfb31Sent`).
 */
class WatcherChannelOpenSitesTest {
    private val src = java.io.File("src/commonMain/kotlin/com/clauderemote/session/service/NotificationService.kt").readText()

    /** The text of member function [name] (from its `fun` to the next declaration at the class's indent). */
    private fun body(name: String): String {
        val start = Regex("""\n    (?:(?:private|internal|override) )*(?:suspend )?fun (?:<[^>]+> )?$name\(""").find(src)?.range?.first
            ?: throw AssertionError("fun $name not found")
        val next = Regex("""\n    (?:/\*\*|@|(?:(?:private|internal|override) )*(?:suspend )?fun |(?:(?:private|internal) )*(?:val|var|class) )""")
            .find(src, start + 1)?.range?.first ?: src.length
        return src.substring(start, next)
    }

    /** Every function of the watcher that holds, opens or closes its channel (`ensureStopHook` is a short one-off, not one). */
    private val watcherFunctions = listOf(
        "startNotifyWatcher", "launchStageA", "setEvOwner", "stopStageA", "useWatcherChannel", "runServerNotifyWatcher",
        "unregisterNotifyWatcher",
    )

    private val bareConnect = Regex("""(?<!ChannelOpen)\.connect\(""")
    /** Any receiver, also `w.channel?.disconnect()` or `it.disconnect()` (RABA-8): `ChannelOpen.disconnect(x)` has an argument. */
    private val bareDisconnect = Regex("""\.disconnect\(\s*\)""")

    @Test fun theWatcherOpensItsChannelOnlyThroughChannelOpen() {
        for (f in watcherFunctions) assertFalse(bareConnect.containsMatchIn(body(f)), "a bare connect( in $f")
        assertEquals(1, Regex("""ChannelOpen\.connect\(ch, 5000\)""").findAll(body("runServerNotifyWatcher")).count())
    }

    @Test fun theWatcherClosesItsChannelOnlyThroughChannelOpen() {
        for (f in watcherFunctions) assertFalse(bareDisconnect.containsMatchIn(body(f)), "a bare disconnect() in $f")
        fun closes(f: String, arg: String) = Regex("""ChannelOpen\.disconnect\($arg\)""").findAll(body(f)).count()
        assertEquals(1, closes("useWatcherChannel", "ch"), "the tab-session path")
        assertEquals(1, closes("runServerNotifyWatcher", "ch"), "the loop's finally")
        assertEquals(1, closes("unregisterNotifyWatcher", "c"), "the unregister's close")
        assertEquals(1, closes("stopStageA", "c"), "stopStageA's close")
    }

    @Test fun stopStageAClosesOnIoOutsideTheMonitor() {
        val b = body("stopStageA")
        val launch = b.indexOf("scope.launch(kotlinx.coroutines.Dispatchers.IO")
        assertTrue(launch >= 0, "stopStageA closes on IO")
        assertTrue(b.indexOf("ChannelOpen.disconnect(c)") > launch, "the close runs inside the IO launch")
        val monitor = Regex("""synchronized\(w\) \{([^{}]*)\}""").find(b)?.groupValues?.get(1) ?: ""
        assertFalse("disconnect" in monitor || "launch" in monitor, "nothing of the close under the watcher's monitor: $monitor")
    }

    @Test fun theLongReadStaysOnLongReadsAndTheOnlyStartOfAStageAJobIsOne() {
        assertTrue(Regex("""withContext\(com\.clauderemote\.connection\.LongReads\)\s*\{\s*reader\.readLine\(\)""").containsMatchIn(src))
        assertEquals(1, Regex("""runServerNotifyWatcher\(w[,)]""").findAll(src).count(), "one place starts the reader (R9)")
        assertEquals(1, Regex("""scope\.launch \{ runServerNotifyWatcher\(w[,)]""").findAll(body("launchStageA")).count(), "and it is launchStageA")
    }
}
