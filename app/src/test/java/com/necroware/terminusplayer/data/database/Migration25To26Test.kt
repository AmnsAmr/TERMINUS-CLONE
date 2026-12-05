package com.necroware.terminusplayer.data.database

import androidx.sqlite.db.SupportSQLiteDatabase
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class Migration25To26Test {

    @Test
    fun migration25To26CreatesMetadataEnrichmentTableAndIndexes() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)

        assertEquals(25, TerminusDatabase.MIGRATION_25_26.startVersion)
        assertEquals(26, TerminusDatabase.MIGRATION_25_26.endVersion)

        TerminusDatabase.MIGRATION_25_26.migrate(db)

        verify(atLeast = 1) {
            db.execSQL(match { it.contains("CREATE TABLE IF NOT EXISTS metadata_enrichment") })
            db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_status ON metadata_enrichment(status)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_nextRetryAfterEpochMs ON metadata_enrichment(nextRetryAfterEpochMs)")
        }
    }

    @Test
    fun entityParsesManuallyEditedFieldsCleanly() {
        val entity = MetadataEnrichmentEntity(
            songId = "local:1",
            manuallyEditedFields = " title , artist, year "
        )
        assertEquals(setOf("title", "artist", "year"), entity.manuallyEditedFieldSet())
    }
}
