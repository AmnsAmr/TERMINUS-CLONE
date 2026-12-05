package com.necroware.terminusplayer.playback

import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import com.necroware.terminusplayer.BuildConfig

internal const val EXTRA_AUDIO_SESSION_ID = "audio_session_id"
internal const val EXTRA_EQ_STATUS_LABEL = "eq_status_label"
internal const val EXTRA_EQ_PRESET_NAME = "eq_preset_name"
internal const val EXTRA_AUDIO_OUTPUT_DEVICE = "audio_output_device"
internal const val EXTRA_PLAYBACK_ERROR_SEQ = "playback_error_seq"
internal const val EXTRA_PLAYBACK_ERROR_MESSAGE = "playback_error_message"
internal const val EXTRA_PLAYBACK_ERROR_MEDIA_ID = "playback_error_media_id"

/**
 * Returns Media3 [AudioAttributes] configured for music playback so ExoPlayer requests
 * standard media audio focus and honors calls, navigation prompts, and ducking.
 */
internal fun createMusicAudioAttributes(): AudioAttributes =
    AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

enum class DiagnosticCommand {
    PLAY_TONE_60HZ,
    EQ_DISABLED,
    EQ_FLAT,
    EQ_BOOST_LOW,
    EQ_CUT_LOW
}

/**
 * Validates incoming `TEST_EQ_*` diagnostic intents against build type, explicit action
 * allowlist, and extras integrity so release builds never process diagnostic commands.
 */
internal object DiagnosticIntentPolicy {
    const val ACTION_PREFIX = "com.necroware.terminusplayer.TEST_EQ_"
    const val ACTION_PLAY_TONE = "com.necroware.terminusplayer.TEST_EQ_PLAY_TONE"
    const val ACTION_EQ_A = "com.necroware.terminusplayer.TEST_EQ_A"
    const val ACTION_EQ_B = "com.necroware.terminusplayer.TEST_EQ_B"
    const val ACTION_EQ_C = "com.necroware.terminusplayer.TEST_EQ_C"
    const val ACTION_EQ_D = "com.necroware.terminusplayer.TEST_EQ_D"

    private val ALLOWED_ACTIONS = mapOf(
        ACTION_PLAY_TONE to DiagnosticCommand.PLAY_TONE_60HZ,
        ACTION_EQ_A to DiagnosticCommand.EQ_DISABLED,
        ACTION_EQ_B to DiagnosticCommand.EQ_FLAT,
        ACTION_EQ_C to DiagnosticCommand.EQ_BOOST_LOW,
        ACTION_EQ_D to DiagnosticCommand.EQ_CUT_LOW
    )

    fun isDiagnosticAction(action: String?): Boolean =
        action != null && action.startsWith(ACTION_PREFIX)

    fun resolve(intent: Intent?, isDebugBuild: Boolean = BuildConfig.DEBUG): DiagnosticCommand? {
        if (!isDebugBuild || intent == null) return null
        val extrasKeys = runCatching { intent.extras?.keySet()?.toSet() }.getOrElse { return null }
        return resolve(
            action = intent.action,
            extrasKeys = extrasKeys,
            isDebugBuild = isDebugBuild
        )
    }

    fun resolve(
        action: String?,
        extrasKeys: Set<String>?,
        isDebugBuild: Boolean
    ): DiagnosticCommand? {
        if (!isDebugBuild || action == null) return null
        val command = ALLOWED_ACTIONS[action] ?: return null
        // Diagnostic intents accept no external parameters; reject unexpected/injected extras.
        if (!extrasKeys.isNullOrEmpty()) return null
        return command
    }
}

data class PlaybackErrorEvent(
    val sequence: Long,
    val mediaId: String?,
    val message: String,
    val recoveredBySkip: Boolean
)

internal interface RecoverableQueueTarget {
    val mediaItemCount: Int
    val currentMediaItemIndex: Int
    val currentMediaId: String?
    val playWhenReady: Boolean
    fun mediaIdAt(index: Int): String?
    fun removeMediaItemAt(index: Int)
    fun prepare()
    fun play()
}

internal class PlayerRecoverableQueueTarget(private val player: Player) : RecoverableQueueTarget {
    override val mediaItemCount: Int get() = player.mediaItemCount
    override val currentMediaItemIndex: Int get() = player.currentMediaItemIndex
    override val currentMediaId: String? get() = player.currentMediaItem?.mediaId
    override val playWhenReady: Boolean get() = player.playWhenReady
    override fun mediaIdAt(index: Int): String? =
        if (index in 0 until player.mediaItemCount) player.getMediaItemAt(index).mediaId else null
    override fun removeMediaItemAt(index: Int) = player.removeMediaItem(index)
    override fun prepare() = player.prepare()
    override fun play() = player.play()
}

internal enum class RecoveryOutcome {
    REMOVED_FAILING_TRACK,
    SKIPPED_STALE_OR_CHANGED_TRACK,
    SINGLE_ITEM_STOPPED
}

/**
 * Sole queue-mutation owner for playback errors inside [MusicService].
 * Verifies the failing media item identity before mutating the queue so track transitions
 * or duplicate error callbacks never remove unrelated queue entries.
 */
internal class PlaybackErrorRecoveryCoordinator {
    private var nextSequence = 1L

    @Synchronized
    fun nextErrorSequence(): Long = nextSequence++

    fun recover(
        target: RecoverableQueueTarget,
        failingMediaId: String?,
        failingIndex: Int
    ): RecoveryOutcome {
        val count = target.mediaItemCount
        if (count <= 1) {
            return RecoveryOutcome.SINGLE_ITEM_STOPPED
        }

        val resolvedIndex = when {
            failingMediaId != null -> {
                if (failingIndex in 0 until count && target.mediaIdAt(failingIndex) == failingMediaId) {
                    failingIndex
                } else {
                    (0 until count).firstOrNull { target.mediaIdAt(it) == failingMediaId }
                        ?: return RecoveryOutcome.SKIPPED_STALE_OR_CHANGED_TRACK
                }
            }
            failingIndex in 0 until count && failingIndex == target.currentMediaItemIndex -> failingIndex
            else -> return RecoveryOutcome.SKIPPED_STALE_OR_CHANGED_TRACK
        }

        val wasPlaying = target.playWhenReady
        target.removeMediaItemAt(resolvedIndex)
        target.prepare()
        if (wasPlaying) {
            target.play()
        }
        return RecoveryOutcome.REMOVED_FAILING_TRACK
    }
}
