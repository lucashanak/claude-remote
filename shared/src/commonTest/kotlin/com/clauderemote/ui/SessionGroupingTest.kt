package com.clauderemote.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SessionGrouping] decides what a 52-session list shows. Almost every rule
 * here exists to stop a session from disappearing, so the tests are written
 * around that: what must stay visible, not what looks tidy.
 */
class SessionGroupingTest {

    private fun entry(
        folder: String,
        alias: String,
        attention: Boolean = false,
        active: Boolean = false,
        server: String = "srv",
        priority: Boolean = false,
    ) = SessionGrouping.Entry(
        id = "$server/$folder/$alias",
        serverId = server,
        folderKey = folder.lowercase(),
        folderLabel = folder,
        alias = alias,
        searchText = "$folder $alias".lowercase(),
        needsAttention = attention,
        isActive = active,
        priority = priority,
    )

    /** The real shape from the reported screenshot, trimmed. */
    private fun fleet() = listOf(
        entry("kontexta", "deploy"),
        entry("kontexta", "citace63"),
        entry("kontexta", "migrace"),
        entry("backendV2", "fff"),
        entry("backendV2", "DB PROD"),
        entry("actions", ""),
        entry("iam-notbroke", ""),
    )

    private fun List<SessionGrouping.Row>.headers() =
        filterIsInstance<SessionGrouping.Row.FolderHeader>()

    private fun List<SessionGrouping.Row>.items() =
        filterIsInstance<SessionGrouping.Row.Item>()

    private fun List<SessionGrouping.Row>.aliases() = items().map { it.entry.alias }

    // ---- recency ordering --------------------------------------------------

    private fun activeEntry(folder: String, alias: String, activityAt: Long) =
        entry(folder, alias).copy(activityAt = activityAt)

    @Test
    fun recencyPutsTheSessionYouUsedLastAtTheTopOfItsFolder() {
        // The point of the whole option: nine sessions in one folder, and the
        // one touched an hour ago should not be alphabetically last.
        val entries = listOf(
            activeEntry("kontexta", "aaa-oldest", 1_000),
            activeEntry("kontexta", "zzz-newest", 9_000),
            activeEntry("kontexta", "mmm-middle", 5_000),
        )
        val rows = SessionGrouping.build(entries, collapsed = emptySet(), sortByRecency = true)
        assertEquals(listOf("zzz-newest", "mmm-middle", "aaa-oldest"), rows.aliases())
        // …and the opt-out still reads alphabetically.
        assertEquals(
            listOf("aaa-oldest", "mmm-middle", "zzz-newest"),
            SessionGrouping.build(entries, collapsed = emptySet()).aliases(),
        )
    }

    @Test
    fun foldersThemselvesStayAlphabeticalUnderRecency() {
        // Only the order INSIDE a folder changes. Reordering the folders too
        // would reshuffle the list every time a background agent printed a line.
        val entries = listOf(
            activeEntry("zeta", "z1", 9_000), activeEntry("zeta", "z2", 8_000),
            activeEntry("alpha", "a1", 1_000), activeEntry("alpha", "a2", 2_000),
        )
        val rows = SessionGrouping.build(entries, collapsed = emptySet(), sortByRecency = true)
        assertEquals(listOf("alpha", "zeta"), rows.headers().map { it.label })
        assertEquals(listOf("a2", "a1", "z1", "z2"), rows.aliases())
    }

    @Test
    fun sessionsWithNoActivityStampKeepTheAlphabeticalOrder() {
        // A server whose tmux didn't report activity (all zeros) must not end up
        // in an arbitrary order — it falls back to the old, predictable one.
        val entries = listOf(entry("kontexta", "ccc"), entry("kontexta", "aaa"), entry("kontexta", "bbb"))
        assertEquals(
            listOf("aaa", "bbb", "ccc"),
            SessionGrouping.build(entries, collapsed = emptySet(), sortByRecency = true).aliases(),
        )
    }

