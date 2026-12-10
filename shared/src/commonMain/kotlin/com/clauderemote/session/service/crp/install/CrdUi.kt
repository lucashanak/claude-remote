package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.crp.install.CrdInstaller.Mode

/**
 * What the crd section of Settings offers for one server (pure, so the rules are tested without Compose):
 *  - Install / Update / Rollback need the build's pin ([CrdRelease.available]); Install and Update also a known
 *    status (Install only when nothing runs there, Update only for a pin strictly newer than what runs);
 *  - the switch "Use crd" may be turned ON only when a report read since THIS opening of Settings
 *    ([CrdInstallService.ServerState.checkedInOpening] ≥ `opening`, RA-8; numbers, not clock times, VA-6) says the daemon is installed and `CRD_ACTIVE=1`
 *    — never because of the pin (KH-9), never by an older report — and can always be turned OFF;
 *  - nothing is offered while a run of this server is going on.
 */
internal data class CrdUiModel(
    val canCheck: Boolean,
    val canInstall: Boolean,
    val canUpdate: Boolean,
    val canRollback: Boolean,
    val toggleEnabled: Boolean,
    val status: String,
    val result: String?,
    /** What `install.last` says about the last change on the server (any device); null = nothing known. */
    val lastRun: String? = null,
    /** `CRD_PENDING` in words: a cut-off run left a change open there; null = none known. */
    val pending: String? = null,
)

internal object CrdUi {
    /**
     * [opening]: the number of the current opening of Settings ([CrdInstallService.settingsOpened]); null = not
     * known yet (then the switch can only be turned off).
     */
    fun model(
        st: CrdInstallService.ServerState,
        pin: CrdRelease,
        toggleOn: Boolean,
        nowEpochS: Long? = null,
        opening: Long? = null,
    ): CrdUiModel {
        val idle = !st.busy
        val known = st.report != null
        val running = st.report?.version
        val fresh = isFresh(st, opening)
        return CrdUiModel(
            canCheck = idle,
            canInstall = idle && pin.available && known && running == null,
            canUpdate = idle && pin.offersUpdateOver(running),
            canRollback = idle && pin.available && running != null,
            toggleEnabled = toggleOn || (fresh && st.installed && st.active),
            status = statusText(st, opening),
            result = resultText(st),
            lastRun = lastRunText(st.lastRun, nowEpochS),
            pending = pendingText(st.pending),
        )
    }

    /** The report was read since the current opening of Settings, number [opening] (RA-8, VA-6). */
    fun isFresh(st: CrdInstallService.ServerState, opening: Long?): Boolean {
        val checked = st.checkedInOpening ?: return false
        return st.report != null && opening != null && checked >= opening
    }

    /** The daemon's state; a report older than the current opening of Settings says so ([opening] null = not told). */
    fun statusText(st: CrdInstallService.ServerState, opening: Long? = null): String {
        st.running?.let { return runningText(it) }
        val r = st.report ?: return "Status unknown"
        val text = if (r.version == null) "The crd daemon is not running" + (if (r.unit != null) " (unit ${r.unit} is installed)" else "")
        else {
            val active = if (r.active == true) "running" else "not running"
            val restarts = r.restarts?.let { ", restarts: $it" }.orEmpty()
            "crd ${r.version}: $active$restarts"
        }
        return if (opening != null && !isFresh(st, opening)) "$text (checked earlier, not at this opening)" else text
    }

    /** `CRD_PENDING <kind>` in words. */
    fun pendingText(kind: String?): String? {
        kind ?: return null
        val what = when (kind) {
            "bin" -> "binary swap"
            "gen" -> "new unit generation"
            else -> "unknown change"
        }
        return "An unfinished change is left on the server ($what, $kind); the next install, update or rollback completes it."
    }

    private fun runningText(m: Mode): String = when (m) {
        Mode.INSTALL -> "Installing crd…"
        Mode.UPGRADE -> "Updating crd…"
        Mode.ROLLBACK -> "Rolling crd back to the previous version…"
        Mode.REMOVE -> "Stopping crd…"
        Mode.STATUS -> "Checking crd status…"
    }

    /** The last action's result in words; null when nothing worth saying (no action yet, or a plain status). */
    fun resultText(st: CrdInstallService.ServerState): String? {
        val r = st.lastResult ?: return null
        val action = st.lastAction ?: return null
        val text = when (r) {
            is CrdResult.NotSent -> when (r.why) {
                "no-route" -> "Not sent: the server is not connected."
                "no-script" -> "Not sent: this app version has no crd installer."
                else -> "Not sent (${r.why}). Nothing ran on the server."
            }
            is CrdResult.Unknown -> "Result unknown (${r.why})." +
                if (action == Mode.STATUS) "" else " The install is not run again; the status below is from the server."
            is CrdResult.Finished -> recoveredText(r.recovered) + outcomeText(r.outcome, action)
        }
        return if (action == Mode.STATUS && r is CrdResult.Finished && r.outcome is CrdOutcome.Ok) null else text
    }

