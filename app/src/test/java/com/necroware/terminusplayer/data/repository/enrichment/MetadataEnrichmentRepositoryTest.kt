package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.data.api.metadata.AcoustIdApiService
import com.necroware.terminusplayer.data.api.metadata.AcoustIdLookupResponse
import com.necroware.terminusplayer.data.api.metadata.AcoustIdRecording
import com.necroware.terminusplayer.data.api.metadata.AcoustIdResult
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveApiService
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveResponse
import com.necroware.terminusplayer.data.api.metadata.CoverArtImage
import com.necroware.terminusplayer.data.api.metadata.CoverArtThumbnails
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzApiService
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzArtist
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzArtistCredit
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecording
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecordingSearchResponse
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRelease
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzReleaseGroup
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.entity.LyricsCacheEntity
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.model.LyricLine
import com.necroware.terminusplayer.data.model.SyncedLyrics
import com.necroware.terminusplayer.data.model.lyricsCacheIdentity
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.repository.MusicRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import javax.inject.Provider

class MetadataEnrichmentRepositoryTest {

    private lateinit var songDao: SongDao
    private lateinit var enrichmentDao: MetadataEnrichmentDao
    private lateinit var lyricsCacheDao: LyricsCacheDao
    private lateinit var musicBrainzApi: MusicBrainzApiService
    private lateinit var coverArtArchiveApi: CoverArtArchiveApiService
    private lateinit var acoustIdApi: AcoustIdApiService
    private lateinit var musicRepository: MusicRepository
    private lateinit var networkState: SystemNetworkState
    private val isOnlineFlow = MutableStateFlow(true)
    private val storedSongs = mutableMapOf<String, SongEntity>()
    private val storedEnrichments = mutableMapOf<String, MetadataEnrichmentEntity>()
    private val storedLyrics = mutableMapOf<String, LyricsCacheEntity>()

    @Before
    fun setUp() {
        storedSongs.clear()
        storedEnrichments.clear()
        storedLyrics.clear()
        isOnlineFlow.value = true

        songDao = mockk(relaxed = true)
        enrichmentDao = mockk(relaxed = true)
        lyricsCacheDao = mockk(relaxed = true)
        musicBrainzApi = mockk()
        coverArtArchiveApi = mockk()
        acoustIdApi = mockk()
        musicRepository = mockk()
        networkState = mockk {
            every { isOnline } returns isOnlineFlow
        }

        coEvery { songDao.getById(any()) } answers { storedSongs[firstArg()] }
        coEvery { songDao.getAllSongs() } answers { storedSongs.values.toList() }
        coEvery { songDao.applyEnrichedMetadata(any(), any(), any(), any(), any(), any()) } answers {
            val id = arg<String>(0)
            val existing = storedSongs[id] ?: return@answers 0
            storedSongs[id] = existing.copy(
                title = arg(1),
                artist = arg(2),
                album = arg(3),
                year = arg(4),
                artworkUri = arg(5)
            )
            1
        }
        coEvery { enrichmentDao.get(any()) } answers { storedEnrichments[firstArg()] }
        coEvery { enrichmentDao.getAll() } answers { storedEnrichments.values.toList() }
        coEvery { enrichmentDao.upsert(any()) } answers {
            val entity = firstArg<MetadataEnrichmentEntity>()
            storedEnrichments[entity.songId] = entity
        }
        coEvery { lyricsCacheDao.get(any()) } answers { storedLyrics[firstArg()] }
        coEvery { musicRepository.resolveLyricsForEnrichment(any()) } answers {
            val id = firstArg<String>()
            val song = storedSongs[id]
            if (song != null) {
                val key = lyricsCacheIdentity(song).cacheKey
                storedLyrics[key] = LyricsCacheEntity(key, "Test lyric", "[00:01.00]Test lyric", System.currentTimeMillis())
            }
            SyncedLyrics(listOf(LyricLine(1_000L, "Test lyric")))
        }
    }

