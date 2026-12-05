package com.necroware.terminusplayer.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schedules background metadata enrichment (lyrics, tags, artwork) through WorkManager
 * without introducing circular DI into MusicRepository or blocking playback/sync.
 */
@Singleton
open class MetadataEnrichmentScheduler @Inject constructor(
    @ApplicationContext private val context: Context
) {
    /**
     * Schedules immediate single-song enrichment without a network constraint so local
     * embedded metadata, artwork dimensions, and embedded/.lrc lyrics run even offline.
     */
    open fun scheduleSong(songId: String, force: Boolean = false) {
        enqueueSongRequest(songId = songId, force = force, requireConnected = false)
    }

    /**
     * Schedules a network-constrained follow-up for a song whose local pass succeeded
     * offline but still requires remote MusicBrainz / Cover Art Archive / LRCLIB lookup.
     */
    open fun scheduleSongWhenConnected(songId: String, force: Boolean = false) {
        enqueueSongRequest(songId = songId, force = force, requireConnected = true)
    }

    private fun enqueueSongRequest(songId: String, force: Boolean, requireConnected: Boolean) {
        if (songId.isBlank()) return
        try {
            val builder = OneTimeWorkRequestBuilder<MetadataEnrichmentWorker>()
                .setInputData(
                    workDataOf(
                        MetadataEnrichmentWorker.KEY_SONG_ID to songId,
                        MetadataEnrichmentWorker.KEY_FORCE to force
                    )
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
                .addTag(TAG_ENRICHMENT)

            if (requireConnected) {
                builder.setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
            }

            val uniqueName = if (requireConnected) {
                "metadata-enrich-song-online-$songId"
            } else {
                "metadata-enrich-song-$songId"
            }
            WorkManager.getInstance(context).enqueueUniqueWork(
                uniqueName,
                if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                builder.build()
            )
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Could not schedule metadata enrichment for $songId", e)
        }
    }

    open fun scheduleBatch(songIds: List<String>, batchName: String = "batch", force: Boolean = false) {
        val uniqueIds = songIds.filter { it.isNotBlank() }.distinct()
        if (uniqueIds.isEmpty()) return
        try {
            val workManager = WorkManager.getInstance(context)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            uniqueIds.chunked(MAX_BATCH_IDS_PER_REQUEST).forEachIndexed { index, chunk ->
                val request = OneTimeWorkRequestBuilder<MetadataEnrichmentWorker>()
                    .setConstraints(constraints)
                    .setInputData(
                        workDataOf(
                            MetadataEnrichmentWorker.KEY_SONG_IDS to chunk.toTypedArray(),
                            MetadataEnrichmentWorker.KEY_FORCE to force
                        )
                    )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
                    .addTag(TAG_ENRICHMENT)
                    .build()
                workManager.enqueueUniqueWork(
                    "metadata-enrich-$batchName-$index",
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    request
                )
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Could not schedule batch metadata enrichment ($batchName)", e)
        }
    }

    open fun scheduleLibrarySweep(limit: Int = DEFAULT_SWEEP_LIMIT, legacyMigration: Boolean = false) {
        enqueueSweepRequest(
            limit = limit.coerceIn(1, MAX_SWEEP_BATCH_LIMIT),
            continuationStep = 0,
            legacyMigration = legacyMigration,
            policy = ExistingWorkPolicy.KEEP
        )
    }

    open fun scheduleSweepContinuation(
        limit: Int = DEFAULT_SWEEP_LIMIT,
        continuationStep: Int,
        legacyMigration: Boolean = false
    ) {
        enqueueSweepRequest(
            limit = limit.coerceIn(1, MAX_SWEEP_BATCH_LIMIT),
            continuationStep = continuationStep,
            legacyMigration = legacyMigration,
            policy = ExistingWorkPolicy.APPEND_OR_REPLACE
        )
    }

    private fun enqueueSweepRequest(
        limit: Int,
        continuationStep: Int,
        legacyMigration: Boolean,
        policy: ExistingWorkPolicy
    ) {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<MetadataEnrichmentWorker>()
                .setConstraints(constraints)
                .setInputData(
                    workDataOf(
                        MetadataEnrichmentWorker.KEY_BATCH_LIMIT to limit,
                        MetadataEnrichmentWorker.KEY_CONTINUATION_STEP to continuationStep,
                        MetadataEnrichmentWorker.KEY_LEGACY_MIGRATION to legacyMigration
                    )
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
                .addTag(TAG_ENRICHMENT)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                if (legacyMigration) UNIQUE_LEGACY_MIGRATION_WORK else UNIQUE_LIBRARY_SWEEP_WORK,
                policy,
                request
            )
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Could not schedule library metadata enrichment sweep", e)
        }
    }

    companion object {
        private const val TAG = "MetadataEnrichSched"
        const val TAG_ENRICHMENT = "terminus_metadata_enrichment"
        const val UNIQUE_LIBRARY_SWEEP_WORK = "metadata-enrich-library-sweep"
        const val UNIQUE_LEGACY_MIGRATION_WORK = "metadata-enrich-legacy-migration"
        private const val MAX_BATCH_IDS_PER_REQUEST = 50
        const val DEFAULT_SWEEP_LIMIT = 25
        const val MAX_SWEEP_BATCH_LIMIT = 30
        private const val RETRY_BACKOFF_SECONDS = 30L
    }
}
