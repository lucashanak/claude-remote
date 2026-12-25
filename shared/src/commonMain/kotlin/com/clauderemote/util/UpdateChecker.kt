package com.clauderemote.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

data class PatchStep(
    val url: String,
    val size: Long,
    val from: String,
    val to: String
)

data class UpdateInfo(
    val version: String,
    val apkUrl: String,
    val apkSize: Long,
    val patchChain: List<PatchStep>,
    val apkSha256: String?,
    val dmgUrl: String = "",
    val dmgSize: Long = 0,
    // Linux release assets (Arch/Manjaro pacman pkg, Debian pkg, portable tarball).
    val pkgUrl: String = "",
    val pkgSize: Long = 0,
    val debUrl: String = "",
    val debSize: Long = 0,
    val tarGzUrl: String = "",
    val tarGzSize: Long = 0
) {
    val totalPatchSize: Long get() = patchChain.sumOf { it.size }
    val hasPatch: Boolean get() = patchChain.isNotEmpty()
}

/** What a check for updates found; [Failed] is not "nothing new". */
sealed interface UpdateCheck {
    data class Available(val info: UpdateInfo) : UpdateCheck
    data object UpToDate : UpdateCheck
    data class Failed(val reason: String) : UpdateCheck
}

object UpdateChecker {

    private const val REPO = "lucashanak/claude-remote"
    private const val MAX_PATCH_CHAIN = 10

    const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"

    enum class DesktopPlatform { MAC, WINDOWS, LINUX, OTHER }

    /** The running Android runtime is also "os.name == Linux"; callers must
     *  check [isAndroid] before trusting [desktopPlatform]. */
    val isAndroid: Boolean by lazy {
        try { Class.forName("android.os.Build"); true } catch (_: Throwable) { false }
    }

