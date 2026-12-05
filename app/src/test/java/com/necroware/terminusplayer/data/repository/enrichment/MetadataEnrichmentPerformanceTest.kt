package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.data.api.metadata.AcoustIdApiService
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveApiService
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveResponse
import com.necroware.terminusplayer.data.api.metadata.CoverArtImage
import com.necroware.terminusplayer.data.api.metadata.CoverArtThumbnails
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzApiService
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
import com.necroware.terminusplayer.data.model.lyricsCacheIdentity
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.repository.MusicRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Provider

class MetadataEnrichmentPerformanceTest {

    @Test
    fun albumLookupCacheReusesAcrossTracksCoalescesConcurrentRequestsHandlesExpiryAndDoesNotCacheErrors() = runBlocking {
        // 1. Direct cache expiration & failure-exclusion contract
        val cache = AlbumLookupCache(maxEntries = 4, positiveTtlMs = 1_000L, negativeArtTtlMs = 500L)
        val key = AlbumLookupKey.from("HOME", "Odyssey")!!
        val rel = MusicBrainzRelease(id = "rel-odyssey", title = "Odyssey", status = "Official", date = "2014-07-01")
        val art = AssessedArtwork("https://coverartarchive.org/release/rel-odyssey/front-500.jpg", 500, 500, 0.90)
        cache.put(
            key = key,
            releaseCandidates = listOf(rel),
            selectedRelease = rel,
            assessedArtwork = art,
            artworkChecked = true,
            recordings = emptyList(),
            baseConfidence = 0.95,
            matchSource = MetadataEnrichmentEntity.SOURCE_MUSICBRAINZ,
            nowEpochMs = 10_000L
        )
        assertNotNull(cache.getValid(key, 10_500L))
        assertNull(cache.getValid(key, 11_000L)) // Expired cleanly

        // 2. Shared-album single-flight + rate-limit + non-cached transient failure test on Repository
        val songs = ConcurrentHashMap<String, SongEntity>()
        val enrichments = ConcurrentHashMap<String, MetadataEnrichmentEntity>()
        val lyrics = ConcurrentHashMap<String, LyricsCacheEntity>()

        // 10 tracks sharing 2 albums (5 per album), missing year & artwork
        val trackIds = (1..10).map { i ->
            val albumIdx = if (i <= 5) 1 else 2
            val song = SongEntity(
                remoteId = "local:shared_$i",
                providerId = "local",
                providerRemoteId = "shared_$i",
                title = "Midnight Song $i",
                artist = "Artist $albumIdx",
                album = "Album $albumIdx",
                albumId = "alb-$albumIdx",
                duration = 200_000L,
                uriString = "content://media/shared_$i",
                dateAdded = i.toLong()
            )
            songs[song.remoteId] = song
            val lKey = lyricsCacheIdentity(song).cacheKey
            lyrics[lKey] = LyricsCacheEntity(lKey, "Lyric", null, System.currentTimeMillis())
            song.remoteId
        }
        // Transiently failing track on a 3rd album
        val failSong = SongEntity(
            remoteId = "local:fail_alb",
            providerId = "local",
            providerRemoteId = "fail_alb",
            title = "Transient Fail Track",
            artist = "Unstable Artist",
            album = "Unstable Album",
            albumId = "alb-fail",
            duration = 200_000L,
            uriString = "content://media/fail_alb",
            dateAdded = 11L
        )
        songs[failSong.remoteId] = failSong
        val failLyricsKey = lyricsCacheIdentity(failSong).cacheKey
        lyrics[failLyricsKey] = LyricsCacheEntity(failLyricsKey, "Lyric", null, System.currentTimeMillis())

        val mbCallCount = AtomicInteger(0)
        val mbTimestamps = mutableListOf<Long>()
        val caaCallCount = AtomicInteger(0)
        val probeCount = AtomicInteger(0)

        val repo = buildBenchmarkRepo(
            songs = songs,
            enrichments = enrichments,
            lyrics = lyrics,
            onMusicBrainz = { query ->
                mbCallCount.incrementAndGet()
                synchronized(mbTimestamps) { mbTimestamps += System.nanoTime() / 1_000_000L }
                if (query.contains("Unstable Artist")) {
                    throw HttpException(Response.error<String>(503, "Busy".toResponseBody("text/plain".toMediaType())))
                }
                val albumNum = if (query.contains("Album 1")) 1 else 2
                MusicBrainzRecordingSearchResponse(
                    recordings = listOf(
                        MusicBrainzRecording(
                            id = "rec-$albumNum",
                            score = 99,
                            title = if (query.contains("Midnight Song 1")) "Midnight Song 1" else "Midnight Song 6",
                            lengthMs = 200_000L,
                            artistCredit = listOf(MusicBrainzArtistCredit(name = "Artist $albumNum")),
                            releases = listOf(
                                MusicBrainzRelease(
                                    id = "rel-$albumNum",
                                    title = "Album $albumNum",
                                    status = "Official",
                                    date = "2018-01-01",
                                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                                )
                            )
                        )
                    )
                )
            },
            onCoverArt = { mbid ->
                caaCallCount.incrementAndGet()
                CoverArtArchiveResponse(
                    images = listOf(
                        CoverArtImage(
                            front = true,
                            approved = true,
                            thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/$mbid/front-500.jpg")
                        )
                    )
                )
            },
            onProbeImage = {
                probeCount.incrementAndGet()
                ProbedImageMetadata("image/jpeg", 50_000L, 500, 500)
            }
        )

        val result = repo.enrichBatch(songIds = trackIds, limit = 10)
        assertEquals(10, result.enriched)
        assertEquals(0, result.failed)
        // 10 tracks sharing 2 albums => only 2 MusicBrainz calls, 2 CAA calls, 2 image probes!
        assertEquals(2, mbCallCount.get())
        assertEquals(2, caaCallCount.get())
        assertEquals(2, probeCount.get())
        assertEquals(2, repo.albumCacheSize())
        // 1.1s rate limit respected between the 2 MusicBrainz calls
        assertTrue(
            "Expected >=1050ms spacing between MB calls, was ${mbTimestamps[1] - mbTimestamps[0]}ms",
            (mbTimestamps[1] - mbTimestamps[0]) >= 1_050L
        )

        // All 10 tracks received album release year & artwork from the cached album lookup
        trackIds.forEach { id ->
            assertEquals(2018, songs[id]!!.year)
            assertTrue(songs[id]!!.artworkUri!!.startsWith("https://coverartarchive.org/release/rel-"))
        }

        // Transient failure on 3rd album must NOT be cached
        val failOutcome = repo.enrichSong(failSong.remoteId)
        assertTrue(failOutcome is EnrichmentOutcome.DeferredRetry)
        assertEquals(2, repo.albumCacheSize())
    }

