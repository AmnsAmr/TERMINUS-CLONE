package com.necroware.terminusplayer.ui.screens.nowplaying

import com.necroware.terminusplayer.ui.components.TerminalActionText
import com.necroware.terminusplayer.ui.components.CrtScanlineOverlay
import com.necroware.terminusplayer.ui.components.CrtCollapseOverlay
import com.necroware.terminusplayer.ui.components.TerminalCursorGlyph
import com.necroware.terminusplayer.ui.components.rememberTerminalHaptics
import com.necroware.terminusplayer.ui.theme.LocalAppPalette
import androidx.compose.runtime.CompositionLocalProvider

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.delay
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.window.Dialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.necroware.terminusplayer.ui.TestTags
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.necroware.terminusplayer.ui.components.AudioMonitorCard
import com.necroware.terminusplayer.data.prefs.MotionPreference
import com.necroware.terminusplayer.playback.WaveformData
import com.necroware.terminusplayer.ui.components.BlockSeekBar
import com.necroware.terminusplayer.ui.components.WaveformSeekBar
import com.necroware.terminusplayer.ui.components.FullTransportControls
import com.necroware.terminusplayer.ui.components.PlaybackArt
import com.necroware.terminusplayer.ui.components.PrefetchSwipeArt
import com.necroware.terminusplayer.ui.components.SongArt
import com.necroware.terminusplayer.data.model.isDisplayableArtworkUri
import com.necroware.terminusplayer.data.repository.enrichment.MetadataEnrichmentStage
import com.necroware.terminusplayer.ui.components.SwipeSkipPager
import com.necroware.terminusplayer.ui.components.rememberSwipeSkipState
import com.necroware.terminusplayer.ui.components.swipeToSkip
import com.necroware.terminusplayer.data.prefs.PlaybackArtStyle
import com.necroware.terminusplayer.playback.TRACK_CHANGE_FORWARD
import com.necroware.terminusplayer.ui.components.visualizer.WarpPresetSettings
import com.necroware.terminusplayer.ui.components.visualizer.WarpVisualizer
import com.necroware.terminusplayer.ui.components.visualizer.collectSpectrum
import com.necroware.terminusplayer.ui.navigation.MotionTokens
import com.necroware.terminusplayer.ui.navigation.MotionTransitionSpec
import com.necroware.terminusplayer.ui.navigation.fadeInOrNone
import com.necroware.terminusplayer.ui.navigation.fadeOutOrNone
import com.necroware.terminusplayer.ui.navigation.slideInHorizontallyOrNone
import com.necroware.terminusplayer.ui.navigation.slideOutHorizontallyOrNone
import com.necroware.terminusplayer.util.estimateKbpsFromSize
import com.necroware.terminusplayer.util.sizeLabelFromBytes
import com.necroware.terminusplayer.util.toMinutesSeconds
import com.necroware.terminusplayer.util.EXTERNAL_AUDIO_MEDIA_ID_PREFIX
import kotlinx.coroutines.isActive

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import com.necroware.terminusplayer.ui.components.TerminalBorder
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight

@Composable
private fun rememberSmoothPosition(
    actualPositionMs: Long,
    isPlaying: Boolean,
    animate: Boolean
): androidx.compose.runtime.MutableState<Long> {
    val smooth = remember { mutableStateOf(actualPositionMs) }

    LaunchedEffect(actualPositionMs, animate) {
        smooth.value = actualPositionMs
    }

    LaunchedEffect(isPlaying, animate) {
        if (!isPlaying || !animate) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (isActive) {
            val frameNanos = withFrameNanos { it }
            val deltaMs = (frameNanos - lastFrameNanos) / 1_000_000L
            lastFrameNanos = frameNanos
            smooth.value += deltaMs
        }
    }

    return smooth
}

