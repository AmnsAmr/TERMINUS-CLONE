package com.necroware.terminusplayer.data.provider

import com.necroware.terminusplayer.data.api.subsonic.SubsonicApiService
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.api.subsonic.model.SongItem
import com.necroware.terminusplayer.data.model.normalizeGenreKey
import com.necroware.terminusplayer.data.model.parseGenreTags
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.model.SyncedLyrics
import com.necroware.terminusplayer.data.model.parseEnhancedLineText
import com.necroware.terminusplayer.data.model.parseLyricsText
import com.necroware.terminusplayer.data.model.pickBestLyrics
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject
import javax.inject.Singleton
import java.io.IOException
import android.os.SystemClock
import okhttp3.OkHttpClient
import com.squareup.moshi.Moshi
import com.necroware.terminusplayer.data.model.ServerConnectionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class NavidromeProvider internal constructor(
    private val apiService: SubsonicApiService,
    private val prefsRepo: UserPreferencesRepository,
    private val okHttpClient: OkHttpClient,
    private val moshi: Moshi,
    private val syncPageSize: Int
) : MediaProvider {

    @Inject
    constructor(
        apiService: SubsonicApiService,
        prefsRepo: UserPreferencesRepository,
        okHttpClient: OkHttpClient,
        moshi: Moshi
    ) : this(apiService, prefsRepo, okHttpClient, moshi, DEFAULT_SYNC_PAGE_SIZE)

    override val providerId: String = "navidrome"

    override suspend fun syncLibrary(): List<SongEntity> {
        val prefs = prefsRepo.preferences.first()
        val serverUrl = prefs.serverUrl
        val username = prefs.username
        val password = prefs.password

        if (serverUrl.isBlank() && username.isBlank() && password.isBlank()) {
            return emptyList()
        }

        if (username.isBlank() || password.isBlank() || parseNavidromeBaseUrl(serverUrl) == null) {
            throw ProviderSyncException("Navidrome server settings are incomplete or invalid", retryable = false)
        }

        val effectivePageSize = syncPageSize.coerceAtLeast(1)
        val syncTimestamp = System.currentTimeMillis()
        val songsById = LinkedHashMap<String, SongEntity>()
        var offset = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val salt = newSubsonicSalt()
            val token = buildSubsonicToken(password, salt)

            val response = try {
                apiService.search(
                    query = "",
                    songCount = effectivePageSize,
                    songOffset = offset,
                    user = username,
                    token = token,
                    salt = salt
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: retrofit2.HttpException) {
                throw ProviderSyncException(
                    "Navidrome request failed with HTTP ${e.code()}",
                    retryable = e.code() != 401 && e.code() != 403
                )
            }

            if (response.response.status != "ok") {
                val error = response.response.error
                val permanent = error?.code == 40 || error?.code == 50 || error?.code == 60
                throw ProviderSyncException(
                    "Subsonic API error: ${error?.message ?: "unknown error"}",
                    retryable = !permanent
                )
            }

            val page = response.response.searchResult3?.song.orEmpty()
            if (page.isEmpty()) break

            var newOnPage = 0
            for (song in page) {
                if (song.id !in songsById) {
                    newOnPage++
                }
                songsById[song.id] = SongEntity(
                    remoteId = song.id,
                    providerId = providerId,
                    title = song.title,
                    artist = song.artist ?: "Unknown Artist",
                    album = song.album ?: "Unknown Album",
                    albumId = song.albumId ?: "",
                    duration = (song.duration?.toLong() ?: 0L) * 1000L,
                    uriString = "terminus://${song.id}",
                    trackNumber = song.track ?: 0,
                    year = song.year ?: 0,
                    genre = song.genreTags(),
                    folderPath = song.path ?: "",
                    sizeBytes = song.size ?: 0L,
                    dateAdded = syncTimestamp
                )
            }

            if (page.size < effectivePageSize || newOnPage == 0) {
                break
            }
            offset += page.size
        }

        return songsById.values.toList()
    }

    override suspend fun resolveStreamUrl(remoteId: String): String {
        return resolveStreamUrls(listOf(remoteId)).values.first()
    }

    override suspend fun resolveStreamUrls(remoteIds: List<String>): Map<String, String> {
        if (remoteIds.isEmpty()) return emptyMap()
        val config = prefsRepo.serverConnectionConfig.value.takeIf { it.isLoaded }
            ?: prefsRepo.awaitServerConnectionConfig()
        val serverUrl = parseNavidromeBaseUrl(config.serverUrl)
            ?: throw IOException("Navidrome server URL is missing or invalid")
        val username = config.username
        val password = config.password
        if (username.isBlank() || password.isBlank()) throw IOException("Navidrome credentials are missing")
        val bitRate = config.maxBitRate
        if (bitRate != null && bitRate !in setOf(64, 128, 320)) {
            throw IOException("Configured stream bitrate is invalid")
        }

        val salt = newSubsonicSalt()
        val token = buildSubsonicToken(password, salt)
        val basePathUrl = serverUrl.newBuilder()
            .addPathSegments("rest/stream")
            .addQueryParameter("u", username)
            .addQueryParameter("t", token)
            .addQueryParameter("s", salt)
            .addQueryParameter("v", "1.16.1")
            .addQueryParameter("c", "Terminus")
            .addQueryParameter("f", "json")
            .apply { bitRate?.let { addQueryParameter("maxBitRate", it.toString()) } }
            .build()

        return remoteIds.associateWith { id ->
            basePathUrl.newBuilder().addQueryParameter("id", id).build().toString()
        }
    }

    override suspend fun scrobble(remoteId: String) {
        val prefs = prefsRepo.preferences.first()
        val username = prefs.username
        val password = prefs.password

        if (username.isBlank() || password.isBlank()) return

        val salt = newSubsonicSalt()
        val token = buildSubsonicToken(password, salt)

        apiService.scrobble(
            id = remoteId,
            time = System.currentTimeMillis(),
            submission = true,
            user = username,
            token = token,
            salt = salt
        )
    }

    override suspend fun toggleLike(remoteId: String, isLiked: Boolean) {
        val prefs = prefsRepo.preferences.first()
        val username = prefs.username
        val password = prefs.password

        if (username.isBlank() || password.isBlank()) {
            throw IOException("Navidrome credentials are missing; like change remains queued")
        }

        val salt = newSubsonicSalt()
        val token = buildSubsonicToken(password, salt)

        val response = if (isLiked) {
            apiService.star(id = remoteId, user = username, token = token, salt = salt)
        } else {
            apiService.unstar(id = remoteId, user = username, token = token, salt = salt)
        }
        if (response.response.status != "ok") {
            throw IOException(response.response.error?.message ?: "Navidrome rejected the like change")
        }
    }

    override suspend fun getLyrics(remoteId: String): SyncedLyrics? {
        val prefs = prefsRepo.preferences.first()
        val username = prefs.username
        val password = prefs.password

        if (username.isBlank() || password.isBlank()) return null

        val salt = newSubsonicSalt()
        val token = buildSubsonicToken(password, salt)

        return try {
            val response = apiService.getLyricsBySongId(
                id = remoteId,
                user = username,
                token = token,
                salt = salt
            )
            val data = response.response
            if (data.status != "ok") return null
            
            // Navidrome might return lyricsList as an array of structuredLyrics objects directly, 
            // or as a Map containing a "structuredLyrics" key depending on the version/spec.
            val structuredLyricsList = when (val listObj = data.lyricsList) {
                is List<*> -> listObj // Navidrome direct array
                is Map<*, *> -> listObj["structuredLyrics"] as? List<*> // Standard OpenSubsonic Map
                else -> null
            }

            val structuredCandidates = structuredLyricsList
                ?.filterIsInstance<Map<*, *>>()
                ?.mapNotNull { block ->
                    val syncedFlag = block["synced"] as? Boolean
                    val rawLines = (block["line"] as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return@mapNotNull null
                    val mappedLines = rawLines.mapNotNull { lineMap ->
                        val text = lineMap["value"] as? String ?: return@mapNotNull null
                        val startMs = (lineMap["start"]?.toString()?.toDoubleOrNull()?.toLong() ?: 0L).coerceAtLeast(0L)
                        parseEnhancedLineText(text, startMs)
                    }
                    if (mappedLines.isEmpty()) return@mapNotNull null
                    val isSynchronized = syncedFlag == true || mappedLines.any { it.startMs > 0L || it.words.isNotEmpty() }
                    val orderedLines = if (isSynchronized) mappedLines.sortedBy { it.startMs } else mappedLines
                    SyncedLyrics(lines = orderedLines, isSynchronized = isSynchronized)
                }
                .orEmpty()

            val unstructured = (data.lyrics as? Map<*, *>)?.get("value") as? String
            val unstructuredLyrics = parseLyricsText(unstructured)

            return pickBestLyrics(*(structuredCandidates + unstructuredLyrics).toTypedArray())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun ping(): Long? {
        val prefs = prefsRepo.preferences.first()
        val username = prefs.username
        val password = prefs.password
        if (prefs.serverUrl.isBlank() || username.isBlank() || password.isBlank()) return null
        val salt = newSubsonicSalt()
        val token = buildSubsonicToken(password, salt)
        val start = SystemClock.elapsedRealtime()
        return try {
            val resp = apiService.ping(user = username, token = token, salt = salt)
            if (resp.response.status == "ok") {
                SystemClock.elapsedRealtime() - start
            } else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun testConnection(url: String, user: String, pass: String): ServerConnectionResult = withContext(Dispatchers.IO) {
        if (url.isBlank() || user.isBlank() || pass.isBlank()) {
            return@withContext ServerConnectionResult.Error("Server URL, username, and password are required.")
        }
        val baseUrl = parseNavidromeBaseUrl(url)
            ?: return@withContext ServerConnectionResult.Error("Invalid server URL format (expected http://... or https://...).")

        val salt = newSubsonicSalt()
        val token = buildSubsonicToken(pass, salt)

        val pingUrl = baseUrl.newBuilder()
            .addPathSegments("rest/ping")
            .addQueryParameter("u", user)
            .addQueryParameter("t", token)
            .addQueryParameter("s", salt)
            .addQueryParameter("v", "1.16.1")
            .addQueryParameter("c", "Terminus")
            .addQueryParameter("f", "json")
            .build()

        val request = okhttp3.Request.Builder()
            .url(pingUrl)
            .get()
            .build()

        val start = SystemClock.elapsedRealtime()
        val response = try {
            okHttpClient.newCall(request).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.net.UnknownHostException) {
            return@withContext ServerConnectionResult.Error("DNS resolution failed: Host could not be resolved.")
        } catch (e: java.net.ConnectException) {
            return@withContext ServerConnectionResult.Error("Connection refused: Host is unreachable or port is closed.")
        } catch (e: java.net.SocketTimeoutException) {
            return@withContext ServerConnectionResult.Error("Connection timed out: Server did not respond in time.")
        } catch (e: javax.net.ssl.SSLException) {
            return@withContext ServerConnectionResult.Error("SSL/TLS handshake failed: Verify certificate and protocol.")
        } catch (e: IOException) {
            return@withContext ServerConnectionResult.Error("Network error: ${e.message ?: "Failed to reach server."}")
        } catch (e: Exception) {
            return@withContext ServerConnectionResult.Error("Connection error: ${e.message ?: "Unexpected error."}")
        }

        val latencyMs = SystemClock.elapsedRealtime() - start

        response.use { res ->
            if (res.code == 404) {
                return@withContext ServerConnectionResult.Error("HTTP 404: Endpoint not found. Ensure the URL points to a Subsonic/Navidrome server.")
            }
            if (res.code == 401 || res.code == 403) {
                return@withContext ServerConnectionResult.Error("Authentication failed: HTTP ${res.code} Unauthorized.")
            }
            if (!res.isSuccessful) {
                return@withContext ServerConnectionResult.Error("Server returned HTTP error ${res.code}.")
            }

            val bodyString = res.body?.string()
                ?: return@withContext ServerConnectionResult.Error("Server returned an empty response.")

            val adapter = moshi.adapter(com.necroware.terminusplayer.data.api.subsonic.model.SubsonicResponse::class.java)
            val subsonicResponse = try {
                adapter.fromJson(bodyString)
            } catch (e: Exception) {
                return@withContext ServerConnectionResult.Error("Failed to parse Subsonic response from server.")
            } ?: return@withContext ServerConnectionResult.Error("Invalid response structure from server.")

            val responseData = subsonicResponse.response
            if (responseData.status == "ok") {
                val version = responseData.version.ifBlank { "1.16.1" }
                ServerConnectionResult.Success(latencyMs = latencyMs, version = version)
            } else {
                val errorMsg = responseData.error?.message ?: "Subsonic authentication error (code ${responseData.error?.code ?: "unknown"})"
                ServerConnectionResult.Error("Authentication failed: $errorMsg")
            }
        }
    }

    companion object {
        internal const val DEFAULT_SYNC_PAGE_SIZE = 500
    }
}

private fun SongItem.genreTags(): String {
    val tags = buildList {
        addAll(parseGenreTags(genre))
        fun collect(value: Any?) {
            when (value) {
                is String -> addAll(parseGenreTags(value))
                is List<*> -> value.forEach(::collect)
                is Map<*, *> -> listOf("name", "value", "genre").forEach { key ->
                    value[key]?.let(::collect)
                }
            }
        }
        collect(genres)
    }
    return tags.distinctBy(::normalizeGenreKey).joinToString("; ")
}
