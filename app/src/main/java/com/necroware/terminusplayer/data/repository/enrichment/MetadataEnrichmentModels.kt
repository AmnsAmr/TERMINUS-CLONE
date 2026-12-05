package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecording
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRelease
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class AudioFingerprint(
    val durationSeconds: Int,
    val fingerprint: String
)

/**
 * Optional AcoustID Chromaprint fingerprint generator. Returns null when native
 * fingerprinting is unavailable so enrichment degrades cleanly to metadata search.
 */
interface AudioFingerprintProvider {
    val isAvailable: Boolean get() = true
    val unavailableReason: String? get() = null
    suspend fun fingerprint(song: SongEntity): AudioFingerprint?
}

@Singleton
class NoOpAudioFingerprintProvider @Inject constructor() : AudioFingerprintProvider {
    override val isAvailable: Boolean = false
    override val unavailableReason: String =
        "Native Chromaprint library is not bundled in this build"

    override suspend fun fingerprint(song: SongEntity): AudioFingerprint? = null
}

fun interface AcoustIdKeyResolver {
    suspend fun resolveClientKey(): String
}

/** Optional AcoustID client credentials; blank disables remote AcoustID calls. */
data class AcoustIdConfig(val clientApiKey: String = "") {
    fun resolveClientKey(userPreferenceKey: String? = null): String =
        userPreferenceKey?.trim()?.takeIf { it.isNotEmpty() } ?: clientApiKey.trim()
}

data class MetadataAnalysis(
    val songId: String,
    val needsTitle: Boolean,
    val needsArtist: Boolean,
    val needsAlbum: Boolean,
    val needsYear: Boolean,
    val needsArtwork: Boolean,
    val needsLyrics: Boolean,
    val existingArtworkScore: Double = 0.0,
    val existingArtworkWidth: Int = 0,
    val existingArtworkHeight: Int = 0,
    val manuallyProtectedFields: Set<String>,
    val queryTitle: String,
    val queryArtist: String,
    val queryAlbum: String,
    val suspiciousTitle: Boolean = false,
    val suspiciousArtist: Boolean = false,
    val suspiciousAlbum: Boolean = false,
    val suspicionReasons: Set<String> = emptySet()
) {
    val needsRemoteMetadata: Boolean
        get() = needsTitle || needsArtist || needsAlbum || needsYear || needsArtwork

    val needsAnyEnrichment: Boolean
        get() = needsRemoteMetadata || needsLyrics

    val hasSuspiciousMetadata: Boolean
        get() = suspiciousTitle || suspiciousArtist || suspiciousAlbum
}

data class ScoredRecordingMatch(
    val recording: MusicBrainzRecording,
    val release: MusicBrainzRelease?,
    val rankedReleases: List<MusicBrainzRelease>,
    val confidence: Double,
    val matchSource: String,
    val acoustId: String? = null
)

sealed interface EnrichmentOutcome {
    data class Enriched(
        val songId: String,
        val status: String,
        val confidence: Double,
        val updatedFields: Set<String>,
        val lyricsCached: Boolean
    ) : EnrichmentOutcome

    data class Skipped(val songId: String, val reason: String) : EnrichmentOutcome
    data class DeferredOffline(val songId: String, val reason: String) : EnrichmentOutcome
    data class DeferredRetry(val songId: String, val reason: String) : EnrichmentOutcome
    data class Failed(val songId: String, val reason: String) : EnrichmentOutcome
}

data class BatchEnrichmentResult(
    val processed: Int,
    val enriched: Int,
    val skipped: Int,
    val deferredRetryIds: List<String> = emptyList(),
    val deferredOfflineIds: List<String> = emptyList(),
    val failedIds: List<String> = emptyList()
) {
    val deferred: Int get() = deferredRetryIds.size + deferredOfflineIds.size
    val failed: Int get() = failedIds.size
}

