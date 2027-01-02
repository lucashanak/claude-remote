package com.clauderemote.session.service.crp.pair

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

/**
 * [DeviceKeys] of the desktop: [file], mode 0600, two PEM blocks - the private key (PKCS#8) and its public half, which the
 * JVM cannot compute from it. Written beside and renamed into place. A file of another owner, a link or wider rights are
 * a failure, never repaired in silence: somebody else may have read or planted the key.
 */
internal class FileDeviceKeys(
    private val file: Path,
    private val me: String = System.getProperty("user.name").orEmpty(),
) : DeviceKeys {
    override fun read(): DeviceKeyState = guarded { load() }

    override fun create(): DeviceKeyState = guarded { load().let { if (it == DeviceKeyState.Missing) write() else it } }

    override fun replace(): DeviceKeyState = guarded { load(); write() }

    private fun guarded(body: () -> DeviceKeyState): DeviceKeyState = synchronized(LOCK) {
        try {
            sweep()
            body()
        } catch (_: UnsupportedOperationException) {
            DeviceKeyState.Unsupported // no owner and rights to rely on (Windows)
        } catch (_: Exception) {
            DeviceKeyState.Failed(KeyFail.IO)
        }
    }

    /** A crash between writing and renaming leaves a private key behind. Young ones may be another process's, just written. */
    private fun sweep() {
        val dir = file.toAbsolutePath().parent
        if (!Files.isDirectory(dir)) return
        val old = Files.newDirectoryStream(dir) { it.fileName.toString().startsWith(".${file.fileName}.tmp.") }.use { it.toList() }
        for (tmp in old) try {
            val attrs = Files.readAttributes(tmp, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.isRegularFile && System.currentTimeMillis() - attrs.lastModifiedTime().toMillis() > SWEEP_AFTER_MS) Files.delete(tmp)
        } catch (_: java.io.IOException) {
            // gone meanwhile, or not ours to delete: no reason to refuse the key
        }
    }

    private fun load(): DeviceKeyState {
        val attrs = try {
            Files.readAttributes(file, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return DeviceKeyState.Missing
        }
        return when {
            !attrs.isRegularFile -> DeviceKeyState.Failed(KeyFail.NOT_A_FILE)
            attrs.owner().name != me -> DeviceKeyState.Failed(KeyFail.OWNER)
            attrs.permissions().any { it !in OWNER_ONLY } -> DeviceKeyState.Failed(KeyFail.RIGHTS)
            attrs.size() > MAX_BYTES -> DeviceKeyState.Failed(KeyFail.CONTENT)
            else -> parse(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.readBytes() }.toString(Charsets.US_ASCII))
                ?: DeviceKeyState.Failed(KeyFail.CONTENT)
        }
    }

    private fun parse(text: String): DeviceKeyState.Ready? = try {
        val factory = KeyFactory.getInstance("EC")
        readyKey(
            factory.generatePrivate(PKCS8EncodedKeySpec(unpem(PRIVATE, text)!!)),
            factory.generatePublic(X509EncodedKeySpec(unpem(PUBLIC, text)!!)),
        )
    } catch (_: Exception) {
        null
    }

    private fun write(): DeviceKeyState {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val text = pem(PRIVATE, pair.private.encoded) + pem(PUBLIC, pair.public.encoded)
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val tmp = dir.resolve(".${file.fileName}.tmp.${UUID.randomUUID()}")
        try {
            val mode = PosixFilePermissions.asFileAttribute(OWNER_ONLY)
            FileChannel.open(tmp, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), mode).use { out ->
                val bytes = ByteBuffer.wrap(text.toByteArray(Charsets.US_ASCII))
                while (bytes.hasRemaining()) out.write(bytes)
                out.force(true)
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
        return load() // what is on the disk counts, not what was meant to be
    }

    private fun pem(what: String, der: ByteArray) =
        "-----BEGIN $what-----\n" + Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(der) + "\n-----END $what-----\n"

    private fun unpem(what: String, text: String): ByteArray? =
        text.substringAfter("-----BEGIN $what-----\n", "").substringBefore("\n-----END $what-----\n", "")
            .takeIf { it.isNotEmpty() }?.let { Base64.getMimeDecoder().decode(it) }

    private companion object {
        const val PRIVATE = "PRIVATE KEY"
        const val PUBLIC = "PUBLIC KEY"
        const val MAX_BYTES = 4096L
        const val SWEEP_AFTER_MS = 60_000L
        val OWNER_ONLY = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        val LOCK = Any()
    }
}
