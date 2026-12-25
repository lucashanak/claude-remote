package com.clauderemote.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MicPermissionTest {
    @Test fun aRefusalIsAlwaysSaidAfterATap() {
        assertEquals("Bez oprávnění mikrofonu nejde diktovat", MicPermission.refusedText(true, byWakeWord = false, saidByWakeWord = true))
        assertEquals("Bez oprávnění mikrofonu nejde diktovat", MicPermission.refusedText(null, byWakeWord = false, saidByWakeWord = false))
        assertEquals(
            "Bez oprávnění mikrofonu nejde diktovat – povol ho v nastavení aplikace",
            MicPermission.refusedText(false, byWakeWord = false, saidByWakeWord = false),
        )
    }

    @Test fun aWakeWordSaysItOnce() {
        assertEquals("Bez oprávnění mikrofonu nejde diktovat", MicPermission.refusedText(true, byWakeWord = true, saidByWakeWord = false))
        assertNull(MicPermission.refusedText(false, byWakeWord = true, saidByWakeWord = true))
    }
}