object MetadataFieldValidator {
    private val INVALID_TITLES = setOf(
        "unknown",
        "<unknown>",
        "unknown title",
        "unknown track",
        "untitled",
        "audio",
        "track"
    )
    private val INVALID_ARTISTS = setOf(
        "unknown",
        "<unknown>",
        "unknown artist",
        "[unknown artist]",
        "artist",
        "various"
    )
    private val INVALID_ALBUMS = setOf(
        "unknown",
        "<unknown>",
        "unknown album",
        "[unknown album]",
        "album",
        "terminus",
        "youtube music",
        "music",
        "downloads",
        "download"
    )
    private val AUDIO_EXT_REGEX = Regex("\\.(mp3|flac|m4a|mp4|ogg|opus|wav|aac|webm)$", RegexOption.IGNORE_CASE)
    private val GENERIC_TRACK_REGEX = Regex("^(track|audio)[ _-]?\\d{1,3}$", RegexOption.IGNORE_CASE)
    private val TRACK_PREFIX_REGEX = Regex("^\\s*\\d{1,3}\\s*[.\\-_)]\\s+(?=\\S)")
    private val UNDERSCORE_FILENAME_REGEX = Regex("^[^\\s_]+(?:_[^\\s_]+)+$")
    private val RIPPER_NOISE_REGEX = Regex(
        "\\((official(?:\\s+(?:music\\s+)?(?:video|audio))?|lyric(?:s)?\\s*video|audio|hq|hd|4k)\\)|\\[(official(?:\\s+(?:music\\s+)?(?:video|audio))?|hq|hd|4k|mp3[^\\]]*|flac|320kbps|128kbps|rip)\\]|\\b(y2mate|mp3juices|convert2mp3|320kbps|128kbps)\\b",
        RegexOption.IGNORE_CASE
    )
    private val DOMAIN_OR_URL_REGEX = Regex("(https?://|www\\.|\\b[a-z0-9-]+\\.(com|net|org|io)\\b)", RegexOption.IGNORE_CASE)
    private val PUNCTUATION_ONLY_REGEX = Regex("^[\\p{Punct}\\s]+$")
    private val SUSPICIOUS_ARTISTS = setOf(
        "va",
        "v.a.",
        "various artists",
        "multiple artists",
        "topic",
        "vevo",
        "official",
        "youtube",
        "soundcloud",
        "spotify",
        "music",
        "none",
        "n/a",
        "na",
        "null",
        "tbd",
        "audio",
        "downloaded"
    )
    private val SUSPICIOUS_ALBUMS = setOf(
        "single",
        "singles",
        "misc",
        "other",
        "various",
        "various artists",
        "my music",
        "new folder",
        "temp",
        "audio",
        "songs",
        "tracks",
        "playlist",
        "mixtape",
        "downloaded",
        "telegram",
        "whatsapp",
        "bluetooth",
        "recording",
        "recordings",
        "local",
        "none",
        "n/a",
        "na",
        "null",
        "untitled",
        "untitled album"
    )

    fun isMissingOrInvalidTitle(title: String): Boolean {
        val trimmed = title.trim()
        if (trimmed.isBlank()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower in INVALID_TITLES) return true
        if (AUDIO_EXT_REGEX.containsMatchIn(trimmed)) return true
        if (GENERIC_TRACK_REGEX.matches(trimmed)) return true
        return false
    }

    fun isMissingOrInvalidArtist(artist: String): Boolean {
        val trimmed = artist.trim()
        return trimmed.isBlank() || trimmed.lowercase(Locale.ROOT) in INVALID_ARTISTS
    }

    fun isMissingOrInvalidAlbum(album: String): Boolean {
        val trimmed = album.trim()
        return trimmed.isBlank() || trimmed.lowercase(Locale.ROOT) in INVALID_ALBUMS
    }

    fun isSuspiciousTitle(title: String): Boolean {
        val trimmed = title.trim()
        if (isMissingOrInvalidTitle(trimmed)) return false
        return TRACK_PREFIX_REGEX.containsMatchIn(trimmed) ||
            UNDERSCORE_FILENAME_REGEX.matches(trimmed) ||
            RIPPER_NOISE_REGEX.containsMatchIn(trimmed) ||
            DOMAIN_OR_URL_REGEX.containsMatchIn(trimmed) ||
            PUNCTUATION_ONLY_REGEX.matches(trimmed)
    }

