package com.clauderemote.session.service.crp.pair

/** The key of this device as this platform keeps it; the same instance for every caller of the process. Blocks when used, not here. */
internal expect fun netDeviceKeys(): DeviceKeys

/** Reads [from] until there is a [DeviceKeyState.Ready] and then keeps that one. A failure or a missing key is asked for again every time. */
internal class HeldDeviceKeys(private val from: DeviceKeys) : DeviceKeys {
    private var ready: DeviceKeyState.Ready? = null

    @Synchronized
    override fun read(): DeviceKeyState = ready ?: held(from.read())

    @Synchronized
    override fun create(): DeviceKeyState = ready ?: held(from.create())

    @Synchronized
    override fun replace(): DeviceKeyState {
        ready = null // whatever becomes of it, the old one may be gone
        return held(from.replace())
    }

    private fun held(state: DeviceKeyState): DeviceKeyState = state.also { ready = it as? DeviceKeyState.Ready }
}
