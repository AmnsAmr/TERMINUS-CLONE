package com.necroware.terminusplayer.data.provider

import androidx.room.withTransaction
import com.necroware.terminusplayer.data.api.subsonic.SubsonicApiService
import com.necroware.terminusplayer.data.api.subsonic.model.SearchResult3
import com.necroware.terminusplayer.data.api.subsonic.model.SongItem
import com.necroware.terminusplayer.data.api.subsonic.model.SubsonicError
import com.necroware.terminusplayer.data.api.subsonic.model.SubsonicResponse
import com.necroware.terminusplayer.data.api.subsonic.model.SubsonicResponseData
import com.necroware.terminusplayer.data.database.TerminusDatabase
import com.necroware.terminusplayer.data.database.dao.LikedSongDao
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.prefs.UserPreferences
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.AudioTagWriter
import com.necroware.terminusplayer.data.repository.EmbeddedLyricsReader
import com.necroware.terminusplayer.data.repository.LrclibLyricsRepository
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.sync.MetadataEnrichmentScheduler
import com.squareup.moshi.Moshi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class NavidromePaginationSyncTest {

    private lateinit var apiService: SubsonicApiService
    private lateinit var prefsRepo: UserPreferencesRepository

    @Before
    fun setUp() {
        apiService = mockk()
        prefsRepo = mockk(relaxed = true)
        every { prefsRepo.preferences } returns MutableStateFlow(
            UserPreferences(
                serverUrl = "https://music.example.com",
                username = "alice",
                password = "secret"
            )
        )
    }

    @After
    fun tearDown() {
        unmockkStatic("androidx.room.RoomDatabaseKt")
    }

    private fun songItem(idx: Int): SongItem = SongItem(
        id = "nav-$idx",
        title = "Track $idx",
        album = "Album ${idx / 10}",
        artist = "Artist ${idx % 20}",
        track = (idx % 12) + 1,
        year = 2020,
        genre = "Electronic",
        duration = 180,
        size = 5_000_000L,
        path = "/music/Track_$idx.flac",
        albumId = "alb-${idx / 10}"
    )

    private fun okSearchResponse(items: List<SongItem>): SubsonicResponse = SubsonicResponse(
        response = SubsonicResponseData(
            status = "ok",
            version = "1.16.1",
            searchResult3 = SearchResult3(song = items)
        )
    )

    private fun buildProvider(pageSize: Int = NavidromeProvider.DEFAULT_SYNC_PAGE_SIZE): NavidromeProvider =
        NavidromeProvider(
            apiService = apiService,
            prefsRepo = prefsRepo,
            okHttpClient = OkHttpClient(),
            moshi = Moshi.Builder().build(),
            syncPageSize = pageSize
        )

    private fun buildMusicRepoWithStore(
        navidromeProvider: NavidromeProvider,
        storedSongs: LinkedHashMap<String, SongEntity>
    ): MusicRepository {
        mockkStatic("androidx.room.RoomDatabaseKt")
        val database = mockk<TerminusDatabase>(relaxed = true)
        coEvery { database.withTransaction(any<suspend () -> Any?>()) } coAnswers {
            val block = arg<suspend () -> Any?>(1)
            block.invoke()
        }

        val songDao = mockk<SongDao>(relaxed = true)
        coEvery { songDao.getAllSongs() } answers { storedSongs.values.toList() }
        coEvery { songDao.getByIds(any()) } answers {
            val ids = firstArg<List<String>>()
            ids.mapNotNull { storedSongs[it] }
        }
        coEvery { songDao.upsertAll(any()) } answers {
            firstArg<List<SongEntity>>().forEach { storedSongs[it.remoteId] = it }
            Unit
        }
        coEvery { songDao.deleteByIds(any()) } answers {
            firstArg<List<String>>().forEach { storedSongs.remove(it) }
            Unit
        }

        val likedSongDao = mockk<LikedSongDao>(relaxed = true)

        coEvery { apiService.getStarred2(any(), any(), any(), any(), any(), any()) } returns SubsonicResponse(
            response = SubsonicResponseData(status = "ok", version = "1.16.1")
        )
        coEvery { apiService.getPlaylists(any(), any(), any(), any(), any(), any()) } returns SubsonicResponse(
            response = SubsonicResponseData(status = "ok", version = "1.16.1")
        )

        return MusicRepository(
            context = mockk(relaxed = true),
            songDao = songDao,
            likedSongDao = likedSongDao,
            playEventDao = mockk(relaxed = true),
            playlistDao = mockk(relaxed = true),
            database = database,
            providers = mapOf("navidrome" to navidromeProvider),
            subsonicApi = apiService,
            okHttpClient = OkHttpClient(),
            preferencesRepository = prefsRepo,
            lrclibLyricsRepository = mockk<LrclibLyricsRepository>(relaxed = true),
            embeddedLyricsReader = mockk<EmbeddedLyricsReader>(relaxed = true),
            uploadQueueDao = mockk(relaxed = true),
            audioTagWriter = mockk<AudioTagWriter>(relaxed = true),
            metadataEnrichmentDao = mockk<MetadataEnrichmentDao>(relaxed = true),
            metadataEnrichmentScheduler = mockk<MetadataEnrichmentScheduler>(relaxed = true)
        )
    }

    @Test
    fun syncsCatalogUnderTenThousandWithPartialFinalPage() = runTest {
        val allItems = (1..235).map(::songItem)
        val requestedOffsets = mutableListOf<Int>()
        coEvery { apiService.search("", 100, "alice", any(), any(), any(), any(), any(), any()) } answers {
            val offset = arg<Int>(8)
            requestedOffsets += offset
            val slice = if (offset < allItems.size) allItems.subList(offset, minOf(offset + 100, allItems.size)) else emptyList()
            okSearchResponse(slice)
        }

        val synced = buildProvider(pageSize = 100).syncLibrary()
        assertEquals(235, synced.size)
        assertEquals(listOf(0, 100, 200), requestedOffsets)
    }

    @Test
    fun syncsLibraryExceedingTenThousandTracksAcrossPagesWithExactEmptyFinalPage() = runTest {
        val totalTracks = 12_500 // Exact multiple of default 500 -> exercises 25 full pages + empty page at 12,500
        val allItems = (1..totalTracks).map(::songItem)
        val requestedOffsets = mutableListOf<Int>()
        coEvery { apiService.search("", 500, "alice", any(), any(), any(), any(), any(), any()) } answers {
            val offset = arg<Int>(8)
            requestedOffsets += offset
            val slice = if (offset < allItems.size) allItems.subList(offset, minOf(offset + 500, allItems.size)) else emptyList()
            okSearchResponse(slice)
        }

        val provider = buildProvider(pageSize = 500)
        val synced = provider.syncLibrary()

        assertEquals(12_500, synced.size)
        assertEquals((0..12_500 step 500).toList(), requestedOffsets)
        assertEquals("nav-12500", synced.last().remoteId)
    }

    @Test
    fun endToEndReconciliationPreservesNavidromeTracksBeyondTenThousandLimit() = runTest {
        val totalTracks = 11_250
        val allItems = (1..totalTracks).map(::songItem)
        val storedSongs = LinkedHashMap<String, SongEntity>()
        // Pre-populate tracks past 10,000 in local DB so we verify they are NEVER deleted on sync.
        (1..totalTracks).forEach { idx ->
            val entity = SongEntity(
                remoteId = "navidrome:nav-$idx",
                providerId = "navidrome",
                providerRemoteId = "nav-$idx",
                title = "Track $idx",
                artist = "Artist ${idx % 20}",
                album = "Album ${idx / 10}",
                albumId = "alb-${idx / 10}",
                duration = 180_000L,
                uriString = "terminus://nav-$idx",
                dateAdded = 100L,
                trackNumber = (idx % 12) + 1,
                year = 2020,
                folderPath = "/music/Track_$idx.flac",
                sizeBytes = 5_000_000L,
                genre = "Electronic"
            )
            storedSongs[entity.remoteId] = entity
        }

        coEvery { apiService.search("", 500, "alice", any(), any(), any(), any(), any(), any()) } answers {
            val offset = arg<Int>(8)
            val slice = if (offset < allItems.size) allItems.subList(offset, minOf(offset + 500, allItems.size)) else emptyList()
            okSearchResponse(slice)
        }

        val repo = buildMusicRepoWithStore(buildProvider(pageSize = 500), storedSongs)
        val result = repo.syncLibrary()

        assertTrue("navidrome" in result.successfulProviders)
        assertTrue(result.failedProviders.isEmpty())
        assertEquals(11_250, storedSongs.size)
        assertTrue("navidrome:nav-10001" in storedSongs)
        assertTrue("navidrome:nav-11250" in storedSongs)
    }

    @Test
    fun deduplicatesOverlappingPagesAndStopsSafelyWhenServerIgnoresOffset() = runTest {
        coEvery { apiService.search("", 3, "alice", any(), any(), any(), any(), any(), 0) } returns okSearchResponse(
            listOf(songItem(1), songItem(2), songItem(3))
        )
        coEvery { apiService.search("", 3, "alice", any(), any(), any(), any(), any(), 3) } returns okSearchResponse(
            listOf(songItem(3), songItem(4)) // Duplicate nav-3 + partial final page
        )

        val deduped = buildProvider(pageSize = 3).syncLibrary()
        assertEquals(listOf("nav-1", "nav-2", "nav-3", "nav-4"), deduped.map { it.remoteId })

        // Misbehaving server repeating exact page despite offset change must break cleanly after 2 additional calls.
        val repeats = okSearchResponse(listOf(songItem(1), songItem(2), songItem(3)))
        coEvery { apiService.search("", 3, "alice", any(), any(), any(), any(), any(), any()) } returns repeats
        val stuckResult = buildProvider(pageSize = 3).syncLibrary()
        assertEquals(listOf("nav-1", "nav-2", "nav-3"), stuckResult.map { it.remoteId })
        coVerify(exactly = 4) { apiService.search("", 3, "alice", any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun midPaginationNetworkFailurePreservesExistingCatalogWithoutDeletingTracks() = runTest {
        val storedSongs = LinkedHashMap<String, SongEntity>()
        (1..6).forEach { idx ->
            val entity = SongEntity(
                remoteId = "navidrome:nav-$idx",
                providerId = "navidrome",
                providerRemoteId = "nav-$idx",
                title = "Track $idx",
                artist = "Artist",
                album = "Album",
                albumId = "alb-1",
                duration = 180_000L,
                uriString = "terminus://nav-$idx",
                dateAdded = 1L
            )
            storedSongs[entity.remoteId] = entity
        }

        coEvery { apiService.search("", 3, "alice", any(), any(), any(), any(), any(), 0) } returns okSearchResponse(
            listOf(songItem(1), songItem(2), songItem(3))
        )
        coEvery { apiService.search("", 3, "alice", any(), any(), any(), any(), any(), 3) } throws IOException("Connection reset")

        val repo = buildMusicRepoWithStore(buildProvider(pageSize = 3), storedSongs)
        val result = repo.syncLibrary()

        assertTrue("navidrome" in result.failedProviders)
        assertEquals(6, storedSongs.size)

        // Subsonic API error on page 2 must also fail atomically.
        coEvery { apiService.search("", 3, "alice", any(), any(), any(), any(), any(), 3) } returns SubsonicResponse(
            response = SubsonicResponseData(
                status = "failed",
                version = "1.16.1",
                error = SubsonicError(code = 0, message = "Temporary failure")
            )
        )
        val apiFailResult = repo.syncLibrary()
        assertTrue("navidrome" in apiFailResult.failedProviders)
        assertEquals(6, storedSongs.size)
    }

    @Test
    fun coroutineCancellationMidPaginationThrowsImmediatelyWithoutPartialResult() = runTest {
        coEvery { apiService.search("", 2, "alice", any(), any(), any(), any(), any(), 0) } returns okSearchResponse(
            listOf(songItem(1), songItem(2))
        )
        coEvery { apiService.search("", 2, "alice", any(), any(), any(), any(), any(), 2) } coAnswers {
            throw CancellationException("Sync cancelled by caller")
        }

        val deferred = async {
            buildProvider(pageSize = 2).syncLibrary()
        }
        val thrown = runCatching { deferred.await() }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
    }
}
