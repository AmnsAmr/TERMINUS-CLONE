package com.necroware.terminusplayer.data.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "metadata_enrichment",
    indices = [
        Index(value = ["status"]),
        Index(value = ["nextRetryAfterEpochMs"]),
        Index(value = ["status", "nextRetryAfterEpochMs"]),
        Index(value = ["lyricsStatus", "updatedAtEpochMs"]),
        Index(value = ["suggestionStatus"])
    ]
)
data class MetadataEnrichmentEntity(
    @PrimaryKey val songId: String,
    val status: String = STATUS_PENDING,
    val matchSource: String? = null,
    val matchConfidence: Double = 0.0,
    val musicBrainzRecordingId: String? = null,
    val musicBrainzReleaseId: String? = null,
    val acoustId: String? = null,
    val enrichedTitle: String? = null,
    val enrichedArtist: String? = null,
    val enrichedAlbum: String? = null,
    val enrichedYear: Int? = null,
    val enrichedArtworkUrl: String? = null,
    val artworkWidth: Int? = null,
    val artworkHeight: Int? = null,
    val artworkQualityScore: Double? = null,
    @ColumnInfo(defaultValue = "'PENDING'") val lyricsStatus: String = LYRICS_NOT_CHECKED,
    @ColumnInfo(defaultValue = "''") val manuallyEditedFields: String = "",
    val manualOverrideAtEpochMs: Long? = null,
    val attemptCount: Int = 0,
    val lastError: String? = null,
    @ColumnInfo(defaultValue = "''") val lastMetadataSignature: String = "",
    val enrichedAtEpochMs: Long? = null,
    val nextRetryAfterEpochMs: Long? = null,
    val updatedAtEpochMs: Long = 0L,
    @ColumnInfo(defaultValue = "'NONE'") val suggestionStatus: String = SUGGESTION_NONE,
    val suggestedTitle: String? = null,
    val suggestedArtist: String? = null,
    val suggestedAlbum: String? = null,
    val suggestedYear: Int? = null,
    val suggestedArtworkUrl: String? = null,
    val suggestionConfidence: Double? = null,
    @ColumnInfo(defaultValue = "''") val decisionReason: String = "",
    @ColumnInfo(defaultValue = "'NOT_ATTEMPTED'") val fileTagWriteStatus: String = TAG_WRITE_NOT_ATTEMPTED
) {
    fun manuallyEditedFieldSet(): Set<String> = parseFieldSet(manuallyEditedFields)

    companion object {
        fun parseFieldSet(csv: String): Set<String> =
            csv.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()

        const val STATUS_PENDING = "PENDING"
        const val STATUS_ENRICHED = "ENRICHED"
        const val STATUS_PARTIAL = "PARTIAL"
        const val STATUS_SKIPPED_LOW_CONFIDENCE = "SKIPPED_LOW_CONFIDENCE"
        const val STATUS_NOT_FOUND = "NOT_FOUND"
        const val STATUS_FAILED = "FAILED"

        const val LYRICS_NOT_CHECKED = "NOT_CHECKED"
        const val LYRICS_PENDING = "PENDING"
        const val LYRICS_CACHED = "CACHED"
        const val LYRICS_NOT_FOUND = "NOT_FOUND"
        const val LYRICS_FAILED = "FAILED"

        const val SOURCE_ACOUSTID = "ACOUSTID"
        const val SOURCE_MUSICBRAINZ = "MUSICBRAINZ"
        const val SOURCE_LRCLIB = "LRCLIB"
        const val SOURCE_PROVIDER = "PROVIDER"
        const val SOURCE_MANUAL = "MANUAL"

        const val FIELD_TITLE = "title"
        const val FIELD_ARTIST = "artist"
        const val FIELD_ALBUM = "album"
        const val FIELD_YEAR = "year"
        const val FIELD_ARTWORK = "artworkUri"
        const val FIELD_LYRICS = "lyrics"

        const val SUGGESTION_NONE = "NONE"
        const val SUGGESTION_PENDING_REVIEW = "PENDING_REVIEW"
        const val SUGGESTION_ACCEPTED = "ACCEPTED"
        const val SUGGESTION_DISMISSED = "DISMISSED"

        const val TAG_WRITE_NOT_ATTEMPTED = "NOT_ATTEMPTED"
        const val TAG_WRITE_WRITTEN = "WRITTEN"
        const val TAG_WRITE_SKIPPED_DISABLED = "SKIPPED_DISABLED"
        const val TAG_WRITE_SKIPPED_STREAM = "SKIPPED_STREAM"
        const val TAG_WRITE_SKIPPED_PLAYING = "SKIPPED_PLAYING"
        const val TAG_WRITE_SKIPPED_UNWRITABLE = "SKIPPED_UNWRITABLE"
        const val TAG_WRITE_FAILED = "FAILED"
    }
}
