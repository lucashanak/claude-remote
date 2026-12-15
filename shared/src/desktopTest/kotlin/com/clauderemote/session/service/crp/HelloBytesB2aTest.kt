package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpConnection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * D18 class (c), K0.1: the HELLO of a connection WITHOUT stream handlers is, byte for byte, the HELLO of B2a — `feats` is exactly
 * `["rpc.exec"]`, there is no `resume` key (not even `{}`) and nothing else was added. The expected bytes are written out here
 * (frame = u32 length, type 0x01, flags 0, u16 header length, the canonical header), taken from the B2a code at C0i and not
 * computed by the code under test: a mutant that adds a key, a stream feat or an empty `resume` changes them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HelloBytesB2aTest {
    private val expectedHeader = (
        """{"app":"1.0.600","att":1,"dev":"android-706cbd7b","feats":["rpc.exec"],"fg":true,"ie":"5f1c0e9a7b3d2c41",""" +
            """"link":"ce956e9f24f8d4b3","maxFrame":1048576,"pingMs":15000,"proto":[1]}"""
        ).toByteArray(Charsets.UTF_8)

    private fun expectedFrame(): ByteArray {
        val bodyLen = 4 + expectedHeader.size
        return byteArrayOf(
            (bodyLen ushr 24).toByte(), (bodyLen ushr 16).toByte(), (bodyLen ushr 8).toByte(), bodyLen.toByte(),
            0x01, 0x00, (expectedHeader.size ushr 8).toByte(), expectedHeader.size.toByte(),
        ) + expectedHeader
    }

    @Test fun withoutHandlersTheHelloIsTheB2aHelloByteForByte() = runTest {
        val fake = FakeCrd()
        val conn = CrpConnection(
            serverId = "srv-1", transport = fake, store = FakeAttemptStore(), dev = "android-706cbd7b", app = "1.0.600",
            scope = backgroundScope, io = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime },
            random = Random(7), log = {},
        )
        conn.start()
        val hello = fake.next().expect(CrpType.HELLO)
        assertFalse("resume" in hello.header, "no resume key, not even {}")
        assertEquals(
            setOf("app", "att", "dev", "feats", "fg", "ie", "link", "maxFrame", "pingMs", "proto"), hello.header.keys, "no key was added",
        )
        assertContentEquals(expectedFrame(), CrpCodec.encode(CrpType.HELLO, hello.header))
    }
}
