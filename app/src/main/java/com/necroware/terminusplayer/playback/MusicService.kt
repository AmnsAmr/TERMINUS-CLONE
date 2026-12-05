package com.necroware.terminusplayer.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.necroware.terminusplayer.MainActivity
import com.necroware.terminusplayer.data.prefs.CrossfadeSettings
import com.necroware.terminusplayer.data.prefs.PRESET_ID_CUSTOM
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.data.repository.StatsRepository
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.util.albumIdOrNull
import com.necroware.terminusplayer.util.hasEquivalentSongMetadata
import com.necroware.terminusplayer.util.localFolderPathOrNull
import com.necroware.terminusplayer.util.providerIdOrNull
import com.necroware.terminusplayer.util.streamOffsetMsOrZero
import com.necroware.terminusplayer.util.toMediaItem
import com.necroware.terminusplayer.util.withStreamUriAndOffset
import com.necroware.terminusplayer.util.withUpdatedSongMetadata
import com.necroware.terminusplayer.util.EXTERNAL_AUDIO_MEDIA_ID_PREFIX
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.necroware.terminusplayer.BuildConfig
import com.necroware.terminusplayer.data.repository.enrichment.ActivePlaybackMonitor
import javax.inject.Inject

@AndroidEntryPoint
class MusicService : MediaSessionService() {

    @Inject
    lateinit var statsRepository: StatsRepository

    @Inject
    lateinit var preferencesRepository: UserPreferencesRepository

    @Inject
    lateinit var musicRepository: MusicRepository

    @Inject
    lateinit var audioSpectrum: AudioSpectrum

    @Inject
    lateinit var activePlaybackMonitor: ActivePlaybackMonitor

    private var mediaSession: MediaSession? = null
    private lateinit var player: ExoPlayer

    private val exceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("MusicService", "Unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val playEventScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val playEventJobs = mutableSetOf<Job>()
    private val playEventJobsLock = Any()
    private var serviceDestroying = false
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)

    private val equalizerAudioProcessor = TerminusEqualizerAudioProcessor()
    private val audioOutputDeviceManager by lazy { AudioOutputDeviceManager(this) }
    private var crossfadeSettings = CrossfadeSettings()
    private var fadeInJob: Job? = null
    private var fadeTickerJob: Job? = null
    private var savePositionJob: Job? = null
    private var qualityRefreshJob: Job? = null

    private val activePlayTracker = ActivePlayTracker()
    private val activeQueueIds = MutableStateFlow<List<String>>(emptyList())
    private val errorRecoveryCoordinator = PlaybackErrorRecoveryCoordinator()
    private val sessionExtrasLock = Any()
    private val currentSessionExtras = android.os.Bundle()
    private var isRestoringSession = false

