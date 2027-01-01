package com.clauderemote.session.service.crp.pair

/** What this device is called: the model of the phone, the host name of the computer. Raw, see [NetInput.cleanName]; may block. */
internal expect fun deviceName(): String
