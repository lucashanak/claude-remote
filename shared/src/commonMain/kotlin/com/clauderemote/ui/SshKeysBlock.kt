package com.clauderemote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.clauderemote.connection.SshKeyManager
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings → SSH Keys: the keys generated on this device. The server editor offers them as "Use managed key…". */
@Composable
internal fun SshKeysBlock(manager: SshKeyManager) {
    val c = CRTheme.colors
    val clipboard = LocalClipboardManager.current
    var keys by remember { mutableStateOf(manager.loadKeys()) }
    var generating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SshKeyManager.ManagedKey?>(null) }

    Text("SSH Keys", style = CRType.sectionH, color = c.textDim)
    if (keys.isEmpty()) Text("No managed keys", style = CRType.bodyDim, color = c.textDim)
    keys.forEach { key ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(key.name, style = CRType.cardTitle, color = c.text)
                Text("${key.type.uppercase()} · ${key.fingerprint}", style = CRType.monoTiny, color = c.textDim)
                if (key.publicKey != "(imported)") {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(key.publicKey.trim())) }, contentPadding = NO_PADDING) {
                        Text("Copy public key", style = CRType.pill, color = c.accent)
                    }
                }
            }
            IconButton(onClick = { deleting = key }) { Icon(Icons.Default.Delete, "Delete", tint = c.textDim) }
        }
    }
    TextButton(onClick = { generating = true }) { Text("Generate key", color = c.accent, style = CRType.bodyDim) }

    if (generating) {
        GenerateKeyDialog(
            onDismiss = { generating = false },
            generate = { name -> withContext(Dispatchers.IO) { manager.generateKey(name) }.also { keys = manager.loadKeys() } },
        )
    }
    deleting?.let { key ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            containerColor = c.surface,
            title = { Text("Delete key ${key.name}?", color = c.text) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(key.fingerprint, style = CRType.monoTiny, color = c.textDim)
                    Text("This cannot be undone. A server that already uses the key keeps its own copy.", style = CRType.bodyDim, color = c.text)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    manager.deleteKey(key.id)
                    keys = manager.loadKeys()
                    deleting = null
                }) { Text("Delete key", color = c.disconnected) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel", color = c.textDim) } },
        )
    }
}

private val NO_PADDING = androidx.compose.foundation.layout.PaddingValues(0.dp)

/** RSA only ([SshKeyManager.generateKey]); generating takes seconds, so the dialog shows it running and any failure. */
@Composable
internal fun GenerateKeyDialog(onDismiss: () -> Unit, generate: suspend (String) -> Result<SshKeyManager.ManagedKey>) {
    val c = CRTheme.colors
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        containerColor = c.surface,
        title = { Text("Generate SSH Key", color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Key name") },
                    singleLine = true,
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("RSA, 4096 bits", style = CRType.bodyDim, color = c.textDim)
                error?.let { Text(it, style = CRType.bodyDim, color = c.disconnected) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !running && name.isNotBlank(),
                onClick = {
                    running = true
                    error = null
                    scope.launch {
                        val made = generate(name.trim())
                        running = false
                        made.onSuccess { onDismiss() }.onFailure { error = "Could not generate the key: ${it.message ?: it::class.simpleName}" }
                    }
                },
            ) { Text(if (running) "Generating…" else "Generate", color = if (running || name.isBlank()) c.textDim else c.accent) }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) { Text("Cancel", color = c.textDim) }
        },
    )
}
