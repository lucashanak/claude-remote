package com.clauderemote.storage

import com.clauderemote.model.FolderPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests for [FolderPolicyStorage] over a [FakeKeyValueStore]. Beyond plain
 * round-tripping, the composite key (serverId + folder) and the "empty policy
 * removes the row" rule are the parts most likely to regress silently.
 */
class FolderPolicyStorageTest {

    private fun storage(): Pair<FolderPolicyStorage, FakeKeyValueStore> {
        val store = FakeKeyValueStore()
        return FolderPolicyStorage(store) to store
    }

    @Test
    fun get_unsetFolder_returnsEmptyPolicy() {
        val (storage, _) = storage()
        assertEquals(FolderPolicy(), storage.get("server1", "/repo"))
    }

    @Test
    fun setAndGet_roundTrips() {
        val (storage, _) = storage()
        val policy = FolderPolicy(defaultAccountSlug = "work", allowedAccountSlugs = setOf("work", "personal"))
        storage.set("server1", "/repo", policy)
        assertEquals(policy, storage.get("server1", "/repo"))
    }

    @Test
    fun setAndGet_survivesFreshInstanceOverSameStore() {
        // Must actually be persisted in the backing store, not just cached in memory.
        val store = FakeKeyValueStore()
        val policy = FolderPolicy(defaultAccountSlug = "work")
        FolderPolicyStorage(store).set("server1", "/repo", policy)
        assertEquals(policy, FolderPolicyStorage(store).get("server1", "/repo"))
    }

    @Test
    fun trailingSlash_isNormalized() {
        val (storage, _) = storage()
        val policy = FolderPolicy(defaultAccountSlug = "work")
        storage.set("server1", "/repo/", policy)
        assertEquals(policy, storage.get("server1", "/repo"))
        assertEquals(policy, storage.get("server1", "/repo/"))
    }

    @Test
    fun trailingSlash_setWithoutSlashIsReadableWithSlash() {
        val (storage, _) = storage()
        val policy = FolderPolicy(defaultAccountSlug = "work")
        storage.set("server1", "/repo", policy)
        assertEquals(policy, storage.get("server1", "/repo/"))
    }

    @Test
    fun rootFolder_singleSlash_isNotMangledToEmpty() {
        // normalize("/") must not collapse to "" (which would collide with an
        // empty-string folder key); it stays "/".
        val (storage, _) = storage()
        val policy = FolderPolicy(defaultAccountSlug = "work")
        storage.set("server1", "/", policy)
        assertEquals(policy, storage.get("server1", "/"))
    }

    @Test
    fun sameFolder_differentServers_doNotBleedIntoEachOther() {
        val (storage, _) = storage()
        val policyA = FolderPolicy(defaultAccountSlug = "work")
        val policyB = FolderPolicy(defaultAccountSlug = "personal")
        storage.set("serverA", "/repo", policyA)
        storage.set("serverB", "/repo", policyB)
        assertEquals(policyA, storage.get("serverA", "/repo"))
        assertEquals(policyB, storage.get("serverB", "/repo"))
    }

    @Test
    fun clear_removesEntry() {
        val (storage, _) = storage()
        storage.set("server1", "/repo", FolderPolicy(defaultAccountSlug = "work"))
        storage.clear("server1", "/repo")
        assertEquals(FolderPolicy(), storage.get("server1", "/repo"))
    }

    @Test
    fun clear_onUnsetFolder_isNoOp() {
        val (storage, _) = storage()
        // Must not throw, and must not fabricate an entry.
        storage.clear("server1", "/repo")
        assertEquals(FolderPolicy(), storage.get("server1", "/repo"))
        assertTrue(storage.forServer("server1").isEmpty())
    }

    @Test
    fun settingEmptyPolicy_removesRowRatherThanPersistingIt() {
        val (storage, _) = storage()
        storage.set("server1", "/repo", FolderPolicy(defaultAccountSlug = "work"))
        storage.set("server1", "/repo", FolderPolicy())
        assertEquals(emptyMap(), storage.forServer("server1"))
    }

    @Test
    fun corruptStoredBlob_degradesToEmptyInsteadOfThrowing() {
        val store = FakeKeyValueStore(mapOf("folder_policies" to "{not valid json"))
        val storage = FolderPolicyStorage(store)
        assertEquals(FolderPolicy(), storage.get("server1", "/repo"))
        assertEquals(emptyMap(), storage.forServer("server1"))
    }

