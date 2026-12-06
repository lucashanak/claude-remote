package com.clauderemote.session

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The tmux server's scope survives an OOM kill of one of its processes: systemd's default `OOMPolicy=stop` stopped the
 * whole scope — the server and every session — when the kernel killed one process in it (2026-12-05 19:58).
 */
class AnchorOomPolicyTest {
    private val prelude = ClaudeConfig.optionsPreludeBody()

    @Test fun theAnchorAsksForOomPolicyContinueFirst() {
        val withPolicy = prelude.indexOf("systemd-run --user --scope --quiet -p OOMPolicy=continue tmux new-session -d -x 200 -y 50 -s __anchor__ ")
        val plain = prelude.indexOf("systemd-run --user --scope --quiet tmux new-session -d -x 200 -y 50 -s __anchor__ ")
        assertTrue(withPolicy >= 0, prelude)
        assertTrue(plain > withPolicy, "the plain scope is only the fallback of a systemd without OOMPolicy: $prelude")
    }

    @Test fun theFallbackCreatesAServerOnlyWhileThereIsNone() {
        val plain = prelude.indexOf("systemd-run --user --scope --quiet tmux new-session")
        assertTrue(prelude.substring(0, plain).endsWith("|| tmux list-sessions >/dev/null 2>&1 || "), prelude.substring(0, plain).takeLast(80))
    }
}
