package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecording
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRelease
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class AlbumLookupKey(
    val normalizedArtist: String,
    val normalizedAlbum: String
) {
    val storageKey: String get() = "$normalizedArtist\u0000$normalizedAlbum"

    companion object {
        fun from(artist: String, album: String): AlbumLookupKey? {
            if (MetadataFieldValidator.isMissingOrInvalidArtist(artist) ||
                MetadataFieldValidator.isMissingOrInvalidAlbum(album)
            ) {
                return null
            }
            val normArtist = normalize(artist)
            val normAlbum = normalize(album)
            if (normArtist.isBlank() || normAlbum.isBlank()) return null
            return AlbumLookupKey(normArtist, normAlbum)
        }

        private fun normalize(value: String): String =
            value.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")
    }
}

data class AlbumLookupCacheEntry(
    val key: AlbumLookupKey,
    val releaseCandidates: List<MusicBrainzRelease>,
    val selectedReleaseMbid: String?,
    val selectedRelease: MusicBrainzRelease?,
    val assessedArtwork: AssessedArtwork?,
    val artworkChecked: Boolean,
    val cachedRecordings: List<MusicBrainzRecording>,
    val baseConfidence: Double,
    val matchSource: String,
    val fetchedAtEpochMs: Long,
    val expiresAtEpochMs: Long
) {
    fun isExpired(nowEpochMs: Long): Boolean = nowEpochMs >= expiresAtEpochMs
}

/**
 * Bounded, expiration-aware in-memory album cache with per-album single-flight locking.
 * Reuses MusicBrainz release candidates and Cover Art Archive results across tracks from
 * the same album while preventing simultaneous duplicate requests and never caching
 * transient network failures.
 */
class AlbumLookupCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val positiveTtlMs: Long = DEFAULT_POSITIVE_TTL_MS,
    private val negativeArtTtlMs: Long = DEFAULT_NEGATIVE_ART_TTL_MS
) {
    private val cacheLock = Any()
    private val entries = object : LinkedHashMap<String, AlbumLookupCacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AlbumLookupCacheEntry>?): Boolean =
            size > maxEntries
    }
    private class KeyLock {
        val mutex = Mutex()
        var waiters = 0
    }

    private val inFlightMutexes = ConcurrentHashMap<String, KeyLock>()

    fun getValid(key: AlbumLookupKey, nowEpochMs: Long = System.currentTimeMillis()): AlbumLookupCacheEntry? {
        synchronized(cacheLock) {
            val entry = entries[key.storageKey] ?: return null
            if (entry.isExpired(nowEpochMs)) {
                entries.remove(key.storageKey)
                return null
            }
            return entry
        }
    }

    fun put(
        key: AlbumLookupKey,
        releaseCandidates: List<MusicBrainzRelease>,
        selectedRelease: MusicBrainzRelease?,
        assessedArtwork: AssessedArtwork?,
        artworkChecked: Boolean,
        recordings: List<MusicBrainzRecording>,
        baseConfidence: Double,
        matchSource: String,
        nowEpochMs: Long = System.currentTimeMillis()
    ): AlbumLookupCacheEntry {
        val ttl = if (assessedArtwork != null || !artworkChecked) positiveTtlMs else negativeArtTtlMs
        val existing = synchronized(cacheLock) { entries[key.storageKey] }
        val mergedRecordings = if (existing != null && !existing.isExpired(nowEpochMs)) {
            (existing.cachedRecordings + recordings).distinctBy { it.id }
        } else {
            recordings.distinctBy { it.id }
        }
        val entry = AlbumLookupCacheEntry(
            key = key,
            releaseCandidates = releaseCandidates.ifEmpty { existing?.releaseCandidates.orEmpty() },
            selectedReleaseMbid = selectedRelease?.id ?: existing?.selectedReleaseMbid,
            selectedRelease = selectedRelease ?: existing?.selectedRelease,
            assessedArtwork = assessedArtwork ?: existing?.assessedArtwork,
            artworkChecked = artworkChecked || (existing?.artworkChecked == true),
            cachedRecordings = mergedRecordings,
            baseConfidence = maxOf(baseConfidence, existing?.baseConfidence ?: 0.0),
            matchSource = matchSource,
            fetchedAtEpochMs = nowEpochMs,
            expiresAtEpochMs = nowEpochMs + ttl
        )
        synchronized(cacheLock) {
            entries[key.storageKey] = entry
        }
        return entry
    }

    suspend fun <T> withSingleFlight(key: AlbumLookupKey, block: suspend () -> T): T {
        val storageKey = key.storageKey
        val keyLock = synchronized(inFlightMutexes) {
            inFlightMutexes.getOrPut(storageKey) { KeyLock() }.also { it.waiters++ }
        }
        return try {
            keyLock.mutex.withLock {
                block()
            }
        } finally {
            synchronized(inFlightMutexes) {
                keyLock.waiters--
                if (keyLock.waiters <= 0) {
                    inFlightMutexes.remove(storageKey, keyLock)
                }
            }
        }
    }

    fun clear() {
        synchronized(cacheLock) {
            entries.clear()
        }
    }

    fun size(): Int = synchronized(cacheLock) { entries.size }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        const val DEFAULT_POSITIVE_TTL_MS = 24L * 60L * 60L * 1_000L
        const val DEFAULT_NEGATIVE_ART_TTL_MS = 2L * 60L * 60L * 1_000L
    }
}
