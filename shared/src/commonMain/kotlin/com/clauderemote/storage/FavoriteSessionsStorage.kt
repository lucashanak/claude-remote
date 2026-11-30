package com.clauderemote.storage

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * This device's copy of the priority sessions (★) per server: what the server's `~/.claude-remote/favorites` said
 * last, so the marks show at once on a cold start and while the server is out of reach. The server file is the truth;
 * this copy is only replaced by what it answered (FavoriteSessionsStore). ONE JSON blob under one key
 * (`{"<serverId>": ["<tmux name>", …]}`), the same way [FolderPolicyStorage] keeps its rules.
 */
class FavoriteSessionsStorage(private val prefs: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): Map<String, Set<String>> {
        val raw = prefs.getString(KEY, "")
        if (raw.isBlank()) return emptyMap()
        return try {
            json.decodeFromString<Map<String, List<String>>>(raw).mapValues { it.value.toSet() }
        } catch (_: Exception) {
            // a copy that does not read is no reason to break the lists: the next reconcile round brings the truth
            emptyMap()
        }
    }

    fun save(favorites: Map<String, Set<String>>) {
        prefs.putString(KEY, json.encodeToString(favorites.filterValues { it.isNotEmpty() }.mapValues { it.value.sorted() }))
    }

    private companion object {
        const val KEY = "priority_sessions"
    }
}
