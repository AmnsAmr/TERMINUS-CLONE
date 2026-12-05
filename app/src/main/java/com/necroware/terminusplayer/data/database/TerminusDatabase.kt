package com.necroware.terminusplayer.data.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.necroware.terminusplayer.data.database.dao.LikedSongDao
import com.necroware.terminusplayer.data.database.dao.LyricsCacheDao
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.PlayEventDao
import com.necroware.terminusplayer.data.database.dao.PlaylistDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.entity.LikedSongEntity
import com.necroware.terminusplayer.data.database.entity.LyricsCacheEntity
import com.necroware.terminusplayer.data.database.entity.LyricsCacheFileEntity
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.PlayEventEntity
import com.necroware.terminusplayer.data.database.entity.PlaylistEntity
import com.necroware.terminusplayer.data.database.entity.PlaylistSongEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity

import com.necroware.terminusplayer.data.database.entity.UploadQueueEntity

@Database(
    entities = [
        SongEntity::class,
        LikedSongEntity::class,
        PlayEventEntity::class,
        PlaylistEntity::class,
        PlaylistSongEntity::class,
        LyricsCacheEntity::class,
        LyricsCacheFileEntity::class,
        UploadQueueEntity::class,
        MetadataEnrichmentEntity::class
    ],
    version = 29,
    exportSchema = false
)
abstract class TerminusDatabase : RoomDatabase() {
    abstract fun songDao(): SongDao
    abstract fun likedSongDao(): LikedSongDao
    abstract fun playEventDao(): PlayEventDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun lyricsCacheDao(): LyricsCacheDao
    abstract fun uploadQueueDao(): com.necroware.terminusplayer.data.database.dao.UploadQueueDao
    abstract fun metadataEnrichmentDao(): MetadataEnrichmentDao

