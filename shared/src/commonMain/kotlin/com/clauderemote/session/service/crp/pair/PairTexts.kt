package com.clauderemote.session.service.crp.pair

/** What the user reads about direct connections, in one place; the screens only lay it out. */
internal object PairTexts {
    const val WHAT_IT_GIVES =
        "Lets this device reach crd on the server directly, without SSH. For now the gain is small: mainly, crd survives " +
            "an SSH outage. A paired device can do everything on the server that you can."

    const val COMPARE =
        "Is this the fingerprint of your server? Read it directly on the server (its own screen, or the console of its host), " +
            "not in this app and not over SSH from the same network: whoever pretended to be your server would show you " +
            "their own. On the server run: for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf \$f; done"
    const val COMPARED_CONSOLE = "Yes, I read it on the server"
    const val COMPARED_DEVICE = "Yes, it matches another device that I compared at the server myself"
    const val COMPARED_NO = "No, or I cannot tell"
    const val COMPARE_WHY =
        "Without the comparison you would not find out that someone was pretending to be your server already at the first " +
            "connection. Another device helps only if you compared that one at the server yourself."

    const val REPLACES_OLD = "Another device is paired with this server under the same name. Does this device replace it there?"
    const val REPLACES_OLD_YES = "Yes, replace it (the old one loses its direct connection; its SSH login stays)"
    const val REPLACES_OLD_NO = "No, I use both (this device gets a name of its own, on this server only)"
    const val PAIR_ANYWAY =
        "The server's list of devices or its network key has changed meanwhile, maybe because somebody removed a device, " +
            "or switched direct connections on or reset them. Look at the list. Pair this device all the same?"
    const val PAIR_ANYWAY_UNSEEN =
        "The server's list of devices cannot be read right now, and somebody may have removed this device from it meanwhile. " +
            "Pair this device all the same?"
    const val NEW_KEY =
        "The key of this device cannot be read. Make a new one? Every server this device is paired with will have to be " +
            "paired again."

    /** The order matters: with SSH still open, whoever holds the phone could pair it again. */
    val LOST_DEVICE = listOf(
        "First cancel its SSH login: remove its key from authorized_keys on the server, and change the password if it had " +
            "one. If your devices share one login, change it on all of them. Removing the device here is not enough.",
        "Then remove the device from the list of paired devices.",
        "Then go through both lists, the paired devices and authorized_keys, for entries you do not know. Work started " +
            "before (tmux, scheduled jobs) keeps running: look for it as well.",
    )
    const val REVOKED = "Removed. Its direct connections end within a second. Its SSH login still works until you cancel it."
    const val NEW_DEVICE_NOTICE = "New paired device. This notice guards against a mistake, not against an attacker."
    const val RESET_WARNING = "Deletes the server's network key and all paired devices. Every device has to be paired again."

    fun pairAnyway(now: NetAnswer): String = if (now.devicesKnown) PAIR_ANYWAY else PAIR_ANYWAY_UNSEEN

    fun of(end: PairEnd): String = when (end) {
        is PairEnd.Paired -> "This device is paired." + end.stays?.let {
            " But the server knew it under another name already, so “${it.name}” was not replaced and still has its access. " +
                "Remove it from the list of paired devices if it should not."
        }.orEmpty()
        PairEnd.Cancelled -> "Cancelled. The server may already list this device: check the paired devices, or pair again."
        PairEnd.NoSshKey -> "No SSH key of this server is saved. Connect to it over SSH first."
        PairEnd.SshChanged -> "The saved SSH key of this server has changed. Compare it again, then pair. The server may already list this device."
        is PairEnd.NoKey -> if (end.state == DeviceKeyState.Unsupported) {
            "This system cannot hold a device key (Android 10 or newer is needed). The app stays on SSH."
        } else {
            "The key of this device cannot be made or read right now. Try again, or restart the device. The app stays on SSH."
        }
        PairEnd.AlreadyRunning -> "A pairing with this server is already running."
        is PairEnd.Overtaken -> "Direct connections to this server were switched off or removed on this device meanwhile, so it was not " +
            "paired. " + if (end.sent) "The server may list it: check the paired devices." else "This pairing changed nothing on the server."
        PairEnd.NotSettled -> "Unfinished work under the old device name could not be closed. Nothing was changed; try again later."
        PairEnd.NotSaved -> "The pairing could not be saved on this device. Pair again."
        is PairEnd.Stopped -> of(end.answer)
    }

