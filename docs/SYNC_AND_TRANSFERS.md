# Sync, Transfers & Offline Engine

This document details the synchronization mechanics, WorkManager background jobs, transfer pipeline (uploads and downloads), and offline caching in **Terminus**.

---

## 1. Sync Architecture Overview

Terminus integrates with personal Navidrome servers using the Subsonic API standard. Because mobile network connectivity can be intermittent, all synchronization and file transfer operations are managed through **AndroidX WorkManager** and local persistence in Room.

```mermaid
flowchart TD
    subgraph UI ["Trigger Layer"]
        MANUAL["User Pull-to-Refresh / Settings Trigger"]
        AUTO["Periodic Sync (WorkManager PeriodicRequest)"]
        TRANSFER_BTN["Download / Upload Action in UI"]
    end

    subgraph Workers ["WorkManager Workers (@HiltWorker)"]
        LSW["LibrarySyncWorker"]
        USW["UploadWorker (Transfers)"]
        PSW["PlaylistSyncWorker"]
        LSW_LIKE["LikeSyncWorker"]
        MEW["MetadataEnrichmentWorker (+ LyricsCacheWorker forwarder)"]
    end

    subgraph Repositories ["Repository Abstraction"]
        MR["MusicRepository"]
        TUR["NavidromeUploadRepository"]
        DTR["DownloadTransferRepository"]
        PR["PlaylistRepository"]
        MER["MetadataEnrichmentRepository"]
    end

    subgraph RemoteServer ["Navidrome Server (Subsonic API)"]
        REST["REST Endpoints (/rest/search3, /rest/upload, /rest/stream, etc.)"]
    end

    subgraph LocalStorage ["Local SQLite & Media Storage"]
        QUEUE[("upload_queue table")]
        SONGS[("songs table")]
        PLAYLISTS[("playlists & playlist_songs tables")]
        FILES["Local Filesystem / Offline Storage"]
    end

    MANUAL --> LSW
    AUTO --> LSW
    TRANSFER_BTN --> USW

    LSW --> MR
    USW --> TUR
    USW --> DTR
    PSW --> PR
    LSW_LIKE --> MR
    MEW --> MER
    MER --> MR

    MR <-->|"Subsonic API"| REST
    TUR -->|"Multipart Upload"| REST
    DTR -->|"Stream / Download"| REST

    TUR <--> QUEUE
    DTR <--> QUEUE
    MR <--> SONGS
    PR <--> PLAYLISTS
    DTR --> FILES
```

---

## 2. Transfer Pipeline: Uploads and Offline Downloads

The `UploadWorker` is a unified transfer engine responsible for both:
1. **Uploading local audio tracks** to the Navidrome server.
2. **Downloading remote tracks** for offline playback on the device.

### Transfer State Machine

The state of every transfer is tracked in the `upload_queue` table:

```mermaid
stateDiagram-v2
    [*] --> WAITING: User Enqueues Track / Download
    
    WAITING --> UPLOADING: UploadWorker claims item
    
    UPLOADING --> SUCCESS: HTTP 200 / File Transferred Successfully
    SUCCESS --> [*]: Reconcile with local metadata & finish

    UPLOADING --> FAILED: Network drop / Timeout (attemptCount < 3)
    FAILED --> WAITING: Exponential backoff retry

    UPLOADING --> PERMANENT_FAILURE: 401 Unauthorized / Corrupt File / Quota Exceeded / attemptCount >= 3
    PERMANENT_FAILURE --> [*]: User notified via UI error banner

    UPLOADING --> [*]: User Cancels via Notification action
```

### Foreground Notification & Cancellation

To prevent Android from killing transfer jobs while large music files are being transmitted in the background:
- `UploadWorker` promotes itself to an Android Foreground Service using `setForeground(ForegroundInfo(...))`.
- An active notification displays bytes transferred, total size, percentage progress, and a **Cancel** action intent.
- `CancelUploadNotificationReceiver` listens for user cancellation taps, cancels the active coroutine job, and resets queue state.

### Download Lifecycle & Quality Ceilings

