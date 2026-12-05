package com.necroware.terminusplayer.data.repository.lyrics

import com.necroware.terminusplayer.data.api.lyrics.LyricsPlusApiService
import com.necroware.terminusplayer.data.model.LyricLine
import com.necroware.terminusplayer.data.model.SyncedLyrics
import com.necroware.terminusplayer.data.model.groupTimedSegmentsIntoWords
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

@JsonClass(generateAdapter = true)
internal data class LyricsPlusResponse(
    @Json(name = "type") val type: String? = null,
    @Json(name = "metadata") val metadata: LyricsPlusMetadata? = null,
    @Json(name = "lyrics") val lyrics: List<LyricsPlusLine>? = null,
    @Json(name = "lines") val lines: List<LyricsPlusLine>? = null
)

@JsonClass(generateAdapter = true)
internal data class LyricsPlusMetadata(
    @Json(name = "title") val title: String? = null,
    @Json(name = "trackName") val trackName: String? = null,
    @Json(name = "artist") val artist: String? = null,
    @Json(name = "artistName") val artistName: String? = null,
    @Json(name = "duration") val duration: Double? = null
)

@JsonClass(generateAdapter = true)
internal data class LyricsPlusLine(
    @Json(name = "time") val time: Long? = null,
    @Json(name = "startTime") val startTime: Long? = null,
    @Json(name = "duration") val duration: Long? = null,
    @Json(name = "text") val text: String? = null,
    @Json(name = "syllabus") val syllabus: List<LyricsPlusWord>? = null,
    @Json(name = "words") val words: List<LyricsPlusWord>? = null
)

@JsonClass(generateAdapter = true)
internal data class LyricsPlusWord(
    @Json(name = "time") val time: Long? = null,
    @Json(name = "startTime") val startTime: Long? = null,
    @Json(name = "duration") val duration: Long? = null,
    @Json(name = "text") val text: String? = null
)

/**
 * Fetches word-level and line-level synchronized lyrics from LyricsPlus (KPOE v2) mirrors.
 */
