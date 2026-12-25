package com.clauderemote.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.components.FloatingDialog
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType

/** Image file extensions we will attempt to preview inline. */
private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

fun isImagePath(path: String): Boolean =
    path.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

fun fileNameFromPath(path: String): String =
    path.trimEnd('/').substringAfterLast('/').ifBlank { "download" }

/**
 * Prompt the user for a remote path to download (relative to session cwd or
 * absolute). While the download runs ([busy]) only Cancel and Back end the dialog, not a tap beside it.
 */
@Composable
fun DownloadPathDialog(
    busy: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val c = CRTheme.colors
    var path by remember { mutableStateOf("") }
    val confirm = { if (!busy && path.isNotBlank()) onConfirm(path.trim()) }
    val focus = remember { FocusRequester() }
    FloatingDialog(
        visible = true,
        onDismiss = { if (!busy) onDismiss() },
        theme = CRThemeSnapshot.current(),
        title = { Text("Download file", color = c.text) },
        text = {
            PlatformBackHandler(enabled = busy, onBack = onDismiss)
            // the desktop dialog is a window of its own, whose first frame may not take the focus yet
            LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
            Column {
                Text(
                    "Path relative to the session folder, or an absolute path.",
                    style = CRType.bodyDim,
                    color = c.textDim,
                )
                Spacer(Modifier.width(0.dp))
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    singleLine = true,
                    enabled = !busy,
                    placeholder = { Text("e.g. output.png", color = c.textDim) },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { confirm() }),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(focus),
                )
                if (busy) DownloadingLine(path)
                if (errorMessage != null) {
                    Text(
                        errorMessage,
                        style = CRType.bodyDim,
                        color = c.disconnected,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.width(24.dp), color = c.text)
            } else {
                TextButton(
                    enabled = path.isNotBlank(),
                    onClick = confirm,
                ) { Text("Download", color = c.text) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = c.textDim) }
        },
    )
}

/**
 * Confirmation for a file path tapped in the transcript. Unlike
 * [DownloadPathDialog] the path is already known, so this only guards against a
 * mis-tap on a long message before we pull bytes over the wire.
 */
@Composable
fun RemoteFileLinkDialog(
    path: String,
    busy: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val c = CRTheme.colors
    FloatingDialog(
        visible = true,
        onDismiss = { if (!busy) onDismiss() },
        theme = CRThemeSnapshot.current(),
        title = { Text(fileNameFromPath(path), color = c.text) },
        text = {
            PlatformBackHandler(enabled = busy, onBack = onDismiss)
            Column {
                Text(path, style = CRType.monoTiny, color = c.textDim)
                if (busy) DownloadingLine(path)
                if (errorMessage != null) {
                    Text(
                        errorMessage,
                        style = CRType.bodyDim,
                        color = c.disconnected,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.width(24.dp), color = c.text)
            } else {
                TextButton(onClick = onConfirm) { Text("Download", color = c.text) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = c.textDim) }
        },
    )
}

@Composable
private fun DownloadingLine(path: String) = Text(
    "Downloading ${fileNameFromPath(path.trim())}…",
    style = CRType.bodyDim,
    color = CRTheme.colors.textDim,
    modifier = Modifier.padding(top = 8.dp),
)
