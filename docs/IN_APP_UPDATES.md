# Terminus In-App APK Update System

This document outlines the architecture, manifest schema, server hosting requirements, and release workflow for the Terminus In-App Update System.

---

## 1. Overview & Architecture

Terminus implements an autonomous in-app update mechanism that directly queries a remote JSON manifest, streams release APKs with real-time byte and progress reporting, performs cryptographic integrity verification, and delegates to Android's native package installer via a scoped `FileProvider`.

### Key Security & Privacy Safeguards
- **Scoped Storage:** Downloaded APK files are stored strictly within the app's internal cache directory (`cacheDir/updates/`), isolated from external storage.
- **Least-Privilege FileProvider:** The `FileProvider` exposes only the `updates/` subfolder, ensuring external apps and system installers cannot access private preferences, databases, or local tracks.
- **Dual Verification:**
  - **Streaming SHA-256 Checksum:** Verifies file integrity bit-for-bit without loading large files into memory.
  - **Package & Signing Identity Verification:** Inspects the APK's `packageName` (`com.necroware.terminusplayer`), `versionCode`, and cryptographic signing certificate against the installed application before invoking Android's installer.
  - **Cryptographic Manifest Signature:** `DefaultManifestSignatureVerifier` supports ECDSA (`SHA256withECDSA`) signatures over `"$versionCode:$sha256:$apkUrl"`. *(Known P0 Gap: `di/UpdateModule.kt` currently passes `publicKeyDerBase64 = null`, so manifests evaluate as `SkippedUnsigned`, and `scripts/release.sh` omits `signature`. Also, `DefaultAppUpdateRepository.cancelDownload()` does not cancel an active coroutine because `downloadJob` is never assigned.)*
- **Atomic File Management:** Downloads stream into a temporary `.tmp` file and are only committed to a final `.apk` filename upon successful download and verification. Incomplete or corrupted files are immediately purged.

---

## 2. Remote Manifest Schema (`latest.json`)

The update client queries an HTTPS endpoint returning a JSON payload.

### Example Manifest
```json
{
  "versionCode": 3,
  "versionName": "0.3.0",
  "apkUrl": "https://dreamgambit-music.duckdns.org/terminus/terminus.apk",
  "sha256": "4a5e3b68c92a54e9d7214698523789abcdef0123456789abcdef0123456789ab",
  "mandatory": false,
  "changelog": "• Initial in-app update engine\n• Performance optimizations for library scrolling\n• Minor bug fixes",
  "signature": "MEQCIB..."
}
```

### Field Definitions

| Field | Type | Required | Description |
| :--- | :--- | :--- | :--- |
| `versionCode` | Integer | Yes | Positive integer that strictly increases with every build. Must exceed installed `BuildConfig.VERSION_CODE` for an update to be detected. |
| `versionName` | String | Yes | Human-readable version string (e.g., `"0.3.0"`). |
| `apkUrl` | String | Yes | Direct HTTPS URL pointing to the APK file. |
| `sha256` | String | Yes | 64-character hexadecimal SHA-256 hash of the release APK file. |
| `mandatory` | Boolean | No | If `true`, the update dialog will not offer a "Later" button. Defaults to `false`. |
| `changelog` | String | No | Multi-line release notes formatted for terminal display. |
| `signature` | String | No | Base64-encoded ECDSA signature over `"$versionCode:$sha256:$apkUrl"`. |

---

## 3. Server Architecture & Security (Authenticated Endpoints)

All `/terminus/*` endpoints are private and strictly protected behind authenticated Navidrome accounts. Unauthenticated public requests receive `HTTP 401 Unauthorized` with `WWW-Authenticate: Basic realm="Navidrome - Terminus Updates"`.

### Supported Authentication Schemes
Requests to `/terminus/*` must supply valid Navidrome credentials using any of the following:
1. **HTTP Basic Authentication:** `Authorization: Basic <base64(username:password)>`
2. **Subsonic Query Parameters or Headers:**
   - Query: `?u=<username>&t=<token>&s=<salt>`
   - Headers: `X-Subsonic-User`, `X-Subsonic-Token`, `X-Subsonic-Salt`
