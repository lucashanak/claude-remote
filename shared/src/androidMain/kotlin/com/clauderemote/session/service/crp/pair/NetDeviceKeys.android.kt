package com.clauderemote.session.service.crp.pair

private val KEYS = HeldDeviceKeys(androidDeviceKeys())

internal actual fun netDeviceKeys(): DeviceKeys = KEYS
