package com.necroware.terminusplayer.data.repository.enrichment

import android.graphics.BitmapFactory
import com.necroware.terminusplayer.data.api.metadata.CoverArtImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

data class AssessedArtwork(
    val url: String,
    val width: Int,
    val height: Int,
    val qualityScore: Double
)

data class ProbedImageMetadata(
    val contentType: String,
    val contentLength: Long,
    val width: Int,
    val height: Int
)

interface RemoteImageInspector {
    suspend fun inspect(url: String): ProbedImageMetadata?
}

@Singleton
class OkHttpRemoteImageInspector @Inject constructor(
    private val okHttpClient: OkHttpClient
) : RemoteImageInspector {
    private val probeSemaphore = Semaphore(2)
    private val probeCache = object : LinkedHashMap<String, ProbedImageMetadata>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProbedImageMetadata>?): Boolean =
            size > MAX_CACHED_PROBES
    }

    override suspend fun inspect(url: String): ProbedImageMetadata? = withContext(Dispatchers.IO) {
        synchronized(probeCache) { probeCache[url] }?.let { return@withContext it }

        probeSemaphore.withPermit {
            synchronized(probeCache) { probeCache[url] }?.let { return@withPermit it }

            val request = Request.Builder()
                .url(url)
                .get()
                .build()
            try {
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withPermit null
                    val body = response.body ?: return@withPermit null
                    val contentType = response.header("Content-Type").orEmpty().lowercase()
                    if (contentType.isNotBlank() && !contentType.startsWith("image/")) {
                        return@withPermit null
                    }
                    val contentLength = body.contentLength()
                    if (contentLength > MAX_ARTWORK_BYTES) return@withPermit null

                    val bytes = body.byteStream().use { stream ->
                        readBounded(stream, MAX_ARTWORK_BYTES)
                    } ?: return@withPermit null

                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    if (options.outWidth <= 0 || options.outHeight <= 0) return@withPermit null

                    ProbedImageMetadata(
                        contentType = contentType.ifBlank { options.outMimeType.orEmpty() },
                        contentLength = bytes.size.toLong(),
                        width = options.outWidth,
                        height = options.outHeight
                    ).also { probed ->
                        synchronized(probeCache) { probeCache[url] = probed }
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Long): ByteArray? {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val out = java.io.ByteArrayOutputStream()
        var total = 0L
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) return null
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private companion object {
        const val MAX_ARTWORK_BYTES = 10L * 1024L * 1024L
        const val MAX_CACHED_PROBES = 256
    }
}

@Singleton
class ArtworkQualityAssessor @Inject constructor(
    private val inspector: RemoteImageInspector
) {
    /**
     * Selects the highest-quality verified front cover image from Cover Art Archive.
     * Rejects undersized (<300px), oversized (>10MB), non-image, or heavily distorted covers,
     * and never selects artwork scoring below [minQualityScore] (used to protect existing art).
     */
    suspend fun selectBestArtwork(
        images: List<CoverArtImage>,
        minQualityScore: Double = 0.0
    ): AssessedArtwork? {
        val rankedCandidates = rankCandidates(images)
        var bestFallback: AssessedArtwork? = null
        for ((url, approved) in rankedCandidates.take(MAX_CANDIDATES_TO_PROBE)) {
            val probed = inspector.inspect(url) ?: continue
            val assessed = evaluate(url, probed, approved) ?: continue
            if (assessed.qualityScore <= minQualityScore) continue
            if (min(assessed.width, assessed.height) >= PREFERRED_DIMENSION_PX) {
                return assessed
            }
            if (bestFallback == null || assessed.qualityScore > bestFallback.qualityScore) {
                bestFallback = assessed
            }
        }
        return bestFallback
    }

    suspend fun inspectRemoteArtwork(url: String): AssessedArtwork? {
        val probed = inspector.inspect(url) ?: return null
        if (probed.contentType.isNotBlank() && !probed.contentType.startsWith("image/")) return null
        if (probed.width <= 0 || probed.height <= 0) return null
        return AssessedArtwork(
            url = url,
            width = probed.width,
            height = probed.height,
            qualityScore = scoreDimensions(probed.width, probed.height, approved = false)
        )
    }

    fun scoreExistingDimensions(width: Int, height: Int): Double {
        if (width <= 0 || height <= 0) return 0.0
        return scoreDimensions(width, height, approved = false)
    }

    internal fun rankCandidates(images: List<CoverArtImage>): List<Pair<String, Boolean>> {
        return images
            .filter { !it.back && (it.front || it.types.any { t -> t.equals("Front", ignoreCase = true) }) }
            .sortedByDescending { (if (it.approved) 10 else 0) + (if (it.front) 5 else 0) }
            .flatMap { img ->
                val urls = listOfNotNull(
                    img.thumbnails?.size500,
                    img.thumbnails?.large,
                    img.thumbnails?.size1200,
                    img.image,
                    img.thumbnails?.size250,
                    img.thumbnails?.small
                ).map { normalizeHttps(it) }.distinct()
                urls.map { it to img.approved }
            }
            .distinctBy { it.first }
    }

    internal fun evaluate(url: String, probed: ProbedImageMetadata, approved: Boolean): AssessedArtwork? {
        if (probed.contentType.isNotBlank() && !probed.contentType.startsWith("image/")) return null
        val minDim = min(probed.width, probed.height)
        if (minDim < MIN_DIMENSION_PX) return null
        val aspect = probed.width.toDouble() / probed.height.toDouble()
        if (aspect < MIN_ASPECT_RATIO || aspect > MAX_ASPECT_RATIO) return null

        val score = scoreDimensions(probed.width, probed.height, approved)
        return AssessedArtwork(
            url = url,
            width = probed.width,
            height = probed.height,
            qualityScore = score
        )
    }

    private fun scoreDimensions(width: Int, height: Int, approved: Boolean): Double {
        val minDim = min(width, height)
        val aspect = width.toDouble() / height.toDouble()
        val resolutionScore = when {
            minDim >= 1000 -> 1.0
            minDim >= PREFERRED_DIMENSION_PX -> 0.90
            minDim >= MIN_DIMENSION_PX -> 0.72
            minDim >= 150 -> 0.35
            else -> 0.15
        }
        val aspectScore = (1.0 - kotlin.math.abs(1.0 - aspect) * 2.0).coerceIn(0.0, 1.0)
        val approvedBonus = if (approved) 0.10 else 0.0
        return (resolutionScore * 0.70 + aspectScore * 0.20 + approvedBonus).coerceIn(0.0, 1.0)
    }

    private fun normalizeHttps(raw: String): String =
        if (raw.startsWith("http://")) "https://" + raw.removePrefix("http://") else raw

    companion object {
        const val MIN_DIMENSION_PX = 300
        const val PREFERRED_DIMENSION_PX = 500
        const val MIN_ASPECT_RATIO = 0.75
        const val MAX_ASPECT_RATIO = 1.33
        const val MAX_CANDIDATES_TO_PROBE = 4
    }
}
