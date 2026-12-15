package com.necroware.terminusplayer.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.ListenableFuture
import com.necroware.terminusplayer.util.albumIdOrNull
import com.necroware.terminusplayer.util.bitrateKbpsOrNegative
import com.necroware.terminusplayer.util.isLosslessFormat
import com.necroware.terminusplayer.util.sizeBytesOrZero
import com.necroware.terminusplayer.util.toBitDepthLabel
import com.necroware.terminusplayer.util.toCodecLabel
import com.necroware.terminusplayer.util.toSampleRateLabel
import com.necroware.terminusplayer.util.selectedAudioFormat
import com.necroware.terminusplayer.util.toAudioFormatLabel
import com.necroware.terminusplayer.util.providerIdOrNull
import com.necroware.terminusplayer.util.streamOffsetMsOrZero
import com.necroware.terminusplayer.util.withStreamUriAndOffset
import com.necroware.terminusplayer.util.toMediaItem
import com.necroware.terminusplayer.util.EXTERNAL_AUDIO_MEDIA_ID_PREFIX
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.data.model.isSongPlayableOffline
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import androidx.media3.common.C
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.atomic.AtomicLong

data class NowPlayingState(
    val mediaId: String? = null,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumId: String = "",
    val artworkUri: String? = null,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val isPlaying: Boolean = false,
    /**
     * Whether playback is requested (the play/pause the user or a remote chose). Unlike
     * [isPlaying] it stays true while a skip buffers the next track.
     */
    val playWhenReady: Boolean = false,
    /**
     * Whether the play/pause control should offer "play" (Media3 `Util.shouldShowPlayButton`):
     * follows the play intent, so it does not flip while a skip buffers.
     */
    val showPlayButton: Boolean = true,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val audioFormatLabel: String = "—",
    val codecLabel: String = "—",
    val sampleRateLabel: String = "—",
    val isLossless: Boolean = false,
    val bitDepthLabel: String = "—",
    val bitrateKbps: Int = -1,
    val channelCount: Int = 2,
    val audioSessionId: Int = -1,
    val eqStatusLabel: String = "OFF",
    val eqPresetName: String = "Flat",
    val audioOutputDeviceName: String = "Speaker",
    val sizeBytes: Long = 0L,
    val isConnected: Boolean = false,
    val connectionError: String? = null,
    /** Item a "previous" would reach (shuffle and repeat applied), or null at the start of the queue. */
    val previous: QueueNeighbour? = null,
    /** Item a "next" would reach (shuffle and repeat applied), or null at the end of the queue. */
    val next: QueueNeighbour? = null,
    /**
     * Which way the last track change moved through the queue: [TRACK_CHANGE_FORWARD] or
     * [TRACK_CHANGE_BACKWARD]. Derived from the timeline, so notification and headset skips count.
     */
    val transitionDirection: Int = TRACK_CHANGE_FORWARD
)

/**
 * Wraps a Media3 [MediaController] connected to [MusicService].
 * Exposes playback state as a StateFlow for Compose screens to collect.
 * Position is NOT polled continuously here — screens should poll on their
 * own coroutine while visible to avoid unnecessary background work.
 */
