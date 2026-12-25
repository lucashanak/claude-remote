package com.clauderemote

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What only the Android module holds and no unit test can run: read from its sources (here, because CI runs these tests). */
class AndroidAppWiringTest {
    private val main = File("../androidApp/src/main").also { check(it.isDirectory) { "run from the shared module: ${it.absolutePath}" } }
    private fun source(name: String) = File(main, "kotlin/com/clauderemote/$name").readText()

    /** Each change missing here recreates the activity: a new orchestrator, every tab reconnecting, the draft gone. */
    @Test fun aSystemLookChangeDoesNotRecreateTheActivity() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(main, "AndroidManifest.xml"))
        val activities = doc.getElementsByTagName("activity")
        val activity = (0 until activities.length).map { activities.item(it).attributes }
            .single { it.getNamedItem("android:name").nodeValue == "com.clauderemote.MainActivity" }
        val handled = activity.getNamedItem("android:configChanges").nodeValue.split('|').toSet()
        val needed = setOf("uiMode", "fontScale", "fontWeightAdjustment", "locale", "layoutDirection", "colorMode")
        assertEquals(emptySet(), needed - handled)
    }

    /** The activity takes these changes itself, so a resource of a night or language variant would never be loaded. */
    @Test fun noResourceDependsOnTheLookOrTheLanguage() {
        val dirs = File(main, "res").list()!!.filter { d -> d.split('-').drop(1).any { it == "night" || Regex("[a-z]{2}|b\\+.*").matches(it) } }
        assertEquals(emptyList(), dirs)
    }

    @Test fun anAnswerWithoutARunningAppIsRefusedOnThePhoneAndOnTheWatch() {
        for (name in listOf("ReplyReceiver.kt", "PhoneWearService.kt")) {
            val branch = source(name).substringAfter("if (orchestrator == null) {").substringBefore("return")
            assertTrue("postRefused(" in branch && "RefuseReason.APP_NOT_RUNNING" in branch, name)
        }
        assertTrue("tellWatch(sessionId, RefuseReason.APP_NOT_RUNNING" in source("PhoneWearService.kt"))
    }

    @Test fun theApprovalOfAnAlertNeedsThePhoneUnlocked() {
        assertTrue("if (answer == \"y\" && android.os.Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)" in source("AlertNotifier.kt"))
    }

    @Test fun theBarIconsFollowTheAppNotTheSystemTheme() {
        val activity = source("MainActivity.kt")
        assertFalse("enableEdgeToEdge()" in activity)
        assertTrue("isAppearanceLightStatusBars = invert" in activity && "isAppearanceLightNavigationBars = invert" in activity)
    }
}
