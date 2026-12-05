package com.necroware.terminusplayer.data.repository

import com.necroware.terminusplayer.data.database.entity.SongEntity
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AudioTagWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val writer = AudioTagWriter()

    @Test
    fun writesMissingTagsToM4aWithoutClobberingExistingTags() {
        val tempFile = tempFolder.newFile("track.m4a")
        resourceFile("audio/embedded-lyrics.m4a").copyTo(tempFile, overwrite = true)

        val audioBefore = AudioFileIO.read(tempFile)
        val tagBefore = audioBefore.tagOrCreateAndSetDefault
        tagBefore.deleteField(FieldKey.TITLE)
        tagBefore.deleteField(FieldKey.ARTIST)
        tagBefore.deleteField(FieldKey.ALBUM)
        audioBefore.commit()

        val song = SongEntity(
            remoteId = "youtube:abc",
            providerId = "youtube",
            providerRemoteId = "abc",
            title = "Midnight Signal",
            artist = "Neon Pulse",
            album = "YouTube Music",
            albumId = "yt_1",
            duration = 180_000L,
            uriString = "https://music.youtube.com/watch?v=abc",
            dateAdded = 1L,
            trackNumber = 4,
            year = 2025,
            genre = "Synthwave"
        )

        assertTrue(writer.writeMissingTags(tempFile, song))

        val writtenTag = AudioFileIO.read(tempFile).tag
        assertEquals("Midnight Signal", writtenTag.getFirst(FieldKey.TITLE))
        assertEquals("Neon Pulse", writtenTag.getFirst(FieldKey.ARTIST))
        assertEquals("YouTube Music", writtenTag.getFirst(FieldKey.ALBUM))
        assertEquals("Synthwave", writtenTag.getFirst(FieldKey.GENRE))

        // Existing non-placeholder tags must not be overwritten.
        val updatedSong = song.copy(title = "Different Title", artist = "Different Artist")
        assertFalse(writer.writeMissingTags(tempFile, updatedSong))
        val reReadTag = AudioFileIO.read(tempFile).tag
        assertEquals("Midnight Signal", reReadTag.getFirst(FieldKey.TITLE))
        assertEquals("Neon Pulse", reReadTag.getFirst(FieldKey.ARTIST))
    }

    @Test
    fun skipsPlaceholderValuesAndUnsupportedExtensions() {
        assertFalse(writer.supportsExtension("webm"))
        assertTrue(writer.supportsExtension("flac"))
        assertTrue(AudioTagWriter.isPlaceholderMetadata("Terminus"))
        assertTrue(AudioTagWriter.isPlaceholderMetadata("Unknown Artist"))
        assertTrue(AudioTagWriter.isPlaceholderMetadata("[Unknown Album]"))
        assertFalse(AudioTagWriter.isPlaceholderMetadata("Daft Punk"))
    }

    private fun resourceFile(path: String): File {
        val url = javaClass.classLoader!!.getResource(path) ?: error("Missing test fixture: $path")
        return File(url.toURI())
    }
}
