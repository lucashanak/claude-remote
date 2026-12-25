package com.clauderemote.connection

import com.clauderemote.storage.KeyValueStore
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Manages SSH key pairs: generation, storage, listing, import/export.
 * Keys are stored in PlatformPreferences as JSON.
 */
class SshKeyManager(private val prefs: KeyValueStore) {

    @Serializable
    data class ManagedKey(
        val id: String,
        val name: String,
        val type: String, // "rsa", "ed25519"
        val privateKey: String, // PEM format
        val publicKey: String,
        val fingerprint: String,
        val createdAt: Long = System.currentTimeMillis()
    )

    // coerceInputValues: same forward-compat guard as ServerStorage/SessionStorage
    // — ignoreUnknownKeys doesn't cover an unknown enum value, which would
    // otherwise make the whole managed-keys list fail to decode. ManagedKey has
    // no enum fields today, but this keeps the persisted-keys blob consistent
    // with the other stores and safe if one is added later.
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; prettyPrint = false }

    fun loadKeys(): List<ManagedKey> {
        val raw = prefs.getString("managed_ssh_keys", "")
        if (raw.isBlank()) return emptyList()
        return try {
            json.decodeFromString<List<ManagedKey>>(raw)
        } catch (e: Exception) {
            FileLogger.error(TAG, "Failed to load keys", e)
            emptyList()
        }
    }

    private fun saveKeys(keys: List<ManagedKey>) {
        prefs.putString("managed_ssh_keys", json.encodeToString(keys))
    }

    /**
     * Generate a new SSH key pair.
     * @param name Display name for the key
     * @param type only "rsa": this JSch cannot write an ED25519 private key (writePrivateKey throws). Stored keys of
     *   other types are still read.
     * @param bits Key size, typically 4096 (takes seconds: never on the UI thread)
     * A failure stores nothing.
     */
    fun generateKey(name: String, type: String = "rsa", bits: Int = 4096): Result<ManagedKey> = runCatching {
        require(type.lowercase() == "rsa") { "Only RSA keys can be generated here, not ${type.uppercase()}." }
        val kpair = KeyPair.genKeyPair(JSch(), KeyPair.RSA, bits)

        val privStream = java.io.ByteArrayOutputStream()
        kpair.writePrivateKey(privStream)
        val privKey = privStream.toString("UTF-8")

        val pubStream = java.io.ByteArrayOutputStream()
        kpair.writePublicKey(pubStream, name)
        val pubKey = pubStream.toString("UTF-8")

        val fingerprint = kpair.fingerPrint
        kpair.dispose()

        val id = java.util.UUID.randomUUID().toString()
        val key = ManagedKey(
            id = id,
            name = name,
            type = type.lowercase(),
            privateKey = privKey,
            publicKey = pubKey,
            fingerprint = fingerprint
        )

        val keys = loadKeys() + key
        saveKeys(keys)
        FileLogger.log(TAG, "Generated $type key: $name ($fingerprint)")
        key
    }.onFailure { FileLogger.error(TAG, "Key generation failed: ${it.message}", it) }

    fun importKey(name: String, privateKeyPem: String): ManagedKey? {
        return try {
            val jsch = JSch()
            jsch.addIdentity("import", privateKeyPem.toByteArray(), null, null)

            val id = java.util.UUID.randomUUID().toString()
            val key = ManagedKey(
                id = id,
                name = name,
                type = "imported",
                privateKey = privateKeyPem,
                publicKey = "(imported)",
                fingerprint = "(imported)"
            )

            val keys = loadKeys() + key
            saveKeys(keys)
            FileLogger.log(TAG, "Imported key: $name")
            key
        } catch (e: Exception) {
            FileLogger.error(TAG, "Import failed", e)
            null
        }
    }

    fun deleteKey(keyId: String) {
        val keys = loadKeys().filter { it.id != keyId }
        saveKeys(keys)
    }

    fun getKey(keyId: String): ManagedKey? = loadKeys().find { it.id == keyId }

    companion object {
        private const val TAG = "SshKeyManager"
    }
}
