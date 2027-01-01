package com.clauderemote

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What only the manifest, the resources and the thin Android part say about the widget and the shortcuts. */
class VoiceHomeRulesTest {
    private fun main(path: String) = File("src/main/$path").readText()
    private val manifest = main("AndroidManifest.xml")
    private val widget = main("kotlin/com/clauderemote/VoiceHomeWidget.kt")

    private fun component(name: String) =
        Regex("<(activity|receiver)\\s[^<>]*android:name=\"com\\.clauderemote\\.$name\"[^<>]*>").find(manifest)!!.value

    @Test fun theTrampolineThatGivesTheTokenIsNotExported() {
        assertTrue("android:exported=\"false\"" in component("QuickAccessActivity"))
        assertTrue("android:exported=\"false\"" in component("VoiceHomeWidget"))
    }

    @Test fun theWidgetIsForTheHomeScreenOnlyAndNeverUpdatesByItself() {
        val info = main("res/xml/voice_widget_info.xml")
        assertTrue("android:widgetCategory=\"home_screen\"" in info)
        assertFalse("keyguard" in info)
        assertTrue("android:updatePeriodMillis=\"0\"" in info)
    }

    @Test fun pendingIntentsAreImmutableAndNothingWakesThePhone() {
        val made = Regex("PendingIntent\\.get\\w+\\(").findAll(widget).count()
        assertEquals(made, Regex("PendingIntent\\.FLAG_IMMUTABLE").findAll(widget).count())
        assertFalse("FLAG_MUTABLE" in widget)
        assertFalse(Regex("AlarmManager\\.\\w+_WAKEUP,|setExact|setAlarmClock|AndAllowWhileIdle").containsMatchIn(widget))
    }

    @Test fun theWidgetDrawsWithTheLockAndOffTheMainThread() {
        assertTrue("settings.biometricLockEnabled" in widget)
        assertTrue("key in VoiceHome.WATCHED" in widget)
        assertTrue("Dispatchers.IO" in widget)
    }

    @Test fun noTargetIsSmallerThanAFinger() {
        assertTrue("android:minResizeHeight=\"64dp\"" in main("res/xml/voice_widget_info.xml"))
        val layout = main("res/layout/voice_widget.xml")
        assertEquals(3, Regex("android:minHeight=\"48dp\"").findAll(layout).count())
        assertEquals(3, Regex("android:layout_height=\"48dp\"").findAll(layout).count())
    }

    @Test fun theDataFileIsOutsideTheBackup() {
        assertTrue("File(context.noBackupFilesDir, \"voice-widget.json\")" in widget)
    }

    @Test fun theAssistantsShortcutsComeFirst() {
        val ids = Regex("android:shortcutId=\"([\\w-]+)\"").findAll(main("res/xml/shortcuts.xml")).map { it.groupValues[1] }.toList()
        assertEquals(listOf("dictate", "write", "jarvis", "jarvis-talk", "velin"), ids)
    }
}