    @Test
    fun slowOrFailingLrclibDoesNotBlockMetadataOrArtworkEnrichment() = runBlocking {
        val songs = ConcurrentHashMap<String, SongEntity>()
        val enrichments = ConcurrentHashMap<String, MetadataEnrichmentEntity>()
        val lyrics = ConcurrentHashMap<String, LyricsCacheEntity>()

        val song = SongEntity(
            remoteId = "local:lyr_fail",
            providerId = "local",
            providerRemoteId = "lyr_fail",
            title = "Midnight City",
            artist = "M83",
            album = "Unknown Album",
            albumId = "alb-lf",
            duration = 243_000L,
            uriString = "content://media/lyr_fail",
            dateAdded = 1L
        )
        songs[song.remoteId] = song

        val repo = buildBenchmarkRepo(
            songs = songs,
            enrichments = enrichments,
            lyrics = lyrics,
            onLyrics = {
                delay(50)
                throw IOException("LRCLIB timeout")
            },
            onMusicBrainz = {
                MusicBrainzRecordingSearchResponse(
                    recordings = listOf(
                        MusicBrainzRecording(
                            id = "rec-m83",
                            score = 99,
                            title = "Midnight City",
                            lengthMs = 243_000L,
                            artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                            releases = listOf(
                                MusicBrainzRelease(
                                    id = "rel-hurry",
                                    title = "Hurry Up, We're Dreaming",
                                    status = "Official",
                                    date = "2011-10-18",
                                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                                )
                            )
                        )
                    )
                )
            },
            onCoverArt = {
                CoverArtArchiveResponse(
                    images = listOf(
                        CoverArtImage(
                            front = true,
                            approved = true,
                            thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/rel-hurry/front-500.jpg")
                        )
                    )
                )
            },
            onProbeImage = { ProbedImageMetadata("image/jpeg", 45_000L, 500, 500) }
        )

        val outcome = repo.enrichSong(song.remoteId)
        assertTrue(outcome is EnrichmentOutcome.Enriched)
        assertEquals("Hurry Up, We're Dreaming", songs[song.remoteId]!!.album)
        assertEquals(2011, songs[song.remoteId]!!.year)
        assertEquals("https://coverartarchive.org/release/rel-hurry/front-500.jpg", songs[song.remoteId]!!.artworkUri)
        assertEquals(MetadataEnrichmentEntity.LYRICS_FAILED, enrichments[song.remoteId]!!.lyricsStatus)
    }