    @Test
    fun recencyAlsoOrdersTheAttentionSection() {
        // "Needs you" is the section read under time pressure, so the newest
        // prompt belongs at its top too.
        val entries = listOf(
            activeEntry("kontexta", "old-prompt", 1_000).copy(needsAttention = true),
            activeEntry("kontexta", "new-prompt", 9_000).copy(needsAttention = true),
            activeEntry("kontexta", "quiet", 5_000),
        )
        val rows = SessionGrouping.build(entries, collapsed = emptySet(), sortByRecency = true)
        assertEquals(listOf("new-prompt", "old-prompt"), rows.aliases().take(2))
    }

    // ---- grouping shape ----------------------------------------------------

    @Test
    fun foldersWithSeveralSessionsGetAHeaderAndSingletonsDoNot() {
        val rows = SessionGrouping.build(fleet(), collapsed = emptySet())
        assertEquals(listOf("backendV2", "kontexta"), rows.headers().map { it.label })
        // The singletons are still there, just without a header of their own.
        assertTrue(rows.items().any { it.entry.folderKey == "actions" })
        assertTrue(rows.items().any { it.entry.folderKey == "iam-notbroke" })
    }

    /**
     * Groups first, then the loose ones under their own header. They used to be
     * interleaved alphabetically, which reads better but makes the sticky
     * header lie: a pinned "backendV2" would sit above an unrelated
     * "iam-notbroke" row, claiming it. Every section owns a header now.
     */
    @Test
    fun groupsComeFirstAndLooseSessionsGetTheirOwnSection() {
        val rows = SessionGrouping.build(fleet(), collapsed = emptySet())
        val shape = rows.map {
            when (it) {
                is SessionGrouping.Row.FolderHeader -> "H:" + it.label.lowercase()
                is SessionGrouping.Row.OtherHeader -> "OTHER"
                is SessionGrouping.Row.Item -> if (it.inGroup) "  in" else "  loose"
                is SessionGrouping.Row.AttentionHeader -> "ATTN"
                is SessionGrouping.Row.PriorityHeader -> "PRIO"
            }
        }
        assertEquals(
            listOf("H:backendv2", "  in", "  in", "H:kontexta", "  in", "  in", "  in",
                   "OTHER", "  loose", "  loose"),
            shape,
        )
    }

    /** Rows under a header show the alias alone — that is the width win. */
    @Test
    fun groupedRowsAreMarkedSoTheyCanDropTheFolderPrefix() {
        val rows = SessionGrouping.build(fleet(), collapsed = emptySet())
        val grouped = rows.items().filter { it.inGroup }.map { it.entry.folderKey }.distinct()
        assertEquals(listOf("backendv2", "kontexta"), grouped.sorted())
        assertTrue(rows.items().filterNot { it.inGroup }.all { it.entry.folderKey in setOf("actions", "iam-notbroke") })
    }

    @Test
    fun sessionsAreOrderedByFolderThenAlias() {
        val rows = SessionGrouping.build(fleet(), collapsed = emptySet())
        val kontexta = rows.items().filter { it.entry.folderKey == "kontexta" }.map { it.entry.alias }
        assertEquals(listOf("citace63", "deploy", "migrace"), kontexta)
    }

    /**
     * With no groups there is nothing for an "Other" header to distinguish the
     * loose sessions FROM, and no folder header can pin above them and
     * mislabel them — so it would just be two header rows for one session.
     */
    @Test
    fun looseSessionsGetNoHeaderWhenThereAreNoGroupsAtAll() {
        val rows = SessionGrouping.build(
            listOf(entry("actions", ""), entry("iam-notbroke", "")),
            collapsed = emptySet(),
        )
        assertTrue(rows.filterIsInstance<SessionGrouping.Row.OtherHeader>().isEmpty())
        assertEquals(2, rows.items().size)
    }

/**
     * The case the first version of the guard missed: no folder groups at all,
     * but an approval prompt. Without a header the loose sessions render inside
     * "Needs attention" with nothing between them and it, so the section never
     * ends and claims sessions that are not waiting for anything.
     */
    @Test
    fun looseSessionsGetTheirHeaderWhenAnAttentionSectionIsAboveThem() {
        val rows = SessionGrouping.build(
            listOf(entry("a", "calm"), entry("b", "waiting", attention = true)),
            collapsed = emptySet(),
        )
        val shape = rows.map {
            when (it) {
                is SessionGrouping.Row.AttentionHeader -> "ATTN"
                is SessionGrouping.Row.OtherHeader -> "OTHER"
                is SessionGrouping.Row.FolderHeader -> "H"
                is SessionGrouping.Row.Item -> "  " + it.entry.alias
                is SessionGrouping.Row.PriorityHeader -> "PRIO"
            }
        }
        assertEquals(listOf("ATTN", "  waiting", "OTHER", "  calm"), shape)
    }

