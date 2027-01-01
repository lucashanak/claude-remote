package com.clauderemote.ui

import androidx.compose.runtime.Composable

/** Closes the on-screen keyboard whoever has it: Compose's own controller does nothing while the terminal's view has the focus. */
@Composable
internal expect fun rememberHideKeyboard(): () -> Unit
