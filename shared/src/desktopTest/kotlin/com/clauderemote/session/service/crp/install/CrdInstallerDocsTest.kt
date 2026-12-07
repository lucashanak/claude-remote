package com.clauderemote.session.service.crp.install

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * I2 (dodatek 2): the client knows every token value `docs/crd.md` "Installer" (B1b, the source of truth) defines — the
 * reasons of `CRD_FAILED`, `CRD_ROLLED_BACK`, the values of `CRD_RECOVERED` and `CRD_PENDING` — and the version rule
 * of `CRD_VER`. Read from the token table of that section. RED until B1b's docs arrive (never a skip).
 */
class CrdInstallerDocsTest {
    private val section by lazy { B1bFiles.docsInstallerSection() }

    /** The table row of [token] (`| \`TOKEN …\` | meaning |`). */
    private fun row(token: String): String {
        val rows = section.lines().filter { it.startsWith("| `$token") }
        assertEquals(1, rows.size, "one table row for $token in docs/crd.md \"Installer\": $rows")
        return rows.single()
    }

    /**
     * The values in the meaning column of [token]'s row: the backticked words outside parentheses (those explain a
     * value), after "`why` =" when the row has it.
     */
    private fun values(token: String): Set<String> {
        val meaning = row(token).split('|')[2].let { it.substringAfter("`why` =", it) }.replace(Regex("\\([^)]*\\)"), "")
        return Regex("`([a-z][a-z0-9-]*)`").findAll(meaning).map { it.groupValues[1] }.toSet()
    }

    @Test fun everyFailureReasonOfTheDocsIsKnown() {
        assertEquals(values("CRD_FAILED").sorted(), CrdFailure.KNOWN.sorted())
    }

    @Test fun everyRollbackReasonOfTheDocsIsKnown() {
        assertEquals(values("CRD_ROLLED_BACK").sorted(), CrdInstaller.ROLLED_BACK_KNOWN.sorted())
    }

    @Test fun recoveredAndPendingValuesAreTheDocs() {
        // `CRD_RECOVERED committed\|rolled-back\|stopped` and `CRD_PENDING bin\|gen\|unknown`: the values are in the token cell
        fun cell(token: String) = row(token).split("` |")[0].substringAfter("`$token ").replace("\\|", "|").split('|').toSet()
        assertEquals(cell("CRD_RECOVERED").sorted(), CrdInstaller.RECOVERED_KNOWN.sorted())
        assertEquals(cell("CRD_PENDING").sorted(), CrdInstaller.PENDING_KNOWN.sorted())
    }

    @Test fun theVersionRuleIsTheDocs() {
        val rule = Regex("`CRD_VER` `([^`]+)`").find(section)?.groupValues?.get(1)
        assertEquals("^(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}$", rule, "the docs' CRD_VER rule")
        val re = Regex(rule!!)
        for (v in listOf("0.0.0", "0.2.0", "1.10.0", "999999999.0.1", "01.0.0", "1.0.00", "1000000000.0.0", "1.2", "1.2.3.4", "1.2.3-x")) {
            assertEquals(re.matches(v), CrdVersion.isValid(v), v)
        }
    }
}
