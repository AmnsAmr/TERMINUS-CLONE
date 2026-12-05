package com.necroware.terminusplayer.data.repository.enrichment

import android.content.Context
import androidx.room.Room
import androidx.work.WorkManager
import com.necroware.terminusplayer.data.api.lyrics.LrclibApiService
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
import com.necroware.terminusplayer.data.api.subsonic.SubsonicApiService
import com.necroware.terminusplayer.data.database.TerminusDatabase
import com.necroware.terminusplayer.data.database.dao.LikedSongDao
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.PlayEventDao
import com.necroware.terminusplayer.data.database.dao.PlaylistDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.dao.UploadQueueDao
import com.necroware.terminusplayer.data.database.entity.LyricsCacheEntity
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.model.LyricLine
import com.necroware.terminusplayer.data.model.SyncedLyrics
import com.necroware.terminusplayer.data.model.lyricsCacheIdentity
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.prefs.UserPreferences
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.AudioTagWriter
import com.necroware.terminusplayer.data.repository.EmbeddedLyricsReader
import com.necroware.terminusplayer.data.repository.LrclibLyricsRepository
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.sync.MetadataEnrichmentScheduler
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.inject.Provider

class MetadataEnrichmentLiveIntegrationTest {

    @Test
    fun librarySongsAlbumsAndArtistFlowsEmitLiveEnrichedMetadataAndArtwork() = runTest {
        val songFlow = MutableStateFlow(
            listOf(
                SongEntity(
                    remoteId = "local:10",
                    providerId = "local",
                    providerRemoteId = "10",
                    title = "Midnight City",
                    artist = "M83",
                    album = "Unknown Album",
                    albumId = "alb-unknown",
                    duration = 243_000L,
                    uriString = "content://media/10",
                    dateAdded = 1L,
                    artworkUri = null
                )
            )
        )
        val songDao = mockk<SongDao>(relaxed = true)
        every { songDao.observeAllSongs() } returns songFlow
        every { songDao.observeById("local:10") } answers {
            MutableStateFlow(songFlow.value.firstOrNull { it.remoteId == "local:10" })
        }
        every { songDao.observeSongsByAlbumTitle("Hurry Up, We're Dreaming") } answers {
            MutableStateFlow(songFlow.value.filter { it.album == "Hurry Up, We're Dreaming" })
        }
        every { songDao.observeSongsByArtist("M83") } answers {
            MutableStateFlow(songFlow.value.filter { it.artist == "M83" })
        }
        every { songDao.observeByIds(listOf("local:10")) } returns songFlow

        val likedSongDao = mockk<LikedSongDao>(relaxed = true)
        every { likedSongDao.observeLikedIds() } returns MutableStateFlow(emptyList())

        val repo = buildMusicRepository(songDao = songDao, likedSongDao = likedSongDao)

        // Initial snapshot while browsing library
        assertEquals("Unknown Album", repo.observeAllSongs().first().single().album)
        assertNull(repo.observeAllSongs().first().single().artworkUri)
        assertEquals("content://media/10", repo.observeAllAlbums().first().single().representativeUriString)

        // Background enrichment commits updated album, year, and CAA artwork URL
        val enrichedArt = "https://coverartarchive.org/release/rel-hurry/front-500.jpg"
        songFlow.value = listOf(
            songFlow.value.single().copy(
                album = "Hurry Up, We're Dreaming",
                year = 2011,
                artworkUri = enrichedArt
            )
        )

        assertEquals("Hurry Up, We're Dreaming", repo.observeAllSongs().first().single().album)
        assertEquals(enrichedArt, repo.observeAllAlbums().first().single().representativeUriString)
        assertEquals(enrichedArt, repo.observeSongsByIds(listOf("local:10")).first().getValue("local:10").artworkUri)
        assertEquals("Hurry Up, We're Dreaming", repo.observeSongsForArtist("M83").first().single().album)
    }

