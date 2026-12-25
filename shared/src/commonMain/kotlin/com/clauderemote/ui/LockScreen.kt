package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/**
 * Drawn instead of the app while it is locked. [problem]: why the last attempt failed. [noScreenLock]: the phone has
 * nothing to unlock with; only then the lock can be switched off here, after a confirmation.
 */
@Composable
fun LockScreen(
    appearance: AppearanceState, problem: String?, noScreenLock: Boolean, onUnlock: () -> Unit, onTurnOff: () -> Unit,
) = CRTheme(appearance) {
    val c = CRTheme.colors
    var confirming by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().background(c.bg).windowInsetsPadding(WindowInsets.systemBars)
            .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Claude Remote", style = CRType.titleBold, color = c.text)
        Text("Aplikace je zamčená", style = CRType.cardTitle, color = c.textDim)
        val why = if (noScreenLock) "Telefon nemá nastavený zámek obrazovky. Nastav ho, nebo zámek aplikace vypni." else problem
        why?.let { Text(it, style = CRType.bodyDim, color = c.approval, textAlign = TextAlign.Center) }
        Button(onClick = onUnlock) { Text("Odemknout") }
        if (noScreenLock) TextButton(onClick = { confirming = true }) { Text("Vypnout zámek", color = c.textDim) }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        containerColor = c.surface,
        title = { Text("Vypnout zámek aplikace?", color = c.text) },
        text = { Text("Aplikaci a všechny session pak otevře každý, kdo má telefon v ruce.", color = c.textDim) },
        confirmButton = { TextButton(onClick = { confirming = false; onTurnOff() }) { Text("Vypnout", color = c.disconnected) } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Zrušit", color = c.textDim) } },
    )
}
