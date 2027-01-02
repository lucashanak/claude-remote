package com.clauderemote.session.service.crp.pair

import com.clauderemote.connection.HostKeyPins
import com.clauderemote.connection.PinnedHostKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When a saved pairing counts and when it does not. */
class PairingStoreTest {
    private val store = MemoryStore()
    private var ssh: String? = "SHA256:one"
    private val records = PairingStore(store, "install/1", { ssh })
    private val key = newKey()
    private val pin = "ab".repeat(32)
    private val record = PairingRecord(
        server = "s", ssh = "SHA256:one", pin = pin, addr = "10.0.0.1:1", dev = "d", ownPin = key.pin, on = true,
        comparedWith = ComparedWith.DEVICE, comparedAt = 9,
    )
    private val raw get() = store.map.getValue(PairingStore.key("s"))
    private fun put(text: String) { store.map[PairingStore.key("s")] = text }
    private fun PairingStore.save(r: PairingRecord) = save(r, changes(r.server))

    @Test
    fun aRecordCountsOnlyUnderTheSshKeyItWasMadeUnder() {
        assertTrue(records.save(record))
        assertEquals(record, records.paired("s", key))
        assertFalse(records.lapsed("s", key))
        for (other in listOf("SHA256:two", null)) {
            ssh = other
            assertNull(records.paired("s", key))
            assertEquals((other != null) to (other == null), records.lapsed("s", key) to records.unchecked("s", key))
            assertFalse(records.setOn("s", key, true))
        }
        assertNull(records.paired("t", key))
        assertFalse(records.lapsed("t", key))
    }

    @Test
    fun acceptingAnotherSshKeyInTheEditorEndsThePairing() {
        val pins = HostKeyPins(store)
        fun blob(c: Char) = PinnedHostKey.of(byteArrayOf(0, 0, 0, 1, c.code.toByte()))
        val live = PairingStore(store, "i", { pins.saved(it)?.fingerprint })
        pins.accept("s", "S", "h:22", blob('a'))
        live.save(record.copy(ssh = blob('a').fingerprint))
        assertNotNull(live.paired("s", key))
        pins.accept("s", "S", "h:22", blob('b'))
        assertNotNull(live.paired("s", key), "a refused key changes nothing")
        pins.trust(pins.mismatch("s")!!)
        assertNull(live.paired("s", key))
    }

    @Test
    fun aRecordWithoutItsKeyIsNoPairing() {
        records.save(record)
        assertFalse(records.unchecked("t", DeviceKeyState.Failed(KeyFail.IO)), "there is nothing to check")
        for (state in listOf(DeviceKeyState.Missing, DeviceKeyState.Unsupported, DeviceKeyState.Failed(KeyFail.IO), DeviceKeyState.Failed(KeyFail.RIGHTS), newKey())) {
            assertNull(records.paired("s", state))
            val passing = state == DeviceKeyState.Failed(KeyFail.IO)
            assertEquals(!passing to passing, records.lapsed("s", state) to records.unchecked("s", state), state.toString())
            assertFalse(records.setOn("s", state, true), "nothing was switched, so it is not said")
        }
        assertEquals(record, records.paired("s", key))
    }

    @Test
    fun switchingOffNeedsNoKey() {
        assertFalse(records.setOn("s", key, false), "nothing to switch")
        for (state in listOf(DeviceKeyState.Missing, DeviceKeyState.Failed(KeyFail.KEYSTORE), newKey(), key)) {
            for (now in listOf("SHA256:one", "SHA256:two", null)) {
                records.save(record)
                ssh = now
                assertTrue(records.setOn("s", state, false))
                ssh = "SHA256:one"
                assertEquals(record.copy(on = false), records.paired("s", key), "still off once the key can be read again")
            }
        }
    }

    @Test
    fun aDeviceThatIsNotListedIsToldAndKeepsItsRecord() {
        records.save(record)
        val own = NetDevice(key.pin, "d", 1, "x")
        val ok = mapOf("key" to "ok", "dir" to "ok", "devices" to "ok")
        fun check(devices: List<NetDevice>, files: Map<String, String> = ok, p: String = pin) =
            records.refresh("s", key, NetAnswer(NetResult.LISTED, pin = p, addr = "10.0.0.2:2", devices = devices, files = files, server = "s"))
        val others = listOf(own.copy(pin = pin), own.copy(dev = "e"))
        for (d in listOf(emptyList(), others)) assertEquals(PairingCheck.NOT_LISTED, check(d))
        assertEquals(PairingCheck.NOT_LISTED, check(emptyList(), ok + ("devices" to "missing")))
        assertEquals(PairingCheck.OTHER_KEY, check(emptyList(), p = "cd".repeat(32)))
        assertEquals(record, records.paired("s", key), "nothing is written, nothing is removed")
        for (unread in listOf("dir", "devices")) assertEquals(PairingCheck.HOLDS, check(emptyList(), ok + (unread to "bad")), "a list that cannot be read is not empty")
        assertEquals(PairingCheck.HOLDS, check(others + own))
    }

