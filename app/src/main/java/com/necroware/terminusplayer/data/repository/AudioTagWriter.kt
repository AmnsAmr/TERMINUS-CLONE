package com.necroware.terminusplayer.data.repository

import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Populates missing standard metadata tags on downloaded audio files so MediaStore
 * and remote servers (such as Navidrome) identify the track accurately.
 */
@Singleton
open class AudioTagWriter @Inject constructor() {

    open fun supportsExtension(extension: String): Boolean =
        extension.lowercase(Locale.ROOT) in TAGGABLE_EXTENSIONS

    /**
     * Writes missing tags from [song] into [file]. Existing non-placeholder tag values
     * are preserved. Never throws so tag failures do not abort audio downloads.
     */
    open fun writeMissingTags(file: File, song: SongEntity): Boolean = modifyTags(file) { tag ->
        var changed = false

        fun setIfMissing(key: FieldKey, value: String?) {
            val cleaned = value?.trim().orEmpty()
            if (cleaned.isBlank() || isPlaceholderMetadata(cleaned)) return
            val existing = runCatching { tag.getFirst(key) }.getOrNull()?.trim().orEmpty()
            if (existing.isBlank() || isPlaceholderMetadata(existing)) {
                runCatching {
                    tag.setField(key, cleaned)
                    changed = true
                }
            }
        }

        setIfMissing(FieldKey.TITLE, song.title)
        setIfMissing(FieldKey.ARTIST, song.artist)
        setIfMissing(FieldKey.ALBUM, song.album)
        setIfMissing(FieldKey.ALBUM_ARTIST, song.artist)
        if (song.trackNumber > 0) {
            setIfMissing(FieldKey.TRACK, song.trackNumber.toString())
        }
        if (song.year > 0) {
            setIfMissing(FieldKey.YEAR, song.year.toString())
        }
        if (song.genre.isNotBlank()) {
            setIfMissing(FieldKey.GENRE, song.genre)
        }
        changed
    }

    /**
     * Writes newly enriched [fieldsToWrite] from [song] into [file] while respecting
     * [protectedFields] (manual edits) and preserving unrelated embedded tags such as
     * comments, track/disc numbers, lyrics, and embedded artwork.
     */
    open fun writeEnrichedTags(
        file: File,
        song: SongEntity,
        fieldsToWrite: Set<String>,
        protectedFields: Set<String> = emptySet()
    ): Boolean {
        val eligible = fieldsToWrite.filter { it !in protectedFields }
        if (eligible.isEmpty()) return false
        return modifyTags(file) { tag ->
            var changed = false

            fun writeField(key: FieldKey, value: String?) {
                val cleaned = value?.trim().orEmpty()
                if (cleaned.isBlank() || isPlaceholderMetadata(cleaned)) return
                val existing = runCatching { tag.getFirst(key) }.getOrNull()?.trim().orEmpty()
                if (existing == cleaned) return
                runCatching {
                    tag.setField(key, cleaned)
                    changed = true
                }
            }

            if (MetadataEnrichmentEntity.FIELD_TITLE in eligible) {
                writeField(FieldKey.TITLE, song.title)
            }
            if (MetadataEnrichmentEntity.FIELD_ARTIST in eligible) {
                writeField(FieldKey.ARTIST, song.artist)
                val existingAlbumArtist = runCatching { tag.getFirst(FieldKey.ALBUM_ARTIST) }
                    .getOrNull()
                    ?.trim()
                    .orEmpty()
                if (existingAlbumArtist.isBlank() || isPlaceholderMetadata(existingAlbumArtist)) {
                    writeField(FieldKey.ALBUM_ARTIST, song.artist)
                }
            }
            if (MetadataEnrichmentEntity.FIELD_ALBUM in eligible) {
                writeField(FieldKey.ALBUM, song.album)
            }
            if (MetadataEnrichmentEntity.FIELD_YEAR in eligible && song.year > 0) {
                writeField(FieldKey.YEAR, song.year.toString())
            }
            changed
        }
    }

    /** Verifies [file] remains parseable after committing tag updates. */
    open fun verifyReadable(file: File): Boolean = runCatching {
        supportsExtension(file.extension) && AudioFileIO.read(file).tag != null
    }.getOrDefault(false)

    private fun modifyTags(file: File, mutator: (Tag) -> Boolean): Boolean = try {
        val ext = file.extension.lowercase(Locale.ROOT)
        if (!supportsExtension(ext)) {
            false
        } else {
            val audioFile = AudioFileIO.read(file)
            val tag = audioFile.tagOrCreateAndSetDefault
            val changed = mutator(tag)
            if (changed) {
                audioFile.commit()
            }
            changed
        }
    } catch (_: Throwable) {
        false
    }

    companion object {
        private val TAGGABLE_EXTENSIONS = setOf("mp3", "flac", "m4a", "mp4", "ogg")
        private val PLACEHOLDER_VALUES = setOf(
            "unknown",
            "<unknown>",
            "unknown artist",
            "[unknown artist]",
            "unknown album",
            "[unknown album]",
            "terminus"
        )

        internal fun isPlaceholderMetadata(value: String): Boolean =
            value.trim().lowercase(Locale.ROOT) in PLACEHOLDER_VALUES
    }
}
