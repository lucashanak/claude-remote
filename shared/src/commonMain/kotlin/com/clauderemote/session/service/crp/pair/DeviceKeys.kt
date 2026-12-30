package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.carrier.DeviceIdentity
import com.clauderemote.session.service.crp.carrier.KeyPin
import com.clauderemote.session.service.crp.carrier.deviceCertificate
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.X509Certificate

/** Why the key of this device cannot be used. A word only: no path, no text of an exception. */
internal enum class KeyFail(
    /** It may work the next time; the key behind it may be sound, so no other one is made in its place. */
    val passing: Boolean = false,
) { NOT_A_FILE, OWNER, RIGHTS, CONTENT, IO(true), KEYSTORE(true) }

/** What this device has for a key. No state carries an exception, and none prints the key. */
internal sealed interface DeviceKeyState {
    /** A key that has just signed; [pin] is public, it is what the server lists. */
    class Ready(val identity: DeviceIdentity, val pin: String) : DeviceKeyState {
        override fun toString() = "Ready(pin=${pin.take(16)})"
    }

    /** There is no key: this device is not paired with anyone. */
    data object Missing : DeviceKeyState

    /** This system can hold no such key (Android before 10, a file system without rights): SSH only. */
    data object Unsupported : DeviceKeyState

    /** There may be a key, but it cannot be used. It is never replaced by itself: only [DeviceKeys.replace]. */
    data class Failed(val why: KeyFail) : DeviceKeyState
}

/**
 * The one key of this device, the same for every server. [read] never makes one: a key comes to be only in [create] and
 * [replace], and only pairing calls those. There is no software fallback: what cannot be read is a [DeviceKeyState.Failed].
 * All calls block (file, keystore): never on the main thread. Only [DeviceKeyState.Ready] may be kept in memory, never a
 * failure: it may pass, and what was kept would hold until the app is started again.
 */
internal interface DeviceKeys {
    fun read(): DeviceKeyState

    /** The key that is there, or a new one when there is NONE. A key that cannot be read stays and is reported. */
    fun create(): DeviceKeyState

    /**
     * A new key in place of the old one, which ends every pairing of this device: only after the user agreed. Never over
     * a failure that may pass ([KeyFail.passing]): the old key may be sound.
     */
    fun replace(): DeviceKeyState
}

/** [key] as an identity, or null when the two halves do not belong together or the key is not ECDSA P-256. */
internal fun readyKey(key: PrivateKey, public: PublicKey): DeviceKeyState.Ready? {
    val pin = KeyPin.of(public) ?: return null
    val cert = deviceCertificate(key, public)
    try {
        cert.verify(public)
    } catch (_: Exception) {
        return null
    }
    val identity = object : DeviceIdentity {
        override val key: PrivateKey = key
        override val cert: X509Certificate = cert
        override fun toString() = "DeviceIdentity"
    }
    return DeviceKeyState.Ready(identity, pin)
}

/** The few calls of the Android Keystore that [KeystoreDeviceKeys] needs; any of them may throw anything. */
internal interface KeystorePort {
    class Pair(val key: PrivateKey, val public: PublicKey)

    /** Null = no entry of that name. An entry that cannot be read throws. */
    fun load(alias: String): Pair?

    /** A new EC P-256 signing key allowed for exactly [digests]; it takes the place of an entry of that name. */
    fun generate(alias: String, digests: List<String>)
}

/** [DeviceKeys] over the Android Keystore; the key never leaves it. */
internal class KeystoreDeviceKeys(private val port: KeystorePort, private val api: Int) : DeviceKeys {
    override fun read(): DeviceKeyState = guarded { load() ?: DeviceKeyState.Missing }

    override fun create(): DeviceKeyState = guarded { load() ?: generate() }

    override fun replace(): DeviceKeyState = guarded { load(); generate() }

    private fun load(): DeviceKeyState? {
        val pair = port.load(ALIAS) ?: return null
        val made = readyKey(pair.key, pair.public) ?: return DeviceKeyState.Failed(KeyFail.CONTENT)
        // what TLS will ask of it: a signature over a digest made elsewhere
        Signature.getInstance("NONEwithECDSA").run { initSign(pair.key); update(ByteArray(32)); sign() }
        return made
    }

    private fun generate(): DeviceKeyState {
        port.generate(ALIAS, DIGESTS)
        return load() ?: DeviceKeyState.Failed(KeyFail.KEYSTORE)
    }

    private fun guarded(body: () -> DeviceKeyState): DeviceKeyState = synchronized(LOCK) {
        if (api < MIN_API) return DeviceKeyState.Unsupported
        try {
            body()
        } catch (_: Exception) {
            DeviceKeyState.Failed(KeyFail.KEYSTORE)
        }
    }

    companion object {
        const val ALIAS = "claude-remote-net-device"

        /** Android 10: the first one whose TLS speaks 1.3. */
        const val MIN_API = 29

        /**
         * `KeyProperties.DIGEST_NONE` and `DIGEST_SHA256`. Conscrypt hashes by itself and asks the key only for
         * `NONEwithECDSA`; the device certificate is signed with SHA-256.
         */
        val DIGESTS = listOf("NONE", "SHA-256")

        private val LOCK = Any()

        /** On Android 10 Conscrypt cannot run over the WebSocket's stand-in socket; plain TCP is not affected. */
        fun webSocketSupported(api: Int): Boolean = api >= 30
    }
}
