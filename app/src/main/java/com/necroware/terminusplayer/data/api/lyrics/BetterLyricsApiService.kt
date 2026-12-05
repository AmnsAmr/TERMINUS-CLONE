package com.necroware.terminusplayer.data.api.lyrics

import okhttp3.ResponseBody
import retrofit2.http.GET
import retrofit2.http.Query

interface BetterLyricsApiService {
    @GET("getLyrics")
    suspend fun getLyrics(
        @Query("s") song: String,
        @Query("a") artist: String,
        @Query("al") album: String? = null,
        @Query("d") durationSeconds: Long? = null
    ): ResponseBody
}
