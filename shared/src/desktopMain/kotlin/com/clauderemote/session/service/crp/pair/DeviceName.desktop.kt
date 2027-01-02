package com.clauderemote.session.service.crp.pair

import java.net.InetAddress

internal actual fun deviceName(): String = try {
    InetAddress.getLocalHost().hostName.substringBefore('.')
} catch (_: java.io.IOException) {
    "" // a computer that cannot resolve its own name
}
