package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.StdinScript

/**
 * Client side of the crd installer (D2): the script `crd/install/crd-install.sh` (B1b, the source of truth; embedded
 * byte for byte at build time, [script]) goes as the body of a [StdinScript] — the exec request is the 170-byte
 * [StdinScript.EXEC], the script travels on stdin — with no positional arguments. The body's FIRST line, written here,
 * sets the four variables the script validates before anything else:
 *
 *     CRD_MODE='install' CRD_VER='1.2.3' CRD_SHA='<64 hex>' CRD_SRC='https://…'
 *
 * Every value is validated here with the script's own rules ([invalidField]) and then single-quoted anyway, so a value
 * can never become shell code even if a rule were wrong.
 *
 * The answer ([parse]) is the script's tokens as `docs/crd.md` "Installer" (B1b) lists them — result tokens,
 * `CRD_FAILED <why>` ([CrdFailure.KNOWN]), `CRD_ROLLED_BACK <why>`, `CRD_RECOVERED`, `CRD_PENDING`, the report and
 * `CRD_LAST` — printed all at the end and closed by `CRD_END`, followed by the launcher's [StdinScript.MARK]. Without
 * both the result is [CrdResult.Unknown] — never a success.
 *
 * Never over CRP and never tagged: one plain Stage A `execRun` (an upgrade restarts the daemon, a CRP connection would
 * go down with it — `BYE E_SHUTDOWN`, the expected `shutdown` cause).
 */
internal object CrdInstaller {
    enum class Mode(val wire: String) { INSTALL("install"), UPGRADE("upgrade"), ROLLBACK("rollback"), REMOVE("remove"), STATUS("status") }

    /** One run of the installer; empty values are left to the script (rollback, remove and status need none). */
    data class Request(val mode: Mode, val ver: String = "", val sha: String = "", val src: String = "") {
        companion object {
            fun install(pin: CrdRelease) = Request(Mode.INSTALL, pin.version?.toString().orEmpty(), pin.sha256, pin.url)
            fun upgrade(pin: CrdRelease) = Request(Mode.UPGRADE, pin.version?.toString().orEmpty(), pin.sha256, pin.url)
            fun rollback() = Request(Mode.ROLLBACK)
            fun remove() = Request(Mode.REMOVE)
            fun status() = Request(Mode.STATUS)
        }
    }

    /**
     * Wall clock of an install, upgrade or rollback. The script's own bounded steps: the lock (`flock -w 5`), the
     * download of a ~6–10 MB static binary from GitHub (seconds on the box's line), `crd version` and `crd selftest`,
     * `systemctl --user` calls, then up to 15 s watching the unit become active, and once more after a rollback.
     * Typical runs are well under a minute; 120 s is the top of the 60–120 s estimate (D2) until B1b's container
     * measurement replaces it. A run cut by this bound is [CrdResult.Unknown] (the script ignores HUP/PIPE and finishes
     * on the box; its result lands in `install.last`), which is followed by exactly one status, never by a new install.
     */
    const val ACTION_TOTAL_MS = 120_000L

    /**
     * Status: the lock wait (5 s) plus a few `systemctl --user show` calls. `status` only reads (docs/crd.md
     * "Installer": no file, no unit, `systemctl` only `show`; an open transaction is named with `CRD_PENDING`, never
     * finished), which is why Settings may run it by itself when it opens.
     */
    const val STATUS_TOTAL_MS = 30_000L

    private val SHA_RE = Regex("[0-9a-f]{64}")
    private val URL_RE = Regex("https://[A-Za-z0-9._~:/?=&%+@-]+")
    private const val MAX_SRC = 2048

    fun isValidVer(s: String): Boolean = CrdVersion.isValid(s)
    fun isValidSha(s: String): Boolean = SHA_RE.matches(s)
    fun isValidSrc(s: String): Boolean = s == "upload" || (s.length <= MAX_SRC && URL_RE.matches(s))

    /**
     * The first invalid field of [r] (`ver`, `sha`, `src`), or null. The script's rules (`args_ok`): install and
     * upgrade need all three; rollback, remove and status take each one only when it is empty or valid.
     */
    fun invalidField(r: Request): String? {
        val needAll = r.mode == Mode.INSTALL || r.mode == Mode.UPGRADE
        fun bad(v: String, ok: (String) -> Boolean) = if (needAll) !ok(v) else v.isNotEmpty() && !ok(v)
        return when {
            bad(r.ver, ::isValidVer) -> "ver"
            bad(r.sha, ::isValidSha) -> "sha"
            bad(r.src, ::isValidSrc) -> "src"
            else -> null
        }
    }

