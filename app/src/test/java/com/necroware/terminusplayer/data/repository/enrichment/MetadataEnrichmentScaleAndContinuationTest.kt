package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.data.api.metadata.AcoustIdApiService
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveApiService
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzApiService
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.data.model.isDisplayableArtworkUri
import com.necroware.terminusplayer.data.model.preferredArtworkUri
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.repository.MusicRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.inject.Provider

class MetadataEnrichmentScaleAndContinuationTest {

    @Test
    fun candidateSelectionUsesSqlLimitWithoutFullTableLoadsOn5000Songs() = runTest {
        val simulated5000Songs = (1..5000).map { i ->
            SongEntity(
                remoteId = "local:$i",
                providerId = "local",
                providerRemoteId = "$i",
                title = "Track $i",
                artist = if (i % 2 == 0) "Unknown Artist" else "Artist $i",
                album = if (i % 2 == 0) "Terminus" else "Album $i",
                albumId = "alb-$i",
                duration = 180_000L,
                uriString = "content://media/$i",
                dateAdded = i.toLong()
            )
        }
        val expectedBatch = simulated5000Songs.filter { it.artist == "Unknown Artist" }.take(25).map { it.remoteId }

        val songDao = mockk<SongDao>(relaxed = true)
        val enrichmentDao = mockk<MetadataEnrichmentDao>(relaxed = true)
        val lyricsCacheDao = mockk<LyricsCacheDao>(relaxed = true)
        val musicBrainzApi = mockk<MusicBrainzApiService>(relaxed = true)
        val coverArtArchiveApi = mockk<CoverArtArchiveApiService>(relaxed = true)
        val acoustIdApi = mockk<AcoustIdApiService>(relaxed = true)
        val musicRepository = mockk<MusicRepository>(relaxed = true)
        val networkState = mockk<SystemNetworkState> {
            every { isOnline } returns MutableStateFlow(true)
        }

        coEvery { enrichmentDao.findCandidateSongIds(25, any(), any(), any()) } returns expectedBatch
        coEvery { enrichmentDao.findCandidateSongIds(1, any(), any(), any()) } returns listOf(expectedBatch.first())

        val repo = MetadataEnrichmentRepository(
            songDao = songDao,
            enrichmentDao = enrichmentDao,
            lyricsCacheDao = lyricsCacheDao,
            musicBrainzApi = musicBrainzApi,
            coverArtArchiveApi = coverArtArchiveApi,
            acoustIdApi = acoustIdApi,
            audioFingerprintProvider = NoOpAudioFingerprintProvider(),
            acoustIdConfig = AcoustIdConfig(),
            artworkQualityAssessor = ArtworkQualityAssessor(object : RemoteImageInspector {
                override suspend fun inspect(url: String): ProbedImageMetadata? = null
            }),
            localArtworkInspector = object : LocalArtworkInspector {
                override fun inspectLocalArtwork(uriString: String): LocalArtworkDimensions =
                    LocalArtworkDimensions(exists = false)
            },
            transactionRunner = object : EnrichmentTransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
            },
            musicRepositoryProvider = Provider { musicRepository },
            systemNetworkState = networkState
        )

        val selected = repo.findCandidateSongIds(limit = 25, prioritizeMissingLyrics = false)
        assertEquals(25, selected.size)
        assertEquals(expectedBatch, selected)
        assertTrue(repo.hasMoreCandidates(prioritizeMissingLyrics = false))

        // Crucial scalability guarantee: never load full songs or enrichment tables in Kotlin.
        coVerify(exactly = 0) { songDao.getAllSongs() }
        coVerify(exactly = 0) { enrichmentDao.getAll() }
    }

    @Test
    fun albumArtworkSelectionHelpersPreferEnrichedArtworkOverAudioUri() {
        assertFalse(isDisplayableArtworkUri(null))
        assertFalse(isDisplayableArtworkUri(""))
        assertFalse(isDisplayableArtworkUri("https://www.youtube.com/watch?v=abc"))
        assertTrue(isDisplayableArtworkUri("https://coverartarchive.org/release/123/front-500.jpg"))

        val withCaa = Song(
            id = "local:1",
            title = "Song",
            artist = "Artist",
            album = "Album",
            albumId = "1",
            duration = 180_000L,
            uriString = "content://media/1",
            artworkUri = "https://coverartarchive.org/release/123/front-500.jpg"
        )
        assertEquals("https://coverartarchive.org/release/123/front-500.jpg", withCaa.preferredArtworkUri())

        val withWatchUrl = withCaa.copy(artworkUri = "https://www.youtube.com/watch?v=xyz")
        assertEquals("content://media/1", withWatchUrl.preferredArtworkUri())
    }
}
