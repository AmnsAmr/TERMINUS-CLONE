# Terminus – Technical Audit & Known Issues

*Audit baseline: `v0.3.2` (`versionCode = 5`), `minSdk = 29`, `targetSdk = 34`, Kotlin `2.0.21`, Media3 `1.4.0`, Room `2.6.1`, Compose BOM `2024.06.00`.*

---

## 1. Current State & Maturity Summary

Terminus is an ambitious multi-source Android music player combining **local storage (`MediaStore`)**, **Navidrome / Subsonic** (including custom upload and GapFinder endpoints), and **YouTube Music (`InnerTube`)** inside a custom retro-terminal Jetpack Compose UI.

**Overall Maturity: Early-to-Mid Beta**
- **Strong foundations:** Analytic 5-band RBJ peaking biquad DSP (`TerminusEqualizerAudioProcessor`), zero-allocation real-time FFT/beat capture (`AudioSpectrum`), GPU AGSL feedback shader visualizer (`WarpVisualizer`), Media3 `AudioAttributes` focus management + centralized `MusicService` error recovery, `BuildConfig.DEBUG`-gated diagnostics, paginated Navidrome catalog sync (`songOffset`), explicit Room migrations (`5->6` through `27->28`), unified confidence-gated metadata enrichment (`MetadataEnrichmentRepository` + `MetadataEnrichmentWorker`), Macrobenchmark/Baseline Profile scaffolding (`:benchmark`), and 387 JVM unit tests across 72 test suites.
- **Primary gaps:** Forced 16-bit PCM truncation before DSP, audio-thread diagnostic logging, single-player volume-ramp crossfade, unchunked SQLite `IN (:ids)` edge cases in legacy callers, unsigned release update manifests / broken `downloadJob` cancel, unavailable native Chromaprint fingerprinting, sparse accessibility, and minimal Compose UI / on-device service test execution.

---

## 2. Feature Maturity Inventory

| Area | Key Implementations | Maturity |
| :--- | :--- | :--- |
| **Architecture & DI** | Single `:app` module + `:benchmark` module; Hilt, Room, Media3, DataStore, WorkManager, Retrofit/Moshi, Coil. 13 `ViewModel`s with `StateFlow`. | **Solid** (`MusicRepository` is a large multi-responsibility hub). |
| **Playback & DSP** | `MusicService` (`MediaSessionService`, `C.USAGE_MEDIA` + `handleAudioFocus = true`, sole `PlaybackErrorRecoveryCoordinator`, debug-gated `TEST_EQ_*`), `PlaybackController` (fast-path, offline filtering), `TerminusEqualizerAudioProcessor` (5-band RBJ biquad + `tanh` limiter), `AudioOutputDeviceManager`, `ExternalPlaybackActivity`. | **Solid / Mixed** (DSP math & focus configured; float PCM still disabled and crossfade is volume-ramp only). |
| **Music Sources** | `LocalMediaProvider` (`MediaStore`), `NavidromeProvider` (`SubsonicApiService` with `songOffset` pagination + `NavidromeNativeApiService`), `YouTubeMusicProvider` (`YouTubeInnerTubeClient` + `YouTubeStreamResolver`). `jamendo` is referenced in filters but unbound. | **Functional / Solid Sync** (Navidrome supports >10k paginated sync safely; YouTube relies on unauthenticated `WEB_REMIX`/`VISIONOS` scraping). |
| **Library & Metadata** | `SONGS`, `LOCAL_MUSIC`, `ALBUMS`, `ARTISTS`, `YOUTUBE` tabs; genre normalization (`GenreMetadata`); unified background metadata enrichment (`MetadataEnrichmentRepository`, MusicBrainz/CAA/LRCLIB, `AlbumLookupCache`, suspicious metadata detection & `PENDING_REVIEW` suggestion review in `SettingsScreen`, opt-in local file tag writeback via `AudioTagWriter`); 1:1 local-to-Navidrome linking; GapFinder. | **Intermediate–Solid** (lacks Folder view, Genre tab, Smart playlists, full manual tag editor, and bundled Chromaprint native lib). |
| **Database & Caching** | Room v28 (`terminus.db`), 9 entities (`metadata_enrichment` added in v26, indexed in v27, review/audit columns added in v28), `lyrics_cache` + `lyrics_cache_files` (`ON DELETE CASCADE`), `WF02` binary waveform cache, Coil cache with `ArtworkInvalidationBus`, `LruCache(128)` for `Palette`. | **Mixed** (solid migrations; lacks FTS, SQL album projections, and FKs on core tables). |
| **Playlists, Likes & Stats** | Local/Server playlists with 3-way conflict resolution (`PlaylistConflictPolicy`), M3U import, `LikeSyncWorker`, `ActivePlayTracker` (90% threshold), Subsonic `rest/scrobble`, `StatsScreen` charts. | **Mature** (`PlaylistDetailViewModel.movePlaylistEntry` lacks UI drag handle; scrobble errors are dropped). |
| **Sync & Transfers** | `UploadWorker` (sequential uploads/downloads, quota + bulk dedup, SAF/MediaStore `IS_PENDING`, pause/cancel notifications), `LibrarySyncWorker` (12h), `PlaylistSyncWorker`, `MetadataEnrichmentWorker` (+ `LyricsCacheWorker` legacy forwarder), `OptionalWorkGate`. | **Solid** (`upload_queue` PK design causes upload/download status map collisions). |
| **Lyrics, Art & Search** | Unified metadata & 4-tier lyrics enrichment (`jaudiotagger` embedded + `.lrc` sidecar -> Room cache -> provider -> `LrclibApiService` with 24h negative cache); Cover Art Archive quality-assessed art + `LocalAudioArtFetcher` + live Coil invalidation; `LIKE` search. | **Solid / Functional** (search still needs Room FTS; Chromaprint fingerprinting explicitly unavailable). |
| **UI, Theme & Visuals** | 16 themes, 15 color overrides, `JetBrains Mono`, `PlayerPanel` (`AnchoredDraggableState`), `SwipeSkipPager`, `QueueSheet` with undo, `WarpVisualizer` (AGSL API 34+ / Canvas API 29-33), 6 `PlaybackArtStyle`s. | **Polished visuals, weak a11y** (a few per-frame Compose recomposition hotspots). |
| **Testing & Release** | 72 unit test suites (387 JVM unit tests passing, including `PlaybackReliabilityAndSecurityTest`, `NavidromePaginationSyncTest`, `SettingsViewModelTest`, and enrichment suites), 12 instrumented test files (compile-verified; Room migrations + DAO scale + workers + `MusicServiceReliabilityTest`), `:benchmark` suite, `JankStatsHelper`, `scripts/release.sh`. | **Lopsided** (0 Compose UI tests, most ViewModels uncovered; on-device instrumentation not yet run on hardware). |

