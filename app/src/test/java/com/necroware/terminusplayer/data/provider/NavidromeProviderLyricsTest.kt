package com.necroware.terminusplayer.data.provider

import com.necroware.terminusplayer.data.api.subsonic.SubsonicApiService
import com.necroware.terminusplayer.data.api.subsonic.model.SubsonicResponse
import com.necroware.terminusplayer.data.api.subsonic.model.SubsonicResponseData
import com.necroware.terminusplayer.data.model.LyricWord
import com.necroware.terminusplayer.data.model.LyricsSyncQuality
import com.necroware.terminusplayer.data.prefs.UserPreferences
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.squareup.moshi.Moshi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

class NavidromeProviderLyricsTest {

    @Test
    fun prefersWordSyncedStructuredLyricsOverLineSyncedAndParsesEnhancedTags() = runBlocking {
        val api = mockk<SubsonicApiService>()
        val prefsRepo = mockk<UserPreferencesRepository>()
        every { prefsRepo.preferences } returns MutableStateFlow(
            UserPreferences(serverUrl = "https://music.example.com", username = "u", password = "p")
        )
        coEvery { api.getLyricsBySongId("42", "u", any(), any(), any(), any(), any()) } returns SubsonicResponse(
            response = SubsonicResponseData(
                status = "ok",
                version = "1.16.1",
                lyricsList = mapOf(
                    "structuredLyrics" to listOf(
                        mapOf(
                            "synced" to true,
                            "line" to listOf(mapOf("start" to 1000, "value" to "Plain line"))
                        ),
                        mapOf(
                            "synced" to true,
                            "line" to listOf(mapOf("start" to 1000, "value" to "<00:01.00>Karaoke <00:01.40>line"))
                        )
                    )
                )
            )
        )

        val provider = NavidromeProvider(api, prefsRepo, OkHttpClient(), Moshi.Builder().build())
        val lyrics = provider.getLyrics("42")!!

        assertEquals(LyricsSyncQuality.WORD_SYNCED, lyrics.syncQuality)
        assertEquals(1, lyrics.lines.size)
        assertEquals(
            listOf(
                LyricWord(1_000L, "Karaoke "),
                LyricWord(1_400L, "line")
            ),
            lyrics.lines.single().words
        )
    }

    @Test
    fun parsesEnhancedOrStandardLrcInsideUnstructuredLyricsFallback() = runBlocking {
        val api = mockk<SubsonicApiService>()
        val prefsRepo = mockk<UserPreferencesRepository>()
        every { prefsRepo.preferences } returns MutableStateFlow(
            UserPreferences(serverUrl = "https://music.example.com", username = "u", password = "p")
        )
        coEvery { api.getLyricsBySongId("42", "u", any(), any(), any(), any(), any()) } returns SubsonicResponse(
            response = SubsonicResponseData(
                status = "ok",
                version = "1.16.1",
                lyrics = mapOf("value" to "[00:02.00]<00:02.00>Hello <00:02.50>world")
            )
        )

        val provider = NavidromeProvider(api, prefsRepo, OkHttpClient(), Moshi.Builder().build())
        val lyrics = provider.getLyrics("42")!!

        assertEquals(LyricsSyncQuality.WORD_SYNCED, lyrics.syncQuality)
        assertEquals("Hello world", lyrics.lines.single().text)
    }
}
