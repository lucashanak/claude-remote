package com.clauderemote.ui

import com.clauderemote.model.ClaudeSession
import com.clauderemote.session.AttachKind
import com.clauderemote.session.AttachRequest
import com.clauderemote.session.Picked

/**
 * One Activity's part in [flow], called as Android calls the Activity: [created] (its tabs are there already), then the
 * answers that waited for it, then [resumed]. [register] makes it hear the answer to a request, also one an earlier Activity
 * asked for, and gives back how to open the other app; false = there is none.
 */
class AttachActivity(private val flow: AttachFlow, private val register: (AttachRequest) -> () -> Boolean) {
    private val launched = HashSet<String>()
    /** Requests of an Activity this one stands for: their answer comes before it is resumed, or never. */
    private var awaited: List<String> = emptyList()

    fun created(restored: Boolean) {
        if (restored) awaited = flow.expect().onEach { register(it) }.map { it.id }
        // with nothing to wait for there may still be an upload that an ended process did not finish
        if (awaited.isEmpty()) flow.recover()
    }

    fun resumed() {
        if (awaited.isEmpty()) return
        flow.release(awaited)
        awaited = emptyList()
        flow.recover()
    }

    /** Swiped away with the camera open: the process may live on, but the answer has nowhere to come. */
    fun destroyed(finishing: Boolean) { if (finishing) flow.release(launched) }

    fun launch(kind: AttachKind, tab: ClaudeSession) {
        val request = flow.begin(kind, tab) ?: return
        launched += request.id
        if (!register(request)()) flow.noApp(request)
    }

    fun photo(id: String, taken: Boolean) = if (taken) flow.answered(id) else flow.cancelled(id)

    fun picked(id: String, count: Int, fetch: suspend (AttachRequest) -> Picked) = if (count > 0) flow.answered(id, fetch) else flow.cancelled(id)
}