---

## 3. Competitive Gap Analysis

Compared against **Poweramp**, **Musicolet**, **Symfonium**, and **USB Audio Player PRO (UAPP)**:

1. **Audio Focus & Interruption Handling (vs. All):** Terminus does not configure ExoPlayer audio focus or `AudioManager`, causing it to play over calls, navigation, and other media apps.
2. **Hi-Res PCM, Audio Offload & USB DAC (vs. Poweramp, UAPP, Symfonium):** `setEnableFloatOutput(false)` truncates 24/32-bit/float audio to 16-bit PCM before DSP. No `AudioOffloadPreferences` and no USB DAC bit-perfect/direct output.
3. **ReplayGain / Loudness Normalization (vs. Poweramp, Symfonium, Musicolet):** No `REPLAYGAIN_TRACK_GAIN` / `REPLAYGAIN_ALBUM_GAIN` parsing or preamp application.
4. **True Overlapping Crossfade (vs. Poweramp, Symfonium):** Single-player `player.volume` ramp creates a dip rather than overlapping dual-buffer mixing.
5. **Flexible Equalizer (vs. Poweramp):** Fixed 5-band peaking EQ (`60/230/910/3600/14000 Hz`) rather than 10+ graphic/parametric bands, stereo balance, or AutoEq import.
6. **Large-Library Browsing & Scalability (vs. Symfonium, Musicolet):** Navidrome sync caps at 10,000 tracks; no Folder browser, Genre browser, Smart/Dynamic playlists, Multi-queue, or FTS search.
7. **Android Ecosystem Integration (vs. Symfonium, Poweramp, Musicolet):** No Home Screen Widgets (`AppWidgetProvider` / Glance), no Chromecast/UPnP/DLNA, no `MediaLibraryService` browse tree for Android Auto, and no offline scrobble retry queue.
8. **Manual Full Tag Editor & Chromaprint Native Binary (vs. Musicolet, Poweramp):** `AudioTagWriter` now populates missing download tags and supports opt-in local enriched tag writeback (`MP3`/`FLAC`/`M4A`/`MP4`/`OGG`), but Terminus intentionally omits a general manual tag editor UI and does not bundle a native Chromaprint `.so` library (`NoOpAudioFingerprintProvider`).

