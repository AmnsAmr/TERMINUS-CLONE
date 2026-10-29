package com.necroware.terminusplayer.data.updater

import androidx.compose.runtime.Immutable
import java.io.File

@Immutable
sealed interface UpdateState {
    data object Idle : UpdateState

    data object Checking : UpdateState

    data class UpToDate(
        val installedVersionCode: Int,
        val installedVersionName: String
    ) : UpdateState

    data class UpdateAvailable(
        val manifest: UpdateManifest,
        val isMandatory: Boolean
    ) : UpdateState

    data class Downloading(
        val bytesRead: Long,
        val totalBytes: Long?,
        val progressFraction: Float?
    ) : UpdateState

    data object Verifying : UpdateState

    data class ReadyToInstall(
        val apkFile: File,
        val manifest: UpdateManifest
    ) : UpdateState

    data object Installing : UpdateState

    data class Error(
        val message: String,
        val canRetry: Boolean,
        val cause: Throwable? = null
    ) : UpdateState
}
