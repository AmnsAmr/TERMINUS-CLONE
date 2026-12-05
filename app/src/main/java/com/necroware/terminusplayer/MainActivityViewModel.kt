package com.necroware.terminusplayer

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.prefs.ThemePresetId
import com.necroware.terminusplayer.data.prefs.ThemeColorRole
import com.necroware.terminusplayer.data.prefs.MotionPreference
import com.necroware.terminusplayer.data.prefs.TerminalCursorStyle
import com.necroware.terminusplayer.data.prefs.TerminalCursorBlink
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.prefs.UserPreferences
import com.necroware.terminusplayer.data.prefs.SystemPowerSaverState
import com.necroware.terminusplayer.data.prefs.effectiveMotionPreference as resolveMotionPreference
import com.necroware.terminusplayer.data.prefs.shouldDeferOptionalWork
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.data.updater.AppUpdateRepository
import com.necroware.terminusplayer.data.updater.UpdateManifest
import com.necroware.terminusplayer.data.updater.UpdateState
import android.content.Intent
import java.io.File
import kotlinx.coroutines.flow.first
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@Immutable
data class MainActivityThemeState(
    val themeId: ThemePresetId = ThemePresetId.TERMINAL,
    val colorOverrides: Map<ThemeColorRole, String> = emptyMap(),
    val cursorStyle: TerminalCursorStyle = TerminalCursorStyle.BLOCK,
    val cursorBlinkCadence: TerminalCursorBlink = TerminalCursorBlink.FAST
)

@HiltViewModel
class MainActivityViewModel @Inject constructor(
    preferencesRepository: UserPreferencesRepository,
    powerSaverState: SystemPowerSaverState,
    uploadQueueManager: com.necroware.terminusplayer.data.repository.UploadQueueManager,
    musicRepository: MusicRepository,
    networkState: SystemNetworkState,
    private val updateRepository: AppUpdateRepository
) : ViewModel() {

    val updateState: StateFlow<UpdateState> = updateRepository.updateState

    private val _isUpdateDialogDismissed = MutableStateFlow(false)
    val isUpdateDialogDismissed: StateFlow<Boolean> = _isUpdateDialogDismissed.asStateFlow()

    private val _activeManifest = MutableStateFlow<UpdateManifest?>(null)
    val activeManifest: StateFlow<UpdateManifest?> = _activeManifest.asStateFlow()

    private val _hasActiveUpdateFlow = MutableStateFlow(false)
    val hasActiveUpdateFlow: StateFlow<Boolean> = _hasActiveUpdateFlow.asStateFlow()

    fun dismissUpdateDialog() {
        _isUpdateDialogDismissed.value = true
        _hasActiveUpdateFlow.value = false
        updateRepository.dismissUpdate()
    }

    fun dismissUpdate() {
        dismissUpdateDialog()
    }

    fun startUpdateDownload(manifest: UpdateManifest) {
        _isUpdateDialogDismissed.value = false
        _hasActiveUpdateFlow.value = true
        _activeManifest.value = manifest
        viewModelScope.launch {
            updateRepository.startDownload(manifest)
        }
    }

    fun cancelUpdateDownload() {
        updateRepository.cancelDownload()
        _hasActiveUpdateFlow.value = false
    }

    fun retryUpdateDownload() {
        val manifest = _activeManifest.value ?: return
        startUpdateDownload(manifest)
    }

    fun canRequestPackageInstalls(): Boolean = updateRepository.canRequestPackageInstalls()

    fun createInstallIntent(apkFile: File): Intent = updateRepository.createInstallIntent(apkFile)

    fun createUnknownAppSourcesIntent(): Intent = updateRepository.createUnknownAppSourcesIntent()

    init {
        viewModelScope.launch { uploadQueueManager.resumePendingUploads() }
        viewModelScope.launch { musicRepository.resumePendingLikeSyncs() }
        viewModelScope.launch { musicRepository.retryPendingPlaylistSync() }
        viewModelScope.launch {
            updateRepository.updateState.collect { state ->
                when (state) {
                    is UpdateState.UpdateAvailable -> {
                        _activeManifest.value = state.manifest
                        _isUpdateDialogDismissed.value = false
                    }
                    is UpdateState.ReadyToInstall -> {
                        _activeManifest.value = state.manifest
                    }
                    else -> {}
                }
            }
        }
        viewModelScope.launch {
            val autoCheckIntervalMs = 24 * 60 * 60 * 1000L // 24 hours
            combine(
                preferencesRepository.preferences,
                networkState.isOnline
            ) { prefs, isOnline ->
                Triple(prefs.autoCheckUpdates, prefs.updateManifestUrl, isOnline)
            }.distinctUntilChanged()
            .collect { (autoCheck, url, isOnline) ->
                if (autoCheck && isOnline && url.isNotBlank()) {
                    val prefs = preferencesRepository.preferences.first()
                    val now = System.currentTimeMillis()
                    val lastCheck = prefs.lastUpdateCheckTimestamp
                    if (now - lastCheck >= autoCheckIntervalMs) {
                        updateRepository.checkForUpdate(force = false)
                    }
                }
            }
        }
        viewModelScope.launch {
            var wasDeferred = false
            combine(preferencesRepository.preferences, powerSaverState.enabled) { prefs, powerSaver ->
                shouldDeferOptionalWork(prefs.performanceMode, powerSaver)
            }.distinctUntilChanged().collect { shouldDefer ->
                if (shouldDefer) {
                    wasDeferred = true
                } else if (wasDeferred) {
                    wasDeferred = false
                    musicRepository.resumePendingLikeSyncs()
                    musicRepository.retryPendingPlaylistSync()
                }
            }
        }
    }

    val themeId: StateFlow<ThemePresetId> = preferencesRepository.preferences
        .map { it.themeId }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ThemePresetId.TERMINAL)

    val themeState: StateFlow<MainActivityThemeState> = preferencesRepository.preferences
        .map {
            MainActivityThemeState(
                themeId = it.themeId,
                colorOverrides = it.themeColorOverrides,
                cursorStyle = it.cursorStyle,
                cursorBlinkCadence = it.cursorBlinkCadence
            )
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MainActivityThemeState())

    val preferences: StateFlow<UserPreferences> = preferencesRepository.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    val motionPreference: StateFlow<MotionPreference> = combine(
        preferencesRepository.preferences.map { it.motionPreference to it.performanceMode }.distinctUntilChanged(),
        powerSaverState.enabled
    ) { (motionPref, perfMode), powerSaverEnabled ->
        resolveMotionPreference(
            motionPref,
            perfMode,
            powerSaverEnabled
        )
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MotionPreference.FULL)
}
