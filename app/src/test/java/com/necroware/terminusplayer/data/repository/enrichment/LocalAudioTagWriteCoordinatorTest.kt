package com.necroware.terminusplayer.data.repository.enrichment

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.prefs.UserPreferences
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.AudioTagWriter
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class LocalAudioTagWriteCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resourceFile(path: String): File {
        val candidates = listOf(
            File("src/test/resources/$path"),
            File("app/src/test/resources/$path")
        )
        return candidates.first { it.exists() }
    }

    private fun buildUpdater(
        writeEnabled: Boolean,
        activePlaybackMonitor: ActivePlaybackMonitor = ActivePlaybackMonitor(),
        contentResolver: ContentResolver = mockk(relaxed = true),
        uriParser: (String) -> Uri = Uri::parse
    ): ScopedStorageAudioTagUpdater {
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns tempFolder.root
            every { this@mockk.contentResolver } returns contentResolver
        }
        val prefsRepo = mockk<UserPreferencesRepository> {
            every { preferences } returns MutableStateFlow(
                UserPreferences(writeEnrichedTagsToFiles = writeEnabled)
            )
        }
        return ScopedStorageAudioTagUpdater(
            context = context,
            audioTagWriter = AudioTagWriter(),
            preferencesRepository = prefsRepo,
            activePlaybackMonitor = activePlaybackMonitor,
            uriParser = uriParser
        )
    }

    @Test
    fun writeEnrichedTagsUpdatesM4aAndFlacWhilePreservingUnrelatedTagsAndManualProtection() {
        val writer = AudioTagWriter()
        val m4aFile = tempFolder.newFile("enriched-track.m4a")
        val flacFile = tempFolder.newFile("enriched-track.flac")
        resourceFile("audio/embedded-lyrics.m4a").copyTo(m4aFile, overwrite = true)
        resourceFile("audio/embedded-lyrics.flac").copyTo(flacFile, overwrite = true)

        listOf(m4aFile, flacFile).forEach { file ->
            val before = AudioFileIO.read(file)
            before.tagOrCreateAndSetDefault.setField(FieldKey.COMMENT, "KeepThisComment")
            before.tagOrCreateAndSetDefault.setField(FieldKey.TRACK, "7")
            before.commit()
        }

        val updatedSong = SongEntity(
            remoteId = "local:100",
            providerId = "local",
            providerRemoteId = "100",
            title = "Corrected Title",
            artist = "Corrected Artist",
            album = "Corrected Album",
            albumId = "a100",
            duration = 180_000L,
            uriString = m4aFile.toURI().toString(),
            dateAdded = 1L,
            year = 2021
        )

        listOf(m4aFile, flacFile).forEach { file ->
            val ok = writer.writeEnrichedTags(
                file = file,
                song = updatedSong,
                fieldsToWrite = setOf(
                    MetadataEnrichmentEntity.FIELD_TITLE,
                    MetadataEnrichmentEntity.FIELD_ARTIST,
                    MetadataEnrichmentEntity.FIELD_ALBUM,
                    MetadataEnrichmentEntity.FIELD_YEAR
                ),
                protectedFields = setOf(MetadataEnrichmentEntity.FIELD_ALBUM)
            )
            assertTrue("Expected writeEnrichedTags to succeed for ${file.name}", ok)
            assertTrue(writer.verifyReadable(file))

            val tagAfter = AudioFileIO.read(file).tag
            assertEquals("Corrected Title", tagAfter.getFirst(FieldKey.TITLE))
            assertEquals("Corrected Artist", tagAfter.getFirst(FieldKey.ARTIST))
            assertEquals("2021", tagAfter.getFirst(FieldKey.YEAR))
            // Protected album must remain untouched.
            assertTrue(tagAfter.getFirst(FieldKey.ALBUM) != "Corrected Album")
            // Unrelated tags must be preserved.
            assertEquals("KeepThisComment", tagAfter.getFirst(FieldKey.COMMENT))
            assertEquals("7", tagAfter.getFirst(FieldKey.TRACK))
        }
    }

    @Test
    fun coordinatorSkipsRemoteStreamsWhenDisabledOrActivelyPlaying() = runTest {
        val monitor = ActivePlaybackMonitor()
        val m4aFile = tempFolder.newFile("local-playback.m4a")
        resourceFile("audio/embedded-lyrics.m4a").copyTo(m4aFile, overwrite = true)

        val streamSong = SongEntity(
            remoteId = "nav:99",
            providerId = "navidrome",
            providerRemoteId = "99",
            title = "Enriched Stream",
            artist = "Artist",
            album = "Album",
            albumId = "alb-99",
            duration = 200_000L,
            uriString = "https://music.example.com/rest/stream?id=99",
            dateAdded = 1L
        )
        val localSong = SongEntity(
            remoteId = "local:101",
            providerId = "local",
            providerRemoteId = "101",
            title = "Enriched Local",
            artist = "Local Artist",
            album = "Local Album",
            albumId = "alb-101",
            duration = 200_000L,
            uriString = m4aFile.toURI().toString(),
            dateAdded = 1L
        )

        val disabledUpdater = buildUpdater(writeEnabled = false, activePlaybackMonitor = monitor)
        assertEquals(
            LocalTagWriteResult.SkippedDisabled,
            disabledUpdater.writeIfEligible(localSong, setOf(MetadataEnrichmentEntity.FIELD_TITLE), emptySet())
        )

        val enabledUpdater = buildUpdater(writeEnabled = true, activePlaybackMonitor = monitor)
        assertEquals(
            LocalTagWriteResult.SkippedStream,
            enabledUpdater.writeIfEligible(streamSong, setOf(MetadataEnrichmentEntity.FIELD_TITLE), emptySet())
        )

        monitor.updatePlaybackState(localSong.remoteId, isPlaying = true)
        assertEquals(
            LocalTagWriteResult.SkippedPlaying,
            enabledUpdater.writeIfEligible(localSong, setOf(MetadataEnrichmentEntity.FIELD_TITLE), emptySet())
        )

        monitor.updatePlaybackState(localSong.remoteId, isPlaying = false)
        assertEquals(
            LocalTagWriteResult.Written,
            enabledUpdater.writeIfEligible(localSong, setOf(MetadataEnrichmentEntity.FIELD_TITLE), emptySet())
        )
        assertEquals("Enriched Local", AudioFileIO.read(m4aFile).tag.getFirst(FieldKey.TITLE))
    }

    @Test
    fun contentUriSecurityExceptionReturnsSkippedUnwritableGracefully() = runTest {
        val m4aBytes = resourceFile("audio/embedded-lyrics.m4a").readBytes()
        val fakeUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "content"
            every { path } returns "/external/audio/media/505.m4a"
        }
        val fakeUriString = "content://media/external/audio/media/505.m4a"
        val resolver = mockk<ContentResolver>(relaxed = true) {
            every { openInputStream(fakeUri) } returns ByteArrayInputStream(m4aBytes)
            every { openOutputStream(fakeUri, "wt") } throws SecurityException("RecoverableSecurityException simulated")
        }

        val song = SongEntity(
            remoteId = "local:505",
            providerId = "local",
            providerRemoteId = "505",
            title = "Enriched Content Song",
            artist = "Artist",
            album = "Album",
            albumId = "alb-505",
            duration = 200_000L,
            uriString = fakeUriString,
            dateAdded = 1L
        )
        val updater = buildUpdater(
            writeEnabled = true,
            contentResolver = resolver,
            uriParser = { fakeUri }
        )
        val result = updater.writeIfEligible(song, setOf(MetadataEnrichmentEntity.FIELD_TITLE), emptySet())
        assertEquals(LocalTagWriteResult.SkippedUnwritable, result)

        // And when ContentResolver allows output stream writeback, write succeeds.
        val outBuffer = ByteArrayOutputStream()
        every { resolver.openInputStream(fakeUri) } returns ByteArrayInputStream(m4aBytes)
        every { resolver.openOutputStream(fakeUri, "wt") } returns outBuffer
        val okResult = updater.writeIfEligible(song, setOf(MetadataEnrichmentEntity.FIELD_TITLE), emptySet())
        assertEquals(LocalTagWriteResult.Written, okResult)
        assertTrue(outBuffer.size() > 0)
    }
}