The download subsystem is orchestrated via [DownloadTransferRepository](file:///home/amns/Projects/Terminus/app/src/main/java/com/necroware/terminusplayer/data/repository/DownloadTransferRepository.kt) and implemented in [MusicRepository.downloadSong()](file:///home/amns/Projects/Terminus/app/src/main/java/com/necroware/terminusplayer/data/repository/MusicRepository.kt):

1. **Queue Creation & Per-Job Settings**:
   - When downloads are enqueued via `UploadQueueManager.enqueueDownloads()`, the user's active `downloadMaxBitRate` preference is captured and persisted directly in `upload_queue.maxBitRate`.
   - Existing queued jobs preserve their configured bitrate ceiling; changing the setting in the UI later does not retroactively change or corrupt pending jobs.
2. **Provider-Specific Bitrate Handling**:
   - **Navidrome**: If `maxBitRate` is specified, `subsonicApi.stream(maxBitRate = ..., targetFormat = "mp3")` is called. If transcoding fails or is unsupported on the server (`DownloadFormatUtils.isTranscodingFailure()`), the worker automatically falls back to downloading the original stream via `subsonicApi.download()`.
   - **YouTube Music**: `YouTubeStreamResolver.selectAudioFormat()` selects the adaptive audio format meeting the bitrate ceiling (or the lowest available if all exceed it). If HTTP 403 or 410 is encountered due to token expiration, the resolver cache is invalidated, and a fresh stream URL is fetched and retried once before reporting an error.
3. **Format & Extension Verification ([DownloadFormatUtils](file:///home/amns/Projects/Terminus/app/src/main/java/com/necroware/terminusplayer/util/DownloadFormatUtils.kt))**:
   - File extensions and MIME types are derived from actual server response headers (`Content-Type` and `Content-Disposition`) rather than assumed from requested formats.
   - Files are stored with their true container extension (`.flac`, `.m4a`, `.webm`, `.opus`, `.mp3`).
4. **Atomic Commit & MediaStore Publishing**:
   - Initial output stream writes to a file with `MediaStore.Audio.Media.IS_PENDING = 1` or an uncommitted document in the custom SAF download folder.
   - On byte stream completion, `destination.publish()` sets `IS_PENDING = 0`, commits the file, and links `songDao.setDownloadedUri(songId, uri)`.
   - If a previous download existed under a different format/URI, `cleanupInterruptedDownload(previousDownloadedUri)` safely removes the stale file.
   - On cancellation or failure, `destination.delete()` is called immediately to prevent corrupted partial files from remaining on disk.
   - Metadata and lyrics enrichment is scheduled via `MetadataEnrichmentScheduler` (`MetadataEnrichmentWorker`). Missing download tags are also backfilled immediately when supported via `AudioTagWriter`.

---

## 3. Library Synchronization Flow (`LibrarySyncWorker`)

```mermaid
sequenceDiagram
    autonumber
    participant W as LibrarySyncWorker
    participant Repo as MusicRepository
    participant Prov as NavidromeProvider
    participant API as Subsonic REST API
    participant DB as TerminusDatabase

    W->>Repo: syncLibrary()
    Repo->>Prov: fetchRemoteCatalog()
    loop Paginated rest/search3 (songCount=500, songOffset)
        Prov->>API: /rest/search3 (query="", songCount=500, songOffset)
        API-->>Prov: Track Page with Metadata & Navidrome IDs
    end
    
    Prov-->>Repo: Deduplicated List<SongEntity> (or throws on mid-sync error)
    Repo->>DB: Query existing remoteIds for provider
    DB-->>Repo: Existing Catalog

    Note over Repo: Compute Catalog Diff (Additions, Modifications, Deletions)
    Note over Prov,DB: Mid-sync failures abort before reconciliation, preserving existing rows
    
    Repo->>DB: songDao.upsert(newOrUpdatedSongs)
    Repo->>DB: songDao.deleteRemoved(staleSongs)
    
    Repo-->>W: SyncResult(success = true)
    W-->>W: Result.success()
```

---

## 4. Conflict Resolution Strategy

### Liked Songs (`LikeSyncWorker`)
- **Local Star Wins**: If a track is liked locally while offline, its `syncPending = true` flag persists. On reconnect, the star is synced to the server.
- **Server Updates**: Server stars are merged into `liked_songs`. If there is a dispute, latest `updatedAt` timestamp determines priority.

### Playlists (`PlaylistSyncWorker`)
- **Server Signature Checking**: Every playlist sync computes a `remoteContentSignature` based on track IDs and order.
- **Conflict Flagging**: If a playlist was modified both locally and on the server simultaneously, `conflictRemoteSignature` and `conflictRemoteSongIds` are recorded, and the UI presents a conflict resolution prompt rather than destructively overwriting user playlists.

---

## 5. Background Metadata Enrichment (`MetadataEnrichmentWorker`)

- **Legacy Upgrade Safety**: Deprecated [`LyricsCacheWorker`](file:///home/amns/Projects/Terminus/app/src/main/java/com/necroware/terminusplayer/sync/LyricsCacheWorker.kt) remains as a forwarding worker so persisted pre-enrichment WorkManager jobs migrate into `MetadataEnrichmentWorker` without `ClassNotFoundException` crashes (removal planned after 2 release cycles).
- **Offline-First Single-Track Flow**: `MetadataEnrichmentScheduler.scheduleSong()` runs without a network constraint to evaluate embedded file tags, local artwork dimensions, and `.lrc`/embedded lyrics offline; if remote MusicBrainz / Cover Art Archive / LRCLIB lookup is needed while offline (`DeferredOffline`), `MetadataEnrichmentWorker` schedules `scheduleSongWhenConnected()` (`NetworkType.CONNECTED`) instead of consuming retry attempts.
- **Bounded Sweep & Continuation**: Library sweeps select bounded batches via SQL `UNION ALL` + `LIMIT` (`findCandidateSongIds`), chain follow-up batches via `scheduleSweepContinuation()` up to `MAX_CONTINUATION_STEPS = 1_000`, respect `OptionalWorkGate`, and use exponential backoff (`BackoffPolicy.EXPONENTIAL`).
- **Mixed-Batch Rescheduling & Optional Local File Writeback**: On mixed batches, only `deferredRetryIds` / `deferredOfflineIds` are re-enqueued so completed items are never re-processed. When `UserPreferences.writeEnrichedTagsToFiles` is enabled, [`ScopedStorageAudioTagUpdater`](file:///home/amns/Projects/Terminus/app/src/main/java/com/necroware/terminusplayer/data/repository/enrichment/LocalAudioTagWriteCoordinator.kt) updates local/downloaded audio files outside Room transactions while skipping streams and tracks actively playing in [`ActivePlaybackMonitor`](file:///home/amns/Projects/Terminus/app/src/main/java/com/necroware/terminusplayer/data/repository/enrichment/LocalAudioTagWriteCoordinator.kt).
