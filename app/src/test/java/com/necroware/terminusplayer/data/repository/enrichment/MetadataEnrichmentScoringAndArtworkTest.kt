package com.necroware.terminusplayer.data.repository.enrichment

import com.necroware.terminusplayer.data.api.metadata.CoverArtImage
import com.necroware.terminusplayer.data.api.metadata.CoverArtThumbnails
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzArtist
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzArtistCredit
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRecording
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzRelease
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzReleaseGroup
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataEnrichmentScoringAndArtworkTest {

    @Test
    fun validatorDetectsMissingAndPlaceholderFieldsAndExtractsArtistTitleSplit() {
        val song = SongEntity(
            remoteId = "local:10",
            providerId = "local",
            providerRemoteId = "10",
            title = "Daft Punk - Harder Better Faster Stronger.mp3",
            artist = "<unknown>",
            album = "Terminus",
            albumId = "a1",
            duration = 224_000L,
            uriString = "content://media/external/audio/media/10",
            dateAdded = 1L,
            year = 0
        )

        val analysis = MetadataFieldValidator.analyze(
            song = song,
            existingEnrichment = null,
            hasValidArtwork = false,
            hasCachedLyrics = false
        )

        assertTrue(analysis.needsTitle)
        assertTrue(analysis.needsArtist)
        assertTrue(analysis.needsAlbum)
        assertTrue(analysis.needsYear)
        assertTrue(analysis.needsArtwork)
        assertTrue(analysis.needsLyrics)
        assertEquals("Daft Punk", analysis.queryArtist)
        assertEquals("Harder Better Faster Stronger", analysis.queryTitle)
        assertEquals("", analysis.queryAlbum)
    }

    @Test
    fun validatorRespectsManuallyEditedFieldProtection() {
        val song = SongEntity(
            remoteId = "local:11",
            providerId = "local",
            providerRemoteId = "11",
            title = "Track 01",
            artist = "Unknown Artist",
            album = "Unknown Album",
            albumId = "a2",
            duration = 180_000L,
            uriString = "content://media/11",
            dateAdded = 1L,
            year = 0
        )
        val enrichment = MetadataEnrichmentEntity(
            songId = "local:11",
            manuallyEditedFields = "title,artist,artworkUri"
        )

        val analysis = MetadataFieldValidator.analyze(
            song = song,
            existingEnrichment = enrichment,
            hasValidArtwork = false,
            hasCachedLyrics = true
        )

        assertFalse(analysis.needsTitle)
        assertFalse(analysis.needsArtist)
        assertFalse(analysis.needsArtwork)
        assertFalse(analysis.needsLyrics)
        assertTrue(analysis.needsAlbum)
        assertTrue(analysis.needsYear)
    }

    @Test
    fun scorerPrefersOfficialAlbumReleaseAndRejectsMismatchedDuration() {
        val song = SongEntity(
            remoteId = "local:20",
            providerId = "local",
            providerRemoteId = "20",
            title = "Resonance",
            artist = "HOME",
            album = "Unknown Album",
            albumId = "a3",
            duration = 212_000L,
            uriString = "content://media/20",
            dateAdded = 1L
        )
        val analysis = MetadataFieldValidator.analyze(song, null, hasValidArtwork = false, hasCachedLyrics = true)

        val goodRecording = MusicBrainzRecording(
            id = "mb-rec-1",
            score = 98,
            title = "Resonance",
            lengthMs = 212_500L,
            artistCredit = listOf(MusicBrainzArtistCredit(name = "HOME", artist = MusicBrainzArtist(name = "HOME"))),
            releases = listOf(
                MusicBrainzRelease(
                    id = "rel-comp",
                    title = "Best Synth Compilation",
                    status = "Official",
                    date = "2020-01-01",
                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album", secondaryTypes = listOf("Compilation"))
                ),
                MusicBrainzRelease(
                    id = "rel-studio",
                    title = "Odyssey",
                    status = "Official",
                    date = "2014-07-01",
                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                )
            )
        )

        val matched = MetadataMatchingScorer.scoreCandidate(song, analysis, goodRecording)
        assertNotNull(matched)
        assertTrue(matched!!.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL)
        assertEquals("rel-studio", matched.release?.id)
        assertEquals(2014, MetadataMatchingScorer.extractReleaseYear(goodRecording, matched.release))

        val wrongDuration = goodRecording.copy(lengthMs = 310_000L)
        assertNull(MetadataMatchingScorer.scoreCandidate(song, analysis, wrongDuration))
    }

    @Test
    fun artworkAssessorRejectsLowResolutionAndSelectsBestFrontCover() = runTest {
        val inspector = object : RemoteImageInspector {
            override suspend fun inspect(url: String): ProbedImageMetadata? = when (url) {
                "https://coverartarchive.org/small.jpg" -> ProbedImageMetadata("image/jpeg", 15_000L, 200, 200)
                "https://coverartarchive.org/banner.jpg" -> ProbedImageMetadata("image/jpeg", 50_000L, 1000, 300)
                "https://coverartarchive.org/good-500.jpg" -> ProbedImageMetadata("image/jpeg", 90_000L, 500, 500)
                else -> null
            }
        }
        val assessor = ArtworkQualityAssessor(inspector)
        val images = listOf(
            CoverArtImage(
                front = false,
                back = true,
                approved = true,
                image = "https://coverartarchive.org/back.jpg"
            ),
            CoverArtImage(
                front = true,
                approved = false,
                image = "https://coverartarchive.org/small.jpg"
            ),
            CoverArtImage(
                front = true,
                approved = true,
                image = "https://coverartarchive.org/banner.jpg",
                thumbnails = CoverArtThumbnails(size500 = "http://coverartarchive.org/good-500.jpg")
            )
        )

        val selected = assessor.selectBestArtwork(images)
        assertNotNull(selected)
        assertEquals("https://coverartarchive.org/good-500.jpg", selected!!.url)
        assertEquals(500, selected.width)
        assertTrue(selected.qualityScore >= 0.8)
    }

    @Test
    fun scorerHandlesMissingArtistMissingAlbumAndBothConservatively() {
        val missingArtistSong = SongEntity(
            remoteId = "local:21",
            providerId = "local",
            providerRemoteId = "21",
            title = "Midnight City",
            artist = "Unknown Artist",
            album = "Hurry Up, We're Dreaming",
            albumId = "a21",
            duration = 243_000L,
            uriString = "content://media/21",
            dateAdded = 1L
        )
        val missingArtistAnalysis = MetadataFieldValidator.analyze(
            missingArtistSong, null, hasValidArtwork = false, hasCachedLyrics = true
        )
        val recM83 = MusicBrainzRecording(
            id = "rec-m83",
            score = 98,
            title = "Midnight City",
            lengthMs = 243_200L,
            artistCredit = listOf(MusicBrainzArtistCredit(name = "M83")),
            releases = listOf(
                MusicBrainzRelease(
                    id = "rel-hurry",
                    title = "Hurry Up, We're Dreaming",
                    status = "Official",
                    date = "2011-10-18",
                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                )
            )
        )
        val missingArtistMatch = MetadataMatchingScorer.selectBestMatch(
            missingArtistSong, missingArtistAnalysis, listOf(recM83)
        )
        assertNotNull(missingArtistMatch)
        assertTrue(missingArtistMatch!!.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_SUPPLEMENTAL)

        // Missing album only clears full confidence threshold when title, artist, and duration align.
        val missingAlbumSong = missingArtistSong.copy(
            remoteId = "local:22",
            artist = "M83",
            album = "Terminus"
        )
        val missingAlbumAnalysis = MetadataFieldValidator.analyze(
            missingAlbumSong, null, hasValidArtwork = false, hasCachedLyrics = true
        )
        val missingAlbumMatch = MetadataMatchingScorer.selectBestMatch(
            missingAlbumSong, missingAlbumAnalysis, listOf(recM83)
        )
        assertNotNull(missingAlbumMatch)
        assertTrue(missingAlbumMatch!!.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL)

        // Missing BOTH artist and album: unambiguous single-artist match with exact duration clears 0.82.
        val bareSong = missingArtistSong.copy(
            remoteId = "local:23",
            artist = "Unknown Artist",
            album = "Unknown Album"
        )
        val bareAnalysis = MetadataFieldValidator.analyze(
            bareSong, null, hasValidArtwork = false, hasCachedLyrics = true
        )
        val bareUnambiguous = MetadataMatchingScorer.selectBestMatch(bareSong, bareAnalysis, listOf(recM83))
        assertNotNull(bareUnambiguous)
        assertTrue(bareUnambiguous!!.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL)

        // Duplicate recordings from distinct artists on a bare title stay conservative (< 0.82).
        val duplicateCoverRec = recM83.copy(
            id = "rec-cover",
            score = 94,
            artistCredit = listOf(MusicBrainzArtistCredit(name = "Different Cover Artist"))
        )
        val bareAmbiguous = MetadataMatchingScorer.selectBestMatch(
            bareSong, bareAnalysis, listOf(recM83, duplicateCoverRec)
        )
        assertNotNull(bareAmbiguous)
        assertTrue(bareAmbiguous!!.confidence < MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL)

        // Approximate duration (>2s off) without artist/album stays below 0.82.
        val approxDurationRec = recM83.copy(lengthMs = 247_500L)
        val bareApprox = MetadataMatchingScorer.selectBestMatch(
            bareSong, bareAnalysis, listOf(approxDurationRec)
        )
        assertNotNull(bareApprox)
        assertTrue(bareApprox!!.confidence < MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL)

        // AcoustID evidence clears threshold even when both artist and album are missing.
        val acoustMatch = MetadataMatchingScorer.selectBestMatch(
            bareSong, bareAnalysis, listOf(recM83), acoustIdScore = 0.96, acoustId = "aid-1"
        )
        assertNotNull(acoustMatch)
        assertTrue(acoustMatch!!.confidence >= MetadataMatchingScorer.CONFIDENCE_THRESHOLD_FULL)
    }

    @Test
    fun scorerRanksSuitableReleasesAndArtworkAssessorRespectsMinQualityScore() = runTest {
        assertEquals(0.92, MetadataMatchingScorer.CONFIDENCE_THRESHOLD_CORRECTION, 0.0001)

        val rec = MusicBrainzRecording(
            id = "rec-rank",
            score = 99,
            title = "Track",
            lengthMs = 200_000L,
            artistCredit = listOf(MusicBrainzArtistCredit(name = "Artist")),
            releases = listOf(
                MusicBrainzRelease(
                    id = "rel-live",
                    title = "Live Compilation",
                    status = "Official",
                    date = "2020-01-01",
                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album", secondaryTypes = listOf("Live"))
                ),
                MusicBrainzRelease(
                    id = "rel-studio-2",
                    title = "Deluxe Edition",
                    status = "Official",
                    date = "2019-05-01",
                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                ),
                MusicBrainzRelease(
                    id = "rel-studio-1",
                    title = "Studio Album",
                    status = "Official",
                    date = "2018-01-01",
                    releaseGroup = MusicBrainzReleaseGroup(primaryType = "Album")
                )
            )
        )
        val ranked = MetadataMatchingScorer.rankSuitableReleases(rec, "Studio Album")
        assertEquals(listOf("rel-studio-1", "rel-studio-2", "rel-live"), ranked.map { it.id })

        val inspector = object : RemoteImageInspector {
            override suspend fun inspect(url: String): ProbedImageMetadata? = when (url) {
                "https://coverartarchive.org/350.jpg" -> ProbedImageMetadata("image/jpeg", 30_000L, 350, 350)
                "https://coverartarchive.org/800.jpg" -> ProbedImageMetadata("image/jpeg", 90_000L, 800, 800)
                else -> null
            }
        }
        val assessor = ArtworkQualityAssessor(inspector)
        val lowScore = assessor.scoreExistingDimensions(200, 200)
        val highScore = assessor.scoreExistingDimensions(600, 600)
        assertTrue(lowScore < highScore)

        val images350 = listOf(CoverArtImage(front = true, approved = false, image = "https://coverartarchive.org/350.jpg"))
        // 350px does NOT beat existing 600px score, so it is rejected to avoid downgrading.
        assertNull(assessor.selectBestArtwork(images350, minQualityScore = highScore))
        // 350px DOES beat low 200px score.
        assertNotNull(assessor.selectBestArtwork(images350, minQualityScore = lowScore))
    }
}
