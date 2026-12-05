package com.necroware.terminusplayer.data.repository.enrichment

import android.content.Context
import androidx.room.withTransaction
import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.coil.inspectLocalAudioArtwork
import com.necroware.terminusplayer.data.api.metadata.AcoustIdApiService
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveApiService
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzApiService
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzArtist
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzArtistCredit
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecording
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRelease
import com.necroware.terminusplayer.data.database.TerminusDatabase
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.PendingEnrichmentSuggestionRow
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.model.isDisplayableArtworkUri
import com.necroware.terminusplayer.data.model.lyricsCacheIdentity
import com.necroware.terminusplayer.data.model.sqliteQueryBatches
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.repository.MusicRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.IOException
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.math.min

interface LocalArtworkInspector {
    fun inspectLocalArtwork(uriString: String): LocalArtworkDimensions
}

@Singleton
class AndroidLocalArtworkInspector @Inject constructor(
    @ApplicationContext private val context: Context
) : LocalArtworkInspector {
    override fun inspectLocalArtwork(uriString: String): LocalArtworkDimensions =
        inspectLocalAudioArtwork(context, uriString)
}

interface EnrichmentTransactionRunner {
    suspend fun <T> runInTransaction(block: suspend () -> T): T
}

@Singleton
class RoomEnrichmentTransactionRunner @Inject constructor(
    private val database: TerminusDatabase
) : EnrichmentTransactionRunner {
    override suspend fun <T> runInTransaction(block: suspend () -> T): T =
        database.withTransaction(block)
}

/**
 * Central coordinator for metadata analysis, confidence-based MusicBrainz/AcoustID matching,
 * Cover Art Archive quality-assessed artwork resolution, and unified lyrics caching.
 */
