package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.layer.CrpStatus
import com.clauderemote.session.service.crp.layer.CrpUi
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2a C6/E0/E8: the "Use crd" switch takes effect, the crd section speaks English like the rest of Settings, and each
 * server shows its relay channel's state (up / fallback cause / off until restart / tags on the exec channel only).
 */
class CrpSettingsTest {
    @Test fun theRelayLineSaysWhatTheLayerKnows() {
        assertNull(CrpUi.statusText(null))
        assertNull(CrpUi.statusText(CrpStatus("inactive")), "crd off for the server: no line")
        assertEquals("Relay channel: up", CrpUi.statusText(CrpStatus("up")))
        assertEquals("Relay channel: down, probes use the exec channel (hung)", CrpUi.statusText(CrpStatus("down", "hung")))
        // dodatek B2a-4 R1: a stuck shim holds the lease, no new attempt until it ended
        assertEquals(
            "Relay channel: down, the previous crd channel has not ended yet; probes use the exec channel (shim-held)",
            CrpUi.statusText(CrpStatus("down", "shim-held")),
        )
        assertEquals("Relay channel: off until the app restarts after repeated failures (strikes)", CrpUi.statusText(CrpStatus("off", "strikes")))
        assertEquals("Relay channel: off, this build cannot read the SSH window (jsch-window)", CrpUi.statusText(CrpStatus("off", "jsch-window")))
        assertEquals(
            "Relay channel: up; on the exec channel only: git.status, probe.has-session",
            CrpUi.statusText(CrpStatus("up", null, setOf("probe.has-session", "git.status"))),
        )
        assertTrue(CrpUi.statusText(CrpStatus("waiting"))!!.startsWith("Relay channel: waiting"))
    }

    private val settings by lazy { File("src/commonMain/kotlin/com/clauderemote/ui/SettingsScreen.kt").readText() }

    @Test fun theSwitchIsNoLongerWithoutEffectAndTheSectionIsEnglish() {
        val block = settings.substring(settings.indexOf("internal fun CrdServersBlock("))
        assertTrue("zatím bez účinku" !in settings, "the switch takes effect")
        assertTrue("\"Use crd\"" in block)
        val czech = Regex("[ěščřžůňťďĚŠČŘŽŮŇŤĎ]")
        val strings = Regex("\"([^\"\\\\]|\\\\.)*\"").findAll(block).map { it.value }.filter { czech.containsMatchIn(it) }.toList()
        assertEquals(emptyList(), strings, "no Czech text left in the crd section")
        val ui = File("src/commonMain/kotlin/com/clauderemote/session/service/crp/install/CrdUi.kt").readText()
        assertEquals(emptyList(), Regex("\"([^\"\\\\]|\\\\.)*\"").findAll(ui).map { it.value }.filter { czech.containsMatchIn(it) }.toList())
    }

    @Test fun theSectionGetsTheLayerAndShowsItsLine() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("CrdServersBlock(serverList.map { it.id to it.name }, crdInstall, appSettings, sessionOrchestrator.connectionRegistry.crp, " in app)
        assertTrue("CrpUi.statusText(layer.status(id))" in settings)
        assertTrue("onCheckedChange = { v -> settings.setCommCrd(id, v); crdOn = settings.commCrdServers }" in settings,
            "the switch writes CommFlags (setCommCrd publishes): the layer's flag watcher stops the server at once")
    }
}
