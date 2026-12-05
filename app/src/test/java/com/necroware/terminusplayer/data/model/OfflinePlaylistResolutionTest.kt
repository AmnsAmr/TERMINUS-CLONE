package com.necroware.terminusplayer.data.model

import com.necroware.terminusplayer.data.database.entity.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflinePlaylistResolutionTest {

    @Test
    fun resolvesLocalSongByNavidromeId() {
        val serverSong = song(
            id = "navidrome:101",
            providerId = "navidrome",
            remoteId = "101",
            title = "Digital Love",
            artist = "Daft Punk",
            album = "Discovery",
            duration = 300_000L
        )

        val localEntity = localEntity(
            id = "local:55",
            remoteId = "local-55-file",
            title = "Different Title On Disk",
            artist = "Daft Punk",
            album = "Discovery",
            navidromeId = "101",
            uriString = "content://media/external/audio/media/55",
            duration = 299_500L
        )

        val resolved = resolveOfflineSongMatches(
            songs = listOf(serverSong),
            localEntities = listOf(localEntity),
            likedSongIds = emptySet(),
            isAlreadyPlayable = { false }
        )

        assertEquals(1, resolved.size)
        val match = resolved.first()
        assertEquals("local:55", match.id)
        assertEquals("local", match.providerId)
        assertEquals("local-55-file", match.providerRemoteId)
        assertEquals("content://media/external/audio/media/55", match.uriString)
        assertEquals("101", match.navidromeId)
        assertEquals(299_500L, match.duration)
    }

    @Test
    fun resolvesLocalSongByNormalizedTitleAndArtistWithWhitespace() {
        val serverSong = song(
            id = "navidrome:202",
            providerId = "navidrome",
            remoteId = "202",
            title = "  Aerodynamic  ",
            artist = " Daft Punk ",
            album = "Discovery",
            duration = 210_000L
        )

        val localEntity = localEntity(
            id = "local:66",
            remoteId = "local-66-file",
            title = "aerodynamic",
            artist = "daft punk",
            album = "Discovery",
            navidromeId = null,
            uriString = "content://media/external/audio/media/66",
            duration = 210_000L
        )

        val resolved = resolveOfflineSongMatches(
            songs = listOf(serverSong),
            localEntities = listOf(localEntity),
            likedSongIds = emptySet(),
            isAlreadyPlayable = { false }
        )

        assertEquals(1, resolved.size)
        val match = resolved.first()
        assertEquals("local:66", match.id)
        assertEquals("local", match.providerId)
        assertEquals("content://media/external/audio/media/66", match.uriString)
        assertEquals("202", match.navidromeId)
    }

    @Test
    fun resolvesDuplicateCandidatesDeterministicallyByAlbumAndDuration() {
        val serverSong = song(
            id = "navidrome:303",
            providerId = "navidrome",
            remoteId = "303",
            title = "One More Time",
            artist = "Daft Punk",
            album = "Discovery",
            duration = 320_000L
        )

        val wrongAlbumCandidate = localEntity(
            id = "local:10",
            remoteId = "local-10",
            title = "One More Time",
            artist = "Daft Punk",
            album = "Greatest Hits",
            duration = 320_000L
        )

        val correctAlbumCandidate = localEntity(
            id = "local:20",
            remoteId = "local-20",
            title = "One More Time",
            artist = "Daft Punk",
            album = "Discovery",
            duration = 319_000L
        )

        val resolved = resolveOfflineSongMatches(
            songs = listOf(serverSong),
            localEntities = listOf(wrongAlbumCandidate, correctAlbumCandidate),
            likedSongIds = emptySet(),
            isAlreadyPlayable = { false }
        )

        assertEquals("local:20", resolved.first().id)
    }

    @Test
    fun preservesOriginalPlaylistOrderAndUnmatchedSongs() {
        val song1 = song("navidrome:1", "navidrome", "1", "Track 1", "Artist A")
        val song2 = song("navidrome:2", "navidrome", "2", "Track 2", "Artist B")
        val song3 = song("navidrome:3", "navidrome", "3", "Track 3", "Artist C")

        val local2 = localEntity("local:2", "local-2", "Track 2", "Artist B", navidromeId = "2")

        val resolved = resolveOfflineSongMatches(
            songs = listOf(song1, song2, song3),
            localEntities = listOf(local2),
            likedSongIds = emptySet(),
            isAlreadyPlayable = { false }
        )

        assertEquals(3, resolved.size)
        // song1 is untouched
        assertEquals("navidrome:1", resolved[0].id)
        // song2 is resolved to local:2
        assertEquals("local:2", resolved[1].id)
        // song3 is untouched
        assertEquals("navidrome:3", resolved[2].id)
    }

    @Test
    fun doesNotMutateAlreadyPlayableTracks() {
        val playableLocalSong = song(
            id = "local:existing",
            providerId = "local",
            remoteId = "existing-file",
            title = "Harder Better Faster Stronger",
            artist = "Daft Punk",
            uriString = "content://valid/local/song"
        )

        val duplicateLocalEntity = localEntity(
            id = "local:different",
            remoteId = "diff-file",
            title = "Harder Better Faster Stronger",
            artist = "Daft Punk"
        )

        val resolved = resolveOfflineSongMatches(
            songs = listOf(playableLocalSong),
            localEntities = listOf(duplicateLocalEntity),
            likedSongIds = emptySet(),
            isAlreadyPlayable = { true }
        )

        assertEquals("local:existing", resolved.first().id)
        assertEquals("content://valid/local/song", resolved.first().uriString)
    }

    @Test
    fun propagatesLikedStateFromLocalOrServer() {
        val serverSongNotLiked = song("navidrome:1", "navidrome", "1", "Song A", "Artist A", isLiked = false)
        val localMatch = localEntity("local:1", "local-1", "Song A", "Artist A", navidromeId = "1")

        val resolvedWithLikedLocal = resolveOfflineSongMatches(
            songs = listOf(serverSongNotLiked),
            localEntities = listOf(localMatch),
            likedSongIds = setOf("local:1"),
            isAlreadyPlayable = { false }
        )
        assertTrue(resolvedWithLikedLocal.first().isLiked)

        val serverSongLiked = song("navidrome:2", "navidrome", "2", "Song B", "Artist B", isLiked = true)
        val localMatch2 = localEntity("local:2", "local-2", "Song B", "Artist B", navidromeId = "2")

        val resolvedWithLikedServer = resolveOfflineSongMatches(
            songs = listOf(serverSongLiked),
            localEntities = listOf(localMatch2),
            likedSongIds = emptySet(),
            isAlreadyPlayable = { false }
        )
        assertTrue(resolvedWithLikedServer.first().isLiked)
    }

    @Test
    fun preservesAllPlaylistTracksEvenWhenOnlyOneIsOfflinePlayable() {
        // A playlist with 5 tracks where only track 3 has an offline match on disk
        val s1 = song("navidrome:1", "navidrome", "1", "Song 1", "Artist 1")
        val s2 = song("navidrome:2", "navidrome", "2", "Song 2", "Artist 2")
        val s3 = song("navidrome:3", "navidrome", "3", "Song 3", "Artist 3")
        val s4 = song("navidrome:4", "navidrome", "4", "Song 4", "Artist 4")
        val s5 = song("navidrome:5", "navidrome", "5", "Song 5", "Artist 5")

        val local3 = localEntity("local:3", "local-3", "Song 3", "Artist 3", navidromeId = "3")

        val resolved = resolveOfflineSongMatches(
            songs = listOf(s1, s2, s3, s4, s5),
            localEntities = listOf(local3),
            likedSongIds = emptySet(),
            isAlreadyPlayable = { false }
        )

        // All 5 tracks must be retained; offline mode must never truncate or hide tracks
        assertEquals(5, resolved.size)
        assertEquals("navidrome:1", resolved[0].id)
        assertEquals("navidrome:2", resolved[1].id)
        assertEquals("local:3", resolved[2].id)
        assertEquals("local", resolved[2].providerId)
        assertEquals("navidrome:4", resolved[3].id)
        assertEquals("navidrome:5", resolved[4].id)
    }

    private fun song(
        id: String,
        providerId: String,
        remoteId: String,
        title: String,
        artist: String,
        album: String = "Album",
        duration: Long = 180_000L,
        uriString: String = "content://$remoteId",
        isLiked: Boolean = false
    ) = Song(
        id = id,
        providerId = providerId,
        providerRemoteId = remoteId,
        title = title,
        artist = artist,
        album = album,
        albumId = "album-1",
        duration = duration,
        uriString = uriString,
        isLiked = isLiked
    )

    private fun localEntity(
        id: String,
        remoteId: String,
        title: String,
        artist: String,
        album: String = "Album",
        navidromeId: String? = null,
        uriString: String = "content://local/$remoteId",
        duration: Long = 180_000L
    ) = SongEntity(
        remoteId = id,
        providerId = "local",
        providerRemoteId = remoteId,
        title = title,
        artist = artist,
        album = album,
        albumId = "local-album",
        duration = duration,
        uriString = uriString,
        dateAdded = 1L,
        navidromeId = navidromeId
    )
}