        // ---- collapsing: what must survive it -----------------------------------

    @Test
    fun collapsingAFolderHidesItsRowsButKeepsTheHeaderAndTheCount() {
        val key = SessionGrouping.groupKey("srv", "kontexta")
        val rows = SessionGrouping.build(fleet(), collapsed = setOf(key))
        val header = rows.headers().single { it.label == "kontexta" }
        assertTrue(header.collapsed)
        assertEquals(3, header.total, "the count must still tell the truth when collapsed")
        assertTrue(rows.items().none { it.entry.folderKey == "kontexta" })
        // Other folders are untouched.
        assertEquals(2, rows.items().count { it.entry.folderKey == "backendv2" })
    }

    /**
     * THE rule that makes collapsing safe: a session waiting for input is
     * hoisted out of its folder, so collapsing can never swallow it.
     */
    @Test
    fun aSessionNeedingAttentionIsHoistedOutOfACollapsedFolder() {
        val entries = fleet() + entry("kontexta", "waiting", attention = true)
        val key = SessionGrouping.groupKey("srv", "kontexta")
        val rows = SessionGrouping.build(entries, collapsed = setOf(key))

        assertEquals(1, rows.filterIsInstance<SessionGrouping.Row.AttentionHeader>().single().count)
        val hoisted = rows.items().first()
        assertTrue(hoisted.entry.needsAttention)
        assertEquals("waiting", hoisted.entry.alias)
        assertTrue(!hoisted.inGroup, "a hoisted row is not under a folder header")
    }

    /** The count includes hoisted sessions, so the header never under-reports. */
    @Test
    fun aFolderHeaderCountsTheSessionsHoistedOutOfIt() {
        val entries = fleet() + entry("kontexta", "waiting", attention = true)
        val rows = SessionGrouping.build(entries, collapsed = emptySet())
        val header = rows.headers().single { it.label == "kontexta" }
        assertEquals(4, header.total)
        assertEquals(1, header.hoisted)
    }

    /** A folder whose only session was hoisted must not vanish silently. */
    @Test
    fun aFolderLeftEmptyByHoistingStillReportsItsSessions() {
        val entries = listOf(
            entry("solo", "a", attention = true),
            entry("solo", "b", attention = true),
            entry("other", "x"),
            entry("other", "y"),
        )
        val rows = SessionGrouping.build(entries, collapsed = emptySet())
        assertEquals(2, rows.filterIsInstance<SessionGrouping.Row.AttentionHeader>().single().count)
        assertEquals(listOf("other"), rows.headers().map { it.label })
        assertTrue(rows.items().count { it.entry.folderKey == "solo" } == 2, "hoisted, not lost")
    }

    /** The list must never hide the session that is on screen. */
    @Test
    fun theActiveSessionStaysVisibleInsideACollapsedFolder() {
        val entries = fleet() + entry("kontexta", "onscreen", active = true)
        val key = SessionGrouping.groupKey("srv", "kontexta")
        val rows = SessionGrouping.build(entries, collapsed = setOf(key))
        val shown = rows.items().filter { it.entry.folderKey == "kontexta" }
        assertEquals(listOf("onscreen"), shown.map { it.entry.alias })
    }

    @Test
    fun nothingIsCollapsedUnlessAskedFor() {
        val rows = SessionGrouping.build(fleet(), collapsed = emptySet())
        assertTrue(rows.headers().none { it.collapsed })
        assertEquals(fleet().size, rows.items().size, "first run shows everything, as before")
    }

    // ---- filtering ----------------------------------------------------------