    fun desktopPlatform(): DesktopPlatform {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            os.contains("mac") -> DesktopPlatform.MAC
            os.contains("win") -> DesktopPlatform.WINDOWS
            os.contains("nux") || os.contains("nix") || os.contains("aix") -> DesktopPlatform.LINUX
            else -> DesktopPlatform.OTHER
        }
    }

    enum class LinuxPkg { PKG, DEB, TARGZ, NONE }

    // Distro probes are cached — the banner re-reads the pkg kind on every
    // recomposition and we don't want to fork `command -v` each time.
    private val hasPacman: Boolean by lazy {
        commandExists("pacman") || java.io.File("/etc/arch-release").exists()
    }
    private val hasDpkg: Boolean by lazy { commandExists("dpkg") }

    /**
     * Which Linux release asset to fetch/install, matched to the running distro:
     * pacman-based (Arch/Manjaro) → .pkg.tar.zst, dpkg-based (Debian/Ubuntu) → .deb,
     * otherwise the portable tarball. Falls back to whatever asset exists so a
     * release that only ships one of them still updates. Both the download step
     * and the install step call this so they always agree on the file kind.
     */
    fun linuxPkgKind(info: UpdateInfo): LinuxPkg {
        return when {
            hasPacman && info.pkgUrl.isNotBlank() -> LinuxPkg.PKG
            hasDpkg && info.debUrl.isNotBlank() -> LinuxPkg.DEB
            info.debUrl.isNotBlank() -> LinuxPkg.DEB
            info.pkgUrl.isNotBlank() -> LinuxPkg.PKG
            info.tarGzUrl.isNotBlank() -> LinuxPkg.TARGZ
            else -> LinuxPkg.NONE
        }
    }

    private fun commandExists(cmd: String): Boolean = try {
        ProcessBuilder("sh", "-c", "command -v $cmd").start().waitFor() == 0
    } catch (_: Exception) { false }

    /** The check at app start: only a newer version matters, null for everything else. */
    suspend fun checkUpdate(currentVersion: String): UpdateInfo? = (check(currentVersion) as? UpdateCheck.Available)?.info

    /** One check that says how it ended (the user's own "Check for update"). */
    suspend fun check(currentVersion: String): UpdateCheck = withContext(Dispatchers.IO) {
        try {
            val conn = (URL("https://api.github.com/repos/$REPO/releases?per_page=15")
                .openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "ClaudeRemote/$currentVersion")
                setRequestProperty("Accept", "application/vnd.github+json")
                connectTimeout = 10000
                readTimeout = 10000
            }
            val body = try {
                conn.inputStream.bufferedReader().readText()
            } finally {
                conn.disconnect()
            }
            parseReleases(body, currentVersion)
        } catch (e: Exception) {
            FileLogger.error("UpdateChecker", "Check failed", e)
            UpdateCheck.Failed(if (e is java.net.UnknownHostException) "server není dostupný" else e.message ?: e.javaClass.simpleName)
        }
    }

    /** GitHub's list of releases, newest first. */
    internal fun parseReleases(json: String, currentVersion: String): UpdateCheck {
        val releases = JSONArray(json)
        if (releases.length() == 0) return UpdateCheck.UpToDate

        val latest = releases.getJSONObject(0)
        val latestVer = latest.optString("tag_name", "").trimStart('v')

        if (latestVer.isBlank() || latestVer == currentVersion) return UpdateCheck.UpToDate
        if (!isNewer(latestVer, currentVersion)) return UpdateCheck.UpToDate
        val noFiles = UpdateCheck.Failed("v$latestVer zatím nemá soubory ke stažení")

        // Find assets in latest release
        var apkUrl = ""
        var apkSize = 0L
        var dmgUrl = ""
        var dmgSize = 0L
        var pkgUrl = ""
        var pkgSize = 0L
        var debUrl = ""
        var debSize = 0L
        var tarGzUrl = ""
        var tarGzSize = 0L
        val latestAssets = latest.optJSONArray("assets") ?: return noFiles
        for (i in 0 until latestAssets.length()) {
            val a = latestAssets.getJSONObject(i)
            val name = a.optString("name", "")
            val url = a.optString("browser_download_url", "")
            val size = a.optLong("size", 0)
            when {
                // The phone APK is "ClaudeRemote.apk"; skip the Wear companion.
                name.endsWith(".apk") && !name.contains("Wear") -> { apkUrl = url; apkSize = size }
                name.endsWith(".dmg") -> { dmgUrl = url; dmgSize = size }
                name.endsWith(".pkg.tar.zst") -> { pkgUrl = url; pkgSize = size }
                name.endsWith(".deb") -> { debUrl = url; debSize = size }
                name.endsWith(".tar.gz") -> { tarGzUrl = url; tarGzSize = size }
            }
        }
        if (apkUrl.isBlank() && dmgUrl.isBlank() &&
            pkgUrl.isBlank() && debUrl.isBlank() && tarGzUrl.isBlank()
        ) return noFiles

        // Extract SHA-256 from release body
        val body = latest.optString("body", "")
        // Use last SHA — CI appends new hash when overwriting APK
        val sha256 = Regex("sha256:([a-f0-9]{64})").findAll(body).lastOrNull()?.groupValues?.get(1)

        // Build patch chain across releases
        val patchMap = mutableMapOf<String, PatchStep>()
        for (r in 0 until releases.length()) {
            val rel = releases.getJSONObject(r)
            val assets = rel.optJSONArray("assets") ?: continue
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (!name.endsWith(".bspatch")) continue
                val match = Regex("patch-(.*)-to-(.*)\\.bspatch").find(name) ?: continue
                val from = match.groupValues[1]
                val to = match.groupValues[2]
                val candidate = PatchStep(
                    url = a.optString("browser_download_url", ""),
                    size = a.optLong("size", 0),
                    from = from,
                    to = to
                )
                val existing = patchMap[from]
                if (existing == null || isNewer(candidate.to, existing.to)) {
                    patchMap[from] = candidate
                }
            }
        }

        // Walk chain: current → ... → latest (max MAX_PATCH_CHAIN steps)
        val chain = mutableListOf<PatchStep>()
        var ver = currentVersion
        for (step in 0 until MAX_PATCH_CHAIN) {
            val patch = patchMap[ver] ?: break
            chain.add(patch)
            ver = patch.to
            if (ver == latestVer) break
        }
        val validChain = if (ver == latestVer) chain else emptyList()

        return UpdateCheck.Available(UpdateInfo(
            latestVer, apkUrl, apkSize, validChain, sha256, dmgUrl, dmgSize,
            pkgUrl, pkgSize, debUrl, debSize, tarGzUrl, tarGzSize
        ))
    }

    /**
     * Download a file with progress callback.
     * Returns the downloaded bytes.
     */
    suspend fun downloadFile(
        url: String,
        onProgress: (progress: Int, downloaded: Long, total: Long) -> Unit
    ): ByteArray = withContext(Dispatchers.IO) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", "ClaudeRemote")
        conn.instanceFollowRedirects = true
        conn.connect()

        // Handle redirects (GitHub → S3)
        val actualConn = if (conn.responseCode in listOf(301, 302)) {
            val redirectUrl = conn.getHeaderField("Location")
            conn.disconnect()
            val rc = URL(redirectUrl).openConnection() as HttpURLConnection
            rc.setRequestProperty("User-Agent", "ClaudeRemote")
            rc.connect()
            rc
        } else {
            conn
        }

        val totalSize = actualConn.contentLength.toLong()
        var downloaded = 0L
        val output = java.io.ByteArrayOutputStream()

        actualConn.inputStream.use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                downloaded += n
                if (totalSize > 0) {
                    onProgress(((downloaded * 100) / totalSize).toInt(), downloaded, totalSize)
                } else {
                    onProgress(-1, downloaded, 0)
                }
            }
        }
        actualConn.disconnect()
        output.toByteArray()
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        }
    }

    // internal (not private) so UpdateCheckerTest in commonTest can reach it
    // directly — commonTest has friend-module access to commonMain.
    internal fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val l = local.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv > lv) return true
            if (rv < lv) return false
        }
        return false
    }

    fun sha256(data: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(data).joinToString("") { "%02x".format(it) }
    }

    /**
     * Apply a bsdiff patch to produce a new file.
     */
    fun applyPatch(oldBytes: ByteArray, patchBytes: ByteArray): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        io.sigpipe.jbsdiff.Patch.patch(oldBytes, patchBytes, output)
        return output.toByteArray()
    }
}
