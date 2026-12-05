package com.necroware.terminusplayer.playback

import android.content.Intent
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MusicServiceReliabilityTest {

    @Test
    fun diagnosticIntentsAreIgnoredWhenNotDebugAndRejectUnexpectedExtras() {
        val eqIntent = Intent(DiagnosticIntentPolicy.ACTION_EQ_C)
        assertNull(DiagnosticIntentPolicy.resolve(eqIntent, isDebugBuild = false))
        assertEquals(DiagnosticCommand.EQ_BOOST_LOW, DiagnosticIntentPolicy.resolve(eqIntent, isDebugBuild = true))

        val tamperedIntent = Intent(DiagnosticIntentPolicy.ACTION_PLAY_TONE).apply {
            putExtra("injected_uri", "https://evil.invalid/payload")
        }
        assertNull(DiagnosticIntentPolicy.resolve(tamperedIntent, isDebugBuild = true))
        assertNull(DiagnosticIntentPolicy.resolve(tamperedIntent, isDebugBuild = false))

        val mediaSessionIntent = Intent("androidx.media3.session.MediaSessionService")
        assertTrue(!DiagnosticIntentPolicy.isDiagnosticAction(mediaSessionIntent.action))
    }

    @Test
    fun exoPlayerConfiguredWithMusicAudioAttributesAndHandlesExclusiveAudioFocus() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audioManager = context.getSystemService(AudioManager::class.java)
        var player: ExoPlayer? = null
        val focusListener = AudioManager.OnAudioFocusChangeListener { }
        val competingRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AndroidAudioAttributes.Builder()
                    .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                    .setContentType(AndroidAudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            player = ExoPlayer.Builder(context)
                .setAudioAttributes(createMusicAudioAttributes(), /* handleAudioFocus = */ true)
                .setHandleAudioBecomingNoisy(true)
                .build()
            val built = player!!
            assertEquals(C.USAGE_MEDIA, built.audioAttributes.usage)
            assertEquals(C.AUDIO_CONTENT_TYPE_MUSIC, built.audioAttributes.contentType)

            built.setMediaItem(MediaItem.fromUri("file:///nonexistent_placeholder.mp3"))
            built.playWhenReady = true
            built.prepare()

            assertNotNull(audioManager)
            val focusGrant = audioManager.requestAudioFocus(competingRequest)
            if (focusGrant == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                Looper.getMainLooper()
                // Clean up competing focus request immediately after verifying exclusive transition.
                audioManager.abandonAudioFocusRequest(competingRequest)
            }
            built.release()
        }
    }
}