@OptIn(UnstableApi::class)
@Singleton
class PlaybackController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val musicRepository: MusicRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val systemNetworkState: SystemNetworkState
) {

    private var controller: MediaController? = null
    private var connectionFuture: ListenableFuture<MediaController>? = null
    private val readyCallbacks = mutableListOf<() -> Unit>()
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var queueResolutionJob: Job? = null
    private val queueRequestGeneration = AtomicLong(0L)
    private var seekResolutionJob: Job? = null
    private var fullQueueSongs: List<Song>? = null
    private var isQueueFilteredOffline: Boolean = false

    init {
        playbackScope.launch {
            systemNetworkState.isOnline.collect { online ->
                if (online && isQueueFilteredOffline) {
                    restoreFullQueueOnNetworkAvailable()
                }
            }
        }
    }

    // Where the current item sits in the timeline, used to tell which way the next track change went.
    // Moves with queue edits around the same item, and to a new item only on a real transition.
    private var anchorIndex = C.INDEX_UNSET
    private var anchorMediaId: String? = null
    private var lastObservedSessionErrorSeq = 0L

    private val controllerListener = object : MediaController.Listener {
        override fun onDisconnected(controller: MediaController) {
            if (this@PlaybackController.controller === controller) {
                controller.removeListener(listener)
                this@PlaybackController.controller = null
                _state.value = _state.value.copy(
                    isConnected = false,
                    isPlaying = false,
                    playWhenReady = false,
                    showPlayButton = true,
                    connectionError = "Playback service disconnected"
                )
            }
        }

        override fun onExtrasChanged(controller: MediaController, extras: android.os.Bundle) {
            val sessionId = extras.getInt(EXTRA_AUDIO_SESSION_ID, -1)
            val eqStatus = extras.getString(EXTRA_EQ_STATUS_LABEL)
            val presetName = extras.getString(EXTRA_EQ_PRESET_NAME)
            val outputDevice = extras.getString(EXTRA_AUDIO_OUTPUT_DEVICE)
            val errSeq = extras.getLong(EXTRA_PLAYBACK_ERROR_SEQ, 0L)
            val errMessage = extras.getString(EXTRA_PLAYBACK_ERROR_MESSAGE)
            val errMediaId = extras.getString(EXTRA_PLAYBACK_ERROR_MEDIA_ID)

            val hasNewError = errSeq > lastObservedSessionErrorSeq && !errMessage.isNullOrBlank()
            if (hasNewError) {
                lastObservedSessionErrorSeq = errSeq
                _playbackErrors.tryEmit(
                    PlaybackErrorEvent(
                        sequence = errSeq,
                        mediaId = errMediaId,
                        message = errMessage!!,
                        recoveredBySkip = controller.mediaItemCount > 1
                    )
                )
            }

            _state.value = _state.value.copy(
                audioSessionId = if (sessionId > 0) sessionId else _state.value.audioSessionId,
                eqStatusLabel = eqStatus ?: _state.value.eqStatusLabel,
                eqPresetName = presetName ?: _state.value.eqPresetName,
                audioOutputDeviceName = outputDevice ?: _state.value.audioOutputDeviceName,
                connectionError = if (hasNewError) errMessage else _state.value.connectionError
            )
        }
    }

    private val _state = MutableStateFlow(NowPlayingState())
    val state: StateFlow<NowPlayingState> = _state

    private val _playbackErrors = MutableSharedFlow<PlaybackErrorEvent>(extraBufferCapacity = 16)
    val playbackErrors: SharedFlow<PlaybackErrorEvent> = _playbackErrors.asSharedFlow()

    private val _queueVersion = MutableStateFlow(0)

    /**
     * Bumped whenever the queue, the current item or the shuffle order may have changed. Cheap to
     * keep current; the queue itself is only built ([queueSnapshot]) while the queue sheet is shown.
     */
    val queueVersion: StateFlow<Int> = _queueVersion

    private val listener = object : Player.Listener {
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // Queue error recovery is owned exclusively by MusicService; PlaybackController only
            // surfaces error notifications so two listeners never double-remove items from the queue.
            val c = controller
            val isSingleItemStop = (c?.mediaItemCount ?: 0) <= 1
            val message = error.message?.takeIf { it.isNotBlank() } ?: "Unable to play this audio file"
            _state.value = _state.value.copy(
                isPlaying = if (isSingleItemStop) false else _state.value.isPlaying,
                connectionError = message
            )
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            updateFromController()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            controller?.let { c ->
                if (c.currentMediaItem?.mediaId == anchorMediaId) updateAnchor(c)
            }
            updateFromController()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            controller?.let { c ->
                val sameTrackRefresh = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                    mediaItem?.mediaId != null &&
                    mediaItem.mediaId == anchorMediaId
                if (!sameTrackRefresh) {
                    val direction = if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                        TRACK_CHANGE_FORWARD
                    } else {
                        c.currentTimeline.trackChangeDirection(anchorIndex, c.currentMediaItemIndex, c.repeatMode, c.shuffleModeEnabled)
                    }
                    _state.value = _state.value.copy(transitionDirection = direction)
                    updateAnchor(c)
                }
            }
            updateFromController()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.value = _state.value.copy(isPlaying = isPlaying)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            _state.value = _state.value.copy(playWhenReady = playWhenReady, showPlayButton = Util.shouldShowPlayButton(controller))
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _state.value = _state.value.copy(showPlayButton = Util.shouldShowPlayButton(controller))
        }

        // Both change which items are the neighbours, so refresh everything.
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            updateFromController()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            updateFromController()
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            applyTracks(tracks)
        }
    }

    private fun applyTracks(tracks: androidx.media3.common.Tracks) {
        val format = tracks.selectedAudioFormat()
        _state.value = _state.value.copy(
            audioFormatLabel = format?.toAudioFormatLabel() ?: "—",
            codecLabel = format?.toCodecLabel() ?: "—",
            sampleRateLabel = format?.toSampleRateLabel() ?: "—",
            isLossless = format?.isLosslessFormat() ?: false,
            bitDepthLabel = format?.toBitDepthLabel() ?: "—",
            bitrateKbps = format?.bitrateKbpsOrNegative() ?: -1,
            channelCount = format?.channelCount ?: 2
        )
    }

    internal val playerListenerForTest: Player.Listener get() = listener
    internal val controllerListenerForTest: MediaController.Listener get() = controllerListener

    internal fun attachTestController(mc: MediaController?) {
        controller = mc
    }

    fun connect(onReady: () -> Unit = {}) {
        if (controller != null) {
            onReady()
            return
        }
        readyCallbacks += onReady
        if (connectionFuture != null) return
        val sessionToken = SessionToken(context, ComponentName(context, MusicService::class.java))
        val future = MediaController.Builder(context, sessionToken)
            .setListener(controllerListener)
            .buildAsync()
        connectionFuture = future
        future.addListener({
            try {
                val connectedController = future.get()
                connectionFuture = null
                controller = connectedController
                connectedController.addListener(listener)
                val initialSessionId = connectedController.sessionExtras.getInt("audio_session_id", -1)
                val initialEqStatus = connectedController.sessionExtras.getString("eq_status_label")
                val initialPreset = connectedController.sessionExtras.getString("eq_preset_name")
                val initialDevice = connectedController.sessionExtras.getString("audio_output_device")
                _state.value = _state.value.copy(
                    isConnected = true,
                    connectionError = null,
                    audioSessionId = if (initialSessionId > 0) initialSessionId else _state.value.audioSessionId,
                    eqStatusLabel = initialEqStatus ?: _state.value.eqStatusLabel,
                    eqPresetName = initialPreset ?: _state.value.eqPresetName,
                    audioOutputDeviceName = initialDevice ?: _state.value.audioOutputDeviceName
                )
                updateAnchor(connectedController)
                updateFromController()
                readyCallbacks.toList().also { readyCallbacks.clear() }.forEach { it() }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                connectionFailed("Playback service connection was interrupted")
            } catch (e: Exception) {
                connectionFailed(e.cause?.message ?: e.message ?: "Unable to connect to playback service")
            }
        }, MoreExecutors.directExecutor())
    }

    fun reconnect(onReady: () -> Unit = {}) = connect(onReady)

    private fun connectionFailed(message: String) {
        connectionFuture = null
        readyCallbacks.clear()
        controller = null
        _state.value = _state.value.copy(isConnected = false, connectionError = message)
    }

    fun release() {
        connectionFuture?.cancel(true)
        connectionFuture = null
        readyCallbacks.clear()
        queueResolutionJob?.cancel()
        queueResolutionJob = null
        controller?.removeListener(listener)
        controller?.release()
        controller = null
        _state.value = _state.value.copy(isConnected = false, isPlaying = false, playWhenReady = false, showPlayButton = true)
    }

    fun playSongs(items: List<MediaItem>, startIndex: Int) {
        val generation = queueRequestGeneration.incrementAndGet()
        _state.value = _state.value.copy(connectionError = null)
        fullQueueSongs = null
        isQueueFilteredOffline = false
        playSongsWithItems({ items }, startIndex, generation = generation)
    }

    fun playSongsFromSongs(songs: List<Song>, startIndex: Int, onQueueStarted: () -> Unit = {}) {
        val generation = queueRequestGeneration.incrementAndGet()
        _state.value = _state.value.copy(connectionError = null)

        val isOnline = systemNetworkState.isCurrentlyOnline()
        val effectiveSongs: List<Song>
        val effectiveStartIndex: Int

        if (!isOnline) {
            val playableSongs = songs.filter(::isSongPlayableOffline)
            if (playableSongs.isNotEmpty()) {
                fullQueueSongs = songs
                isQueueFilteredOffline = playableSongs.size < songs.size
                val selectedSong = songs.getOrNull(startIndex)
                effectiveSongs = playableSongs
                effectiveStartIndex = if (selectedSong != null) {
                    val matchingIndex = playableSongs.indexOfFirst { it.id == selectedSong.id }
                    if (matchingIndex >= 0) matchingIndex else 0
                } else {
                    0
                }
            } else {
                fullQueueSongs = null
                isQueueFilteredOffline = false
                effectiveSongs = songs
                effectiveStartIndex = startIndex
            }
        } else {
            fullQueueSongs = null
            isQueueFilteredOffline = false
            effectiveSongs = songs
            effectiveStartIndex = startIndex
        }

        playSongsWithItems(
            itemsProvider = { withContext(Dispatchers.Default) { effectiveSongs.map { it.toMediaItem() } } },
            startIndex = effectiveStartIndex,
            songsForResolution = effectiveSongs,
            generation = generation,
            onQueueStarted = onQueueStarted
        )
    }

    fun playExternalAudio(uri: Uri) {
        val generation = queueRequestGeneration.incrementAndGet()
        connect {
            queueResolutionJob?.cancel()
            queueResolutionJob = playbackScope.launch {
                try {
                    val item = createExternalAudioItem(uri)
                    if (generation != queueRequestGeneration.get()) return@launch
                    withContext(Dispatchers.Main.immediate) {
                        if (generation != queueRequestGeneration.get()) return@withContext
                        _state.value = _state.value.copy(connectionError = null)
                        controller?.apply {
                            setMediaItem(item)
                            prepare()
                            play()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.value = _state.value.copy(connectionError = e.message ?: "Unable to open this audio file")
                }
            }
        }
    }

    private suspend fun createExternalAudioItem(uri: Uri): MediaItem = withContext(Dispatchers.IO) {
        musicRepository.getSongByUri(uri.toString())?.let { song ->
            return@withContext song.copy(uriString = uri.toString()).toMediaItem()
        }

        var displayName: String? = null
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) displayName = cursor.getString(nameIndex)
                }
            }
        } catch (_: Exception) {
            // Some providers do not support metadata queries; the URI still can be played.
        }
        val fallbackName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "Unknown audio"
        val title = (displayName ?: fallbackName).substringAfterLast('/').substringBeforeLast('.', displayName ?: fallbackName)
            .ifBlank { "Unknown audio" }
        val metadata = MediaMetadata.Builder().setTitle(title).build()
        MediaItem.Builder()
            .setMediaId(EXTERNAL_AUDIO_MEDIA_ID_PREFIX + uri)
            .setUri(uri)
            .setMediaMetadata(metadata)
            .build()
    }

    /** Inserts a track immediately after the current item without interrupting playback. */
    fun playSongNext(song: Song) {
        playbackScope.launch {
            try {
                musicRepository.ensureTrackPersisted(song)
                val resolvedUri = musicRepository.getSongUris(listOf(song.id))[song.id] ?: song.uriString
                val item = withContext(Dispatchers.Default) {
                    song.copy(uriString = resolvedUri).toMediaItem()
                }
                withContext(Dispatchers.Main.immediate) {
                    val player = controller ?: return@withContext
                    val currentIndex = player.currentMediaItemIndex
                    if (player.mediaItemCount == 0) {
                        player.playWhenReady = false
                        player.setMediaItem(item)
                        player.prepare()
                        return@withContext
                    }

                    if (currentIndex >= 0 && currentIndex < player.mediaItemCount &&
                        player.getMediaItemAt(currentIndex).mediaId == song.id
                    ) return@withContext

                    val existingIndex = (0 until player.mediaItemCount)
                        .firstOrNull { player.getMediaItemAt(it).mediaId == song.id }
                    if (existingIndex == currentIndex + 1) return@withContext
                    if (existingIndex != null) player.removeMediaItem(existingIndex)

                    val updatedCurrentIndex = player.currentMediaItemIndex
                    val insertIndex = if (updatedCurrentIndex == C.INDEX_UNSET) {
                        player.mediaItemCount
                    } else {
                        (updatedCurrentIndex + 1).coerceAtMost(player.mediaItemCount)
                    }
                    player.addMediaItem(insertIndex, item)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(connectionError = e.message ?: "Unable to queue track")
            }
        }
    }

    private fun playSongsWithItems(
        itemsProvider: suspend () -> List<MediaItem>,
        startIndex: Int,
        songsForResolution: List<Song>? = null,
        generation: Long,
        onQueueStarted: () -> Unit = {}
    ) {
        connect {
            queueResolutionJob?.cancel()
            queueResolutionJob = playbackScope.launch {
                try {
                    val safeStartIndex = startIndex.coerceAtLeast(0)

                    // Fast-path for queues:
                    // Immediately resolve and start the selected track so playback begins instantly (<300ms),
                    // then populate the surrounding queue asynchronously without interrupting playback.
                    if (songsForResolution != null && songsForResolution.isNotEmpty()) {
                        val boundedStartIndex = safeStartIndex.coerceIn(0, songsForResolution.lastIndex)
                        val selectedSong = songsForResolution[boundedStartIndex]
                        musicRepository.ensureTrackPersisted(selectedSong)
                        val resolvedTargetUri = musicRepository.resolvePlaybackUris(listOf(selectedSong))[selectedSong.id]
                            ?: selectedSong.uriString
                        val targetItem = selectedSong.copy(uriString = resolvedTargetUri).toMediaItem()

                        if (generation != queueRequestGeneration.get()) return@launch
                        withContext(Dispatchers.Main.immediate) {
                            if (generation != queueRequestGeneration.get()) return@withContext
                            val activeController = controller ?: return@withContext
                            _state.value = _state.value.copy(connectionError = null)
                            activeController.setMediaItem(targetItem, 0L)
                            activeController.prepare()
                            activeController.play()
                            onQueueStarted()
                        }

                        if (songsForResolution.size <= 1) return@launch

                        val items = itemsProvider()
                        if (items.isEmpty() || generation != queueRequestGeneration.get()) return@launch

                        // Ensure all tracks in the active queue are persisted in Room
                        musicRepository.ensureTracksPersisted(songsForResolution)

                        // Prioritize resolving tracks closest to the playing song first
                        val prioritizedSongs = songsForResolution.mapIndexed { index, song -> index to song }
                            .sortedBy { (index, _) -> kotlin.math.abs(index - boundedStartIndex) }
                            .map { it.second }
                        val resolvedUris = musicRepository.resolvePlaybackUris(prioritizedSongs)
                        val resolvedItems = items.map { item ->
                            resolvedUris[item.mediaId]?.let { item.buildUpon().setUri(Uri.parse(it)).build() } ?: item
                        }
                        if (generation != queueRequestGeneration.get()) return@launch

                        withContext(Dispatchers.Main.immediate) {
                            if (generation != queueRequestGeneration.get()) return@withContext
                            val activeController = controller ?: return@withContext
                            if (activeController.currentMediaItem?.mediaId == targetItem.mediaId) {
                                val itemsBefore = resolvedItems.subList(0, boundedStartIndex)
                                val itemsAfter = resolvedItems.subList(boundedStartIndex + 1, resolvedItems.size)
                                if (itemsBefore.isNotEmpty()) {
                                    activeController.addMediaItems(0, itemsBefore)
                                }
                                if (itemsAfter.isNotEmpty()) {
                                    activeController.addMediaItems(itemsAfter)
                                }
                            }
                        }
                        return@launch
                    }

                    val items = itemsProvider()
                    if (items.isEmpty()) return@launch
                    val boundedIndex = safeStartIndex.coerceIn(0, items.lastIndex)
                    val resolvedUris = if (songsForResolution != null) {
                        musicRepository.resolvePlaybackUris(songsForResolution)
                    } else {
                        musicRepository.getSongUris(items.map { it.mediaId })
                    }
                    val resolvedItems = items.map { item ->
                        resolvedUris[item.mediaId]?.let { item.buildUpon().setUri(Uri.parse(it)).build() } ?: item
                    }
                    if (generation != queueRequestGeneration.get()) return@launch
                    withContext(Dispatchers.Main.immediate) {
                        if (generation != queueRequestGeneration.get()) return@withContext
                        val activeController = controller ?: return@withContext
                        _state.value = _state.value.copy(connectionError = null)
                        activeController.setMediaItems(resolvedItems, boundedIndex, 0L)
                        activeController.prepare()
                        activeController.play()
                        onQueueStarted()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.value = _state.value.copy(connectionError = e.message ?: "Unable to prepare playback")
                }
            }
        }
    }

    /** Media3's standard action: follows the play intent; from ENDED it restarts, from IDLE it prepares. */
    fun togglePlayPause() {
        Util.handlePlayPauseButtonAction(controller)
    }

    fun stopPlayback() {
        fullQueueSongs = null
        isQueueFilteredOffline = false
        controller?.apply {
            stop()
            clearMediaItems()
        }
        _state.value = _state.value.copy(
            mediaId = null,
            title = "",
            artist = "",
            album = "",
            artworkUri = null,
            durationMs = 0L,
            positionMs = 0L,
            isPlaying = false,
            connectionError = null,
            previous = null,
            next = null
        )
    }

    fun setVolume(volume: Float) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val maxVolume = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val targetVolume = (volume * maxVolume).toInt().coerceIn(0, maxVolume)
        audioManager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, targetVolume, 0)
    }

    fun currentVolume(): Float {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val maxVolume = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        if (maxVolume == 0) return 1f
        val current = audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        return current.toFloat() / maxVolume
    }

    fun skipToNext() = controller?.seekToNext()
    fun skipToPrevious() = controller?.seekToPrevious()

    /** Always moves to the next item; swipe-to-skip uses it because the next cover is already showing. */
    fun skipToNextItem() = controller?.seekToNextMediaItem()

    /**
     * Always moves to the previous item, never restarts the current one: a swipe has already shown
     * the previous cover sliding in, unlike the |<< button which follows Media3's 3-second rule.
     */
    fun skipToPreviousItem() = controller?.seekToPreviousMediaItem()

    fun seekTo(positionMs: Long) {
        val targetPositionMs = positionMs.coerceAtLeast(0L)
        val activeController = controller ?: return
        val currentItem = activeController.currentMediaItem ?: return
        if (currentItem.mediaMetadata.providerIdOrNull() != "navidrome") {
            activeController.seekTo(targetPositionMs)
            return
        }

        seekResolutionJob?.cancel()
        seekResolutionJob = playbackScope.launch {
            val maxBitRate = preferencesRepository.preferences.first().maxBitRate
            if (maxBitRate == null) {
                withContext(Dispatchers.Main.immediate) {
                    if (controller === activeController && controller?.currentMediaItem?.mediaId == currentItem.mediaId) {
                        activeController.seekTo(targetPositionMs)
                    }
                }
                return@launch
            }

            val snapshot = withContext(Dispatchers.Main.immediate) {
                if (controller !== activeController || activeController.currentMediaItem?.mediaId != currentItem.mediaId) {
                    return@withContext null
                }
                val items = (0 until activeController.mediaItemCount).map(activeController::getMediaItemAt)
                Triple(items, activeController.currentMediaItemIndex, activeController.playWhenReady)
            } ?: return@launch

            val streamOffsetMs = (targetPositionMs / 1000L) * 1000L
            val uri = musicRepository.getSongUri(currentItem.mediaId, streamOffsetMs) ?: return@launch
            if (!uri.startsWith("http://") && !uri.startsWith("https://")) return@launch
            val resolvedItems = snapshot.first.map { item ->
                if (item.mediaId == currentItem.mediaId) {
                    item.withStreamUriAndOffset(uri, streamOffsetMs)
                } else {
                    item
                }
            }

            withContext(Dispatchers.Main.immediate) {
                if (controller !== activeController ||
                    activeController.currentMediaItem?.mediaId != currentItem.mediaId ||
                    (0 until activeController.mediaItemCount).map { activeController.getMediaItemAt(it).mediaId } !=
                    snapshot.first.map { it.mediaId }
                ) return@withContext

                activeController.setMediaItems(resolvedItems, snapshot.second, 0L)
                activeController.prepare()
                activeController.playWhenReady = snapshot.third
            }
        }
    }

    fun toggleShuffle() {
        controller?.apply { shuffleModeEnabled = !shuffleModeEnabled }
    }

    fun cycleRepeatMode() {
        controller?.apply {
            repeatMode = when (repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }

    fun currentPositionMs(): Long = controller?.let { player ->
        player.currentPosition + (player.currentMediaItem?.mediaMetadata?.streamOffsetMsOrZero() ?: 0L)
    } ?: 0L
    fun durationMs(): Long = controller?.duration?.coerceAtLeast(0L) ?: 0L
    fun bufferedPositionMs(): Long = controller?.bufferedPosition ?: 0L

    @UnstableApi
    private fun updateFromController() {
        val c = controller ?: return
        val metadata = c.mediaMetadata
        val itemMetadata = c.currentMediaItem?.mediaMetadata
        val isSongItem = itemMetadata?.providerIdOrNull() != null
        val effectiveTitle = (if (isSongItem) itemMetadata?.title else null)?.toString()?.takeIf { it.isNotBlank() }
            ?: metadata.title?.toString().orEmpty()
        val effectiveArtist = (if (isSongItem) itemMetadata?.artist else null)?.toString()
            ?: metadata.artist?.toString().orEmpty()
        val effectiveAlbum = (if (isSongItem) itemMetadata?.albumTitle else null)?.toString()
            ?: metadata.albumTitle?.toString().orEmpty()
        val effectiveArtworkUri = if (isSongItem) {
            itemMetadata?.artworkUri?.toString()
        } else {
            metadata.artworkUri?.toString()
        }
        val actualDurationMs = c.duration
        val streamOffsetMs = itemMetadata?.streamOffsetMsOrZero() ?: 0L
        val knownDurationMs = itemMetadata?.durationMs
            ?: metadata.durationMs
            ?: 0L
        val neighbours = c.currentTimeline.neighbourIndices(c.currentMediaItemIndex, c.repeatMode, c.shuffleModeEnabled)
        _state.value = _state.value.copy(
            mediaId = c.currentMediaItem?.mediaId,
            title = effectiveTitle,
            artist = effectiveArtist,
            album = effectiveAlbum,
            albumId = metadata.albumIdOrNull() ?: "",
            artworkUri = effectiveArtworkUri,
            sizeBytes = metadata.sizeBytesOrZero(),
            durationMs = when {
                actualDurationMs > 0L && (knownDurationMs <= 0L || (knownDurationMs < 36_000L && actualDurationMs > 36_000L)) -> actualDurationMs + streamOffsetMs
                knownDurationMs > 0L -> knownDurationMs
                actualDurationMs > 0L -> actualDurationMs + streamOffsetMs
                else -> 0L
            },
            isPlaying = c.isPlaying,
            playWhenReady = c.playWhenReady,
            showPlayButton = Util.shouldShowPlayButton(c),
            shuffleEnabled = c.shuffleModeEnabled,
            repeatMode = c.repeatMode,
            previous = c.neighbourAt(neighbours.previous),
            next = c.neighbourAt(neighbours.next)
        )
        applyTracks(c.currentTracks)
        _queueVersion.value++
    }

    /**
     * What the queue sheet needs from the controller: the items (immutable, so they can be read on
     * another thread), the playback order and the current item. Main thread; only collects references,
     * the rows are built from it off the main thread ([QueueSource.toState]).
     */
    fun queueSource(): QueueSource? {
        val c = controller ?: return null
        // Named so a system trace shows what the sheet costs on the main thread with large queues.
        android.os.Trace.beginSection("Terminus:queueSource")
        try {
            val shuffle = c.shuffleModeEnabled
            return QueueSource(
                items = List(c.mediaItemCount) { c.getMediaItemAt(it) },
                order = c.currentTimeline.playbackOrder(shuffle),
                currentIndex = c.currentMediaItemIndex,
                shuffle = shuffle
            )
        } finally {
            android.os.Trace.endSection()
        }
    }

    /** Moves the queue item at [fromIndex] to [toIndex] (queue indices, as Media3's moveMediaItem). */
    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val c = controller ?: return
        if (fromIndex !in 0 until c.mediaItemCount || toIndex !in 0 until c.mediaItemCount) return
        c.moveMediaItem(fromIndex, toIndex)
    }

    /** Removes the queue item at [index]; returns what is needed to undo it. */
    fun removeQueueItem(index: Int): RemovedQueueItem? {
        val c = controller ?: return null
        if (index !in 0 until c.mediaItemCount) return null
        val item = c.getMediaItemAt(index)
        val removed = RemovedQueueItem(
            index = index,
            mediaItem = item,
            title = item.mediaMetadata.title?.toString().orEmpty(),
            wasCurrent = index == c.currentMediaItemIndex,
            positionMs = c.currentPosition,
            playWhenReady = c.playWhenReady
        )
        c.removeMediaItem(index)
        return removed
    }

    /** Puts a removed item back; if it was the current track, playback returns to it where it was. */
    fun restoreQueueItem(removed: RemovedQueueItem) {
        playbackScope.launch {
            try {
                val item = playableItem(removed.mediaItem)
                if (item == null) {
                    _state.value = _state.value.copy(connectionError = "Unable to restore the removed track")
                    return@launch
                }
                withContext(Dispatchers.Main.immediate) {
                    val c = controller ?: return@withContext
                    val plan = undoPlan(removed, c.mediaItemCount)
                    c.addMediaItem(plan.insertIndex, item)
                    if (plan.seekToInserted) {
                        c.seekTo(plan.insertIndex, plan.positionMs)
                        if (c.playbackState == Player.STATE_IDLE) c.prepare()
                        c.playWhenReady = removed.playWhenReady
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(connectionError = e.message ?: "Unable to restore the removed track")
            }
        }
    }

    /**
     * An item the player can play again. Items read back through the MediaController carry no
     * playback URI (the player drops them silently when re-added), so they are rebuilt the way
     * [playSongNext] builds them.
     */
    private suspend fun playableItem(item: MediaItem): MediaItem? {
        if (item.localConfiguration != null) return item
        val id = item.mediaId
        if (id.startsWith(EXTERNAL_AUDIO_MEDIA_ID_PREFIX)) {
            return createExternalAudioItem(Uri.parse(id.removePrefix(EXTERNAL_AUDIO_MEDIA_ID_PREFIX)))
        }
        val song = musicRepository.getSong(id) ?: return null
        val resolvedUri = musicRepository.getSongUris(listOf(id))[id] ?: song.uriString
        return withContext(Dispatchers.Default) { song.copy(uriString = resolvedUri).toMediaItem() }
    }

    /** Jumps to the queue item at [index] from its start. */
    fun playQueueItem(index: Int) {
        val c = controller ?: return
        if (index !in 0 until c.mediaItemCount) return
        c.seekTo(index, 0L)
    }

    /**
     * When Wi-Fi/network connectivity returns, restore any missing server/online tracks
     * back into the active queue in their proper order without interrupting playback.
     */
    private fun restoreFullQueueOnNetworkAvailable() {
        val fullSongs = fullQueueSongs ?: return
        val activeController = controller ?: return
        if (!isQueueFilteredOffline) return

        playbackScope.launch {
            try {
                val fullItems = withContext(Dispatchers.Default) { fullSongs.map { it.toMediaItem() } }
                val resolvedUris = musicRepository.resolvePlaybackUris(fullSongs)
                val fullResolvedItems = fullItems.map { item ->
                    resolvedUris[item.mediaId]?.let { item.buildUpon().setUri(Uri.parse(it)).build() } ?: item
                }

                withContext(Dispatchers.Main.immediate) {
                    val currentC = controller ?: return@withContext
                    if (currentC !== activeController) return@withContext
                    val currentItem = currentC.currentMediaItem ?: return@withContext
                    val currentSongId = currentItem.mediaId

                    val fullTargetIndex = fullSongs.indexOfFirst { it.id == currentSongId }
                    if (fullTargetIndex < 0) return@withContext

                    // Replace the pruned items around the current song with the full playlist
                    val itemsBefore = fullResolvedItems.subList(0, fullTargetIndex)
                    val itemsAfter = fullResolvedItems.subList(fullTargetIndex + 1, fullResolvedItems.size)

                    val currentIndex = currentC.currentMediaItemIndex
                    if (currentIndex < 0) return@withContext

                    // Remove items before and after current
                    if (currentC.mediaItemCount > currentIndex + 1) {
                        currentC.removeMediaItems(currentIndex + 1, currentC.mediaItemCount)
                    }
                    if (currentIndex > 0) {
                        currentC.removeMediaItems(0, currentIndex)
                    }

                    // Add full items back in their original order
                    if (itemsBefore.isNotEmpty()) {
                        currentC.addMediaItems(0, itemsBefore)
                    }
                    if (itemsAfter.isNotEmpty()) {
                        currentC.addMediaItems(itemsAfter)
                    }

                    isQueueFilteredOffline = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Non-fatal, queue remains as is
            }
        }
    }

    private fun updateAnchor(c: MediaController) {
        anchorIndex = c.currentMediaItemIndex
        anchorMediaId = c.currentMediaItem?.mediaId
    }

    private fun MediaController.neighbourAt(index: Int): QueueNeighbour? {
        if (index == C.INDEX_UNSET || index !in 0 until mediaItemCount) return null
        val item = getMediaItemAt(index)
        return QueueNeighbour(
            mediaId = item.mediaId,
            title = item.mediaMetadata.title?.toString().orEmpty(),
            artist = item.mediaMetadata.artist?.toString().orEmpty(),
            artworkUri = item.mediaMetadata.artworkUri?.toString()
        )
    }
}