@Singleton
open class MetadataEnrichmentRepository @Inject constructor(
    private val songDao: SongDao,
    private val enrichmentDao: MetadataEnrichmentDao,
    private val lyricsCacheDao: LyricsCacheDao,
    private val musicBrainzApi: MusicBrainzApiService,
    private val coverArtArchiveApi: CoverArtArchiveApiService,
    private val acoustIdApi: AcoustIdApiService,
    private val audioFingerprintProvider: AudioFingerprintProvider,
    private val acoustIdConfig: AcoustIdConfig,
    private val artworkQualityAssessor: ArtworkQualityAssessor,
    private val localArtworkInspector: LocalArtworkInspector,
    private val transactionRunner: EnrichmentTransactionRunner,
    private val musicRepositoryProvider: Provider<MusicRepository>,
    private val systemNetworkState: SystemNetworkState,
    private val acoustIdKeyResolver: AcoustIdKeyResolver = AcoustIdKeyResolver { acoustIdConfig.resolveClientKey() },
    private val localAudioTagUpdater: LocalAudioTagUpdater = NoOpLocalAudioTagUpdater
) {
    private val musicBrainzRateLimitMutex = Mutex()
    private var lastMusicBrainzCallMs: Long = 0L
    private val acoustIdRateLimitMutex = Mutex()
    private var lastAcoustIdCallMs: Long = 0L
    private val albumCache = AlbumLookupCache()
    private val _activeSongIds = MutableStateFlow<Set<String>>(emptySet())
    val activeSongIds: StateFlow<Set<String>> = _activeSongIds.asStateFlow()

    fun fingerprintingAvailability(): Pair<Boolean, String?> =
        audioFingerprintProvider.isAvailable to audioFingerprintProvider.unavailableReason

    internal fun albumCacheSize(): Int = albumCache.size()
    internal fun clearAlbumCache() = albumCache.clear()

    private data class ResolvedAlbumAndMatch(
        val match: ScoredRecordingMatch,
        val chosenRelease: MusicBrainzRelease?,
        val assessedArtwork: AssessedArtwork?
    )

    private data class LyricsOutcome(
        val lyricsStatus: String,
        val lyricsCached: Boolean,
        val lyricsError: Exception?
    )

    fun observeEnrichment(songId: String): Flow<MetadataEnrichmentEntity?> = enrichmentDao.observe(songId)

    fun observePendingSongIds(): Flow<List<String>> = enrichmentDao.observePendingSongIds()

    private data class ArtworkInspectionResult(
        val hasAcceptableArtwork: Boolean,
        val width: Int = 0,
        val height: Int = 0,
        val qualityScore: Double = 0.0
    )

    private data class LyricsCacheEvaluation(
        val status: String,
        val needsLookup: Boolean
    )

    suspend fun analyzeSong(songId: String): MetadataAnalysis? = withContext(Dispatchers.IO) {
        val song = songDao.getById(songId) ?: return@withContext null
        val existing = enrichmentDao.get(songId)
        analyzeSongInternal(song, existing).first
    }

    open suspend fun enrichSong(songId: String, force: Boolean = false): EnrichmentOutcome =
        enrichSongWithPreloaded(
            songId = songId,
            force = force,
            preloadedSong = null,
            preloadedExisting = null,
            hasPreloadedExisting = false
        )

    private suspend fun enrichSongWithPreloaded(
        songId: String,
        force: Boolean,
        preloadedSong: SongEntity?,
        preloadedExisting: MetadataEnrichmentEntity?,
        hasPreloadedExisting: Boolean
    ): EnrichmentOutcome = withContext(Dispatchers.IO) {
        val song = preloadedSong ?: songDao.getById(songId)
            ?: return@withContext EnrichmentOutcome.Skipped(songId, "Song no longer exists")
        val existing = if (hasPreloadedExisting) preloadedExisting else enrichmentDao.get(songId)
        val now = System.currentTimeMillis()
        val initialSignature = MetadataFieldValidator.sourceSignature(song)

        if (!force && existing != null) {
            val nextRetry = existing.nextRetryAfterEpochMs
            if (nextRetry != null && now < nextRetry && existing.status == MetadataEnrichmentEntity.STATUS_FAILED) {
                return@withContext EnrichmentOutcome.Skipped(songId, "Retry backoff active")
            }
            if (existing.lastMetadataSignature == initialSignature) {
                if (existing.status == MetadataEnrichmentEntity.STATUS_SKIPPED_LOW_CONFIDENCE &&
                    !needsLyricsOnlyCheck(song, existing)
                ) {
                    return@withContext EnrichmentOutcome.Skipped(songId, "Unchanged low-confidence track")
                }
                if (existing.status == MetadataEnrichmentEntity.STATUS_ENRICHED) {
                    val (analysisCheck, _) = analyzeSongInternal(song, existing)
                    if (!analysisCheck.needsAnyEnrichment) {
                        return@withContext EnrichmentOutcome.Skipped(songId, "Already enriched")
                    }
                }
            }
        }

        val (analysis, lyricsEval) = analyzeSongInternal(song, existing)
        if (!analysis.needsAnyEnrichment) {
            transactionRunner.runInTransaction {
                val currentSong = songDao.getById(songId) ?: return@runInTransaction
                val currentExisting = enrichmentDao.get(songId)
                enrichmentDao.upsert(
                    (currentExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                        status = if (currentExisting?.status == MetadataEnrichmentEntity.STATUS_SKIPPED_LOW_CONFIDENCE) {
                            MetadataEnrichmentEntity.STATUS_SKIPPED_LOW_CONFIDENCE
                        } else {
                            MetadataEnrichmentEntity.STATUS_ENRICHED
                        },
                        lyricsStatus = lyricsEval.status,
                        artworkWidth = analysis.existingArtworkWidth.takeIf { it > 0 } ?: currentExisting?.artworkWidth,
                        artworkHeight = analysis.existingArtworkHeight.takeIf { it > 0 } ?: currentExisting?.artworkHeight,
                        artworkQualityScore = analysis.existingArtworkScore.takeIf { it > 0.0 } ?: currentExisting?.artworkQualityScore,
                        lastMetadataSignature = MetadataFieldValidator.sourceSignature(currentSong),
                        enrichedAtEpochMs = currentExisting?.enrichedAtEpochMs ?: now,
                        nextRetryAfterEpochMs = null,
                        lastError = null,
                        updatedAtEpochMs = now
                    )
                )
            }
            return@withContext EnrichmentOutcome.Skipped(songId, "Metadata already complete")
        }

        _activeSongIds.update { it + songId }
        try {
            return@withContext enrichSongInternal(
                songId = songId,
                song = song,
                existing = existing,
                analysis = analysis,
                lyricsEval = lyricsEval,
                initialSignature = initialSignature,
                now = now
            )
        } finally {
            _activeSongIds.update { it - songId }
        }
    }

    private suspend fun enrichSongInternal(
        songId: String,
        song: SongEntity,
        existing: MetadataEnrichmentEntity?,
        analysis: MetadataAnalysis,
        lyricsEval: LyricsCacheEvaluation,
        initialSignature: String,
        now: Long
    ): EnrichmentOutcome = coroutineScope {
        val wasOnlineAtStart = systemNetworkState.isOnline.value
        var lyricsStatus = lyricsEval.status
        var lyricsCached = false
        var lyricsError: Exception? = null

        if (!analysis.needsRemoteMetadata) {
            if (analysis.needsLyrics) {
                val res = resolveLyricsAttempt(songId, lyricsEval.status)
                lyricsStatus = res.lyricsStatus
                lyricsCached = res.lyricsCached
                lyricsError = res.lyricsError
            }
            val isOfflinePending = !wasOnlineAtStart && lyricsStatus == MetadataEnrichmentEntity.LYRICS_NOT_CHECKED
            val finalStatus = when {
                lyricsError != null -> MetadataEnrichmentEntity.STATUS_FAILED
                isOfflinePending -> MetadataEnrichmentEntity.STATUS_PENDING
                lyricsStatus == MetadataEnrichmentEntity.LYRICS_CACHED -> MetadataEnrichmentEntity.STATUS_ENRICHED
                else -> MetadataEnrichmentEntity.STATUS_PARTIAL
            }
            val nextAttempt = if (lyricsError != null) (existing?.attemptCount ?: 0) + 1 else (existing?.attemptCount ?: 0)
            transactionRunner.runInTransaction {
                val currentSong = songDao.getById(songId) ?: return@runInTransaction
                val currentExisting = enrichmentDao.get(songId)
                enrichmentDao.upsert(
                    (currentExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                        status = finalStatus,
                        matchSource = currentExisting?.matchSource ?: if (lyricsCached) MetadataEnrichmentEntity.SOURCE_LRCLIB else null,
                        lyricsStatus = lyricsStatus,
                        attemptCount = nextAttempt,
                        lastError = lyricsError?.message,
                        lastMetadataSignature = MetadataFieldValidator.sourceSignature(currentSong),
                        enrichedAtEpochMs = if (finalStatus == MetadataEnrichmentEntity.STATUS_ENRICHED) now else currentExisting?.enrichedAtEpochMs,
                        nextRetryAfterEpochMs = lyricsError?.let { now + retryBackoffMs(nextAttempt) },
                        updatedAtEpochMs = now
                    )
                )
            }
            return@coroutineScope when {
                lyricsError != null -> EnrichmentOutcome.DeferredRetry(songId, lyricsError.message ?: "Lyrics network error")
                isOfflinePending -> EnrichmentOutcome.DeferredOffline(songId, "Device offline; lyrics pending network")
                else -> EnrichmentOutcome.Enriched(songId, finalStatus, existing?.matchConfidence ?: 1.0, emptySet(), lyricsCached)
            }
        }

        if (!systemNetworkState.isOnline.value) {
            // Offline local inspection only (embedded lyrics / .lrc), without consuming retry attempts.
            if (analysis.needsLyrics) {
                val res = resolveLyricsAttempt(songId, lyricsEval.status)
                lyricsStatus = res.lyricsStatus
            }
            transactionRunner.runInTransaction {
                val currentSong = songDao.getById(songId) ?: return@runInTransaction
                val currentExisting = enrichmentDao.get(songId)
                enrichmentDao.upsert(
                    (currentExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                        status = MetadataEnrichmentEntity.STATUS_PENDING,
                        lyricsStatus = lyricsStatus,
                        artworkWidth = analysis.existingArtworkWidth.takeIf { it > 0 } ?: currentExisting?.artworkWidth,
                        artworkHeight = analysis.existingArtworkHeight.takeIf { it > 0 } ?: currentExisting?.artworkHeight,
                        artworkQualityScore = analysis.existingArtworkScore.takeIf { it > 0.0 } ?: currentExisting?.artworkQualityScore,
                        lastMetadataSignature = MetadataFieldValidator.sourceSignature(currentSong),
                        nextRetryAfterEpochMs = null,
                        updatedAtEpochMs = now
                    )
                )
            }
            return@coroutineScope EnrichmentOutcome.DeferredOffline(songId, "Device offline")
        }

        // Launch lyrics concurrently only when track title & artist are already valid;
        // otherwise wait until MusicBrainz/AcoustID resolves core tags first.
        // In all cases, lyrics errors never block metadata or artwork persistence.
        val concurrentLyrics = if (analysis.needsLyrics && !analysis.needsTitle && !analysis.needsArtist) {
            async { resolveLyricsAttempt(songId, lyricsEval.status) }
        } else null

        // Step 2 & 3: Album-cached / rate-limited AcoustID + MusicBrainz + CAA resolution (outside transaction).
        return@coroutineScope try {
            val resolved = resolveBestMatchAndArtwork(song, analysis)
            if (concurrentLyrics != null) {
                val lyrRes = concurrentLyrics.await()
                lyricsStatus = lyrRes.lyricsStatus
                lyricsCached = lyrRes.lyricsCached
                lyricsError = lyrRes.lyricsError
            }

            if (resolved == null) {
                if (analysis.needsLyrics && concurrentLyrics == null) {
                    val lyrRes = resolveLyricsAttempt(songId, lyricsEval.status)
                    lyricsStatus = lyrRes.lyricsStatus
                    lyricsCached = lyrRes.lyricsCached
                }
                val status = if (lyricsCached) MetadataEnrichmentEntity.STATUS_PARTIAL else MetadataEnrichmentEntity.STATUS_NOT_FOUND
                transactionRunner.runInTransaction {
                    val currentSong = songDao.getById(songId) ?: return@runInTransaction
                    val currentExisting = enrichmentDao.get(songId)
                    enrichmentDao.upsert(
                        (currentExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                            status = status,
                            lyricsStatus = lyricsStatus,
                            attemptCount = (currentExisting?.attemptCount ?: 0) + 1,
                            lastError = null,
                            lastMetadataSignature = MetadataFieldValidator.sourceSignature(currentSong),
                            nextRetryAfterEpochMs = null,
                            updatedAtEpochMs = now
                        )
                    )
                }
                return@coroutineScope EnrichmentOutcome.Enriched(songId, status, 0.0, emptySet(), lyricsCached)
            }

            val bestMatch = resolved.match
            if (bestMatch.confidence < MetadataMatchingScorer.CONFIDENCE_THRESHOLD_SUPPLEMENTAL) {
                val status = MetadataEnrichmentEntity.STATUS_SKIPPED_LOW_CONFIDENCE
                val reason = "Match confidence ${"%.2f".format(bestMatch.confidence)} below supplemental threshold"
                transactionRunner.runInTransaction {
                    val currentSong = songDao.getById(songId) ?: return@runInTransaction
                    val currentExisting = enrichmentDao.get(songId)
                    enrichmentDao.upsert(
                        (currentExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                            status = status,
                            matchSource = bestMatch.matchSource,
                            matchConfidence = bestMatch.confidence,
                            musicBrainzRecordingId = bestMatch.recording.id,
                            musicBrainzReleaseId = bestMatch.release?.id,
                            acoustId = bestMatch.acoustId,
                            lyricsStatus = lyricsStatus,
                            suggestionStatus = MetadataEnrichmentEntity.SUGGESTION_NONE,
                            suggestedTitle = null,
                            suggestedArtist = null,
                            suggestedAlbum = null,
                            suggestedYear = null,
                            suggestedArtworkUrl = null,
                            suggestionConfidence = null,
                            decisionReason = reason,
                            lastMetadataSignature = MetadataFieldValidator.sourceSignature(currentSong),
                            nextRetryAfterEpochMs = null,
                            updatedAtEpochMs = now
                        )
                    )
                }
                return@coroutineScope EnrichmentOutcome.Skipped(songId, "Low confidence (${"%.2f".format(bestMatch.confidence)})")
            }

            val chosenRelease = resolved.chosenRelease
            val assessedArtwork = resolved.assessedArtwork

            val candidateTitle = bestMatch.recording.title?.trim()?.takeIf { it.isNotBlank() }
            val candidateArtist = MetadataMatchingScorer.formatArtistCredit(bestMatch.recording).takeIf { it.isNotBlank() }
            val candidateAlbum = chosenRelease?.title?.trim()?.takeIf { it.isNotBlank() }
            val candidateYear = MetadataMatchingScorer.extractReleaseYear(bestMatch.recording, chosenRelease)

            // Step 4: Optimistic concurrency guard inside a short Room transaction so we never
            // overwrite newer metadata written by syncLibrary() or a concurrent manual edit.
            val invalidatedArtUris = linkedSetOf<String>()
            val commitResult = transactionRunner.runInTransaction {
                val latestSong = songDao.getById(songId) ?: return@runInTransaction null
                val latestExisting = enrichmentDao.get(songId)
                val latestProtected = latestExisting?.manuallyEditedFieldSet().orEmpty()
                val latestSig = MetadataFieldValidator.sourceSignature(latestSong)
                val concurrentlyChanged = latestSig != initialSignature

                val allowCoreFill = bestMatch.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL
                val allowCorrection = bestMatch.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_CORRECTION
                val updatedFields = linkedSetOf<String>()

                val latestTitleInvalid = MetadataFieldValidator.isMissingOrInvalidTitle(latestSong.title)
                val (newTitle, suggestedTitle) = resolveTextField(
                    fieldName = MetadataEnrichmentEntity.FIELD_TITLE,
                    currentValue = latestSong.title,
                    candidateValue = candidateTitle,
                    isInvalid = latestTitleInvalid,
                    needsField = analysis.needsTitle,
                    protectedFields = latestProtected,
                    concurrentlyChanged = concurrentlyChanged,
                    allowCoreFill = allowCoreFill,
                    allowCorrection = allowCorrection,
                    updatedFields = updatedFields
                )

                val latestArtistInvalid = MetadataFieldValidator.isMissingOrInvalidArtist(latestSong.artist)
                val (newArtist, suggestedArtist) = resolveTextField(
                    fieldName = MetadataEnrichmentEntity.FIELD_ARTIST,
                    currentValue = latestSong.artist,
                    candidateValue = candidateArtist,
                    isInvalid = latestArtistInvalid,
                    needsField = analysis.needsArtist,
                    protectedFields = latestProtected,
                    concurrentlyChanged = concurrentlyChanged,
                    allowCoreFill = allowCoreFill,
                    allowCorrection = allowCorrection,
                    updatedFields = updatedFields
                )

                val latestAlbumInvalid = MetadataFieldValidator.isMissingOrInvalidAlbum(latestSong.album)
                val (newAlbum, suggestedAlbum) = resolveTextField(
                    fieldName = MetadataEnrichmentEntity.FIELD_ALBUM,
                    currentValue = latestSong.album,
                    candidateValue = candidateAlbum,
                    isInvalid = latestAlbumInvalid,
                    needsField = analysis.needsAlbum,
                    protectedFields = latestProtected,
                    concurrentlyChanged = concurrentlyChanged,
                    allowCoreFill = allowCoreFill,
                    allowCorrection = allowCorrection,
                    updatedFields = updatedFields
                )

                val latestYearInvalid = MetadataFieldValidator.isMissingOrInvalidYear(latestSong.year)
                val newYear = if (
                    MetadataEnrichmentEntity.FIELD_YEAR !in latestProtected &&
                    candidateYear != null &&
                    latestYearInvalid &&
                    bestMatch.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_SUPPLEMENTAL
                ) {
                    updatedFields += MetadataEnrichmentEntity.FIELD_YEAR
                    candidateYear
                } else latestSong.year

                val artworkChangedConcurrently = latestSong.artworkUri != song.artworkUri
                val newArtworkUri = if (
                    MetadataEnrichmentEntity.FIELD_ARTWORK !in latestProtected &&
                    !artworkChangedConcurrently &&
                    analysis.needsArtwork &&
                    assessedArtwork != null &&
                    assessedArtwork.qualityScore > analysis.existingArtworkScore
                ) {
                    updatedFields += MetadataEnrichmentEntity.FIELD_ARTWORK
                    assessedArtwork.url
                } else latestSong.artworkUri

                if (updatedFields.isNotEmpty()) {
                    songDao.applyEnrichedMetadata(
                        songId = songId,
                        title = newTitle,
                        artist = newArtist,
                        album = newAlbum,
                        year = newYear,
                        artworkUri = newArtworkUri
                    )
                }

                val postSong = latestSong.copy(
                    title = newTitle,
                    artist = newArtist,
                    album = newAlbum,
                    year = newYear,
                    artworkUri = newArtworkUri
                )
                val postSignature = MetadataFieldValidator.sourceSignature(postSong)
                val stillMissingCore = MetadataFieldValidator.isMissingOrInvalidTitle(postSong.title) ||
                    MetadataFieldValidator.isMissingOrInvalidArtist(postSong.artist) ||
                    MetadataFieldValidator.isMissingOrInvalidAlbum(postSong.album) ||
                    MetadataFieldValidator.isMissingOrInvalidYear(postSong.year)
                val finalStatus = if (!stillMissingCore && lyricsStatus == MetadataEnrichmentEntity.LYRICS_CACHED) {
                    MetadataEnrichmentEntity.STATUS_ENRICHED
                } else {
                    MetadataEnrichmentEntity.STATUS_PARTIAL
                }

                val hasPendingSuggestions = listOfNotNull(suggestedTitle, suggestedArtist, suggestedAlbum).isNotEmpty()
                val nextSuggestionStatus = if (hasPendingSuggestions) {
                    MetadataEnrichmentEntity.SUGGESTION_PENDING_REVIEW
                } else {
                    MetadataEnrichmentEntity.SUGGESTION_NONE
                }
                val confText = "%.2f".format(bestMatch.confidence)
                val reason = buildString {
                    if (updatedFields.isNotEmpty()) {
                        val action = if (analysis.hasSuspiciousMetadata) "Corrected suspicious metadata" else "Applied enriched fields"
                        append("$action (${updatedFields.joinToString(",")}) at confidence=$confText")
                    } else {
                        append("No automatic overwrite at confidence=$confText")
                    }
                    if (hasPendingSuggestions) {
                        val held = listOfNotNull(
                            suggestedTitle?.let { MetadataEnrichmentEntity.FIELD_TITLE },
                            suggestedArtist?.let { MetadataEnrichmentEntity.FIELD_ARTIST },
                            suggestedAlbum?.let { MetadataEnrichmentEntity.FIELD_ALBUM }
                        )
                        append("; pending review (${held.joinToString(",")}) < required threshold")
                    }
                }

                enrichmentDao.upsert(
                    (latestExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                        status = finalStatus,
                        matchSource = bestMatch.matchSource,
                        matchConfidence = bestMatch.confidence,
                        musicBrainzRecordingId = bestMatch.recording.id,
                        musicBrainzReleaseId = chosenRelease?.id,
                        acoustId = bestMatch.acoustId,
                        enrichedTitle = if (MetadataEnrichmentEntity.FIELD_TITLE in updatedFields) newTitle else latestExisting?.enrichedTitle,
                        enrichedArtist = if (MetadataEnrichmentEntity.FIELD_ARTIST in updatedFields) newArtist else latestExisting?.enrichedArtist,
                        enrichedAlbum = if (MetadataEnrichmentEntity.FIELD_ALBUM in updatedFields) newAlbum else latestExisting?.enrichedAlbum,
                        enrichedYear = if (MetadataEnrichmentEntity.FIELD_YEAR in updatedFields) newYear else latestExisting?.enrichedYear,
                        enrichedArtworkUrl = assessedArtwork?.url ?: latestExisting?.enrichedArtworkUrl,
                        artworkWidth = assessedArtwork?.width ?: analysis.existingArtworkWidth.takeIf { it > 0 } ?: latestExisting?.artworkWidth,
                        artworkHeight = assessedArtwork?.height ?: analysis.existingArtworkHeight.takeIf { it > 0 } ?: latestExisting?.artworkHeight,
                        artworkQualityScore = assessedArtwork?.qualityScore ?: analysis.existingArtworkScore.takeIf { it > 0.0 } ?: latestExisting?.artworkQualityScore,
                        lyricsStatus = lyricsStatus,
                        attemptCount = (latestExisting?.attemptCount ?: 0) + 1,
                        lastError = null,
                        lastMetadataSignature = postSignature,
                        enrichedAtEpochMs = now,
                        nextRetryAfterEpochMs = null,
                        updatedAtEpochMs = now,
                        suggestionStatus = nextSuggestionStatus,
                        suggestedTitle = suggestedTitle,
                        suggestedArtist = suggestedArtist,
                        suggestedAlbum = suggestedAlbum,
                        suggestedYear = if (hasPendingSuggestions && MetadataEnrichmentEntity.FIELD_YEAR !in updatedFields) candidateYear else null,
                        suggestedArtworkUrl = if (hasPendingSuggestions && MetadataEnrichmentEntity.FIELD_ARTWORK !in updatedFields) assessedArtwork?.url else null,
                        suggestionConfidence = if (hasPendingSuggestions) bestMatch.confidence else null,
                        decisionReason = reason
                    )
                )
                if (MetadataEnrichmentEntity.FIELD_ARTWORK in updatedFields) {
                    invalidatedArtUris += listOfNotNull(
                        song.artworkUri,
                        latestSong.artworkUri,
                        newArtworkUri,
                        latestSong.uriString,
                        latestSong.downloadedUri,
                        "terminus://$songId",
                        latestSong.navidromeId?.let { "terminus://$it" }
                    )
                }
                MatchCommitResult(
                    finalStatus = finalStatus,
                    updatedFields = updatedFields.toSet(),
                    confidence = bestMatch.confidence,
                    postSong = postSong,
                    protectedFields = latestProtected
                )
            }

            if (commitResult == null) {
                return@coroutineScope EnrichmentOutcome.Skipped(songId, "Song removed concurrently")
            } else {
                if (invalidatedArtUris.isNotEmpty()) {
                    ArtworkInvalidationBus.invalidate(invalidatedArtUris)
                }
                if (commitResult.updatedFields.isNotEmpty()) {
                    val tagWriteResult = localAudioTagUpdater.writeIfEligible(
                        song = commitResult.postSong,
                        updatedFields = commitResult.updatedFields,
                        protectedFields = commitResult.protectedFields
                    )
                    if (tagWriteResult != LocalTagWriteResult.SkippedNoWritableFields) {
                        persistTagWriteStatus(songId, tagWriteResult.status)
                    }
                }
                var reportedStatus = commitResult.finalStatus
                if (analysis.needsLyrics && concurrentLyrics == null) {
                    // Resolve lyrics non-blocking using newly committed title/artist tags.
                    val postLyrics = resolveLyricsAttempt(songId, lyricsStatus)
                    lyricsCached = postLyrics.lyricsCached
                    lyricsStatus = postLyrics.lyricsStatus
                    if (lyricsStatus != MetadataEnrichmentEntity.LYRICS_NOT_CHECKED) {
                        transactionRunner.runInTransaction {
                            val postExisting = enrichmentDao.get(songId) ?: return@runInTransaction
                            val latestSong = songDao.getById(songId) ?: return@runInTransaction
                            val postComplete = !MetadataFieldValidator.isMissingOrInvalidTitle(latestSong.title) &&
                                !MetadataFieldValidator.isMissingOrInvalidArtist(latestSong.artist) &&
                                !MetadataFieldValidator.isMissingOrInvalidAlbum(latestSong.album) &&
                                !MetadataFieldValidator.isMissingOrInvalidYear(latestSong.year)
                            val updatedStatus = if (postComplete && lyricsStatus == MetadataEnrichmentEntity.LYRICS_CACHED) {
                                MetadataEnrichmentEntity.STATUS_ENRICHED
                            } else {
                                postExisting.status
                            }
                            reportedStatus = updatedStatus
                            enrichmentDao.upsert(
                                postExisting.copy(
                                    status = updatedStatus,
                                    lyricsStatus = lyricsStatus,
                                    updatedAtEpochMs = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
                return@coroutineScope EnrichmentOutcome.Enriched(songId, reportedStatus, commitResult.confidence, commitResult.updatedFields, lyricsCached)
            }
        } catch (e: CancellationException) {
            concurrentLyrics?.cancel()
            throw e
        } catch (e: Exception) {
            concurrentLyrics?.cancel()
            val retryable = isRetryableNetworkError(e)
            val isOfflineNow = !systemNetworkState.isOnline.value && e is IOException
            if (isOfflineNow) {
                transactionRunner.runInTransaction {
                    val currentSong = songDao.getById(songId) ?: return@runInTransaction
                    val currentExisting = enrichmentDao.get(songId)
                    enrichmentDao.upsert(
                        (currentExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                            status = MetadataEnrichmentEntity.STATUS_PENDING,
                            lyricsStatus = lyricsStatus,
                            lastMetadataSignature = MetadataFieldValidator.sourceSignature(currentSong),
                            nextRetryAfterEpochMs = null,
                            updatedAtEpochMs = now
                        )
                    )
                }
                EnrichmentOutcome.DeferredOffline(songId, e.message ?: "Connection lost")
            } else {
                transactionRunner.runInTransaction {
                    val currentSong = songDao.getById(songId) ?: return@runInTransaction
                    val currentExisting = enrichmentDao.get(songId)
                    val nextAttempt = (currentExisting?.attemptCount ?: 0) + 1
                    enrichmentDao.upsert(
                        (currentExisting ?: MetadataEnrichmentEntity(songId = songId)).copy(
                            status = MetadataEnrichmentEntity.STATUS_FAILED,
                            lyricsStatus = lyricsStatus,
                            attemptCount = nextAttempt,
                            lastError = e.message,
                            lastMetadataSignature = MetadataFieldValidator.sourceSignature(currentSong),
                            nextRetryAfterEpochMs = if (retryable) now + retryBackoffMs(nextAttempt) else null,
                            updatedAtEpochMs = now
                        )
                    )
                }
                if (retryable) {
                    EnrichmentOutcome.DeferredRetry(songId, e.message ?: "Retryable metadata lookup failure")
                } else {
                    EnrichmentOutcome.Failed(songId, e.message ?: "Metadata lookup failed")
                }
            }
        }
    }

    open suspend fun enrichBatch(
        songIds: List<String>? = null,
        limit: Int = DEFAULT_BATCH_LIMIT,
        force: Boolean = false,
        prioritizeMissingLyrics: Boolean = false
    ): BatchEnrichmentResult = withContext(Dispatchers.IO) {
        val targetIds = if (songIds != null) {
            songIds.distinct().take(limit.coerceAtLeast(1))
        } else {
            findCandidateSongIds(limit = limit.coerceAtLeast(1), prioritizeMissingLyrics = prioritizeMissingLyrics)
        }
        if (targetIds.isEmpty()) {
            return@withContext BatchEnrichmentResult(0, 0, 0)
        }

        // Batch-prefetch SongEntity and MetadataEnrichmentEntity rows cleanly in 2 SQL IN queries
        // instead of 2N separate per-song queries, falling back only when mocks omit batch DAO stubs.
        val prefetchedSongs = sqliteQueryBatches(targetIds)
            .flatMap { songDao.getByIds(it) }
            .associateBy { it.remoteId }
        val prefetchedEnrichments = sqliteQueryBatches(targetIds)
            .flatMap { enrichmentDao.getBySongIds(it) }
            .associateBy { it.songId }

        val concurrencySemaphore = Semaphore(BATCH_CONCURRENCY)
        val outcomes = coroutineScope {
            targetIds.map { id ->
                async {
                    concurrencySemaphore.withPermit {
                        if (prefetchedSongs.isNotEmpty()) {
                            enrichSongWithPreloaded(
                                songId = id,
                                force = force,
                                preloadedSong = prefetchedSongs[id],
                                preloadedExisting = prefetchedEnrichments[id],
                                hasPreloadedExisting = true
                            )
                        } else {
                            enrichSong(id, force = force)
                        }
                    }
                }
            }.awaitAll()
        }

        var enriched = 0
        var skipped = 0
        val deferredRetryIds = mutableListOf<String>()
        val deferredOfflineIds = mutableListOf<String>()
        val failedIds = mutableListOf<String>()
        outcomes.forEach { outcome ->
            when (outcome) {
                is EnrichmentOutcome.Enriched -> enriched++
                is EnrichmentOutcome.Skipped -> skipped++
                is EnrichmentOutcome.DeferredRetry -> deferredRetryIds += outcome.songId
                is EnrichmentOutcome.DeferredOffline -> deferredOfflineIds += outcome.songId
                is EnrichmentOutcome.Failed -> failedIds += outcome.songId
            }
        }
        BatchEnrichmentResult(
            processed = outcomes.size,
            enriched = enriched,
            skipped = skipped,
            deferredRetryIds = deferredRetryIds,
            deferredOfflineIds = deferredOfflineIds,
            failedIds = failedIds
        )
    }

    /**
     * Persists user-edited metadata and marks those fields protected so background
     * enrichment and future library syncs never overwrite manual edits.
     */
    suspend fun saveManualMetadataEdit(
        songId: String,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        year: Int? = null,
        artworkUri: String? = null,
        markArtworkEdited: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        transactionRunner.runInTransaction {
            val song = songDao.getById(songId) ?: return@runInTransaction null
            val existing = enrichmentDao.get(songId)
            val protected = existing?.manuallyEditedFieldSet()?.toMutableSet() ?: mutableSetOf()

            val updatedTitle = title?.trim()?.takeIf { it.isNotBlank() }?.also {
                protected += MetadataEnrichmentEntity.FIELD_TITLE
            } ?: song.title
            val updatedArtist = artist?.trim()?.takeIf { it.isNotBlank() }?.also {
                protected += MetadataEnrichmentEntity.FIELD_ARTIST
            } ?: song.artist
            val updatedAlbum = album?.trim()?.takeIf { it.isNotBlank() }?.also {
                protected += MetadataEnrichmentEntity.FIELD_ALBUM
            } ?: song.album
            val updatedYear = year?.takeIf { it > 0 }?.also {
                protected += MetadataEnrichmentEntity.FIELD_YEAR
            } ?: song.year
            val updatedArtwork = if (markArtworkEdited) {
                protected += MetadataEnrichmentEntity.FIELD_ARTWORK
                artworkUri
            } else song.artworkUri

            songDao.applyEnrichedMetadata(
                songId = songId,
                title = updatedTitle,
                artist = updatedArtist,
                album = updatedAlbum,
                year = updatedYear,
                artworkUri = updatedArtwork
            )

            val now = System.currentTimeMillis()
            val updatedSong = song.copy(
                title = updatedTitle,
                artist = updatedArtist,
                album = updatedAlbum,
                year = updatedYear,
                artworkUri = updatedArtwork
            )
            enrichmentDao.upsert(
                (existing ?: MetadataEnrichmentEntity(songId = songId)).copy(
                    status = existing?.status ?: MetadataEnrichmentEntity.STATUS_ENRICHED,
                    matchSource = MetadataEnrichmentEntity.SOURCE_MANUAL,
                    manuallyEditedFields = protected.sorted().joinToString(","),
                    manualOverrideAtEpochMs = now,
                    lastMetadataSignature = MetadataFieldValidator.sourceSignature(updatedSong),
                    updatedAtEpochMs = now
                )
            )
            if (markArtworkEdited) {
                listOfNotNull(
                    song.artworkUri,
                    updatedArtwork,
                    song.uriString,
                    song.downloadedUri,
                    "terminus://$songId",
                    song.navidromeId?.let { "terminus://$it" }
                )
            } else emptyList()
        }?.let { invalidated ->
            if (invalidated.isNotEmpty()) ArtworkInvalidationBus.invalidate(invalidated)
            true
        } ?: false
    }

    /** Observes uncertain metadata matches held for optional user confirmation. */
    fun observePendingReviewSuggestions(): Flow<List<PendingEnrichmentSuggestionRow>> =
        enrichmentDao.observePendingSuggestions()

    /**
     * Applies a held uncertain metadata suggestion for [songId], respecting any protected
     * manual edits and propagating tags to writable local audio files if enabled.
     */
    suspend fun acceptEnrichmentSuggestion(songId: String): Boolean = withContext(Dispatchers.IO) {
        val invalidatedArtUris = linkedSetOf<String>()
        val result = transactionRunner.runInTransaction {
            val song = songDao.getById(songId) ?: return@runInTransaction null
            val existing = enrichmentDao.get(songId)
            if (existing == null || existing.suggestionStatus != MetadataEnrichmentEntity.SUGGESTION_PENDING_REVIEW) {
                return@runInTransaction null
            }

            val protected = existing.manuallyEditedFieldSet()
            val updatedFields = linkedSetOf<String>()

            val nextTitle = existing.suggestedTitle?.trim()?.takeIf {
                it.isNotEmpty() && MetadataEnrichmentEntity.FIELD_TITLE !in protected && it != song.title
            }?.also { updatedFields += MetadataEnrichmentEntity.FIELD_TITLE } ?: song.title

            val nextArtist = existing.suggestedArtist?.trim()?.takeIf {
                it.isNotEmpty() && MetadataEnrichmentEntity.FIELD_ARTIST !in protected && it != song.artist
            }?.also { updatedFields += MetadataEnrichmentEntity.FIELD_ARTIST } ?: song.artist

            val nextAlbum = existing.suggestedAlbum?.trim()?.takeIf {
                it.isNotEmpty() && MetadataEnrichmentEntity.FIELD_ALBUM !in protected && it != song.album
            }?.also { updatedFields += MetadataEnrichmentEntity.FIELD_ALBUM } ?: song.album

            val nextYear = existing.suggestedYear?.takeIf {
                it > 0 && MetadataEnrichmentEntity.FIELD_YEAR !in protected && it != song.year
            }?.also { updatedFields += MetadataEnrichmentEntity.FIELD_YEAR } ?: song.year

            val nextArtwork = existing.suggestedArtworkUrl?.trim()?.takeIf {
                it.isNotEmpty() && MetadataEnrichmentEntity.FIELD_ARTWORK !in protected && it != song.artworkUri
            }?.also { updatedFields += MetadataEnrichmentEntity.FIELD_ARTWORK } ?: song.artworkUri

            if (updatedFields.isNotEmpty()) {
                songDao.applyEnrichedMetadata(
                    songId = songId,
                    title = nextTitle,
                    artist = nextArtist,
                    album = nextAlbum,
                    year = nextYear,
                    artworkUri = nextArtwork
                )
            }

            val postSong = song.copy(
                title = nextTitle,
                artist = nextArtist,
                album = nextAlbum,
                year = nextYear,
                artworkUri = nextArtwork
            )
            val now = System.currentTimeMillis()
            val complete = !MetadataFieldValidator.isMissingOrInvalidTitle(postSong.title) &&
                !MetadataFieldValidator.isMissingOrInvalidArtist(postSong.artist) &&
                !MetadataFieldValidator.isMissingOrInvalidAlbum(postSong.album) &&
                !MetadataFieldValidator.isMissingOrInvalidYear(postSong.year) &&
                existing.lyricsStatus == MetadataEnrichmentEntity.LYRICS_CACHED
            val conf = existing.suggestionConfidence ?: existing.matchConfidence

            enrichmentDao.upsert(
                existing.copy(
                    status = if (complete) MetadataEnrichmentEntity.STATUS_ENRICHED else MetadataEnrichmentEntity.STATUS_PARTIAL,
                    enrichedTitle = if (MetadataEnrichmentEntity.FIELD_TITLE in updatedFields) nextTitle else existing.enrichedTitle,
                    enrichedArtist = if (MetadataEnrichmentEntity.FIELD_ARTIST in updatedFields) nextArtist else existing.enrichedArtist,
                    enrichedAlbum = if (MetadataEnrichmentEntity.FIELD_ALBUM in updatedFields) nextAlbum else existing.enrichedAlbum,
                    enrichedYear = if (MetadataEnrichmentEntity.FIELD_YEAR in updatedFields) nextYear else existing.enrichedYear,
                    enrichedArtworkUrl = if (MetadataEnrichmentEntity.FIELD_ARTWORK in updatedFields) nextArtwork else existing.enrichedArtworkUrl,
                    suggestionStatus = MetadataEnrichmentEntity.SUGGESTION_ACCEPTED,
                    decisionReason = "User accepted suggestion (${updatedFields.joinToString(",")}) at confidence=${"%.2f".format(conf)}",
                    lastMetadataSignature = MetadataFieldValidator.sourceSignature(postSong),
                    enrichedAtEpochMs = now,
                    updatedAtEpochMs = now
                )
            )

            if (MetadataEnrichmentEntity.FIELD_ARTWORK in updatedFields) {
                invalidatedArtUris += listOfNotNull(
                    song.artworkUri,
                    nextArtwork,
                    song.uriString,
                    song.downloadedUri,
                    "terminus://$songId",
                    song.navidromeId?.let { "terminus://$it" }
                )
            }

            MatchCommitResult(
                finalStatus = if (complete) MetadataEnrichmentEntity.STATUS_ENRICHED else MetadataEnrichmentEntity.STATUS_PARTIAL,
                updatedFields = updatedFields.toSet(),
                confidence = conf,
                postSong = postSong,
                protectedFields = protected
            )
        } ?: return@withContext false

        if (invalidatedArtUris.isNotEmpty()) {
            ArtworkInvalidationBus.invalidate(invalidatedArtUris)
        }
        if (result.updatedFields.isNotEmpty()) {
            val tagWriteResult = localAudioTagUpdater.writeIfEligible(
                song = result.postSong,
                updatedFields = result.updatedFields,
                protectedFields = result.protectedFields
            )
            if (tagWriteResult != LocalTagWriteResult.SkippedNoWritableFields) {
                persistTagWriteStatus(songId, tagWriteResult.status)
            }
        }
        true
    }

    /** Dismisses a held uncertain metadata suggestion without modifying [SongEntity]. */
    suspend fun dismissEnrichmentSuggestion(songId: String): Boolean = withContext(Dispatchers.IO) {
        transactionRunner.runInTransaction {
            val existing = enrichmentDao.get(songId)
            if (existing == null || existing.suggestionStatus != MetadataEnrichmentEntity.SUGGESTION_PENDING_REVIEW) {
                return@runInTransaction false
            }
            enrichmentDao.upsert(
                existing.copy(
                    suggestionStatus = MetadataEnrichmentEntity.SUGGESTION_DISMISSED,
                    decisionReason = "User dismissed uncertain enrichment suggestion",
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            )
            true
        }
    }

    private fun resolveTextField(
        fieldName: String,
        currentValue: String,
        candidateValue: String?,
        isInvalid: Boolean,
        needsField: Boolean,
        protectedFields: Set<String>,
        concurrentlyChanged: Boolean,
        allowCoreFill: Boolean,
        allowCorrection: Boolean,
        updatedFields: MutableSet<String>
    ): Pair<String, String?> {
        if (fieldName in protectedFields || candidateValue.isNullOrBlank()) {
            return currentValue to null
        }
        val shouldApply = (isInvalid && allowCoreFill) ||
            (!concurrentlyChanged && !isInvalid && needsField && allowCorrection)
        if (shouldApply) {
            updatedFields += fieldName
            return candidateValue to null
        }
        val canSuggest = !concurrentlyChanged &&
            (isInvalid || needsField) &&
            !candidateValue.equals(currentValue.trim(), ignoreCase = false)
        return currentValue to if (canSuggest) candidateValue else null
    }

    private suspend fun persistTagWriteStatus(songId: String, tagWriteStatus: String) {
        transactionRunner.runInTransaction {
            val current = enrichmentDao.get(songId) ?: return@runInTransaction
            val suffix = "; tagWrite=$tagWriteStatus"
            val nextReason = if (current.decisionReason.contains("; tagWrite=")) {
                current.decisionReason.replace(Regex("; tagWrite=[A-Z_]+"), suffix)
            } else {
                current.decisionReason + suffix
            }
            enrichmentDao.upsert(
                current.copy(
                    fileTagWriteStatus = tagWriteStatus,
                    decisionReason = nextReason,
                    updatedAtEpochMs = System.currentTimeMillis()
                )
            )
        }
    }

    private data class MatchCommitResult(
        val finalStatus: String,
        val updatedFields: Set<String>,
        val confidence: Double,
        val postSong: SongEntity,
        val protectedFields: Set<String>
    )

    open suspend fun hasMoreCandidates(prioritizeMissingLyrics: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        findCandidateSongIds(limit = 1, prioritizeMissingLyrics = prioritizeMissingLyrics).isNotEmpty()
    }

    internal suspend fun findCandidateSongIds(limit: Int, prioritizeMissingLyrics: Boolean): List<String> {
        val now = System.currentTimeMillis()
        val maxValidYear = Calendar.getInstance().get(Calendar.YEAR) + 1
        val negativeExpiredBefore = now - NEGATIVE_LYRICS_CACHE_TTL_MS
        return enrichmentDao.findCandidateSongIds(
            limit = limit.coerceAtLeast(1),
            nowEpochMs = now,
            maxValidYear = maxValidYear,
            negativeLyricsExpiredBeforeMs = negativeExpiredBefore
        )
    }

    private suspend fun needsLyricsOnlyCheck(song: SongEntity, existing: MetadataEnrichmentEntity): Boolean {
        val eval = evaluateLyricsCache(song, existing)
        return eval.needsLookup
    }

    private suspend fun evaluateLyricsCache(song: SongEntity, existing: MetadataEnrichmentEntity?): LyricsCacheEvaluation {
        val protected = existing?.manuallyEditedFieldSet().orEmpty()
        if (MetadataEnrichmentEntity.FIELD_LYRICS in protected) {
            return LyricsCacheEvaluation(
                status = existing?.lyricsStatus ?: MetadataEnrichmentEntity.LYRICS_NOT_CHECKED,
                needsLookup = false
            )
        }
        val identity = lyricsCacheIdentity(song)
        val cached = lyricsCacheDao.get(identity.cacheKey)
        if (cached != null) {
            val hasContent = !cached.plainLyrics.isNullOrBlank() || !cached.syncedLyrics.isNullOrBlank()
            if (hasContent) {
                return LyricsCacheEvaluation(status = MetadataEnrichmentEntity.LYRICS_CACHED, needsLookup = false)
            }
            val withinNegativeTtl = System.currentTimeMillis() - cached.fetchedAtEpochMs < NEGATIVE_LYRICS_CACHE_TTL_MS
            return if (withinNegativeTtl) {
                LyricsCacheEvaluation(status = MetadataEnrichmentEntity.LYRICS_NOT_FOUND, needsLookup = false)
            } else {
                LyricsCacheEvaluation(status = MetadataEnrichmentEntity.LYRICS_NOT_CHECKED, needsLookup = true)
            }
        }
        return LyricsCacheEvaluation(
            status = existing?.lyricsStatus ?: MetadataEnrichmentEntity.LYRICS_NOT_CHECKED,
            needsLookup = true
        )
    }

    private suspend fun analyzeSongInternal(
        song: SongEntity,
        existing: MetadataEnrichmentEntity?
    ): Pair<MetadataAnalysis, LyricsCacheEvaluation> {
        val lyricsEval = evaluateLyricsCache(song, existing)
        val artInspection = inspectExistingArtwork(song, existing)
        val analysis = MetadataFieldValidator.analyze(
            song = song,
            existingEnrichment = existing,
            hasValidArtwork = artInspection.hasAcceptableArtwork,
            hasCachedLyrics = !lyricsEval.needsLookup,
            existingArtworkScore = artInspection.qualityScore,
            existingArtworkWidth = artInspection.width,
            existingArtworkHeight = artInspection.height
        )
        return analysis to lyricsEval
    }

    private suspend fun inspectExistingArtwork(
        song: SongEntity,
        existing: MetadataEnrichmentEntity?
    ): ArtworkInspectionResult {
        // Reuse previously evaluated dimensions when source signature/artwork hasn't changed.
        if (existing != null &&
            existing.lastMetadataSignature == MetadataFieldValidator.sourceSignature(song) &&
            existing.artworkWidth != null && existing.artworkHeight != null &&
            existing.artworkWidth > 0 && existing.artworkHeight > 0
        ) {
            val minDim = min(existing.artworkWidth, existing.artworkHeight)
            val score = existing.artworkQualityScore
                ?: artworkQualityAssessor.scoreExistingDimensions(existing.artworkWidth, existing.artworkHeight)
            return ArtworkInspectionResult(
                hasAcceptableArtwork = minDim >= ArtworkQualityAssessor.MIN_DIMENSION_PX,
                width = existing.artworkWidth,
                height = existing.artworkHeight,
                qualityScore = score
            )
        }

        val explicitArt = song.artworkUri?.trim().orEmpty()
        if (isDisplayableArtworkUri(explicitArt)) {
            if (explicitArt.startsWith("http://") || explicitArt.startsWith("https://")) {
                val assessed = artworkQualityAssessor.inspectRemoteArtwork(explicitArt)
                return if (assessed != null) {
                    val minDim = min(assessed.width, assessed.height)
                    ArtworkInspectionResult(
                        hasAcceptableArtwork = minDim >= ArtworkQualityAssessor.MIN_DIMENSION_PX,
                        width = assessed.width,
                        height = assessed.height,
                        qualityScore = assessed.qualityScore
                    )
                } else {
                    ArtworkInspectionResult(hasAcceptableArtwork = false)
                }
            }
            val localDims = localArtworkInspector.inspectLocalArtwork(explicitArt)
            if (localDims.exists) {
                val minDim = min(localDims.width, localDims.height)
                return ArtworkInspectionResult(
                    hasAcceptableArtwork = minDim >= ArtworkQualityAssessor.MIN_DIMENSION_PX,
                    width = localDims.width,
                    height = localDims.height,
                    qualityScore = artworkQualityAssessor.scoreExistingDimensions(localDims.width, localDims.height)
                )
            }
        }

        // Check local audio file embedded / MediaStore artwork if present.
        val localAudioUri = song.downloadedUri ?: song.uriString.takeIf { song.providerId == "local" }
        if (localAudioUri != null) {
            val localDims = localArtworkInspector.inspectLocalArtwork(localAudioUri)
            if (localDims.exists) {
                val minDim = min(localDims.width, localDims.height)
                return ArtworkInspectionResult(
                    hasAcceptableArtwork = minDim >= ArtworkQualityAssessor.MIN_DIMENSION_PX,
                    width = localDims.width,
                    height = localDims.height,
                    qualityScore = artworkQualityAssessor.scoreExistingDimensions(localDims.width, localDims.height)
                )
            }
        }

        // Probe Navidrome server cover art availability when backed by Navidrome.
        val serverSongId = when {
            song.providerId == "navidrome" -> song.providerRemoteId
            !song.navidromeId.isNullOrBlank() -> song.navidromeId
            else -> null
        }
        if (!serverSongId.isNullOrBlank() && systemNetworkState.isOnline.value) {
            val serverArtUrl = "https://terminus.invalid/rest/getCoverArt?id=$serverSongId&size=500&v=1.16.1&c=Terminus"
            val assessed = artworkQualityAssessor.inspectRemoteArtwork(serverArtUrl)
            if (assessed != null && min(assessed.width, assessed.height) >= ArtworkQualityAssessor.MIN_DIMENSION_PX) {
                return ArtworkInspectionResult(
                    hasAcceptableArtwork = true,
                    width = assessed.width,
                    height = assessed.height,
                    qualityScore = assessed.qualityScore
                )
            }
        }

        return ArtworkInspectionResult(hasAcceptableArtwork = false)
    }

    private suspend fun resolveLyricsAttempt(songId: String, initialStatus: String): LyricsOutcome {
        return try {
            val resolvedLyrics = musicRepositoryProvider.get().resolveLyricsForEnrichment(songId)
            if (resolvedLyrics != null && resolvedLyrics.lines.any { it.text.isNotBlank() }) {
                LyricsOutcome(
                    lyricsStatus = MetadataEnrichmentEntity.LYRICS_CACHED,
                    lyricsCached = true,
                    lyricsError = null
                )
            } else {
                LyricsOutcome(
                    lyricsStatus = if (systemNetworkState.isOnline.value) {
                        MetadataEnrichmentEntity.LYRICS_NOT_FOUND
                    } else {
                        MetadataEnrichmentEntity.LYRICS_NOT_CHECKED
                    },
                    lyricsCached = false,
                    lyricsError = null
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LyricsOutcome(
                lyricsStatus = MetadataEnrichmentEntity.LYRICS_FAILED,
                lyricsCached = false,
                lyricsError = if (isRetryableNetworkError(e)) e else null
            )
        }
    }

    private suspend fun resolveBestMatchAndArtwork(
        song: SongEntity,
        analysis: MetadataAnalysis
    ): ResolvedAlbumAndMatch? {
        // 1. Normal MusicBrainz recording & Cover Art Archive lookup with album-level caching.
        val mbResult = resolveViaMusicBrainz(song, analysis)
        if (mbResult != null && mbResult.match.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL) {
            return mbResult
        }

        // 2. Fallback to optional AcoustID fingerprinting only when normal metadata matching
        // is missing or below full confidence.
        val acoustMatch = resolveViaAcoustId(song, analysis)
        if (acoustMatch != null && (mbResult == null || acoustMatch.confidence > mbResult.match.confidence)) {
            val resolvedArt = if (analysis.needsArtwork && acoustMatch.rankedReleases.isNotEmpty()) {
                fetchVerifiedCoverArtAcrossReleases(
                    releases = acoustMatch.rankedReleases,
                    minQualityScore = analysis.existingArtworkScore
                )
            } else null
            return ResolvedAlbumAndMatch(
                match = acoustMatch,
                chosenRelease = resolvedArt?.first ?: acoustMatch.release,
                assessedArtwork = resolvedArt?.second
            )
        }

        return mbResult
    }

    private suspend fun resolveViaMusicBrainz(
        song: SongEntity,
        analysis: MetadataAnalysis
    ): ResolvedAlbumAndMatch? {
        val query = buildMusicBrainzQuery(analysis) ?: return null
        val albumKey = AlbumLookupKey.from(analysis.queryArtist, analysis.queryAlbum)

        if (albumKey == null) {
            val searchResponse = withMusicBrainzRateLimit {
                musicBrainzApi.searchRecordings(query = query, limit = 5)
            }
            val match = MetadataMatchingScorer.selectBestMatch(
                song = song,
                analysis = analysis,
                candidates = searchResponse.recordings
            ) ?: return null
            val resolvedArt = if (
                match.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_SUPPLEMENTAL &&
                analysis.needsArtwork &&
                match.rankedReleases.isNotEmpty()
            ) {
                fetchVerifiedCoverArtAcrossReleases(
                    releases = match.rankedReleases,
                    minQualityScore = analysis.existingArtworkScore
                )
            } else null
            return ResolvedAlbumAndMatch(
                match = match,
                chosenRelease = resolvedArt?.first ?: match.release,
                assessedArtwork = resolvedArt?.second
            )
        }

        return albumCache.withSingleFlight(albumKey) {
            val nowMs = System.currentTimeMillis()
            val cached = albumCache.getValid(albumKey, nowMs)
            if (cached != null) {
                val cachedMatch = MetadataMatchingScorer.selectBestMatch(
                    song = song,
                    analysis = analysis,
                    candidates = cached.cachedRecordings
                )?.takeIf { it.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_SUPPLEMENTAL }
                    ?: synthesizeMatchFromCachedAlbum(song, analysis, cached)

                if (cachedMatch != null) {
                    val artResult = resolveArtworkWithAlbumCache(
                        albumKey = albumKey,
                        cached = cached,
                        rankedReleases = cachedMatch.rankedReleases,
                        analysis = analysis,
                        nowMs = nowMs
                    )
                    return@withSingleFlight ResolvedAlbumAndMatch(
                        match = cachedMatch,
                        chosenRelease = artResult?.first ?: cachedMatch.release,
                        assessedArtwork = artResult?.second
                    )
                }
            }

            // Cache miss or track-level title lookup needed.
            val searchResponse = withMusicBrainzRateLimit {
                musicBrainzApi.searchRecordings(query = query, limit = 5)
            }
            val match = MetadataMatchingScorer.selectBestMatch(
                song = song,
                analysis = analysis,
                candidates = searchResponse.recordings
            ) ?: return@withSingleFlight null

            if (match.confidence < MetadataMatchingScorer.CONFIDENCE_THRESHOLD_SUPPLEMENTAL) {
                return@withSingleFlight ResolvedAlbumAndMatch(
                    match = match,
                    chosenRelease = match.release,
                    assessedArtwork = null
                )
            }

            val resolvedArt = when {
                !analysis.needsArtwork -> null
                cached != null && cached.artworkChecked -> {
                    val validArt = cached.assessedArtwork?.takeIf { it.qualityScore > analysis.existingArtworkScore }
                    validArt?.let { (cached.selectedRelease ?: match.release)!! to it }
                }
                match.rankedReleases.isNotEmpty() -> {
                    fetchVerifiedCoverArtAcrossReleases(
                        releases = match.rankedReleases,
                        minQualityScore = analysis.existingArtworkScore
                    )
                }
                else -> null
            }

            val chosenRelease = resolvedArt?.first ?: match.release ?: cached?.selectedRelease
            albumCache.put(
                key = albumKey,
                releaseCandidates = match.rankedReleases,
                selectedRelease = chosenRelease,
                assessedArtwork = resolvedArt?.second ?: cached?.assessedArtwork,
                artworkChecked = analysis.needsArtwork || (cached?.artworkChecked == true),
                recordings = searchResponse.recordings,
                baseConfidence = match.confidence,
                matchSource = match.matchSource,
                nowEpochMs = System.currentTimeMillis()
            )
            ResolvedAlbumAndMatch(
                match = match,
                chosenRelease = chosenRelease,
                assessedArtwork = resolvedArt?.second
            )
        }
    }

    private suspend fun resolveViaAcoustId(
        song: SongEntity,
        analysis: MetadataAnalysis
    ): ScoredRecordingMatch? {
        if (!audioFingerprintProvider.isAvailable) return null
        val apiKey = acoustIdKeyResolver.resolveClientKey().trim()
        if (apiKey.isEmpty()) return null
        val fingerprint = runCatching { audioFingerprintProvider.fingerprint(song) }.getOrNull() ?: return null
        if (fingerprint.durationSeconds <= 0 || fingerprint.fingerprint.isBlank()) return null

        val acoustResp = withAcoustIdRateLimit {
            acoustIdApi.lookup(
                clientApiKey = apiKey,
                durationSeconds = fingerprint.durationSeconds,
                fingerprint = fingerprint.fingerprint
            )
        }
        val topResult = acoustResp.results.maxByOrNull { it.score }
        val recordingId = topResult?.recordings?.firstOrNull()?.id
        if (topResult != null && topResult.score >= 0.65 && !recordingId.isNullOrBlank()) {
            val detailed = withMusicBrainzRateLimit {
                musicBrainzApi.getRecording(recordingId)
            }
            return MetadataMatchingScorer.selectBestMatch(
                song = song,
                analysis = analysis,
                candidates = listOf(detailed),
                acoustIdScore = topResult.score,
                acoustId = topResult.id
            )
        }
        return null
    }

    private fun synthesizeMatchFromCachedAlbum(
        song: SongEntity,
        analysis: MetadataAnalysis,
        cached: AlbumLookupCacheEntry
    ): ScoredRecordingMatch? {
        if (analysis.needsTitle || analysis.needsArtist || analysis.needsAlbum) return null
        val release = cached.selectedRelease ?: return null
        val syntheticRecording = MusicBrainzRecording(
            id = "album-cached:${release.id}",
            score = 95,
            title = analysis.queryTitle,
            lengthMs = song.duration.takeIf { it > 0L },
            artistCredit = listOf(MusicBrainzArtistCredit(name = analysis.queryArtist, artist = MusicBrainzArtist(name = analysis.queryArtist))),
            releases = cached.releaseCandidates.ifEmpty { listOf(release) }
        )
        return ScoredRecordingMatch(
            recording = syntheticRecording,
            release = release,
            rankedReleases = cached.releaseCandidates.ifEmpty { listOf(release) },
            confidence = maxOf(cached.baseConfidence, MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL),
            matchSource = cached.matchSource
        )
    }

    private suspend fun resolveArtworkWithAlbumCache(
        albumKey: AlbumLookupKey,
        cached: AlbumLookupCacheEntry,
        rankedReleases: List<MusicBrainzRelease>,
        analysis: MetadataAnalysis,
        nowMs: Long
    ): Pair<MusicBrainzRelease, AssessedArtwork>? {
        if (!analysis.needsArtwork) return null
        if (cached.artworkChecked) {
            val art = cached.assessedArtwork?.takeIf { it.qualityScore > analysis.existingArtworkScore } ?: return null
            val release = cached.selectedRelease ?: rankedReleases.firstOrNull() ?: return null
            return release to art
        }
        if (rankedReleases.isEmpty()) return null
        val probed = fetchVerifiedCoverArtAcrossReleases(
            releases = rankedReleases,
            minQualityScore = analysis.existingArtworkScore
        )
        albumCache.put(
            key = albumKey,
            releaseCandidates = rankedReleases,
            selectedRelease = probed?.first ?: cached.selectedRelease,
            assessedArtwork = probed?.second,
            artworkChecked = true,
            recordings = emptyList(),
            baseConfidence = cached.baseConfidence,
            matchSource = cached.matchSource,
            nowEpochMs = nowMs
        )
        return probed
    }

    internal fun buildMusicBrainzQuery(analysis: MetadataAnalysis): String? {
        val title = escapeLucene(analysis.queryTitle.trim())
        if (title.isBlank() || MetadataFieldValidator.isMissingOrInvalidTitle(analysis.queryTitle)) return null
        val artist = escapeLucene(analysis.queryArtist.trim())
        val album = escapeLucene(analysis.queryAlbum.trim())
        return buildString {
            append("recording:\"").append(title).append('"')
            if (artist.isNotBlank()) {
                append(" AND artist:\"").append(artist).append('"')
            }
            if (album.isNotBlank()) {
                append(" AND release:\"").append(album).append('"')
            }
        }
    }

    private suspend fun fetchVerifiedCoverArtAcrossReleases(
        releases: List<MusicBrainzRelease>,
        minQualityScore: Double
    ): Pair<MusicBrainzRelease, AssessedArtwork>? {
        for (release in releases.take(MAX_RELEASES_TO_PROBE)) {
            val response = try {
                coverArtArchiveApi.getReleaseArtwork(release.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                if (e.code() == 404) continue else throw e
            }
            val assessed = artworkQualityAssessor.selectBestArtwork(
                images = response.images,
                minQualityScore = minQualityScore
            )
            if (assessed != null) {
                return release to assessed
            }
        }
        return null
    }

    protected open suspend fun <T> withMusicBrainzRateLimit(block: suspend () -> T): T {
        return musicBrainzRateLimitMutex.withLock {
            val nowMs = System.nanoTime() / 1_000_000L
            val elapsed = nowMs - lastMusicBrainzCallMs
            if (lastMusicBrainzCallMs > 0L && elapsed < MUSICBRAINZ_MIN_INTERVAL_MS) {
                delay(MUSICBRAINZ_MIN_INTERVAL_MS - elapsed)
            }
            try {
                block()
            } finally {
                lastMusicBrainzCallMs = System.nanoTime() / 1_000_000L
            }
        }
    }

    protected open suspend fun <T> withAcoustIdRateLimit(block: suspend () -> T): T {
        return acoustIdRateLimitMutex.withLock {
            val nowMs = System.nanoTime() / 1_000_000L
            val elapsed = nowMs - lastAcoustIdCallMs
            if (lastAcoustIdCallMs > 0L && elapsed < ACOUSTID_MIN_INTERVAL_MS) {
                delay(ACOUSTID_MIN_INTERVAL_MS - elapsed)
            }
            try {
                block()
            } finally {
                lastAcoustIdCallMs = System.nanoTime() / 1_000_000L
            }
        }
    }

    private fun isRetryableNetworkError(e: Exception): Boolean = when (e) {
        is IOException -> true
        is HttpException -> e.code() == 429 || e.code() >= 500
        else -> false
    }

    private fun retryBackoffMs(attemptCount: Int): Long {
        val shift = (attemptCount - 1).coerceIn(0, 6)
        return min(MAX_RETRY_BACKOFF_MS, BASE_RETRY_BACKOFF_MS shl shift)
    }

    private fun escapeLucene(value: String): String =
        value.replace(Regex("([+\\-!(){}\\[\\]^\"~*?:\\\\/])"), "\\\\$1")

    private companion object {
        const val DEFAULT_BATCH_LIMIT = 25
        const val BATCH_CONCURRENCY = 2
        const val MAX_RELEASES_TO_PROBE = 3
        const val MUSICBRAINZ_MIN_INTERVAL_MS = 1_100L
        const val ACOUSTID_MIN_INTERVAL_MS = 350L
        const val NEGATIVE_LYRICS_CACHE_TTL_MS = 24L * 60L * 60L * 1_000L
        const val BASE_RETRY_BACKOFF_MS = 5L * 60L * 1_000L
        const val MAX_RETRY_BACKOFF_MS = 6L * 60L * 60L * 1_000L
    }
}
