package com.necroware.terminusplayer.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.necroware.terminusplayer.data.prefs.OptionalWorkGate
import com.necroware.terminusplayer.data.repository.enrichment.EnrichmentOutcome
import com.necroware.terminusplayer.data.repository.enrichment.MetadataEnrichmentRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Best-effort WorkManager worker for unified metadata enrichment (lyrics, tags, artwork).
 * Handles offline deferral cleanly without exhausting retry attempts, retries only deferred
 * tracks on mixed batches, chains bounded sweeps, and respects OptionalWorkGate.
 */
@HiltWorker
class MetadataEnrichmentWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val enrichmentRepository: MetadataEnrichmentRepository,
    private val optionalWorkGate: OptionalWorkGate,
    private val scheduler: MetadataEnrichmentScheduler
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (optionalWorkGate.shouldDefer()) return@withContext Result.retry()

        val singleSongId = inputData.getString(KEY_SONG_ID)
        val batchSongIds = inputData.getStringArray(KEY_SONG_IDS)?.toList()
        val force = inputData.getBoolean(KEY_FORCE, false)
        val requestedLimit = inputData.getInt(KEY_BATCH_LIMIT, DEFAULT_BATCH_LIMIT)
        val batchLimit = requestedLimit.coerceIn(1, MetadataEnrichmentScheduler.MAX_SWEEP_BATCH_LIMIT)
        val continuationStep = inputData.getInt(KEY_CONTINUATION_STEP, 0)
        val legacyMigration = inputData.getBoolean(KEY_LEGACY_MIGRATION, false)

        return@withContext try {
            if (!singleSongId.isNullOrBlank()) {
                when (val outcome = enrichmentRepository.enrichSong(singleSongId, force = force)) {
                    is EnrichmentOutcome.DeferredOffline -> {
                        // Local metadata/lyrics check completed; resume remotely when connected
                        // without burning WorkManager retry attempts while offline.
                        scheduler.scheduleSongWhenConnected(singleSongId, force = force)
                        Result.success()
                    }
                    is EnrichmentOutcome.DeferredRetry -> {
                        if (runAttemptCount < MAX_WORK_ATTEMPTS) Result.retry()
                        else Result.failure(workDataOf(KEY_ERROR to outcome.reason))
                    }
                    is EnrichmentOutcome.Failed -> Result.failure(workDataOf(KEY_ERROR to outcome.reason))
                    is EnrichmentOutcome.Enriched,
                    is EnrichmentOutcome.Skipped -> Result.success()
                }
            } else {
                val effectiveLimit = if (batchSongIds != null) batchSongIds.size.coerceAtLeast(1) else batchLimit
                val batchResult = enrichmentRepository.enrichBatch(
                    songIds = batchSongIds,
                    limit = effectiveLimit,
                    force = force,
                    prioritizeMissingLyrics = legacyMigration
                )

                // Handle deferred tracks independently so mixed batches never drop deferred items
                // and never unnecessarily re-run already-completed items.
                if (batchSongIds != null) {
                    if (batchResult.deferredOfflineIds.isNotEmpty()) {
                        scheduler.scheduleBatch(
                            songIds = batchResult.deferredOfflineIds,
                            batchName = "offline-resume",
                            force = force
                        )
                    }
                    if (batchResult.deferredRetryIds.isNotEmpty()) {
                        if (batchResult.enriched == 0 && batchResult.skipped == 0 && runAttemptCount < MAX_WORK_ATTEMPTS) {
                            return@withContext Result.retry()
                        } else if (runAttemptCount < MAX_WORK_ATTEMPTS) {
                            scheduler.scheduleBatch(
                                songIds = batchResult.deferredRetryIds,
                                batchName = "retry-resume",
                                force = force
                            )
                        }
                    }
                } else {
                    if (batchResult.deferredOfflineIds.isNotEmpty()) {
                        if (continuationStep < MAX_CONTINUATION_STEPS && !optionalWorkGate.shouldDefer()) {
                            val nextStep = if (batchResult.enriched + batchResult.skipped > 0) {
                                continuationStep + 1
                            } else {
                                continuationStep
                            }
                            scheduler.scheduleSweepContinuation(
                                limit = batchLimit,
                                continuationStep = nextStep,
                                legacyMigration = legacyMigration
                            )
                        }
                    } else if (batchResult.deferredRetryIds.isNotEmpty() && runAttemptCount < MAX_WORK_ATTEMPTS) {
                        return@withContext Result.retry()
                    } else if (
                        batchResult.processed >= batchLimit &&
                        continuationStep < MAX_CONTINUATION_STEPS &&
                        !optionalWorkGate.shouldDefer() &&
                        enrichmentRepository.hasMoreCandidates(prioritizeMissingLyrics = legacyMigration)
                    ) {
                        scheduler.scheduleSweepContinuation(
                            limit = batchLimit,
                            continuationStep = continuationStep + 1,
                            legacyMigration = legacyMigration
                        )
                    }
                }

                Result.success(
                    workDataOf(
                        KEY_PROCESSED_COUNT to batchResult.processed,
                        KEY_ENRICHED_COUNT to batchResult.enriched
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (runAttemptCount < MAX_WORK_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure(workDataOf(KEY_ERROR to (e.message ?: "Metadata enrichment failed")))
            }
        }
    }

    companion object {
        const val KEY_SONG_ID = "enrichment_song_id"
        const val KEY_SONG_IDS = "enrichment_song_ids"
        const val KEY_FORCE = "enrichment_force"
        const val KEY_BATCH_LIMIT = "enrichment_batch_limit"
        const val KEY_CONTINUATION_STEP = "enrichment_continuation_step"
        const val KEY_LEGACY_MIGRATION = "enrichment_legacy_migration"
        const val KEY_ERROR = "enrichment_error"
        const val KEY_PROCESSED_COUNT = "enrichment_processed_count"
        const val KEY_ENRICHED_COUNT = "enrichment_enriched_count"
        private const val DEFAULT_BATCH_LIMIT = MetadataEnrichmentScheduler.DEFAULT_SWEEP_LIMIT
        private const val MAX_WORK_ATTEMPTS = 4
        const val MAX_CONTINUATION_STEPS = 1_000
    }
}