    /** POSIX single quoting: the value is one word and nothing in it is expanded. */
    fun sq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** The body's first line. Throws [IllegalArgumentException] for an invalid [r] (nothing is sent then). */
    fun firstLine(r: Request): String {
        invalidField(r)?.let { throw IllegalArgumentException("crd installer: invalid $it for ${r.mode.wire}") }
        return "CRD_MODE=${sq(r.mode.wire)} CRD_VER=${sq(r.ver)} CRD_SHA=${sq(r.sha)} CRD_SRC=${sq(r.src)}"
    }

    /** crd/install/crd-install.sh as this build embedded it; null when the build had no such file. */
    val script: String? get() = CrdReleaseGenerated.INSTALL_SCRIPT

    /** The stdin of [StdinScript.EXEC] for [r]: first line, [body], end marker. Throws for an invalid [r]. */
    fun stdin(r: Request, body: String): ByteArray = StdinScript.stdin(firstLine(r) + "\n" + body)

    // ---- the answer ----

    private val REASON_RE = Regex("[a-z0-9][a-z0-9-]{0,31}")
    private val UNIT_RE = Regex("claude-remote-crd(-([2-9]|[1-9][0-9]))?\\.service")
    private val RESTARTS_RE = Regex("0|[1-9][0-9]{0,8}")

    /**
     * Reads the stdout of [StdinScript.EXEC]. [CrdResult.Finished] only when the launcher's marker arrived AND the
     * script's last line is `CRD_END`; otherwise [CrdResult.Unknown]. Inside, strict: a login banner before the first
     * token is skipped, but any other line that is not a `CRD_` token, a second `CRD_END`, a malformed report value or
     * conflicting result tokens make it Unknown. `CRD_LAST …` lines (the earlier result `status` reports from
     * `install.last`) are kept apart and never read as this run's result. Unknown `CRD_*` tokens are skipped
     * (a newer script may say more).
     */
    fun parse(stdout: String): CrdResult {
        val done = StdinScript.parse(stdout) as? StdinScript.Outcome.Completed ?: return CrdResult.Unknown("no end marker")
        val lines = done.out.split('\n').map { it.removeSuffix("\r") }.toMutableList()
        while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
        if (lines.lastOrNull() != END) return CrdResult.Unknown("no CRD_END")
        val first = lines.indexOfFirst { it.startsWith("CRD_") }
        val tokens = lines.subList(first, lines.size - 1)

        var failed: CrdFailure? = null
        var rolledBack: String? = null
        val results = LinkedHashSet<CrdOutcome>()
        var unitNew: String? = null
        val recovered = mutableListOf<String>()
        var pending: String? = null
        val last = mutableListOf<String>()
        val report = HashMap<String, String>()

        for (t in tokens) {
            if (!t.startsWith("CRD_")) return CrdResult.Unknown("stray output")
            if (t.startsWith("CRD_LAST ")) { last += t.removePrefix("CRD_LAST "); continue }
            val key = t.substringBefore(' ').substringBefore('=')
            when {
                t == END -> return CrdResult.Unknown("CRD_END twice")
                t == "CRD_INSTALLED" -> results += CrdOutcome.Installed
                t == "CRD_UPGRADED" -> results += CrdOutcome.Upgraded
                t == "CRD_OK" -> results += CrdOutcome.Ok
                t == "CRD_NEWER" -> results += CrdOutcome.Newer
                t.startsWith("CRD_FAILED ") -> {
                    val why = t.removePrefix("CRD_FAILED ")
                    if (!REASON_RE.matches(why)) return CrdResult.Unknown("bad CRD_FAILED")
                    if (failed == null) failed = CrdFailure.of(why)
                }
                t.startsWith("CRD_ROLLED_BACK ") -> {
                    val why = t.removePrefix("CRD_ROLLED_BACK ")
                    if (!REASON_RE.matches(why)) return CrdResult.Unknown("bad CRD_ROLLED_BACK")
                    if (rolledBack == null) rolledBack = why
                }
                t.startsWith("CRD_UNIT_NEW ") -> {
                    val name = t.removePrefix("CRD_UNIT_NEW ")
                    if (!UNIT_RE.matches(name)) return CrdResult.Unknown("bad CRD_UNIT_NEW")
                    unitNew = name
                }
                t.startsWith("CRD_RECOVERED ") -> {
                    val how = t.removePrefix("CRD_RECOVERED ")
                    if (!REASON_RE.matches(how)) return CrdResult.Unknown("bad CRD_RECOVERED")
                    recovered += how
                }
                t.startsWith("CRD_PENDING ") -> {
                    val kind = t.removePrefix("CRD_PENDING ")
                    if (!REASON_RE.matches(kind)) return CrdResult.Unknown("bad CRD_PENDING")
                    if (pending != null && pending != kind) return CrdResult.Unknown("conflicting CRD_PENDING")
                    pending = kind
                }
                key in REPORT_KEYS && t.startsWith("$key=") -> {
                    val v = t.substringAfter('=')
                    val ok = when (key) {
                        "CRD_VERSION" -> v.isEmpty() || CrdVersion.isValid(v)
                        "CRD_ACTIVE" -> v == "0" || v == "1"
                        "CRD_RESTARTS" -> RESTARTS_RE.matches(v)
                        else -> v.isEmpty() || UNIT_RE.matches(v) // CRD_UNIT
                    }
                    if (!ok) return CrdResult.Unknown("bad $key")
                    val before = report.put(key, v)
                    if (before != null && before != v) return CrdResult.Unknown("conflicting $key")
                }
                else -> Unit // a token this client does not know yet
            }
        }

        val outcome: CrdOutcome = when {
            failed != null -> CrdOutcome.Failed(failed)
            rolledBack != null -> CrdOutcome.RolledBack(rolledBack)
            results.size == 1 -> results.single()
            results.isEmpty() -> return CrdResult.Unknown("no result token")
            else -> return CrdResult.Unknown("conflicting result tokens")
        }
        // a success token with a failing exit status is not believed
        if (outcome.isSuccess && done.status != 0) return CrdResult.Unknown("exit ${done.status} with ${outcome.token}")

        val crdReport = if (report.isEmpty()) null else CrdReport(
            version = report["CRD_VERSION"]?.let { CrdVersion.parse(it) },
            active = report["CRD_ACTIVE"]?.let { it == "1" },
            restarts = report["CRD_RESTARTS"]?.toInt(),
            unit = report["CRD_UNIT"]?.ifEmpty { null },
        )
        return CrdResult.Finished(outcome, crdReport, unitNew, recovered, last, done.status, pending)
    }

