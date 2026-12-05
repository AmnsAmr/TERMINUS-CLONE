package com.necroware.terminusplayer.data.api.lyrics

import okhttp3.ResponseBody
import retrofit2.http.GET
import retrofit2.http.Query
import retrofit2.http.Url

interface LyricsPlusApiService {
    @GET
    suspend fun getLyrics(
        @Url url: String,
        @Query("title") title: String,
        @Query("artist") artist: String,
        @Query("album") album: String? = null,
        @Query("duration") durationSeconds: Long? = null
    ): ResponseBody
}