    fun isSuspiciousArtist(artist: String): Boolean {
        val trimmed = artist.trim()
        if (isMissingOrInvalidArtist(trimmed)) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        return lower in SUSPICIOUS_ARTISTS ||
            lower.endsWith(" - topic") ||
            TRACK_PREFIX_REGEX.containsMatchIn(trimmed) ||
            UNDERSCORE_FILENAME_REGEX.matches(trimmed) ||
            DOMAIN_OR_URL_REGEX.containsMatchIn(trimmed) ||
            PUNCTUATION_ONLY_REGEX.matches(trimmed)
    }

    fun isSuspiciousAlbum(album: String): Boolean {
        val trimmed = album.trim()
        if (isMissingOrInvalidAlbum(trimmed)) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        return lower in SUSPICIOUS_ALBUMS ||
            UNDERSCORE_FILENAME_REGEX.matches(trimmed) ||
            RIPPER_NOISE_REGEX.containsMatchIn(trimmed) ||
            DOMAIN_OR_URL_REGEX.containsMatchIn(trimmed) ||
            PUNCTUATION_ONLY_REGEX.matches(trimmed)
    }

    fun cleanQueryTitle(rawTitle: String): String {
        var cleaned = AUDIO_EXT_REGEX.replace(rawTitle.trim(), "")
        cleaned = RIPPER_NOISE_REGEX.replace(cleaned, "")
        cleaned = TRACK_PREFIX_REGEX.replace(cleaned, "")
        if (UNDERSCORE_FILENAME_REGEX.matches(cleaned.trim())) {
            cleaned = cleaned.replace('_', ' ')
        }
        return cleaned.replace(Regex("\\s{2,}"), " ").trim()
    }

