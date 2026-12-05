package com.necroware.terminusplayer.data.api.metadata

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import retrofit2.http.GET
import retrofit2.http.Path

@JsonClass(generateAdapter = true)
data class CoverArtArchiveResponse(
    @Json(name = "images") val images: List<CoverArtImage> = emptyList()
)

@JsonClass(generateAdapter = true)
data class CoverArtImage(
    @Json(name = "id") val id: String? = null,
    @Json(name = "front") val front: Boolean = false,
    @Json(name = "back") val back: Boolean = false,
    @Json(name = "approved") val approved: Boolean = false,
    @Json(name = "types") val types: List<String> = emptyList(),
    @Json(name = "image") val image: String? = null,
    @Json(name = "thumbnails") val thumbnails: CoverArtThumbnails? = null
)

@JsonClass(generateAdapter = true)
data class CoverArtThumbnails(
    @Json(name = "small") val small: String? = null,
    @Json(name = "large") val large: String? = null,
    @Json(name = "250") val size250: String? = null,
    @Json(name = "500") val size500: String? = null,
    @Json(name = "1200") val size1200: String? = null
)

interface CoverArtArchiveApiService {
    @GET("release/{mbid}")
    suspend fun getReleaseArtwork(@Path("mbid") releaseMbid: String): CoverArtArchiveResponse
}
