package com.necroware.terminusplayer.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.ImageLoader
import coil.memory.MemoryCache
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.evictArtworkFromCoilCaches
import com.necroware.terminusplayer.util.hasEquivalentSongMetadata
import com.necroware.terminusplayer.util.toMediaItem
import com.necroware.terminusplayer.util.withStreamUriAndOffset
import com.necroware.terminusplayer.util.streamOffsetMsOrZero
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackLiveMetadataRefreshTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @Test
    fun replaceMediaItemUpdatesMetadataAndSessionWithoutResettingPlayerOrQueueOrder() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val song1 = Song(
                id = "navidrome:101",
                providerId = "navidrome",
                providerRemoteId = "101",
                title = "Track 01",
                artist = "Unknown Artist",
                album = "Unknown Album",
                albumId = "a101",
                duration = 210_000L,
                uriString = "https://stream.example.com/101.mp3",
                artworkUri = null
            )
            val song2 = song1.copy(
                id = "navidrome:102",
                providerRemoteId = "102",
                title = "Keep Unchanged",
                artist = "Known Artist",
                album = "Known Album",
                artworkUri = "https://example.com/102.jpg"
            )

            val player = ExoPlayer.Builder(context).build()
            try {
                val initialItem1 = song1.toMediaItem().withStreamUriAndOffset("https://stream.example.com/101.mp3", 30_000L)
                val initialItem2 = song2.toMediaItem()

                var transitionReasons = mutableListOf<Int>()
                var metadataChangedCount = 0
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        transitionReasons += reason
                    }

                    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                        metadataChangedCount++
                    }
                })

                player.setMediaItems(listOf(initialItem1, initialItem2), 0, 12_500L)
                val audioSessionBefore = player.audioSessionId
                assertEquals(12_500L, player.currentPosition)

                // Apply enriched metadata update only for song1; song2 matches and is left alone.
                val enrichedSong1 = song1.copy(
                    title = "Midnight City",
                    artist = "M83",
                    album = "Hurry Up, We're Dreaming",
                    artworkUri = "https://coverartarchive.org/release/hurry/front-500.jpg"
                )
                assertTrue(initialItem2.hasEquivalentSongMetadata(song2))
                assertFalse(initialItem1.hasEquivalentSongMetadata(enrichedSong1))

                val updatedCount = applyLiveMetadataUpdatesToPlayer(
                    player = player,
                    songsById = mapOf(
                        song1.id to enrichedSong1,
                        song2.id to song2
                    )
                )

                assertEquals(1, updatedCount)
                assertEquals(2, player.mediaItemCount)
                assertEquals("navidrome:101", player.getMediaItemAt(0).mediaId)
                assertEquals("navidrome:102", player.getMediaItemAt(1).mediaId)
                assertEquals(0, player.currentMediaItemIndex)
                assertEquals(12_500L, player.currentPosition)
                assertEquals(audioSessionBefore, player.audioSessionId)

                val updatedItem1 = player.getMediaItemAt(0)
                assertEquals("Midnight City", updatedItem1.mediaMetadata.title?.toString())
                assertEquals("M83", updatedItem1.mediaMetadata.artist?.toString())
                assertEquals("Hurry Up, We're Dreaming", updatedItem1.mediaMetadata.albumTitle?.toString())
                assertEquals("https://coverartarchive.org/release/hurry/front-500.jpg", updatedItem1.mediaMetadata.artworkUri?.toString())
                assertEquals("https://stream.example.com/101.mp3", updatedItem1.localConfiguration?.uri?.toString())
                assertEquals(30_000L, updatedItem1.mediaMetadata.streamOffsetMsOrZero())
            } finally {
                player.release()
            }
        }
    }

    @Test
    fun targetedCoilEvictionRemovesOnlyInvalidatedArtworkKeys() {
        val imageLoader = ImageLoader.Builder(context).build()
        try {
            val bitmapA = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val bitmapB = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val keyA = MemoryCache.Key("https://coverartarchive.org/a.jpg", mapOf("coil#size" to "500x500"))
            val keyB = MemoryCache.Key("https://coverartarchive.org/b.jpg", mapOf("coil#size" to "500x500"))
            imageLoader.memoryCache?.set(keyA, MemoryCache.Value(bitmapA))
            imageLoader.memoryCache?.set(keyB, MemoryCache.Value(bitmapB))

            evictArtworkFromCoilCaches(
                imageLoader = imageLoader,
                invalidatedKeys = setOf("https://coverartarchive.org/a.jpg")
            )

            assertNull(imageLoader.memoryCache?.get(keyA))
            assertNotNull(imageLoader.memoryCache?.get(keyB))
            assertSame(bitmapB, imageLoader.memoryCache?.get(keyB)?.bitmap)
        } finally {
            imageLoader.shutdown()
        }
    }
}
