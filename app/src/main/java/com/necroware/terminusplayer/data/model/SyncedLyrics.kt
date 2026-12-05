package com.necroware.terminusplayer.data.model

enum class LyricsSyncQuality(val rank: Int) {
    PLAIN(1),
    LINE_SYNCED(2),
    WORD_SYNCED(3)
}

data class SyncedLyrics(
    val lines: List<LyricLine>,
    /**
     * Explicit because a valid LRC file can begin at 00:00.00, which cannot
     * be distinguished from plain text by inspecting startMs alone.
     */
    val isSynchronized: Boolean = lines.any {
        it.startMs > 0L || it.words.isNotEmpty()
    }
) {
    val hasWordTiming: Boolean
        get() = lines.any { it.words.isNotEmpty() }

    val syncQuality: LyricsSyncQuality
        get() = when {
            isSynchronized && hasWordTiming -> LyricsSyncQuality.WORD_SYNCED
            isSynchronized -> LyricsSyncQuality.LINE_SYNCED
            else -> LyricsSyncQuality.PLAIN
        }
}

fun SyncedLyrics?.hasDisplayableLines(): Boolean =
    this?.lines?.any { it.text.isNotBlank() } == true

fun pickBestLyrics(vararg candidates: SyncedLyrics?): SyncedLyrics? =
    candidates
        .filterNotNull()
        .filter { it.hasDisplayableLines() }
        .maxByOrNull { it.syncQuality.rank }

data class LyricLine(
    val startMs: Long,
    val text: String,
    /** Word-level timing when supplied by Enhanced LRC. */
    val words: List<LyricWord> = emptyList()
)

data class LyricWord(
    val startMs: Long,
    /** Includes trailing whitespace where present, preserving exact line spacing. */
    val text: String
)