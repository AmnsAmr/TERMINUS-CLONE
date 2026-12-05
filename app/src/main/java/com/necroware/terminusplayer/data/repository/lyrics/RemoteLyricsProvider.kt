package com.necroware.terminusplayer.data.repository.lyrics

import com.necroware.terminusplayer.data.model.SyncedLyrics

data class LyricsLookupQuery(
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L
)

data class LyricsFetchResult(
    val lyrics: SyncedLyrics,
    val plainFallback: String? = null
)

/**
 * Clean abstraction for remote lyrics sources capable of supplying plain, line-synced,
 * or word-level synchronized lyrics.
 */
interface RemoteLyricsProvider {
    val providerId: String
    val supportsWordTiming: Boolean

    suspend fun fetchLyrics(query: LyricsLookupQuery): LyricsFetchResult?
}