    /**
     * The last change on the server in words. The time is shown only as the age the server's clock gives
     * (`CRD_AT`, epoch seconds) against [nowEpochS]; without either it is left out.
     */
    fun lastRunText(last: CrdLastRun?, nowEpochS: Long? = null): String? {
        last ?: return null
        val what = when (val o = last.outcome) {
            CrdOutcome.Installed -> "install"
            CrdOutcome.Upgraded -> "update or rollback"
            CrdOutcome.Ok -> "no change"
            CrdOutcome.Newer -> "refused, a newer crd runs"
            is CrdOutcome.RolledBack -> "the new version did not start (${rolledBackWhy(o.why)}), the previous one is back"
            is CrdOutcome.Failed -> "failed (${o.reason.why})"
        }
        val age = if (last.atEpochS != null && nowEpochS != null && nowEpochS >= last.atEpochS) {
            val m = (nowEpochS - last.atEpochS) / 60
            when {
                m < 1 -> ", just now"
                m < 120 -> ", $m min ago"
                else -> ", ${m / 60} h ago"
            }
        } else ""
        return "Last change on the server: $what$age"
    }

    private fun outcomeText(o: CrdOutcome, action: Mode): String = when (o) {
        CrdOutcome.Installed -> "crd installed and started."
        CrdOutcome.Upgraded -> if (action == Mode.ROLLBACK) "crd rolled back to the previous version." else "crd updated."
        CrdOutcome.Ok -> if (action == Mode.REMOVE) "crd stopped." else "No change: crd already runs this version."
        CrdOutcome.Newer -> "A newer crd runs on the server; left unchanged."
        is CrdOutcome.RolledBack -> "The new version did not start (${rolledBackWhy(o.why)}); the previous one is back."
        is CrdOutcome.Failed -> failureText(o.reason, action)
    }

    /** `CRD_FAILED <why>` in words: every reason of docs/crd.md "Installer" ([CrdFailure.KNOWN]); the code in brackets. */
    fun failureText(f: CrdFailure, action: Mode): String = when (f.why) {
        "locked" -> if (action == Mode.STATUS) "An install is running right now (another device). Check status shows its state."
        else "An install is already running (another device). Its status is checked once by itself; nothing is repeated."
        "needs-reload" -> "Refused: the unit would need a daemon-reload, which the installer never does."
        "args" -> "Refused: the installer did not accept its arguments."
        "test-guard" -> "Refused by the test guard (test-guard)."
        "home" -> "Failed: the home directory is missing on the server (home). Nothing changed."
        "fs" -> "Failed: ~/.claude-remote/crd is not writable (fs)."
        "not-installed" -> "Refused: crd is not installed on the server (not-installed)."
        "no-prev" -> "Refused: there is no previous version on the server to roll back to (no-prev). Nothing changed."
        "upload" -> "Failed: the uploaded binary is missing or damaged (upload). Nothing was started."
        "download" -> "Failed: the binary could not be downloaded from the app release (download). Nothing was started."
        "sha" -> "Failed: the binary does not have the SHA-256 this app version expects (sha). Nothing was started."
        "version" -> "Failed: the binary reports another version than the one installed (version). Nothing was started."
        "selftest" -> "Failed: the binary failed its self-test (selftest). Nothing was started."
        "start" -> "Failed: the crd daemon could not be started (start)."
        "rollback" -> "Failed: the new version did not start and the rollback failed too (rollback). crd may not be running now."
        "unit-conflict" -> "Refused: the crd unit name already belongs to another file on the server (unit-conflict)."
        "manager" -> "Failed: the user systemd on the server does not answer (manager)."
        "no-binary" -> "Failed: the crd binary the unit starts is missing on the server (no-binary)."
        else -> "Failed: ${f.why}."
    }

    /** `CRD_ROLLED_BACK <why>` in words, the code kept. */
    fun rolledBackWhy(why: String): String = when (why) {
        "restarts" -> "the daemon restarted, restarts"
        "failed" -> "the unit failed, failed"
        "timeout" -> "not up within 15 s, timeout"
        "start" -> "could not start, start"
        "manager" -> "systemd did not answer, manager"
        "unit" -> "the new unit generation failed, unit"
        else -> why
    }

    /** `CRD_RECOVERED` of an action in words (a cut-off earlier run was finished first), or "". */
    fun recoveredText(recovered: List<String>): String = recovered.joinToString("") { how ->
        val what = when (how) {
            "committed" -> "completed"
            "rolled-back" -> "rolled back"
            "stopped" -> "stopped, the daemon is not running"
            else -> how
        }
        "An earlier cut-off change was first $what ($how). "
    }
}