    @Test
    fun aQueryMatchesAnythingInTheSearchText() {
        assertEquals(listOf("citace63"), SessionGrouping.build(fleet(), emptySet(), "cita").aliases())
        assertEquals(
            listOf("citace63", "deploy", "migrace"),
            SessionGrouping.build(fleet(), emptySet(), "kontexta").aliases(),
        )
    }

    /**
     * While searching, a collapsed folder must not hide a match — "it matched
     * but I hid it" is never the answer someone typing a filter wants.
     */
    @Test
    fun aQueryIgnoresCollapsedStateAndHoisting() {
        val entries = fleet() + entry("kontexta", "waiting", attention = true)
        val key = SessionGrouping.groupKey("srv", "kontexta")
        val rows = SessionGrouping.build(entries, collapsed = setOf(key), query = "kontexta")
        assertEquals(listOf("citace63", "deploy", "migrace", "waiting"), rows.aliases())
        assertTrue(rows.headers().isEmpty(), "a filtered view is flat")
        assertTrue(rows.filterIsInstance<SessionGrouping.Row.AttentionHeader>().isEmpty())
    }

    /**
     * A caller that filtered the entries itself asks for the flat view without
     * this model filtering a second time on a narrower field set — that
     * mismatch produced an empty panel with no "no matches" message.
     */
    @Test
    fun flatShowsEveryEntryUngroupedWithoutFilteringAgain() {
        val rows = SessionGrouping.build(fleet(), collapsed = emptySet(), flat = true)
        assertEquals(fleet().size, rows.items().size)
        assertTrue(rows.headers().isEmpty())
        assertTrue(rows.items().none { it.inGroup })
    }

    /** A collapsed folder must not hide anything in the flat view either. */
    @Test
    fun flatIgnoresCollapsedFolders() {
        val key = SessionGrouping.groupKey("srv", "kontexta")
        val rows = SessionGrouping.build(fleet(), collapsed = setOf(key), flat = true)
        assertEquals(3, rows.items().count { it.entry.folderKey == "kontexta" })
    }

    @Test
    fun aQueryThatMatchesNothingProducesNoRows() {
        assertTrue(SessionGrouping.build(fleet(), emptySet(), "zzz").isEmpty())
    }

    @Test
    fun theQueryIsCaseInsensitiveAndTrimmed() {
        assertEquals(listOf("DB PROD", "fff"), SessionGrouping.build(fleet(), emptySet(), "  BACKENDV2 ").aliases())
    }

    // ---- persistence hygiene ------------------------------------------------

    @Test
    fun groupKeysAreScopedPerServerSoTwoServersDoNotShareCollapseState() {
        val entries = listOf(
            entry("shared", "a", server = "one"), entry("shared", "b", server = "one"),
            entry("shared", "c", server = "two"), entry("shared", "d", server = "two"),
        )
        val rows = SessionGrouping.build(entries, collapsed = setOf(SessionGrouping.groupKey("one", "shared")))
        val headers = rows.headers()
        assertEquals(2, headers.size)
        assertEquals(1, headers.count { it.collapsed })
    }

    // ---- priority (davka-fav B1) -------------------------------------------

    private fun List<SessionGrouping.Row>.shape(): List<String> = map { r ->
        when (r) {
            is SessionGrouping.Row.AttentionHeader -> "ATTENTION ${r.count}"
            is SessionGrouping.Row.PriorityHeader -> "PRIORITY ${r.count}"
            is SessionGrouping.Row.OtherHeader -> "OTHER ${r.count}"
            is SessionGrouping.Row.FolderHeader -> "FOLDER ${r.label} ${r.total}/${r.hoisted}"
            is SessionGrouping.Row.Item -> "  ${r.entry.alias.ifBlank { r.entry.folderLabel }}"
        }
    }

    @Test
    fun priorityRowsSitBetweenAttentionAndFolders() {
        val rows = SessionGrouping.build(
            listOf(
                entry("kontexta", "deploy", priority = true),
                entry("kontexta", "citace63", attention = true),
                entry("kontexta", "migrace"),
                entry("backendV2", "fff"),
                entry("backendV2", "DB PROD", priority = true),
                entry("actions", ""),
            ),
            collapsed = emptySet(),
        )
        assertEquals(
            listOf(
                "ATTENTION 1", "  citace63",
                "PRIORITY 2", "  DB PROD", "  deploy",
                "FOLDER backendV2 2/1", "  fff",
                "FOLDER kontexta 3/2", "  migrace",
                "OTHER 1", "  actions",
            ),
            rows.shape(),
        )
    }

