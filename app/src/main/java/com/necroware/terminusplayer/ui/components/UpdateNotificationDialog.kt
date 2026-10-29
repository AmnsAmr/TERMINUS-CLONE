package com.necroware.terminusplayer.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.necroware.terminusplayer.data.updater.UpdateManifest
import com.necroware.terminusplayer.data.updater.UpdateState
import java.io.File
import kotlin.math.roundToInt

@Composable
fun UpdateNotificationDialog(
    updateState: UpdateState,
    activeManifest: UpdateManifest?,
    onStartDownload: (UpdateManifest) -> Unit,
    onCancelDownload: () -> Unit,
    onDismiss: () -> Unit,
    onInstall: (File) -> Unit,
    onGrantPermission: () -> Unit,
    canRequestPackageInstalls: () -> Boolean,
    onRetry: () -> Unit = {}
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasInstallPermission by remember { mutableStateOf(canRequestPackageInstalls()) }

    // Re-check permission whenever the activity resumes (e.g. returning from system settings)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasInstallPermission = canRequestPackageInstalls()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val isMandatory = when (updateState) {
        is UpdateState.UpdateAvailable -> updateState.isMandatory
        is UpdateState.ReadyToInstall -> updateState.manifest.mandatory
        else -> activeManifest?.mandatory ?: false
    }

    val titleText = when (updateState) {
        is UpdateState.UpdateAvailable -> "> SYSTEM UPDATE AVAILABLE"
        is UpdateState.Downloading -> "> DOWNLOADING UPDATE"
        is UpdateState.Verifying -> "> VERIFYING INTEGRITY"
        is UpdateState.ReadyToInstall -> "> UPDATE VERIFIED"
        is UpdateState.Installing -> "> LAUNCHING INSTALLER"
        is UpdateState.Error -> "> UPDATE ERROR"
        else -> "> SYSTEM UPDATE"
    }

    AlertDialog(
        onDismissRequest = {
            if (!isMandatory && updateState !is UpdateState.Downloading && updateState !is UpdateState.Verifying) {
                onDismiss()
            }
        },
        title = {
            Text(
                text = titleText,
                color = if (updateState is UpdateState.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            when (updateState) {
                is UpdateState.UpdateAvailable -> {
                    val manifest = updateState.manifest
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "A new release of Terminus is ready to install:",
                            style = MaterialTheme.typography.bodySmall
                        )
                        TerminalBorder(modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "VERSION: v${manifest.versionName} (BUILD ${manifest.versionCode})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (updateState.isMandatory) "STATUS: MANDATORY UPDATE" else "STATUS: OPTIONAL UPDATE",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (updateState.isMandatory) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                                )
                            }
                        }

                        if (!manifest.changelog.isNullOrBlank()) {
                            Text(
                                text = "RELEASE NOTES:",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 140.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                Text(
                                    text = manifest.changelog,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                is UpdateState.Downloading -> {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val versionName = activeManifest?.versionName ?: "Update"
                        Text(
                            text = "Downloading Terminus v$versionName from server...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        val fraction = updateState.progressFraction
                        if (fraction != null) {
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth()
                            )
                            val percent = (fraction * 100).roundToInt()
                            val mbRead = "%.1f".format(updateState.bytesRead / 1_048_576.0)
                            val mbTotal = updateState.totalBytes?.let { "%.1f".format(it / 1_048_576.0) } ?: "?"
                            Text(
                                text = "PROGRESS: $percent% ($mbRead MB / $mbTotal MB)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            val mbRead = "%.1f".format(updateState.bytesRead / 1_048_576.0)
                            Text(
                                text = "TRANSFERRED: $mbRead MB (Total size unknown)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                is UpdateState.Verifying -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Validating SHA-256 hash & package signing certificate...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }

                is UpdateState.ReadyToInstall -> {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "Terminus v${updateState.manifest.versionName} is downloaded and verified.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        TerminalBorder(modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "RELEASE: terminus-v${updateState.manifest.versionCode}.apk",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "SIZE: ${updateState.apkFile.length() / 1024} KB // INTEGRITY: VERIFIED",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }

                        if (!hasInstallPermission) {
                            TerminalBorder(modifier = Modifier.fillMaxWidth()) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "PERMISSION REQUIRED",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "Android requires permission to install apps from Terminus. Tap below to enable in system settings, then return here to install.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = "Android will prompt you to confirm updating the application. Your music and settings will be preserved.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                is UpdateState.Installing -> {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "Handing off to Android Package Installer...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }

                is UpdateState.Error -> {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "Update error encountered:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        TerminalBorder(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = updateState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }

                else -> {}
            }
        },
        confirmButton = {
            when (updateState) {
                is UpdateState.UpdateAvailable -> {
                    TerminalButton(
                        text = "UPDATE NOW",
                        onClick = { onStartDownload(updateState.manifest) },
                        variant = TerminalButtonVariant.PRIMARY
                    )
                }
                is UpdateState.ReadyToInstall -> {
                    if (!hasInstallPermission) {
                        TerminalButton(
                            text = "GRANT PERMISSION",
                            onClick = onGrantPermission,
                            variant = TerminalButtonVariant.SOLID
                        )
                    } else {
                        TerminalButton(
                            text = "INSTALL UPDATE",
                            onClick = { onInstall(updateState.apkFile) },
                            variant = TerminalButtonVariant.SOLID
                        )
                    }
                }
                is UpdateState.Error -> {
                    if (updateState.canRetry) {
                        TerminalButton(
                            text = "RETRY",
                            onClick = onRetry,
                            variant = TerminalButtonVariant.PRIMARY
                        )
                    }
                }
                else -> {}
            }
        },
        dismissButton = {
            when (updateState) {
                is UpdateState.UpdateAvailable -> {
                    if (!updateState.isMandatory) {
                        TerminalButton(
                            text = "LATER",
                            onClick = onDismiss,
                            variant = TerminalButtonVariant.SECONDARY
                        )
                    }
                }
                is UpdateState.Downloading -> {
                    TerminalButton(
                        text = "CANCEL",
                        onClick = onCancelDownload,
                        variant = TerminalButtonVariant.SECONDARY
                    )
                }
                is UpdateState.ReadyToInstall -> {
                    if (!updateState.manifest.mandatory) {
                        TerminalButton(
                            text = "LATER",
                            onClick = onDismiss,
                            variant = TerminalButtonVariant.SECONDARY
                        )
                    }
                }
                is UpdateState.Error -> {
                    TerminalButton(
                        text = "CLOSE",
                        onClick = onDismiss,
                        variant = TerminalButtonVariant.SECONDARY
                    )
                }
                else -> {}
            }
        }
    )
}
