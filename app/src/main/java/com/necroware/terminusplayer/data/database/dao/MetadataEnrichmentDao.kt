package com.necroware.terminusplayer.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import kotlinx.coroutines.flow.Flow

data class PendingEnrichmentSuggestionRow(
    val songId: String,
    val currentTitle: String,
    val currentArtist: String,
    val currentAlbum: String,
    val currentYear: Int,
    val suggestedTitle: String?,
    val suggestedArtist: String?,
    val suggestedAlbum: String?,
    val suggestedYear: Int?,
    val suggestedArtworkUrl: String?,
    val suggestionConfidence: Double,
    val matchSource: String?,
    val decisionReason: String,
    val updatedAtEpochMs: Long
)

data class EnrichmentSyncProjection(
    val songId: String,
    val enrichedTitle: String?,
    val enrichedArtist: String?,
    val enrichedAlbum: String?,
    val enrichedYear: Int?,
    val enrichedArtworkUrl: String?,
    val manuallyEditedFields: String,
    val lastMetadataSignature: String
) {
    fun manuallyEditedFieldSet(): Set<String> =
        MetadataEnrichmentEntity.parseFieldSet(manuallyEditedFields)
}

@Dao
interface MetadataEnrichmentDao {
    @Query("SELECT * FROM metadata_enrichment WHERE songId = :songId LIMIT 1")
    suspend fun get(songId: String): MetadataEnrichmentEntity?

    @Query("SELECT * FROM metadata_enrichment WHERE songId IN (:songIds)")
    suspend fun getBySongIds(songIds: List<String>): List<MetadataEnrichmentEntity>

    @Query(
        """SELECT songId, enrichedTitle, enrichedArtist, enrichedAlbum, enrichedYear,
                  enrichedArtworkUrl, manuallyEditedFields, lastMetadataSignature
           FROM metadata_enrichment"""
    )
    suspend fun getAllSyncProjections(): List<EnrichmentSyncProjection>

    @Query("SELECT * FROM metadata_enrichment")
    suspend fun getAll(): List<MetadataEnrichmentEntity>

    @Query("SELECT * FROM metadata_enrichment WHERE songId = :songId LIMIT 1")
    fun observe(songId: String): Flow<MetadataEnrichmentEntity?>

    @Query("SELECT songId FROM metadata_enrichment WHERE status = 'PENDING'")
    fun observePendingSongIds(): Flow<List<String>>

    @Query(
        """SELECT me.songId AS songId,
                  s.title AS currentTitle,
                  s.artist AS currentArtist,
                  s.album AS currentAlbum,
                  s.year AS currentYear,
                  me.suggestedTitle AS suggestedTitle,
                  me.suggestedArtist AS suggestedArtist,
                  me.suggestedAlbum AS suggestedAlbum,
                  me.suggestedYear AS suggestedYear,
                  me.suggestedArtworkUrl AS suggestedArtworkUrl,
                  COALESCE(me.suggestionConfidence, me.matchConfidence) AS suggestionConfidence,
                  me.matchSource AS matchSource,
                  me.decisionReason AS decisionReason,
                  me.updatedAtEpochMs AS updatedAtEpochMs
           FROM metadata_enrichment me
           INNER JOIN songs s ON s.remoteId = me.songId
           WHERE me.suggestionStatus = 'PENDING_REVIEW'
           ORDER BY me.updatedAtEpochMs DESC"""
    )
    fun observePendingSuggestions(): Flow<List<PendingEnrichmentSuggestionRow>>

