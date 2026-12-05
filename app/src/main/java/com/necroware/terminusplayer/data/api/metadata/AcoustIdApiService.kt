package com.necroware.terminusplayer.data.api.metadata

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import retrofit2.http.GET
import retrofit2.http.Query

@JsonClass(generateAdapter = true)
data class AcoustIdLookupResponse(
    @Json(name = "status") val status: String? = null,
    @Json(name = "results") val results: List<AcoustIdResult> = emptyList()
)

@JsonClass(generateAdapter = true)
data class AcoustIdResult(
    @Json(name = "id") val id: String,
    @Json(name = "score") val score: Double = 0.0,
    @Json(name = "recordings") val recordings: List<AcoustIdRecording> = emptyList()
)

@JsonClass(generateAdapter = true)
data class AcoustIdRecording(
    @Json(name = "id") val id: String,
    @Json(name = "title") val title: String? = null,
    @Json(name = "duration") val durationSeconds: Double? = null,
    @Json(name = "artists") val artists: List<AcoustIdArtist> = emptyList(),
    @Json(name = "releasegroups") val releaseGroups: List<AcoustIdReleaseGroup> = emptyList()
)

@JsonClass(generateAdapter = true)
data class AcoustIdArtist(
    @Json(name = "id") val id: String? = null,
    @Json(name = "name") val name: String? = null
)

@JsonClass(generateAdapter = true)
data class AcoustIdReleaseGroup(
    @Json(name = "id") val id: String? = null,
    @Json(name = "title") val title: String? = null,
    @Json(name = "type") val type: String? = null
)

interface AcoustIdApiService {
    @GET("lookup")
    suspend fun lookup(
        @Query("client") clientApiKey: String,
        @Query("duration") durationSeconds: Int,
        @Query("fingerprint") fingerprint: String,
        @Query("meta") meta: String = "recordings+releasegroups+compress"
    ): AcoustIdLookupResponse
}