    @Test
    fun attentionAndPriorityAppearsOnceInAttention() {
        val rows = SessionGrouping.build(
            listOf(entry("kontexta", "deploy", attention = true, priority = true), entry("kontexta", "migrace")),
            collapsed = emptySet(),
        )
        assertEquals(listOf("ATTENTION 1", "  deploy", "FOLDER kontexta 2/1", "  migrace"), rows.shape())
    }

    @Test
    fun folderHeaderCountsPriorityAsHoisted() {
        val rows = SessionGrouping.build(
            listOf(entry("kontexta", "a", priority = true), entry("kontexta", "b", priority = true), entry("kontexta", "c")),
            collapsed = setOf(SessionGrouping.groupKey("srv", "kontexta")),
        )
        val header = rows.headers().single()
        assertEquals(3, header.total)
        assertEquals(2, header.hoisted, "both priority rows are counted as hoisted out of the folder")
        // collapsed: the folder hides its rest, the priority rows stay visible above it
        assertEquals(listOf("PRIORITY 2", "  a", "  b", "FOLDER kontexta 3/2"), rows.shape())
    }

    @Test
    fun flatViewHasNoPrioritySection() {
        val entries = listOf(entry("kontexta", "a", priority = true), entry("kontexta", "b"))
        assertTrue(SessionGrouping.build(entries, emptySet(), flat = true).none { it is SessionGrouping.Row.PriorityHeader })
        val q = SessionGrouping.build(entries, emptySet(), query = "kontexta")
        assertTrue(q.none { it is SessionGrouping.Row.PriorityHeader })
        assertEquals(listOf("a", "b"), q.aliases())
    }

    @Test
    fun noEntryIsRenderedTwice() {
        // every combination of attention × priority × collapsed × active, in folders of several and of one
        val combos = buildList {
            var i = 0
            for (att in listOf(false, true)) for (prio in listOf(false, true)) for (act in listOf(false, true)) {
                add(entry(if (i % 3 == 0) "solo$i" else "shared", "s$i", attention = att, active = act, priority = prio))
                i++
            }
        }
        for (collapsed in listOf(emptySet(), setOf(SessionGrouping.groupKey("srv", "shared")))) {
            val rows = SessionGrouping.build(combos, collapsed)
            val ids = rows.items().map { it.entry.id }
            assertEquals(ids.toSet().size, ids.size, "a row twice: $ids")
            // nothing that must stay visible is lost: attention, priority and the active row always render
            val mustShow = combos.filter { it.needsAttention || it.priority || it.isActive }.map { it.id }.toSet()
            assertTrue(ids.containsAll(mustShow), "missing ${mustShow - ids.toSet()}")
            if (collapsed.isEmpty()) assertEquals(combos.map { it.id }.toSet(), ids.toSet())
        }
    }

    @Test
    fun emptyPrioritiesGiveTodaysRows() {
        // the regression guard: with nothing marked the rows are exactly what they were before priorities existed
        val rows = SessionGrouping.build(fleet(), collapsed = emptySet())
        assertEquals(
            listOf(
                "FOLDER backendV2 2/0", "  DB PROD", "  fff",
                "FOLDER kontexta 3/0", "  citace63", "  deploy", "  migrace",
                "OTHER 2", "  actions", "  iam-notbroke",
            ),
            rows.shape(),
        )
        val withAttention = fleet().map { if (it.alias == "fff") it.copy(needsAttention = true) else it }
        assertEquals(
            listOf(
                "ATTENTION 1", "  fff",
                "FOLDER backendV2 2/1", "  DB PROD",
                "FOLDER kontexta 3/0", "  citace63", "  deploy", "  migrace",
                "OTHER 2", "  actions", "  iam-notbroke",
            ),
            SessionGrouping.build(withAttention, collapsed = emptySet()).shape(),
        )
    }
}
