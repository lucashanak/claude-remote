package com.clauderemote.ui

import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.FakeNet
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.MemoryKeys
import com.clauderemote.session.service.crp.pair.MemoryStore
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetCommands
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetPairingService
import com.clauderemote.session.service.crp.pair.PairEnd
import com.clauderemote.session.service.crp.pair.PairQuestions
import com.clauderemote.session.service.crp.pair.PairingStore
import com.clauderemote.session.service.crp.path.NetPathControl
import com.clauderemote.session.service.crp.path.NetPathState
import com.clauderemote.session.service.crp.path.NetPathWhy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** The screen of direct connections over the real service and a server in memory. Every rig has a server of its own: the service keeps some things for the process. */
internal class NetScreenRig(host: String = "10.0.0.5", name: String = "atlas") {
    val id = "net-${IDS.incrementAndGet()}"
    val server = SshServer(id = id, name = name, host = host, username = "dev")
    val net = FakeNet().also { it.hostKey = SSH }
    val store = MemoryStore()
    val keys = MemoryKeys()
    @Volatile var savedSsh: String? = SSH
    val told: MutableList<String> = Collections.synchronizedList(ArrayList())
    val logged: MutableList<String> = Collections.synchronizedList(ArrayList())
    val path = MutableStateFlow(NetPathState(null, NetPathWhy.NONE, 0))
    private val control = object : NetPathControl {
        override fun state(serverId: String) = path
        override suspend fun recheck(serverId: String, denied: Boolean) { told += if (denied) "denied" else "recheck" }
        override suspend fun reconnect(serverId: String) { told += "reconnect" }
        override suspend fun userDecided(serverId: String) { told += "decided" }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val records = PairingStore(store, "install-$id") { savedSsh }
    val dev get() = records.dev(id)
    val service = NetPairingService(keys, records, { savedSsh }, net, control, log = { logged += it })
    val commands = NetCommands(service, scope)

    fun flags(net: Boolean = true, crd: Boolean = true) {
        CommFlags.set(CommFlags.raw().copy(crdServers = if (crd) setOf(id) else emptySet()))
        CommFlags.applyServerOn(id, if (net) setOf(CommFlags.CRD_NET) else emptySet())
    }

    fun compared() = service.compared(id, SSH, ComparedWith.CONSOLE)

    suspend fun paired() {
        compared()
        check(service.pair(id, "Phone", NoQuestions) is PairEnd.Paired)
        net.sent.clear(); told.clear()
    }

    fun why(why: NetPathWhy) { path.value = NetPathState(null, why, 0) }

    /** A list of the server with [change] made to the one it would give. */
    fun listed(change: (String) -> String) { net.answer = { _, cmd -> if (cmd == "list") change(LIST.format(net.devices.joinToString("") { "CRD_NET_DEVICE ${it.pin} ${it.dev} ${it.added} ${it.name}\n" })) else null } }

    fun close() = scope.cancel()

    private object NoQuestions : PairQuestions {
        override suspend fun compared(fingerprint: String): ComparedWith? = error("asked")
        override suspend fun newKey(why: KeyFail) = error("asked")
        override suspend fun name(name: String): String? = error("asked")
        override suspend fun replacesOld(old: NetDevice): Boolean? = error("asked")
        override suspend fun pairAnyway(now: NetAnswer) = error("asked")
    }

    companion object {
        private val IDS = AtomicInteger()
        const val SSH = "SHA256:AnInventedFingerprintOfTheUsualLength000000"
        val OLD = NetDevice("0f".repeat(32), "d-old", 1_798_675_200, "Old phone")
        private val LIST = "CRD_NET listed\nCRD_NET_PIN ${"c5".repeat(32)}\nCRD_NET_ADDR 10.0.0.5:8443\n%sCRD_NET_SWITCH -\nCRD_NET_ENTRY ready\n" +
            "CRD_NET_FILES dir=ok on=ok off=absent crd-off=absent key=ok devices=ok\nCRD_END\n"
    }
}
