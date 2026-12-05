package com.necroware.terminusplayer.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Backward-compatible forwarding worker for persisted WorkManager jobs created prior to
 * the MetadataEnrichmentWorker migration. Prevents ClassNotFoundException during upgrades
 * and safely migrates any queued KEY_SONG_ID into MetadataEnrichmentWorker without duplicates.
 *
 * Removal policy: safe to remove after 2 release cycles once pre-0.3.3 upgrade windows close.
 */
@Deprecated(
    message = "Forwards legacy persisted lyrics warmup jobs to MetadataEnrichmentWorker. Remove after 2 release cycles.",
    replaceWith = ReplaceWith("MetadataEnrichmentWorker")
)
@HiltWorker
class LyricsCacheWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val metadataEnrichmentScheduler: MetadataEnrichmentScheduler
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val songId = inputData.getString(KEY_SONG_ID)
        if (!songId.isNullOrBlank()) {
            metadataEnrichmentScheduler.scheduleSong(songId, force = false)
        } else {
            metadataEnrichmentScheduler.scheduleLibrarySweep(legacyMigration = true)
        }
        return Result.success()
    }

    companion object {
        const val KEY_SONG_ID = "lyrics_song_id"
        const val KEY_ERROR = "lyrics_cache_error"
    }
}