---

## 4. Third-Party Library & Reinvented Functionality Audit

| Component | Current Implementation | Library / Existing Dep Evaluation | Recommendation |
| :--- | :--- | :--- | :--- |
| **YouTube InnerTube** | Raw `OkHttpClient` + `org.json.JSONObject` in `YouTubeInnerTubeClient.kt`; `@JsonClass` models in `YouTubeModels.kt` are unused. | Existing **Retrofit + Moshi** vs. `NewPipeExtractor` (GPL-3.0). | **Use existing Moshi/Retrofit** for typed JSON where stable. Avoid `NewPipeExtractor` unless signature-cipher breaking forces it (heavy + GPL-3.0). |
| **LrcLib API** | `LrclibApiService` returns `ResponseBody` and manually runs `recordAdapter.fromJson()`. | Existing **`retrofit-moshi`** converter. | **Switch to direct Retrofit Moshi return types** (`LrclibRecord` / `List<LrclibRecord>`). |
| **LRC Parser & Normalizers** | Duplicated LRC parser (`LrclibLyricsRepository.parseLrc` vs `LyricsText.parseLyricsText`) and 3 identical normalizers. | None needed. | **Keep custom, consolidate internally.** |
| **M3U Import** | `PlaylistImportUtils.parseM3u` skips all `#` lines, ignoring `#EXTINF` artist/title/duration. | None needed (JVM M3U libs are sparse/unmaintained). | **Keep custom, parse `#EXTINF`** and reuse `LyricsTrackMatching`. |
| **Search & Matching** | SQL `LIKE '%query%'`; `contains()` for M3U matching. | Built-in **Room `@Fts4`** + lightweight internal Jaro-Winkler helper. | **Adopt Room FTS4** (zero new dependencies). |
| **EQ & FFT DSP** | `TerminusEqualizerAudioProcessor` (RBJ biquads) & `AudioSpectrum` (`Fft(1024)`). | Android `Equalizer`/`DynamicsProcessing` (OEM-inconsistent, cannot feed post-EQ PCM to `AudioSpectrum`). | **Keep custom Kotlin DSP.** Fix audio-thread logging and enable float PCM. |
| **Tag Reading & Writing** | `net.jthink:jaudiotagger:3.0.1` (~2.8 MB) reads `FieldKey.LYRICS` (`EmbeddedLyricsReader`) and writes download/enriched tags via `AudioTagWriter` + `ScopedStorageAudioTagUpdater`. | Actively utilized existing dependency. | **Keep `jaudiotagger`**; optionally extend tag reading later for ReplayGain parsing. |
| **Waveform Extractor** | Custom `MediaExtractor` + `MediaCodec` loop (`WaveformExtractor.kt`). | `Amplituda` (adds ~15–25 MB native FFmpeg `.so`s). | **Keep custom `MediaCodec`**, fix `KEY_PCM_ENCODING`, >2ch downmix, and HTTP headers. |
| **Multi-Box Meters** | `BlockSeekBar` (44 `Box`es), `SoundControl` (18 `Box`es). | Built-in Compose `Canvas`. | **Replace with `Canvas`** to remove 62 layout nodes. |

---

## 5. Confirmed Bugs, Technical Debt & Risks

### Resolved Stability Fixes (Verified in Source & JVM Tests)
- **Audio Focus (`MusicService.kt`):** `ExoPlayer.Builder` now configures `createMusicAudioAttributes()` (`C.USAGE_MEDIA`, `C.AUDIO_CONTENT_TYPE_MUSIC`) with `handleAudioFocus = true` alongside `setHandleAudioBecomingNoisy(true)`. *(Requires hardware verification for real call/navigation OS routing.)*
- **Centralized Error Recovery (`MusicService.kt`, `PlaybackController.kt`):** Removed duplicate queue mutation from `PlaybackController.listener.onPlayerError` and centralized safe failing-item removal inside `PlaybackErrorRecoveryCoordinator`, publishing `PlaybackErrorEvent` / `connectionError` to the UI.
- **Navidrome Pagination Beyond 10k (`NavidromeProvider.kt`, `SubsonicApiService.kt`):** Replaced single `songCount = 10000` query with `songOffset` pagination (`DEFAULT_SYNC_PAGE_SIZE = 500`), deduplication, coroutine cancellation checks, and atomic pre-reconciliation error failure handling.
- **Diagnostic Intent Gating (`MusicService.kt`, `PlaybackReliabilityHelpers.kt`):** `TEST_EQ_*` commands now require `BuildConfig.DEBUG`, exact allowlist matching, and empty/uncorrupted extras (`DiagnosticIntentPolicy`), completely ignored in release builds.

