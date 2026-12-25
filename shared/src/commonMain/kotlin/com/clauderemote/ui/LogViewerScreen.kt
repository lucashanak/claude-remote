package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogViewerScreen(
    onBack: () -> Unit,
    onShare: ((String) -> Unit)? = null,
    readLog: () -> String = FileLogger::readLog,
    clearLog: () -> Unit = FileLogger::clearLog,
) {
    // Up to 512 KB: read off the UI thread, again on every [reload]; null until the first read answers.
    var logContent by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }
    var shown by remember { mutableStateOf(0) }
    LaunchedEffect(reload) {
        logContent = withContext(Dispatchers.IO) { readLog() }
        shown++
    }
    var confirmClear by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Debug Log") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    if (onShare != null) {
                        IconButton(onClick = { logContent?.let(onShare) }, enabled = logContent != null) {
                            Icon(Icons.Default.Share, "Share")
                        }
                    }
                    IconButton(onClick = { reload++ }) {
                        Icon(Icons.Default.Refresh, "Refresh")
                    }
                    IconButton(onClick = { confirmClear = true }) {
                        Icon(Icons.Default.Delete, "Clear")
                    }
                }
            )
        }
    ) { padding ->
        val verticalScroll = rememberScrollState()
        val horizontalScroll = rememberScrollState()

        LaunchedEffect(shown) {
            if (shown == 0) return@LaunchedEffect
            repeat(2) { withFrameNanos { } } // maxValue is the new text's only once that text is laid out
            verticalScroll.scrollTo(verticalScroll.maxValue)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color(0xFF1E1E1E))
        ) {
            SelectionContainer {
                Text(
                    text = logContent ?: "Loading…",
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(verticalScroll)
                        .horizontalScroll(horizontalScroll)
                        .padding(8.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Color(0xFFCCCCCC),
                    lineHeight = 16.sp
                )
            }
        }
    }

    if (confirmClear) {
        val c = CRTheme.colors
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = c.surface,
            title = { Text("Clear the log?", color = c.text) },
            text = { Text("The log on this device is deleted for good.", color = c.textDim) },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; clearLog(); reload++ }) { Text("Clear", color = c.disconnected) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel", color = c.textDim) } },
        )
    }
}
