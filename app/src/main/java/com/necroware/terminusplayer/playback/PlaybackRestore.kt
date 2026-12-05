package com.necroware.terminusplayer.playback

import com.necroware.terminusplayer.data.model.Song

internal const val MAX_PERSISTED_QUEUE_ITEMS = 1_500

data class RestoredQueuePlan(
    val songs: List<Song>,
    val startIndex: Int,
    val positionMs: Long
)

data class PersistedQueueCapture(
    val queueIds: List<String>,
    val currentIndex: Int,
    val currentSongId: String?
)

/**
 * Bounds a live queue snapshot around [currentIndex] so huge queues remain compact in DataStore
 * while preserving both previous and upcoming tracks.
 */
fun boundPersistedQueue(
    rawIds: List<String>,
    rawCurrentIndex: Int,
    maxItems: Int = MAX_PERSISTED_QUEUE_ITEMS
): PersistedQueueCapture {
    if (rawIds.isEmpty() || maxItems <= 0) {
        return PersistedQueueCapture(emptyList(), 0, null)
    }
    val safeIndex = rawCurrentIndex.coerceIn(0, rawIds.lastIndex)
    if (rawIds.size <= maxItems) {
        return PersistedQueueCapture(rawIds, safeIndex, rawIds[safeIndex])
    }
    val beforeBudget = maxItems / 2
    val start = (safeIndex - beforeBudget).coerceIn(0, rawIds.size - maxItems)
    val end = start + maxItems
    val sliced = rawIds.subList(start, end)
    val adjustedIndex = safeIndex - start
    return PersistedQueueCapture(sliced, adjustedIndex, sliced[adjustedIndex])
}

/**
 * Rebuilds a playable queue from persisted queue IDs (or legacy single [lastPlayedSongId]),
 * keeping the current index aligned even if some tracks were removed from the library.
 */
fun buildRestoredQueuePlan(
    savedQueueIds: List<String>,
    savedCurrentIndex: Int,
    lastPlayedSongId: String?,
    lastPlayedPositionMs: Long,
    songsById: Map<String, Song>,
    legacySongsByProviderRemoteId: Map<String, Song> = emptyMap()
): RestoredQueuePlan? {
    fun resolveSong(id: String): Song? = songsById[id] ?: legacySongsByProviderRemoteId[id]

    if (savedQueueIds.isNotEmpty()) {
        val surviving = mutableListOf<Pair<Int, Song>>()
        savedQueueIds.forEachIndexed { originalIndex, id ->
            resolveSong(id)?.let { surviving += originalIndex to it }
        }
        if (surviving.isNotEmpty()) {
            val clampedSavedIndex = savedCurrentIndex.coerceIn(0, savedQueueIds.lastIndex)
            val exactIndexMatch = surviving.indexOfFirst { (origIdx, song) ->
                origIdx == clampedSavedIndex && (lastPlayedSongId == null || song.id == lastPlayedSongId)
            }
            val idMatch = if (exactIndexMatch < 0 && lastPlayedSongId != null) {
                surviving.indexOfFirst { (_, song) ->
                    song.id == lastPlayedSongId || song.providerRemoteId == lastPlayedSongId
                }
            } else {
                -1
            }
            val nearestIndex = when {
                exactIndexMatch >= 0 -> exactIndexMatch
                idMatch >= 0 -> idMatch
                else -> surviving.indexOfFirst { (origIdx, _) -> origIdx >= clampedSavedIndex }
                    .takeIf { it >= 0 } ?: surviving.lastIndex
            }
            val positionMs = if (exactIndexMatch >= 0 || idMatch >= 0) {
                lastPlayedPositionMs.coerceAtLeast(0L)
            } else {
                0L
            }
            return RestoredQueuePlan(
                songs = surviving.map { it.second },
                startIndex = nearestIndex,
                positionMs = positionMs
            )
        }
    }

    val single = lastPlayedSongId?.let(::resolveSong) ?: return null
    return RestoredQueuePlan(
        songs = listOf(single),
        startIndex = 0,
        positionMs = lastPlayedPositionMs.coerceAtLeast(0L)
    )
}