### Still Open Confirmed Problems
1. **Audio-Thread Allocations (`TerminusEqualizerAudioProcessor.kt:144-149, 330, 434-443`):** `logDebug` formats strings and calls `contentToString()` every 40 buffers inside `queueInput()` on ExoPlayer's audio thread.
2. **Forced 16-bit PCM Truncation (`MusicService.kt`):** `setEnableFloatOutput(false)` downsamples 24/32-bit/float PCM before the EQ to avoid Media3 skipping `AudioProcessorChain` on float tracks.
3. **In-App Updater Security & Cancel Bugs:**
   - `UpdateModule.kt:42` passes `publicKeyDerBase64 = null` to `DefaultManifestSignatureVerifier` (`SkippedUnsigned` in release builds), and `scripts/release.sh` omits `signature`.
   - `DefaultAppUpdateRepository.cancelDownload()` calls `downloadJob?.cancel()`, but `downloadJob` is never assigned in `startDownload()`.
   - `AndroidManifest.xml` sets `usesCleartextTraffic="true"` and `allowBackup="true"` globally.
4. **UI-Scoped Sleep Timer (`PlaybackViewModel.kt:94, 345-381`):** Runs in `viewModelScope`; lost if the Activity/ViewModel is destroyed while backgrounded.
5. **Unchunked SQLite `IN (:ids)` & Unbounded Cache:** `MusicRepository.getMostPlayed()`, `removeSongsFromPlaylist()`, and `syncPendingPlaylists()` pass unchunked lists to `IN (:ids)` (999-param risk on large playlists); `YouTubeStreamResolver.streamCache` is an unbounded `ConcurrentHashMap`.
6. **YouTube & `UploadQueue` Edge Bugs:**
    - `YouTubeStreamResolver.resolveStreamUrl(..., forceRefresh = true)` awaits existing non-forced `inFlightRequests` instead of refreshing.
    - `YouTubeInnerTubeClient.fetchSearchContinuation()` interpolates `continuation` without URL-encoding.
    - `UploadQueueEntity` PK (`songId` vs `"download:$songId"`) collides when `observeSongTransferStatuses()` maps both back to `songId`.
    - `PlaylistDao.observePlaylistTrackArt()` does not filter `playlists.deletePending = 0`.
7. **UI Wiring & Compose Hotspots:**
    - `PlaylistDetailViewModel.movePlaylistEntry` has no drag handle on `PlaylistDetailScreen`; `PlaylistDetailScreen` uses `index` in `LazyColumn` keys.
    - `PlaybackProgressSection` (`NowPlayingScreen.kt:134`) reads `progressState.value` in composition on every frame; `CrtCollapseOverlay` reads `progress.value` in composition; `SettingsScreen` allocates `allSettingItems` every recomposition; `QueueSheet` uses `.offset` instead of `.graphicsLayer`; `VinylRecord` allocates `Path()` inside `Canvas`.
    - `GapFinderViewModel` does not poll while `status.running == true`; `StatsScreen` wires `retryAllFailedUploads` to the download queue button.
    - `WaveformExtractor` assumes 16-bit LE PCM without checking `KEY_PCM_ENCODING`, drops >2 channels, and omits HTTP headers.
8. **Manual Full Tag Editor & Chromaprint Native Binary (vs. Musicolet, Poweramp):** `AudioTagWriter` now populates missing download tags and supports opt-in local enriched tag writeback (`MP3`/`FLAC`/`M4A`/`MP4`/`OGG`), but Terminus intentionally omits a general manual tag editor UI and does not bundle a native Chromaprint `.so` library (`NoOpAudioFingerprintProvider`).

### Risks Requiring Profiling / Investigation
- **Large-Library Memory & Frame Time:** `MusicRepository.syncLibrary()`, `observeAllAlbums()`, and `getUploadMatchCandidates()` load all `SongEntity` rows into memory; `UploadQueueManager` calls `uploadQueueDao.getAll()` on every queue mutation.
- **Unthrottled YouTube Batching:** `YouTubeMusicProvider.resolveStreamUrls()` launches unbounded concurrent `async(Dispatchers.IO)` calls per track.
- **Per-Row Compose Allocations:** `LibrarySongRow` allocates multiple animation/drag states per visible row; needs Macrobenchmark/Layout Inspector profiling on low-end devices.
