package com.necroware.terminusplayer.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.necroware.terminusplayer.data.api.lyrics.LrclibApiService
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.entity.LyricsCacheEntity
import com.necroware.terminusplayer.data.database.entity.LyricsCacheFileEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.model.LyricsCacheIdentity
import com.necroware.terminusplayer.data.model.LyricsSyncQuality
import com.necroware.terminusplayer.data.model.SyncedLyrics
import com.necroware.terminusplayer.data.model.hasDisplayableLines
import com.necroware.terminusplayer.data.model.lrclibResultMatches
import com.necroware.terminusplayer.data.model.lyricsCacheIdentity
import com.necroware.terminusplayer.data.model.parseLyricsText
import com.necroware.terminusplayer.data.model.pickBestLyrics
import com.necroware.terminusplayer.data.model.toLyricsCacheFields
import com.necroware.terminusplayer.data.repository.lyrics.LyricsFetchResult
import com.necroware.terminusplayer.data.repository.lyrics.LyricsLookupQuery
import com.necroware.terminusplayer.data.repository.lyrics.RemoteLyricsProvider
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@JsonClass(generateAdapter = true)
internal data class LrclibRecord(
    @Json(name = "trackName") val trackName: String? = null,
    @Json(name = "artistName") val artistName: String? = null,
    @Json(name = "duration") val duration: Double? = null,
    @Json(name = "plainLyrics") val plainLyrics: String? = null,
    @Json(name = "syncedLyrics") val syncedLyrics: String? = null
)

