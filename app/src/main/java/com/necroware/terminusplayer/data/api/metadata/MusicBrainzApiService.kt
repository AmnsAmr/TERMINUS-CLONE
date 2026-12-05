package com.necroware.terminusplayer.data.api.metadata

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query

@JsonClass(generateAdapter = true)
data class MusicBrainzRecordingSearchResponse(
    @Json(name = "recordings") val recordings: List<MusicBrainzRecording> = emptyList()
)

@JsonClass(generateAdapter = true)
data class MusicBrainzRecording(
    @Json(name = "id") val id: String,
    @Json(name = "score") val score: Int? = null,
    @Json(name = "title") val title: String? = null,
    @Json(name = "length") val lengthMs: Long? = null,
    @Json(name = "first-release-date") val firstReleaseDate: String? = null,
    @Json(name = "artist-credit") val artistCredit: List<MusicBrainzArtistCredit> = emptyList(),
    @Json(name = "releases") val releases: List<MusicBrainzRelease> = emptyList()
)

@JsonClass(generateAdapter = true)
data class MusicBrainzArtistCredit(
    @Json(name = "name") val name: String? = null,
    @Json(name = "joinphrase") val joinPhrase: String? = null,
    @Json(name = "artist") val artist: MusicBrainzArtist? = null
)

@JsonClass(generateAdapter = true)
data class MusicBrainzArtist(
    @Json(name = "id") val id: String? = null,
    @Json(name = "name") val name: String? = null
)

@JsonClass(generateAdapter = true)
data class MusicBrainzRelease(
    @Json(name = "id") val id: String,
    @Json(name = "title") val title: String? = null,
    @Json(name = "status") val status: String? = null,
    @Json(name = "date") val date: String? = null,
    @Json(name = "release-group") val releaseGroup: MusicBrainzReleaseGroup? = null
)

@JsonClass(generateAdapter = true)
data class MusicBrainzReleaseGroup(
    @Json(name = "id") val id: String? = null,
    @Json(name = "primary-type") val primaryType: String? = null,
    @Json(name = "secondary-types") val secondaryTypes: List<String> = emptyList(),
    @Json(name = "first-release-date") val firstReleaseDate: String? = null
)

interface MusicBrainzApiService {
    @GET("recording")
    suspend fun searchRecordings(
        @Query("query") query: String,
        @Query("limit") limit: Int = 5,
        @Query("fmt") format: String = "json"
    ): MusicBrainzRecordingSearchResponse

    @GET("recording/{mbid}")
    suspend fun getRecording(
        @Path("mbid") mbid: String,
        @Query("inc") inc: String = "artists+releases+release-groups",
        @Query("fmt") format: String = "json"
    ): MusicBrainzRecording
}