    @Test
    fun observeLyricsReactsToBackgroundCacheWritesWithoutChangingTracks() = runTest {
        val song = SongEntity(
            remoteId = "local:20",
            providerId = "local",
            providerRemoteId = "20",
            title = "Resonance",
            artist = "HOME",
            album = "Odyssey",
            albumId = "alb-20",
            duration = 212_000L,
            uriString = "content://media/20",
            dateAdded = 1L
        )
        val songFlow = MutableStateFlow<SongEntity?>(song)
        val cacheMap = MutableStateFlow<Map<String, LyricsCacheEntity>>(emptyMap())
        val identity = lyricsCacheIdentity(song)

        val songDao = mockk<SongDao>(relaxed = true)
        every { songDao.observeById(song.remoteId) } returns songFlow
        coEvery { songDao.getById(song.remoteId) } returns song

        val lyricsCacheDao = mockk<LyricsCacheDao>(relaxed = true)
        coEvery { lyricsCacheDao.get(any()) } answers { cacheMap.value[firstArg()] }
        every { lyricsCacheDao.observe(identity.cacheKey) } returns
            kotlinx.coroutines.flow.flow {
                cacheMap.collect { emit(it[identity.cacheKey]) }
            }
        coEvery { lyricsCacheDao.put(any()) } answers {
            val entry = firstArg<LyricsCacheEntity>()
            cacheMap.value = cacheMap.value + (entry.cacheKey to entry)
        }
        coEvery { lyricsCacheDao.putLocalOnly(any(), any()) } answers {
            val entry = firstArg<LyricsCacheEntity>()
            cacheMap.value = cacheMap.value + (entry.cacheKey to entry)
        }

        val context = mockk<Context>(relaxed = true)
        val lrclibRepo = LrclibLyricsRepository(
            api = mockk(relaxed = true),
            cacheDao = lyricsCacheDao,
            moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build(),
            context = context
        )
        val embeddedReader = mockk<EmbeddedLyricsReader>(relaxed = true)
        coEvery { embeddedReader.read(any(), any(), any()) } returns null

        val repo = buildMusicRepository(
            songDao = songDao,
            lrclibLyricsRepository = lrclibRepo,
            embeddedLyricsReader = embeddedReader
        )

        val emissions = mutableListOf<SyncedLyrics?>()
        val collectorJob = backgroundScope.launch {
            repo.observeLyrics(song.remoteId).collect { emissions += it }
        }

        // Wait for initial null emission while lyrics aren't cached yet
        repo.observeLyrics(song.remoteId).first()

        // Background enrichment resolves and saves synced lyrics for the active song
        val enrichedLyrics = SyncedLyrics(
            listOf(
                LyricLine(startMs = 45_000L, text = "First line at 45s"),
                LyricLine(startMs = 60_000L, text = "Second line at 60s")
            )
        )
        lrclibRepo.save(identity, enrichedLyrics)

        val observed = repo.observeLyrics(song.remoteId).filterNotNull().first()
        assertEquals(2, observed.lines.size)
        assertEquals(45_000L, observed.lines[0].startMs)
        assertEquals("First line at 45s", observed.lines[0].text)
        collectorJob.cancel()
    }

    @Test
    fun enrichmentVisibilityDistinguishesActiveCompletedUnavailableAndUncheckedStates() {
        val unchecked = resolveTrackEnrichmentUiState(entity = null, isActivelyRunning = false, hasDisplayableLyrics = false)
        assertEquals(MetadataEnrichmentStage.UNCHECKED, unchecked.metadataStage)
        assertEquals(LyricsEnrichmentStage.UNCHECKED, unchecked.lyricsStage)
        assertEquals("METADATA NOT CHECKED", unchecked.nowPlayingStatusText())
        assertEquals("> LYRICS · NOT YET CHECKED", unchecked.lyricsPlaceholderText())

        val enriching = resolveTrackEnrichmentUiState(entity = null, isActivelyRunning = true, hasDisplayableLyrics = false)
        assertEquals(MetadataEnrichmentStage.ENRICHING, enriching.metadataStage)
        assertEquals(LyricsEnrichmentStage.CHECKING, enriching.lyricsStage)
        assertEquals("ENRICHING METADATA…", enriching.nowPlayingStatusText())
        assertEquals("> LYRICS · CHECKING…", enriching.lyricsPlaceholderText())

        val completed = resolveTrackEnrichmentUiState(
            entity = MetadataEnrichmentEntity(
                songId = "local:1",
                status = MetadataEnrichmentEntity.STATUS_ENRICHED,
                lyricsStatus = MetadataEnrichmentEntity.LYRICS_CACHED
            ),
            isActivelyRunning = false,
            hasDisplayableLyrics = true
        )
        assertEquals(MetadataEnrichmentStage.COMPLETED, completed.metadataStage)
        assertEquals(LyricsEnrichmentStage.AVAILABLE, completed.lyricsStage)
        assertEquals("METADATA ENRICHED", completed.nowPlayingStatusText())

        val unavailable = resolveTrackEnrichmentUiState(
            entity = MetadataEnrichmentEntity(
                songId = "local:2",
                status = MetadataEnrichmentEntity.STATUS_NOT_FOUND,
                lyricsStatus = MetadataEnrichmentEntity.LYRICS_NOT_FOUND
            ),
            isActivelyRunning = false,
            hasDisplayableLyrics = false
        )
        assertEquals(MetadataEnrichmentStage.UNAVAILABLE, unavailable.metadataStage)
        assertEquals(LyricsEnrichmentStage.UNAVAILABLE, unavailable.lyricsStage)
        assertEquals("METADATA UNAVAILABLE", unavailable.nowPlayingStatusText())
        assertEquals("> LYRICS · UNAVAILABLE", unavailable.lyricsPlaceholderText())
    }