    @Test
    fun aListOfAnotherServerOrUnderAnotherSshKeySaysNothing() {
        records.save(record)
        val list = NetAnswer(NetResult.LISTED, pin = pin, addr = "10.0.0.2:2", server = "s")
        for (other in listOf("t", null)) for (p in listOf(pin, "cd".repeat(32))) {
            assertEquals(PairingCheck.UNKNOWN, records.refresh("s", key, list.copy(server = other, pin = p)))
        }
        assertEquals(record, records.paired("s", key), "and its address is not taken over")
        ssh = "SHA256:two"
        assertEquals(PairingCheck.UNKNOWN, records.refresh("s", key, list))
        ssh = "SHA256:one"
        assertEquals(PairingCheck.HOLDS, records.refresh("s", key, list))
    }

    @Test
    fun forgettingEndsAlsoWhatThisVersionCannotRead() {
        records.save(record)
        val later = raw.replace("\"v\":1", "\"v\":2")
        for (text in listOf(later, "x")) {
            put(text)
            records.forget("s")
            assertFalse(pin in raw)
            assertEquals("install1", records.dev("s"))
        }
        records.forget("t")
        assertEquals(1, store.map.size, "nothing is written for a server that has no entry")
    }

    @Test
    fun aDamagedOrLaterRecordIsNoPairing() {
        records.save(record)
        val good = raw
        assertTrue("\"v\":1" in good)
        val bad = listOf(
            "", "x", "{}", "null", good.dropLast(5), good.replace("\"v\":1", "\"v\":2"), good.replace("{\"v\"", "{\"more\":1,\"v\""),
            good.replace(pin, "zz"), good.replace("10.0.0.1:1", "host:1"), good.replace("\"d\"", "\"a b\""),
            good.replace("DEVICE", "MOON"), good.replace("\"s\"", "\"t\""), good.replaceFirst("\"d\"", "\"e\""),
        )
        for (b in bad) {
            assertTrue(b != good)
            put(b)
            assertNull(records.paired("s", key), b)
            assertEquals("install1", records.dev("s"))
        }
        put(good)
        assertEquals(record, records.paired("s", key))
        assertFailsWith<IllegalArgumentException> { records.save(record.copy(pin = "zz")) }
    }

    @Test
    fun aListRenewsTheAddressAndNeverThePin() {
        fun list(p: String?, addr: String?, keyFile: String = "ok") =
            NetAnswer(NetResult.LISTED, pin = p, addr = addr, files = mapOf("key" to keyFile), server = "s")
        assertEquals(PairingCheck.UNKNOWN, records.refresh("s", key, list(pin, "10.0.0.2:2")))
        records.save(record)
        assertEquals(PairingCheck.HOLDS, records.refresh("s", key, list(pin, "10.0.0.2:2")))
        assertEquals("10.0.0.2:2", records.paired("s", key)!!.addr)
        assertEquals(PairingCheck.HOLDS, records.refresh("s", key, list(pin, null)))
        assertEquals(PairingCheck.OTHER_KEY, records.refresh("s", key, list("cd".repeat(32), "10.0.0.9:3")))
        assertEquals(PairingCheck.OTHER_KEY, records.refresh("s", key, list(null, null, "missing")))
        assertEquals(PairingCheck.UNKNOWN, records.refresh("s", key, list(null, null, "bad")), "nothing says that the key is another one")
        assertEquals(PairingCheck.UNKNOWN, records.refresh("s", key, NetAnswer.UNKNOWN))
        assertEquals(record.copy(addr = "10.0.0.2:2"), records.paired("s", key))
    }

    @Test
    fun switchingForgettingAndTheName() {
        assertEquals("install1", records.dev("s"))
        records.save(record)
        assertEquals("d", records.dev("s"))
        assertTrue(records.setOn("s", key, false))
        assertEquals(record.copy(on = false), records.paired("s", key))
        records.forget("s")
        assertNull(records.paired("s", key))
        assertFalse(records.lapsed("s", key))
        assertEquals("d", records.dev("s"), "the server still knows the unfinished work by this name")
        assertEquals("install1", records.dev("t"))
    }

    @Test
    fun aPairingThatWasOvertakenIsNotWritten() {
        records.save(record)
        val screen = PairingStore(store, "install/1", { ssh }) // another one over the same store, as after a recreated activity
        for (act in listOf({ screen.setOn("s", key, false); Unit }, { screen.forget("s") })) {
            val since = records.changes("s")
            act()
            val was = raw
            assertFalse(records.save(record, since))
            assertEquals(was, raw)
        }
        assertTrue(records.save(record, records.changes("s")))
    }

    @Test
    fun aWriteThatFailsIsToldAndChangesNothing() {
        records.save(record)
        store.failWrites = true
        assertFailsWith<java.io.IOException> { records.save(record.copy(on = false)) }
        assertFailsWith<java.io.IOException> { records.setOn("s", key, false) }
        assertEquals(record, records.paired("s", key))
    }
}
