package com.necroware.terminusplayer.data.database

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration27To28Test {

    @Test
    fun migration27To28AddsReviewAndAuditColumnsPreservingExistingEnrichmentRows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "migration-27-28-test.db"
        context.deleteDatabase(databaseName)
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseName)
            .callback(object : SupportSQLiteOpenHelper.Callback(25) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE songs (remoteId TEXT NOT NULL PRIMARY KEY, providerId TEXT NOT NULL, providerRemoteId TEXT NOT NULL DEFAULT '', title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL, albumId TEXT NOT NULL, duration INTEGER NOT NULL, uriString TEXT NOT NULL, dateAdded INTEGER NOT NULL, trackNumber INTEGER NOT NULL, year INTEGER NOT NULL, folderPath TEXT NOT NULL, sizeBytes INTEGER NOT NULL, navidromeId TEXT, downloadedUri TEXT DEFAULT NULL, genre TEXT NOT NULL DEFAULT '', artworkUri TEXT DEFAULT NULL)"
                    )
                    db.execSQL(
                        "INSERT INTO songs (remoteId, providerId, providerRemoteId, title, artist, album, albumId, duration, uriString, dateAdded, trackNumber, year, folderPath, sizeBytes) VALUES ('local:55', 'local', '55', 'Midnight City', 'M83', 'Hurry Up', 'alb-55', 243000, 'content://track/55', 100, 1, 2011, '/Music', 4000)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        try {
            val db = helper.writableDatabase
            TerminusDatabase.MIGRATION_25_26.migrate(db)
            TerminusDatabase.MIGRATION_26_27.migrate(db)
            db.execSQL(
                "INSERT INTO metadata_enrichment (songId, status, matchSource, matchConfidence, attemptCount, lyricsStatus, manuallyEditedFields, lastMetadataSignature, updatedAtEpochMs) VALUES ('local:55', 'ENRICHED', 'MUSICBRAINZ', 0.94, 1, 'CACHED', 'title', 'sig-55', 123456)"
            )

            TerminusDatabase.MIGRATION_27_28.migrate(db)

            db.query(
                "SELECT status, suggestionStatus, suggestedTitle, decisionReason, fileTagWriteStatus FROM metadata_enrichment WHERE songId = 'local:55'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("ENRICHED", cursor.getString(0))
                assertEquals("NONE", cursor.getString(1))
                assertNull(cursor.getString(2))
                assertEquals("", cursor.getString(3))
                assertEquals("NOT_ATTEMPTED", cursor.getString(4))
            }

            db.query(
                "SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'index_metadata_enrichment_suggestionStatus'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
            }
        } finally {
            helper.close()
            context.deleteDatabase(databaseName)
        }
    }
}
