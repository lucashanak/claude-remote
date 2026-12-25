package com.clauderemote.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRThemeSnapshot

/**
 * In place, above whatever the root Box drew before it: at the top, below the status bar and a screen's own top bar.
 * At the bottom it lay on the input field and the keys for the whole undo window.
 */
@Composable
actual fun FloatingSnackbar(
    visible: Boolean,
    theme: CRThemeSnapshot,
    content: @Composable () -> Unit,
) {
    if (!visible) return
    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars)
            .padding(start = 12.dp, top = 64.dp, end = 12.dp, bottom = 12.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        content()
    }
}
