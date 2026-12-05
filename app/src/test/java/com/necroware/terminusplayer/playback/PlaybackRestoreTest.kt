package com.necroware.terminusplayer.playback

import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.data.prefs.decodeQueueIds
import com.necroware.terminusplayer.data.prefs.encodeQueueIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackRestoreTest {

    @Test
    fun restoresFullQueueOrderAndExactOccurrenceIndexWithPosition() {
        val songs = listOf(song("a"), song("b"), song("c")).associateBy { it.id }

        val plan = buildRestoredQueuePlan(
            savedQueueIds = listOf("a", "b", "a", "c"),
            savedCurrentIndex = 2,
            lastPlayedSongId = "a",
            lastPlayedPositionMs = 42_500L,
            songsById = songs
        )!!

        assertEquals(listOf("a", "b", "a", "c"), plan.songs.map { it.id })
        assertEquals(2, plan.startIndex)
        assertEquals(42_500L, plan.positionMs)
    }

    @Test
    fun realignsIndexWhenEarlierOrCurrentTracksWereRemoved() {
        val songs = listOf(song("b"), song("d")).associateBy { it.id }

        // Track "a" at index 0 was removed; active track "b" shifts from index 1 -> 0.
        val keptActive = buildRestoredQueuePlan(
            savedQueueIds = listOf("a", "b", "c", "d"),
            savedCurrentIndex = 1,
            lastPlayedSongId = "b",
            lastPlayedPositionMs = 18_000L,
            songsById = songs
        )!!
        assertEquals(listOf("b", "d"), keptActive.songs.map { it.id })
        assertEquals(0, keptActive.startIndex)
        assertEquals(18_000L, keptActive.positionMs)

        // Active track "c" at index 2 was removed; moves to nearest surviving next track ("d" at 1) at 0ms.
        val removedActive = buildRestoredQueuePlan(
            savedQueueIds = listOf("a", "b", "c", "d"),
            savedCurrentIndex = 2,
            lastPlayedSongId = "c",
            lastPlayedPositionMs = 18_000L,
            songsById = songs
        )!!
        assertEquals(listOf("b", "d"), removedActive.songs.map { it.id })
        assertEquals(1, removedActive.startIndex)
        assertEquals(0L, removedActive.positionMs)
    }

    @Test
    fun fallsBackToLegacySingleSongIdAndProviderRemoteId() {
        val legacySong = song("navidrome:42", providerRemoteId = "42")
        val plan = buildRestoredQueuePlan(
            savedQueueIds = emptyList(),
            savedCurrentIndex = 0,
            lastPlayedSongId = "42",
            lastPlayedPositionMs = 9_500L,
            songsById = emptyMap(),
            legacySongsByProviderRemoteId = mapOf("42" to legacySong)
        )!!

        assertEquals(listOf("navidrome:42"), plan.songs.map { it.id })
        assertEquals(0, plan.startIndex)
        assertEquals(9_500L, plan.positionMs)

        assertNull(
            buildRestoredQueuePlan(
                savedQueueIds = emptyList(),
                savedCurrentIndex = 0,
                lastPlayedSongId = "missing",
                lastPlayedPositionMs = 1_000L,
                songsById = emptyMap()
            )
        )
    }

    @Test
    fun boundsLargeQueuesAroundCurrentIndex() {
        val ids = (0 until 10).map { "song:$it" }
        val bounded = boundPersistedQueue(ids, rawCurrentIndex = 7, maxItems = 4)

        assertEquals(listOf("song:5", "song:6", "song:7", "song:8"), bounded.queueIds)
        assertEquals(2, bounded.currentIndex)
        assertEquals("song:7", bounded.currentSongId)
    }

    @Test
    fun queueIdsJsonRoundTripsCleanlyAndHandlesInvalidInput() {
        val encoded = encodeQueueIds(listOf("local:1", "navidrome:2", "youtube:abc"))
        assertEquals(listOf("local:1", "navidrome:2", "youtube:abc"), decodeQueueIds(encoded))
        assertEquals(emptyList<String>(), decodeQueueIds(null))
        assertEquals(emptyList<String>(), decodeQueueIds("not-json"))
    }

    private fun song(id: String, providerRemoteId: String = id) = Song(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = "alb",
        duration = 180_000L,
        uriString = "file:///music/$id.mp3",
        providerId = "local",
        providerRemoteId = providerRemoteId
    )
}
