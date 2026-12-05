package com.necroware.terminusplayer.data.repository.enrichment

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.AudioTagWriter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks active playback state so background tag writers never mutate a local audio
 * file while the media engine is actively reading or playing it.
 */
@Singleton
class ActivePlaybackMonitor @Inject constructor() {
    private val currentMediaId = MutableStateFlow<String?>(null)
    private val activelyPlaying = MutableStateFlow(false)

    fun updatePlaybackState(mediaId: String?, isPlaying: Boolean) {
        currentMediaId.value = mediaId
        activelyPlaying.value = isPlaying && !mediaId.isNullOrBlank()
    }

    fun isActivelyPlaying(songId: String): Boolean {
        if (!activelyPlaying.value) return false
        val current = currentMediaId.value ?: return false
        return current == songId || current.removePrefix("local:") == songId.removePrefix("local:")
    }
}

sealed class LocalTagWriteResult(val status: String) {
    data object Written : LocalTagWriteResult(STATUS_WRITTEN)
    data object SkippedDisabled : LocalTagWriteResult(STATUS_SKIPPED_DISABLED)
    data object SkippedStream : LocalTagWriteResult(STATUS_SKIPPED_STREAM)
    data object SkippedPlaying : LocalTagWriteResult(STATUS_SKIPPED_PLAYING)
    data object SkippedUnwritable : LocalTagWriteResult(STATUS_SKIPPED_UNWRITABLE)
    data object SkippedNoWritableFields : LocalTagWriteResult(STATUS_NOT_ATTEMPTED)
    data object Failed : LocalTagWriteResult(STATUS_FAILED)

    companion object {
        const val STATUS_NOT_ATTEMPTED = "NOT_ATTEMPTED"
        const val STATUS_WRITTEN = "WRITTEN"
        const val STATUS_SKIPPED_DISABLED = "SKIPPED_DISABLED"
        const val STATUS_SKIPPED_STREAM = "SKIPPED_STREAM"
        const val STATUS_SKIPPED_PLAYING = "SKIPPED_PLAYING"
        const val STATUS_SKIPPED_UNWRITABLE = "SKIPPED_UNWRITABLE"
        const val STATUS_FAILED = "FAILED"
    }
}

interface LocalAudioTagUpdater {
    suspend fun writeIfEligible(
        song: SongEntity,
        updatedFields: Set<String>,
        protectedFields: Set<String>
    ): LocalTagWriteResult
}

object NoOpLocalAudioTagUpdater : LocalAudioTagUpdater {
    override suspend fun writeIfEligible(
        song: SongEntity,
        updatedFields: Set<String>,
        protectedFields: Set<String>
    ): LocalTagWriteResult = LocalTagWriteResult.SkippedDisabled
}

/**
 * Safely propagates enriched tags from Room back into writable local audio files
 * (MP3, FLAC, M4A, MP4, OGG) under Android scoped storage without touching remote streams
 * or interrupting active playback. Failures leave Room metadata intact.
 */
