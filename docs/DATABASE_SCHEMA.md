# Room Database Schema & Persistence

This document details the database architecture, entity relationships, schema definitions, and migration guidelines for **Terminus**.

---

## 1. Database Overview

Terminus uses **AndroidX Room** (SQLite) as its primary local store.
- **Database Class**: `TerminusDatabase`
- **Database File**: `terminus.db`
- **Current Version**: `28`
- **Location**: `app/src/main/java/com/necroware/terminusplayer/data/database/`

---

## 2. Entity-Relationship (ER) Diagram

```mermaid
erDiagram
    SONGS ||--o{ PLAY_EVENTS : "tracks playback history"
    SONGS ||--o| LIKED_SONGS : "records favorite status"
    SONGS ||--o{ PLAYLIST_SONGS : "ordered inclusion"
    PLAYLISTS ||--o{ PLAYLIST_SONGS : "contains ordered tracks"
    SONGS ||--o| UPLOAD_QUEUE : "queued transfer"
    SONGS ||--o| METADATA_ENRICHMENT : "tracks enrichment state and review queue"
    LYRICS_CACHE ||--o{ LYRICS_CACHE_FILES : "cascade linked file identities"

    SONGS {
        text remoteId PK "providerId || ':' || providerRemoteId"
        text providerId
        text providerRemoteId
        text title
        text artist
        text album
        text albumId
        integer duration
        text uriString
        integer dateAdded
        integer trackNumber
        integer year
        text folderPath
        integer sizeBytes
        text navidromeId
        text downloadedUri "Nullable: path to offline copy"
        text genre
        text artworkUri "Nullable: remote artwork URL or sentinel"
    }

    LIKED_SONGS {
        text songId PK "Logical ref to songs.remoteId (no SQL FK)"
        integer likedAt
        integer isLiked
        text ownership "LOCAL or SERVER"
        text remoteSongId
        integer syncPending
        integer updatedAt
    }

    PLAY_EVENTS {
        integer id PK "Auto-generated"
        text songId "Logical ref to songs.remoteId (no SQL FK)"
        text artist
        text album
        text albumId
        integer startedAtEpochMs
        integer msPlayed
        integer completed
    }

    PLAYLISTS {
        text id PK
        text name
        integer createdAt
        text serverPlaylistId
        integer syncPending
        integer deletePending
        integer remoteSongCount
        text ownerUsername
        text remoteContentSignature
        text ownership "LOCAL or SERVER"
        integer remoteSnapshotSongCount
        integer remoteSnapshotCheckedAt
        text remoteSnapshotName
        text conflictRemoteSignature
        text conflictRemoteName
        text conflictRemoteSongIds
    }

    PLAYLIST_SONGS {
        integer entryId PK "Auto-generated"
        text playlistId "Logical ref to playlists.id (no SQL FK)"
        text songId "Logical ref to songs.remoteId (no SQL FK)"
        integer position "Track ordering index"
        integer syncedToServer
    }

    UPLOAD_QUEUE {
        text songId PK "songId for upload; 'download:' + songId for download; 'upload-file:' + uri for file"
        text uriString
        text state "WAITING, UPLOADING, SUCCESS, FAILED, PERMANENT_FAILURE, ALREADY_EXISTS, QUOTA_EXCEEDED"
        integer attemptCount
        integer addedAtEpochMs
        text title
        text transferType "UPLOAD or DOWNLOAD"
        integer bytesTransferred
        integer totalBytes
        text phase
        integer forceDownload
        text partialUri
        integer maxBitRate "Nullable: target bitrate ceiling (kbps)"
        text errorMessage
        integer forceConvert
        text remoteSongId
        integer startedAtEpochMs
        integer lastProgressAtEpochMs
    }

    LYRICS_CACHE {
        text cacheKey PK
        text plainLyrics
        text syncedLyrics "LRC format string"
        integer fetchedAtEpochMs
    }

    LYRICS_CACHE_FILES {
        text fileIdentity PK
        text cacheKey FK "lyrics_cache.cacheKey (CASCADE DELETE)"
    }

    METADATA_ENRICHMENT {
        text songId PK "Logical ref to songs.remoteId"
        text status "PENDING, ENRICHED, PARTIAL, SKIPPED_LOW_CONFIDENCE, NOT_FOUND, FAILED"
        text matchSource "MUSICBRAINZ, ACOUSTID, LRCLIB, PROVIDER, MANUAL"
        real matchConfidence
        text musicBrainzRecordingId
        text musicBrainzReleaseId
        text acoustId
        text enrichedTitle
        text enrichedArtist
        text enrichedAlbum
        integer enrichedYear
        text enrichedArtworkUrl
        integer artworkWidth
        integer artworkHeight
        real artworkQualityScore
        text lyricsStatus "NOT_CHECKED, PENDING, CACHED, NOT_FOUND, FAILED"
        text manuallyEditedFields "Comma-separated protected fields"
        integer manualOverrideAtEpochMs
        integer attemptCount
        text lastError
        text lastMetadataSignature
        integer enrichedAtEpochMs
        integer nextRetryAfterEpochMs
        integer updatedAtEpochMs
        text suggestionStatus "NONE, PENDING_REVIEW, ACCEPTED, DISMISSED"
        text suggestedTitle
        text suggestedArtist
        text suggestedAlbum
        integer suggestedYear
        text suggestedArtworkUrl
        real suggestionConfidence
        text decisionReason
        text fileTagWriteStatus "NOT_ATTEMPTED, WRITTEN, SKIPPED_*"
    }
```

