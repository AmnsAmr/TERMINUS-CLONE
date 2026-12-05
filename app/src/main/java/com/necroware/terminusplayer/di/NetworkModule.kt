package com.necroware.terminusplayer.di

import com.necroware.terminusplayer.BuildConfig
import com.necroware.terminusplayer.data.api.metadata.AcoustIdApiService
import com.necroware.terminusplayer.data.api.metadata.CoverArtArchiveApiService
import com.necroware.terminusplayer.data.api.metadata.MusicBrainzApiService
import com.necroware.terminusplayer.data.api.subsonic.SubsonicApiService
import com.necroware.terminusplayer.data.api.lyrics.BetterLyricsApiService
import com.necroware.terminusplayer.data.api.lyrics.LrclibApiService
import com.necroware.terminusplayer.data.api.lyrics.LyricsPlusApiService
import com.necroware.terminusplayer.data.repository.lyrics.BetterLyricsProvider
import com.necroware.terminusplayer.data.repository.lyrics.LyricsPlusLyricsProvider
import com.necroware.terminusplayer.data.repository.lyrics.RemoteLyricsProvider
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.provider.buildSubsonicToken
import com.necroware.terminusplayer.data.provider.newSubsonicSalt
import com.necroware.terminusplayer.data.provider.parseNavidromeBaseUrl
import com.squareup.moshi.Moshi
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideMoshi(): Moshi {
        return Moshi.Builder().build()
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(prefsRepo: UserPreferencesRepository): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(java.time.Duration.ofSeconds(15))
            .readTimeout(java.time.Duration.ofSeconds(30))
            .writeTimeout(java.time.Duration.ofSeconds(30))
            .addInterceptor { chain ->
                val request = chain.request()
                if (request.url.host != "terminus.invalid") {
                    return@addInterceptor chain.proceed(request)
                }
                val config = prefsRepo.serverConnectionConfig.value
                if (!config.isLoaded) {
                    throw java.io.IOException("Server configuration is still loading")
                }
                val serverUrl = parseNavidromeBaseUrl(config.serverUrl)
                    ?: throw java.io.IOException("Navidrome server URL is missing or invalid")
                val username = config.username
                val password = config.password
                val finalUrlBuilder = serverUrl.newBuilder()
                    .addEncodedPathSegments(request.url.encodedPath.removePrefix("/"))
                    .encodedQuery(request.url.encodedQuery)
                // Artwork requests carry no Retrofit arguments, so authorize them
                // with Subsonic's salted token instead of putting the password in
                // the URL. API methods already provide their own token parameters.
                if (finalUrlBuilder.build().queryParameter("u") == null && username.isNotBlank() && password.isNotBlank()) {
                    val salt = newSubsonicSalt()
                    finalUrlBuilder.addQueryParameter("u", username)
                        .addQueryParameter("t", buildSubsonicToken(password, salt))
                        .addQueryParameter("s", salt)
                }
                val builder = request.newBuilder().url(finalUrlBuilder.build())
                // Subsonic REST requests are authenticated by their salted token;
                // avoid sending the reusable password in Basic auth as well.
                if (!request.url.encodedPath.startsWith("/rest/") && username.isNotBlank() && password.isNotBlank()) {
                    builder.header("Authorization", okhttp3.Credentials.basic(username, password))
                }
                chain.proceed(builder.build())
            }
            .build()
    }

    @Provides
    @Singleton
    fun provideRetrofit(okHttpClient: OkHttpClient, moshi: Moshi): Retrofit {
        return Retrofit.Builder()
            .baseUrl("https://terminus.invalid/") // Unreachable sentinel; interceptor requires a configured host.
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
    }

    @Provides
    @Singleton
    fun provideSubsonicApiService(retrofit: Retrofit): SubsonicApiService {
        return retrofit.create(SubsonicApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideNavidromeNativeApiService(retrofit: Retrofit): com.necroware.terminusplayer.data.api.custom.NavidromeNativeApiService {
        return retrofit.create(com.necroware.terminusplayer.data.api.custom.NavidromeNativeApiService::class.java)
    }

    private fun buildLyricsOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(java.time.Duration.ofSeconds(4))
        .readTimeout(java.time.Duration.ofSeconds(6))
        .callTimeout(java.time.Duration.ofSeconds(8))
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("User-Agent", "Terminus/${BuildConfig.VERSION_NAME} (Android)")
                    .build()
            )
        }
        .build()

    @Provides
    @Singleton
    fun provideLrclibApiService(moshi: Moshi): LrclibApiService {
        val retrofit = Retrofit.Builder()
            .baseUrl("https://lrclib.net/")
            .client(buildLyricsOkHttpClient())
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
        return retrofit.create(LrclibApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideLyricsPlusApiService(moshi: Moshi): LyricsPlusApiService {
        val retrofit = Retrofit.Builder()
            .baseUrl("https://lyricsplus.binimum.org/")
            .client(buildLyricsOkHttpClient())
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
        return retrofit.create(LyricsPlusApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideBetterLyricsApiService(moshi: Moshi): BetterLyricsApiService {
        val retrofit = Retrofit.Builder()
            .baseUrl("https://lyrics-api.boidu.dev/")
            .client(buildLyricsOkHttpClient())
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
        return retrofit.create(BetterLyricsApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideWordLyricsProviders(
        lyricsPlus: LyricsPlusLyricsProvider,
        betterLyrics: BetterLyricsProvider
    ): List<RemoteLyricsProvider> = listOf(lyricsPlus, betterLyrics)

    @Provides
    @Singleton
    fun provideMusicBrainzApiService(moshi: Moshi): MusicBrainzApiService {
        val client = OkHttpClient.Builder()
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .readTimeout(java.time.Duration.ofSeconds(15))
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", "Terminus/${BuildConfig.VERSION_NAME} (Android; com.necroware.terminusplayer)")
                        .header("Accept", "application/json")
                        .build()
                )
            }
            .build()
        return Retrofit.Builder()
            .baseUrl("https://musicbrainz.org/ws/2/")
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(MusicBrainzApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideCoverArtArchiveApiService(moshi: Moshi): CoverArtArchiveApiService {
        val client = OkHttpClient.Builder()
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .readTimeout(java.time.Duration.ofSeconds(15))
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", "Terminus/${BuildConfig.VERSION_NAME} (Android; com.necroware.terminusplayer)")
                        .header("Accept", "application/json")
                        .build()
                )
            }
            .build()
        return Retrofit.Builder()
            .baseUrl("https://coverartarchive.org/")
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(CoverArtArchiveApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideAcoustIdApiService(moshi: Moshi): AcoustIdApiService {
        val client = OkHttpClient.Builder()
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .readTimeout(java.time.Duration.ofSeconds(15))
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", "Terminus/${BuildConfig.VERSION_NAME} (Android; com.necroware.terminusplayer)")
                        .build()
                )
            }
            .build()
        return Retrofit.Builder()
            .baseUrl("https://api.acoustid.org/v2/")
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(AcoustIdApiService::class.java)
    }
}