@Singleton
class ScopedStorageAudioTagUpdater internal constructor(
    private val context: Context,
    private val audioTagWriter: AudioTagWriter,
    private val preferencesRepository: UserPreferencesRepository,
    private val activePlaybackMonitor: ActivePlaybackMonitor,
    private val uriParser: (String) -> Uri
) : LocalAudioTagUpdater {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        audioTagWriter: AudioTagWriter,
        preferencesRepository: UserPreferencesRepository,
        activePlaybackMonitor: ActivePlaybackMonitor
    ) : this(context, audioTagWriter, preferencesRepository, activePlaybackMonitor, Uri::parse)

    override suspend fun writeIfEligible(
        song: SongEntity,
        updatedFields: Set<String>,
        protectedFields: Set<String>
    ): LocalTagWriteResult = withContext(Dispatchers.IO) {
        val writableFields = updatedFields
            .filter { it in TAG_FIELDS && it !in protectedFields }
            .toSet()
        if (writableFields.isEmpty()) {
            return@withContext LocalTagWriteResult.SkippedNoWritableFields
        }

        val prefs = runCatching { preferencesRepository.preferences.first() }.getOrNull()
        if (prefs?.writeEnrichedTagsToFiles != true) {
            return@withContext LocalTagWriteResult.SkippedDisabled
        }

        val targetUriString = resolveWritableUriString(song)
            ?: return@withContext LocalTagWriteResult.SkippedStream

        val scheme = extractScheme(targetUriString)
        if (scheme != "content" && scheme != "file") {
            return@withContext LocalTagWriteResult.SkippedStream
        }

        if (activePlaybackMonitor.isActivelyPlaying(song.remoteId)) {
            return@withContext LocalTagWriteResult.SkippedPlaying
        }

        return@withContext when (scheme) {
            "file" -> {
                val path = extractFilePath(targetUriString)
                    ?: return@withContext LocalTagWriteResult.SkippedUnwritable
                val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext.isBlank() || !audioTagWriter.supportsExtension(ext)) {
                    return@withContext LocalTagWriteResult.SkippedUnwritable
                }
                writeFileTarget(File(path), ext, song, writableFields, protectedFields)
            }
            "content" -> {
                val uri = uriParser(targetUriString)
                val ext = resolveContentExtension(uri, targetUriString)
                if (ext == null || !audioTagWriter.supportsExtension(ext)) {
                    return@withContext LocalTagWriteResult.SkippedUnwritable
                }
                writeContentUriTarget(uri, ext, song, writableFields, protectedFields)
            }
            else -> LocalTagWriteResult.SkippedStream
        }
    }

    internal fun resolveWritableUriString(song: SongEntity): String? {
        val downloaded = song.downloadedUri?.trim()?.takeIf { it.isNotEmpty() }
        val localUri = if (song.providerId == "local") {
            song.uriString.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val candidate = downloaded ?: localUri ?: return null
        val lower = candidate.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("terminus://")) {
            return null
        }
        return candidate
    }

    private fun extractScheme(rawUri: String): String? = when {
        rawUri.startsWith("/") -> "file"
        "://" in rawUri -> rawUri.substringBefore("://").lowercase(Locale.ROOT)
        else -> runCatching { URI(rawUri).scheme?.lowercase(Locale.ROOT) }.getOrNull()
    }

    private fun extractFilePath(rawUri: String): String? =
        if (rawUri.startsWith("/")) rawUri else runCatching { URI(rawUri).path }.getOrNull()

    private fun writeFileTarget(
        targetFile: File,
        ext: String,
        song: SongEntity,
        writableFields: Set<String>,
        protectedFields: Set<String>
    ): LocalTagWriteResult {
        if (!targetFile.exists() || !targetFile.isFile || !targetFile.canWrite()) {
            return LocalTagWriteResult.SkippedUnwritable
        }

        val tempFile = createTempAudioCopy(ext) ?: return LocalTagWriteResult.Failed
        return try {
            targetFile.inputStream().use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
            }
            if (!audioTagWriter.writeEnrichedTags(tempFile, song, writableFields, protectedFields)) {
                return LocalTagWriteResult.Failed
            }
            if (!audioTagWriter.verifyReadable(tempFile) || tempFile.length() == 0L) {
                return LocalTagWriteResult.Failed
            }
            tempFile.inputStream().use { input ->
                targetFile.outputStream().use { output -> input.copyTo(output) }
            }
            LocalTagWriteResult.Written
        } catch (_: SecurityException) {
            LocalTagWriteResult.SkippedUnwritable
        } catch (_: IOException) {
            LocalTagWriteResult.Failed
        } finally {
            tempFile.delete()
        }
    }

    private fun writeContentUriTarget(
        uri: Uri,
        ext: String,
        song: SongEntity,
        writableFields: Set<String>,
        protectedFields: Set<String>
    ): LocalTagWriteResult {
        val resolver = context.contentResolver
        val tempFile = createTempAudioCopy(ext) ?: return LocalTagWriteResult.Failed
        return try {
            val readOk = resolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
                true
            } ?: false
            if (!readOk || tempFile.length() == 0L) {
                return LocalTagWriteResult.SkippedUnwritable
            }
            if (!audioTagWriter.writeEnrichedTags(tempFile, song, writableFields, protectedFields)) {
                return LocalTagWriteResult.Failed
            }
            if (!audioTagWriter.verifyReadable(tempFile) || tempFile.length() == 0L) {
                return LocalTagWriteResult.Failed
            }
            val outputStream = try {
                resolver.openOutputStream(uri, "wt")
            } catch (_: SecurityException) {
                return LocalTagWriteResult.SkippedUnwritable
            } ?: return LocalTagWriteResult.SkippedUnwritable

            outputStream.use { output ->
                tempFile.inputStream().use { input -> input.copyTo(output) }
            }
            LocalTagWriteResult.Written
        } catch (_: SecurityException) {
            LocalTagWriteResult.SkippedUnwritable
        } catch (_: IOException) {
            LocalTagWriteResult.Failed
        } finally {
            tempFile.delete()
        }
    }

    private fun resolveContentExtension(uri: Uri, rawUri: String): String? {
        runCatching { URI(rawUri).path }
            .getOrNull()
            ?.substringAfterLast('.', "")
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotBlank() && it.length <= 5 && '/' !in it }
            ?.let { return it }

        if (extractScheme(rawUri) == "content") {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) {
                                cursor.getString(idx)
                                    ?.substringAfterLast('.', "")
                                    ?.lowercase(Locale.ROOT)
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { return it }
                            }
                        }
                    }
            }
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            if (!mime.isNullOrBlank()) {
                MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                    ?.lowercase(Locale.ROOT)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
        }

        return rawUri.substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
            .takeIf { it.isNotBlank() && it.length <= 5 && '/' !in it }
    }

    private fun createTempAudioCopy(ext: String): File? = runCatching {
        File.createTempFile("terminus_tag_sync_", ".$ext", context.cacheDir)
    }.getOrNull()

    private companion object {
        val TAG_FIELDS = setOf(
            MetadataEnrichmentEntity.FIELD_TITLE,
            MetadataEnrichmentEntity.FIELD_ARTIST,
            MetadataEnrichmentEntity.FIELD_ALBUM,
            MetadataEnrichmentEntity.FIELD_YEAR
        )
    }
}

@Singleton
class AndroidAcoustIdKeyResolver @Inject constructor(
    private val acoustIdConfig: AcoustIdConfig,
    private val preferencesRepository: UserPreferencesRepository
) : AcoustIdKeyResolver {
    override suspend fun resolveClientKey(): String {
        val userKey = runCatching {
            preferencesRepository.preferences.first().acoustIdClientKey
        }.getOrNull()
        return acoustIdConfig.resolveClientKey(userKey)
    }
}
