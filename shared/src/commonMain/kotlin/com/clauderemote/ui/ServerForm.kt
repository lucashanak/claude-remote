package com.clauderemote.ui

import com.clauderemote.model.AuthMethod
import com.clauderemote.model.PortForward
import com.clauderemote.model.ServerTransport
import com.clauderemote.model.SshServer
import com.clauderemote.storage.ServerStorage

/** A field of the server editor that can hold up Save. */
internal enum class ServerField(val advanced: Boolean = false) {
    NAME, HOST, PORT, USERNAME, FORWARD_LOCAL(advanced = true), FORWARD_REMOTE(advanced = true)
}

/** Everything the server editor holds, the snippet and the forward typed but not added yet included. */
internal data class ServerForm(
    val name: String = "",
    val host: String = "",
    val port: String = "22",
    val username: String = "",
    val authMethod: AuthMethod = AuthMethod.PASSWORD,
    val password: String = "",
    val privateKey: String = "",
    val preferMosh: Boolean = false,
    val preferEternal: Boolean = false,
    val defaultFolder: String = "~",
    val startupCommand: String = "",
    val snippets: List<String> = emptyList(),
    val newSnippet: String = "",
    val portForwards: List<PortForward> = emptyList(),
    val newForwardLocal: String = "",
    val newForwardRemote: String = "",
    val useCloudflareProxy: Boolean = false,
    val cloudflareToken: String = "",
    val tailscaleHost: String = "",
    val transport: ServerTransport = ServerTransport.CLOUDFLARE,
) {
    /** What keeps the form from being saved, by field; empty = it can be saved. */
    fun errors(): Map<ServerField, String> = buildMap {
        if (name.isBlank()) put(ServerField.NAME, REQUIRED)
        if (host.isBlank()) put(ServerField.HOST, REQUIRED)
        if (username.isBlank()) put(ServerField.USERNAME, REQUIRED)
        if (portOf(port) == null) put(ServerField.PORT, PORT_RANGE)
        if (newForwardLocal.isNotBlank() || newForwardRemote.isNotBlank()) {
            if (portOf(newForwardLocal) == null) put(ServerField.FORWARD_LOCAL, PORT_RANGE)
            if (portOf(newForwardRemote) == null) put(ServerField.FORWARD_REMOTE, PORT_RANGE)
        }
    }

    /** The forward being typed, once both its ports are valid. */
    fun typedForward(): PortForward? {
        return PortForward(localPort = portOf(newForwardLocal) ?: return null, remotePort = portOf(newForwardRemote) ?: return null)
    }

    /** [base] (null = a new server) with the edited fields; every field the editor does not show stays as it was. */
    fun toServer(base: SshServer?): SshServer =
        (base ?: SshServer(id = ServerStorage.newServerId(), name = "", host = "", username = "")).copy(
            name = name.trim(),
            host = host.trim(),
            port = portOf(port) ?: 22,
            username = username.trim(),
            authMethod = authMethod,
            password = if (authMethod == AuthMethod.PASSWORD) password else null,
            privateKey = if (authMethod == AuthMethod.KEY) privateKey else null,
            preferMosh = preferMosh,
            preferEternal = preferEternal,
            defaultFolder = defaultFolder.ifBlank { "~" },
            portForwards = portForwards + listOfNotNull(typedForward()),
            startupCommand = startupCommand.trim(),
            snippets = snippets + listOfNotNull(newSnippet.trim().ifEmpty { null }),
            useCloudflareProxy = useCloudflareProxy,
            cloudflareToken = cloudflareToken.trim(),
            tailscaleHost = tailscaleHost.trim(),
            transport = transport,
        )

    companion object {
        const val REQUIRED = "Required"
        const val PORT_RANGE = "1–65535"

        fun portOf(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..65535 }
    }
}

/** The star and the recent folders are changed outside the editor, maybe while it was open: the [stored] ones win. */
internal fun SshServer.withLiveFieldsOf(stored: SshServer?): SshServer =
    if (stored == null) this else copy(favorite = stored.favorite, recentFolders = stored.recentFolders)
