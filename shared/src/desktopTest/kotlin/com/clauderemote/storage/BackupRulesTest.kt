package com.clauderemote.storage

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** SSH passwords and private keys sit in plain SharedPreferences: none of it may reach a cloud backup. */
class BackupRulesTest {

    private val main: File = run {
        var dir = File(".").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        File(dir, "androidApp/src/main")
    }

    private fun xml(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(main, path)).documentElement

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun Element.rule() = listOf(tagName, getAttribute("domain"), getAttribute("path"), getAttribute("requireFlags"))

    private val nothing = listOf("include", "file", "backup-nothing", "")

    @Test
    fun theManifestPointsAtTheRules() {
        val app = xml("AndroidManifest.xml").children().single { it.tagName == "application" }
        assertEquals("@xml/data_extraction_rules", app.getAttribute("android:dataExtractionRules"))
        assertEquals("@xml/backup_rules", app.getAttribute("android:fullBackupContent"))
    }

    @Test
    fun android12KeepsTheCloudEmptyAndTheDeviceTransferWhole() {
        val sections = xml("res/xml/data_extraction_rules.xml").children()
        assertEquals(listOf("cloud-backup"), sections.map { it.tagName }, "a device-transfer section would narrow the transfer")
        assertEquals(listOf(nothing), sections.single().children().map { it.rule() })
    }

    /** A rules file added for another version or qualifier would override these unseen. */
    @Test
    fun noOtherVariantOfTheRulesExists() {
        val found = File(main, "res").listFiles()!!.filter { it.name == "xml" || it.name.startsWith("xml-") }
            .flatMap { d -> d.listFiles()!!.filter { "backup" in it.name || "extraction" in it.name }.map { "${d.name}/${it.name}" } }
        assertEquals(
            listOf("xml-v28/backup_rules.xml", "xml/backup_rules.xml", "xml/data_extraction_rules.xml"), found.sorted(),
        )
    }

    @Test
    fun android8BacksUpNothing() {
        assertEquals(listOf(nothing), xml("res/xml/backup_rules.xml").children().map { it.rule() })
    }

    @Test
    fun android9To11GiveDataOnlyToADeviceTransfer() {
        val rules = xml("res/xml-v28/backup_rules.xml").children().map { it.rule() }
        assertEquals(nothing, rules.first(), "without it a cloud backup has no include at all, which means everything")
        val rest = rules.drop(1)
        assertTrue(rest.all { it[0] == "include" && it[2] == "." && it[3] == "deviceToDeviceTransfer" }, "$rest")
        assertTrue(rest.map { it[1] }.containsAll(listOf("sharedpref", "file", "database", "root")), "$rest")
    }
}