@Composable
private fun PlaybackProgressSection(
    positionMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    motionPreference: MotionPreference,
    enabled: Boolean,
    waveformData: WaveformData?,
    waveformEnabled: Boolean,
    onSeek: (Long) -> Unit
) {
    val progressState = rememberSmoothPosition(
        actualPositionMs = positionMs,
        isPlaying = isPlaying,
        animate = motionPreference == MotionPreference.FULL
    )
    val displayedPositionMs = progressState.value.coerceIn(0L, durationMs.coerceAtLeast(0L))

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp)
            .height(44.dp),
        contentAlignment = Alignment.Center
    ) {
        if (waveformEnabled) {
            WaveformSeekBar(
                waveformData = waveformData,
                positionMsProvider = { progressState.value },
                durationMs = durationMs,
                onSeek = { newPositionMs ->
                    progressState.value = newPositionMs
                    onSeek(newPositionMs)
                },
                modifier = Modifier.fillMaxWidth(),
                barHeight = 44.dp,
                enabled = enabled
            )
        } else {
            BlockSeekBar(
                positionMs = displayedPositionMs,
                durationMs = durationMs,
                onSeek = { newPositionMs ->
                    progressState.value = newPositionMs
                    onSeek(newPositionMs)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(displayedPositionMs.toMinutesSeconds(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(durationMs.toMinutesSeconds(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SleepTimerControl(
    remainingMs: Long?,
    onStart: (Int) -> Unit,
    onCancel: () -> Unit
) {
    var showOptions by remember { mutableStateOf(false) }
    TerminalBorder(modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("SLEEP TIMER", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                Text(
                    remainingMs?.let { ms ->
                        val totalSeconds = (ms + 999L) / 1_000L
                        "STOPS IN %02d:%02d".format(totalSeconds / 60L, totalSeconds % 60L)
                    } ?: "OFF",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TerminalActionText(
                if (remainingMs == null) "[ SET ]" else "[ CANCEL ]",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable {
                    if (remainingMs == null) showOptions = true else onCancel()
                }.padding(8.dp)
            )
        }
    }

    if (showOptions) {
        Dialog(onDismissRequest = { showOptions = false }) {
            TerminalBorder(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("STOP PLAYBACK AFTER", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    listOf(15, 30, 45, 60, 90, 120).chunked(2).forEach { row ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            row.forEach { minutes ->
                                TerminalActionText(
                                    "[ $minutes MIN ]",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.clickable {
                                        onStart(minutes)
                                        showOptions = false
                                    }.padding(vertical = 10.dp)
                                )
                            }
                        }
                    }
                    TerminalActionText(
                        "[ CANCEL ]",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.End).clickable { showOptions = false }.padding(8.dp)
                    )
                }
            }
        }
    }
}

/** What the track-swap animation shows for one track. Outgoing content keeps its own copy. */
private data class TrackDisplay(
    val id: String?,
    val title: String,
    val artist: String,
    val artUri: String,
    /** +1 when this track was reached going forward, -1 when going back. */
    val direction: Int,
    /** Reached by swiping the art: the cover is already in place, so it must not slide in again. */
    val viaSwipe: Boolean = false
)

/**
 * Keeps the direction of the change that brought in the current track until the track changes again,
 * so recompositions with the same track do not relabel it.
 */
internal class TrackChangeTracker(var id: String?) {
    var direction: Int = TRACK_CHANGE_FORWARD

    /** [changeDirection] is the playback-derived direction to use if [newId] is a different track. */
    fun update(newId: String?, changeDirection: Int): Int {
        if (newId != id) {
            direction = changeDirection
            id = newId
        }
        return direction
    }
}

/** Incoming track slides in from the side it was skipped toward; the outgoing one leaves the other way. */
private fun trackSwapTransform(spec: MotionTransitionSpec, direction: Int): ContentTransform = ContentTransform(
    targetContentEnter = spec.slideInHorizontallyOrNone(direction) + spec.fadeInOrNone(),
    initialContentExit = spec.slideOutHorizontallyOrNone(-direction) + spec.fadeOutOrNone(),
    // Profiles without movement (OFF, disabled system animations) must not animate size either.
    sizeTransform = SizeTransform { _, _ -> if (spec.isInstant || spec.slideFraction == 0f) snap() else spec.tweenSpec() }
)

/** Text for a track reached by swiping the art: crossfade only, the art already moved. */
private fun trackFadeTransform(spec: MotionTransitionSpec): ContentTransform = ContentTransform(
    targetContentEnter = spec.fadeInOrNone(),
    initialContentExit = spec.fadeOutOrNone(),
    sizeTransform = SizeTransform { _, _ -> snap() }
)

/** The swiped-in cover is already where it belongs: swap without any animation. */
private val NoTrackTransform = ContentTransform(
    targetContentEnter = EnterTransition.None,
    initialContentExit = ExitTransition.None,
    sizeTransform = SizeTransform { _, _ -> snap() }
)

/** Share of the page distance a slow swipe on the full-player art must travel to skip. */
private const val ART_SWIPE_COMMIT_FRACTION = 0.25f

private val ArtSize = 300.dp

@Composable
internal fun NowPlayingScreen(
    viewModel: PlaybackViewModel,
    onCollapse: () -> Unit,
    accent: Color,
    motion: MotionTokens,
    motionPreference: MotionPreference = MotionPreference.FULL,
    transition: NowPlayingTransition = NowPlayingTransition.None
) {
    val nowPlaying by viewModel.nowPlaying.collectAsStateWithLifecycle()
    val pendingSong by viewModel.pendingSong.collectAsStateWithLifecycle()
    val pendingPlaybackError by viewModel.pendingPlaybackError.collectAsStateWithLifecycle()
    val positionMs by viewModel.positionMs.collectAsStateWithLifecycle()
    val isLiked by viewModel.isCurrentLiked.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val playlistActionMessage by viewModel.playlistActionMessage.collectAsStateWithLifecycle()
    val currentSongUri by viewModel.currentSongUri.collectAsStateWithLifecycle()
    val artStyle by viewModel.artStyle.collectAsStateWithLifecycle()
    val currentLyrics by viewModel.currentLyrics.collectAsStateWithLifecycle()
    val sleepTimerRemainingMs by viewModel.sleepTimerRemainingMs.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val isSleepCollapsing by viewModel.isSleepCollapsing.collectAsStateWithLifecycle()
    val bufferedPositionMs by viewModel.bufferedPositionMs.collectAsStateWithLifecycle()
    val serverPingMs by viewModel.serverPingMs.collectAsStateWithLifecycle()
    val deferOptionalWork by viewModel.deferOptionalWork.collectAsStateWithLifecycle()
    val swipeNeighbours by viewModel.swipeNeighbours.collectAsStateWithLifecycle()
    val lastRemovedFromQueue by viewModel.lastRemoved.collectAsStateWithLifecycle()
    val waveformData by viewModel.waveformData.collectAsStateWithLifecycle()
    val enrichmentState by viewModel.currentEnrichmentState.collectAsStateWithLifecycle()
    val haptic = rememberTerminalHaptics(prefs.terminalHaptics)

    val preparingSelection = pendingSong != null
    val displayTitle = pendingSong?.title ?: nowPlaying.title
    val displayArtist = pendingSong?.artist ?: nowPlaying.artist
    val displayDurationMs = pendingSong?.duration ?: nowPlaying.durationMs
    val displaySongUri = pendingSong?.uriString ?: currentSongUri.orEmpty()
    val targetArtUri = pendingSong?.artworkUri?.takeIf(::isDisplayableArtworkUri)
        ?: nowPlaying.artworkUri?.takeIf(::isDisplayableArtworkUri)
        ?: displaySongUri.takeIf(::isDisplayableArtworkUri)
        ?: nowPlaying.mediaId?.takeIf { !it.startsWith(EXTERNAL_AUDIO_MEDIA_ID_PREFIX) }
            ?.let { if (it.startsWith("terminus://")) it else "terminus://$it" }
    val displayIsPlaying = !preparingSelection && nowPlaying.isPlaying
    // This screen is composed only while the player panel is open, so "visible" is implied.
    // Collecting is what starts audio analysis; one collection feeds every visualizer here.
    val visualizerActive = displayIsPlaying && motionPreference == MotionPreference.FULL && !deferOptionalWork
    val spectrum = collectSpectrum(viewModel.spectrum, visualizerActive)
    var hudAlertColor by remember { mutableStateOf<Color?>(null) }
    var previousPlayRequested by remember { mutableStateOf<Boolean?>(null) }

    // Keyed on playWhenReady (the user's play/pause), not isPlaying: a skip buffers the next
    // track for a moment, and that dip used to fire the pause and play flashes back to back.
    LaunchedEffect(nowPlaying.playWhenReady, prefs.reactiveHudFlash) {
        val playRequested = nowPlaying.playWhenReady
        val changed = previousPlayRequested != null && previousPlayRequested != playRequested
        previousPlayRequested = playRequested
        if (!prefs.reactiveHudFlash || !changed) {
            hudAlertColor = null
            return@LaunchedEffect
        }
        // finally: a new change cancels this effect mid-delay, and the flash must not stay on.
        try {
            hudAlertColor = if (playRequested) Color(0xFF00E5FF) else Color(0xFFFF3B30)
            delay(if (playRequested) 200 else 350)
        } finally {
            hudAlertColor = null
        }
    }

    val activeAccent = hudAlertColor ?: accent
    val displayPositionMs = if (preparingSelection) 0L else positionMs
    val collapsePlayer = {
        viewModel.clearPendingPlaybackSelection()
        onCollapse()
    }

    BackHandler {
        collapsePlayer()
    }

    var screenHeightPx by remember { mutableStateOf(1f) }
    var screenWidthPx by remember { mutableStateOf(0f) }
    var lyricsExpanded by remember { mutableStateOf(false) }
    var showPlaylistPicker by remember { mutableStateOf(false) }
    val selectedSongId = pendingSong?.id ?: nowPlaying.mediaId
    val selectedSongIsExternal = selectedSongId.orEmpty().startsWith(EXTERNAL_AUDIO_MEDIA_ID_PREFIX)
    val trackChanges = remember { TrackChangeTracker(selectedSongId) }
    val artSwipe = rememberSwipeSkipState()
    val trackDisplay = TrackDisplay(
        id = selectedSongId,
        title = displayTitle,
        artist = displayArtist,
        artUri = targetArtUri ?: displaySongUri,
        // A freshly picked song is new playback, not a move through the queue.
        direction = trackChanges.update(
            selectedSongId,
            if (preparingSelection) TRACK_CHANGE_FORWARD else nowPlaying.transitionDirection
        ),
        viaSwipe = artSwipe.isArrivingBySwipe(selectedSongId)
    )
    val scrollState = rememberScrollState()

    LaunchedEffect(lyricsExpanded) {
        if (lyricsExpanded) {
            withFrameNanos { }
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }
    var previousScrollValue by remember { mutableStateOf(0) }
    LaunchedEffect(scrollState.value, lyricsExpanded) {
        if (lyricsExpanded && scrollState.value < previousScrollValue) lyricsExpanded = false
        previousScrollValue = scrollState.value
    }
    val currentScheme = MaterialTheme.colorScheme
    val themedColorScheme = remember(currentScheme, activeAccent) {
        currentScheme.copy(
            primary = activeAccent,
            outline = activeAccent.copy(alpha = 0.5f)
        )
    }
    val currentPalette = LocalAppPalette.current
    val themedPalette = remember(activeAccent, currentPalette) {
        currentPalette.copy(
            accent = activeAccent,
            border = activeAccent.copy(alpha = 0.5f),
            visualizerPrimary = activeAccent
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged {
                screenHeightPx = it.height.toFloat().coerceAtLeast(1f)
                screenWidthPx = it.width.toFloat()
            }
    ) {
        CompositionLocalProvider(LocalAppPalette provides themedPalette) {
            MaterialTheme(colorScheme = themedColorScheme) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp)
                        .verticalScroll(scrollState)
                        // Room for the collapsed queue sheet's strip.
                        .padding(bottom = QueuePeekHeight),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Top
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 20.dp).then(transition.content),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "︿",
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable {
                                haptic(false)
                                collapsePlayer()
                            }
                        )
                        if (sleepTimerRemainingMs != null) {
                            val totalSec = (sleepTimerRemainingMs!! + 999L) / 1000L
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "T-MINUS %02d:%02d".format(totalSec / 60L, totalSec % 60L),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                TerminalCursorGlyph(
                                    style = prefs.cursorStyle,
                                    cadence = prefs.cursorBlinkCadence,
                                    motionPreference = motionPreference,
                                    color = MaterialTheme.colorScheme.primary,
                                    textStyle = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                        if (!selectedSongIsExternal) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                TerminalActionText(
                                    text = "[ + PLAYLIST ]",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.clickable(enabled = selectedSongId != null) {
                                        haptic(false)
                                        viewModel.clearPlaylistActionMessage()
                                        showPlaylistPicker = true
                                    }
                                )
                                TerminalActionText(
                                    text = if (!preparingSelection && isLiked) "[LIKED]" else "[LIKE]",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (!preparingSelection && isLiked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.clickable(enabled = !preparingSelection) {
                                        haptic(false)
                                        viewModel.toggleCurrentLike()
                                    }
                                )
                            }
                        }
                    }

                    // Playback Art / Song Art
                    if (artStyle == com.necroware.terminusplayer.data.prefs.PlaybackArtStyle.VISUALIZER) {
                        // Continuous across tracks, so it stays outside the per-track swap animation.
                        WarpVisualizer(
                            spectrum = spectrum,
                            active = visualizerActive,
                            accent = activeAccent,
                            size = 300.dp,
                            presetId = prefs.warpPresetId,
                            presetSettings = WarpPresetSettings(prefs.warpAutoCycle, prefs.warpCycleSeconds, prefs.warpPresetLocked),
                            onPresetShown = viewModel::setWarpPresetId,
                            modifier = Modifier.testTag(TestTags.NOW_PLAYING_ART).padding(top = 20.dp, bottom = 20.dp).then(transition.drag).then(transition.art)
                        )
                    } else {
                        PrefetchSwipeArt(swipeNeighbours, ArtSize)
                        // Swiping left shows the next cover entering from the right edge, right shows the previous
                        // one; covers are a screen width apart so they enter and leave from the screen edges.
                        SwipeSkipPager(
                            state = artSwipe,
                            currentId = trackDisplay.id,
                            pageDistancePx = screenWidthPx,
                            modifier = Modifier
                                .testTag(TestTags.NOW_PLAYING_ART)
                                .padding(top = 20.dp, bottom = 20.dp)
                                // Vertical drag (collapse) first, horizontal swipe inside it: whichever axis
                                // dominates after touch slop takes the gesture.
                                .then(transition.drag)
                                .swipeToSkip(
                                    state = artSwipe,
                                    enabled = !preparingSelection && screenWidthPx > 0f,
                                    neighbours = swipeNeighbours,
                                    pageDistancePx = screenWidthPx,
                                    commitDistancePx = screenWidthPx * ART_SWIPE_COMMIT_FRACTION,
                                    settleSpec = motion.panel.floatSpec,
                                    onCommit = { toNext ->
                                        haptic(true)
                                        viewModel.swipeSkip(toNext)
                                    }
                                )
                                .then(transition.art),
                            neighbour = { track ->
                                TrackArt(artStyle, track.artUri, track.title, track.artist, isPlaying = false, crossfadeMs = 0, motionPreference)
                            }
                        ) {
                            AnimatedContent(
                                targetState = trackDisplay,
                                contentKey = { it.id },
                                transitionSpec = {
                                    if (targetState.viaSwipe) NoTrackTransform
                                    else trackSwapTransform(motion.transition, targetState.direction)
                                },
                                label = "trackArt"
                            ) { track ->
                                TrackArt(artStyle, track.artUri, track.title, track.artist, displayIsPlaying, motion.crossfadeMs, motionPreference)
                            }
                        }
                    }

                    AnimatedContent(
                        targetState = trackDisplay,
                        contentKey = { it.id },
                        transitionSpec = {
                            if (targetState.viaSwipe) trackFadeTransform(motion.transition)
                            else trackSwapTransform(motion.transition, targetState.direction)
                        },
                        modifier = transition.title,
                        label = "trackTitle"
                    ) { track ->
                        Text(
                            text = track.title.ifBlank { "—" },
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    // Everything below the title fades in together while the player panel opens.
                    Column(
                        modifier = Modifier.fillMaxWidth().then(transition.content),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        AnimatedContent(
                            targetState = trackDisplay,
                            contentKey = { it.id },
                            transitionSpec = {
                                if (targetState.viaSwipe) trackFadeTransform(motion.transition)
                                else trackSwapTransform(motion.transition, targetState.direction)
                            },
                            label = "trackArtist"
                        ) { track ->
                            Text(
                                text = track.artist,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val statusText = when {
                            preparingSelection -> pendingPlaybackError?.let { "UNABLE TO START · $it" } ?: "PREPARING TRACK…"
                            selectedSongIsExternal -> " "
                            else -> enrichmentState.nowPlayingStatusText() ?: " "
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = when {
                                preparingSelection && pendingPlaybackError != null -> MaterialTheme.colorScheme.error
                                !preparingSelection && enrichmentState.metadataStage == MetadataEnrichmentStage.ENRICHING ->
                                    MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().height(18.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )

                        PlaybackProgressSection(
                            positionMs = displayPositionMs,
                            durationMs = displayDurationMs,
                            isPlaying = displayIsPlaying,
                            motionPreference = motionPreference,
                            enabled = !preparingSelection,
                            waveformData = waveformData,
                            waveformEnabled = prefs.waveformSeekBarEnabled,
                            onSeek = {
                                haptic(true)
                                viewModel.seekTo(it)
                            }
                        )

                        FullTransportControls(
                            // Play intent, not isPlaying: the glyph must not morph to play while a skip buffers.
                            isPlaying = !preparingSelection && !nowPlaying.showPlayButton,
                            morphMs = motion.glyphMorphMs,
                            shuffleEnabled = !preparingSelection && nowPlaying.shuffleEnabled,
                            repeatMode = if (preparingSelection) androidx.media3.common.Player.REPEAT_MODE_OFF else nowPlaying.repeatMode,
                            onTogglePlayPause = {
                                haptic(false)
                                viewModel.togglePlayPause()
                            },
                            onSkipNext = {
                                haptic(true)
                                viewModel.skipToNext()
                            },
                            onSkipPrevious = {
                                haptic(true)
                                viewModel.skipToPrevious()
                            },
                            onToggleShuffle = {
                                haptic(false)
                                viewModel.toggleShuffle()
                            },
                            onCycleRepeat = {
                                haptic(false)
                                viewModel.cycleRepeatMode()
                            },
                            modifier = Modifier.fillMaxWidth().padding(top = 20.dp),
                            enabled = !preparingSelection
                        )

                        SleepTimerControl(
                            remainingMs = sleepTimerRemainingMs,
                            onStart = viewModel::startSleepTimer,
                            onCancel = viewModel::cancelSleepTimer
                        )

                        val displaySizeBytes = pendingSong?.sizeBytes ?: nowPlaying.sizeBytes
                        val kbps = if (preparingSelection) null else nowPlaying.bitrateKbps.takeIf { it > 0 }
                            ?: estimateKbpsFromSize(displaySizeBytes, displayDurationMs).takeIf { it > 0 }
                        val bufferAheadSec = if (preparingSelection) 0L else ((bufferedPositionMs - displayPositionMs) / 1000L).coerceAtLeast(0L)
                        AudioMonitorCard(
                            codecLabel = if (preparingSelection) "—" else nowPlaying.codecLabel,
                            bitDepthLabel = if (preparingSelection) "—" else nowPlaying.bitDepthLabel,
                            kbpsLabel = kbps?.toString() ?: "—",
                            sizeLabel = sizeLabelFromBytes(displaySizeBytes),
                            isLossless = !preparingSelection && nowPlaying.isLossless,
                            repeatMode = if (preparingSelection) androidx.media3.common.Player.REPEAT_MODE_OFF else nowPlaying.repeatMode,
                            isPlaying = displayIsPlaying,
                            motionPreference = motionPreference,
                            telemetryMode = prefs.hudTelemetryMode,
                            sampleRateLabel = if (preparingSelection) "—" else nowPlaying.sampleRateLabel,
                            audioSessionId = if (preparingSelection) -1 else nowPlaying.audioSessionId,
                            channelCount = if (preparingSelection) 2 else nowPlaying.channelCount,
                            bufferRemainingSec = bufferAheadSec,
                            serverPingMs = if (preparingSelection) null else serverPingMs,
                            visualizerStyle = prefs.visualizerStyle,
                            eqStatusLabel = if (preparingSelection) "—" else nowPlaying.eqStatusLabel,
                            spectrum = spectrum,
                            visualizerActive = visualizerActive,
                            modifier = Modifier.padding(top = 24.dp, bottom = 24.dp)
                        )

                        val lyrics = if (preparingSelection) null else currentLyrics
                        if (lyrics != null && lyrics.lines.isNotEmpty()) {
                            val lyricsScrollConnection = remember(lyricsExpanded, lyrics) {
                                object : NestedScrollConnection {
                                    override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset, source: NestedScrollSource): androidx.compose.ui.geometry.Offset {
                                        if (lyrics.isSynchronized && !lyricsExpanded && available.y < 0f) {
                                            lyricsExpanded = true
                                        }
                                        return androidx.compose.ui.geometry.Offset.Zero
                                    }
                                }
                            }
                            TerminalBorder(
                                modifier = Modifier
                                    .nestedScroll(lyricsScrollConnection)
                                    .fillMaxWidth()
                                    .height(if (lyricsExpanded) (screenHeightPx / androidx.compose.ui.platform.LocalDensity.current.density).dp * 0.9f else 300.dp)
                                    .animateContentSize(tween(if (motionPreference == MotionPreference.OFF) 0 else 260))
                                    .padding(bottom = 24.dp)
                            ) {
                                androidx.compose.runtime.key(lyrics) {
                                    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                                    val isSynced = lyrics.isSynchronized
                                    val hasWordTiming = remember(lyrics) { lyrics.hasWordTiming }
                                    val lyricPositionState = rememberSmoothPosition(
                                        actualPositionMs = displayPositionMs,
                                        isPlaying = displayIsPlaying,
                                        animate = hasWordTiming && displayIsPlaying
                                    )
                                    val activeIndex by remember(lyrics, isSynced) {
                                        androidx.compose.runtime.derivedStateOf {
                                            if (isSynced) {
                                                lyrics.lines.indexOfLast { it.startMs <= lyricPositionState.value }
                                            } else {
                                                -1
                                            }
                                        }
                                    }

                                    LaunchedEffect(lyrics, activeIndex, motionPreference) {
                                        if (activeIndex >= 0 && !listState.isScrollInProgress) {
                                            val centerOffset = -(listState.layoutInfo.viewportSize.height / 3)
                                            if (motionPreference == MotionPreference.OFF) {
                                                listState.scrollToItem(activeIndex.coerceAtLeast(0), centerOffset)
                                            } else {
                                                listState.animateScrollToItem(activeIndex.coerceAtLeast(0), centerOffset)
                                            }
                                        }
                                    }

                                    Column {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f).clickable { lyricsExpanded = !lyricsExpanded }.padding(vertical = 6.dp)
                                            ) {
                                                Text(
                                                    text = "> LYRICS",
                                                    style = MaterialTheme.typography.titleMedium,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                Text(
                                                    text = when {
                                                        hasWordTiming -> "KARAOKE · TAP A LINE TO SEEK"
                                                        isSynced -> "SYNCED · TAP A LINE TO SEEK"
                                                        else -> "PLAIN TEXT"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                        androidx.compose.foundation.lazy.LazyColumn(
                                            state = listState,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            itemsIndexed(lyrics.lines) { index, line ->
                                                val isActive = isSynced && index == activeIndex
                                                val activeWordIndex by remember(isActive, line) {
                                                    androidx.compose.runtime.derivedStateOf {
                                                        if (isActive && line.words.isNotEmpty()) {
                                                            line.words.indexOfLast { it.startMs <= lyricPositionState.value }
                                                        } else {
                                                            -1
                                                        }
                                                    }
                                                }
                                                val lyricText = androidx.compose.ui.text.buildAnnotatedString {
                                                    if (line.words.isEmpty()) {
                                                        append(line.text.ifBlank { " " })
                                                        if (isActive) {
                                                            addStyle(
                                                                androidx.compose.ui.text.SpanStyle(
                                                                    color = MaterialTheme.colorScheme.primary,
                                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                                                                ),
                                                                0,
                                                                length
                                                            )
                                                        }
                                                    } else {
                                                        line.words.forEachIndexed { wordIndex, word ->
                                                            val start = length
                                                            append(word.text)

                                                            if (isActive && wordIndex <= activeWordIndex) {
                                                                val isCurrentWord = wordIndex == activeWordIndex
                                                                val highlightEnd = start + word.text.trimEnd().length

                                                                if (highlightEnd > start) {
                                                                    addStyle(
                                                                        SpanStyle(
                                                                            color = MaterialTheme.colorScheme.primary,
                                                                            background = if (isCurrentWord) {
                                                                                MaterialTheme.colorScheme.primary.copy(
                                                                                    alpha = 0.18f
                                                                                )
                                                                            } else {
                                                                                Color.Transparent
                                                                            },
                                                                            fontWeight = if (isCurrentWord) {
                                                                                FontWeight.Bold
                                                                            } else {
                                                                                FontWeight.Normal
                                                                            }
                                                                        ),
                                                                        start,
                                                                        highlightEnd
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }

                                                Text(
                                                    text = lyricText,
                                                    style = if (isActive) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (isActive && line.words.isEmpty()) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.Normal,
                                                    color = if (isActive && line.words.isEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .background(
                                                            if (isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
                                                            else MaterialTheme.colorScheme.surface.copy(alpha = 0f),
                                                            RoundedCornerShape(8.dp)
                                                        )
                                                        .clickable(enabled = isSynced) {
                                                            viewModel.seekTo(line.startMs)
                                                        }
                                                        .padding(vertical = 8.dp, horizontal = 8.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (!preparingSelection && !selectedSongIsExternal) {
                            TerminalBorder(modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                                Text(
                                    text = enrichmentState.lyricsPlaceholderText(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (enrichmentState.lyricsStage == com.necroware.terminusplayer.data.repository.enrichment.LyricsEnrichmentStage.CHECKING) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
        CompositionLocalProvider(LocalAppPalette provides themedPalette) {
            MaterialTheme(colorScheme = themedColorScheme) {
                QueueSheet(
                    queueFlow = viewModel.queue,
                    lastRemoved = lastRemovedFromQueue,
                    motion = motion,
                    onPlay = { index ->
                        haptic(true)
                        viewModel.playQueueItem(index)
                    },
                    onMove = { from, to ->
                        haptic(false)
                        viewModel.moveQueueItem(from, to)
                    },
                    onRemove = { index ->
                        haptic(true)
                        viewModel.removeQueueItem(index)
                    },
                    onUndo = viewModel::undoQueueRemoval,
                    modifier = transition.content
                )
            }
        }
        CrtScanlineOverlay(
            intensity = prefs.scanlineIntensity,
            phosphorAfterglow = prefs.phosphorAfterglow,
            modifier = transition.content
        )
        CrtCollapseOverlay(
            isCollapsing = isSleepCollapsing
        )
    }

    if (showPlaylistPicker) {
        Dialog(onDismissRequest = { showPlaylistPicker = false }) {
            Box(Modifier.widthIn(max = 380.dp).background(MaterialTheme.colorScheme.background)) {
                TerminalBorder(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("ADD TO PLAYLIST", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                        if (playlists.isEmpty()) {
                            Text("Create a playlist first.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            playlists.forEach { playlist ->
                                TerminalActionText(
                                    text = "[ ${playlist.name} · ${if (playlist.isRemote) "NAVIDROME" else "LOCAL"} ]",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        selectedSongId?.let { viewModel.addSongToPlaylist(it, playlist.id) }
                                    }.padding(vertical = 8.dp)
                                )
                            }
                        }
                        playlistActionMessage?.let { message ->
                            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                        TerminalActionText(
                            "[ DONE ]",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.End).clickable { showPlaylistPicker = false }.padding(8.dp)
                        )
                    }
                }
            }
        }
    }
}

/** Album art or the selected animated art style for one track; also draws swipe neighbours. */
@Composable
private fun TrackArt(
    style: PlaybackArtStyle,
    artUri: String,
    title: String,
    artist: String,
    isPlaying: Boolean,
    crossfadeMs: Int,
    motionPreference: MotionPreference
) {
    if (style == PlaybackArtStyle.STANDARD) {
        SongArt(uriString = artUri, size = ArtSize, crossfadeMs = crossfadeMs)
    } else {
        PlaybackArt(
            style = style,
            title = title,
            artist = artist,
            isPlaying = isPlaying,
            size = ArtSize,
            motionPreference = motionPreference
        )
    }
}