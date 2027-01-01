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
        val needed = setOf("orientation", "screenSize", "uiMode", "fontScale", "fontWeightAdjustment", "locale", "layoutDirection", "colorMode")
        assertEquals(emptySet(), needed - handled)
    }

    /**
     * The activity takes these changes itself, so a resource of a night or language variant would never be loaded. The one
     * exception: the home screen widget's colours, which the launcher loads when it inflates the widget.
     */
    @Test fun noResourceDependsOnTheLookOrTheLanguage() {
        val dirs = File(main, "res").list()!!.filter { d -> d.split('-').drop(1).any { it == "night" || Regex("[a-z]{2}|b\\+.*").matches(it) } }
        assertEquals(listOf("values-night"), dirs)
        assertEquals(listOf("widget_colors.xml"), File(main, "res/values-night").list()!!.toList())
        val night = File(main, "res/values-night/widget_colors.xml").readText()
        val names = Regex("name=\"([^\"]*)\"").findAll(night).map { it.groupValues[1] }.toList()
        // nothing but colours, and only the widget's
        assertEquals(names.size, Regex("<color ").findAll(night).count())
        assertEquals(Regex("<(?![?!/])").findAll(night).count(), names.size + 1)
        assertTrue(names.isNotEmpty() && names.all { it.startsWith("widget_") }, "$names")
        val use = Regex("(@color/|R\\.color\\.)(${names.joinToString("|")})\\b")
        val users = File(main, ".").walkTopDown().filter { it.isFile && it.extension in setOf("xml", "kt", "java") && use.containsMatchIn(it.readText()) }.toList()
        assertTrue(users.isNotEmpty())
        users.forEach { f ->
            val widgets = f.parentFile.name == "layout" && f.name.startsWith("voice_widget") || f.parentFile.name == "drawable" && f.name.startsWith("widget_")
            assertTrue(widgets, "${f.name} uses a colour that follows the night")
        }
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

    /** VELI-7 */
    @Test fun aLockedAppDrawsOnlyTheLock() {
        val activity = source("MainActivity.kt")
        val beforeApp = activity.substringAfter("        setContent {\n").substringBefore(" App(")
        assertTrue(beforeApp.startsWith("            if (locked.value) {\n"), beforeApp.take(200))
        val lock = beforeApp.substringBefore("\n            }\n")
        assertTrue("LockScreen(" in lock && lock.endsWith("return@setContent"), lock)
        val success = activity.substringAfter("override fun onAuthenticationSucceeded(").substringBefore("override fun")
        assertTrue("onLockPromptEnd(null, null)" in success, success)
        assertTrue("AppLock.State.UNLOCKED -> unlock()" in activity.substringAfter("private fun onLockPromptEnd("))
    }

    /** VELI-1: the other end is App's, see LauncherRunsTest. */
    @Test fun aTappedNotificationAsksAppToOpenItsSession() {
        val tap = source("MainActivity.kt").substringAfter("sessionOrchestrator.reclaimPendingClose(sessionId)").substringBefore("} else {")
        assertEquals("openSessionRequests.value = sessionId", tap.trim())
        assertTrue("openSessionRequests = openSessionRequests," in source("MainActivity.kt"))
    }

    /** VELI-5 */
    @Test fun theAlertShowsTheWarningOfARiskyCommand() {
        val post = source("AlertNotifier.kt").substringAfter("val body = ").substringBefore("Alert posted for")
        assertTrue(post.startsWith("answers.body(displayText)\n"), post.take(100))
        assertTrue("val collapsed = body." in post && ".setContentText(collapsed)" in post && "bigText(body)" in post, post)
    }

    /** VELI-4: a report goes to the running conversation; here there is none yet. */
    @Test fun aConversationThatCannotStartSaysWhy() {
        for (f in listOf("androidMain/kotlin/com/clauderemote/voice/JarvisTalkService.kt", "desktopMain/kotlin/com/clauderemote/voice/DesktopJarvisTalk.kt")) {
            val text = File("src/$f").readText()
            assertTrue("JarvisTalk.showProblem(" in text && "JarvisTalk.report(" !in text, f)
        }
    }

    @Test fun theBarIconsFollowTheAppNotTheSystemTheme() {
        val activity = source("MainActivity.kt")
        assertFalse("enableEdgeToEdge()" in activity)
        assertTrue("isAppearanceLightStatusBars = invert" in activity && "isAppearanceLightNavigationBars = invert" in activity)
    }
}
