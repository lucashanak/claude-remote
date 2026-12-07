package com.clauderemote.session.service.crp.install

/**
 * A crd version `x.y.z` (`crd/VERSION`): the shape the installer accepts (`RE_VER` of `crd/install/crd-install.sh`) —
 * no leading zeros, at most 9 digits per part, nothing around it. Ordered numerically.
 */
internal data class CrdVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<CrdVersion> {
    override fun compareTo(other: CrdVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val RE = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})")

        /** True when [s] is exactly `x.y.z` in the installer's shape. */
        fun isValid(s: String): Boolean = RE.matches(s)

        /** The version in [s], or null when [s] is not exactly `x.y.z`. */
        fun parse(s: String?): CrdVersion? {
            val m = RE.matchEntire(s ?: return null) ?: return null
            return CrdVersion(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        }
    }
}

/**
 * The crd binary this build of the app offers to install (D6): its version, its SHA-256 and the URL of the release
 * asset that carries it. Compiled in from the Gradle properties `-PcrdVer/-PcrdSha/-PcrdUrl` ([CrdReleaseGenerated]);
 * a build without them has no pin and [available] is false, so Settings offers no install, update or rollback.
 *
 * The pin decides ONLY those three actions. Whether "Používat crd" may be switched on depends on the installed,
 * running daemon (KH-9), never on the pin: an app update without a pin must not switch crd off.
 */
internal data class CrdRelease(val version: CrdVersion?, val sha256: String, val url: String) {
    /** A complete, well-formed pin. */
    val available: Boolean
        get() = version != null && SHA_RE.matches(sha256) && URL_RE.matches(url) && CrdInstaller.isValidSrc(url)

    /** "Aktualizovat crd": only a pin strictly newer than the version that runs on the server. */
    fun offersUpdateOver(installed: CrdVersion?): Boolean =
        available && installed != null && version != null && version > installed

    companion object {
        private val SHA_RE = Regex("[0-9a-f]{64}")

        /** A GitHub release asset named `crd-linux-amd64` (the release workflow's job `build-crd`). */
        private val URL_RE = Regex("https://github\\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/releases/download/[A-Za-z0-9._-]+/crd-linux-amd64")

        fun of(version: String, sha256: String, url: String): CrdRelease = CrdRelease(CrdVersion.parse(version), sha256, url)

        /** The pin compiled into this build. */
        val current: CrdRelease by lazy { of(CrdReleaseGenerated.VERSION, CrdReleaseGenerated.SHA256, CrdReleaseGenerated.URL) }
    }
}