@Singleton
class LrclibLyricsRepository @Inject constructor(
    private val api: LrclibApiService,
    private val cacheDao: LyricsCacheDao,
    moshi: Moshi,
    @ApplicationContext private val context: Context,
    private val wordLyricsProviders: List<@JvmSuppressWildcards RemoteLyricsProvider>
) {
    constructor(
        api: LrclibApiService,
        cacheDao: LyricsCacheDao,
        moshi: Moshi,
        context: Context
    ) : this(api, cacheDao, moshi, context, emptyList())

    private val recordAdapter = moshi.adapter(LrclibRecord::class.java)
    private val recordsAdapter = moshi.adapter<List<LrclibRecord>>(
        Types.newParameterizedType(List::class.java, LrclibRecord::class.java)
    )

    suspend fun getLyrics(song: SongEntity): SyncedLyrics? {
        if (song.title.isBlank() || song.artist.isBlank()) return null
        val identity = lyricsCacheIdentity(song)
        val cached = cachedForSong(song, identity)
        if (cached?.syncQuality == LyricsSyncQuality.WORD_SYNCED) return cached
        if (cached != null && !needsWordSyncProbe(identity)) return cached
        if (!isOnline()) return cached

        val wordResult = fetchWordSyncedLyrics(song)
        val bestWordOrLine = wordResult?.lyrics?.takeIf {
            cached == null || it.syncQuality.rank > cached.syncQuality.rank
        }
        if (bestWordOrLine?.syncQuality == LyricsSyncQuality.WORD_SYNCED) {
            return save(identity, bestWordOrLine, wordResult.plainFallback, System.currentTimeMillis())
        }
        if (cached == null) {
            val lrclibLyrics = fetchFromLrclib(song, identity)
            val best = pickBestLyrics(lrclibLyrics, bestWordOrLine)
            if (best != null) {
                val plainFallback = if (best === bestWordOrLine) wordResult?.plainFallback else null
                return save(identity, best, plainFallback, System.currentTimeMillis())
            }
            return null
        }
        if (bestWordOrLine != null) {
            return save(identity, bestWordOrLine, wordResult.plainFallback, System.currentTimeMillis())
        }
        markWordSyncChecked(identity)
        return cached
    }

    suspend fun cachedForSong(song: SongEntity, identity: LyricsCacheIdentity = lyricsCacheIdentity(song)): SyncedLyrics? {
        cacheDao.get(identity.cacheKey)?.asLyrics()?.let { return it }
        val legacyKey = legacyCacheKey(song) ?: return null
        val legacyEntry = cacheDao.get(legacyKey)
        val legacyLyrics = legacyEntry?.asLyrics() ?: return null
        save(identity, legacyLyrics, legacyEntry.plainLyrics, legacyEntry.wordSyncCheckedAtEpochMs)
        return legacyLyrics
    }

    suspend fun cached(vararg keys: String): SyncedLyrics? {
        for (key in keys.distinct()) cacheDao.get(key)?.asLyrics()?.let { return it }
        return null
    }

    fun observeCached(key: String): Flow<SyncedLyrics?> =
        cacheDao.observe(key).map { it?.asLyrics() }

    suspend fun needsWordSyncProbe(
        identity: LyricsCacheIdentity,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Boolean {
        val entry = cacheDao.get(identity.cacheKey) ?: return true
        val lyrics = entry.asLyrics()
        if (lyrics?.syncQuality == LyricsSyncQuality.WORD_SYNCED) return false
        val checkedAt = entry.wordSyncCheckedAtEpochMs ?: return true
        val ttl = if (lyrics == null) NEGATIVE_CACHE_TTL_MS else WORD_SYNC_RECHECK_TTL_MS
        return nowEpochMs - checkedAt >= ttl
    }

    suspend fun hasFreshNegativeMiss(
        identity: LyricsCacheIdentity,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Boolean {
        val entry = cacheDao.get(identity.cacheKey) ?: return false
        if (!entry.plainLyrics.isNullOrBlank() || !entry.syncedLyrics.isNullOrBlank()) return false
        if (nowEpochMs - entry.fetchedAtEpochMs >= NEGATIVE_CACHE_TTL_MS) return false
        return entry.wordSyncCheckedAtEpochMs != null || wordLyricsProviders.isEmpty()
    }

    suspend fun markWordSyncChecked(
        identity: LyricsCacheIdentity,
        checkedAtEpochMs: Long = System.currentTimeMillis()
    ) {
        cacheDao.markWordSyncChecked(identity.cacheKey, checkedAtEpochMs)
    }

    suspend fun fetchWordSyncedLyrics(song: SongEntity): LyricsFetchResult? {
        if (song.title.isBlank() || song.artist.isBlank() || !isOnline() || wordLyricsProviders.isEmpty()) {
            return null
        }
        val query = LyricsLookupQuery(
            title = song.title,
            artist = song.artist,
            album = song.album,
            durationMs = song.duration
        )
        var bestResult: LyricsFetchResult? = null
        for (provider in wordLyricsProviders) {
            val candidate = try {
                provider.fetchLyrics(query)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: continue
            if (!candidate.lyrics.hasDisplayableLines()) continue
            if (bestResult == null || candidate.lyrics.syncQuality.rank > bestResult.lyrics.syncQuality.rank) {
                bestResult = candidate
            }
            if (bestResult.lyrics.syncQuality == LyricsSyncQuality.WORD_SYNCED) {
                return bestResult
            }
        }
        return bestResult
    }

    suspend fun lookupLrclib(song: SongEntity): LyricsFetchResult? =
        (executeLrclibLookup(song) as? LookupResult.Success)?.result

    private suspend fun executeLrclibLookup(song: SongEntity): LookupResult? {
        if (song.title.isBlank() || song.artist.isBlank() || !isOnline()) return null
        return withTimeoutOrNull(5_000L) {
            try {
                val exact = try {
                    api.getLyrics(song.title, song.artist, song.album, (song.duration + 500L) / 1_000L)
                        .use { recordAdapter.fromJson(it.string()) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // An exact miss is expected; the bounded search can still find variants.
                }
                val exactCandidate = exact?.takeIf { matches(it, song) }?.let(::recordToFetchResult)
                val bestCandidate = if (exactCandidate != null && exactCandidate.lyrics.isSynchronized) {
                    exactCandidate
                } else {
                    val searchCandidate = findSearchMatch(song)?.let(::recordToFetchResult)
                    pickBestResult(exactCandidate, searchCandidate)
                }
                LookupResult.Success(bestCandidate)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                LookupResult.Failure
            }
        }
    }

    suspend fun fetchFromLrclib(song: SongEntity, identity: LyricsCacheIdentity): SyncedLyrics? {
        if (song.title.isBlank() || song.artist.isBlank() || !isOnline()) return null
        val previousLookup = cacheDao.get(identity.cacheKey)
        if (previousLookup != null && previousLookup.plainLyrics.isNullOrBlank() && previousLookup.syncedLyrics.isNullOrBlank() &&
            System.currentTimeMillis() - previousLookup.fetchedAtEpochMs < NEGATIVE_CACHE_TTL_MS
        ) return null
        val lookup = executeLrclibLookup(song)
        if (lookup == null || lookup === LookupResult.Failure) return null
        val result = (lookup as LookupResult.Success).result
        if (result == null || !result.lyrics.hasDisplayableLines()) {
            recordMiss(identity)
            return null
        }
        return save(identity, result.lyrics, result.plainFallback)
    }

    suspend fun recordLookupMiss(
        identity: LyricsCacheIdentity,
        checkedAtEpochMs: Long = System.currentTimeMillis()
    ) {
        recordMiss(identity, checkedAtEpochMs)
    }

    private suspend fun recordMiss(identity: LyricsCacheIdentity, checkedAtEpochMs: Long? = null) {
        val existing = cacheDao.get(identity.cacheKey)
        if (existing?.asLyrics() != null) return
        val now = System.currentTimeMillis()
        val miss = LyricsCacheEntity(
            cacheKey = identity.cacheKey,
            plainLyrics = null,
            syncedLyrics = null,
            fetchedAtEpochMs = now,
            wordSyncCheckedAtEpochMs = checkedAtEpochMs
        )
        if (identity.localFileIdentity != null) cacheDao.putLocalOnly(miss, identity.localFileIdentity) else cacheDao.put(miss)
    }

    suspend fun save(
        identity: LyricsCacheIdentity,
        lyrics: SyncedLyrics,
        plainFallback: String? = null,
        wordSyncCheckedAtEpochMs: Long? = null
    ): SyncedLyrics {
        val fields = lyrics.toLyricsCacheFields()
        val existing = cacheDao.get(identity.cacheKey)
        val plain = plainFallback?.takeIf(String::isNotBlank) ?: fields.first ?: existing?.plainLyrics
        if (plain.isNullOrBlank() && fields.second.isNullOrBlank()) return lyrics
        val existingLyrics = existing?.asLyrics()
        val existingRank = existingLyrics?.let(::qualityRank) ?: -1
        val incomingRank = qualityRank(lyrics)
        val effectiveCheckedAt = wordSyncCheckedAtEpochMs
            ?: if (lyrics.syncQuality == LyricsSyncQuality.WORD_SYNCED) System.currentTimeMillis() else existing?.wordSyncCheckedAtEpochMs

        if (existing == null || incomingRank > existingRank) {
            val entry = LyricsCacheEntity(
                cacheKey = identity.cacheKey,
                plainLyrics = plain,
                syncedLyrics = fields.second,
                fetchedAtEpochMs = System.currentTimeMillis(),
                wordSyncCheckedAtEpochMs = effectiveCheckedAt
            )
            if (identity.localFileIdentity != null) {
                cacheDao.putLocalOnly(entry, identity.localFileIdentity)
            } else {
                cacheDao.put(entry)
            }
        } else {
            if (wordSyncCheckedAtEpochMs != null && existing.wordSyncCheckedAtEpochMs != wordSyncCheckedAtEpochMs) {
                cacheDao.markWordSyncChecked(identity.cacheKey, wordSyncCheckedAtEpochMs)
            }
            if (identity.localFileIdentity != null) {
                cacheDao.putFileReference(LyricsCacheFileEntity(identity.localFileIdentity, identity.cacheKey))
            }
        }
        return existingLyrics?.takeIf { existingRank >= incomingRank } ?: lyrics
    }

    suspend fun cleanupConfirmedLocalFile(fileIdentity: String) {
        cacheDao.cleanupFileReference(fileIdentity)
    }

    private suspend fun findSearchMatch(song: SongEntity): LrclibRecord? {
        val results = api.searchLyrics(song.title, song.artist).use { recordsAdapter.fromJson(it.string()).orEmpty() }
        return results
            .filter { matches(it, song) }
            .maxByOrNull { recordToFetchResult(it)?.lyrics?.syncQuality?.rank ?: -1 }
    }

    private fun recordToFetchResult(record: LrclibRecord): LyricsFetchResult? {
        val (plain, synced) = lyricsFields(record)
        val parsedSynced = parseLyricsText(synced)
        val parsedPlain = parseLyricsText(plain)
        val best = pickBestLyrics(parsedSynced, parsedPlain) ?: return null
        return LyricsFetchResult(lyrics = best, plainFallback = plain)
    }

    private fun pickBestResult(first: LyricsFetchResult?, second: LyricsFetchResult?): LyricsFetchResult? {
        if (first == null) return second
        if (second == null) return first
        return if (second.lyrics.syncQuality.rank > first.lyrics.syncQuality.rank) second else first
    }

    private fun matches(record: LrclibRecord, song: SongEntity): Boolean {
        val resultDurationMs = record.duration?.let { (it * 1_000.0).toLong() }
        return lrclibResultMatches(song, record.trackName.orEmpty(), record.artistName.orEmpty(), resultDurationMs)
    }

    private fun lyricsFields(record: LrclibRecord): Pair<String?, String?> {
        return record.plainLyrics?.takeUnless(String::isBlank) to record.syncedLyrics?.takeUnless(String::isBlank)
    }

    private fun LyricsCacheEntity.asLyrics(): SyncedLyrics? {
        val parsedSynced = syncedLyrics?.let(::parseLyricsText)
        return pickBestLyrics(parsedSynced, plainLyrics?.let(::parseLyricsText)) ?: parsedSynced
    }

    fun isOnline(): Boolean {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun qualityRank(lyrics: SyncedLyrics): Int = lyrics.syncQuality.rank

    private fun legacyCacheKey(song: SongEntity): String? {
        // Older keys stripped parenthesized/bracketed version markers, so they are unsafe for those titles.
        if (legacyNormalize(song.title) != safeNormalize(song.title)) return null
        val source = listOf(song.title, song.artist, song.album, (song.duration / 1_000L).toString())
            .joinToString("\u0000") { legacyNormalize(it) }
        return MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun legacyNormalize(value: String): String = value.lowercase(Locale.ROOT)
        .replace(Regex("\\([^)]*\\)|\\[[^]]*]"), " ")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    private fun safeNormalize(value: String): String = value.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    private companion object {
        const val NEGATIVE_CACHE_TTL_MS = 24L * 60L * 60L * 1_000L
        const val WORD_SYNC_RECHECK_TTL_MS = 7L * 24L * 60L * 60L * 1_000L
    }

    private sealed interface LookupResult {
        data class Success(val result: LyricsFetchResult?) : LookupResult
        data object Failure : LookupResult
    }
}