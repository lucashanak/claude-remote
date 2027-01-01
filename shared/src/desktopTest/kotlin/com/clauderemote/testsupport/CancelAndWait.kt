package com.clauderemote.testsupport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Cancel [scope] and wait for what it still runs (a write of a file under way), so that its folder can be deleted. */
fun cancelAndWait(scope: CoroutineScope) {
    runBlocking { withTimeoutOrNull(10_000) { scope.coroutineContext[Job]!!.cancelAndJoin() } }
}
