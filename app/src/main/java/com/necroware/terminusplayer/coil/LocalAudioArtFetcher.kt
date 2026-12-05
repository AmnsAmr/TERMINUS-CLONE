package com.necroware.terminusplayer.coil

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import android.util.LruCache
import android.util.Size
import coil.ImageLoader
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LocalAudioUri(val uriString: String)

class LocalAudioArtFetcher(
    private val data: LocalAudioUri,
    private val options: Options,
    private val context: Context
) : Fetcher {

    override suspend fun fetch(): FetchResult? = withContext(Dispatchers.IO) {
        val uri = try {
            Uri.parse(data.uriString)
        } catch (e: Exception) {
            return@withContext null
        }
        
        val bitmap = loadThumbnailSafely(context, uri, options)
        if (bitmap != null) {
            DrawableResult(
                drawable = BitmapDrawable(context.resources, bitmap),
                isSampled = false,
                dataSource = DataSource.DISK
            )
        } else {
            null
        }
    }

    private fun loadThumbnailSafely(context: Context, uri: Uri, options: Options): Bitmap? {
        val reqSize = options.size.run {
            if (this == coil.size.Size.ORIGINAL) {
                512 // fallback size
            } else {
                val width = (this.width as? coil.size.Dimension.Pixels)?.px ?: 512
                val height = (this.height as? coil.size.Dimension.Pixels)?.px ?: 512
                maxOf(width, height)
            }
        }.coerceIn(32, 1024)

        try {
            return context.contentResolver.loadThumbnail(uri, Size(reqSize, reqSize), null)
        } catch (_: Exception) {
            try {
                val mmr = MediaMetadataRetriever()
                try {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        mmr.setDataSource(pfd.fileDescriptor)
                        val pic = mmr.embeddedPicture
                        if (pic != null && pic.size <= MAX_EMBEDDED_ART_BYTES) {
                            val decodeOptions = BitmapFactory.Options().apply {
                                inJustDecodeBounds = true
                            }
                            BitmapFactory.decodeByteArray(pic, 0, pic.size, decodeOptions)
                            if (decodeOptions.outWidth > 0 && decodeOptions.outHeight > 0) {
                                decodeOptions.inSampleSize = calculateInSampleSize(decodeOptions, reqSize, reqSize)
                                decodeOptions.inJustDecodeBounds = false
                                return BitmapFactory.decodeByteArray(pic, 0, pic.size, decodeOptions)
                            }
                        }
                    }
                } finally {
                    mmr.release()
                }
            } catch (e: Exception) {
                // Ignore
            }
            return null
        }
    }

    private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val (height: Int, width: Int) = options.outHeight to options.outWidth
        var inSampleSize = 1

        if (height > reqHeight || width > reqWidth) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private companion object {
        const val MAX_EMBEDDED_ART_BYTES = 10 * 1024 * 1024
    }

    class Keyer : coil.key.Keyer<LocalAudioUri> {
        override fun key(data: LocalAudioUri, options: Options): String = data.uriString
    }

    class Factory(private val context: Context) : Fetcher.Factory<LocalAudioUri> {
        override fun create(data: LocalAudioUri, options: Options, imageLoader: ImageLoader): Fetcher {
            return LocalAudioArtFetcher(data, options, context)
        }
    }
}

data class LocalArtworkDimensions(
    val exists: Boolean,
    val width: Int = 0,
    val height: Int = 0
)

private val localArtInspectionCache = LruCache<String, LocalArtworkDimensions>(256)
private val localArtDecodeLock = java.util.concurrent.Semaphore(2)
private const val MAX_INSPECT_EMBEDDED_ART_BYTES = 10 * 1024 * 1024

internal fun evictLocalArtworkInspectionCache(uris: Collection<String>) {
    uris.forEach { localArtInspectionCache.remove(it) }
}

/**
 * Checks whether a local audio URI (MediaStore or SAF document) already has embedded
 * or MediaStore-indexed artwork and inspects its pixel dimensions without keeping a Bitmap.
 * Safe-guarded against main-thread execution, bounded concurrency, and repeated reads.
 */
fun inspectLocalAudioArtwork(context: Context, uriString: String): LocalArtworkDimensions {
    if (uriString.isBlank() || uriString.startsWith("terminus://") || uriString.startsWith("http://") || uriString.startsWith("https://")) {
        return LocalArtworkDimensions(exists = false)
    }
    val onMainThread = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
    if (onMainThread) {
        return localArtInspectionCache.get(uriString) ?: LocalArtworkDimensions(exists = false)
    }
    localArtInspectionCache.get(uriString)?.let { return it }

    val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return LocalArtworkDimensions(exists = false)
    localArtDecodeLock.acquire()
    try {
        localArtInspectionCache.get(uriString)?.let { return it }

        val mmr = MediaMetadataRetriever()
        val embeddedDims = try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                mmr.setDataSource(pfd.fileDescriptor)
                val pic = mmr.embeddedPicture
                if (pic != null && pic.isNotEmpty() && pic.size <= MAX_INSPECT_EMBEDDED_ART_BYTES) {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(pic, 0, pic.size, opts)
                    if (opts.outWidth > 0 && opts.outHeight > 0) {
                        LocalArtworkDimensions(exists = true, width = opts.outWidth, height = opts.outHeight)
                    } else null
                } else null
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
        if (embeddedDims != null) {
            localArtInspectionCache.put(uriString, embeddedDims)
            return embeddedDims
        }

        val thumbDims = try {
            val thumb = context.contentResolver.loadThumbnail(uri, Size(512, 512), null)
            val w = thumb.width
            val h = thumb.height
            thumb.recycle()
            if (w > 0 && h > 0) LocalArtworkDimensions(exists = true, width = w, height = h)
            else LocalArtworkDimensions(exists = false)
        } catch (_: Exception) {
            LocalArtworkDimensions(exists = false)
        }
        localArtInspectionCache.put(uriString, thumbDims)
        return thumbDims
    } finally {
        localArtDecodeLock.release()
    }
}

fun hasLocalAudioArtwork(context: Context, uriString: String): Boolean =
    inspectLocalAudioArtwork(context, uriString).exists