    /** After `on` the list says who can get in; every other command speaks for itself. */
    fun of(outcome: NetOutcome): String {
        val now = outcome.now?.takeIf { outcome.answer.result == NetResult.ON && it.devicesKnown } ?: return of(outcome.answer)
        val n = now.devices.size
        return "Direct connections are switched on. " + when {
            now.entry == "ready" -> if (n == 1) "1 paired device can connect now." else "$n paired devices can connect now."
            n == 0 && (now.entry == "closed devices" || now.entry == "closed no-devices") -> "No device is paired yet; the first one paired can connect at once."
            else -> "The entry is still closed (${now.entry?.removePrefix("closed ")}); $n paired: they can connect once that is put right."
        }
    }

    fun of(answer: NetAnswer): String = when (answer.result) {
        NetResult.PAIRED, NetResult.REPLACED -> "The server lists this device."
        NetResult.ON -> "Direct connections are switched on. How many devices can connect is not known: look at the list."
        NetResult.OFF -> "Direct connections are switched off."
        NetResult.LISTED -> "The list was read."
        NetResult.REVOKED -> REVOKED
        NetResult.GONE -> "The device was not on the list any more. Its SSH login still works until you cancel it."
        NetResult.RESET -> "Direct connections are off, all pairings are void."
        NetResult.UNKNOWN -> "It is not known whether this took effect; it may still do so. " + when (answer.detail) {
            null -> ""
            NetReason.BUSY -> "Another command is just running on the server and may still change the outcome. "
            else -> "The server says: ${answer.detail.word}. "
        } + "Look at the list, then decide."
        NetResult.UNSUPPORTED -> "crd on this server does not know direct connections. Install or update crd first."
        NetResult.NOT_SENT -> "No SSH connection to the server; nothing was sent."
        NetResult.SSH_CHANGED -> "The saved SSH key of this server has changed; nothing was sent. Compare it again."
        NetResult.OTHER_HOST_KEY -> "The open SSH connection was made under another key than the one you compared; nothing was sent. " +
            "Disconnect from this server, connect again and retry."
        NetResult.REFUSED -> answer.reason?.let(::of).orEmpty()
    }

    private fun of(reason: NetReason): String = when (reason) {
        NetReason.USAGE, NetReason.BAD_INPUT -> "crd on the server did not understand the command. Update crd or the app."
        NetReason.NO_HOME -> "The home directory on the server is not that of the user."
        NetReason.INCOMPLETE -> "The server did not get the whole command. Nothing was changed; try again."
        NetReason.BAD_NAME -> "This name is not allowed. Enter another one, at most 128 bytes, without invisible characters."
        NetReason.BAD_ADDR -> "Enter an address of your home network with a port, for example 192.168.1.10:8443."
        NetReason.NOT_SET_UP -> "Direct connections are not switched on at the server yet. Switch them on first."
        NetReason.KEY_LOST -> "The server lost its network key. Reset direct connections there, then pair every device again."
        NetReason.BAD_KEY -> "The server's network key cannot be used. Nothing was changed; only a reset deletes it."
        NetReason.BAD_LIST -> "The server's list of devices cannot be used. Nothing was changed; only a reset deletes it."
        NetReason.BAD_DIR -> "The crd directory on the server has a wrong owner or rights. Nothing was changed."
        NetReason.BAD_FILE -> "A directory stands in the place of one of crd's files. Remove it by hand on the server."
        NetReason.DEV_TAKEN -> REPLACES_OLD
        NetReason.KEY_TAKEN -> "The server lists the key of this device under another name. Nothing was changed."
        NetReason.CHANGED -> "The state on the server has changed meanwhile. Read the list again, then decide."
        NetReason.FULL -> "The list of devices is full. Remove one first."
        NetReason.BUSY -> "Another command is running on the server. Nothing was changed; try again."
        NetReason.IO -> "The server could not read or write its files. After removing or switching off: the access may still exist."
    }
}
