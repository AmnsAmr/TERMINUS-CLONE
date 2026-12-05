package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.data.api.metadata.AcoustIdApiService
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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import javax.inject.Provider

class SuspiciousMetadataAndSuggestionReviewTest {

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
        localAudioTagUpdater: LocalAudioTagUpdater = NoOpLocalAudioTagUpdater
    ): MetadataEnrichmentRepository = MetadataEnrichmentRepository(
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
        systemNetworkState = systemNetworkState,
        localAudioTagUpdater = localAudioTagUpdater
    )

    @Test
    fun validatorDetectsSuspiciousNonPlaceholderFieldsAndExtractsCleanQueries() {
        val song = SongEntity(
            remoteId = "local:300",
            providerId = "local",
            providerRemoteId = "300",
            title = "01 - Midnight City (Official Video)",
            artist = "M83 - Topic",
            album = "New Folder",
            albumId = "alb-300",
            duration = 243_000L,
            uriString = "content://media/300",
            dateAdded = 1L,
            year = 2011
        )
        val analysis = MetadataFieldValidator.analyze(
            song = song,
            existingEnrichment = null,
            hasValidArtwork = true,
            hasCachedLyrics = true
        )
        assertTrue(analysis.suspiciousTitle)
        assertTrue(analysis.suspiciousArtist)
        assertTrue(analysis.suspiciousAlbum)
        assertTrue(analysis.needsTitle)
        assertTrue(analysis.needsArtist)
        assertTrue(analysis.needsAlbum)
        assertEquals("Midnight City", analysis.queryTitle)
        assertEquals("M83", analysis.queryArtist)
        assertEquals("", analysis.queryAlbum)

        assertTrue(MetadataFieldValidator.isSuspiciousTitle("midnight_city_final"))
        assertTrue(MetadataFieldValidator.isSuspiciousArtist("Various Artists"))
        assertTrue(MetadataFieldValidator.isSuspiciousArtist("www.mp3site.com"))
        assertTrue(MetadataFieldValidator.isSuspiciousAlbum("Singles"))
        assertFalse(MetadataFieldValidator.isSuspiciousTitle("Midnight City"))
        assertFalse(MetadataFieldValidator.isSuspiciousArtist("M83"))
        assertFalse(MetadataFieldValidator.isSuspiciousAlbum("Hurry Up, We're Dreaming"))
    }

    @Test
    fun uncertainMatchHoldsSuspiciousNonPlaceholderForReviewWithoutOverwriting() = runTest {
        val song = SongEntity(
            remoteId = "local:301",
            providerId = "local",
            providerRemoteId = "301",
            title = "01 - Midnight City (Official Video)",
            artist = "M83 - Topic",
            album = "New Folder",
            albumId = "alb-301",
            duration = 243_000L,
            uriString = "content://media/301",
            dateAdded = 1L,
            year = 2011
        )
        storedSongs[song.remoteId] = song

        // Medium confidence (~0.80): passes supplemental (0.68) but below correction threshold (0.92).
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-301",
                    score = 72,
                    title = "Midnight City",
                    lengthMs = 249_000L, // >5s delta lowers confidence below 0.92
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "mb-rel-301",
                            title = "Hurry Up, We're Dreaming",
                            status = "Official",
                            date = "2011-10-18"
                        )
                    )
                )
            )
        )

        var tagWriteCalls = 0
        val spyUpdater = object : LocalAudioTagUpdater {
            override suspend fun writeIfEligible(
                song: SongEntity,
                updatedFields: Set<String>,
                protectedFields: Set<String>
            ): LocalTagWriteResult {
                tagWriteCalls++
                return LocalTagWriteResult.Written
            }
        }

        val repo = buildRepo(localAudioTagUpdater = spyUpdater)
        repo.enrichSong(song.remoteId)

        // Existing suspicious values must NOT be auto-overwritten on uncertain match (<0.92).
        val afterEnrich = storedSongs[song.remoteId]!!
        assertEquals("01 - Midnight City (Official Video)", afterEnrich.title)
        assertEquals("M83 - Topic", afterEnrich.artist)
        assertEquals("New Folder", afterEnrich.album)

        val record = storedEnrichments[song.remoteId]!!
        assertEquals(MetadataEnrichmentEntity.SUGGESTION_PENDING_REVIEW, record.suggestionStatus)
        assertEquals("Midnight City", record.suggestedTitle)
        assertEquals("M83", record.suggestedArtist)
        assertEquals("Hurry Up, We're Dreaming", record.suggestedAlbum)
        assertTrue(record.decisionReason.contains("pending review", ignoreCase = true))
        assertEquals(0, tagWriteCalls)

        // Accepting the held suggestion applies it and triggers optional local file tag write.
        assertTrue(repo.acceptEnrichmentSuggestion(song.remoteId))
        val acceptedSong = storedSongs[song.remoteId]!!
        assertEquals("Midnight City", acceptedSong.title)
        assertEquals("M83", acceptedSong.artist)
        assertEquals("Hurry Up, We're Dreaming", acceptedSong.album)
        assertEquals(1, tagWriteCalls)
        assertEquals(MetadataEnrichmentEntity.SUGGESTION_ACCEPTED, storedEnrichments[song.remoteId]!!.suggestionStatus)
        assertEquals(LocalTagWriteResult.STATUS_WRITTEN, storedEnrichments[song.remoteId]!!.fileTagWriteStatus)
    }

    @Test
    fun highConfidenceMatchCorrectsSuspiciousMetadataAndDismissLeavesSongUntouched() = runTest {
        val song = SongEntity(
            remoteId = "local:302",
            providerId = "local",
            providerRemoteId = "302",
            title = "01 - Resonance (Official Audio)",
            artist = "HOME - Topic",
            album = "Downloads",
            albumId = "alb-302",
            duration = 212_000L,
            uriString = "content://media/302",
            dateAdded = 1L,
            year = 2014
        )
        storedSongs[song.remoteId] = song

        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-302",
                    score = 100,
                    title = "Resonance",
                    lengthMs = 212_000L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "HOME")),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "mb-rel-302",
                            title = "Odyssey",
                            status = "Official",
                            date = "2014-07-01"
                        )
                    )
                )
            )
        )

        val repo = buildRepo()
        val outcome = repo.enrichSong(song.remoteId)
        assertTrue(outcome is EnrichmentOutcome.Enriched)
        val after = storedSongs[song.remoteId]!!
        assertEquals("Resonance", after.title)
        assertEquals("HOME", after.artist)
        assertEquals("Odyssey", after.album)
        assertEquals(MetadataEnrichmentEntity.SUGGESTION_NONE, storedEnrichments[song.remoteId]!!.suggestionStatus)
        assertTrue(storedEnrichments[song.remoteId]!!.decisionReason.contains("Corrected suspicious metadata"))

        // Verify dismissing a held suggestion preserves current song metadata.
        storedEnrichments["local:303"] = MetadataEnrichmentEntity(
            songId = "local:303",
            suggestionStatus = MetadataEnrichmentEntity.SUGGESTION_PENDING_REVIEW,
            suggestedTitle = "Other Title"
        )
        storedSongs["local:303"] = song.copy(remoteId = "local:303", title = "Original Title")
        assertTrue(repo.dismissEnrichmentSuggestion("local:303"))
        assertEquals("Original Title", storedSongs["local:303"]!!.title)
        assertEquals(MetadataEnrichmentEntity.SUGGESTION_DISMISSED, storedEnrichments["local:303"]!!.suggestionStatus)
    }
}
