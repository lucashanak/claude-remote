package com.clauderemote.integration

import com.clauderemote.session.service.crp.pair.NetAction
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetReason
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.PairEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The app's `crd net` client while somebody holds the lock of crd's network files: every command waits its 5 s there. */
class NetAdminLockIntegrationTest {
    @Test
    fun aHeldLockIsWaitedForAndTold() = NetAdminRig.case(240_000) { r ->
        r.on()
        val a = r.Phone("A")
        val ra = a.paired()
        val holder = ProcessBuilder("flock", "-o", r.file("crd/net/lock").path, "/bin/sh", "-c", "echo got; read end").start()
        try {
            assertEquals("got", holder.inputStream.bufferedReader().readLine())
            suspend fun times(what: String, n: Int, run: suspend () -> NetAnswer): NetAnswer {
                r.net.sent.clear()
                return run().also { assertEquals(n, r.net.sent.count { c -> c.startsWith(what) }, what) }
            }
            assertEquals(1, r.list().devices.size, "reading needs no lock")
            assertEquals(NetReason.BUSY, times("on", 1) { r.on().answer }.reason)
            assertEquals(NetReason.BUSY, times("pair", 3) { assertIs<PairEnd.Stopped>(a.pair()).answer }.reason)
            assertEquals(NetReason.BUSY, times("revoke", 3) { r.admin().revoke(ra.dev, ra.ownPin).answer }.reason)
            assertEquals(NetAction.UNKNOWN, times("off", 2) { r.admin().off().also { assertEquals("closed crd-net.off", it.now!!.entry) }.answer }.action)
            assertEquals(NetAction.UNKNOWN, times("reset", 1) { r.admin().reset().also { assertEquals(1, it.now!!.devices.size) }.answer }.action)
        } finally {
            holder.outputStream.close() // ends `read`, the shell and with it the lock
            holder.waitFor()
        }
        assertEquals(NetResult.OFF, r.admin().off().answer.result)
    }
}
