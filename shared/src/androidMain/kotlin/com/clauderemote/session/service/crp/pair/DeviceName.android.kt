package com.clauderemote.session.service.crp.pair

internal actual fun deviceName(): String = android.os.Build.MODEL.orEmpty()
