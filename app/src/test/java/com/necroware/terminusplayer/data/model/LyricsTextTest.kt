package com.necroware.terminusplayer.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTextTest {
    @Test
    fun parsesStandardLrcAndPreservesZeroTimestamp() {
        val lyrics = parseLyricsText(
            """
            [00:00.00]Opening line
            [00:12.50]Second line
            """.trimIndent()
        )

        assertNotNull(lyrics)
        assertTrue(lyrics!!.isSynchronized)
        assertEquals(2, lyrics.lines.size)
        assertEquals(0L, lyrics.lines[0].startMs)
        assertEquals("Opening line", lyrics.lines[0].text)
        assertEquals(12_500L, lyrics.lines[1].startMs)
    }

    @Test
    fun parsesEnhancedLrcIntoWordTimedLine() {
        val lyrics = parseLyricsText(
            "[00:12.00]<00:12.00>Hello <00:12.40>world<00:12.80>!"
        )!!

        assertTrue(lyrics.isSynchronized)
        assertEquals(1, lyrics.lines.size)
        assertEquals("Hello world!", lyrics.lines.single().text)
        assertEquals(
            listOf(
                LyricWord(12_000L, "Hello "),
                LyricWord(12_400L, "world!")
            ),
            lyrics.lines.single().words
        )
    }

    @Test
    fun combinesSyllableTimestampsIntoCompleteWords() {
        val lyrics = parseLyricsText(
            "[00:01.00]<00:01.00>Hel<00:01.20>lo <00:01.50>wor<00:01.70>ld"
        )!!

        assertEquals("Hello world", lyrics.lines.single().text)
        assertEquals(
            listOf(
                LyricWord(1_000L, "Hello "),
                LyricWord(1_500L, "world")
            ),
            lyrics.lines.single().words
        )
    }

    @Test
    fun parsesEnhancedLrcWithoutSquareLineTimestamp() {
        val lyrics = parseLyricsText(
            "<00:03.00>First <00:03.50>second"
        )!!

        assertEquals(3_000L, lyrics.lines.single().startMs)
        assertEquals("First second", lyrics.lines.single().text)
        assertEquals(2, lyrics.lines.single().words.size)
    }

    @Test
    fun cacheRoundTripPreservesEnhancedWordTimestamps() {
        val original = parseLyricsText(
            "[00:12.00]<00:12.00>Hello <00:12.40>world<00:12.80>!"
        )!!

        val (_, cachedLrc) = original.toLyricsCacheFields()
        val restored = parseLyricsText(cachedLrc)!!

        assertTrue(restored.isSynchronized)
        assertEquals(original.lines, restored.lines)
    }

    @Test
    fun plainLyricsRemainUnsynchronized() {
        val lyrics = parseLyricsText("First line\nSecond line")!!

        assertFalse(lyrics.isSynchronized)
        assertTrue(lyrics.lines.all { it.words.isEmpty() })
        assertEquals(2, lyrics.lines.size)
    }

    @Test
    fun fractionalTimestampPrecisionIsNormalizedToMilliseconds() {
        val lyrics = parseLyricsText(
            "[00:01.5]A\n[00:02.50]B\n[00:03.500]C"
        )!!

        assertEquals(
            listOf(1_500L, 2_500L, 3_500L),
            lyrics.lines.map { it.startMs }
        )
    }

    @Test
    fun enhancedLrcPreservesLeadingWordBeforeFirstInlineTag() {
        val lyrics = parseLyricsText("[00:10.00]Hello <00:10.50>world")!!

        assertEquals(LyricsSyncQuality.WORD_SYNCED, lyrics.syncQuality)
        assertEquals(
            listOf(
                LyricWord(10_000L, "Hello "),
                LyricWord(10_500L, "world")
            ),
            lyrics.lines.single().words
        )
    }

    @Test
    fun parsesTtmlWordAndSyllableTimingsAndRoundTripsEnhancedLrc() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body>
                <div>
                  <p begin="00:00:12.000" end="00:00:15.000">
                    <span begin="00:00:12.000" end="00:00:12.200">Hel</span><span begin="00:00:12.200" end="00:00:12.400">lo</span>
                    <span begin="00:00:12.500" end="00:00:13.000">world</span>
                    <span ttm:role="x-translation">Hola mundo</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val parsed = parseLyricsText(ttml)!!
        assertEquals(LyricsSyncQuality.WORD_SYNCED, parsed.syncQuality)
        assertEquals("Hello world", parsed.lines.single().text)
        assertEquals(
            listOf(
                LyricWord(12_000L, "Hello "),
                LyricWord(12_500L, "world")
            ),
            parsed.lines.single().words
        )

        val (_, cachedLrc) = parsed.toLyricsCacheFields()
        val restored = parseLyricsText(cachedLrc)!!
        assertEquals(LyricsSyncQuality.WORD_SYNCED, restored.syncQuality)
        assertEquals(parsed.lines, restored.lines)
    }

    @Test
    fun parsesTtmlLineFallbackAndDistinguishesAllThreeSyncLevels() {
        val plain = parseLyricsText("Just plain words")!!
        val lineSynced = parseLyricsText("[00:05.00]Line timed")!!
        val ttmlLineSynced = parseTtmlLyrics(
            """<tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="00:05.00">TTML line</p></div></body></tt>"""
        )!!
        val wordSynced = parseLyricsText("[00:05.00]<00:05.00>Word <00:05.50>timed")!!

        assertEquals(LyricsSyncQuality.PLAIN, plain.syncQuality)
        assertEquals(LyricsSyncQuality.LINE_SYNCED, lineSynced.syncQuality)
        assertEquals(LyricsSyncQuality.LINE_SYNCED, ttmlLineSynced.syncQuality)
        assertFalse(ttmlLineSynced.hasWordTiming)
        assertEquals(LyricsSyncQuality.WORD_SYNCED, wordSynced.syncQuality)
        assertEquals(wordSynced, pickBestLyrics(plain, lineSynced, wordSynced))
        assertEquals(lineSynced, pickBestLyrics(plain, lineSynced))
    }
}