package com.clauderemote.ui.components

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/** Escape closes a floating window (a DialogWindow does not do that by itself); every other key stays with its content. */
internal fun dismissOnEscape(e: KeyEvent, onDismiss: () -> Unit): Boolean {
    if (e.key != Key.Escape || e.type != KeyEventType.KeyDown) return false
    onDismiss()
    return true
}