    private val analyticsListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            android.util.Log.i("EQ_DIAG", "[EVENT] onMediaItemTransition: title='${mediaItem?.mediaMetadata?.title}', id='${mediaItem?.mediaId}', reason=$reason")
            activePlaybackMonitor.updatePlaybackState(
                mediaId = mediaItem?.mediaId,
                isPlaying = player.isPlaying || (player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE)
            )
            publishActiveQueueIds()
            persistPlaybackSnapshotAsync()
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                activePlayTracker.isTracking(mediaItem?.mediaId)
            ) {
                val md = mediaItem?.mediaMetadata
                activePlayTracker.updateMetadata(
                    songId = mediaItem?.mediaId,
                    artist = md?.artist?.toString().orEmpty(),
                    album = md?.albumTitle?.toString().orEmpty(),
                    albumId = md?.albumIdOrNull() ?: ""
                )
                return
            }
            flushCurrentTrack(completedAtEnd = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            startTracking(mediaItem?.mediaMetadata, mediaItem?.mediaId)
            if (crossfadeSettings.enabled && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                startFadeIn()
            }
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            if (isRestoringSession && player.mediaItemCount > 1) {
                isRestoringSession = false
            }
            publishActiveQueueIds()
            persistPlaybackSnapshotAsync()
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            persistPlaybackSnapshotAsync()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            persistPlaybackSnapshotAsync()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            android.util.Log.i("EQ_DIAG", "[EVENT] onPlaybackStateChanged: state=$playbackState (1=IDLE, 2=BUFFERING, 3=READY, 4=ENDED)")
            if (playbackState == Player.STATE_ENDED) {
                flushCurrentTrack(completedAtEnd = true)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            android.util.Log.i("EQ_DIAG", "[EVENT] onIsPlayingChanged: isPlaying=$isPlaying")
            activePlaybackMonitor.updatePlaybackState(
                mediaId = player.currentMediaItem?.mediaId,
                isPlaying = isPlaying
            )
            audioSpectrum.setPlaying(isPlaying)
            activePlayTracker.onIsPlayingChanged(
                isPlaying = isPlaying,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                nowEpochMs = System.currentTimeMillis()
            )
            if (!isPlaying) {
                persistPlaybackSnapshotAsync()
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            android.util.Log.w("MusicService", "Playback error encountered: ${error.message}", error)
            val failingItem = player.currentMediaItem
            val failingMediaId = failingItem?.mediaId
            val failingIndex = player.currentMediaItemIndex
            val outcome = errorRecoveryCoordinator.recover(
                target = PlayerRecoverableQueueTarget(player),
                failingMediaId = failingMediaId,
                failingIndex = failingIndex
            )
            val seq = errorRecoveryCoordinator.nextErrorSequence()
            val errorMsg = error.message?.takeIf { it.isNotBlank() } ?: "Unable to play this audio file"
            publishSessionExtras {
                putLong(EXTRA_PLAYBACK_ERROR_SEQ, seq)
                putString(EXTRA_PLAYBACK_ERROR_MESSAGE, errorMsg)
                putString(EXTRA_PLAYBACK_ERROR_MEDIA_ID, failingMediaId)
            }
            if (outcome == RecoveryOutcome.SINGLE_ITEM_STOPPED) {
                activePlaybackMonitor.updatePlaybackState(failingMediaId, false)
            }
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        val extractorsFactory = androidx.media3.extractor.DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            .setConnectTimeoutMs(8000)
            .setReadTimeoutMs(15000)
        val dataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(this, httpDataSourceFactory)
        val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(this, extractorsFactory)
            .setDataSourceFactory(dataSourceFactory)

        // In Media3 1.4.0, DefaultAudioSink.configure() omits custom AudioProcessorChain processors
        // (including equalizerAudioProcessor and TeeAudioProcessor) when float output is enabled and
        // the track uses high-resolution PCM (24-bit/32-bit FLAC/WAV or float).
        // Disabling float output on DefaultAudioSink forces Media3's internal ToInt16PcmAudioProcessor
        // to convert decoded PCM to 16-bit integer format prior to the processor chain, guaranteeing that
        // our DSP equalizer and spectrum visualizer are always retained in the active playback pipeline.
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                android.util.Log.i(
                    "EQ_DIAG",
                    "[INIT] DefaultRenderersFactory.buildAudioSink() CALLED! eqProcessor=${equalizerAudioProcessor.hashCode()}, tee=${audioSpectrum.hashCode()}"
                )
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(equalizerAudioProcessor, TeeAudioProcessor(audioSpectrum)))
                    .build()
            }
        }

        player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(createMusicAudioAttributes(), /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        android.util.Log.i("EQ_DIAG", "[INIT] ExoPlayer created: hash=${player.hashCode()}")
        
        player.preloadConfiguration = ExoPlayer.PreloadConfiguration(10_000_000L)
        player.addListener(analyticsListener)
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
                publishSessionExtras {
                    putInt(EXTRA_AUDIO_SESSION_ID, audioSessionId)
                }
            }
        })

        val sessionActivityIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val initialExtras = synchronized(sessionExtrasLock) {
            currentSessionExtras.putInt(EXTRA_AUDIO_SESSION_ID, player.audioSessionId)
            android.os.Bundle(currentSessionExtras)
        }
        val sessionPlayer = object : androidx.media3.common.ForwardingPlayer(player) {
            override fun getMediaMetadata(): MediaMetadata {
                val itemMetadata = this@MusicService.player.currentMediaItem?.mediaMetadata
                return if (itemMetadata?.providerIdOrNull() != null) {
                    itemMetadata
                } else {
                    super.getMediaMetadata()
                }
            }
        }
        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(pendingIntent)
            .setExtras(initialExtras)
            .build()

        startLiveMetadataObserver()

        serviceScope.launch {
            var lastMaxBitRate: Int? = null
            var hasObservedConfig = false
            preferencesRepository.serverConnectionConfig.collect { config ->
                if (!config.isLoaded) return@collect
                if (hasObservedConfig && lastMaxBitRate != config.maxBitRate) {
                    val selectedBitRate = config.maxBitRate
                    qualityRefreshJob?.cancel()
                    qualityRefreshJob = serviceScope.launch {
                        refreshQueueForStreamQuality(selectedBitRate)
                    }
                }
                lastMaxBitRate = config.maxBitRate
                hasObservedConfig = true
            }
        }

        audioOutputDeviceManager.start()

        mainScope.launch {
            var lastExcludedFolders: Set<String>? = null
            var lastOutputDeviceId: String? = null
            var lastAssignedPresetIdForDevice: String? = null

            combine(preferencesRepository.preferences, audioOutputDeviceManager.currentOutputDevice) { prefs, device ->
                prefs to device
            }.collect { (prefs, device) ->
                val currentDeviceId = device.id
                val assignedPresetId = prefs.equalizer.outputDeviceAssignments[currentDeviceId]

                val isRouteChanged = lastOutputDeviceId != null && lastOutputDeviceId != currentDeviceId
                val isAssignmentChanged = lastOutputDeviceId == currentDeviceId &&
                    lastAssignedPresetIdForDevice != assignedPresetId

                if (assignedPresetId != null && (isRouteChanged || isAssignmentChanged)) {
                    lastOutputDeviceId = currentDeviceId
                    lastAssignedPresetIdForDevice = assignedPresetId
                    android.util.Log.d(
                        "MusicService",
                        "Device route/assignment changed: auto-selecting assigned preset '$assignedPresetId' for device '${device.displayName}' ($currentDeviceId)"
                    )
                    preferencesRepository.selectEqualizerPreset(assignedPresetId)
                    return@collect
                }
                lastOutputDeviceId = currentDeviceId
                lastAssignedPresetIdForDevice = assignedPresetId

                // Precedence policy:
                // 1. If activePresetId is PRESET_ID_CUSTOM, manual slider editing takes top precedence.
                // 2. Otherwise, if the active preset is found in presets, use that active preset.
                // 3. Fallback to device assignment (if set) or raw band gains.
                val effectivePreset = if (prefs.equalizer.activePresetId == PRESET_ID_CUSTOM) {
                    prefs.equalizer.presets.firstOrNull { it.id == PRESET_ID_CUSTOM }
                } else {
                    prefs.equalizer.presets.firstOrNull { it.id == prefs.equalizer.activePresetId }
                        ?: assignedPresetId?.let { id -> prefs.equalizer.presets.firstOrNull { it.id == id } }
                }

                val effectiveGainsDb = effectivePreset?.gainsDb ?: prefs.equalizer.bandGainsDb.map { it.toFloat() }
                val effectivePresetName = effectivePreset?.name ?: "Custom"
                val effectivePresetId = effectivePreset?.id ?: prefs.equalizer.activePresetId

                android.util.Log.i(
                    "EQ_DIAG",
                    "[FLOW] Preferences updated: enabled=${prefs.equalizer.enabled}, preset=$effectivePresetName ($effectivePresetId), gains=$effectiveGainsDb, device=${device.displayName} ($currentDeviceId), assignedPresetId=$assignedPresetId"
                )

                equalizerAudioProcessor.setParameters(
                    EqualizerParameters(
                        enabled = prefs.equalizer.enabled,
                        gainsDb = effectiveGainsDb,
                        preampMode = prefs.equalizer.preampMode,
                        manualPreampDb = prefs.equalizer.manualPreampDb
                    )
                )

                val eqStatusLabel = if (prefs.equalizer.enabled) {
                    "${effectivePresetName.uppercase()} (${device.displayName.uppercase()})"
                } else {
                    "OFF"
                }

                publishSessionExtras {
                    putInt(EXTRA_AUDIO_SESSION_ID, player.audioSessionId)
                    putString(EXTRA_EQ_STATUS_LABEL, eqStatusLabel)
                    putString(EXTRA_EQ_PRESET_NAME, effectivePresetName)
                    putString(EXTRA_AUDIO_OUTPUT_DEVICE, device.displayName)
                }

                if (lastExcludedFolders != prefs.excludedFolders) {
                    lastExcludedFolders = prefs.excludedFolders
                    removeExcludedLocalItems(prefs.excludedFolders)
                }

                val crossfadeChanged = crossfadeSettings != prefs.crossfade
                crossfadeSettings = prefs.crossfade
                if (crossfadeChanged) {
                    if (prefs.crossfade.enabled) startFadeTicker() else stopFading()
                }
            }
        }

        restoreLastSession()

        startSavePositionTicker()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (DiagnosticIntentPolicy.isDiagnosticAction(action)) {
            val command = DiagnosticIntentPolicy.resolve(intent, isDebugBuild = BuildConfig.DEBUG)
            if (command == null) {
                android.util.Log.w("MusicService", "Rejected diagnostic intent action=$action (debug=${BuildConfig.DEBUG})")
                return super.onStartCommand(intent, flags, startId)
            }
            serviceScope.launch {
                when (command) {
                    DiagnosticCommand.PLAY_TONE_60HZ -> {
                        android.util.Log.i("EQ_DIAG", "[TEST_CMD] Playing 60Hz test tone in repeat mode")
                        withContext(Dispatchers.Main) {
                            val uri = android.net.Uri.parse("file:///sdcard/Music/test_tone_60hz.wav")
                            val item = MediaItem.Builder()
                                .setMediaId("test:60hz")
                                .setUri(uri)
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle("60Hz Diagnostic Tone")
                                        .setArtist("Terminus Diagnostic")
                                        .build()
                                )
                                .build()
                            player.setMediaItem(item)
                            player.repeatMode = Player.REPEAT_MODE_ONE
                            player.prepare()
                            player.play()
                        }
                    }
                    DiagnosticCommand.EQ_DISABLED -> {
                        android.util.Log.i("EQ_DIAG", "[TEST_CMD] Executing Config A: EQ Disabled")
                        preferencesRepository.setEqualizerEnabled(false)
                    }
                    DiagnosticCommand.EQ_FLAT -> {
                        android.util.Log.i("EQ_DIAG", "[TEST_CMD] Executing Config B: EQ Enabled, 0 dB all bands")
                        preferencesRepository.setEqualizerEnabled(true)
                        preferencesRepository.setEqualizerBands(listOf(0, 0, 0, 0, 0))
                    }
                    DiagnosticCommand.EQ_BOOST_LOW -> {
                        android.util.Log.i("EQ_DIAG", "[TEST_CMD] Executing Config C: EQ Enabled, Band 0 = +12 dB, others = 0 dB")
                        preferencesRepository.setEqualizerEnabled(true)
                        preferencesRepository.setEqualizerBands(listOf(12, 0, 0, 0, 0))
                    }
                    DiagnosticCommand.EQ_CUT_LOW -> {
                        android.util.Log.i("EQ_DIAG", "[TEST_CMD] Executing Config D: EQ Enabled, Band 0 = -12 dB, others = 0 dB")
                        preferencesRepository.setEqualizerEnabled(true)
                        preferencesRepository.setEqualizerBands(listOf(-12, 0, 0, 0, 0))
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun publishSessionExtras(update: android.os.Bundle.() -> Unit) {
        val snapshot = synchronized(sessionExtrasLock) {
            currentSessionExtras.update()
            android.os.Bundle(currentSessionExtras)
        }
        mediaSession?.setSessionExtras(snapshot)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val snapshot = capturePlaybackSnapshotOnMain()
        if (snapshot != null) {
            serviceScope.launch(kotlinx.coroutines.NonCancellable) {
                saveCapturedSnapshot(snapshot)
            }
        }
        val player = mediaSession?.player ?: return
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val snapshot = capturePlaybackSnapshotOnMain()
        if (snapshot != null) {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(400L) {
                    saveCapturedSnapshot(snapshot)
                }
            }
        }
        synchronized(playEventJobsLock) { serviceDestroying = true }
        flushCurrentTrack()
        synchronized(playEventJobsLock) {
            if (playEventJobs.isEmpty()) playEventScope.cancel()
        }
        audioSpectrum.setPlaying(false)
        activePlaybackMonitor.updatePlaybackState(null, false)
        fadeInJob?.cancel()
        fadeTickerJob?.cancel()
        savePositionJob?.cancel()
        qualityRefreshJob?.cancel()
        audioOutputDeviceManager.stop()
        mediaSession?.run {
            release()
            mediaSession = null
        }
        player.release()
        serviceScope.cancel()
        mainScope.cancel()
        super.onDestroy()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startLiveMetadataObserver() {
        serviceScope.launch {
            @Suppress("OPT_IN_USAGE")
            activeQueueIds.flatMapLatest { ids ->
                    if (ids.isEmpty()) flowOf(emptyMap())
                    else musicRepository.observeSongsByIds(ids)
                }
                .collect { songsById ->
                    if (songsById.isEmpty()) return@collect
                    withContext(Dispatchers.Main.immediate) {
                        applyLiveMetadataUpdates(songsById)
                    }
                }
        }
    }

    private fun publishActiveQueueIds() {
        val ids = (0 until player.mediaItemCount).mapNotNull { index ->
            player.getMediaItemAt(index).mediaId.takeIf {
                it.isNotBlank() && !it.startsWith(EXTERNAL_AUDIO_MEDIA_ID_PREFIX)
            }
        }.distinct()
        if (activeQueueIds.value != ids) {
            activeQueueIds.value = ids
        }
    }

    private fun applyLiveMetadataUpdates(songsById: Map<String, Song>) {
        applyLiveMetadataUpdatesToPlayer(player, songsById)
    }

    private fun startTracking(metadata: MediaMetadata?, mediaId: String?) {
        activePlayTracker.start(
            songId = mediaId,
            artist = metadata?.artist?.toString().orEmpty(),
            album = metadata?.albumTitle?.toString().orEmpty(),
            albumId = metadata?.albumIdOrNull() ?: "",
            durationMs = player.duration,
            isPlaying = player.isPlaying,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            nowEpochMs = System.currentTimeMillis()
        )
    }

    private fun removeExcludedLocalItems(excludedFolders: Set<String>) {
        if (excludedFolders.isEmpty()) return
        val originalItems = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        val currentIndex = player.currentMediaItemIndex
        val currentItem = originalItems.getOrNull(currentIndex)
        val currentMediaId = currentItem?.mediaId
        val currentWasExcluded = currentItem?.mediaMetadata
            ?.localFolderPathOrNull()
            ?.let { it in excludedFolders } == true
        val wasPlaying = player.playWhenReady
        val currentPosition = player.currentPosition
        val remainingItems = originalItems.filter { item ->
            val folderPath = item.mediaMetadata.localFolderPathOrNull()
            folderPath == null || folderPath !in excludedFolders
        }
        if (remainingItems.size == originalItems.size) return
        if (remainingItems.isEmpty()) {
            player.clearMediaItems()
            return
        }

        val nextIndex = currentMediaId?.let { id -> remainingItems.indexOfFirst { it.mediaId == id } }
            ?.takeIf { it >= 0 }
            ?: if (currentWasExcluded) {
                val nextMediaId = originalItems.drop(currentIndex + 1).firstNotNullOfOrNull { item ->
                    val folderPath = item.mediaMetadata.localFolderPathOrNull()
                    item.mediaId.takeIf { folderPath == null || folderPath !in excludedFolders }
                }
                nextMediaId?.let { id -> remainingItems.indexOfFirst { it.mediaId == id } }
                    ?.takeIf { it >= 0 }
            } else {
                null
            }

        val startIndex = nextIndex ?: 0
        player.setMediaItems(remainingItems, startIndex, if (currentWasExcluded) 0L else currentPosition)
        player.prepare()
        player.playWhenReady = wasPlaying && nextIndex != null
    }

    private data class QueueSnapshot(
        val items: List<MediaItem>,
        val mediaIds: List<String>,
        val currentMediaId: String?,
        val currentPositionMs: Long,
        val playWhenReady: Boolean
    )

    private suspend fun refreshQueueForStreamQuality(maxBitRate: Int?) {
        val snapshot = withContext(Dispatchers.Main.immediate) {
            val items = (0 until player.mediaItemCount).map(player::getMediaItemAt)
            QueueSnapshot(
                items = items,
                mediaIds = items.map { it.mediaId },
                currentMediaId = player.currentMediaItem?.mediaId,
                currentPositionMs = player.currentPosition +
                    (player.currentMediaItem?.mediaMetadata?.let { it.streamOffsetMsOrZero() } ?: 0L),
                playWhenReady = player.playWhenReady
            )
        }
        val hasRemoteStreams = snapshot.items.any {
            val provider = it.mediaMetadata.providerIdOrNull()
            provider == "navidrome" || provider == "youtube" || provider == "jamendo"
        }
        if (snapshot.currentMediaId == null || !hasRemoteStreams) return

        val streamUris = musicRepository.getSongUris(snapshot.items.map { it.mediaId }).toMutableMap()
        val currentItem = snapshot.items.firstOrNull { it.mediaId == snapshot.currentMediaId }
        val currentOffsetMs = if (
            maxBitRate != null && currentItem?.mediaMetadata?.providerIdOrNull() == "navidrome"
        ) {
            (snapshot.currentPositionMs / 1000L) * 1000L
        } else {
            0L
        }
        if (currentOffsetMs > 0L) {
            musicRepository.getSongUri(snapshot.currentMediaId, currentOffsetMs)?.let {
                streamUris[snapshot.currentMediaId] = it
            }
        }
        val resolvedItems = snapshot.items.map { item ->
            val uri = streamUris[item.mediaId] ?: return@map item
            when (item.mediaMetadata.providerIdOrNull()) {
                "navidrome" -> item.withStreamUriAndOffset(
                    uri,
                    if (item.mediaId == snapshot.currentMediaId) currentOffsetMs else 0L
                )
                "youtube", "jamendo" -> item.buildUpon().setUri(Uri.parse(uri)).build()
                else -> item
            }
        }

        val anyUriChanged = snapshot.items.zip(resolvedItems).any { (old, new) ->
            old.localConfiguration?.uri != new.localConfiguration?.uri
        }
        if (!anyUriChanged) return

        withContext(Dispatchers.Main.immediate) {
            if (player.mediaItemCount != snapshot.items.size ||
                (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId } != snapshot.mediaIds ||
                player.currentMediaItem?.mediaId != snapshot.currentMediaId
            ) return@withContext

            val currentIndex = player.currentMediaItemIndex
            player.setMediaItems(
                resolvedItems,
                currentIndex,
                if (currentOffsetMs > 0L) 0L else snapshot.currentPositionMs
            )
            player.prepare()
            player.playWhenReady = snapshot.playWhenReady
        }
    }

    private fun flushCurrentTrack(completedAtEnd: Boolean = false) {
        val finished = activePlayTracker.finish(SystemClock.elapsedRealtime(), completedAtEnd) ?: return

        val job = playEventScope.launch(start = CoroutineStart.LAZY) {
            try {
                statsRepository.recordPlay(
                    songId = finished.songId,
                    artist = finished.artist,
                    album = finished.album,
                    albumId = finished.albumId,
                    startedAtEpochMs = finished.startedAtEpochMs,
                    msPlayed = finished.activeMs,
                    completed = finished.completed
                )
                if (finished.completed) {
                    musicRepository.scrobble(finished.songId)
                }
            } finally {
                val completedJob = coroutineContext[Job]
                synchronized(playEventJobsLock) {
                    completedJob?.let(playEventJobs::remove)
                    if (serviceDestroying && playEventJobs.isEmpty()) playEventScope.cancel()
                }
            }
        }
        synchronized(playEventJobsLock) { playEventJobs += job }
        job.start()
    }

    private data class LivePlaybackSnapshot(
        val queueIds: List<String>,
        val currentIndex: Int,
        val currentSongId: String,
        val positionMs: Long,
        val shuffleEnabled: Boolean,
        val repeatMode: Int
    )

    private fun capturePlaybackSnapshotOnMain(): LivePlaybackSnapshot? {
        if (isRestoringSession || player.mediaItemCount == 0) return null
        val currentItem = player.currentMediaItem ?: return null
        val currentId = currentItem.mediaId
        if (currentId.isBlank() || currentId.startsWith(EXTERNAL_AUDIO_MEDIA_ID_PREFIX)) return null

        val rawCurrentIndex = player.currentMediaItemIndex
        val filteredIds = ArrayList<String>(player.mediaItemCount)
        var filteredCurrentIndex = 0
        for (i in 0 until player.mediaItemCount) {
            val id = player.getMediaItemAt(i).mediaId
            if (id.isNotBlank() && !id.startsWith(EXTERNAL_AUDIO_MEDIA_ID_PREFIX)) {
                if (i == rawCurrentIndex) filteredCurrentIndex = filteredIds.size
                filteredIds += id
            }
        }
        if (filteredIds.isEmpty()) return null
        val bounded = boundPersistedQueue(filteredIds, filteredCurrentIndex)
        val effectiveSongId = bounded.currentSongId ?: return null
        val streamOffset = currentItem.mediaMetadata.streamOffsetMsOrZero()
        val positionMs = (player.currentPosition + streamOffset).coerceAtLeast(0L)
        return LivePlaybackSnapshot(
            queueIds = bounded.queueIds,
            currentIndex = bounded.currentIndex,
            currentSongId = effectiveSongId,
            positionMs = positionMs,
            shuffleEnabled = player.shuffleModeEnabled,
            repeatMode = player.repeatMode
        )
    }

    private suspend fun saveCapturedSnapshot(snapshot: LivePlaybackSnapshot) {
        preferencesRepository.setPlaybackSnapshot(
            queueIds = snapshot.queueIds,
            currentIndex = snapshot.currentIndex,
            currentSongId = snapshot.currentSongId,
            positionMs = snapshot.positionMs,
            shuffleEnabled = snapshot.shuffleEnabled,
            repeatMode = snapshot.repeatMode
        )
    }

    private fun persistPlaybackSnapshotAsync() {
        val snapshot = capturePlaybackSnapshotOnMain() ?: return
        serviceScope.launch {
            saveCapturedSnapshot(snapshot)
        }
    }

    private fun restoreLastSession() {
        serviceScope.launch {
            val prefs = preferencesRepository.preferences.first()
            val savedQueueIds = prefs.lastPlayedQueueIds
            val lastId = prefs.lastPlayedSongId
            val requestedIds = (savedQueueIds + listOfNotNull(lastId)).distinct()
            if (requestedIds.isEmpty()) return@launch

            val songsById = musicRepository.getSongsByIds(requestedIds).toMutableMap()
            val missingIds = requestedIds.filter { it !in songsById }
            val legacyByProviderRemoteId = if (missingIds.isNotEmpty()) {
                // Preferences may still contain pre-namespacing song IDs after a database migration.
                val allSongs = musicRepository.observeAllSongs().first()
                allSongs.forEach { song -> songsById.putIfAbsent(song.id, song) }
                missingIds.mapNotNull { id ->
                    allSongs.singleOrNull { it.providerRemoteId == id }?.let { id to it }
                }.toMap()
            } else {
                emptyMap()
            }

            val plan = buildRestoredQueuePlan(
                savedQueueIds = savedQueueIds,
                savedCurrentIndex = prefs.lastPlayedQueueIndex,
                lastPlayedSongId = lastId,
                lastPlayedPositionMs = prefs.lastPlayedPositionMs,
                songsById = songsById,
                legacySongsByProviderRemoteId = legacyByProviderRemoteId
            ) ?: return@launch

            val targetSong = plan.songs[plan.startIndex]
            val targetUri = musicRepository.resolvePlaybackUris(listOf(targetSong))[targetSong.id]
                ?: targetSong.uriString
            val targetItem = targetSong.copy(uriString = targetUri).toMediaItem()

            var startedRestore = false
            withContext(Dispatchers.Main.immediate) {
                if (player.mediaItemCount == 0) {
                    isRestoringSession = true
                    startedRestore = true
                    player.shuffleModeEnabled = prefs.lastPlayedShuffleEnabled
                    player.repeatMode = prefs.lastPlayedRepeatMode
                    player.setMediaItem(targetItem, plan.positionMs)
                    player.prepare()
                }
            }
            if (!startedRestore) return@launch

            try {
                if (plan.songs.size > 1) {
                    val prioritizedSurrounding = plan.songs.mapIndexedNotNull { index, song ->
                        if (index == plan.startIndex) null else index to song
                    }.sortedBy { (index, _) -> kotlin.math.abs(index - plan.startIndex) }
                        .map { it.second }
                    val resolvedUris = musicRepository.resolvePlaybackUris(prioritizedSurrounding)
                    val allItems = withContext(Dispatchers.Default) {
                        plan.songs.mapIndexed { index, song ->
                            if (index == plan.startIndex) {
                                targetItem
                            } else {
                                val uri = resolvedUris[song.id] ?: song.uriString
                                song.copy(uriString = uri).toMediaItem()
                            }
                        }
                    }
                    val itemsBefore = allItems.subList(0, plan.startIndex)
                    val itemsAfter = allItems.subList(plan.startIndex + 1, allItems.size)
                    withContext(Dispatchers.Main.immediate) {
                        if (player.mediaItemCount == 1 && player.currentMediaItem?.mediaId == targetItem.mediaId) {
                            if (itemsBefore.isNotEmpty()) player.addMediaItems(0, itemsBefore)
                            if (itemsAfter.isNotEmpty()) player.addMediaItems(itemsAfter)
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.Main.immediate) {
                    isRestoringSession = false
                }
            }

            val normalizedIds = plan.songs.map { it.id }
            if (normalizedIds != savedQueueIds || targetSong.id != lastId) {
                preferencesRepository.setPlaybackSnapshot(
                    queueIds = normalizedIds,
                    currentIndex = plan.startIndex,
                    currentSongId = targetSong.id,
                    positionMs = plan.positionMs,
                    shuffleEnabled = prefs.lastPlayedShuffleEnabled,
                    repeatMode = prefs.lastPlayedRepeatMode
                )
            }
        }
    }

    private fun startSavePositionTicker() {
        savePositionJob?.cancel()
        savePositionJob = serviceScope.launch {
            while (isActive) {
                delay(5000)
                val snapshot = withContext(Dispatchers.Main.immediate) {
                    capturePlaybackSnapshotOnMain()
                }
                if (snapshot != null) {
                    saveCapturedSnapshot(snapshot)
                }
            }
        }
    }

    private fun startFadeIn() {
        fadeInJob?.cancel()
        val durationMs = crossfadeSettings.durationMs.coerceAtLeast(200)
        fadeInJob = mainScope.launch {
            val steps = 20
            val stepDelayMs = (durationMs / steps).coerceAtLeast(10).toLong()
            player.volume = 0f
            for (step in 1..steps) {
                delay(stepDelayMs)
                player.volume = (step.toFloat() / steps).coerceIn(0f, 1f)
            }
            player.volume = 1f
            fadeInJob = null
        }
    }

    private fun startFadeTicker() {
        fadeTickerJob?.cancel()
        fadeTickerJob = mainScope.launch {
            while (isActive) {
                delay(250)
                val cf = crossfadeSettings
                if (!cf.enabled) continue
                if (!player.isPlaying || player.mediaItemCount == 0) continue

                val durationMs = player.duration
                if (durationMs <= 0) continue
                val remainingMs = durationMs - player.currentPosition
                val fadeWindowMs = cf.durationMs.coerceAtLeast(200).toLong()

                if (fadeInJob == null) {
                    player.volume = if (remainingMs in 0..fadeWindowMs && player.hasNextMediaItem()) {
                        (remainingMs.toFloat() / fadeWindowMs).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                }
            }
        }
    }

    private fun stopFading() {
        fadeInJob?.cancel()
        fadeInJob = null
        fadeTickerJob?.cancel()
        fadeTickerJob = null
        player.volume = 1f
    }
}

internal fun applyLiveMetadataUpdatesToPlayer(player: Player, songsById: Map<String, Song>): Int {
    var updatedCount = 0
    for (index in 0 until player.mediaItemCount) {
        val existing = player.getMediaItemAt(index)
        val updatedSong = songsById[existing.mediaId] ?: continue
        if (existing.hasEquivalentSongMetadata(updatedSong)) continue
        player.replaceMediaItem(index, existing.withUpdatedSongMetadata(updatedSong))
        updatedCount++
    }
    return updatedCount
}
