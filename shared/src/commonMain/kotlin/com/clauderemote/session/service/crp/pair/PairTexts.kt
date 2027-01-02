package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.path.NetPathWhy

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
    const val REPLACES_OLD_PAUSE =
        "If you use both, what runs over crd pauses for a moment: the app waits until input sent under the old name can no longer arrive."
    const val PAIR_ANYWAY =
        "The server's list of devices or its network key has changed meanwhile, maybe because somebody removed a device, " +
            "or switched direct connections on or reset them. Look at the list. Pair this device all the same?"
    const val PAIR_ANYWAY_UNSEEN =
        "The server's list of devices cannot be read right now, and somebody may have removed this device from it meanwhile. " +
            "Pair this device all the same?"
    const val NEW_KEY =
        "The key of this device cannot be read. Make a new one? Every server this device is paired with will have to be " +
            "paired again."

    const val COMPARE_FIRST = "Compare the fingerprint first."
    const val COMPARE_AGAIN = "Nothing was sent. Compare the fingerprint again."
    const val COMPARE_NOT = "Nothing was sent. Compare the fingerprint at the server first."
    const val NO_SSH_KEY = "No SSH key of this server is saved on this device. Open a session on this server first."
    const val FORGET_NOTE = "“Forget” is for this device only: the server goes on listing it, and lets it in, until you remove it below."
    const val FORGET_LAST = "Close the entry first, if it is open: without “crd-net” this screen is no longer offered here once the pairing is forgotten."
    const val FORGET_FAILED = "Not saved. The pairing stays as it was."
    const val DELETE_NOTE =
        "This device is paired for direct connections. Deleting the server here does not take it off the server's list: to do that, " +
            "remove it under “Direct connection” first."
    const val NO_USE = "It is not opened while this app would not use it, see above."
    const val OPEN_UNUSED = "The entry is open, but this app does not use it. Close it unless another device needs it."
    const val PAIRED_MOVES = "Paired. Switching to the direct connection…"
    const val PAIRED_ENDS = "Paired. Finishing…"
    const val PAIR_UNUSED = "Pairing would open the entry, and this app would not use it, see above."
    const val PAIR_UNREAD = "If the entry waits for its first device, pairing opens its port."

    /** What pairing does to an entry that [waits] at [addr]. */
    fun pairOpens(addr: String?): String = if (addr == null) "Pairing opens the entry on the server." else
        "Pairing opens port ${addr.substringAfter(':')} on ${addr.substringBefore(':')}: the entry waits for its first device."

    const val LAST_KNOWN = "Last known: "
    const val LIST_UNREAD = "The list cannot be read."

    /** What the user agrees to before a port opens. */
    fun open(addr: String): String = "Open port ${addr.substringAfter(':')} on ${addr.substringBefore(':')}? Every device on that network will be able " +
        "to reach it. Only paired devices get in, and a paired device can do everything you can."
    const val OPEN_MOVES = "The address changes: the other paired devices stay on SSH until this screen was opened on each of them."
    const val OPEN_TAILSCALE =
        "Addresses from 100.64.0.0 to 100.127.255.255 usually belong to Tailscale: that is not your home network but every device of your tailnet, wherever it is."
    const val OPEN_TAILSCALE_YES = "Open it to that whole network"
    const val ADDR_LOOPBACK = "This address leads from every device to itself: nobody else could reach the server there. Enter its address in your home network."

    fun remove(name: String, own: Boolean): String = "“$name” loses its direct connection within a second. Its SSH login stays." +
        if (own) " This is the device you are using. If you saved this server twice, the other entry loses its direct connection too." else ""

    /** The order matters: with SSH still open, whoever holds the phone could pair it again. */
    val LOST_DEVICE = listOf(
        "First cancel its SSH login: remove its key from authorized_keys on the server, and change the password if it had " +
            "one. If your devices share one login, change it on all of them. Removing the device here is not enough.",
        "Then remove the device from the list of paired devices.",
        "Then go through both lists, the paired devices and authorized_keys, for entries you do not know. Work started " +
            "before (tmux, scheduled jobs) keeps running: look for it as well.",
    )
    const val REVOKED = "Removed. Its direct connections end within a second. Its SSH login still works until you cancel it."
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
        return when {
            // the files are in order; whether the port answers, or the address is the server's at all, they do not tell
            now.entry == "ready" -> "The entry is set up, for $n paired ${if (n == 1) "device" else "devices"}. $REACHED"
            n == 0 && waits(now) -> "The entry is set up. No device is paired yet: pair this one next. $REACHED"
            else -> "The switch is on, but the entry stays closed: ${closed(now)}."
        }
    }

    private const val REACHED = "Whether it can be reached shows once a device connects directly."

    /** The entry is set up and opens with the first pairing. */
    fun waits(list: NetAnswer): Boolean = list.entry == "closed no-devices" || (list.entry == "closed devices" && list.files["devices"] == "missing")

    /** Why there is no list: a read changes nothing, so the words about an unknown outcome of a command are not for it. */
    fun unread(list: NetAnswer): String =
        if (list.result == NetResult.UNKNOWN) "The server gave no usable answer. Read the list again." else of(list)

    /** The state of the server's entry, as its [list] has it. */
    fun entry(list: NetAnswer): String = when {
        list.result != NetResult.LISTED -> "State unknown."
        list.entry == "ready" -> "Open at ${list.addr ?: "an unknown address"}."
        waits(list) -> "Set up, waiting for the first device."
        list.entry == "closed crd-net.on" && list.files["on"] != "bad" -> "Closed."
        else -> "Closed: ${closed(list)}."
    }

    private fun closed(list: NetAnswer): String {
        fun file(name: String) = if (list.files[name] == "missing") "is missing" else "cannot be used"
        return when (val why = list.entry?.removePrefix("closed ")) {
            "crd-net.off" -> "direct connections are switched off on the server"
            "crd.off" -> "crd is switched off on the server"
            "crd-net.on" -> "the saved address ${file("on")}"
            "server.key" -> "the server's network key ${file("key")}"
            "devices" -> "the server's list of devices ${file("devices")}"
            "no-devices" -> "no device is paired"
            "bad-dir" -> "the crd directory on the server has a wrong owner or rights"
            "switch-error" -> "the server cannot tell whether it is switched off"
            else -> "the server says “$why”"
        }
    }

    /** What carries the connection of the app to crd, and why: the first thing the screen says. [crdOn] = "Use crd" is on here; [now] null = still being read. */
    fun path(why: NetPathWhy, crdOn: Boolean, now: NetPairingState?): String = when (why) {
        NetPathWhy.DIRECT -> "Connected directly."
        NetPathWhy.FLAG_OFF -> if (crdOn) {
            "Not used: “crd-net” is not in ~/.claude-remote/client-flags.json on the server. A change there is noticed within 10 minutes."
        } else {
            "Not used: “Use crd” is off for this server on this device."
        }
        NetPathWhy.NOT_PAIRED -> when {
            now == null -> "Reading the pairing…"
            now.paired == NetPaired.NO -> "This device is not paired."
            now.paired == NetPaired.UNCHECKED -> UNCHECKED
            now.paired == NetPaired.UNSUPPORTED -> UNSUPPORTED
            now.paired == NetPaired.LAPSED || now.void -> "The pairing is no longer valid."
            now.record?.on == false -> "Switched off on this device."
            else -> WAITS
        }
        NetPathWhy.WAITS -> if (now?.void == true) "The pairing is no longer valid." else WAITS
        NetPathWhy.UNREACHABLE -> "Nobody answered at the server's address. Using SSH. Are you on the home network? If so, check the address of the entry below and the server's firewall."
        NetPathWhy.TURNED_AWAY -> "Something answered there, but did not accept this device. Using SSH for a while."
        NetPathWhy.OTHER_KEY -> "Another machine answered at this address. Using SSH."
        NetPathWhy.FELL -> "The direct connection dropped repeatedly. Using SSH for a while."
        NetPathWhy.UNSUPPORTED -> UNSUPPORTED
        NetPathWhy.NONE -> "No connection since the app started."
    }

    private const val WAITS = "Paired. Using SSH for now; the app switches over when nothing is in progress, or at the next connection."
    private const val UNSUPPORTED = "This device cannot connect directly (Android 10 or newer is needed)."
    private const val UNCHECKED = "The pairing cannot be checked right now. Try again later."

    /** What the pairing of this device is worth. Never "fine" without the server's word; [fresh] = that word is of now. */
    fun pairing(now: NetPairingState, fresh: Boolean): String = when (now.paired) {
        NetPaired.NO -> "This device is not paired."
        NetPaired.LAPSED -> "The pairing is no longer valid. Pair again."
        NetPaired.UNCHECKED -> UNCHECKED
        NetPaired.UNSUPPORTED -> UNSUPPORTED
        NetPaired.YES -> when (now.check) {
            PairingCheck.HOLDS -> if (fresh) "Paired; the server lists this device." else "Paired. Last known: the server lists this device."
            PairingCheck.OTHER_KEY, PairingCheck.NOT_LISTED -> "Saved here, but the server no longer accepts it. Pair again."
            PairingCheck.UNKNOWN, null -> "Paired. Not checked since the app started."
        }
    }

    /** Null = it was done; the switch shows it. */
    fun of(saved: NetSaved): String? = when (saved) {
        NetSaved.DONE -> null
        NetSaved.NOT_PAIRED -> "There is no pairing that counts. Pair this device."
        NetSaved.UNCHECKED -> UNCHECKED
        NetSaved.NOT_SAVED -> "Not saved. The switch stays as it was."
        NetSaved.OVERTAKEN -> "Switched off or forgotten meanwhile."
    }

    fun of(answer: NetAnswer): String = when (answer.result) {
        NetResult.PAIRED, NetResult.REPLACED -> "The server lists this device."
        NetResult.ON -> "The entry is switched on. How many devices can connect is not known: look at the list."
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
        NetResult.NOT_SENT -> "No SSH connection to the server; nothing was sent. Open a session on this server first."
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
        NetReason.BAD_ADDR -> "Enter an address of your home network with a port, for example 10.0.0.5:8443."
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
