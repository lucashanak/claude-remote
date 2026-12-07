package com.clauderemote.session.service.crp.install

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * I1 / I5 (dodatek 2): the Compose glue of the crd section is not run by any test, so this checks its source (as
 * RenameRouteTest does for App.kt): opening Settings goes through [CrdInstallService.settingsOpened] (report-only
 * status, nothing shown for an unreachable server) and its number reaches [CrdUi.model] as `opening` (RA-8: the
 * switch can be turned on only by a report of this opening; VA-6: a number, never the device's clock).
 */
class CrdSettingsWiringTest {
    private val src by lazy { File("src/commonMain/kotlin/com/clauderemote/ui/SettingsScreen.kt").readText() }

    @Test fun openingSettingsIsReportOnlyAndItsMomentGatesTheSwitch() {
        val opened = Regex("""LaunchedEffect\(servers\.map \{ it\.first }\) \{ opening = service\.settingsOpened\(servers\.map \{ it\.first }\) }""")
        assertEquals(1, opened.findAll(src).count(), "one LaunchedEffect sets opening from settingsOpened")
        assertEquals(1, Regex("""var opening by remember \{ mutableStateOf<Long\?>\(null\) }""").findAll(src).count(), "unknown until settingsOpened answered")
        assertTrue(!src.contains("refreshOnOpen("), "no status of opening outside settingsOpened")
        val models = Regex("""CrdUi\.model\(([^\n]*)\)""").findAll(src).map { it.groupValues[1] }.toList()
        assertEquals(1, models.size, "one CrdUi.model call: $models")
        assertTrue(models.single().endsWith(", opening = opening"), "the opening reaches the model: ${models.single()}")
    }
}
