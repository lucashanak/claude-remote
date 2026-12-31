package com.clauderemote.session.service.crp.pair

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec

/** The key of this device in the Android Keystore. */
internal fun androidDeviceKeys(): DeviceKeys = KeystoreDeviceKeys(AndroidKeystorePort, Build.VERSION.SDK_INT)

private object AndroidKeystorePort : KeystorePort {
    private const val PROVIDER = "AndroidKeyStore"

    override fun load(alias: String): KeystorePort.Pair? {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        // not containsAlias: it may answer "no" where the keystore only failed for a moment; getKey throws then
        val key = store.getKey(alias, null) ?: return null
        if (key !is PrivateKey) error("no private key in the entry")
        val public = store.getCertificate(alias)?.publicKey ?: error("no public key in the entry")
        return KeystorePort.Pair(key, public)
    }

    /**
     * Not bound to the user's finger or to an unlocked screen: answers from the watch and from notifications come while
     * the phone is locked. No StrongBox: KeyMint promises it only for SHA-256, and TLS needs `NONE`.
     */
    override fun generate(alias: String, digests: List<String>) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(*digests.toTypedArray())
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run { initialize(spec); generateKeyPair() }
    }
}
