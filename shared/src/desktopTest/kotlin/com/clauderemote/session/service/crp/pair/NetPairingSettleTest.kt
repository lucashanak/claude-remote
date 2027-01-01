package com.clauderemote.session.service.crp.pair

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * crd keeps the operations of `OpClient` under the name of the device. As soon as the app starts any, a pairing that changes the
 * name has to close them first, and no new one may start meanwhile: "nothing is unfinished" would be a lie then.
 */
class NetPairingSettleTest {
    private val comment = Regex("""/\*.*?\*/|//[^\n]*""", RegexOption.DOT_MATCHES_ALL)

    /** The files of [sources] (path to text) that use `OpClient`, unless the stand-in for `settle` is gone. */
    private fun unsettled(sources: Map<String, String>): List<String> {
        val code = sources.mapValues { it.value.replace(comment, "") }
        if (code.values.none { Regex("""\bval NOTHING_UNFINISHED\b""") in it }) return emptyList()
        return code.filterValues { Regex("""\bOpClient\b""") in it && Regex("""\bclass OpClient\b""") !in it }.keys.toList()
    }

    @Test
    fun operationsInTheAppNeedARealSettle() {
        val roots = listOf("src/commonMain", "src/androidMain", "src/desktopMain", "../androidApp/src/main", "../desktopApp/src/main", "../wearApp/src/main")
        val sources = roots.map(::File).onEach { assertTrue(it.isDirectory, "$it") }
            .flatMap { r -> r.walkTopDown().filter { it.extension == "kt" }.toList() }.associate { it.path to it.readText() }
        assertTrue(sources.size > 200, "the app's sources: ${sources.size}")
        assertEquals(
            emptyList(), unsettled(sources),
            "the app starts operations now: give NetPairingService the real op.settle (over SshNetExec.settle), start no operation " +
                "while a pairing runs (NetPairingState.running), and delete NOTHING_UNFINISHED",
        )
    }

    @Test
    fun theSearchFindsAUse() {
        val standIn = "a" to "internal val NOTHING_UNFINISHED: NetSettle = x"
        val own = "b" to "internal class OpClient(x: Int) { fun again() = OpClient(1) }"
        assertEquals(emptyList(), unsettled(mapOf(standIn, own, "c" to "/** [OpClient] */ // OpClient(")))
        assertEquals(listOf("c"), unsettled(mapOf(standIn, own, "c" to "val x = OpClient(1)")))
        assertEquals(listOf("c"), unsettled(mapOf(standIn, own, "c" to "val x = ::OpClient")))
        assertEquals(emptyList(), unsettled(mapOf(own, "c" to "val x = OpClient(1)")))
    }

    @Test
    fun withNothingUnfinishedTheNameMayChange() = runBlocking {
        assertEquals("SHA256:one", NOTHING_UNFINISHED("s", "SHA256:one", "old"))
    }
}
