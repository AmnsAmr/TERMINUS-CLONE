package com.necroware.terminusplayer.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.necroware.terminusplayer.data.api.lyrics.LrclibApiService
import com.necroware.terminusplayer.data.api.subsonic.SubsonicApiService
import com.necroware.terminusplayer.data.database.TerminusDatabase
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.entity.LyricsCacheEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.model.LyricLine
import com.necroware.terminusplayer.data.model.LyricsSyncQuality
import com.necroware.terminusplayer.data.model.SyncedLyrics
import com.necroware.terminusplayer.data.model.lyricsCacheIdentity
import com.necroware.terminusplayer.data.model.parseLyricsText
import com.necroware.terminusplayer.data.prefs.UserPreferences
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.provider.MediaProvider
import com.necroware.terminusplayer.data.repository.lyrics.LyricsFetchResult
import com.necroware.terminusplayer.data.repository.lyrics.RemoteLyricsProvider
import com.necroware.terminusplayer.sync.MetadataEnrichmentScheduler
import com.squareup.moshi.Moshi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicRepositoryLyricsSelectionTest {

    @Test
    fun cachedWordSyncedLyricsSkipAllProvidersAndNetwork() = runBlocking {
        val song = youtubeSong()
        val identity = lyricsCacheIdentity(song)
        val cacheMap = mutableMapOf(
            identity.cacheKey to LyricsCacheEntity(
                identity.cacheKey,
                "Hello world",
                "[00:01.00]<00:01.00>Hello <00:01.50>world",
                100L,
                wordSyncCheckedAtEpochMs = 100L
            )
        )
        val ytProvider = mockk<MediaProvider>()
        val wordProvider = mockk<RemoteLyricsProvider>()
        val lrclibApi = mockk<LrclibApiService>()
        val repo = createMusicRepository(
            song = song,
            cacheMap = cacheMap,
            providers = mapOf("youtube" to ytProvider),
            wordProviders = listOf(wordProvider),
            lrclibApi = lrclibApi,
            online = true
        )

        val result = repo.getLyrics(song.remoteId)!!
        assertEquals(LyricsSyncQuality.WORD_SYNCED, result.syncQuality)
        coVerify(exactly = 0) { ytProvider.getLyrics(any()) }
        coVerify(exactly = 0) { wordProvider.fetchLyrics(any()) }
        coVerify(exactly = 0) { lrclibApi.getLyrics(any(), any(), any(), any()) }
    }

    @Test
    fun plainMediaProviderDoesNotBlockWordSyncedOrLineSyncedUpgrade() = runBlocking {
        val song = youtubeSong()
        val cacheMap = mutableMapOf<String, LyricsCacheEntity>()
        val ytProvider = mockk<MediaProvider>()
        coEvery { ytProvider.getLyrics(any()) } returns SyncedLyrics(listOf(LyricLine(0L, "YouTube plain")))

        val wordProvider = mockk<RemoteLyricsProvider>()
        val wordLyrics = parseLyricsText("[00:01.00]<00:01.00>Word <00:01.40>synced")!!
        coEvery { wordProvider.fetchLyrics(any()) } returns LyricsFetchResult(wordLyrics)

        val repo = createMusicRepository(
            song = song,
            cacheMap = cacheMap,
            providers = mapOf("youtube" to ytProvider),
            wordProviders = listOf(wordProvider),
            lrclibApi = mockk(relaxed = true),
            online = true
        )

        val upgraded = repo.getLyrics(song.remoteId)!!
        assertEquals(LyricsSyncQuality.WORD_SYNCED, upgraded.syncQuality)
        assertEquals("[00:01.00]<00:01.00>Word <00:01.40>synced", cacheMap[lyricsCacheIdentity(song).cacheKey]?.syncedLyrics)
    }

    @Test
    fun fallsBackToLineSyncedFromLrclibAndPlainWhenWordSyncUnavailable() = runBlocking {
        val song = youtubeSong()
        val cacheMap = mutableMapOf<String, LyricsCacheEntity>()
        val ytProvider = mockk<MediaProvider>()
        coEvery { ytProvider.getLyrics(any()) } returns SyncedLyrics(listOf(LyricLine(0L, "Plain fallback")))

        val wordProvider = mockk<RemoteLyricsProvider>()
        coEvery { wordProvider.fetchLyrics(any()) } returns null

        val lrclibApi = mockk<LrclibApiService>()
        coEvery { lrclibApi.getLyrics(song.title, song.artist, song.album, 180L) } returns
            """{"trackName":"Track","artistName":"Artist","duration":180,"plainLyrics":"Plain","syncedLyrics":"[00:02.00]Line synced"}"""
                .toResponseBody("application/json".toMediaType())

        val repo = createMusicRepository(
            song = song,
            cacheMap = cacheMap,
            providers = mapOf("youtube" to ytProvider),
            wordProviders = listOf(wordProvider),
            lrclibApi = lrclibApi,
            online = true
        )

        val lineResult = repo.getLyrics(song.remoteId)!!
        assertEquals(LyricsSyncQuality.LINE_SYNCED, lineResult.syncQuality)
        assertEquals("Line synced", lineResult.lines.single().text)

        // Subsequent call must not re-hit wordProvider or lrclibApi since wordSyncCheckedAtEpochMs is set.
        val cachedAgain = repo.getLyrics(song.remoteId)!!
        assertEquals(LyricsSyncQuality.LINE_SYNCED, cachedAgain.syncQuality)
        coVerify(exactly = 1) { wordProvider.fetchLyrics(any()) }
        coVerify(exactly = 1) { lrclibApi.getLyrics(any(), any(), any(), any()) }
    }

    @Test
    fun preservesPlainFallbackWhenAllSyncedSourcesReturnNull() = runBlocking {
        val song = youtubeSong()
        val cacheMap = mutableMapOf<String, LyricsCacheEntity>()
        val ytProvider = mockk<MediaProvider>()
        coEvery { ytProvider.getLyrics(any()) } returns SyncedLyrics(listOf(LyricLine(0L, "Plain only")))

        val wordProvider = mockk<RemoteLyricsProvider>()
        coEvery { wordProvider.fetchLyrics(any()) } returns null

        val lrclibApi = mockk<LrclibApiService>()
        coEvery { lrclibApi.getLyrics(any(), any(), any(), any()) } returns "{}".toResponseBody("application/json".toMediaType())
        coEvery { lrclibApi.searchLyrics(any(), any()) } returns "[]".toResponseBody("application/json".toMediaType())

        val repo = createMusicRepository(
            song = song,
            cacheMap = cacheMap,
            providers = mapOf("youtube" to ytProvider),
            wordProviders = listOf(wordProvider),
            lrclibApi = lrclibApi,
            online = true
        )

        val plainResult = repo.getLyrics(song.remoteId)!!
        assertEquals(LyricsSyncQuality.PLAIN, plainResult.syncQuality)
        assertEquals("Plain only", plainResult.lines.single().text)
        assertNull(cacheMap[lyricsCacheIdentity(song).cacheKey]?.syncedLyrics)
    }

    private fun createMusicRepository(
        song: SongEntity,
        cacheMap: MutableMap<String, LyricsCacheEntity>,
        providers: Map<String, MediaProvider>,
        wordProviders: List<RemoteLyricsProvider>,
        lrclibApi: LrclibApiService,
        online: Boolean
    ): MusicRepository {
        val songDao = mockk<SongDao>(relaxed = true)
        coEvery { songDao.getById(song.remoteId) } returns song

        val cacheDao = mockk<LyricsCacheDao>(relaxed = true)
        coEvery { cacheDao.get(any()) } answers { cacheMap[firstArg()] }
        coEvery { cacheDao.put(any()) } answers {
            val entry = firstArg<LyricsCacheEntity>()
            cacheMap[entry.cacheKey] = entry
        }
        coEvery { cacheDao.putLocalOnly(any(), any()) } answers {
            val entry = firstArg<LyricsCacheEntity>()
            cacheMap[entry.cacheKey] = entry
        }
        coEvery { cacheDao.markWordSyncChecked(any(), any()) } answers {
            val key = firstArg<String>()
            val ts = secondArg<Long>()
            cacheMap[key]?.let { cacheMap[key] = it.copy(wordSyncCheckedAtEpochMs = ts) }
            Unit
        }

        val context = mockk<Context>(relaxed = true)
        val connectivity = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val capabilities = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivity
        every { connectivity.activeNetwork } returns network
        every { connectivity.getNetworkCapabilities(network) } returns capabilities
        every { capabilities.hasCapability(any()) } answers {
            online && firstArg<Int>() in setOf(
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            )
        }

        val lrclibRepo = LrclibLyricsRepository(
            api = lrclibApi,
            cacheDao = cacheDao,
            moshi = Moshi.Builder().build(),
            context = context,
            wordLyricsProviders = wordProviders
        )
        val embeddedReader = mockk<EmbeddedLyricsReader>(relaxed = true)
        coEvery { embeddedReader.read(any(), any(), any()) } returns null

        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefsRepo.preferences } returns MutableStateFlow(UserPreferences())

        return MusicRepository(
            context = context,
            songDao = songDao,
            likedSongDao = mockk(relaxed = true),
            playEventDao = mockk(relaxed = true),
            playlistDao = mockk(relaxed = true),
            database = mockk<TerminusDatabase>(relaxed = true),
            providers = providers,
            subsonicApi = mockk<SubsonicApiService>(relaxed = true),
            okHttpClient = OkHttpClient(),
            preferencesRepository = prefsRepo,
            lrclibLyricsRepository = lrclibRepo,
            embeddedLyricsReader = embeddedReader,
            uploadQueueDao = mockk(relaxed = true),
            audioTagWriter = mockk(relaxed = true),
            metadataEnrichmentDao = mockk(relaxed = true),
            metadataEnrichmentScheduler = mockk<MetadataEnrichmentScheduler>(relaxed = true)
        )
    }

    private fun youtubeSong() = SongEntity(
        remoteId = "youtube:vid1",
        providerId = "youtube",
        providerRemoteId = "vid1",
        title = "Track",
        artist = "Artist",
        album = "Album",
        albumId = "alb1",
        duration = 180_000L,
        uriString = "https://www.youtube.com/watch?v=vid1",
        dateAdded = 1L
    )
}
