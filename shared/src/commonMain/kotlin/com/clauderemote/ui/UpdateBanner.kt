package com.clauderemote.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRColorScheme
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.util.UpdateCheck
import com.clauderemote.util.UpdateChecker
import com.clauderemote.util.UpdateInfo

data class UpdateState(
    val info: UpdateInfo? = null,
    val downloading: Boolean = false,
    val progress: Int = 0,
    val statusText: String = "",
    val error: String? = null,
    /** The system's installer has the file; whether the user finished there, nothing tells. */
    val handedOver: Boolean = false,
)

/** A failed download must not look like the offer. */
internal fun updateBannerTextColor(state: UpdateState, c: CRColorScheme): Color =
    if (state.error != null && !state.downloading) c.disconnected else c.text

/** The download is over and the installer open: the banner stays usable in case the user closed it. */
internal fun UpdateState.handedToInstaller(onAndroid: Boolean): UpdateState = copy(
    downloading = false,
    handedOver = true,
    statusText = if (onAndroid) "Installer opened. Closed it? Try again." else "Installer opened. When it is done, quit Claude Remote and start it again.",
)

/** How the user's own check ended; null = the banner says it. */
internal fun updateCheckNotice(found: UpdateCheck, currentVersion: String): String? = when (found) {
    is UpdateCheck.Available -> null
    UpdateCheck.UpToDate -> "Máš poslední verzi (v$currentVersion)"
    is UpdateCheck.Failed -> "Kontrola se nepodařila: ${found.reason}"
}

@Composable
fun UpdateBanner(
    state: UpdateState,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = CRTheme.colors
    val textColor = updateBannerTextColor(state, c)
    AnimatedVisibility(
        visible = state.info != null,
        modifier = modifier
    ) {
        Surface(
            // over bg: in Glass surface2 lets through what is behind it
            color = c.surface2.compositeOver(c.bg),
            modifier = Modifier.fillMaxWidth()
        ) {
          Column {
            Column(
                modifier = Modifier.padding(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        val info = state.info
                        if (state.downloading || (state.handedOver && state.error == null)) {
                            Text(
                                state.statusText,
                                color = textColor,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        } else if (state.error != null) {
                            Text(
                                state.error,
                                color = textColor,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        } else if (info != null) {
                            val onAndroid = UpdateChecker.isAndroid
                            val isLinux = !onAndroid &&
                                UpdateChecker.desktopPlatform() == UpdateChecker.DesktopPlatform.LINUX
                            val dlSize = when {
                                onAndroid && info.hasPatch -> info.totalPatchSize
                                onAndroid -> info.apkSize
                                isLinux -> when (UpdateChecker.linuxPkgKind(info)) {
                                    UpdateChecker.LinuxPkg.PKG -> info.pkgSize
                                    UpdateChecker.LinuxPkg.DEB -> info.debSize
                                    UpdateChecker.LinuxPkg.TARGZ -> info.tarGzSize
                                    UpdateChecker.LinuxPkg.NONE -> 0
                                }
                                info.dmgSize > 0 -> info.dmgSize
                                else -> info.apkSize
                            }
                            val sizeStr = UpdateChecker.formatBytes(dlSize)
                            val patchInfo = if (onAndroid && info.hasPatch) " (${info.patchChain.size}x patch)" else ""
                            Text(
                                "Update v${info.version} available ($sizeStr$patchInfo)",
                                color = textColor,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }

                    if (!state.downloading) {
                        if (state.error != null || state.handedOver) {
                            TextButton(onClick = onDownload) {
                                Text("Retry", color = c.accent)
                            }
                        } else {
                            TextButton(onClick = onDownload) {
                                Text("Install", color = c.accent, style = MaterialTheme.typography.titleSmall)
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Close", tint = c.textDim)
                        }
                    }
                }

                if (state.downloading) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { state.progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(4.dp),
                        color = c.accent,
                        trackColor = c.border
                    )
                }
            }
            HorizontalDivider(color = c.border, thickness = 1.dp)
          }
        }
    }
}
