package com.clauderemote.session

import com.clauderemote.model.ConnectionType
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.HookCommands
import com.clauderemote.session.service.HookInstallControl

/**
 * Background park (battery, `.omc/research/android-bg-reconnect.md`). In the background the phone kept all 51 tmux
 * clients attached: 0.15-0.9 MB/min of terminal output nobody looked at, and after every network change (13 a day on
 * 2026-12-04, twice when the first route guess was wrong) a wave that re-attached all 51 tabs. The background alerts
 * come from the hook watcher and streamd on the server's exec transport, and replies go over exec too, so in the
 * background a tab's shell is let go after the grace period ([graceMs]), a tab whose shell dies is not reconnected, and
 * the return to the foreground re-attaches them. Only where notifications do not need the screen
 * ([parkable]); anything else keeps today's behaviour.
 */
internal object BackgroundPark {
    /**
     * A tab's shell may be let go in the background only when nothing the background needs reads its screen: a plain
     * SSH tab (an ET or mosh tab keeps its own resume path), exec routing on (the watcher, streamd and replies ride the
     * exec transport) and hooks v2 trusted for the server: the flag on, installed according to the bootstrap, and not
     * switched off by `hookev.off`. An unknown hook state (no bootstrap answer yet) is "no".
     */
    fun parkable(
        connectionType: ConnectionType,
        preferEternal: Boolean,
        flags: CommFlags.Effective,
        hooks: HookInstallControl.Status?,
    ): Boolean =
        connectionType == ConnectionType.SSH && !preferEternal && flags.exec && flags.hooks &&
            hooks?.state == HookCommands.V2State.INSTALLED && !hooks.offSwitch

    /** How long a server's tab shells stay attached after the app went to the background (`comm_bg_park_grace_s`). */
    /**
     * The server said no for sure: a flag off, `hookev.off`, or a hooks v2 state that is an answer (ABSENT, PARTIAL,
     * NEWER). UNKNOWN, UNREADABLE and no answer yet are not: a parked tab stays parked through them.
     */
    fun definitelyNot(connectionType: ConnectionType, preferEternal: Boolean, flags: CommFlags.Effective, hooks: HookInstallControl.Status?): Boolean =
        connectionType != ConnectionType.SSH || preferEternal || !flags.exec || !flags.hooks || hooks?.offSwitch == true ||
            hooks?.state == HookCommands.V2State.ABSENT || hooks?.state == HookCommands.V2State.PARTIAL ||
            hooks?.state == HookCommands.V2State.NEWER

    fun graceMs(flags: CommFlags.Effective): Long = flags.bgParkGraceS * 1000L
}
