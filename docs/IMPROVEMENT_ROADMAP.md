# Terminus – Prioritized Improvement Roadmap (P0–P4)

This roadmap translates the findings in [AUDIT_AND_KNOWN_ISSUES.md](file:///home/amns/Projects/Terminus/docs/AUDIT_AND_KNOWN_ISSUES.md) into a sequenced, technically grounded execution plan.

---

## P0 – Critical Gaps (Reliability, Audio Correctness, Security & Scaling Foundations)

### P0-1: Enable Audio Focus & Interruption Handling *(Completed in Source — Pending Device QA)*
- **Status Update:** Configured `createMusicAudioAttributes()` (`C.USAGE_MEDIA`, `C.AUDIO_CONTENT_TYPE_MUSIC`) and `handleAudioFocus = true` on `ExoPlayer.Builder` in `MusicService.kt` while keeping `setHandleAudioBecomingNoisy(true)`.
- **Verification:** Covered in `PlaybackReliabilityAndSecurityTest` and `MusicServiceReliabilityTest`; real hardware call/navigation transitions still need on-device verification.

### P0-2: Remove Audio-Thread Logging & Enable Float PCM Pipeline
- **Problem:** `TerminusEqualizerAudioProcessor.queueInput()` allocates formatted strings (`logDebug`) every 40 buffers on ExoPlayer's real-time audio thread; `MusicService.kt` forces `.setEnableFloatOutput(false)`, converting 24/32-bit/float PCM to 16-bit integer before DSP.
- **Why it matters:** Real-time audio-thread allocations cause buffer underruns/glitches; 16-bit truncation wastes `Double`-precision EQ headroom and degrades Hi-Res playback.
- **Competitor standard:** Zero-allocation float/32-bit DSP pipelines (Poweramp, UAPP).
- **Implementation:** Remove/gate `logDebug` in `queueInput()`, enable `.setEnableFloatOutput(true)` on `DefaultAudioSink.Builder`, and update `AudioSpectrum` to accept `ENCODING_PCM_FLOAT` (or convert to 16-bit only inside `TeeAudioProcessor` sink).
- **Expected benefit:** Glitch-free DSP and full Hi-Res dynamic range preservation.
- **Complexity:** Low–Medium | **Dependencies:** None.

### P0-3: Centralize `onPlayerError` Queue Recovery *(Completed)*
- **Status Update:** Removed duplicate `removeMediaItem()` recovery from `PlaybackController.listener.onPlayerError` and made `MusicService` the sole owner via `PlaybackErrorRecoveryCoordinator`, preserving UI error reporting through `connectionError` and `PlaybackErrorEvent`.
- **Verification:** Covered in `PlaybackReliabilityAndSecurityTest`.

### P0-4: Harden Release Security & In-App Updater *(Partially Completed)*
- **Completed:** Restricted `TEST_EQ_*` intents to `BuildConfig.DEBUG` with strict action allowlist and extras validation in `DiagnosticIntentPolicy` (`MusicService.kt`).
- **Remaining:** Embed an ECDSA public key via `BuildConfig` and sign manifests in `scripts/release.sh`; assign `downloadJob` in `DefaultAppUpdateRepository.startDownload()`; replace global `usesCleartextTraffic="true"` / `allowBackup="true"` with `network_security_config.xml` and `dataExtractionRules`/`fullBackupContent`.
- **Complexity:** Low–Medium | **Dependencies:** None.

### P0-5: Remove 10,000-Track Navidrome Cap & Chunk All `IN (:ids)` Queries *(Partially Completed)*
- **Completed:** `NavidromeProvider.syncLibrary()` now paginates `rest/search3` using `songOffset` (`DEFAULT_SYNC_PAGE_SIZE = 500`) with deduplication, cancellation checks, and atomic error preservation (`NavidromePaginationSyncTest`).
- **Remaining:** Audit remaining legacy `IN (:ids)` callers (`MusicRepository.getMostPlayed()`, `removeSongsFromPlaylist()`, `syncPendingPlaylists()`) to ensure `sqliteQueryBatches()` is applied consistently.
- **Complexity:** Low | **Dependencies:** None.

---

## P1 – Major Improvements (Professional Player Capabilities)

### P1-1: Move Sleep Timer into `MusicService`
- **Problem:** Sleep timer lives in `PlaybackViewModel` (`viewModelScope`) and dies if the Activity/ViewModel is destroyed in the background.
- **Implementation:** Run the timer in `MusicService` (with optional volume fade-out) and broadcast remaining time through `PlaybackController`.
- **Complexity:** Low | **Dependencies:** None.

### P1-2: Add ReplayGain / Loudness Normalization
- **Problem:** No `REPLAYGAIN_TRACK_GAIN` / `REPLAYGAIN_ALBUM_GAIN` support across local files, Navidrome, or YouTube.
- **Competitor standard:** Poweramp, Symfonium, and Musicolet all normalize track/album loudness.
- **Implementation:** Parse ReplayGain tags (via `jaudiotagger` / Subsonic `replayGain` fields) into `SongEntity` and apply pre-EQ linear gain in `TerminusEqualizerAudioProcessor` with fallback preamp for untagged tracks.
- **Complexity:** Medium | **Dependencies:** P0-2 (float PCM), Room migration.

### P1-3: Room FTS4 Search & SQL Album Projections
- **Problem:** `SongDao.searchSongs` uses `LIKE '%query%'` full-table scans; `observeAllAlbums()` loads and groups all `SongEntity` rows in memory.
- **Implementation:** Add an `@Fts4(contentEntity = SongEntity::class)` table for instant search and a Room `@Query` returning an `AlbumSummary` projection.
- **Complexity:** Medium | **Dependencies:** Room migration (v28+).

### P1-4: Offline Scrobble Retry Queue
- **Problem:** `MusicRepository.scrobble()` silently drops failed network scrobbles.
- **Implementation:** Persist failed scrobbles in a `pending_scrobbles` Room table with `startedAtEpochMs` and flush via WorkManager (`NetworkType.CONNECTED`).
- **Complexity:** Low–Medium | **Dependencies:** Room migration.

### P1-5: Fix `WaveformExtractor` PCM Decoding & HTTP Headers
- **Problem:** Assumes 16-bit LE PCM without checking `MediaFormat.KEY_PCM_ENCODING`, drops channels >1, and omits HTTP headers/User-Agent.
- **Implementation:** Branch on `KEY_PCM_ENCODING` (8/16/24/32-bit int and float), downmix all channels, and pass `User-Agent`/auth headers to `MediaExtractor.setDataSource(uri, headers)`.
- **Complexity:** Medium | **Dependencies:** None.

### P1-6: Comprehensive Accessibility Pass
- **Problem:** Unlabeled ASCII controls (`|<<`, `>>|`, `︿`, `[ ON ]`), `<48dp` compact transport buttons, and clipped `9.sp` bottom nav labels.
- **Implementation:** Add `contentDescription`, `Role.Button`/`Role.Switch`, `minimumInteractiveComponentSize()`, and `TextOverflow.Ellipsis` with scalable typography.
- **Complexity:** Medium | **Dependencies:** None.

---

## P2 – Significant Enhancements

### P2-1: True Dual-Player Overlapping Crossfade & Audio Offload Mode
- **Problem:** Current crossfade is a single-player volume dip; no `AudioOffloadPreferences` for battery-efficient playback when EQ/visualizer are off.
- **Implementation:** Dual-`ExoPlayer` crossfade handoff (or PCM mixer) and `AudioOffloadPreferences` toggle when DSP/spectrum are inactive.
- **Complexity:** High | **Dependencies:** P0-1, P0-3.

### P2-2: Folder Hierarchy & Genre Browsing Tabs
- **Problem:** `LibraryTab` lacks Folder and Genre views despite `folderPath` and `genre` already being indexed in `SongEntity`.
- **Implementation:** Add `FOLDERS` and `GENRES` tabs backed by SQL queries on `folderPath` and normalized genres.
- **Complexity:** Medium | **Dependencies:** None.

### P2-3: Android Auto (`MediaLibraryService`) & Glance Home Widget
- **Problem:** `MusicService` extends `MediaSessionService` without a browse tree; no home screen widget exists.
- **Implementation:** Upgrade to `MediaLibraryService` (`onGetLibraryRoot`/`onGetChildren`) and add a `androidx.glance:glance-appwidget` terminal widget.
- **Complexity:** Medium–High | **Dependencies:** P0-1.

### P2-4: 10-Band / Parametric Equalizer & Stereo Balance
- **Problem:** Fixed 5-band EQ limits precision headphone correction (AutoEq).
- **Implementation:** Extend `TerminusEqualizerAudioProcessor` (already arbitrary-band capable) to 10+ bands with configurable frequency/Q and channel balance.
- **Complexity:** Medium | **Dependencies:** P0-2.

### P2-5: Extend `jaudiotagger` (ReplayGain) & Enhance M3U `#EXTINF` Import
- **Status Update:** `jaudiotagger` has already been expanded beyond `FieldKey.LYRICS` into download tag backfill (`AudioTagWriter.writeMissingTags`) and opt-in local file tag writeback (`AudioTagWriter.writeEnrichedTags` + `ScopedStorageAudioTagUpdater`).
- **Remaining Opportunity:** Parse ReplayGain tags into `SongEntity` (or optionally add an inspection dialog) and parse `#EXTINF` metadata in `PlaylistImportUtils`.
- **Complexity:** Low–Medium | **Dependencies:** None.

### P2-6: Compose UI, ViewModel & Service Test Coverage
- **Status Update:** `SettingsViewModelTest` and 7 metadata enrichment unit/integration test suites were added (352 JVM unit tests total).
- **Remaining Gap:** `MusicService`, `PlaybackController`, most ViewModels (`PlaybackViewModel`, `LibraryViewModel`, etc.), and Compose screens still have minimal or zero automated test coverage.
- **Implementation:** Add `ui-test-junit4` smoke tests (`PlayerPanel`, `QueueSheet`, `LibraryScreen`) and unit tests for remaining ViewModels and `MusicRepository`.
- **Complexity:** Medium | **Dependencies:** None.

---

## P3 – Minor Improvements

1. **Fix Compose Recomposition Hotspots:** Isolate `PlaybackProgressSection` (`NowPlayingScreen.kt:134`) and `CrtCollapseOverlay` (`CrtOverlay.kt:106`) state reads to draw/subcomposable scope; convert `BlockSeekBar` (44 `Box`es) and `SoundControl` (18 `Box`es) to `Canvas`; remove `index` from `PlaylistDetailScreen` `LazyColumn` key; `remember` `allSettingItems` in `SettingsScreen`; replace `QueueSheet` `.offset` with `.graphicsLayer`.
2. **Wire Playlist Track Reorder UI:** Expose drag handles on `PlaylistDetailScreen` for the already-implemented `PlaylistDetailViewModel.movePlaylistEntry()`.
3. **Fix `GapFinderViewModel` Polling & `StatsScreen` Download Retry:** Poll `fetchStatus()` while `status.running == true`; wire `retryAllFailedDownloads` separately from `retryAllFailedUploads` in `StatsScreen`.
4. **Harden YouTube & LrcLib Clients:** Honor `forceRefresh = true` in `YouTubeStreamResolver`, bound `streamCache` with `LruCache`/TTL eviction, URL-encode `continuation` in `YouTubeInnerTubeClient`, cap concurrency in `YouTubeMusicProvider.resolveStreamUrls()`, and switch `LrclibApiService` to direct Moshi deserialization.
5. **Separate `upload_queue` Status Keys:** Prevent upload and download rows for the same `songId` from colliding in `observeSongTransferStatuses()`.

---

## P4 – Polish

1. **Deduplicate Internal Helpers:** Consolidate `LrclibLyricsRepository.parseLrc()` with `LyricsText.parseLyricsText()`, unify the 3 identical string normalizers, and remove the 3 duplicate SQL queries in `PlaylistDao` / `LikedSongDao`.
2. **Hoist `Path()` Allocation in `VinylRecord` (`PlaybackArtStyles.kt:213`):** Allocate outside `Canvas.onDraw`.
3. **Accurate `isSampled` Flag in `LocalAudioArtFetcher`:** Return `isSampled = true` when `inSampleSize > 1` or `loadThumbnail` downscales.
4. **Playback Speed / Pitch Control & A-B Loop:** Expose ExoPlayer `PlaybackParameters(speed, pitch)` and A-B loop markers in `NowPlayingScreen`.
5. **Clean Up Legacy `jamendo` References:** Either bind a `JamendoProvider` or remove dead `jamendo` branches in `MusicService` and `MusicRepository`.
