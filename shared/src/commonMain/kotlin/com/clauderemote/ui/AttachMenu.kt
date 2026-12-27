package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clauderemote.session.AttachKind
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/** "+" of the input bar: with [onAttach] (the phone) a menu of what to attach, else [onAttachFile] opens the file picker at once. */
@Composable
internal fun AttachButton(
    draft: PromptDraft, onAttachFile: (suspend () -> List<String>?)?, onAttach: ((AttachKind) -> Unit)?, size: Dp, iconSize: Dp,
) {
    if (onAttachFile == null && onAttach == null) return
    val c = CRTheme.colors
    // of the draft: a switch to another session closes it
    var open by remember(draft) { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { if (onAttach != null) open = true else if (onAttachFile != null) draft.attach(onAttachFile) },
            modifier = Modifier.size(size), enabled = !draft.uploading,
        ) {
            if (draft.uploading) CircularProgressIndicator(modifier = Modifier.size(iconSize - 4.dp), strokeWidth = 2.dp, color = c.accent)
            else Icon(Icons.Default.Add, "Attach", tint = c.textDim, modifier = Modifier.size(iconSize))
        }
        if (onAttach != null) DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = c.surface2) {
            for ((kind, label, icon) in listOf(
                Triple(AttachKind.PHOTO, "Vyfotit", Icons.Default.PhotoCamera),
                Triple(AttachKind.GALLERY, "Galerie", Icons.Default.Image),
                Triple(AttachKind.FILE, "Soubor", Icons.Default.Description),
            )) DropdownMenuItem(
                text = {
                    Column {
                        Text(label, style = CRType.cardTitle, color = c.text)
                        // the other two encode the picture anew
                        if (kind == AttachKind.FILE) Text("JPEG v originálu i s údaji o poloze", style = CRType.bodyDim, color = c.textDim)
                    }
                },
                leadingIcon = { Icon(icon, null, tint = c.textDim, modifier = Modifier.size(20.dp)) },
                onClick = { open = false; onAttach(kind) },
            )
        }
    }
}