    fun cleanQueryArtist(rawArtist: String): String {
        val trimmed = rawArtist.trim()
        if (isMissingOrInvalidArtist(trimmed)) return ""
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower in SUSPICIOUS_ARTISTS || DOMAIN_OR_URL_REGEX.containsMatchIn(trimmed) || PUNCTUATION_ONLY_REGEX.matches(trimmed)) {
            return ""
        }
        val withoutTopic = if (lower.endsWith(" - topic")) {
            trimmed.dropLast(" - topic".length).trim()
        } else trimmed
        val normalized = if (UNDERSCORE_FILENAME_REGEX.matches(withoutTopic)) {
            withoutTopic.replace('_', ' ').trim()
        } else {
            withoutTopic
        }
        return if (isMissingOrInvalidArtist(normalized)) "" else normalized
    }

    fun isMissingOrInvalidYear(year: Int, currentYear: Int = Calendar.getInstance().get(Calendar.YEAR)): Boolean =
        year < 1900 || year > currentYear + 1

    fun analyze(
        song: SongEntity,
        existingEnrichment: MetadataEnrichmentEntity?,
        hasValidArtwork: Boolean,
        hasCachedLyrics: Boolean,
        existingArtworkScore: Double = 0.0,
        existingArtworkWidth: Int = 0,
        existingArtworkHeight: Int = 0,
        currentYear: Int = Calendar.getInstance().get(Calendar.YEAR)
    ): MetadataAnalysis {
        val protected = existingEnrichment?.manuallyEditedFieldSet().orEmpty()
        val rawTitle = song.title.trim()
        val rawArtist = song.artist.trim()
        val rawAlbum = song.album.trim()

        val suspiciousTitle = isSuspiciousTitle(rawTitle)
        val suspiciousArtist = isSuspiciousArtist(rawArtist)
        val suspiciousAlbum = isSuspiciousAlbum(rawAlbum)
        val suspicionReasons = linkedSetOf<String>().apply {
            if (suspiciousTitle) add("suspicious_title")
            if (suspiciousArtist) add("suspicious_artist")
            if (suspiciousAlbum) add("suspicious_album")
        }

        val needsTitle = MetadataEnrichmentEntity.FIELD_TITLE !in protected &&
            (isMissingOrInvalidTitle(rawTitle) || suspiciousTitle)
        val needsArtist = MetadataEnrichmentEntity.FIELD_ARTIST !in protected &&
            (isMissingOrInvalidArtist(rawArtist) || suspiciousArtist)
        val needsAlbum = MetadataEnrichmentEntity.FIELD_ALBUM !in protected &&
            (isMissingOrInvalidAlbum(rawAlbum) || suspiciousAlbum)
        val needsYear = MetadataEnrichmentEntity.FIELD_YEAR !in protected && isMissingOrInvalidYear(song.year, currentYear)
        val needsArtwork = MetadataEnrichmentEntity.FIELD_ARTWORK !in protected && !hasValidArtwork
        val needsLyrics = MetadataEnrichmentEntity.FIELD_LYRICS !in protected && !hasCachedLyrics

        val cleanedTitleFromExt = cleanQueryTitle(rawTitle)
        val cleanedArtist = cleanQueryArtist(rawArtist)
        val splitParts = if ((isMissingOrInvalidArtist(rawArtist) || cleanedArtist.isBlank()) && cleanedTitleFromExt.contains(" - ")) {
            cleanedTitleFromExt.split(" - ", limit = 2).map { it.trim() }
        } else null

        val queryArtist = when {
            cleanedArtist.isNotBlank() -> cleanedArtist
            splitParts != null && splitParts.size == 2 && splitParts[0].isNotBlank() -> cleanQueryArtist(splitParts[0])
            else -> ""
        }
        val queryTitle = when {
            splitParts != null && splitParts.size == 2 && splitParts[1].isNotBlank() -> splitParts[1]
            cleanedTitleFromExt.isNotBlank() -> cleanedTitleFromExt
            else -> rawTitle
        }
        val queryAlbum = if (!isMissingOrInvalidAlbum(rawAlbum) && !suspiciousAlbum) rawAlbum else ""

        return MetadataAnalysis(
            songId = song.remoteId,
            needsTitle = needsTitle,
            needsArtist = needsArtist,
            needsAlbum = needsAlbum,
            needsYear = needsYear,
            needsArtwork = needsArtwork,
            needsLyrics = needsLyrics,
            existingArtworkScore = existingArtworkScore,
            existingArtworkWidth = existingArtworkWidth,
            existingArtworkHeight = existingArtworkHeight,
            manuallyProtectedFields = protected,
            queryTitle = queryTitle,
            queryArtist = queryArtist,
            queryAlbum = queryAlbum,
            suspiciousTitle = suspiciousTitle,
            suspiciousArtist = suspiciousArtist,
            suspiciousAlbum = suspiciousAlbum,
            suspicionReasons = suspicionReasons
        )
    }

    fun sourceSignature(song: SongEntity): String {
        val raw = listOf(
            song.title.trim(),
            song.artist.trim(),
            song.album.trim(),
            song.year.toString(),
            song.duration.toString(),
            song.uriString.trim(),
            song.artworkUri.orEmpty().trim()
        ).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}

object MetadataMatchingScorer {
    const val CONFIDENCE_THRESHOLD_FULL = 0.82
    const val CONFIDENCE_THRESHOLD_SUPPLEMENTAL = 0.68
    const val CONFIDENCE_THRESHOLD_CORRECTION = 0.92

    /**
     * Evaluates a list of MusicBrainz recording candidates together so ambiguous titles
     * (multiple distinct artists matching a title when artist & album are missing) are
     * detected conservatively instead of silently guessing a wrong artist.
     */
    fun selectBestMatch(
        song: SongEntity,
        analysis: MetadataAnalysis,
        candidates: List<MusicBrainzRecording>,
        acoustIdScore: Double? = null,
        acoustId: String? = null
    ): ScoredRecordingMatch? {
        if (candidates.isEmpty()) return null
        val missingArtistAndAlbum = analysis.queryArtist.isBlank() && analysis.queryAlbum.isBlank()

        val scored = candidates.mapNotNull { candidate ->
            scoreCandidate(
                song = song,
                analysis = analysis,
                recording = candidate,
                acoustIdScore = acoustIdScore,
                acoustId = acoustId,
                candidatePool = candidates,
                missingArtistAndAlbum = missingArtistAndAlbum
            )
        }
        return scored.maxByOrNull { it.confidence }
    }