3. **Navidrome Bearer Token / JWT:**
   - `Authorization: Bearer <jwt>` or `x-nd-authorization: Bearer <jwt>`

### Endpoints
- **Manifest URL:** `https://dreamgambit-music.duckdns.org/terminus/latest.json`
- **APK Download:** `https://dreamgambit-music.duckdns.org/terminus/terminus.apk`

The Terminus Android app automatically signs update requests using the user's logged-in server credentials from Settings. Users who are not logged in or whose accounts are revoked cannot check for updates or download APK releases.

### Directory Structure on Server
```text
/var/www/terminus/
├── latest.json
└── terminus.apk
```

---

## 4. Release Preparation & Deployment Workflow

### Automated Release (Recommended)

Terminus includes an automated release script `scripts/release.sh` that handles version bumping, Gradle building, SHA-256 calculation, manifest creation, and remote deployment over SSH/SCP in a single command.

#### Interactive Mode
Simply run:
```bash
./scripts/release.sh
```
Follow the interactive prompts to accept or customize the new version, changelog, and server deployment.

#### Non-Interactive CLI Mode
```bash
# Build release APK, update versionCode & versionName, write latest.json, and deploy to server
./scripts/release.sh --release --deploy --version 0.3.0 --code 3 --changelog "Added new queue management and visualizer themes" -y

# Quick debug build & deployment for testing
./scripts/release.sh --debug --deploy --changelog "Test update build" -y
```

### Server Deployment Architecture
On the remote server (`10.60.203.197`):
- Update files reside in `/home/Amns/MusicGap/terminus/` (which mounts to `/home/MusicGap/terminus/` inside the Navidrome container).
- Navidrome mounts `/terminus/*` directly via `TerminusUpdateHandler()`.
- Caddy forwards all domain traffic on `dreamgambit-music.duckdns.org` to Navidrome, serving `latest.json` and `terminus.apk` seamlessly without requiring root Caddyfile modifications.

### Manual Step-by-Step Workflow (Alternative)

If performing steps manually:

1. **Increment Version in Gradle:**
   In `app/build.gradle.kts`:
   ```kotlin
   defaultConfig {
       ...
       versionCode = 3       // Increase by 1
       versionName = "0.3.0" // Semantic version
   }
   ```

2. **Build Release APK:**
   ```bash
   ./gradlew assembleRelease
   ```
   The APK is generated at `app/build/outputs/apk/release/app-release.apk`.

3. **Compute SHA-256 Checksum:**
   ```bash
   sha256sum app/build/outputs/apk/release/app-release.apk
   ```

4. **Upload to Server:**
   ```bash
   scp -o KexAlgorithms=curve25519-sha256 app/build/outputs/apk/release/app-release.apk Amns@10.60.203.197:/home/Amns/MusicGap/terminus/terminus.apk
   ```

5. **Update Manifest:**
   Edit `/home/Amns/MusicGap/terminus/latest.json` with the new `versionCode`, `versionName`, and `sha256`.

---

## 5. In-App User Controls

In Terminus, users can navigate to:
**Settings -> SYSTEM & ENGINE -> SOFTWARE UPDATE**

- **View Current Version:** Shows dynamic build version code and name.
- **Configure Endpoint:** Tap `[ CONFIGURE ENDPOINT ]` to enter any custom URL or tap `[ USE DUCKDNS PRESET ]` to auto-fill `https://dreamgambit-music.duckdns.org/terminus/latest.json`.
- **Manual Check:** Tap `[ CHECK FOR UPDATES ]` at any time.
- **Auto-check Toggle:** Optional toggle to automatically check for updates when Terminus launches.
- **Unknown Sources Permission:** If Android's "Install unknown apps" permission is not yet enabled for Terminus, a direct shortcut button `[ ENABLE UNKNOWN APPS PERMISSION ]` opens Android's system settings.
