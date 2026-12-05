package com.necroware.terminusplayer.data.repository.lyrics

import com.necroware.terminusplayer.data.api.lyrics.BetterLyricsApiService
import com.necroware.terminusplayer.data.api.lyrics.LyricsPlusApiService
import com.necroware.terminusplayer.data.model.LyricWord
import com.necroware.terminusplayer.data.model.LyricsSyncQuality
import com.squareup.moshi.Moshi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WordLyricsProvidersTest {

    private val moshi = Moshi.Builder().build()

    @Test
    fun lyricsPlusParsesWordLevelSyllabusAndRestoresWordBoundaries() = runBlocking {
        val api = mockk<LyricsPlusApiService>()
        coEvery { api.getLyrics(any(), any(), any(), any(), any()) } returns
            """
            {
              "type": "Word",
              "metadata": { "title": "Resonance", "artist": "HOME", "duration": 212000 },
              "lyrics": [
                {
                  "time": 12000,
                  "duration": 3000,
                  "text": "Hello world",
                  "syllabus": [
                    { "time": 12000, "duration": 200, "text": "Hel" },
                    { "time": 12200, "duration": 200, "text": "lo " },
                    { "time": 12600, "duration": 400, "text": "world" }
                  ]
                }
              ]
            }
            """.trimIndent().toResponseBody("application/json".toMediaType())

        val provider = LyricsPlusLyricsProvider(api, moshi)
        val result = provider.fetchLyrics(LyricsLookupQuery("Resonance", "HOME", "Odyssey", 212_000L))!!

        assertEquals(LyricsSyncQuality.WORD_SYNCED, result.lyrics.syncQuality)
        assertEquals(1, result.lyrics.lines.size)
        assertEquals(
            listOf(
                LyricWord(12_000L, "Hello "),
                LyricWord(12_600L, "world")
            ),
            result.lyrics.lines.single().words
        )
    }

    @Test
    fun lyricsPlusFallsBackToSecondMirrorAndSupportsLineAndPlainResponses() = runBlocking {
        val api = mockk<LyricsPlusApiService>()
        coEvery { api.getLyrics(match { it.contains("binimum.org") }, any(), any(), any(), any()) } throws
            IOException("Mirror down")
        coEvery { api.getLyrics(match { it.contains("atomix.one") }, any(), any(), any(), any()) } returns
            """
            {
              "type": "Line",
              "lines": [
                { "startTime": 5000, "text": "Line timed only" }
              ]
            }
            """.trimIndent().toResponseBody("application/json".toMediaType())

        val provider = LyricsPlusLyricsProvider(api, moshi)
        val lineResult = provider.fetchLyrics(LyricsLookupQuery("Track", "Artist", "", 180_000L))!!
        assertEquals(LyricsSyncQuality.LINE_SYNCED, lineResult.lyrics.syncQuality)
        assertTrue(lineResult.lyrics.lines.single().words.isEmpty())
        coVerify(exactly = 2) { api.getLyrics(any(), any(), any(), any(), any()) }

        val plainResult = provider.parseResponse(
            """{"type":"PLAIN","lyrics":[{"time":0,"text":"Untimed line"}]}""",
            LyricsLookupQuery("Track", "Artist", "", 180_000L)
        )!!
        assertEquals(LyricsSyncQuality.PLAIN, plainResult.lyrics.syncQuality)
        assertFalse(plainResult.lyrics.isSynchronized)
    }

    @Test
    fun lyricsPlusRejectsMismatchedDurationOrTrackMetadata() {
        val provider = LyricsPlusLyricsProvider(mockk(relaxed = true), moshi)
        val mismatchedDuration = """
            {
              "type": "Word",
              "metadata": { "title": "Track", "artist": "Artist", "duration": 260 },
              "lyrics": [{ "time": 1000, "text": "Line", "syllabus": [{ "time": 1000, "text": "Line" }] }]
            }
        """.trimIndent()

        assertNull(provider.parseResponse(mismatchedDuration, LyricsLookupQuery("Track", "Artist", "", 180_000L)))

        val mismatchedTitle = """
            {
              "type": "Word",
              "metadata": { "title": "Other Song", "artist": "Artist", "duration": 180 },
              "lyrics": [{ "time": 1000, "text": "Line", "syllabus": [{ "time": 1000, "text": "Line" }] }]
            }
        """.trimIndent()
        assertNull(provider.parseResponse(mismatchedTitle, LyricsLookupQuery("Track", "Artist", "", 180_000L)))
    }

    @Test
    fun betterLyricsParsesJsonTtmlIntoWordSyncedLyrics() = runBlocking {
        val api = mockk<BetterLyricsApiService>()
        coEvery { api.getLyrics("Track", "Artist", "Album", 180L) } returns
            """
            {
              "ttml": "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div><p begin=\"00:12.000\" end=\"00:14.000\"><span begin=\"00:12.000\" end=\"00:12.400\">First</span> <span begin=\"00:12.500\" end=\"00:13.000\">word</span></p></div></body></tt>"
            }
            """.trimIndent().toResponseBody("application/json".toMediaType())

        val provider = BetterLyricsProvider(api, moshi)
        val result = provider.fetchLyrics(LyricsLookupQuery("Track", "Artist", "Album", 180_000L))!!

        assertEquals(LyricsSyncQuality.WORD_SYNCED, result.lyrics.syncQuality)
        assertEquals(
            listOf(
                LyricWord(12_000L, "First "),
                LyricWord(12_500L, "word")
            ),
            result.lyrics.lines.single().words
        )
    }
}