    @Test
    fun benchmark5000And20000SongsWithSharedAlbumsAndInterruptedBatches() = runBlocking {
        val result5k = runScaleSimulation(totalSongs = 5_000, tracksPerAlbum = 10, interruptEveryBatches = 17)
        val result20k = runScaleSimulation(totalSongs = 20_000, tracksPerAlbum = 10, interruptEveryBatches = 37)

        println("PERF_5K=$result5k")
        println("PERF_20K=$result20k")

        assertEquals(5_000, result5k.enrichedSongs)
        assertEquals(20_000, result20k.enrichedSongs)
        // Shared albums (10 tracks/album) reduce external calls ~10x, even across mid-album cache resets!
        assertTrue(result5k.musicBrainzCalls <= 500 + result5k.resumedInterruptions)
        assertTrue(result20k.musicBrainzCalls <= 2_000 + result20k.resumedInterruptions)
        assertEquals(result5k.musicBrainzCalls, result5k.caaCalls)
        assertEquals(result20k.musicBrainzCalls, result20k.caaCalls)
        // Bounded AlbumLookupCache never grows past 512 entries even at 20,000 songs / 2,000 albums
        assertTrue(result20k.finalAlbumCacheEntries <= AlbumLookupCache.DEFAULT_MAX_ENTRIES)
        // Zero full-table scans
        assertEquals(0, result5k.fullTableScans)
        assertEquals(0, result20k.fullTableScans)
        // Batch DB queries strictly equal 2 queries per batch (getByIds + getBySongIds);
        // pre-network point reads are eliminated (only the 1 optimistic transaction re-check per commit remains).
        assertEquals(result5k.batchCount * 2, result5k.batchDbQueries)
        assertEquals(result20k.batchCount * 2, result20k.batchDbQueries)
        assertEquals(5_000, result5k.pointReadsDuringBatch)
        assertEquals(20_000, result20k.pointReadsDuringBatch)
        // Interrupted batches resume cleanly without dropping or repeating songs
        assertTrue(result5k.resumedInterruptions > 0)
        assertTrue(result20k.resumedInterruptions > 0)
    }

    private data class ScaleBenchmarkMetrics(
        val totalSongs: Int,
        val enrichedSongs: Int,
        val batchCount: Int,
        val resumedInterruptions: Int,
        val musicBrainzCalls: Int,
        val caaCalls: Int,
        val imageProbes: Int,
        val fullTableScans: Int,
        val batchDbQueries: Int,
        val pointReadsDuringBatch: Int,
        val finalAlbumCacheEntries: Int,
        val elapsedMs: Long,
        val usedMemoryDeltaKb: Long
    )

