package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity

enum class MetadataEnrichmentStage {
    UNCHECKED,
    ENRICHING,
    COMPLETED,
    PARTIAL,
    UNAVAILABLE
}

enum class LyricsEnrichmentStage {
    UNCHECKED,
    CHECKING,
    AVAILABLE,
    UNAVAILABLE
}

data class TrackEnrichmentUiState(
    val metadataStage: MetadataEnrichmentStage = MetadataEnrichmentStage.UNCHECKED,
    val lyricsStage: LyricsEnrichmentStage = LyricsEnrichmentStage.UNCHECKED
) {
    fun nowPlayingStatusText(): String? = when (metadataStage) {
        MetadataEnrichmentStage.ENRICHING -> "ENRICHING METADATA…"
        MetadataEnrichmentStage.COMPLETED -> "METADATA ENRICHED"
        MetadataEnrichmentStage.PARTIAL -> "METADATA PARTIAL"
        MetadataEnrichmentStage.UNAVAILABLE -> "METADATA UNAVAILABLE"
        MetadataEnrichmentStage.UNCHECKED -> "METADATA NOT CHECKED"
    }

    fun lyricsPlaceholderText(): String = when (lyricsStage) {
        LyricsEnrichmentStage.CHECKING -> "> LYRICS · CHECKING…"
        LyricsEnrichmentStage.UNCHECKED -> "> LYRICS · NOT YET CHECKED"
        LyricsEnrichmentStage.UNAVAILABLE -> "> LYRICS · UNAVAILABLE"
        LyricsEnrichmentStage.AVAILABLE -> "> LYRICS"
    }
}

fun resolveTrackEnrichmentUiState(
    entity: MetadataEnrichmentEntity?,
    isActivelyRunning: Boolean,
    hasDisplayableLyrics: Boolean
): TrackEnrichmentUiState {
    val metadataStage = when {
        isActivelyRunning || entity?.status == MetadataEnrichmentEntity.STATUS_PENDING ->
            MetadataEnrichmentStage.ENRICHING
        entity == null ->
            MetadataEnrichmentStage.UNCHECKED
        entity.status == MetadataEnrichmentEntity.STATUS_ENRICHED ->
            MetadataEnrichmentStage.COMPLETED
        entity.status == MetadataEnrichmentEntity.STATUS_PARTIAL ->
            MetadataEnrichmentStage.PARTIAL
        entity.status == MetadataEnrichmentEntity.STATUS_NOT_FOUND ||
            entity.status == MetadataEnrichmentEntity.STATUS_SKIPPED_LOW_CONFIDENCE ||
            entity.status == MetadataEnrichmentEntity.STATUS_FAILED ->
            MetadataEnrichmentStage.UNAVAILABLE
        else -> MetadataEnrichmentStage.UNCHECKED
    }

    val lyricsStage = when {
        hasDisplayableLyrics || entity?.lyricsStatus == MetadataEnrichmentEntity.LYRICS_CACHED ->
            LyricsEnrichmentStage.AVAILABLE
        isActivelyRunning ||
            entity?.lyricsStatus == MetadataEnrichmentEntity.LYRICS_PENDING ||
            entity?.status == MetadataEnrichmentEntity.STATUS_PENDING ->
            LyricsEnrichmentStage.CHECKING
        entity == null || entity.lyricsStatus == MetadataEnrichmentEntity.LYRICS_NOT_CHECKED ->
            LyricsEnrichmentStage.UNCHECKED
        else ->
            LyricsEnrichmentStage.UNAVAILABLE
    }

    return TrackEnrichmentUiState(
        metadataStage = metadataStage,
        lyricsStage = lyricsStage
    )
}
