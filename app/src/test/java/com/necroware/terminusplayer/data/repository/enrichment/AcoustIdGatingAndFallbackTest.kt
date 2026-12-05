package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.data.api.metadata.AcoustIdApiService
import com.necroware.terminusplayer.data.api.metadata.AcoustIdLookupResponse
import com.necroware.terminusplayer.data.api.metadata.AcoustIdRecording
import com.necroware.terminusplayer.data.api.metadata.AcoustIdResult
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveApiService
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveResponse
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzApiService
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzArtistCredit
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecording
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecordingSearchResponse
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRelease
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import javax.inject.Provider

class AcoustIdGatingAndFallbackTest {

    private lateinit var songDao: SongDao
    private lateinit var enrichmentDao: MetadataEnrichmentDao
    private lateinit var lyricsCacheDao: LyricsCacheDao
    private lateinit var musicBrainzApi: MusicBrainzApiService
    private lateinit var coverArtArchiveApi: CoverArtArchiveApiService
    private lateinit var acoustIdApi: AcoustIdApiService
    private lateinit var musicRepository: MusicRepository
    private lateinit var systemNetworkState: SystemNetworkState

    private val storedSongs = linkedMapOf<String, SongEntity>()
    private val storedEnrichments = linkedMapOf<String, MetadataEnrichmentEntity>()

    @Before
    fun setUp() {
        songDao = mockk(relaxed = true)
        enrichmentDao = mockk(relaxed = true)
        lyricsCacheDao = mockk(relaxed = true)
        musicBrainzApi = mockk(relaxed = true)
        coverArtArchiveApi = mockk(relaxed = true)
        acoustIdApi = mockk(relaxed = true)
        musicRepository = mockk(relaxed = true)
        systemNetworkState = mockk {
            every { isOnline } returns MutableStateFlow(true)
        }

        coEvery { songDao.getById(any()) } answers { storedSongs[firstArg()] }
        coEvery { songDao.applyEnrichedMetadata(any(), any(), any(), any(), any(), any()) } answers {
            val id: String = arg(0)
            val existed = storedSongs[id]?.let { cur ->
                storedSongs[id] = cur.copy(
                    title = arg(1),
                    artist = arg(2),
                    album = arg(3),
                    year = arg(4),
                    artworkUri = arg(5)
                )
                true
            } ?: false
            if (existed) 1 else 0
        }
        coEvery { enrichmentDao.get(any()) } answers { storedEnrichments[firstArg()] }
        coEvery { enrichmentDao.upsert(any()) } answers {
            val entity: MetadataEnrichmentEntity = firstArg()
            storedEnrichments[entity.songId] = entity
            Unit
        }
        coEvery { lyricsCacheDao.get(any()) } returns null
        coEvery { coverArtArchiveApi.getReleaseArtwork(any()) } returns CoverArtArchiveResponse(emptyList())
    }

    private fun buildRepo(
        fpProvider: AudioFingerprintProvider,
        config: AcoustIdConfig = AcoustIdConfig(),
        keyResolver: AcoustIdKeyResolver = AcoustIdKeyResolver { config.resolveClientKey() }
    ): MetadataEnrichmentRepository = MetadataEnrichmentRepository(
        songDao = songDao,
        enrichmentDao = enrichmentDao,
        lyricsCacheDao = lyricsCacheDao,
        musicBrainzApi = musicBrainzApi,
        coverArtArchiveApi = coverArtArchiveApi,
        acoustIdApi = acoustIdApi,
        audioFingerprintProvider = fpProvider,
        acoustIdConfig = config,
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
        systemNetworkState = systemNetworkState,
        acoustIdKeyResolver = keyResolver
    )