    fun scoreCandidate(
        song: SongEntity,
        analysis: MetadataAnalysis,
        recording: MusicBrainzRecording,
        acoustIdScore: Double? = null,
        acoustId: String? = null,
        candidatePool: List<MusicBrainzRecording> = listOf(recording),
        missingArtistAndAlbum: Boolean = analysis.queryArtist.isBlank() && analysis.queryAlbum.isBlank()
    ): ScoredRecordingMatch? {
        val candidateTitle = recording.title?.trim().orEmpty()
        if (candidateTitle.isBlank()) return null

        val candidateArtist = formatArtistCredit(recording)
        val rankedReleases = rankSuitableReleases(recording, analysis.queryAlbum)
        val bestRelease = rankedReleases.firstOrNull()

        // Duration guard when both local and candidate durations are known.
        val candidateLengthMs = recording.lengthMs
        var diffMs: Long? = null
        val durationScore = if (song.duration > 0L && candidateLengthMs != null && candidateLengthMs > 0L) {
            val d = abs(song.duration - candidateLengthMs)
            diffMs = d
            val hardLimitMs = max(15_000L, (song.duration * 0.15).toLong())
            if (d > hardLimitMs) return null
            when {
                d <= 2_000L -> 1.0
                d <= 5_000L -> 0.90
                d <= 10_000L -> 0.72
                else -> 0.50
            }
        } else {
            0.55
        }

        val targetTitle = analysis.queryTitle.ifBlank { song.title }
        val titleSim = if (MetadataFieldValidator.isMissingOrInvalidTitle(targetTitle)) {
            if (acoustIdScore != null) 0.75 else 0.35
        } else {
            stringSimilarity(targetTitle, candidateTitle)
        }

        val targetArtist = analysis.queryArtist
        val artistSim = when {
            targetArtist.isBlank() -> if (acoustIdScore != null) 0.75 else 0.45
            candidateArtist.isBlank() -> 0.25
            else -> stringSimilarity(targetArtist, candidateArtist)
        }

        val candidateAlbum = bestRelease?.title?.trim().orEmpty()
        val albumSim = when {
            analysis.queryAlbum.isBlank() || candidateAlbum.isBlank() -> 0.65
            else -> stringSimilarity(analysis.queryAlbum, candidateAlbum)
        }

        val mbScore = ((recording.score ?: 80).coerceIn(0, 100)) / 100.0

        val confidence = if (acoustIdScore != null) {
            (acoustIdScore.coerceIn(0.0, 1.0) * 0.42 +
                titleSim * 0.24 +
                artistSim * 0.18 +
                durationScore * 0.16).coerceIn(0.0, 1.0)
        } else {
            if (titleSim < 0.55) return null
            if (targetArtist.isNotBlank() && artistSim < 0.45) return null

            if (missingArtistAndAlbum) {
                // Tracks lacking both artist & album can only reach CONFIDENCE_THRESHOLD_FULL
                // when title, exact duration, and MusicBrainz score are strong AND not ambiguous across artists.
                val comparableArtists = candidatePool.asSequence()
                    .filter { poolRec ->
                        val pTitle = poolRec.title?.trim().orEmpty()
                        val pTitleSim = if (pTitle.isBlank()) 0.0 else stringSimilarity(targetTitle, pTitle)
                        val pDurOk = song.duration <= 0L || poolRec.lengthMs == null || poolRec.lengthMs <= 0L ||
                            abs(song.duration - poolRec.lengthMs) <= 5_000L
                        pTitleSim >= 0.85 && pDurOk && (poolRec.score ?: 0) >= 80
                    }
                    .map { normalize(formatArtistCredit(it)) }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .count()

                val isUnambiguous = comparableArtists <= 1 &&
                    titleSim >= 0.94 &&
                    diffMs != null && diffMs <= 2_000L &&
                    (recording.score ?: 0) >= 92 &&
                    candidateArtist.isNotBlank()

                if (isUnambiguous) {
                    (titleSim * 0.48 +
                        durationScore * 0.26 +
                        mbScore * 0.22 +
                        0.04 * (if (bestRelease != null) 1.0 else 0.0)).coerceIn(0.0, 0.94)
                } else {
                    // Ambiguous or approximate match without artist/album stays conservatively below 0.82.
                    val raw = titleSim * 0.40 + artistSim * 0.28 + durationScore * 0.16 + albumSim * 0.08 + mbScore * 0.08
                    min(raw, if (comparableArtists > 1) 0.65 else 0.78).coerceIn(0.0, 1.0)
                }
            } else {
                (titleSim * 0.40 +
                    artistSim * 0.28 +
                    durationScore * 0.16 +
                    albumSim * 0.08 +
                    mbScore * 0.08).coerceIn(0.0, 1.0)
            }
        }

        val matchSource = if (acoustIdScore != null) {
            MetadataEnrichmentEntity.SOURCE_ACOUSTID
        } else {
            MetadataEnrichmentEntity.SOURCE_MUSICBRAINZ
        }

        return ScoredRecordingMatch(
            recording = recording,
            release = bestRelease,
            rankedReleases = rankedReleases,
            confidence = confidence,
            matchSource = matchSource,
            acoustId = acoustId
        )
    }

