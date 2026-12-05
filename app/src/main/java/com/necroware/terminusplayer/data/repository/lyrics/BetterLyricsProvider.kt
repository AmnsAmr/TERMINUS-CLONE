package com.necroware.terminusplayer.data.repository.lyrics

import com.necroware.terminusplayer.data.api.lyrics.BetterLyricsApiService
import com.necroware.terminusplayer.data.model.parseLyricsText
import com.necroware.terminusplayer.data.model.parseTtmlLyrics
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

@JsonClass(generateAdapter = true)
internal data class BetterLyricsResponse(
    @Json(name = "ttml") val ttml: String? = null,
    @Json(name = "lyrics") val lyrics: String? = null
)

/**
 * Fetches word/syllable-level TTML lyrics from the BetterLyrics public API.
 */
@Singleton
class BetterLyricsProvider @Inject constructor(
    private val api: BetterLyricsApiService,
    moshi: Moshi
) : RemoteLyricsProvider {

    override val providerId: String = "betterlyrics"
    override val supportsWordTiming: Boolean = true

    private val responseAdapter = moshi.adapter(BetterLyricsResponse::class.java)

    override suspend fun fetchLyrics(query: LyricsLookupQuery): LyricsFetchResult? {
        if (query.title.isBlank() || query.artist.isBlank()) return null
        val album = query.album.takeIf { it.isNotBlank() }
        val durationSeconds = (query.durationMs / 1_000L).takeIf { it > 0L }

        return withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            try {
                api.getLyrics(
                    song = query.title,
                    artist = query.artist,
                    album = album,
                    durationSeconds = durationSeconds
                ).use { body ->
                    parseResponse(body.string())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    internal fun parseResponse(raw: String?): LyricsFetchResult? {
        val text = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val lyrics = if (text.startsWith("<")) {
            parseTtmlLyrics(text) ?: parseLyricsText(text)
        } else {
            val payload = runCatching { responseAdapter.fromJson(text) }.getOrNull() ?: return null
            val ttml = payload.ttml?.takeIf(String::isNotBlank)
            val fallback = payload.lyrics?.takeIf(String::isNotBlank)
            (ttml?.let(::parseTtmlLyrics) ?: ttml?.let(::parseLyricsText))
                ?: fallback?.let(::parseLyricsText)
        } ?: return null

        val plain = lyrics.lines.joinToString("\n") { it.text }.takeIf(String::isNotBlank)
        return LyricsFetchResult(lyrics = lyrics, plainFallback = plain)
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 4_500L
    }
}
