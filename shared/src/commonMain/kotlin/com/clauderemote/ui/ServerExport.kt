package com.clauderemote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SshServer
import com.clauderemote.ui.components.FloatingDialog
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Without what opens the server. Startup command and snippets stay: they are the user's own texts (the dialog says so). */
internal fun SshServer.withoutSecrets(): SshServer = copy(password = null, privateKey = null, cloudflareToken = "")

/** The file "Import servers" reads. */
internal fun serversJson(servers: List<SshServer>, withSecrets: Boolean): String =
    Json { prettyPrint = true }.encodeToString(ListSerializer(SshServer.serializer()), if (withSecrets) servers else servers.map { it.withoutSecrets() })

/** Asked before every export; the choice without secrets is the preselected one. */
@Composable
internal fun ExportServersDialog(visible: Boolean, onDismiss: () -> Unit, onExport: (withSecrets: Boolean) -> Unit) {
    if (!visible) return
    val c = CRTheme.colors
    var withSecrets by remember { mutableStateOf(false) }
    @Composable
    fun Choice(label: String, value: Boolean) = Row(
        Modifier.fillMaxWidth().selectable(selected = withSecrets == value, role = Role.RadioButton) { withSecrets = value }.padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(withSecrets == value, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = c.accent, unselectedColor = c.textDim))
        Text(label, style = CRType.cardTitle, color = c.text)
    }
    FloatingDialog(
        visible = true,
        onDismiss = onDismiss,
        theme = CRThemeSnapshot.current(),
        title = { Text("Export servers", style = CRType.cardTitle, color = c.text) },
        text = {
            Column {
                Choice("Without passwords and keys", false)
                Choice("With passwords and keys", true)
                Text(
                    if (withSecrets) "The file will hold passwords, private keys and Cloudflare tokens as readable text. Whoever gets it can open your servers."
                    else "Startup commands and snippets are included as you wrote them.",
                    style = CRType.bodyDim,
                    color = if (withSecrets) c.disconnected else c.textDim,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onExport(withSecrets) }) { Text("Export", color = c.accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = c.textDim) } },
    )
}