    @Test
    fun forServer_returnsOnlyThatServersFolders() {
        val (storage, _) = storage()
        val policyA1 = FolderPolicy(defaultAccountSlug = "work")
        val policyA2 = FolderPolicy(allowedAccountSlugs = setOf("personal"))
        val policyB1 = FolderPolicy(defaultAccountSlug = "other")
        storage.set("serverA", "/repo1", policyA1)
        storage.set("serverA", "/repo2", policyA2)
        storage.set("serverB", "/repo1", policyB1)

        val forA = storage.forServer("serverA")
        assertEquals(2, forA.size)
        assertEquals(policyA1, forA["/repo1"])
        assertEquals(policyA2, forA["/repo2"])
    }

    @Test
    fun forServer_unknownServer_returnsEmptyMap() {
        val (storage, _) = storage()
        storage.set("serverA", "/repo", FolderPolicy(defaultAccountSlug = "work"))
        assertTrue(storage.forServer("serverB").isEmpty())
    }

    // --- folder spellings (the `korvetta` key that never matched) ---

    private val home = "/home/user"
    private val korvetta = FolderPolicy(
        defaultAccountSlug = "libor-korvetta-xx",
        allowedAccountSlugs = setOf("libor-korvetta-xx"),
    )

    /** The dev box's real folder-policies.json, imported the way App.kt does. */
    private fun withServerFile(): FolderPolicyStorage {
        val (storage, _) = storage()
        storage.importFromServer(
            "dev",
            """{"korvetta":{"defaultAccountSlug":"libor-korvetta-xx","allowedAccountSlugs":["libor-korvetta-xx"]}}""",
        )
        return storage
    }

    @Test
    fun relativeServerKey_matchesEveryCallersSpelling() {
        val storage = withServerFile()
        // ConnectScreen / recentFolders, TmuxNameParser (attach), server manifest
        // restore and history resume, and a hand-typed trailing slash.
        for (folder in listOf("~/korvetta", "korvetta", "/home/user/korvetta", "/home/user/korvetta/", "~/korvetta/")) {
            assertEquals(korvetta, storage.get("dev", folder, home), folder)
        }
    }

    @Test
    fun withoutHome_relativeKeyStillMatchesTildeAndRelativeSpellings() {
        val storage = withServerFile()
        assertEquals(korvetta, storage.get("dev", "~/korvetta"))
        assertEquals(korvetta, storage.get("dev", "korvetta"))
        // Unknowable without home: absolute spelling falls back to no policy.
        assertEquals(FolderPolicy(), storage.get("dev", "/home/user/korvetta"))
    }

    @Test
    fun absoluteKey_matchesTildeAndRelativeSpellings() {
        val (storage, _) = storage()
        storage.importFromServer("dev", """{"/home/user/korvetta":{"defaultAccountSlug":"libor-korvetta-xx"}}""")
        for (folder in listOf("~/korvetta", "korvetta", "/home/user/korvetta")) {
            assertEquals("libor-korvetta-xx", storage.get("dev", folder, home).defaultAccountSlug, folder)
        }
    }

    @Test
    fun subfoldersInheritButSiblingCheckoutsDoNot() {
        val storage = withServerFile()
        assertEquals(korvetta, storage.get("dev", "/home/user/korvetta/web", home))
        assertEquals(korvetta, storage.get("dev", "~/korvetta/.claude/worktrees/fix", home))
        assertEquals(FolderPolicy(), storage.get("dev", "/home/user/korvetta-deploy", home))
        assertEquals(FolderPolicy(), storage.get("dev", "korvetta-h42", home))
        assertEquals(FolderPolicy(), storage.get("dev", "~", home))
    }

    @Test
    fun mostSpecificPolicyWins() {
        val storage = withServerFile()
        storage.set("dev", "~/korvetta/web", FolderPolicy(defaultAccountSlug = "other"), home)
        assertEquals("other", storage.get("dev", "/home/user/korvetta/web/src", home).defaultAccountSlug)
        assertEquals(korvetta, storage.get("dev", "/home/user/korvetta/api", home))
    }

    @Test
    fun homePolicy_doesNotGovernEveryProject() {
        val (storage, _) = storage()
        storage.set("dev", "~", FolderPolicy(defaultAccountSlug = "personal"), home)
        assertEquals("personal", storage.get("dev", "/home/user", home).defaultAccountSlug)
        assertEquals(FolderPolicy(), storage.get("dev", "~/korvetta", home))
    }

