package com.clauderemote.session.wear

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class WatchPayloadProjectionTest {
    @Serializable
    private data class Row(val id: String, val status: String, val activity: String, val prompt: String?)

    @Serializable
    private data class Payload(val sessions: List<Row>, val jarvisPending: Int)

    private fun bytes(activity: String, status: String = "ACTIVE", prompt: String? = null, jarvis: Int = 0): String {
        val row = Row("s", WatchPayloadProjection.status(status), WatchPayloadProjection.activity(activity), WatchPayloadProjection.prompt(activity, prompt))
        return Json.encodeToString(Payload(listOf(row, Row("t", "ACTIVE", "IDLE", null)), jarvis))
    }

    @Test fun onlyApprovalAndDisconnectedPassThrough() {
        assertEquals("APPROVAL_NEEDED", WatchPayloadProjection.activity("APPROVAL_NEEDED"))
        assertEquals("DISCONNECTED", WatchPayloadProjection.activity("DISCONNECTED"))
        for (a in listOf("WORKING", "IDLE", "WAITING_FOR_INPUT", "CONNECTING")) {
            assertEquals("IDLE", WatchPayloadProjection.activity(a))
        }
    }

    @Test fun flipsOfARowThatIsNotAnApprovalProduceIdenticalBytes() {
        val base = bytes("WORKING")
        assertEquals(base, bytes("IDLE"))
        assertEquals(base, bytes("WAITING_FOR_INPUT", prompt = "READY:s"))
        assertEquals(base, bytes("WORKING", status = "CONNECTING"))
    }

    @Test fun aRowEnteringOrLeavingApprovalChangesTheBytes() {
        val approval = bytes("APPROVAL_NEEDED", prompt = "PERMISSION:p")
        assertNotEquals(bytes("WORKING"), approval)
        assertNotEquals(bytes("WAITING_FOR_INPUT"), approval)
        assertNotEquals(bytes("IDLE"), approval)
    }

    @Test fun aNewDialogOrALostLinkChangesTheBytes() {
        assertNotEquals(bytes("APPROVAL_NEEDED", prompt = "PERMISSION:a"), bytes("APPROVAL_NEEDED", prompt = "PERMISSION:b"))
        assertNotEquals(bytes("IDLE"), bytes("DISCONNECTED"))
    }

    @Test fun jarvisChangesStillChangeTheBytes() {
        assertNotEquals(bytes("WORKING", jarvis = 0), bytes("WORKING", jarvis = 1))
    }
}
