package com.necroware.terminusplayer.data.database

import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class Migration26To27Test {

    @Test
    fun migration26To27AddsPerformanceIndexesForEnrichmentAndSongs() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)

        assertEquals(26, TerminusDatabase.MIGRATION_26_27.startVersion)
        assertEquals(27, TerminusDatabase.MIGRATION_26_27.endVersion)

        TerminusDatabase.MIGRATION_26_27.migrate(db)

        verify(exactly = 1) {
            db.execSQL("CREATE INDEX IF NOT EXISTS index_songs_dateAdded_remoteId ON songs(dateAdded, remoteId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_status_nextRetryAfterEpochMs ON metadata_enrichment(status, nextRetryAfterEpochMs)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_lyricsStatus_updatedAtEpochMs ON metadata_enrichment(lyricsStatus, updatedAtEpochMs)")
        }
    }
}