    private fun buildRepository(
        fingerprintProvider: AudioFingerprintProvider = NoOpAudioFingerprintProvider(),
        acoustIdConfig: AcoustIdConfig = AcoustIdConfig(),
        imageInspector: RemoteImageInspector = object : RemoteImageInspector {
            override suspend fun inspect(url: String): ProbedImageMetadata =
                ProbedImageMetadata("image/jpeg", 40_000L, 500, 500)
        },
        localArtworkInspector: LocalArtworkInspector = object : LocalArtworkInspector {
            override fun inspectLocalArtwork(uriString: String): LocalArtworkDimensions =
                LocalArtworkDimensions(exists = false)
        }
    ): MetadataEnrichmentRepository {
        return MetadataEnrichmentRepository(
            songDao = songDao,
            enrichmentDao = enrichmentDao,
            lyricsCacheDao = lyricsCacheDao,
            musicBrainzApi = musicBrainzApi,
            coverArtArchiveApi = coverArtArchiveApi,
            acoustIdApi = acoustIdApi,
            audioFingerprintProvider = fingerprintProvider,
            acoustIdConfig = acoustIdConfig,
            artworkQualityAssessor = ArtworkQualityAssessor(imageInspector),
            localArtworkInspector = localArtworkInspector,
            transactionRunner = object : EnrichmentTransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
            },
            musicRepositoryProvider = Provider { musicRepository },
            systemNetworkState = networkState
        )
    }

    @Test
    fun enrichesMissingAlbumYearArtworkAndReusesLyricsWithoutTouchingLocalFileAvailability() = runTest {
        val song = SongEntity(
            remoteId = "youtube:yt1",
            providerId = "youtube",
            providerRemoteId = "yt1",
            title = "Midnight City",
            artist = "M83",
            album = "YouTube Music",
            albumId = "yt_album",
            duration = 243_000L,
            uriString = "https://www.youtube.com/watch?v=yt1",
            dateAdded = 1L,
            year = 0,
            downloadedUri = null
        )
        storedSongs[song.remoteId] = song

        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-m83",
                    score = 99,
                    title = "Midnight City",
                    lengthMs = 243_200L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "M83", artist = MusicBrainzArtist(name = "M83"))),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "mb-rel-hurry",
                            title = "Hurry Up, We're Dreaming",
                            status = "Official",
                            date = "2011-10-18",
                            releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                        )
                    )
                )
            )
        )
        coEvery { coverArtArchiveApi.getReleaseArtwork("mb-rel-hurry") } returns CoverArtArchiveResponse(
            images = listOf(
                CoverArtImage(
                    front = true,
                    approved = true,
                    thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/mb-rel-hurry/front-500.jpg")
                )
            )
        )

        val repo = buildRepository()
        val outcome = repo.enrichSong(song.remoteId)
        assertTrue(outcome is EnrichmentOutcome.Enriched)
        val enriched = outcome as EnrichmentOutcome.Enriched
        assertTrue(MetadataEnrichmentEntity.FIELD_ALBUM in enriched.updatedFields)
        assertTrue(MetadataEnrichmentEntity.FIELD_YEAR in enriched.updatedFields)
        assertTrue(MetadataEnrichmentEntity.FIELD_ARTWORK in enriched.updatedFields)
        assertTrue(enriched.lyricsCached)

        val updatedSong = storedSongs[song.remoteId]!!
        assertEquals("Hurry Up, We're Dreaming", updatedSong.album)
        assertEquals(2011, updatedSong.year)
        assertEquals("https://coverartarchive.org/release/mb-rel-hurry/front-500.jpg", updatedSong.artworkUri)
        // Must never confuse cached metadata with local audio availability.
        assertEquals(null, updatedSong.downloadedUri)
        assertEquals("youtube", updatedSong.providerId)

        coVerify(exactly = 1) { musicRepository.resolveLyricsForEnrichment(song.remoteId) }

        // Idempotent re-run skips remote calls when signature is unchanged and status is ENRICHED.
        val second = repo.enrichSong(song.remoteId)
        assertTrue(second is EnrichmentOutcome.Skipped)
        coVerify(exactly = 1) { musicBrainzApi.searchRecordings(any(), any(), any()) }
    }

    @Test
    fun manualMetadataEditIsProtectedAgainstSubsequentEnrichment() = runTest {
        val song = SongEntity(
            remoteId = "local:55",
            providerId = "local",
            providerRemoteId = "55",
            title = "Midnight City",
            artist = "M83",
            album = "Unknown Album",
            albumId = "a55",
            duration = 200_000L,
            uriString = "content://media/55",
            dateAdded = 1L,
            year = 0,
            artworkUri = null
        )
        storedSongs[song.remoteId] = song
        val repo = buildRepository()

        assertTrue(repo.saveManualMetadataEdit(songId = song.remoteId, album = "Director's Cut", year = 2022))

        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-55",
                    score = 100,
                    title = "Midnight City",
                    lengthMs = 200_000L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "mb-rel-55",
                            title = "Standard Album",
                            status = "Official",
                            date = "2018-01-01"
                        )
                    )
                )
            )
        )
        coEvery { coverArtArchiveApi.getReleaseArtwork("mb-rel-55") } returns CoverArtArchiveResponse(
            images = listOf(
                CoverArtImage(
                    front = true,
                    approved = true,
                    thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/mb-rel-55/front-500.jpg")
                )
            )
        )

        repo.enrichSong(song.remoteId, force = true)
        val after = storedSongs[song.remoteId]!!
        // Manually edited album & year remain untouched while missing artwork is enriched.
        assertEquals("Director's Cut", after.album)
        assertEquals(2022, after.year)
        assertEquals("https://coverartarchive.org/release/mb-rel-55/front-500.jpg", after.artworkUri)
    }

    @Test
    fun supportsOptionalAcoustIdLookupAndRetryableFailures() = runTest {
        val song = SongEntity(
            remoteId = "local:77",
            providerId = "local",
            providerRemoteId = "77",
            title = "Track 01",
            artist = "Unknown Artist",
            album = "Unknown Album",
            albumId = "a77",
            duration = 195_000L,
            uriString = "content://media/77",
            dateAdded = 1L
        )
        storedSongs[song.remoteId] = song

        val fpProvider = object : AudioFingerprintProvider {
            override suspend fun fingerprint(song: SongEntity) = AudioFingerprint(195, "AQADtM...")
        }
        coEvery { acoustIdApi.lookup("test-key", 195, "AQADtM...", any()) } returns AcoustIdLookupResponse(
            status = "ok",
            results = listOf(
                AcoustIdResult(
                    id = "acoust-1",
                    score = 0.96,
                    recordings = listOf(AcoustIdRecording(id = "mb-rec-acoust"))
                )
            )
        )
        coEvery { musicBrainzApi.getRecording("mb-rec-acoust", any(), any()) } returns MusicBrainzRecording(
            id = "mb-rec-acoust",
            score = 100,
            title = "Identified Track",
            lengthMs = 195_000L,
            artistCredit = listOf(MusicBrainzArtistCredit(name = "Identified Artist")),
            releases = listOf(
                MusicBrainzRelease(
                    id = "mb-rel-acoust",
                    title = "Identified Album",
                    status = "Official",
                    date = "2019-05-01"
                )
            )
        )
        coEvery { coverArtArchiveApi.getReleaseArtwork("mb-rel-acoust") } returns CoverArtArchiveResponse(emptyList())

        val repo = buildRepository(fpProvider, AcoustIdConfig(clientApiKey = "test-key"))
        val outcome = repo.enrichSong(song.remoteId)
        assertTrue(outcome is EnrichmentOutcome.Enriched)
        assertEquals("Identified Track", storedSongs[song.remoteId]!!.title)
        assertEquals("Identified Artist", storedSongs[song.remoteId]!!.artist)
        assertEquals("Identified Album", storedSongs[song.remoteId]!!.album)
        assertEquals(MetadataEnrichmentEntity.SOURCE_ACOUSTID, storedEnrichments[song.remoteId]!!.matchSource)

        // Verify transient HTTP 503 produces retryable DeferredRetry with backoff timestamp.
        val failingSong = song.copy(remoteId = "local:88", providerRemoteId = "88", title = "Retry Track", artist = "Retry Artist")
        storedSongs[failingSong.remoteId] = failingSong
        coEvery {
            musicBrainzApi.searchRecordings(match { it.contains("Retry Track") }, any(), any())
        } returns MusicBrainzRecordingSearchResponse(emptyList())
        coEvery { acoustIdApi.lookup(any(), any(), any(), any()) } throws HttpException(
            Response.error<String>(503, "Service Unavailable".toResponseBody("text/plain".toMediaType()))
        )
        val retryOutcome = repo.enrichSong(failingSong.remoteId)
        assertTrue(retryOutcome is EnrichmentOutcome.DeferredRetry)
        assertEquals(MetadataEnrichmentEntity.STATUS_FAILED, storedEnrichments[failingSong.remoteId]!!.status)
        assertTrue(storedEnrichments[failingSong.remoteId]!!.nextRetryAfterEpochMs != null)
    }

    @Test
    fun offlineEnrichmentDefersWithoutConsumingRetryAttemptsAndResumesWhenConnected() = runTest {
        val song = SongEntity(
            remoteId = "local:offline1",
            providerId = "local",
            providerRemoteId = "offline1",
            title = "Midnight City",
            artist = "M83",
            album = "Unknown Album",
            albumId = "ao1",
            duration = 243_000L,
            uriString = "content://media/offline1",
            dateAdded = 1L
        )
        storedSongs[song.remoteId] = song
        isOnlineFlow.value = false

        val repo = buildRepository()
        repeat(5) {
            val outcome = repo.enrichSong(song.remoteId)
            assertTrue(outcome is EnrichmentOutcome.DeferredOffline)
            assertEquals(0, storedEnrichments[song.remoteId]!!.attemptCount)
            assertEquals(MetadataEnrichmentEntity.STATUS_PENDING, storedEnrichments[song.remoteId]!!.status)
        }

        // Connectivity returns -> remote enrichment runs cleanly without having burned attempts.
        isOnlineFlow.value = true
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-off",
                    score = 99,
                    title = "Midnight City",
                    lengthMs = 243_000L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "mb-rel-off",
                            title = "Hurry Up, We're Dreaming",
                            status = "Official",
                            date = "2011-10-18",
                            releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                        )
                    )
                )
            )
        )
        coEvery { coverArtArchiveApi.getReleaseArtwork("mb-rel-off") } returns CoverArtArchiveResponse(
            images = listOf(
                CoverArtImage(
                    front = true,
                    approved = true,
                    thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/mb-rel-off/front-500.jpg")
                )
            )
        )

        val resumed = repo.enrichSong(song.remoteId)
        assertTrue(resumed is EnrichmentOutcome.Enriched)
        assertEquals("Hurry Up, We're Dreaming", storedSongs[song.remoteId]!!.album)
    }

    @Test
    fun navidromeArtworkIsProbedAndFallsBackAcrossMultipleCaaReleases() = runTest {
        val navSong = SongEntity(
            remoteId = "navidrome:nav1",
            providerId = "navidrome",
            providerRemoteId = "nav1",
            navidromeId = "nav1",
            title = "Resonance",
            artist = "HOME",
            album = "Unknown Album",
            albumId = "na1",
            duration = 212_000L,
            uriString = "https://terminus.invalid/rest/stream?id=nav1",
            dateAdded = 1L,
            year = 2014
        )
        storedSongs[navSong.remoteId] = navSong

        // Server getCoverArt fails (null); 1st release has no artwork, 2nd release succeeds.
        val imageInspector = object : RemoteImageInspector {
            override suspend fun inspect(url: String): ProbedImageMetadata? = when {
                url.contains("getCoverArt") -> null
                url == "https://coverartarchive.org/release/rel-2/front-500.jpg" ->
                    ProbedImageMetadata("image/jpeg", 70_000L, 500, 500)
                else -> null
            }
        }
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-nav",
                    score = 99,
                    title = "Resonance",
                    lengthMs = 212_000L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "HOME")),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "rel-1",
                            title = "Odyssey",
                            status = "Official",
                            date = "2014-07-01",
                            releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                        ),
                        MusicBrainzRelease(
                            id = "rel-2",
                            title = "Odyssey (Deluxe)",
                            status = "Official",
                            date = "2014-08-01",
                            releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                        )
                    )
                )
            )
        )
        coEvery { coverArtArchiveApi.getReleaseArtwork("rel-1") } returns CoverArtArchiveResponse(emptyList())
        coEvery { coverArtArchiveApi.getReleaseArtwork("rel-2") } returns CoverArtArchiveResponse(
            images = listOf(
                CoverArtImage(
                    front = true,
                    approved = true,
                    thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/rel-2/front-500.jpg")
                )
            )
        )

        val repo = buildRepository(imageInspector = imageInspector)
        val outcome = repo.enrichSong(navSong.remoteId)
        assertTrue(outcome is EnrichmentOutcome.Enriched)
        assertEquals("https://coverartarchive.org/release/rel-2/front-500.jpg", storedSongs[navSong.remoteId]!!.artworkUri)
        assertEquals("rel-2", storedEnrichments[navSong.remoteId]!!.musicBrainzReleaseId)
    }

    @Test
    fun lowResArtworkIsUpgradedWhileHighResArtworkIsPreservedAndCached() = runTest {
        val lowResSong = SongEntity(
            remoteId = "local:lowres",
            providerId = "local",
            providerRemoteId = "lowres",
            title = "Midnight City",
            artist = "M83",
            album = "Hurry Up, We're Dreaming",
            albumId = "alow",
            duration = 243_000L,
            uriString = "content://media/lowres",
            dateAdded = 1L,
            year = 2011
        )
        val highResSong = lowResSong.copy(
            remoteId = "local:highres",
            providerRemoteId = "highres",
            uriString = "content://media/highres"
        )
        storedSongs[lowResSong.remoteId] = lowResSong
        storedSongs[highResSong.remoteId] = highResSong

        val localInspector = object : LocalArtworkInspector {
            override fun inspectLocalArtwork(uriString: String): LocalArtworkDimensions = when (uriString) {
                "content://media/lowres" -> LocalArtworkDimensions(exists = true, width = 150, height = 150)
                "content://media/highres" -> LocalArtworkDimensions(exists = true, width = 800, height = 800)
                else -> LocalArtworkDimensions(exists = false)
            }
        }
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-rec-art",
                    score = 99,
                    title = "Midnight City",
                    lengthMs = 243_000L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "mb-rel-art",
                            title = "Hurry Up, We're Dreaming",
                            status = "Official",
                            date = "2011-10-18",
                            releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                        )
                    )
                )
            )
        )
        coEvery { coverArtArchiveApi.getReleaseArtwork("mb-rel-art") } returns CoverArtArchiveResponse(
            images = listOf(
                CoverArtImage(
                    front = true,
                    approved = true,
                    thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/mb-rel-art/front-500.jpg")
                )
            )
        )

        val repo = buildRepository(localArtworkInspector = localInspector)
        val upgraded = repo.enrichSong(lowResSong.remoteId)
        assertTrue(upgraded is EnrichmentOutcome.Enriched)
        assertTrue(MetadataEnrichmentEntity.FIELD_ARTWORK in (upgraded as EnrichmentOutcome.Enriched).updatedFields)
        assertEquals("https://coverartarchive.org/release/mb-rel-art/front-500.jpg", storedSongs[lowResSong.remoteId]!!.artworkUri)
        assertEquals(500, storedEnrichments[lowResSong.remoteId]!!.artworkWidth)

        // High-res track already has valid 800x800 art & lyrics -> skipped without overwriting artwork!
        val skipped = repo.enrichSong(highResSong.remoteId)
        assertTrue(skipped is EnrichmentOutcome.Enriched || skipped is EnrichmentOutcome.Skipped)
        assertEquals(null, storedSongs[highResSong.remoteId]!!.artworkUri)
    }

    @Test
    fun lyricsStatusDistinguishesCachedNotFoundFailedAndNegativeTtlExpiry() = runTest {
        val baseSong = SongEntity(
            remoteId = "local:lyr1",
            providerId = "local",
            providerRemoteId = "lyr1",
            title = "Complete Title",
            artist = "Complete Artist",
            album = "Complete Album",
            albumId = "alyr",
            duration = 200_000L,
            uriString = "content://media/lyr1",
            dateAdded = 1L,
            year = 2020,
            artworkUri = "https://example.com/art-500.jpg"
        )
        storedSongs[baseSong.remoteId] = baseSong
        val repo = buildRepository()

        // 1. Transient IO error on lyrics lookup -> LYRICS_FAILED & DeferredRetry.
        coEvery { musicRepository.resolveLyricsForEnrichment(baseSong.remoteId) } throws java.io.IOException("Timeout")
        val failedOutcome = repo.enrichSong(baseSong.remoteId)
        assertTrue(failedOutcome is EnrichmentOutcome.DeferredRetry)
        assertEquals(MetadataEnrichmentEntity.LYRICS_FAILED, storedEnrichments[baseSong.remoteId]!!.lyricsStatus)

        // 2. Negative lookup writes empty LyricsCacheEntity row -> LYRICS_NOT_FOUND (not LYRICS_CACHED!).
        val key = lyricsCacheIdentity(baseSong).cacheKey
        coEvery { musicRepository.resolveLyricsForEnrichment(baseSong.remoteId) } answers {
            storedLyrics[key] = LyricsCacheEntity(key, null, null, System.currentTimeMillis())
            null
        }
        val notFoundOutcome = repo.enrichSong(baseSong.remoteId, force = true)
        assertTrue(notFoundOutcome is EnrichmentOutcome.Enriched)
        assertFalse((notFoundOutcome as EnrichmentOutcome.Enriched).lyricsCached)
        assertEquals(MetadataEnrichmentEntity.LYRICS_NOT_FOUND, storedEnrichments[baseSong.remoteId]!!.lyricsStatus)

        // 3. Re-running while negative cache is fresh skips network lookup.
        assertTrue(repo.enrichSong(baseSong.remoteId) is EnrichmentOutcome.Skipped)

        // 4. After 24h TTL expires, the track is eligible again and real lyrics transition to LYRICS_CACHED.
        storedLyrics[key] = LyricsCacheEntity(key, null, null, System.currentTimeMillis() - 90_000_000L)
        coEvery { musicRepository.resolveLyricsForEnrichment(baseSong.remoteId) } answers {
            storedLyrics[key] = LyricsCacheEntity(key, "Hello", "[00:01.00]Hello", System.currentTimeMillis())
            SyncedLyrics(listOf(LyricLine(1_000L, "Hello")))
        }
        val cachedOutcome = repo.enrichSong(baseSong.remoteId)
        assertTrue(cachedOutcome is EnrichmentOutcome.Enriched)
        assertTrue((cachedOutcome as EnrichmentOutcome.Enriched).lyricsCached)
        assertEquals(MetadataEnrichmentEntity.LYRICS_CACHED, storedEnrichments[baseSong.remoteId]!!.lyricsStatus)
    }

    @Test
    fun skippedLowConfidenceIsReconsideredOnlyAfterSourceMetadataChanges() = runTest {
        val song = SongEntity(
            remoteId = "local:lowconf",
            providerId = "local",
            providerRemoteId = "lowconf",
            title = "Ambiguous Song",
            artist = "Unknown Artist",
            album = "Unknown Album",
            albumId = "alc",
            duration = 200_000L,
            uriString = "content://media/lowconf",
            dateAdded = 1L
        )
        storedSongs[song.remoteId] = song
        val key = lyricsCacheIdentity(song).cacheKey
        storedLyrics[key] = LyricsCacheEntity(key, "Lyrics", null, System.currentTimeMillis())

        val rec1 = MusicBrainzRecording(
            id = "rec-a",
            score = 80,
            title = "Ambiguous Song",
            lengthMs = 200_000L,
            artistCredit = listOf(MusicBrainzArtistCredit(name = "Artist A"))
        )
        val rec2 = rec1.copy(
            id = "rec-b",
            artistCredit = listOf(MusicBrainzArtistCredit(name = "Artist B"))
        )
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(rec1, rec2)
        )

        val repo = buildRepository()
        val first = repo.enrichSong(song.remoteId)
        assertTrue(first is EnrichmentOutcome.Skipped)
        assertEquals(MetadataEnrichmentEntity.STATUS_SKIPPED_LOW_CONFIDENCE, storedEnrichments[song.remoteId]!!.status)

        // Unchanged signature skips without hitting MusicBrainz again.
        val second = repo.enrichSong(song.remoteId)
        assertTrue(second is EnrichmentOutcome.Skipped)
        coVerify(exactly = 1) { musicBrainzApi.searchRecordings(any(), any(), any()) }

        // Updating artist changes signature -> re-evaluated and enriched cleanly!
        storedSongs[song.remoteId] = song.copy(artist = "Artist A")
        storedLyrics[lyricsCacheIdentity(storedSongs[song.remoteId]!!).cacheKey] =
            LyricsCacheEntity(lyricsCacheIdentity(storedSongs[song.remoteId]!!).cacheKey, "Lyrics", null, System.currentTimeMillis())
        coEvery { coverArtArchiveApi.getReleaseArtwork(any()) } returns CoverArtArchiveResponse(emptyList())
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                rec1.copy(
                    score = 99,
                    releases = listOf(
                        MusicBrainzRelease(
                            id = "rel-a",
                            title = "Resolved Album",
                            status = "Official",
                            date = "2020-01-01",
                            releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                        )
                    )
                )
            )
        )

        val third = repo.enrichSong(song.remoteId)
        assertTrue(third is EnrichmentOutcome.Enriched)
        assertEquals("Resolved Album", storedSongs[song.remoteId]!!.album)
    }

    @Test
    fun optimisticConcurrencyAndMixedBatchResultsPreserveNewerSyncAndTrackDeferredIds() = runTest {
        val raceSong = SongEntity(
            remoteId = "local:race",
            providerId = "local",
            providerRemoteId = "race",
            title = "Midnight City",
            artist = "M83",
            album = "Unknown Album",
            albumId = "arace",
            duration = 243_000L,
            uriString = "content://media/race",
            dateAdded = 1L
        )
        storedSongs[raceSong.remoteId] = raceSong

        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } coAnswers {
            // Simulate concurrent syncLibrary() writing newer title + artwork during network I/O.
            storedSongs[raceSong.remoteId] = storedSongs[raceSong.remoteId]!!.copy(
                album = "Synced Authoritative Album",
                artworkUri = "https://server.local/synced-cover.jpg"
            )
            MusicBrainzRecordingSearchResponse(
                recordings = listOf(
                    MusicBrainzRecording(
                        id = "mb-race",
                        score = 99,
                        title = "Midnight City",
                        lengthMs = 243_000L,
                        artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                        releases = listOf(
                            MusicBrainzRelease(
                                id = "mb-rel-race",
                                title = "Hurry Up, We're Dreaming",
                                status = "Official",
                                date = "2011-10-18"
                            )
                        )
                    )
                )
            )
        }
        coEvery { coverArtArchiveApi.getReleaseArtwork("mb-rel-race") } returns CoverArtArchiveResponse(
            images = listOf(
                CoverArtImage(
                    front = true,
                    approved = true,
                    thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/mb-rel-race/front-500.jpg")
                )
            )
        )

        val repo = buildRepository()
        val raceOutcome = repo.enrichSong(raceSong.remoteId)
        assertTrue(raceOutcome is EnrichmentOutcome.Enriched)
        // Newer syncLibrary() album & artwork must NOT be overwritten; missing year still filled!
        assertEquals("Synced Authoritative Album", storedSongs[raceSong.remoteId]!!.album)
        assertEquals("https://server.local/synced-cover.jpg", storedSongs[raceSong.remoteId]!!.artworkUri)
        assertEquals(2011, storedSongs[raceSong.remoteId]!!.year)

        // Mixed batch tracks deferred retry IDs and successes independently.
        val okSong = raceSong.copy(
            remoteId = "local:batch_ok",
            providerRemoteId = "batch_ok",
            title = "Batch Success Track",
            artist = "Batch Artist"
        )
        val failingArtistSong = raceSong.copy(
            remoteId = "local:batch_retry",
            providerRemoteId = "batch_retry",
            title = "Batch Retry Track",
            artist = "Transient Failing Artist"
        )
        storedSongs[okSong.remoteId] = okSong
        storedSongs[failingArtistSong.remoteId] = failingArtistSong

        coEvery {
            musicBrainzApi.searchRecordings(match { it.contains("Batch Success Track") }, any(), any())
        } returns MusicBrainzRecordingSearchResponse(
            recordings = listOf(
                MusicBrainzRecording(
                    id = "mb-ok",
                    score = 99,
                    title = "Batch Success Track",
                    lengthMs = 243_000L,
                    artistCredit = listOf(MusicBrainzArtistCredit(name = "Batch Artist")),
                    releases = listOf(MusicBrainzRelease(id = "rel-ok", title = "Album Ok", status = "Official", date = "2011"))
                )
            )
        )
        coEvery { coverArtArchiveApi.getReleaseArtwork("rel-ok") } returns CoverArtArchiveResponse(emptyList())
        coEvery {
            musicBrainzApi.searchRecordings(match { it.contains("Transient Failing Artist") }, any(), any())
        } throws HttpException(
            Response.error<String>(503, "Service Unavailable".toResponseBody("text/plain".toMediaType()))
        )

        val batch = repo.enrichBatch(songIds = listOf(okSong.remoteId, failingArtistSong.remoteId))
        assertEquals(2, batch.processed)
        assertEquals(1, batch.enriched)
        assertEquals(listOf(failingArtistSong.remoteId), batch.deferredRetryIds)
        assertNotEquals(emptyList<String>(), batch.deferredRetryIds)
    }
}