    @Test
    fun enrichmentTracksActiveIdsAndEmitsTargetedArtworkInvalidations() = runTest {
        val song = SongEntity(
            remoteId = "local:30",
            providerId = "local",
            providerRemoteId = "30",
            title = "Midnight City",
            artist = "M83",
            album = "Unknown Album",
            albumId = "alb-30",
            duration = 243_000L,
            uriString = "content://media/30",
            dateAdded = 1L,
            artworkUri = null
        )
        val songDao = mockk<SongDao>(relaxed = true)
        coEvery { songDao.getById(song.remoteId) } returns song
        val enrichmentDao = mockk<MetadataEnrichmentDao>(relaxed = true)
        coEvery { enrichmentDao.get(song.remoteId) } returns null
        val lyricsCacheDao = mockk<LyricsCacheDao>(relaxed = true)
        coEvery { lyricsCacheDao.get(any()) } returns LyricsCacheEntity("k", "Line", null, System.currentTimeMillis())

        val searchStarted = CompletableDeferred<Unit>()
        val releaseSearch = CompletableDeferred<Unit>()
        val musicBrainzApi = mockk<MusicBrainzApiService>()
        coEvery { musicBrainzApi.searchRecordings(any(), any(), any()) } coAnswers {
            searchStarted.complete(Unit)
            releaseSearch.await()
            MusicBrainzRecordingSearchResponse(
                recordings = listOf(
                    MusicBrainzRecording(
                        id = "mb-30",
                        score = 99,
                        title = "Midnight City",
                        lengthMs = 243_000L,
                        artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
                        releases = listOf(
                            MusicBrainzRelease(
                                id = "rel-30",
                                title = "Hurry Up, We're Dreaming",
                                status = "Official",
                                date = "2011-10-18",
                                releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                            )
                        )
                    )
                )
            )
        }
        val coverArtArchiveApi = mockk<CoverArtArchiveApiService>()
        val newArtUrl = "https://coverartarchive.org/release/rel-30/front-500.jpg"
        coEvery { coverArtArchiveApi.getReleaseArtwork("rel-30") } returns CoverArtArchiveResponse(
            images = listOf(
                CoverArtImage(
                    front = true,
                    approved = true,
                    thumbnails = CoverArtThumbnails(size500 = newArtUrl)
                )
            )
        )
        val networkState = mockk<SystemNetworkState> { every { isOnline } returns MutableStateFlow(true) }

        val repo = MetadataEnrichmentRepository(
            songDao = songDao,
            enrichmentDao = enrichmentDao,
            lyricsCacheDao = lyricsCacheDao,
            musicBrainzApi = musicBrainzApi,
            coverArtArchiveApi = coverArtArchiveApi,
            acoustIdApi = mockk(relaxed = true),
            audioFingerprintProvider = NoOpAudioFingerprintProvider(),
            acoustIdConfig = AcoustIdConfig(),
            artworkQualityAssessor = ArtworkQualityAssessor(object : RemoteImageInspector {
                override suspend fun inspect(url: String) = ProbedImageMetadata("image/jpeg", 50_000L, 500, 500)
            }),
            localArtworkInspector = object : LocalArtworkInspector {
                override fun inspectLocalArtwork(uriString: String) = LocalArtworkDimensions(exists = false)
            },
            transactionRunner = object : EnrichmentTransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
            },
            musicRepositoryProvider = Provider { mockk(relaxed = true) },
            systemNetworkState = networkState
        )

        val invalidatedEvents = mutableListOf<Set<String>>()
        val invJob = backgroundScope.launch {
            ArtworkInvalidationBus.invalidatedKeys.collect { invalidatedEvents += it }
        }
        // Yield so collector is active before emission
        kotlinx.coroutines.yield()

        val enrichJob = backgroundScope.launch {
            repo.enrichSong(song.remoteId)
        }
        searchStarted.await()
        assertTrue(song.remoteId in repo.activeSongIds.value)

        releaseSearch.complete(Unit)
        enrichJob.join()
        kotlinx.coroutines.yield()

        assertFalse(song.remoteId in repo.activeSongIds.value)
        assertTrue(invalidatedEvents.any { keys -> newArtUrl in keys && "content://media/30" in keys })
        invJob.cancel()
    }

    private fun buildMusicRepository(
        songDao: SongDao = mockk(relaxed = true),
        likedSongDao: LikedSongDao = mockk(relaxed = true),
        lrclibLyricsRepository: LrclibLyricsRepository = mockk(relaxed = true),
        embeddedLyricsReader: EmbeddedLyricsReader = mockk(relaxed = true)
    ): MusicRepository {
        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefsRepo.preferences } returns MutableStateFlow(UserPreferences())
        return MusicRepository(
            context = mockk(relaxed = true),
            songDao = songDao,
            likedSongDao = likedSongDao,
            playEventDao = mockk(relaxed = true),
            playlistDao = mockk(relaxed = true),
            database = mockk<TerminusDatabase>(relaxed = true),
            providers = emptyMap(),
            subsonicApi = mockk<SubsonicApiService>(relaxed = true),
            okHttpClient = OkHttpClient(),
            preferencesRepository = prefsRepo,
            lrclibLyricsRepository = lrclibLyricsRepository,
            embeddedLyricsReader = embeddedLyricsReader,
            uploadQueueDao = mockk(relaxed = true),
            audioTagWriter = mockk<AudioTagWriter>(relaxed = true),
            metadataEnrichmentDao = mockk(relaxed = true),
            metadataEnrichmentScheduler = mockk<MetadataEnrichmentScheduler>(relaxed = true)
        )
    }
}