@Singleton
class LyricsPlusLyricsProvider @Inject constructor(
    private val api: LyricsPlusApiService,
    moshi: Moshi
) : RemoteLyricsProvider {

    override val providerId: String = "lyricsplus"
    override val supportsWordTiming: Boolean = true

    private val responseAdapter = moshi.adapter(LyricsPlusResponse::class.java)

    override suspend fun fetchLyrics(query: LyricsLookupQuery): LyricsFetchResult? {
        if (query.title.isBlank() || query.artist.isBlank()) return null
        val durationSeconds = (query.durationMs / 1_000L).takeIf { it > 0L }
        val album = query.album.takeIf { it.isNotBlank() }

        for (endpointUrl in ENDPOINT_URLS) {
            val result = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                try {
                    api.getLyrics(
                        url = endpointUrl,
                        title = query.title,
                        artist = query.artist,
                        album = album,
                        durationSeconds = durationSeconds
                    ).use { body ->
                        parseResponse(body.string(), query)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            if (result != null) return result
        }
        return null
    }

    internal fun parseResponse(json: String?, query: LyricsLookupQuery): LyricsFetchResult? {
        val raw = json?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val payload = runCatching { responseAdapter.fromJson(raw) }.getOrNull() ?: return null
        if (!matchesQuery(payload.metadata, query)) return null

        val rawLines = payload.lyrics ?: payload.lines ?: return null
        if (rawLines.isEmpty()) return null

        val responseType = payload.type?.trim()?.uppercase(Locale.ROOT)
        val isPlainType = responseType == "PLAIN" || responseType == "TEXT" || responseType == "UNSYNCED"

        val parsedLines = mutableListOf<LyricLine>()
        var foundWordTiming = false
        var foundLineTiming = false

        rawLines.forEach { item ->
            val lineStart = (item.time ?: item.startTime)
            val effectiveStartMs = (lineStart ?: 0L).coerceAtLeast(0L)
            val lineText = item.text?.trim().orEmpty()
            val rawTokens = if (isPlainType) null else (item.syllabus ?: item.words)

            if (!rawTokens.isNullOrEmpty()) {
                val timedTokens = rawTokens.mapNotNull { token ->
                    val tokenStart = token.time ?: token.startTime ?: return@mapNotNull null
                    val tokenText = token.text ?: return@mapNotNull null
                    if (tokenText.isEmpty()) return@mapNotNull null
                    tokenStart.coerceAtLeast(0L) to tokenText
                }
                val alignedTokens = restoreMissingWordSpaces(timedTokens, lineText)
                val words = groupTimedSegmentsIntoWords(alignedTokens)
                if (words.isNotEmpty()) {
                    val text = lineText.ifBlank { words.joinToString("") { it.text }.trim() }
                    if (text.isNotEmpty()) {
                        foundWordTiming = true
                        foundLineTiming = true
                        parsedLines += LyricLine(
                            startMs = lineStart?.coerceAtLeast(0L) ?: words.first().startMs,
                            text = text,
                            words = words
                        )
                        return@forEach
                    }
                }
            }

            if (lineText.isNotEmpty()) {
                if (!isPlainType && lineStart != null) {
                    foundLineTiming = true
                }
                parsedLines += LyricLine(
                    startMs = if (isPlainType) 0L else effectiveStartMs,
                    text = lineText
                )
            }
        }

        if (parsedLines.isEmpty()) return null
        val isSynchronized = !isPlainType && (
            foundWordTiming ||
                responseType == "WORD" ||
                responseType == "LINE" ||
                (foundLineTiming && parsedLines.any { it.startMs > 0L })
            )
        val finalLines = if (isSynchronized) parsedLines.sortedBy { it.startMs } else parsedLines
        val lyrics = SyncedLyrics(lines = finalLines, isSynchronized = isSynchronized)
        val plain = finalLines.joinToString("\n") { it.text }.takeIf(String::isNotBlank)
        return LyricsFetchResult(lyrics = lyrics, plainFallback = plain)
    }

    private fun restoreMissingWordSpaces(
        tokens: List<Pair<Long, String>>,
        lineText: String
    ): List<Pair<Long, String>> {
        if (tokens.size <= 1 || lineText.isBlank()) return tokens
        if (tokens.any { it.second.any(Char::isWhitespace) }) return tokens
        if (lineText.none(Char::isWhitespace)) return tokens

        // Some providers strip trailing spaces from word tokens; reattach spaces from lineText
        // without inventing any timestamps.
        var cursor = 0
        val aligned = ArrayList<Pair<Long, String>>(tokens.size)
        for ((index, pair) in tokens.withIndex()) {
            val (time, token) = pair
            while (cursor < lineText.length && lineText[cursor].isWhitespace()) {
                cursor++
            }
            if (!lineText.regionMatches(cursor, token, 0, token.length, ignoreCase = false)) {
                return tokens
            }
            cursor += token.length
            val hasTrailingSpace = index < tokens.lastIndex &&
                cursor < lineText.length &&
                lineText[cursor].isWhitespace()
            aligned += time to if (hasTrailingSpace) "$token " else token
        }
        return aligned
    }

    private fun matchesQuery(metadata: LyricsPlusMetadata?, query: LyricsLookupQuery): Boolean {
        if (metadata == null) return true

        val metaDurationRaw = metadata.duration
        if (metaDurationRaw != null && metaDurationRaw > 0.0 && query.durationMs > 0L) {
            val metaDurationMs = if (metaDurationRaw < 1_000.0) {
                (metaDurationRaw * 1_000.0).toLong()
            } else {
                metaDurationRaw.toLong()
            }
            val toleranceMs = maxOf(4_000L, (query.durationMs * 0.03).toLong())
            if (abs(metaDurationMs - query.durationMs) > toleranceMs) return false
        }

        val metaTitle = (metadata.title ?: metadata.trackName)?.let(::normalizeTag).orEmpty()
        val queryTitle = normalizeTag(query.title)
        if (metaTitle.isNotBlank() && queryTitle.isNotBlank() && !titlesCompatible(queryTitle, metaTitle)) {
            return false
        }

        val metaArtist = (metadata.artist ?: metadata.artistName)?.let(::normalizeTag).orEmpty()
        val queryArtist = normalizeTag(query.artist)
        if (metaArtist.isNotBlank() && queryArtist.isNotBlank() && !artistsCompatible(queryArtist, metaArtist)) {
            return false
        }

        return true
    }

    private fun titlesCompatible(expected: String, actual: String): Boolean {
        if (expected == actual) return true
        val expectedCore = stripParenthetical(expected)
        val actualCore = stripParenthetical(actual)
        return expectedCore.isNotBlank() && expectedCore == actualCore
    }

    private fun artistsCompatible(expected: String, actual: String): Boolean =
        expected == actual || expected.contains(actual) || actual.contains(expected)

    private fun stripParenthetical(value: String): String = value
        .replace(Regex("""\([^)]*\)|\[[^]]*]"""), " ")
        .trim()
        .replace(Regex("""\s+"""), " ")

    private fun normalizeTag(value: String): String = value.lowercase(Locale.ROOT)
        .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
        .trim()
        .replace(Regex("""\s+"""), " ")

    private companion object {
        const val REQUEST_TIMEOUT_MS = 4_500L
        val ENDPOINT_URLS = listOf(
            "https://lyricsplus.binimum.org/v2/lyrics/get",
            "https://lyricsplus.atomix.one/v2/lyrics/get"
        )
    }
}