---

## 3. Provider-Aware Identity Principle

A key architectural rule in Terminus is the strict separation between **database IDs** and **provider IDs**:

- Devices may aggregate music from local storage (`LOCAL`) and one or more Navidrome servers (`NAVIDROME`).
- Different providers can have conflicting local IDs (e.g., track ID `101` in MediaStore vs track ID `101` in Navidrome).
- To guarantee cross-provider uniqueness without collisions:
  $$\text{remoteId} = \text{providerId} \mathbin{\Vert} \text{":"} \mathbin{\Vert} \text{providerRemoteId}$$
- All cross-table relationships (such as `liked_songs.songId`, `play_events.songId`, `playlist_songs.songId`, `playlist_songs.playlistId`) reference this composite `remoteId` or `playlists.id` **logically**. *(Note: Currently only `lyrics_cache_files` defines an explicit SQLite `@ForeignKey` with `ON DELETE CASCADE`; the other tables rely on application-level cleanup in `MusicRepository`.)*

---

## 4. Entity Specifications & Indexes

### `songs`
- **Primary Key**: `remoteId` (`TEXT`)
- **Indexes**:
  - `(providerId, providerRemoteId)` — `UNIQUE` (prevents duplicate catalog entries during scans)
  - `(artist)`
  - `(album)`
  - `(folderPath)`
  - `(genre)`
  - `(dateAdded, remoteId)` *(added in v27 for paginated enrichment candidate ordering)*

### `metadata_enrichment`
- **Primary Key**: `songId` (`TEXT`)
- **Indexes**:
  - `(status)`
  - `(nextRetryAfterEpochMs)`
  - `(status, nextRetryAfterEpochMs)`
  - `(lyricsStatus, updatedAtEpochMs)`
  - `(suggestionStatus)`

### `play_events`
- **Primary Key**: `id` (`INTEGER` auto-generated)
- **Granular Session Log**: One record per listening session. Used to generate all dynamic HUD charts (bar, line, scatter, box plot, activity heatmaps) without pre-aggregated rollup tables.
- **Indexes**:
  - `(startedAtEpochMs)`
  - `(songId)`

### `playlist_songs`
- **Primary Key**: `entryId` (`INTEGER` auto-generated)
- **Composite-Keyed Join Table**: Preserves track order explicitly via the `position` column.
- **Index**:
  - `(playlistId, position)`

---

## 5. Migration Rules & History

