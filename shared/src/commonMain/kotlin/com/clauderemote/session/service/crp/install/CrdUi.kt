package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.crp.install.CrdInstaller.Mode

/**
 * What the crd section of Settings offers for one server (pure, so the rules are tested without Compose):
 *  - Install / Update / Rollback need the build's pin ([CrdRelease.available]); Install and Update also a known
 *    status (Install only when nothing runs there, Update only for a pin strictly newer than what runs);
 *  - the switch "Používat crd" may be turned ON only when a report read since THIS opening of Settings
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
        val r = st.report ?: return "Stav neznámý"
        val text = if (r.version == null) "Démon crd neběží" + (if (r.unit != null) " (jednotka ${r.unit} je nainstalovaná)" else "")
        else {
            val active = if (r.active == true) "běží" else "neběží"
            val restarts = r.restarts?.let { ", restarty: $it" }.orEmpty()
            "crd ${r.version}: $active$restarts"
        }
        return if (opening != null && !isFresh(st, opening)) "$text (zjištěno dřív, ne při tomto otevření)" else text
    }

    /** `CRD_PENDING <kind>` in words. */
    fun pendingText(kind: String?): String? {
        kind ?: return null
        val what = when (kind) {
            "bin" -> "výměna binárky"
            "gen" -> "nová generace jednotky"
            else -> "neznámá změna"
        }
        return "Na serveru zůstala nedokončená změna ($what, $kind); dokončí ji příští instalace, aktualizace nebo návrat verze."
    }

    private fun runningText(m: Mode): String = when (m) {
        Mode.INSTALL -> "Instaluji crd…"
        Mode.UPGRADE -> "Aktualizuji crd…"
        Mode.ROLLBACK -> "Vracím předchozí verzi crd…"
        Mode.REMOVE -> "Zastavuji crd…"
        Mode.STATUS -> "Zjišťuji stav crd…"
    }

    /** The last action's result in words; null when nothing worth saying (no action yet, or a plain status). */
    fun resultText(st: CrdInstallService.ServerState): String? {
        val r = st.lastResult ?: return null
        val action = st.lastAction ?: return null
        val text = when (r) {
            is CrdResult.NotSent -> when (r.why) {
                "no-route" -> "Neodesláno: server není připojený."
                "no-script" -> "Neodesláno: tato verze aplikace nemá instalátor crd."
                else -> "Neodesláno (${r.why}). Nic se na serveru nespustilo."
            }
            is CrdResult.Unknown -> "Výsledek neznámý (${r.why})." +
                if (action == Mode.STATUS) "" else " Instalace se znovu nespouští; stav níž je ze serveru."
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
            CrdOutcome.Installed -> "instalace"
            CrdOutcome.Upgraded -> "aktualizace nebo návrat verze"
            CrdOutcome.Ok -> "beze změny"
            CrdOutcome.Newer -> "odmítnuto, běží novější crd"
            is CrdOutcome.RolledBack -> "nová verze se nerozběhla (${rolledBackWhy(o.why)}), vrácena předchozí"
            is CrdOutcome.Failed -> "selhalo (${o.reason.why})"
        }
        val age = if (last.atEpochS != null && nowEpochS != null && nowEpochS >= last.atEpochS) {
            val m = (nowEpochS - last.atEpochS) / 60
            when {
                m < 1 -> ", před chvílí"
                m < 120 -> ", před $m min"
                else -> ", před ${m / 60} h"
            }
        } else ""
        return "Poslední změna na serveru: $what$age"
    }

    private fun outcomeText(o: CrdOutcome, action: Mode): String = when (o) {
        CrdOutcome.Installed -> "crd nainstalován a spuštěn."
        CrdOutcome.Upgraded -> if (action == Mode.ROLLBACK) "Vrácena předchozí verze crd." else "crd aktualizován."
        CrdOutcome.Ok -> if (action == Mode.REMOVE) "crd zastaven." else "Beze změny: crd už běží v této verzi."
        CrdOutcome.Newer -> "Na serveru běží novější crd; ponechán beze změny."
        is CrdOutcome.RolledBack -> "Nová verze se nerozběhla (${rolledBackWhy(o.why)}); vrácena předchozí."
        is CrdOutcome.Failed -> failureText(o.reason, action)
    }

    /** `CRD_FAILED <why>` in words: every reason of docs/crd.md "Installer" ([CrdFailure.KNOWN]); the code in brackets. */
    fun failureText(f: CrdFailure, action: Mode): String = when (f.why) {
        "locked" -> if (action == Mode.STATUS) "Instalace právě běží (jiné zařízení). Stav zjistíte tlačítkem Zjistit stav."
        else "Instalace už běží (jiné zařízení). Stav se zjistí sám jednou, nic se neopakuje."
        "needs-reload" -> "Odmítnuto: jednotka by potřebovala daemon-reload, ten instalátor nikdy nedělá."
        "args" -> "Odmítnuto: instalátor nepřijal parametry."
        "test-guard" -> "Odmítnuto testovací pojistkou (test-guard)."
        "home" -> "Selhalo: na serveru chybí domovský adresář (home). Nic se nezměnilo."
        "fs" -> "Selhalo: do ~/.claude-remote/crd nejde zapisovat (fs)."
        "not-installed" -> "Odmítnuto: crd na serveru není nainstalovaný (not-installed)."
        "no-prev" -> "Odmítnuto: na serveru není předchozí verze, na kterou by se dalo vrátit (no-prev). Nic se nezměnilo."
        "upload" -> "Selhalo: nahraná binárka chybí nebo není v pořádku (upload). Nic se nespustilo."
        "download" -> "Selhalo: binárku se nepodařilo stáhnout z vydání aplikace (download). Nic se nespustilo."
        "sha" -> "Selhalo: binárka nemá SHA-256, který tato verze aplikace čeká (sha). Nic se nespustilo."
        "version" -> "Selhalo: binárka hlásí jinou verzi, než jaká se instalovala (version). Nic se nespustilo."
        "selftest" -> "Selhalo: binárka neprošla vlastním testem (selftest). Nic se nespustilo."
        "start" -> "Selhalo: démon crd se nepodařilo spustit (start)."
        "rollback" -> "Selhalo: nová verze nenaběhla a nepodařil se ani návrat na předchozí (rollback). crd teď nemusí běžet."
        "unit-conflict" -> "Odmítnuto: jméno jednotky crd už na serveru patří cizímu souboru (unit-conflict)."
        "manager" -> "Selhalo: uživatelský systemd na serveru neodpovídá (manager)."
        "no-binary" -> "Selhalo: na serveru chybí binárka crd, kterou má jednotka spouštět (no-binary)."
        else -> "Selhalo: ${f.why}."
    }

    /** `CRD_ROLLED_BACK <why>` in words, the code kept. */
    fun rolledBackWhy(why: String): String = when (why) {
        "restarts" -> "démon se restartoval, restarts"
        "failed" -> "jednotka skončila chybou, failed"
        "timeout" -> "nenaběhla do 15 s, timeout"
        "start" -> "nešla spustit, start"
        "manager" -> "systemd neodpověděl, manager"
        "unit" -> "nová generace jednotky selhala, unit"
        else -> why
    }

    /** `CRD_RECOVERED` of an action in words (a cut-off earlier run was finished first), or "". */
    fun recoveredText(recovered: List<String>): String = recovered.joinToString("") { how ->
        val what = when (how) {
            "committed" -> "dokončena"
            "rolled-back" -> "vrácena zpět"
            "stopped" -> "zastavena, démon neběží"
            else -> how
        }
        "Přerušená dřívější změna byla nejdřív $what ($how). "
    }
}
