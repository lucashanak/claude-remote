package com.clauderemote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.clauderemote.session.ClaudeMdFile
import com.clauderemote.session.ClaudeMdSave
import com.clauderemote.ui.components.FloatingDialog
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** State of the CLAUDE.md dialog. [read] null = the read failed: nothing to edit, nothing to save. */
internal class ClaudeMdEditor(
    read: ClaudeMdFile?,
    private val onSave: suspend (ClaudeMdFile, String) -> ClaudeMdSave,
) {
    var file by mutableStateOf(read)
        private set
    /** The file being edited: [file], or the project's new one. Null = only viewing. */
    var editing by mutableStateOf<ClaudeMdFile?>(null)
        private set
    var draft by mutableStateOf("")
    var saving by mutableStateOf(false)
        private set
    var notSaved by mutableStateOf<String?>(null)
        private set

    val canEdit: Boolean get() = file?.sha != null
    val canCreate: Boolean get() = file?.let { it.global || it.sha == null } == true

    fun edit() { if (canEdit) start(file!!) }
    fun create() { if (canCreate) start(file!!.newInProject()) }
    private fun start(target: ClaudeMdFile) { editing = target; draft = target.text; notSaved = null; askDiscard = false }
    fun cancel() { if (!saving) { editing = null; notSaved = null; askDiscard = false } }

    /** "Discard changes?" is shown. */
    var askDiscard by mutableStateOf(false)
        private set
    fun keepEditing() { askDiscard = false }

    /**
     * Escape, Back, a tap beside the dialog or its window's ✕. Written text is never dropped by it: the first one
     * asks, another takes the question back. Under a running save nothing happens: a failed one still has the text.
     */
    fun dismiss(onClose: () -> Unit) {
        when {
            saving -> {}
            askDiscard -> askDiscard = false
            editing?.let { draft != it.text } == true -> askDiscard = true
            else -> onClose()
        }
    }

    /** The edit ends only with a confirmed save; otherwise the text stays, with the reason. */
    suspend fun save() {
        val target = editing ?: return
        if (saving) return
        saving = true
        notSaved = null
        try {
            when (val res = onSave(target, draft)) {
                is ClaudeMdSave.Saved -> { file = res.file; editing = null }
                ClaudeMdSave.Changed -> notSaved =
                    "Not saved: the file has changed on the server since it was read. Copy your text, then close and open it again."
                ClaudeMdSave.Failed -> notSaved =
                    "Not saved: the server did not confirm it. Your text is still here, try again."
            }
        } finally { saving = false }
    }
}

@Composable
internal fun ClaudeMdDialog(editor: ClaudeMdEditor, scope: CoroutineScope, theme: CRThemeSnapshot, onClose: () -> Unit) {
    FloatingDialog(
        visible = true,
        onDismiss = { editor.dismiss(onClose) },
        theme = theme,
        confirmButton = { ClaudeMdActions(editor, scope, onClose) },
        title = { Text(if (editor.editing != null) "Edit CLAUDE.md" else "CLAUDE.md", color = CRTheme.colors.text) },
        text = { ClaudeMdBody(editor) },
    )
}

@Composable
internal fun ClaudeMdActions(editor: ClaudeMdEditor, scope: CoroutineScope, onClose: () -> Unit) {
    val c = CRTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (editor.askDiscard) {
            TextButton(onClick = editor::keepEditing) { Text("Keep editing", color = c.accent) }
            TextButton(onClick = onClose) { Text("Discard", color = c.disconnected) }
        } else if (editor.editing != null) {
            TextButton(onClick = { scope.launch { editor.save() } }, enabled = !editor.saving) {
                Text(if (editor.saving) "Saving..." else "Save", color = c.accent)
            }
            TextButton(onClick = editor::cancel, enabled = !editor.saving) { Text("Cancel", color = c.textDim) }
        } else {
            if (editor.canEdit) TextButton(onClick = editor::edit) { Text("Edit", color = c.accent) }
            if (editor.canCreate) TextButton(onClick = editor::create) { Text("Create in project", color = c.accent) }
            TextButton(onClick = onClose) { Text("Close", color = c.textDim) }
        }
    }
}

/** Which file it is, in words: the global one is shared by every project. */
internal fun claudeMdLabel(file: ClaudeMdFile): String {
    val what = when {
        file.global -> "Global file (this project has none)"
        file.sha == null -> "New project file"
        else -> "Project file"
    }
    return "$what · ${file.serverName}: ${file.path}"
}

@Composable
internal fun ClaudeMdBody(editor: ClaudeMdEditor) {
    val c = CRTheme.colors
    val small = MaterialTheme.typography.bodySmall
    val editing = editor.editing
    val file = editor.file
    Column {
        when {
            editing != null -> {
                Text(claudeMdLabel(editing), color = c.textDim, style = small)
                editor.notSaved?.let { Text(it, color = c.approval, style = small) }
                if (editor.askDiscard) Text("Discard changes?", color = c.approval, style = small)
                OutlinedTextField(
                    value = editor.draft,
                    onValueChange = { editor.draft = it; editor.keepEditing() },
                    readOnly = editor.saving,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 400.dp),
                    textStyle = small.copy(fontFamily = FontFamily.Monospace),
                    maxLines = Int.MAX_VALUE,
                )
            }
            file == null -> Text("CLAUDE.md could not be read from the server. Close and try again.", color = c.approval, style = small)
            file.sha == null -> Text("Neither this project nor ~/.claude has a CLAUDE.md.", color = c.text, style = small)
            else -> {
                Text(claudeMdLabel(file), color = c.textDim, style = small)
                SelectionContainer {
                    Text(
                        text = file.text.ifBlank { "(empty)" },
                        modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                        style = small,
                        fontFamily = FontFamily.Monospace,
                        color = c.text,
                    )
                }
            }
        }
    }
}