    private suspend fun runScaleSimulation(
        totalSongs: Int,
        tracksPerAlbum: Int,
        interruptEveryBatches: Int
    ): ScaleBenchmarkMetrics {
        val songs = ConcurrentHashMap<String, SongEntity>(totalSongs)
        val enrichments = ConcurrentHashMap<String, MetadataEnrichmentEntity>(totalSongs)
        val lyrics = ConcurrentHashMap<String, LyricsCacheEntity>(totalSongs)

        val orderedSongs = ArrayList<SongEntity>(totalSongs)
        for (i in 1..totalSongs) {
            val albumIdNum = ((i - 1) / tracksPerAlbum) + 1
            val song = SongEntity(
                remoteId = "local:$i",
                providerId = "local",
                providerRemoteId = "$i",
                title = "Sim Song $i",
                artist = "Scale Artist $albumIdNum",
                album = "Scale Album $albumIdNum",
                albumId = "alb-$albumIdNum",
                duration = 200_000L,
                uriString = "content://media/$i",
                dateAdded = i.toLong()
            )
            songs[song.remoteId] = song
            orderedSongs += song
            val key = lyricsCacheIdentity(song).cacheKey
            lyrics[key] = LyricsCacheEntity(key, "Lyric", null, 1_000L)
        }

        val mbCalls = AtomicInteger(0)
        val caaCalls = AtomicInteger(0)
        val imageProbes = AtomicInteger(0)
        val fullTableScans = AtomicInteger(0)
        val batchDbQueries = AtomicInteger(0)
        val pointReads = AtomicInteger(0)

        // Disable real-time 1.1s sleep in simulation benchmark so 2,000 albums complete in milliseconds
        // while preserving exact call-count, batch prefetch, cache eviction, and continuation behavior.
        val repo = buildBenchmarkRepo(
            songs = songs,
            orderedSongIds = orderedSongs.map { it.remoteId },
            enrichments = enrichments,
            lyrics = lyrics,
            simulateNoRateLimitDelay = true,
            onFullScan = { fullTableScans.incrementAndGet() },
            onBatchRead = { batchDbQueries.incrementAndGet() },
            onPointRead = { pointReads.incrementAndGet() },
            onMusicBrainz = { query ->
                mbCalls.incrementAndGet()
                val num = Regex("""Scale Album (\d+)""").find(query)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                MusicBrainzRecordingSearchResponse(
                    recordings = listOf(
                        MusicBrainzRecording(
                            id = "rec-scale-$num",
                            score = 98,
                            title = "Sim Song ${(num - 1) * tracksPerAlbum + 1}",
                            lengthMs = 200_000L,
                            artistCredit = listOf(MusicBrainzArtistCredit(name = "Scale Artist $num")),
                            releases = listOf(
                                MusicBrainzRelease(
                                    id = "rel-scale-$num",
                                    title = "Scale Album $num",
                                    status = "Official",
                                    date = "2020-01-01",
                                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                                )
                            )
                        )
                    )
                )
            },
            onCoverArt = { mbid ->
                caaCalls.incrementAndGet()
                CoverArtArchiveResponse(
                    images = listOf(
                        CoverArtImage(
                            front = true,
                            approved = true,
                            thumbnails = CoverArtThumbnails(size500 = "https://coverartarchive.org/release/$mbid/front-500.jpg")
                        )
                    )
                )
            },
            onProbeImage = {
                imageProbes.incrementAndGet()
                ProbedImageMetadata("image/jpeg", 40_000L, 500, 500)
            }
        )

        val runtime = Runtime.getRuntime()
        System.gc()
        val memBefore = runtime.totalMemory() - runtime.freeMemory()
        val startNs = System.nanoTime()

        val batchSize = 25
        var batches = 0
        var interruptions = 0
        var totalEnriched = 0
        while (true) {
            val res = repo.enrichBatch(songIds = null, limit = batchSize)
            if (res.processed == 0) break
            totalEnriched += res.enriched
            batches++
            if (batches % interruptEveryBatches == 0) {
                interruptions++
                // Simulate process death / worker interruption: in-memory album cache is lost
                // and must resume safely from durable Room enrichment state.
                repo.clearAlbumCache()
            }
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        System.gc()
        val memAfter = runtime.totalMemory() - runtime.freeMemory()

        return ScaleBenchmarkMetrics(
            totalSongs = totalSongs,
            enrichedSongs = totalEnriched,
            batchCount = batches,
            resumedInterruptions = interruptions,
            musicBrainzCalls = mbCalls.get(),
            caaCalls = caaCalls.get(),
            imageProbes = imageProbes.get(),
            fullTableScans = fullTableScans.get(),
            batchDbQueries = batchDbQueries.get(),
            pointReadsDuringBatch = pointReads.get(),
            finalAlbumCacheEntries = repo.albumCacheSize(),
            elapsedMs = elapsedMs,
            usedMemoryDeltaKb = (memAfter - memBefore) / 1024L
        )
    }

    private fun buildBenchmarkRepo(
        songs: ConcurrentHashMap<String, SongEntity>,
        enrichments: ConcurrentHashMap<String, MetadataEnrichmentEntity>,
        lyrics: ConcurrentHashMap<String, LyricsCacheEntity>,
        orderedSongIds: List<String>? = null,
        simulateNoRateLimitDelay: Boolean = false,
        onFullScan: () -> Unit = {},
        onBatchRead: () -> Unit = {},
        onPointRead: () -> Unit = {},
        onLyrics: suspend (String) -> LyricsCacheEntity? = { null },
        onMusicBrainz: suspend (String) -> MusicBrainzRecordingSearchResponse,
        onCoverArt: suspend (String) -> CoverArtArchiveResponse,
        onProbeImage: suspend (String) -> ProbedImageMetadata?
    ): MetadataEnrichmentRepository {
        val songDao = mockk<SongDao>(relaxed = true)
        val enrichmentDao = mockk<MetadataEnrichmentDao>(relaxed = true)
        val lyricsCacheDao = mockk<LyricsCacheDao>(relaxed = true)
        val musicBrainzApi = mockk<MusicBrainzApiService>()
        val coverArtArchiveApi = mockk<CoverArtArchiveApiService>()
        val acoustIdApi = mockk<AcoustIdApiService>(relaxed = true)
        val musicRepository = mockk<MusicRepository>()
        val networkState = mockk<SystemNetworkState> { every { isOnline } returns MutableStateFlow(true) }

        coEvery { songDao.getAllSongs() } answers {
            onFullScan()
            songs.values.toList()
        }
        coEvery { enrichmentDao.getAll() } answers {
            onFullScan()
            enrichments.values.toList()
        }
        coEvery { songDao.getById(any()) } answers {
            onPointRead()
            songs[firstArg()]
        }
        coEvery { songDao.getByIds(any()) } answers {
            onBatchRead()
            firstArg<List<String>>().mapNotNull { songs[it] }
        }
        coEvery { enrichmentDao.get(any()) } answers { enrichments[firstArg()] }
        coEvery { enrichmentDao.getBySongIds(any()) } answers {
            onBatchRead()
            firstArg<List<String>>().mapNotNull { enrichments[it] }
        }
        coEvery { enrichmentDao.findCandidateSongIds(any(), any(), any(), any()) } answers {
            val limit = firstArg<Int>()
            val sourceIds = orderedSongIds?.asSequence() ?: songs.keys.asSequence()
            sourceIds
                .filter { id ->
                    val e = enrichments[id]
                    e == null || e.status == MetadataEnrichmentEntity.STATUS_PENDING
                }
                .take(limit)
                .toList()
        }
        coEvery { songDao.applyEnrichedMetadata(any(), any(), any(), any(), any(), any()) } answers {
            val id = arg<String>(0)
            val prev = songs[id] ?: return@answers 0
            songs[id] = prev.copy(
                title = arg(1),
                artist = arg(2),
                album = arg(3),
                year = arg(4),
                artworkUri = arg(5)
            )
            1
        }
        coEvery { enrichmentDao.upsert(any()) } answers {
            val entity = firstArg<MetadataEnrichmentEntity>()
            enrichments[entity.songId] = entity
        }
        coEvery { lyricsCacheDao.get(any()) } answers { lyrics[firstArg()] }
        coEvery { musicRepository.resolveLyricsForEnrichment(any()) } coAnswers {
            onLyrics(firstArg())
            null
        }
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } coAnswers {
            onMusicBrainz(firstArg())
        }
        coEvery { coverArtArchiveApi.getReleaseArtwork(any()) } coAnswers {
            onCoverArt(firstArg())
        }

        val repo = if (simulateNoRateLimitDelay) {
            object : MetadataEnrichmentRepository(
                songDao = songDao,
                enrichmentDao = enrichmentDao,
                lyricsCacheDao = lyricsCacheDao,
                musicBrainzApi = musicBrainzApi,
                coverArtArchiveApi = coverArtArchiveApi,
                acoustIdApi = acoustIdApi,
                audioFingerprintProvider = NoOpAudioFingerprintProvider(),
                acoustIdConfig = AcoustIdConfig(),
                artworkQualityAssessor = ArtworkQualityAssessor(object : RemoteImageInspector {
                    override suspend fun inspect(url: String): ProbedImageMetadata? = onProbeImage(url)
                }),
                localArtworkInspector = object : LocalArtworkInspector {
                    override fun inspectLocalArtwork(uriString: String) = LocalArtworkDimensions(exists = false)
                },
                transactionRunner = object : EnrichmentTransactionRunner {
                    override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
                },
                musicRepositoryProvider = Provider { musicRepository },
                systemNetworkState = networkState
            ) {
                override suspend fun <T> withMusicBrainzRateLimit(block: suspend () -> T): T = block()
            }
        } else {
            MetadataEnrichmentRepository(
                songDao = songDao,
                enrichmentDao = enrichmentDao,
                lyricsCacheDao = lyricsCacheDao,
                musicBrainzApi = musicBrainzApi,
                coverArtArchiveApi = coverArtArchiveApi,
                acoustIdApi = acoustIdApi,
                audioFingerprintProvider = NoOpAudioFingerprintProvider(),
                acoustIdConfig = AcoustIdConfig(),
                artworkQualityAssessor = ArtworkQualityAssessor(object : RemoteImageInspector {
                    override suspend fun inspect(url: String): ProbedImageMetadata? = onProbeImage(url)
                }),
                localArtworkInspector = object : LocalArtworkInspector {
                    override fun inspectLocalArtwork(uriString: String) = LocalArtworkDimensions(exists = false)
                },
                transactionRunner = object : EnrichmentTransactionRunner {
                    override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
                },
                musicRepositoryProvider = Provider { musicRepository },
                systemNetworkState = networkState
            )
        }
        return repo
    }
}