    @Query(
        """SELECT remoteId FROM (
               SELECT s.remoteId AS remoteId,
                      CASE WHEN s.downloadedUri IS NOT NULL OR s.providerId = 'local' THEN 0 ELSE 1 END AS localRank,
                      1 AS analyzedRank,
                      s.dateAdded AS dateAdded
               FROM metadata_enrichment me
               INNER JOIN songs s ON s.remoteId = me.songId
               WHERE me.status = 'PENDING'
                  OR (me.status = 'FAILED' AND (me.nextRetryAfterEpochMs IS NULL OR me.nextRetryAfterEpochMs <= :nowEpochMs))
                  OR me.lyricsStatus IN ('NOT_CHECKED', 'PENDING', 'FAILED')
                  OR (me.lyricsStatus = 'NOT_FOUND' AND me.updatedAtEpochMs <= :negativeLyricsExpiredBeforeMs)
               UNION ALL
               SELECT s.remoteId AS remoteId,
                      CASE WHEN s.downloadedUri IS NOT NULL OR s.providerId = 'local' THEN 0 ELSE 1 END AS localRank,
                      0 AS analyzedRank,
                      s.dateAdded AS dateAdded
               FROM songs s
               WHERE NOT EXISTS (SELECT 1 FROM metadata_enrichment me WHERE me.songId = s.remoteId)
                 AND (
                     TRIM(s.title) = ''
                     OR LOWER(TRIM(s.title)) IN ('unknown', '<unknown>', 'unknown title', 'unknown track', 'untitled', 'audio', 'track')
                     OR LOWER(s.title) LIKE '%.mp3'
                     OR LOWER(s.title) LIKE '%.flac'
                     OR LOWER(s.title) LIKE '%.m4a'
                     OR LOWER(s.title) LIKE '%.mp4'
                     OR LOWER(s.title) LIKE '%.ogg'
                     OR LOWER(s.title) LIKE '%.opus'
                     OR LOWER(s.title) LIKE '%.wav'
                     OR LOWER(s.title) LIKE '%.aac'
                     OR LOWER(s.title) LIKE '%.webm'
                     OR LOWER(TRIM(s.title)) GLOB 'track*[0-9]'
                     OR LOWER(TRIM(s.title)) GLOB 'audio*[0-9]'
                     OR (s.title NOT LIKE '% %' AND s.title LIKE '%\_%' ESCAPE '\')
                     OR LOWER(s.title) LIKE '%official video%'
                     OR LOWER(s.title) LIKE '%official audio%'
                     OR LOWER(s.title) LIKE '%y2mate%'
                     OR TRIM(s.artist) = ''
                     OR LOWER(TRIM(s.artist)) IN ('unknown', '<unknown>', 'unknown artist', '[unknown artist]', 'artist', 'various', 'va', 'v.a.', 'various artists', 'topic', 'vevo', 'official', 'youtube', 'soundcloud', 'music', 'none', 'n/a', 'na', 'null')
                     OR LOWER(TRIM(s.artist)) LIKE '% - topic'
                     OR TRIM(s.album) = ''
                     OR LOWER(TRIM(s.album)) IN ('unknown', '<unknown>', 'unknown album', '[unknown album]', 'album', 'terminus', 'youtube music', 'music', 'downloads', 'download', 'single', 'singles', 'misc', 'other', 'new folder', 'songs', 'tracks', 'untitled', 'untitled album', 'playlist', 'none', 'n/a')
                     OR s.year < 1900
                     OR s.year > :maxValidYear
                     OR (
                         s.providerId != 'navidrome'
                         AND (s.navidromeId IS NULL OR TRIM(s.navidromeId) = '')
                         AND (s.artworkUri IS NULL OR TRIM(s.artworkUri) = '')
                     )
                     OR (s.providerId IN ('local', 'navidrome') OR s.downloadedUri IS NOT NULL)
                 )
           )
           ORDER BY localRank ASC, analyzedRank ASC, dateAdded DESC, remoteId ASC
           LIMIT :limit"""
    )
    suspend fun findCandidateSongIds(
        limit: Int,
        nowEpochMs: Long,
        maxValidYear: Int,
        negativeLyricsExpiredBeforeMs: Long
    ): List<String>

    @Query("UPDATE metadata_enrichment SET status = 'PENDING', updatedAtEpochMs = :nowEpochMs WHERE songId IN (:songIds) AND status != 'PENDING'")
    suspend fun markSongsPending(songIds: List<String>, nowEpochMs: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MetadataEnrichmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<MetadataEnrichmentEntity>)

    @Query("DELETE FROM metadata_enrichment WHERE songId = :songId")
    suspend fun delete(songId: String)

    @Query("DELETE FROM metadata_enrichment WHERE songId NOT IN (SELECT remoteId FROM songs)")
    suspend fun pruneOrphaned(): Int
}
