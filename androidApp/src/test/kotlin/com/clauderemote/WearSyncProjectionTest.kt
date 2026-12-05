package com.clauderemote

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WearSyncProjectionTest {
    private fun row(activity: String, status: String = "ACTIVE", prompt: String? = null) =
        WearSessionInfo(id = "s", title = "t", status = status, activity = activity, lastMessage = null, prompt = prompt)

    private fun bytes(vararg rows: WearSessionInfo) = WearSync.encodeForWatch(WearSessionsPayload(rows.toList()))

    @Test fun workingAndIdleRowsEncodeToIdenticalBytes() {
        assertEquals(bytes(row("WORKING")), bytes(row("IDLE")))
        assertEquals(bytes(row("WORKING")), bytes(row("WAITING_FOR_INPUT", status = "CONNECTING", prompt = "READY:s")))
    }

    @Test fun anApprovalRowKeepsItsActivityAndPrompt() {
        val b = bytes(row("APPROVAL_NEEDED", prompt = "PERMISSION:p"))
        assertTrue("APPROVAL_NEEDED" in b && "PERMISSION:p" in b)
        assertNotEquals(bytes(row("WORKING")), b)
    }

    @Test fun aLostLinkStillChangesTheBytes() {
        assertNotEquals(bytes(row("IDLE")), bytes(row("DISCONNECTED")))
    }
}