    @Test
    fun set_inAnotherSpelling_collapsesIntoTheCanonicalKey() {
        val storage = withServerFile()
        val updated = FolderPolicy(defaultAccountSlug = "libor-korvetta-xx")
        storage.set("dev", "/home/user/korvetta", updated, home)
        assertEquals(mapOf("~/korvetta" to updated), storage.forServer("dev"))
        assertEquals("""{"~/korvetta":{"defaultAccountSlug":"libor-korvetta-xx","allowedAccountSlugs":[]}}""",
            storage.exportForServer("dev"))
    }

    // --- review 2026-11-07: tmux-derived folders and tied spellings ---

    @Test
    fun aTmuxDerivedSegmentIsNotReadAsHomeRelative() {
        val (storage, _) = storage()
        storage.importFromServer("dev", """{"~/work/korvetta":{"defaultAccountSlug":"work"}}""")
        // a tab attached from `claude-dev-korvetta` carries only `korvetta`
        assertEquals("work", storage.get("dev", "korvetta", home).defaultAccountSlug, "the one folder ending in it")
        storage.importFromServer(
            "dev",
            """{"~/work/korvetta":{"defaultAccountSlug":"work"},"~/korvetta":{"defaultAccountSlug":"home"}}""",
        )
        assertEquals(FolderPolicy(), storage.get("dev", "korvetta", home), "two folders end in it: neither rule, rather than the wrong one")
        assertEquals("home", storage.get("dev", "~/korvetta", home).defaultAccountSlug, "a real path still resolves")
    }

    @Test
    fun aTmuxDerivedSegmentMatchesTheTmuxSpellingOfTheFolder() {
        val (storage, _) = storage()
        storage.importFromServer("dev", """{"~/nordlicht.plus":{"defaultAccountSlug":"np"}}""")
        assertEquals("np", storage.get("dev", "nordlicht_plus", home).defaultAccountSlug)
        assertEquals("np", storage.get("dev", "nordlicht.plus", home).defaultAccountSlug, "a segment not yet in tmux's spelling")
        // a folder whose `#` the session's name does not keep (TmuxNameParser.newName), and one from before that rule
        storage.importFromServer("dev", """{"~/C#Projects":{"defaultAccountSlug":"cs"}}""")
        assertEquals("cs", storage.get("dev", "C_Projects", home).defaultAccountSlug)
        assertEquals("cs", storage.get("dev", "C#Projects", home).defaultAccountSlug, "a stored older name")
    }

    @Test
    fun twoStoredSpellingsOfOneFolderResolveDeterministically() {
        val a = """"/home/user/korvetta":{"defaultAccountSlug":"abs"}"""
        val t = """"~/korvetta":{"defaultAccountSlug":"tilde"}"""
        for (blob in listOf("{$a,$t}", "{$t,$a}")) {
            val (storage, _) = storage()
            storage.importFromServer("dev", blob)
            assertEquals("tilde", storage.get("dev", "~/korvetta/web", home).defaultAccountSlug, blob)
            assertEquals(mapOf("~/korvetta" to FolderPolicy(defaultAccountSlug = "tilde")), storage.forServerCanonical("dev", home), blob)
        }
    }

    @Test
    fun set_newFolder_isStoredCanonically() {
        val (storage, _) = storage()
        storage.set("dev", "/home/user/hudebni-atlas/", FolderPolicy(defaultAccountSlug = "work"), home)
        assertEquals(setOf("~/hudebni-atlas"), storage.forServer("dev").keys)
    }

    @Test
    fun set_onlyTouchesTheSameFolder_notItsParentOrSiblings() {
        val storage = withServerFile()
        storage.set("dev", "~/korvetta-deploy", FolderPolicy(defaultAccountSlug = "work"), home)
        storage.set("dev", "~/korvetta/web", FolderPolicy(defaultAccountSlug = "web"), home)
        assertEquals(setOf("korvetta", "~/korvetta-deploy", "~/korvetta/web"), storage.forServer("dev").keys)
    }

    @Test
    fun clear_inAnotherSpelling_removesTheStoredKey() {
        val storage = withServerFile()
        storage.clear("dev", "~/korvetta/", home)
        assertTrue(storage.forServer("dev").isEmpty())
    }

    @Test
    fun clear_ofASubfolder_leavesTheParentPolicy() {
        val storage = withServerFile()
        storage.clear("dev", "~/korvetta/web", home)
        assertEquals(setOf("korvetta"), storage.forServer("dev").keys)
    }

    @Test
    fun set_emptyPolicy_inAnotherSpelling_removesTheRow() {
        val storage = withServerFile()
        storage.set("dev", "/home/user/korvetta", FolderPolicy(), home)
        assertTrue(storage.forServer("dev").isEmpty())
    }
}