When modifying the database schema in Terminus:
1. **Never use `fallbackToDestructiveMigration()` in production**: Terminus stores offline user likes, play history, custom playlists, and download queues. Destructive migrations would wipe user data.
2. **Always write an explicit `Migration(from, to)`**: Test data survival across version jumps.
3. **Chunk Bulk Operations**: SQLite on Android has parameter binding limits (999 or 32766 depending on API version). Large inserts or `WHERE IN (...)` updates must be batched.

### Recent Migrations

#### `MIGRATION_23_24` (v23 $\to$ v24)
- **Goal**: Add remote album artwork support for cloud streaming providers (YouTube Music, Jamendo) and cached server sentinel URIs.
- **DDL Execution**:
  ```sql
  ALTER TABLE songs ADD COLUMN artworkUri TEXT DEFAULT NULL
  ```
- **Integrity Guarantee**: Existing local MediaStore songs and Navidrome catalog tracks default to `NULL`, falling back to embedded art extraction or server cover art proxies without data loss.

#### `MIGRATION_24_25` (v24 $\to$ v25)
- **Goal**: Enable per-job download bitrate ceilings on queued transfer jobs.
- **DDL Execution**:
  ```sql
  ALTER TABLE upload_queue ADD COLUMN maxBitRate INTEGER DEFAULT NULL
  ```
- **Integrity Guarantee**: In-flight and waiting transfers preserve their state; `maxBitRate` defaults to `NULL` (meaning unlimited/original quality) for pre-existing queue entries.

#### `MIGRATION_25_26` (v25 $\to$ v26)
- **Goal**: Introduce durable state tracking for unified background metadata enrichment, manual edit protection, and retry backoffs.
- **DDL Execution**: Creates `metadata_enrichment` along with indexes `index_metadata_enrichment_status` and `index_metadata_enrichment_nextRetryAfterEpochMs`.

#### `MIGRATION_26_27` (v26 $\to$ v27)
- **Goal**: Optimize enrichment candidate scans and retries for 5k–20k song libraries without full-table entity loads.
- **DDL Execution**: Adds composite indexes `(dateAdded, remoteId)` on `songs` and `(status, nextRetryAfterEpochMs)` and `(lyricsStatus, updatedAtEpochMs)` on `metadata_enrichment`.

#### `MIGRATION_27_28` (v27 $\to$ v28)
- **Goal**: Persist audit decision reasons, optional local file tag writeback outcomes, and uncertain `PENDING_REVIEW` suggestions.
- **DDL Execution**: Adds `suggestionStatus`, `suggestedTitle`, `suggestedArtist`, `suggestedAlbum`, `suggestedYear`, `suggestedArtworkUrl`, `suggestionConfidence`, `decisionReason`, and `fileTagWriteStatus` to `metadata_enrichment`, plus `index_metadata_enrichment_suggestionStatus`.

---

## 6. Remote Track Persistence & Deletion Protection

Terminus supports on-demand remote tracks from providers that are not fully scanned into the library during periodic sync:
- **YouTube Music** (`providerId = "youtube"`) and **Jamendo** (`providerId = "jamendo"`).
- When a user interacts with a remote track (plays, likes, adds to playlist, or downloads), `MusicRepository.ensureTrackPersisted()` or `ensureTracksPersisted()` inserts the track into the `songs` table with its canonical `remoteId`.
- **Sync Deletion Protection**: Inside [MusicRepository.syncLibrary()](file:///home/amns/Projects/Terminus/app/src/main/java/com/necroware/terminusplayer/data/repository/MusicRepository.kt), the catalog reconciliation query specifically excludes these providers:
  ```kotlin
  val currentToDelete = currentSongs.values
      .filter { it.providerId != "jamendo" && it.providerId != "youtube" && it.providerId !in failedProviders && it.remoteId !in scannedIds }
      .map { it.remoteId }
  ```
  This ensures that full-library synchronization of local files or Navidrome servers never purges persisted YouTube or Jamendo favorites, playlist members, or offline downloads.