    /**
     * The earlier run `status` reported from `install.last` ([CrdResult.Finished.last]): when it ended (`CRD_AT=`, epoch
     * seconds) and its result token, read with the same precedence as [parse] (a failure, then a rollback, then the one
     * result token). Null when there is nothing to report or the lines are not a whole run ending in `CRD_END` — then the
     * UI says nothing about it rather than something wrong.
     */
    fun lastRun(last: List<String>): CrdLastRun? {
        if (last.isEmpty() || last.last() != END) return null
        val at = last.firstOrNull { it.startsWith("CRD_AT=") }?.removePrefix("CRD_AT=")?.toLongOrNull()
        var failed: CrdFailure? = null
        var rolledBack: String? = null
        val results = LinkedHashSet<CrdOutcome>()
        for (t in last) when {
            t == "CRD_INSTALLED" -> results += CrdOutcome.Installed
            t == "CRD_UPGRADED" -> results += CrdOutcome.Upgraded
            t == "CRD_OK" -> results += CrdOutcome.Ok
            t == "CRD_NEWER" -> results += CrdOutcome.Newer
            t.startsWith("CRD_FAILED ") -> t.removePrefix("CRD_FAILED ").takeIf { REASON_RE.matches(it) }?.let { if (failed == null) failed = CrdFailure.of(it) }
            t.startsWith("CRD_ROLLED_BACK ") -> t.removePrefix("CRD_ROLLED_BACK ").takeIf { REASON_RE.matches(it) }?.let { if (rolledBack == null) rolledBack = it }
        }
        val outcome = failed?.let { CrdOutcome.Failed(it) } ?: rolledBack?.let { CrdOutcome.RolledBack(it) }
            ?: results.singleOrNull() ?: return null
        return CrdLastRun(outcome, at)
    }

    /** `CRD_ROLLED_BACK <why>` of `docs/crd.md` "Installer" (CrdInstallerDocsTest); another well-formed one is kept as is. */
    val ROLLED_BACK_KNOWN: Set<String> = setOf("restarts", "failed", "timeout", "start", "manager", "unit")

    /** `CRD_RECOVERED <how>` of `docs/crd.md` "Installer" (CrdInstallerDocsTest). */
    val RECOVERED_KNOWN: Set<String> = setOf("committed", "rolled-back", "stopped")