    @Test
    fun noOpFingerprintProviderExplicitlyReportsUnavailableWithoutRemoteAcoustIdCalls() = runTest {
        val song = SongEntity(
            remoteId = "local:10",
            providerId = "local",
            providerRemoteId = "10",
            title = "Track 01",
            artist = "Unknown Artist",
            album = "Unknown Album",
            albumId = "a10",
            duration = 200_000L,
            uriString = "content://media/10",
            dateAdded = 1L
        )
        storedSongs[song.remoteId] = song

        val repo = buildRepo(
            fpProvider = NoOpAudioFingerprintProvider(),
            config = AcoustIdConfig(clientApiKey = "runtime-key")
        )
        val (available, reason) = repo.fingerprintingAvailability()
        assertFalse(available)
        assertNotNull(reason)
        assertTrue(reason!!.contains("Chromaprint", ignoreCase = true))

        repo.enrichSong(song.remoteId)
        coVerify(exactly = 0) { acoustIdApi.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun configKeyIsNeverHardcodedAndPrefersUserPreferenceWhenProvided() {
        val emptyConfig = AcoustIdConfig(clientApiKey = "")
        assertEquals("", emptyConfig.resolveClientKey(null))
        assertEquals("user-key", emptyConfig.resolveClientKey("  user-key  "))

        val buildConfig = AcoustIdConfig(clientApiKey = "build-prop-key")
        assertEquals("build-prop-key", buildConfig.resolveClientKey(""))
        assertEquals("override-key", buildConfig.resolveClientKey("override-key"))
    }

    @Test
    fun acoustIdIsSkippedWhenNormalMusicBrainzMatchReachesFullConfidence() = runTest {
        val song = SongEntity(
            remoteId = "local:20",
            providerId = "local",
            providerRemoteId = "20",
            title = "Midnight City",
            artist = "M83",
            album = "Unknown Album",
            albumId = "a20",
            duration = 243_000L,
            uriString = "content://media/20",
            dateAdded = 2L
        )
        storedSongs[song.remoteId] = song

        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-20",
                    score = 100,
                    title = "Midnight City",
                    lengthMs = 243_000L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "mb-rel-20",
                            title = "Hurry Up, We're Dreaming",
                            status = "Official",
                            date = "2011-10-18"
                        )
                    )
                )
            )
        )

        var fingerprintCalls = 0
        val fpProvider = object : AudioFingerprintProvider {
            override val isAvailable: Boolean = true
            override suspend fun fingerprint(song: SongEntity): AudioFingerprint {
                fingerprintCalls++
                return AudioFingerprint(243, "AQAD...")
            }
        }

        val repo = buildRepo(fpProvider, AcoustIdConfig(clientApiKey = "test-key"))
        val outcome = repo.enrichSong(song.remoteId)
        assertTrue(outcome is EnrichmentOutcome.Enriched)
        assertEquals(0, fingerprintCalls)
        coVerify(exactly = 0) { acoustIdApi.lookup(any(), any(), any(), any()) }
        assertEquals("Hurry Up, We're Dreaming", storedSongs[song.remoteId]!!.album)
    }

    @Test
    fun acoustIdRunsAsFallbackWhenMusicBrainzHasNoMatch() = runTest {
        val song = SongEntity(
            remoteId = "local:21",
            providerId = "local",
            providerRemoteId = "21",
            title = "Track 21",
            artist = "Unknown Artist",
            album = "Unknown Album",
            albumId = "a21",
            duration = 190_000L,
            uriString = "content://media/21",
            dateAdded = 3L
        )
        storedSongs[song.remoteId] = song

        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(emptyList())
        coEvery { acoustIdApi.lookup("user-key", 190, "AQAD_FALLBACK", any()) } returns AcoustIdLookupResponse(
            status = "ok",
            results = listOf(
                AcoustIdResult(
                    id = "ac-21",
                    score = 0.94,
                    recordings = listOf(AcoustIdRecording(id = "mb-rec-21"))
                )
            )
        )
        coEvery { musicBrainzApi.getRecording("mb-rec-21", any(), any()) } returns MusicBrainzRecording(
            id = "mb-rec-21",
            score = 98,
            title = "Identified Fallback Track",
            lengthMs = 190_000L,
            artistCredit = listOf(MusicBrainzArtistCredit(name = "Fallback Artist")),
            releases = listOf(MusicBrainzRelease(id = "mb-rel-21", title = "Fallback Album", status = "Official", date = "2020-01-01"))
        )

        val fpProvider = object : AudioFingerprintProvider {
            override val isAvailable: Boolean = true
            override suspend fun fingerprint(song: SongEntity) = AudioFingerprint(190, "AQAD_FALLBACK")
        }
        val repo = buildRepo(
            fpProvider = fpProvider,
            config = AcoustIdConfig(clientApiKey = ""),
            keyResolver = AcoustIdKeyResolver { "user-key" }
        )

        val outcome = repo.enrichSong(song.remoteId)
        assertTrue(outcome is EnrichmentOutcome.Enriched)
        coVerify(exactly = 1) { acoustIdApi.lookup("user-key", 190, "AQAD_FALLBACK", any()) }
        assertEquals("Fallback Artist", storedSongs[song.remoteId]!!.artist)
        assertEquals(MetadataEnrichmentEntity.SOURCE_ACOUSTID, storedEnrichments[song.remoteId]!!.matchSource)
    }
}