    fun formatArtistCredit(recording: MusicBrainzRecording): String =
        recording.artistCredit.joinToString("") { credit ->
            val name = credit.name ?: credit.artist?.name.orEmpty()
            name + credit.joinPhrase.orEmpty()
        }.trim()

    fun extractReleaseYear(recording: MusicBrainzRecording, release: MusicBrainzRelease?): Int? {
        val candidates = listOfNotNull(
            release?.date,
            release?.releaseGroup?.firstReleaseDate,
            recording.firstReleaseDate
        )
        return candidates.firstNotNullOfOrNull { raw ->
            raw.trim().take(4).toIntOrNull()?.takeIf { !MetadataFieldValidator.isMissingOrInvalidYear(it) }
        }
    }

    fun rankSuitableReleases(recording: MusicBrainzRecording, preferredAlbum: String): List<MusicBrainzRelease> {
        val releases = recording.releases
        if (releases.isEmpty()) return emptyList()
        return releases.sortedByDescending { release ->
            var rank = 0.0
            if (release.status.equals("Official", ignoreCase = true)) rank += 3.0
            val primaryType = release.releaseGroup?.primaryType.orEmpty()
            if (primaryType.equals("Album", ignoreCase = true)) rank += 2.0
            else if (primaryType.equals("Single", ignoreCase = true) || primaryType.equals("EP", ignoreCase = true)) rank += 1.2
            val secondary = release.releaseGroup?.secondaryTypes.orEmpty()
            if (secondary.any { it.equals("Compilation", ignoreCase = true) || it.equals("Live", ignoreCase = true) }) {
                rank -= 1.0
            }
            val title = release.title.orEmpty()
            if (preferredAlbum.isNotBlank() && title.isNotBlank()) {
                rank += stringSimilarity(preferredAlbum, title) * 4.0
            }
            if (!release.date.isNullOrBlank()) rank += 0.5
            rank
        }
    }

    internal fun stringSimilarity(left: String, right: String): Double {
        val a = normalize(left)
        val b = normalize(right)
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        val levSim = 1.0 - (levenshteinDistance(a, b).toDouble() / maxLen.toDouble())

        val tokensA = a.split(' ').filter { it.isNotBlank() }.toSet()
        val tokensB = b.split(' ').filter { it.isNotBlank() }.toSet()
        val unionSize = (tokensA + tokensB).size
        val jaccard = if (unionSize == 0) 0.0 else tokensA.intersect(tokensB).size.toDouble() / unionSize.toDouble()
        return max(levSim, (levSim * 0.65) + (jaccard * 0.35)).coerceIn(0.0, 1.0)
    }

    private fun normalize(value: String): String = value.lowercase(Locale.ROOT)
        .replace(Regex("\\([^)]*\\)|\\[[^]]*]"), " ")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    private fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