    /** `CRD_PENDING <kind>` of `docs/crd.md` "Installer" (CrdInstallerDocsTest; the script maps anything else to `unknown`). */
    val PENDING_KNOWN: Set<String> = setOf("bin", "gen", "unknown")

    private const val END = "CRD_END"
    private val REPORT_KEYS = setOf("CRD_VERSION", "CRD_ACTIVE", "CRD_RESTARTS", "CRD_UNIT")
}

/** The last run that changed something on the server, as `install.last` keeps it ([CrdInstaller.lastRun]). */
internal data class CrdLastRun(val outcome: CrdOutcome, val atEpochS: Long?)

/** Why the script refused or failed (`CRD_FAILED <why>`). */
internal sealed interface CrdFailure {
    val why: String

    /** Another run holds `install.lock` — "instalace už běží (jiné zařízení)". */
    data object Locked : CrdFailure { override val why = "locked" }

    /** The unit would need a `daemon-reload`, which the installer never does. */
    data object NeedsReload : CrdFailure { override val why = "needs-reload" }

    /** The first line was refused by the script's validation. */
    data object Args : CrdFailure { override val why = "args" }

    /** Test mode only: `systemctl` or `XDG_RUNTIME_DIR` outside `CRD_TEST_ROOT`. */
    data object TestGuard : CrdFailure { override val why = "test-guard" }

    /** Any other reason; [KNOWN] ones have their own text in Settings, an unknown one (a newer script) is shown as is. */
    data class Other(override val why: String) : CrdFailure

    companion object {
        /**
         * Every `CRD_FAILED <why>` of `docs/crd.md` "Installer" (B1b), the table row of `CRD_FAILED`
         * (CrdInstallerDocsTest compares the two).
         */
        val KNOWN: Set<String> = setOf(
            "args", "home", "fs", "locked", "needs-reload", "not-installed", "no-prev", "upload", "download", "sha",
            "version", "selftest", "start", "rollback", "unit-conflict", "manager", "no-binary", "test-guard",
        )

        fun of(why: String): CrdFailure = when (why) {
            Locked.why -> Locked
            NeedsReload.why -> NeedsReload
            Args.why -> Args
            TestGuard.why -> TestGuard
            else -> Other(why)
        }
    }
}

/** The result token of one run. */
internal sealed interface CrdOutcome {
    val token: String
    val isSuccess: Boolean get() = this is Installed || this is Upgraded || this is Ok || this is Newer

    data object Installed : CrdOutcome { override val token = "CRD_INSTALLED" }
    data object Upgraded : CrdOutcome { override val token = "CRD_UPGRADED" }
    data object Ok : CrdOutcome { override val token = "CRD_OK" }

    /** A newer crd runs; the installer leaves it alone (only "Vrátit předchozí verzi" may go back). */
    data object Newer : CrdOutcome { override val token = "CRD_NEWER" }
    data class RolledBack(val why: String) : CrdOutcome { override val token = "CRD_ROLLED_BACK" }
    data class Failed(val reason: CrdFailure) : CrdOutcome { override val token = "CRD_FAILED" }
}

/** What the script reports about the daemon: `CRD_VERSION=` (running version, empty = none), `CRD_ACTIVE=`, … */
internal data class CrdReport(val version: CrdVersion?, val active: Boolean?, val restarts: Int?, val unit: String?) {
    val installed: Boolean get() = version != null
}

internal sealed interface CrdResult {
    /** The script ran to `CRD_END` and the launcher's marker arrived. */
    data class Finished(
        val outcome: CrdOutcome,
        /** Null when the run printed no report (e.g. `locked`, refused arguments). */
        val report: CrdReport?,
        val unitNew: String? = null,
        val recovered: List<String> = emptyList(),
        /** `status` only: the lines of `install.last` (the last run that changed something), without the prefix. */
        val last: List<String> = emptyList(),
        val exitStatus: Int = 0,
        /**
         * `status` only (`CRD_PENDING bin|gen|unknown`): an earlier run was cut off and its transaction is still open
         * on the server; the next install, upgrade, rollback or remove finishes it. Null = none.
         */
        val pending: String? = null,
    ) : CrdResult

    /** It may or may not have run (cut output, timeout, broken channel): only a status can tell. */
    data class Unknown(val why: String) : CrdResult

    /** Nothing reached the server (no route, no permit, refused channel, no script in this build, invalid request). */
    data class NotSent(val why: String) : CrdResult
}
