# Terminus Documentation Index

Welcome to the technical documentation for **Terminus** (`com.necroware.terminusplayer`, currently `v0.3.2` / `versionCode = 5`, `minSdk = 29`, `targetSdk = 34`).

---

## Core Architecture & Subsystems

| Document | Description |
| :--- | :--- |
| [ARCHITECTURE.md](file:///home/amns/Projects/Terminus/docs/ARCHITECTURE.md) | System layers, DI/provider architecture, canonical `remoteId` identity, and lyrics precedence. |
| [PLAYBACK_LIFECYCLE.md](file:///home/amns/Projects/Terminus/docs/PLAYBACK_LIFECYCLE.md) | Media3 `MusicService`, `PlaybackController` fast-path, `ActivePlayTracker`, artwork precedence, and audio focus status. |
| [DATABASE_SCHEMA.md](file:///home/amns/Projects/Terminus/docs/DATABASE_SCHEMA.md) | Room v28 schema (`terminus.db`), entities (including `metadata_enrichment`), indexes, migrations (`5->6`..`27->28`), and remote track persistence. |
| [SYNC_AND_TRANSFERS.md](file:///home/amns/Projects/Terminus/docs/SYNC_AND_TRANSFERS.md) | WorkManager sync/transfer pipeline (`UploadWorker`, `LibrarySyncWorker`, `MetadataEnrichmentWorker`, legacy `LyricsCacheWorker` forwarding), SAF/MediaStore downloads, and conflict resolution. |
| [IN_APP_UPDATES.md](file:///home/amns/Projects/Terminus/docs/IN_APP_UPDATES.md) | Self-hosted APK update flow, manifest schema, `FileProvider` isolation, and `scripts/release.sh` deployment. |

---

## Audit, Known Issues & Roadmap

| Document | Description |
| :--- | :--- |
| [AUDIT_AND_KNOWN_ISSUES.md](file:///home/amns/Projects/Terminus/docs/AUDIT_AND_KNOWN_ISSUES.md) | Comprehensive project state inventory, competitive gap analysis (vs. Poweramp, Musicolet, Symfonium, UAPP), third-party library audit, and confirmed bugs/architectural risks. |
| [IMPROVEMENT_ROADMAP.md](file:///home/amns/Projects/Terminus/docs/IMPROVEMENT_ROADMAP.md) | Prioritized **P0–P4** engineering plan with root causes, target designs, library choices, complexity, and dependencies. |

---

## Performance, Settings & QA

| Document | Description |
| :--- | :--- |
| [PERFORMANCE.md](file:///home/amns/Projects/Terminus/docs/PERFORMANCE.md) | Macrobenchmark suite (`:benchmark`), Baseline Profiles, Compose compiler stability configuration, and frame-timing targets. |
| [ADDITIONAL_SETTINGS_IMPLEMENTATION_PLAN.md](file:///home/amns/Projects/Terminus/docs/ADDITIONAL_SETTINGS_IMPLEMENTATION_PLAN.md) | Completed implementation checklist for CRT/motion/power-saver/smart-bitrate/HUD settings. |
| [DEVICE_TEST_CHECKLIST.md](file:///home/amns/Projects/Terminus/docs/DEVICE_TEST_CHECKLIST.md) | On-device manual QA, `JankStats` verification, and release smoke-test checklist. |
