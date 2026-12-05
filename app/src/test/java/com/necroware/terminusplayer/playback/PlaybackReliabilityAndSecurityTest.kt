package com.necroware.terminusplayer.playback

import android.content.Context
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.session.MediaController
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.MusicRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackReliabilityAndSecurityTest {

    private class FakeQueueTarget(
        initialIds: List<String>,
        initialIndex: Int = 0,
        override var playWhenReady: Boolean = true
    ) : RecoverableQueueTarget {
        val items = initialIds.toMutableList()
        var currentIndex = initialIndex
        var removeCount = 0
        var prepareCount = 0
        var playCount = 0
        val removedIds = mutableListOf<String>()

        override val mediaItemCount: Int get() = items.size
        override val currentMediaItemIndex: Int get() = currentIndex
        override val currentMediaId: String? get() = items.getOrNull(currentIndex)
        override fun mediaIdAt(index: Int): String? = items.getOrNull(index)
        override fun removeMediaItemAt(index: Int) {
            removeCount++
            removedIds += items.removeAt(index)
            currentIndex = if (items.isEmpty()) C.INDEX_UNSET else index.coerceAtMost(items.lastIndex)
        }
        override fun prepare() {
            prepareCount++
        }
        override fun play() {
            playCount++
        }
    }

    // --- Fix 1: Diagnostic Intent Security ---

    @Test
    fun diagnosticIntentsAreAlwaysRejectedInReleaseBuilds() {
        val allActions = listOf(
            DiagnosticIntentPolicy.ACTION_PLAY_TONE,
            DiagnosticIntentPolicy.ACTION_EQ_A,
            DiagnosticIntentPolicy.ACTION_EQ_B,
            DiagnosticIntentPolicy.ACTION_EQ_C,
            DiagnosticIntentPolicy.ACTION_EQ_D,
            "com.necroware.terminusplayer.TEST_EQ_UNKNOWN"
        )
        allActions.forEach { action ->
            assertNull(
                "Release build must reject diagnostic action $action",
                DiagnosticIntentPolicy.resolve(action = action, extrasKeys = emptySet(), isDebugBuild = false)
            )
        }
    }

    @Test
    fun diagnosticIntentsAllowKnownCommandsInDebugAndRejectUnknownActionsOrInjectedExtras() {
        assertEquals(
            DiagnosticCommand.PLAY_TONE_60HZ,
            DiagnosticIntentPolicy.resolve(DiagnosticIntentPolicy.ACTION_PLAY_TONE, emptySet(), isDebugBuild = true)
        )
        assertEquals(
            DiagnosticCommand.EQ_BOOST_LOW,
            DiagnosticIntentPolicy.resolve(DiagnosticIntentPolicy.ACTION_EQ_C, null, isDebugBuild = true)
        )
        assertNull(
            DiagnosticIntentPolicy.resolve("com.necroware.terminusplayer.TEST_EQ_INJECTED", emptySet(), isDebugBuild = true)
        )
        assertNull(
            DiagnosticIntentPolicy.resolve(DiagnosticIntentPolicy.ACTION_PLAY_TONE, setOf("custom_uri"), isDebugBuild = true)
        )
        assertNull(
            DiagnosticIntentPolicy.resolve("androidx.media3.session.MediaSessionService", emptySet(), isDebugBuild = true)
        )
    }

    // --- Fix 2: Centralized Error Recovery & UI Error Propagation ---

    @Test
    fun singleErrorRemovesOnlyFailingTrackAndPreservesSubsequentTracks() {
        val coordinator = PlaybackErrorRecoveryCoordinator()
        val target = FakeQueueTarget(initialIds = listOf("track-1", "track-2", "track-3"), initialIndex = 0)

        val outcome = coordinator.recover(target, failingMediaId = "track-1", failingIndex = 0)

        assertEquals(RecoveryOutcome.REMOVED_FAILING_TRACK, outcome)
        assertEquals(1, target.removeCount)
        assertEquals(1, target.prepareCount)
        assertEquals(1, target.playCount)
        assertEquals(listOf("track-2", "track-3"), target.items)
        assertEquals("track-2", target.currentMediaId)
    }

    @Test
    fun duplicateOrStaleErrorCallbackDoesNotRemoveHealthySubsequentTrack() {
        val coordinator = PlaybackErrorRecoveryCoordinator()
        val target = FakeQueueTarget(initialIds = listOf("track-1", "track-2", "track-3"), initialIndex = 0)

        val first = coordinator.recover(target, failingMediaId = "track-1", failingIndex = 0)
        // Simulated second callback or late recovery targeting already-removed "track-1" at stale index 0
        val second = coordinator.recover(target, failingMediaId = "track-1", failingIndex = 0)

        assertEquals(RecoveryOutcome.REMOVED_FAILING_TRACK, first)
        assertEquals(RecoveryOutcome.SKIPPED_STALE_OR_CHANGED_TRACK, second)
        assertEquals(1, target.removeCount)
        assertEquals(listOf("track-2", "track-3"), target.items)
        assertEquals("track-2", target.currentMediaId)
    }

    @Test
    fun rapidSequentialTrackErrorsRemoveOnlyFailingTracksAndKeepHealthyTrackPlaying() {
        val coordinator = PlaybackErrorRecoveryCoordinator()
        val target = FakeQueueTarget(initialIds = listOf("bad-1", "bad-2", "good-3"), initialIndex = 0)

        assertEquals(RecoveryOutcome.REMOVED_FAILING_TRACK, coordinator.recover(target, "bad-1", 0))
        assertEquals("bad-2", target.currentMediaId)
        assertEquals(RecoveryOutcome.REMOVED_FAILING_TRACK, coordinator.recover(target, "bad-2", 0))
        assertEquals(listOf("good-3"), target.items)
        assertEquals("good-3", target.currentMediaId)
        assertEquals(2, target.playCount)

        // Single remaining item failure must not remove the sole entry
        val singleFail = coordinator.recover(target, "good-3", 0)
        assertEquals(RecoveryOutcome.SINGLE_ITEM_STOPPED, singleFail)
        assertEquals(listOf("good-3"), target.items)
    }

    @Test
    fun failingItemMatchedByIdWhenIndexShiftedBeforeRecoveryExecutes() {
        val coordinator = PlaybackErrorRecoveryCoordinator()
        val target = FakeQueueTarget(initialIds = listOf("good-0", "bad-1", "good-2"), initialIndex = 0)

        val outcome = coordinator.recover(target, failingMediaId = "bad-1", failingIndex = 0)
        assertEquals(RecoveryOutcome.REMOVED_FAILING_TRACK, outcome)
        assertEquals(listOf("good-0", "good-2"), target.items)
        assertEquals(listOf("bad-1"), target.removedIds)
    }

    @Test
    fun playbackControllerDoesNotMutateQueueOnPlayerErrorAndStillReportsErrorToUi() = runTest {
        val context = mockk<Context>(relaxed = true)
        val musicRepo = mockk<MusicRepository>(relaxed = true)
        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        val networkState = mockk<SystemNetworkState> {
            every { isOnline } returns MutableStateFlow(true)
        }
        val controller = PlaybackController(context, musicRepo, prefsRepo, networkState)
        val mc = mockk<MediaController>(relaxed = true) {
            every { mediaItemCount } returns 2
            every { currentMediaItemIndex } returns 0
        }
        controller.attachTestController(mc)

        val receivedEvents = mutableListOf<PlaybackErrorEvent>()
        val collectJob = launch { controller.playbackErrors.collect { receivedEvents += it } }
        kotlinx.coroutines.yield()

        controller.playerListenerForTest.onIsPlayingChanged(true)
        val fakeError = mockk<PlaybackException>(relaxed = true)
        controller.playerListenerForTest.onPlayerError(fakeError)

        // Crucial check: PlaybackController must NEVER mutate queue or call prepare/play on error.
        verify(exactly = 0) { mc.removeMediaItem(any()) }
        verify(exactly = 0) { mc.prepare() }
        verify(exactly = 0) { mc.play() }
        assertNotNull(controller.state.value.connectionError)
        assertTrue(controller.state.value.isPlaying)

        // Session extras from MusicService also deliver ordered PlaybackErrorEvent for UI notification.
        val extras = mockk<Bundle> {
            every { getInt(EXTRA_AUDIO_SESSION_ID, -1) } returns 42
            every { getString(EXTRA_EQ_STATUS_LABEL) } returns "OFF"
            every { getString(EXTRA_EQ_PRESET_NAME) } returns "Flat"
            every { getString(EXTRA_AUDIO_OUTPUT_DEVICE) } returns "Speaker"
            every { getLong(EXTRA_PLAYBACK_ERROR_SEQ, 0L) } returns 1L
            every { getString(EXTRA_PLAYBACK_ERROR_MESSAGE) } returns "Source error on track-1"
            every { getString(EXTRA_PLAYBACK_ERROR_MEDIA_ID) } returns "track-1"
        }
        controller.controllerListenerForTest.onExtrasChanged(mc, extras)
        kotlinx.coroutines.yield()

        assertEquals("Source error on track-1", controller.state.value.connectionError)
        assertEquals(1, receivedEvents.size)
        assertEquals("track-1", receivedEvents.single().mediaId)
        assertTrue(receivedEvents.single().recoveredBySkip)
        collectJob.cancel()
    }

    // --- Fix 3: Music AudioAttributes & Focus Configuration ---

    @Test
    fun musicAudioAttributesUseMediaUsageAndMusicContentType() {
        val attrs = createMusicAudioAttributes()
        assertNotNull(attrs)
        assertEquals(C.USAGE_MEDIA, attrs.usage)
        assertEquals(C.AUDIO_CONTENT_TYPE_MUSIC, attrs.contentType)
    }
}
