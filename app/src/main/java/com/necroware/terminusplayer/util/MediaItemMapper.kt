package com.necroware.terminusplayer.util

import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.data.model.isDisplayableArtworkUri

const val EXTERNAL_AUDIO_MEDIA_ID_PREFIX = "external-audio:"

private const val EXTRA_ALBUM_ID = "com.necroware.terminusplayer.ALBUM_ID"
private const val EXTRA_SIZE_BYTES = "com.necroware.terminusplayer.SIZE_BYTES"
private const val EXTRA_PROVIDER_ID = "com.necroware.terminusplayer.PROVIDER_ID"
private const val EXTRA_FOLDER_PATH = "com.necroware.terminusplayer.FOLDER_PATH"
private const val EXTRA_STREAM_OFFSET_MS = "com.necroware.terminusplayer.STREAM_OFFSET_MS"

@OptIn(UnstableApi::class)
fun Song.toMediaItem(): MediaItem {
    val extras = Bundle().apply {
        putString(EXTRA_ALBUM_ID, albumId)
        putLong(EXTRA_SIZE_BYTES, sizeBytes)
        putString(EXTRA_PROVIDER_ID, providerId)
        putString(EXTRA_FOLDER_PATH, folderPath)
    }

    val metadata = MediaMetadata.Builder()
        .setTitle(title)
        .setArtist(artist)
        .setAlbumTitle(album)
        .setDurationMs(duration.coerceAtLeast(0L))
        .setArtworkUri(artworkUri?.takeIf(::isDisplayableArtworkUri)?.let(Uri::parse))
        .setExtras(extras)
        .build()

    return MediaItem.Builder()
        .setMediaId(id)
        .setUri(Uri.parse(uriString))
        .setMediaMetadata(metadata)
        .build()
}

fun List<Song>.toMediaItems(): List<MediaItem> = map { it.toMediaItem() }

fun MediaItem.hasEquivalentSongMetadata(song: Song): Boolean {
    val md = mediaMetadata
    val expectedArtwork = song.artworkUri?.takeIf(::isDisplayableArtworkUri).orEmpty()
    val currentArtwork = md.artworkUri?.toString().orEmpty()
    return md.title?.toString().orEmpty() == song.title &&
        md.artist?.toString().orEmpty() == song.artist &&
        md.albumTitle?.toString().orEmpty() == song.album &&
        currentArtwork == expectedArtwork &&
        (md.durationMs ?: 0L) == song.duration.coerceAtLeast(0L) &&
        (md.albumIdOrNull() ?: "") == song.albumId &&
        (md.extras?.getString(EXTRA_FOLDER_PATH) ?: "") == song.folderPath &&
        md.sizeBytesOrZero() == song.sizeBytes
}

@OptIn(UnstableApi::class)
fun MediaItem.withUpdatedSongMetadata(song: Song): MediaItem {
    val updatedExtras = Bundle(mediaMetadata.extras ?: Bundle()).apply {
        putString(EXTRA_ALBUM_ID, song.albumId)
        putLong(EXTRA_SIZE_BYTES, song.sizeBytes)
        putString(EXTRA_PROVIDER_ID, song.providerId)
        putString(EXTRA_FOLDER_PATH, song.folderPath)
    }
    val updatedMetadata = mediaMetadata.buildUpon()
        .setTitle(song.title)
        .setArtist(song.artist)
        .setAlbumTitle(song.album)
        .setDurationMs(song.duration.coerceAtLeast(0L))
        .setArtworkUri(song.artworkUri?.takeIf(::isDisplayableArtworkUri)?.let(Uri::parse))
        .setExtras(updatedExtras)
        .build()
    // Keep localConfiguration (stream URI, clipping, custom cache key) untouched.
    return buildUpon()
        .setMediaMetadata(updatedMetadata)
        .build()
}

/** Reads the albumId stashed in MediaMetadata.extras, or null if absent/not a Song-derived item. */
fun MediaMetadata.albumIdOrNull(): String? = extras?.getString(EXTRA_ALBUM_ID)

/** Reads the file size (bytes) stashed in MediaMetadata.extras, or 0 if absent. */
fun MediaMetadata.sizeBytesOrZero(): Long = extras?.getLong(EXTRA_SIZE_BYTES, 0L) ?: 0L

fun MediaMetadata.localFolderPathOrNull(): String? {
    if (extras?.getString(EXTRA_PROVIDER_ID) != "local") return null
    return extras?.getString(EXTRA_FOLDER_PATH)
}

fun MediaMetadata.providerIdOrNull(): String? = extras?.getString(EXTRA_PROVIDER_ID)

fun MediaMetadata.streamOffsetMsOrZero(): Long =
    extras?.getLong(EXTRA_STREAM_OFFSET_MS, 0L) ?: 0L

fun MediaItem.withStreamUriAndOffset(uri: String, offsetMs: Long): MediaItem {
    val extras = Bundle(mediaMetadata.extras ?: Bundle()).apply {
        putLong(EXTRA_STREAM_OFFSET_MS, offsetMs.coerceAtLeast(0L))
    }
    return buildUpon()
        .setUri(Uri.parse(uri))
        .setMediaMetadata(mediaMetadata.buildUpon().setExtras(extras).build())
        .build()
}
