package com.clauderemote.session.service.crp.pair

import java.nio.file.Path

private val KEYS = HeldDeviceKeys(FileDeviceKeys(Path.of(System.getProperty("user.home"), ".claude-remote", "net-device.key")))

internal actual fun netDeviceKeys(): DeviceKeys = KEYS
