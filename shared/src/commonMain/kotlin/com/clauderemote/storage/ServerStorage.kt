package com.clauderemote.storage

import com.clauderemote.connection.HostKeyPins
import com.clauderemote.model.SshServer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class ServerStorage(internal val prefs: KeyValueStore) {

    /** Saved SSH host keys, one per server. */
    val hostKeys = HostKeyPins(prefs)

    init {
        HostKeyPins.bind(prefs)
    }

    // coerceInputValues: ignoreUnknownKeys only covers unknown KEYS. An unknown
    // ENUM VALUE (e.g. a `transport` written by a newer app build) would still
    // make decodeFromString throw for the WHOLE list, wiping every saved
    // server. With this on, an unrecognized enum constant (or `null` for a
    // non-nullable field) falls back to that property's declared default
    // instead of aborting the decode.
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; prettyPrint = false }

    fun loadServers(): List<SshServer> {
        val raw = prefs.getString(KEY_SERVERS, "[]")
        return try {
            // An older import could store an entry twice: two of one id crash the launcher's list, and an edit or a
            // delete reached only one or both of them. The first one wins, as it does in [updateServer].
            json.decodeFromString<List<SshServer>>(raw).distinctBy { it.id }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveServers(servers: List<SshServer>) {
        prefs.putString(KEY_SERVERS, json.encodeToString(servers))
    }

    fun addServer(server: SshServer) {
        val servers = loadServers().toMutableList()
        servers.add(server)
        saveServers(servers)
    }

    /**
     * Merge servers from an exported JSON list. A server this device already has (same id, also twice in the file) is
     * skipped and never overwritten; one without an id gets a new one.
     * Decoding uses the same lenient [json] as everything else here, so an
     * export from a different app build survives an enum value this one
     * doesn't know. Throws on text that isn't a server list at all, so the
     * platform importers can tell the user instead of failing silently.
     */
    fun importServers(text: String): ImportResult {
        val imported = json.decodeFromString<List<SshServer>>(text)
        val servers = loadServers().toMutableList()
        val ids = servers.mapTo(HashSet()) { it.id }
        var added = 0
        for (server in imported) {
            val entry = if (server.id.isBlank()) server.copy(id = newServerId()) else server
            if (ids.add(entry.id)) { servers += entry; added++ }
        }
        if (added > 0) saveServers(servers)
        return ImportResult(added, skipped = imported.size - added)
    }

    data class ImportResult(val added: Int, val skipped: Int) {
        val message: String get() = "Imported $added servers" + if (skipped > 0) ", $skipped already here" else ""
    }

    fun updateServer(server: SshServer) {
        val servers = loadServers().toMutableList()
        val index = servers.indexOfFirst { it.id == server.id }
        if (index >= 0) {
            servers[index] = server
            saveServers(servers)
            hostKeys.serverEdited(server.id, "${server.host}:${server.port}")
        }
    }

    fun deleteServer(id: String) {
        val servers = loadServers().filter { it.id != id }
        saveServers(servers)
        hostKeys.serverDeleted(id)
    }

    fun getServer(id: String): SshServer? = loadServers().find { it.id == id }

    companion object {
        private const val KEY_SERVERS = "ssh_servers"

        fun newServerId(): String = kotlin.random.Random.nextBytes(16).joinToString("") { "%02x".format(it) }
    }
}