    companion object {
        const val DATABASE_NAME = "terminus.db"

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TEMP TABLE song_id_migration (oldId TEXT NOT NULL PRIMARY KEY, newId TEXT NOT NULL)")
                db.execSQL("INSERT INTO song_id_migration (oldId, newId) SELECT remoteId, providerId || ':' || remoteId FROM songs")

                db.execSQL("UPDATE liked_songs SET songId = (SELECT newId FROM song_id_migration WHERE oldId = liked_songs.songId) WHERE songId IN (SELECT oldId FROM song_id_migration)")
                db.execSQL("UPDATE playlist_songs SET songId = (SELECT newId FROM song_id_migration WHERE oldId = playlist_songs.songId) WHERE songId IN (SELECT oldId FROM song_id_migration)")
                db.execSQL("UPDATE play_events SET songId = (SELECT newId FROM song_id_migration WHERE oldId = play_events.songId) WHERE songId IN (SELECT oldId FROM song_id_migration)")

                db.execSQL("CREATE TABLE songs_new (remoteId TEXT NOT NULL, providerId TEXT NOT NULL, providerRemoteId TEXT NOT NULL DEFAULT '', title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL, albumId TEXT NOT NULL, duration INTEGER NOT NULL, uriString TEXT NOT NULL, dateAdded INTEGER NOT NULL, trackNumber INTEGER NOT NULL, year INTEGER NOT NULL, folderPath TEXT NOT NULL, sizeBytes INTEGER NOT NULL, navidromeId TEXT, PRIMARY KEY(remoteId))")
                db.execSQL("INSERT INTO songs_new (remoteId, providerId, providerRemoteId, title, artist, album, albumId, duration, uriString, dateAdded, trackNumber, year, folderPath, sizeBytes, navidromeId) SELECT m.newId, s.providerId, s.remoteId, s.title, s.artist, TRIM(s.album), s.albumId, s.duration, s.uriString, s.dateAdded, s.trackNumber, s.year, s.folderPath, s.sizeBytes, s.navidromeId FROM songs s JOIN song_id_migration m ON m.oldId = s.remoteId")
                db.execSQL("DROP TABLE songs")
                db.execSQL("ALTER TABLE songs_new RENAME TO songs")
                db.execSQL("CREATE UNIQUE INDEX index_songs_providerId_providerRemoteId ON songs(providerId, providerRemoteId)")
                db.execSQL("CREATE INDEX index_songs_artist ON songs(artist)")
                db.execSQL("CREATE INDEX index_songs_album ON songs(album)")
                db.execSQL("CREATE INDEX index_songs_folderPath ON songs(folderPath)")
                db.execSQL("CREATE INDEX index_play_events_startedAtEpochMs ON play_events(startedAtEpochMs)")
                db.execSQL("CREATE INDEX index_play_events_songId ON play_events(songId)")
                db.execSQL("DROP TABLE song_id_migration")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE songs ADD COLUMN downloadedUri TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE playlists ADD COLUMN serverPlaylistId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE playlists ADD COLUMN syncPending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE playlists ADD COLUMN deletePending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE playlist_songs ADD COLUMN syncedToServer INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN remoteSongCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS lyrics_cache (cacheKey TEXT NOT NULL PRIMARY KEY, plainLyrics TEXT, syncedLyrics TEXT, fetchedAtEpochMs INTEGER NOT NULL)")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS upload_queue (songId TEXT NOT NULL PRIMARY KEY, uriString TEXT NOT NULL, state TEXT NOT NULL, attemptCount INTEGER NOT NULL, addedAtEpochMs INTEGER NOT NULL, title TEXT NOT NULL)")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN errorMessage TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN forceConvert INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN ownerUsername TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE songs ADD COLUMN genre TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_songs_genre ON songs(genre)")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN transferType TEXT NOT NULL DEFAULT 'UPLOAD'")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN remoteSongId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN bytesTransferred INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN totalBytes INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN startedAtEpochMs INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN lastProgressAtEpochMs INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN phase TEXT NOT NULL DEFAULT 'QUEUED'")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN forceDownload INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN partialUri TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN remoteContentSignature TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN remoteSnapshotSongCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE playlists ADD COLUMN remoteSnapshotCheckedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS lyrics_cache_files (fileIdentity TEXT NOT NULL PRIMARY KEY, cacheKey TEXT NOT NULL, FOREIGN KEY(cacheKey) REFERENCES lyrics_cache(cacheKey) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_lyrics_cache_files_cacheKey ON lyrics_cache_files(cacheKey)")
            }
        }

        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN ownership TEXT NOT NULL DEFAULT 'LOCAL'")
                // Preserve legacy local-only tracks during classification: their playlist stays local.
                db.execSQL(
                    """UPDATE playlists SET ownership = 'SERVER'
                       WHERE serverPlaylistId IS NOT NULL
                         AND NOT EXISTS (
                             SELECT 1 FROM playlist_songs ps
                             INNER JOIN songs s ON s.remoteId = ps.songId
                             WHERE ps.playlistId = playlists.id
                               AND s.providerId = 'local'
                               AND (s.navidromeId IS NULL OR s.navidromeId = '')
                         )""".trimIndent()
                )
            }
        }

        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE playlist_songs_new (
                    entryId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    playlistId TEXT NOT NULL,
                    songId TEXT NOT NULL,
                    position INTEGER NOT NULL,
                    syncedToServer INTEGER NOT NULL DEFAULT 0
                )""")
                db.execSQL("""INSERT INTO playlist_songs_new (playlistId, songId, position, syncedToServer)
                    SELECT playlistId, songId, position, syncedToServer
                    FROM playlist_songs ORDER BY playlistId, position, rowid""")
                db.execSQL("DROP TABLE playlist_songs")
                db.execSQL("ALTER TABLE playlist_songs_new RENAME TO playlist_songs")
                db.execSQL("CREATE INDEX index_playlist_songs_playlistId_position ON playlist_songs(playlistId, position)")
            }
        }

        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE liked_songs ADD COLUMN isLiked INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE liked_songs ADD COLUMN ownership TEXT NOT NULL DEFAULT 'LOCAL'")
                db.execSQL("ALTER TABLE liked_songs ADD COLUMN remoteSongId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE liked_songs ADD COLUMN syncPending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE liked_songs ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE liked_songs SET updatedAt = likedAt")
                db.execSQL("""UPDATE liked_songs
                    SET ownership = 'SERVER',
                        remoteSongId = COALESCE(
                            (SELECT navidromeId FROM songs WHERE songs.remoteId = liked_songs.songId),
                            (SELECT providerRemoteId FROM songs WHERE songs.remoteId = liked_songs.songId AND songs.providerId = 'navidrome')
                        )
                    WHERE EXISTS (
                        SELECT 1 FROM songs WHERE songs.remoteId = liked_songs.songId
                          AND (songs.providerId = 'navidrome' OR songs.navidromeId IS NOT NULL)
                    )""")
            }
        }

        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN remoteSnapshotName TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE playlists ADD COLUMN conflictRemoteSignature TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE playlists ADD COLUMN conflictRemoteName TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE playlists ADD COLUMN conflictRemoteSongIds TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE songs ADD COLUMN artworkUri TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN maxBitRate INTEGER DEFAULT NULL")
            }
        }

        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS metadata_enrichment (
                        songId TEXT NOT NULL PRIMARY KEY,
                        status TEXT NOT NULL,
                        matchSource TEXT,
                        matchConfidence REAL NOT NULL,
                        musicBrainzRecordingId TEXT,
                        musicBrainzReleaseId TEXT,
                        acoustId TEXT,
                        enrichedTitle TEXT,
                        enrichedArtist TEXT,
                        enrichedAlbum TEXT,
                        enrichedYear INTEGER,
                        enrichedArtworkUrl TEXT,
                        artworkWidth INTEGER,
                        artworkHeight INTEGER,
                        artworkQualityScore REAL,
                        lyricsStatus TEXT NOT NULL DEFAULT 'PENDING',
                        manuallyEditedFields TEXT NOT NULL DEFAULT '',
                        manualOverrideAtEpochMs INTEGER,
                        attemptCount INTEGER NOT NULL,
                        lastError TEXT,
                        lastMetadataSignature TEXT NOT NULL DEFAULT '',
                        enrichedAtEpochMs INTEGER,
                        nextRetryAfterEpochMs INTEGER,
                        updatedAtEpochMs INTEGER NOT NULL
                    )""".trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_status ON metadata_enrichment(status)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_nextRetryAfterEpochMs ON metadata_enrichment(nextRetryAfterEpochMs)")
            }
        }

        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_songs_dateAdded_remoteId ON songs(dateAdded, remoteId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_status_nextRetryAfterEpochMs ON metadata_enrichment(status, nextRetryAfterEpochMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_lyricsStatus_updatedAtEpochMs ON metadata_enrichment(lyricsStatus, updatedAtEpochMs)")
            }
        }

        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN suggestionStatus TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN suggestedTitle TEXT")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN suggestedArtist TEXT")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN suggestedAlbum TEXT")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN suggestedYear INTEGER")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN suggestedArtworkUrl TEXT")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN suggestionConfidence REAL")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN decisionReason TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE metadata_enrichment ADD COLUMN fileTagWriteStatus TEXT NOT NULL DEFAULT 'NOT_ATTEMPTED'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_metadata_enrichment_suggestionStatus ON metadata_enrichment(suggestionStatus)")
            }
        }

        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE lyrics_cache ADD COLUMN wordSyncCheckedAtEpochMs INTEGER DEFAULT NULL")
            }
        }
    }
}
