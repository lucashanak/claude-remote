package com.clauderemote.session

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/**
 * Hands each non-null value to [handle] once and sets it back to null. A value set before anybody collects (a cold
 * start, the lock screen) waits; of two set in quick succession the later one wins.
 */
suspend fun <T : Any> MutableStateFlow<T?>.takeEach(handle: (T) -> Unit) {
    collect { v -> if (v != null && compareAndSet(v, null)) handle(v) }
}

/** The session the user is looking at: the active tab, only with the terminal on screen and the app in front. */
fun sessionOnScreen(onTerminal: Boolean, activeTabId: String?, inBackground: Boolean): String? =
    activeTabId.takeIf { onTerminal && !inBackground }

/** [sessionOnScreen] every time it becomes another session, or the same one again after it was out of sight. */
fun sessionsShown(onTerminal: Flow<Boolean>, activeTabId: Flow<String?>, inBackground: Flow<Boolean>): Flow<String> =
    combine(onTerminal, activeTabId, inBackground, ::sessionOnScreen).distinctUntilChanged().filterNotNull()
