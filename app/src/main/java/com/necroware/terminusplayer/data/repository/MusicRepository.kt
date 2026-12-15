package com.necroware.terminusplayer.data.repository

import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.necroware.terminusplayer.data.database.dao.LikedSongDao
import com.necroware.terminusplayer.data.database.dao.EnrichmentSyncProjection
import com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao
import com.necroware.terminusplayer.data.database.dao.PlayEventDao
import com.necroware.terminusplayer.data.database.dao.PlaylistDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import com.necroware.terminusplayer.data.database.dao.UploadQueueDao
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.repository.enrichment.MetadataFieldValidator
import com.necroware.terminusplayer.sync.MetadataEnrichmentScheduler
import com.necroware.terminusplayer.data.database.TerminusDatabase
import com.necroware.terminusplayer.data.database.entity.LikedSongEntity
import com.necroware.terminusplayer.data.database.entity.PlaylistEntity
import com.necroware.terminusplayer.data.database.entity.PlaylistSongEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import com.necroware.terminusplayer.data.provider.MediaProvider
import com.necroware.terminusplayer.data.provider.ProviderSyncException
import com.necroware.terminusplayer.data.api.subsonic.SubsonicApiService
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.provider.buildSubsonicToken
import com.necroware.terminusplayer.data.provider.newSubsonicSalt
import com.necroware.terminusplayer.data.model.Album
import com.necroware.terminusplayer.data.model.Artist
import com.necroware.terminusplayer.data.model.Playlist
import com.necroware.terminusplayer.data.model.PlaylistAccountInfo
import com.necroware.terminusplayer.data.model.ServerConnectionResult
import com.necroware.terminusplayer.data.model.GenreMix
import com.necroware.terminusplayer.data.model.collapseExplicitlyLinkedSongs
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.data.model.isDisplayableArtworkUri
import com.necroware.terminusplayer.data.model.PlaylistDownloadPlan
import com.necroware.terminusplayer.data.model.planPlaylistSync
import com.necroware.terminusplayer.data.model.requiresPlaylistSyncConflict
import com.necroware.terminusplayer.data.model.resolveTrackPlaybackUri
import com.necroware.terminusplayer.data.model.buildPlaylistDownloadPlan
import com.necroware.terminusplayer.data.model.playlistDownloadLookupKeys
import com.necroware.terminusplayer.data.model.sqliteQueryBatches
import com.necroware.terminusplayer.data.model.offlineTrackKey
import com.necroware.terminusplayer.data.model.resolveOfflineSongMatches
import com.necroware.terminusplayer.data.model.normalizeGenreKey
import com.necroware.terminusplayer.data.model.parseGenreTags
import com.necroware.terminusplayer.util.matchM3uEntryToSong
import com.necroware.terminusplayer.util.normalizeForMatch
import com.necroware.terminusplayer.util.parseM3u
import com.necroware.terminusplayer.util.DownloadFormatUtils
import com.necroware.terminusplayer.util.TransferProgress
import okhttp3.ResponseBody
import com.necroware.terminusplayer.data.model.LyricsCacheIdentity
import com.necroware.terminusplayer.data.model.LyricsSyncQuality
import com.necroware.terminusplayer.data.model.SyncedLyrics
import com.necroware.terminusplayer.data.model.hasDisplayableLines
import com.necroware.terminusplayer.data.model.lyricsCacheIdentity
import com.necroware.terminusplayer.data.model.unambiguousRecordingMatches
import com.necroware.terminusplayer.data.model.sameRecordingByMetadata
import com.necroware.terminusplayer.data.model.toSongEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.room.withTransaction
import javax.inject.Inject
import javax.inject.Singleton
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.necroware.terminusplayer.sync.LikeSyncWorker
import com.necroware.terminusplayer.sync.PlaylistSyncWorker
import androidx.work.Constraints
import androidx.work.NetworkType
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request

private data class ProviderScanResult(
    val providerId: String,
    val songs: List<SongEntity>? = null,
    val error: ProviderSyncException? = null
)

@Singleton
class MusicRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val songDao: SongDao,
    private val likedSongDao: LikedSongDao,
    private val playEventDao: PlayEventDao,
    private val playlistDao: PlaylistDao,
    private val database: TerminusDatabase,
    private val providers: Map<String, @JvmSuppressWildcards MediaProvider>,
    private val subsonicApi: SubsonicApiService,
    private val okHttpClient: OkHttpClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val lrclibLyricsRepository: LrclibLyricsRepository,
    private val embeddedLyricsReader: EmbeddedLyricsReader,
    private val uploadQueueDao: UploadQueueDao,
    private val audioTagWriter: AudioTagWriter,
    private val metadataEnrichmentDao: MetadataEnrichmentDao,
    private val metadataEnrichmentScheduler: MetadataEnrichmentScheduler
) : DownloadTransferRepository, UploadedTrackReconciler {

    enum class AddSongResult { ADDED, ALREADY_PRESENT, LOCAL_ONLY_UNSUPPORTED, NOT_FOUND }

    private val syncMutex = Mutex()
    private val likeSyncMutex = Mutex()
    private val _playlistAccountInfo = MutableStateFlow(PlaylistAccountInfo())
    val playlistAccountInfo = _playlistAccountInfo.asStateFlow()

    data class SyncResult(
        val successfulProviders: Set<String>,
        val failedProviders: Set<String>,
        val retryableFailures: Set<String>
    )

    /** Re-scans all providers and syncs the Room cache. Call on app start and pull-to-refresh. */
    suspend fun syncLibrary(): SyncResult = withContext(Dispatchers.Default) {
        syncMutex.withLock {
        val scans = mutableMapOf<String, List<SongEntity>>()
        val failedProviders = mutableSetOf<String>()
        val retryableFailures = mutableSetOf<String>()
        val scanResults = coroutineScope {
            providers.map { (providerId, provider) ->
                async {
                    try {
                        ProviderScanResult(providerId, songs = provider.syncLibrary())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ProviderSyncException) {
                        ProviderScanResult(providerId, error = e)
                    } catch (e: Exception) {
                        ProviderScanResult(
                            providerId,
                            error = ProviderSyncException(e.message ?: "Provider scan failed", retryable = true)
                        )
                    }
                }
            }.awaitAll()
        }
        scanResults.forEach { (providerId, songs, error) ->
            if (songs != null) {
                scans[providerId] = songs
            } else {
                failedProviders += providerId
                if (error?.retryable != false) retryableFailures += providerId
            }
        }

        val existingSongs = songDao.getAllSongs().associateBy { it.remoteId }
        val retainedFailedProviderSongs = existingSongs.values.filter { it.providerId in failedProviders }
        val allScanned = scans.values.flatten().map { song ->
            song.copy(
                remoteId = namespacedSongId(song.providerId, song.providerRemoteId),
                providerRemoteId = song.providerRemoteId,
                album = song.album.trim()
            )
        } + retainedFailedProviderSongs
        
        val localSongs = allScanned.filter { it.providerId == "local" }.map { local ->
            local.copy(navidromeId = existingSongs[local.remoteId]?.navidromeId ?: local.navidromeId)
        }
        val remoteSongs = allScanned.filter { it.providerId != "local" }

        val matchedRemoteIds = localSongs.mapNotNull { it.navidromeId }.toMutableSet()

        // Link local MediaStore scans that correspond to an exact previously downloaded server track URI.
        val unlinkedLocalsByUri = localSongs.filter { it.navidromeId.isNullOrBlank() && it.uriString.isNotBlank() }
            .groupBy { it.uriString }
        val existingServerByDownloadUri = existingSongs.values
            .filter { it.providerId == "navidrome" && !it.downloadedUri.isNullOrBlank() && it.providerRemoteId !in matchedRemoteIds }
            .groupBy { it.downloadedUri.orEmpty() }
        val downloadUriMatchedServerIds = existingServerByDownloadUri.mapNotNull { (uri, servers) ->
            val locals = unlinkedLocalsByUri[uri].orEmpty()
            if (locals.size == 1 && servers.size == 1) {
                locals.single().remoteId to servers.single().providerRemoteId
            } else null
        }.toMap()
        val remoteByProviderRemoteId = remoteSongs.filter { it.providerId == "navidrome" }
            .associateBy { it.providerRemoteId }

        val afterDownloadUriLocals = localSongs.map { local ->
            val linkedServerId = downloadUriMatchedServerIds[local.remoteId]
            if (linkedServerId != null && linkedServerId !in matchedRemoteIds) {
                matchedRemoteIds += linkedServerId
                val remoteMatch = remoteByProviderRemoteId[linkedServerId]
                val mergedGenres = if (remoteMatch != null) {
                    (parseGenreTags(local.genre) + parseGenreTags(remoteMatch.genre))
                        .distinctBy(::normalizeGenreKey)
                        .joinToString("; ")
                } else local.genre
                local.copy(navidromeId = linkedServerId, genre = mergedGenres)
            } else local
        }

        val newMatches = unambiguousRecordingMatches(
            afterDownloadUriLocals.filter { it.navidromeId.isNullOrBlank() },
            remoteSongs,
            matchedRemoteIds
        )
        val afterMetadataLocals = afterDownloadUriLocals.map { local ->
            if (!local.navidromeId.isNullOrBlank()) return@map local
            val match = newMatches[local.remoteId]
            if (match != null) {
                matchedRemoteIds += match.providerRemoteId
                val mergedGenres = (parseGenreTags(local.genre) + parseGenreTags(match.genre))
                    .distinctBy(::normalizeGenreKey)
                    .joinToString("; ")
                local.copy(navidromeId = match.providerRemoteId, genre = mergedGenres)
            } else {
                local
            }
        }

        val uploadMatches = matchPreviouslyUploadedLocalSongs(
            localSongs = afterMetadataLocals.filter { it.navidromeId.isNullOrBlank() },
            remoteSongs = remoteSongs,
            alreadyMatchedRemoteIds = matchedRemoteIds
        )
        val deduplicatedLocalSongs = afterMetadataLocals.map { local ->
            if (!local.navidromeId.isNullOrBlank()) return@map local
            val match = uploadMatches[local.remoteId]
            if (match != null) {
                matchedRemoteIds += match.providerRemoteId
                val mergedGenres = (parseGenreTags(local.genre) + parseGenreTags(match.genre))
                    .distinctBy(::normalizeGenreKey)
                    .joinToString("; ")
                local.copy(navidromeId = match.providerRemoteId, genre = mergedGenres)
            } else {
                local
            }
        }
        
        val remainingRemoteSongs = remoteSongs.filterNot { it.providerRemoteId in matchedRemoteIds }
        val candidates = deduplicatedLocalSongs + remainingRemoteSongs
        val enrichmentBySongId = metadataEnrichmentDao.getAllSyncProjections()
            .associateBy { it.songId }

        val scanned = candidates.map { song ->
            val existing = existingSongs[song.remoteId]
            val withDownload = song.copy(downloadedUri = existing?.downloadedUri)
            preserveEnrichedAndManualMetadata(withDownload, existing, enrichmentBySongId[song.remoteId])
        }
        
        // Diffing mechanism to prevent unnecessary UI recompositions and avoid duplicate full-table reads.
        val scannedIds = scanned.map { it.remoteId }.toSet()
        val candidateUpserts = scanned.filter { existingSongs[it.remoteId] != it }
        val candidateDeletes = existingSongs.values
            .filter { it.providerId != "jamendo" && it.providerId != "youtube" && it.providerId !in failedProviders && it.remoteId !in scannedIds }
        val removedLocalSongs = candidateDeletes.filter { it.providerId == "local" }
        val changedExistingEnrichedIds = mutableListOf<String>()

        if (candidateUpserts.isNotEmpty() || candidateDeletes.isNotEmpty()) {
            database.withTransaction {
                val currentById = if (candidateUpserts.isNotEmpty()) {
                    sqliteQueryBatches(candidateUpserts.map { it.remoteId })
                        .flatMap { songDao.getByIds(it) }
                        .associateBy { it.remoteId }
                } else {
                    emptyMap()
                }
                val currentToUpsert = candidateUpserts.filter { currentById[it.remoteId] != it }

                currentToUpsert.forEach { updated ->
                    val prior = currentById[updated.remoteId]
                    val enrichment = enrichmentBySongId[updated.remoteId]
                    if (prior != null && enrichment != null &&
                        enrichment.lastMetadataSignature != MetadataFieldValidator.sourceSignature(updated)
                    ) {
                        changedExistingEnrichedIds += updated.remoteId
                    }
                }

                if (currentToUpsert.isNotEmpty()) {
                    currentToUpsert.chunked(900).forEach { songDao.upsertAll(it) }
                }
                if (candidateDeletes.isNotEmpty()) {
                    candidateDeletes.map { it.remoteId }.chunked(900).forEach { songDao.deleteByIds(it) }
                }
                if (changedExistingEnrichedIds.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    sqliteQueryBatches(changedExistingEnrichedIds).forEach { batch ->
                        metadataEnrichmentDao.markSongsPending(batch, now)
                    }
                }
            }
        }

        // A scan omission alone is not proof of deletion: directly re-query each old MediaStore URI.
        // Permission failures, null cursors, and inaccessible files retain their lyric cache.
        removedLocalSongs.forEach { removed ->
            if (embeddedLyricsReader.confirmsPermanentDeletion(removed.uriString)) {
                lrclibLyricsRepository.cleanupConfirmedLocalFile(removed.uriString)
            }
        }
        metadataEnrichmentDao.pruneOrphaned()
        metadataEnrichmentScheduler.scheduleLibrarySweep()

        if ("navidrome" in scans) {
            try {
                promoteMatchedLocalLikes()
                refreshServerLikedSongs()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A favorites request failure must not invalidate a successful library scan.
            }
            try {
                refreshRemotePlaylists()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Playlist refresh failure must not invalidate library scan.
            }
        }

        SyncResult(scans.keys.toSet(), failedProviders, retryableFailures)
        }
    }

    fun observeAllSongs(): Flow<List<Song>> =
        combine(songDao.observeAllSongs(), likedSongDao.observeLikedIds()) { songs, likedIds ->
            val likedSet = likedIds.toHashSet()
            collapseExplicitlyLinkedSongs(songs).map { it.toSong(isLiked = it.remoteId in likedSet) }
        }.flowOn(Dispatchers.Default)

    fun observeSongCount(): Flow<Int> = songDao.observeSongCount()
    fun observeGenreTags(): Flow<List<String>> = songDao.observeGenreTags()
    fun observeLikedSongCount(): Flow<Int> = likedSongDao.observeLikedSongCount()

    fun observeAllArtists(): Flow<List<Artist>> =
        songDao.observeAllArtistsWithSongCount().map { artists ->
            artists.map { Artist(name = it.artist, songCount = it.songCount) }
        }

    fun observeAllAlbums(): Flow<List<Album>> =
        songDao.observeAllSongs().map { songs ->
            // Group by normalized title, NOT raw albumId — MediaStore assigns
            // a distinct albumId per track when per-track artist/feature tags
            // differ, which otherwise splits one real album into many rows.
            songs.groupBy { it.album.trim().lowercase() }
                .map { (_, songsInAlbum) ->
                    val representative = songsInAlbum.first()
                    val representativeArt = songsInAlbum.firstNotNullOfOrNull {
                        it.artworkUri?.takeIf(::isDisplayableArtworkUri)
                    } ?: representative.uriString
                    Album(
                        id = representative.albumId,
                        title = representative.album,
                        artist = representative.artist,
                        songCount = songsInAlbum.size,
                        representativeUriString = representativeArt
                    )
                }
                .sortedBy { it.title.lowercase() }
        }.flowOn(Dispatchers.Default)

    fun observeAllFolders(): Flow<List<String>> = songDao.observeAllFolders()

    /** Removes cached local tracks immediately when a source folder is excluded. */
    suspend fun removeLocalSongsInFolder(folderPath: String) {
        syncMutex.withLock {
            songDao.deleteLocalSongsInFolder(folderPath)
        }
    }

    fun searchSongs(query: String): Flow<List<Song>> =
        songDao.searchSongs(query).map { entities -> entities.map { it.toSong() } }
            .flowOn(Dispatchers.Default)

    data class LikeChange(
        val isLiked: Boolean,
        val syncQueued: Boolean,
        val serverBacked: Boolean
    )

    suspend fun ensureTrackPersisted(song: Song) = withContext(Dispatchers.IO) {
        if (song.providerId != "jamendo" && song.providerId != "youtube") return@withContext
        if (songDao.getById(song.id) == null) {
            songDao.insertSong(song.toSongEntity())
        }
    }

    suspend fun ensureTracksPersisted(songs: List<Song>) = withContext(Dispatchers.IO) {
        val remoteTracks = songs.filter { it.providerId == "jamendo" || it.providerId == "youtube" }
        if (remoteTracks.isEmpty()) return@withContext
        remoteTracks.forEach { song ->
            if (songDao.getById(song.id) == null) {
                songDao.insertSong(song.toSongEntity())
            }
        }
    }

    suspend fun toggleLike(song: Song): LikeChange {
        ensureTrackPersisted(song)
        return toggleLike(song.id)
    }

    suspend fun toggleLike(songId: String): LikeChange {
        val song = songDao.getById(songId)
        if (song == null) return LikeChange(isLiked = false, syncQueued = false, serverBacked = false)
        val now = System.currentTimeMillis()
        val remoteId = when {
            song.providerId == "navidrome" -> song.providerRemoteId
            !song.navidromeId.isNullOrBlank() -> song.navidromeId
            else -> null
        }
        val (newLikedState, shouldQueueSync) = database.withTransaction {
            val previous = likedSongDao.getLike(songId)
            val newLikedState = !(previous?.isLiked ?: false)
            // The version is a persisted operation generation. Millisecond timestamps can
            // collide on rapid toggles, allowing a stale network acknowledgement to win.
            val updatedAt = maxOf(now, (previous?.updatedAt ?: 0L) + 1L)
            if (remoteId == null) {
                if (newLikedState) {
                    likedSongDao.like(LikedSongEntity(songId, updatedAt, ownership = LikedSongEntity.OWNERSHIP_LOCAL, updatedAt = updatedAt))
                } else {
                    likedSongDao.unlike(songId)
                }
                newLikedState to false
            } else {
                likedSongDao.like(
                    LikedSongEntity(
                        songId = songId,
                        likedAt = if (newLikedState) updatedAt else previous?.likedAt ?: updatedAt,
                        isLiked = newLikedState,
                        ownership = LikedSongEntity.OWNERSHIP_SERVER,
                        remoteSongId = remoteId,
                        syncPending = true,
                        updatedAt = updatedAt
                    )
                )
                newLikedState to true
            }
        }
        if (!shouldQueueSync) {
            return LikeChange(isLiked = newLikedState, syncQueued = false, serverBacked = false)
        }

        // Try the REST operation now so a connected user's like is reflected on
        // Navidrome immediately. The Room intent is already durable; if this
        // request fails, WorkManager keeps retrying it in the background.
        return try {
            syncPendingLike(songId)
            LikeChange(isLiked = newLikedState, syncQueued = false, serverBacked = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            enqueueLikeSync(songId)
            LikeChange(isLiked = newLikedState, syncQueued = true, serverBacked = true)
        }
    }

    private fun enqueueLikeSync(songId: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<LikeSyncWorker>()
            .setInputData(workDataOf(LikeSyncWorker.KEY_SONG_ID to songId))
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "like-sync:$songId",
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    /** Requeues durable favorite intents after startup if the app died before work was persisted. */
    suspend fun resumePendingLikeSyncs() = withContext(Dispatchers.IO) {
        likedSongDao.getPendingLikes().forEach { pending ->
            enqueueLikeSyncIfAbsent(pending.songId)
        }
    }

    private fun enqueueLikeSyncIfAbsent(songId: String) {
        val request = OneTimeWorkRequestBuilder<LikeSyncWorker>()
            .setInputData(workDataOf(LikeSyncWorker.KEY_SONG_ID to songId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "like-sync:$songId",
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    suspend fun syncLike(providerId: String, providerRemoteId: String, isLiked: Boolean) {
        val provider = providers[providerId] ?: throw IOException("Music provider '$providerId' is unavailable")
        provider.toggleLike(providerRemoteId, isLiked)
    }

    suspend fun syncPendingLike(songId: String) = likeSyncMutex.withLock {
        val pending = likedSongDao.getLike(songId) ?: return
        if (!pending.syncPending) return
        val remoteId = pending.remoteSongId ?: throw IOException("Pending Navidrome favorite has no server song ID")
        syncLike("navidrome", remoteId, pending.isLiked)
        if (pending.isLiked) likedSongDao.markLikeSynced(songId, pending.updatedAt)
        else likedSongDao.deleteSyncedUnlike(songId, pending.updatedAt)
    }

    private suspend fun promoteMatchedLocalLikes() {
        val localLikes = likedSongDao.getLocalLikedRows()
        if (localLikes.isEmpty()) return
        val songs = localLikes.map { it.songId }.chunked(800).flatMap { songDao.getByIds(it) }
            .filter { it.providerId == "local" && !it.navidromeId.isNullOrBlank() }
        songs.forEach { song ->
            val remoteId = song.navidromeId ?: return@forEach
            val changedAt = System.currentTimeMillis()
            likedSongDao.promoteLocalLike(song.remoteId, remoteId, changedAt)
            enqueueLikeSync(song.remoteId)
        }
    }

    /** Used by the Now Playing like-button to reflect the current track's liked state. */
    fun observeLikedIds(): Flow<List<String>> = likedSongDao.observeLikedIds()

    /** Imports Navidrome's starred songs while keeping likes on local-only tracks intact. */
    suspend fun refreshServerLikedSongs() = withContext(Dispatchers.IO) {
        val (user, token, salt) = subsonicCredentials()
        val response = subsonicApi.getStarred2(user, token, salt)
        if (response.response.status != "ok") {
            throw IOException(response.response.error?.message ?: "Could not load Navidrome favorites")
        }
        val starredSongs = response.response.starred2?.songs.orEmpty()
        val serverIds = starredSongs.map { it.id }.distinct()
        val existingSongs = serverIds.chunked(400).flatMap { songDao.getByNavidromeIds(it) }
        val serverSongsById = existingSongs.filter { it.providerId == "navidrome" }.associateBy { it.providerRemoteId }
        val localSongsByServerId = existingSongs
            .filter { it.providerId == "local" && !it.navidromeId.isNullOrBlank() }
            .groupBy { it.navidromeId.orEmpty() }
        val missingSongs = starredSongs.distinctBy { it.id }
            .filter { serverSongsById[it.id] == null && localSongsByServerId[it.id].orEmpty().size != 1 }
            .map { song ->
            SongEntity(
                remoteId = namespacedSongId("navidrome", song.id),
                providerId = "navidrome",
                providerRemoteId = song.id,
                title = song.title,
                artist = song.artist?.takeIf { it.isNotBlank() } ?: "Unknown Artist",
                album = song.album?.takeIf { it.isNotBlank() } ?: "Unknown Album",
                albumId = song.albumId.orEmpty(),
                duration = (song.duration?.toLong() ?: 0L) * 1000L,
                uriString = "terminus://${song.id}",
                dateAdded = System.currentTimeMillis(),
                trackNumber = song.track ?: 0,
                year = song.year ?: 0,
                folderPath = song.path.orEmpty(),
                sizeBytes = song.size ?: 0L
            )
        }
        val likedSongs = serverIds.mapNotNull { id ->
            val songId = serverSongsById[id]?.remoteId
                ?: localSongsByServerId[id].orEmpty().singleOrNull()?.remoteId
                ?: namespacedSongId("navidrome", id).takeIf { missingSongs.any { song -> song.remoteId == it } }
            songId?.let { it to id }
        }
        database.withTransaction {
            missingSongs.chunked(400).forEach { songDao.upsertAll(it) }
            likedSongDao.clearServerManagedLikes()
            val syncedAt = System.currentTimeMillis()
            likedSongs.forEach { (songId, serverId) ->
                likedSongDao.applyServerSnapshotLike(songId, serverId, syncedAt, syncedAt)
            }
            if (likedSongs.isNotEmpty()) likedSongDao.insertSyncedLikes(
                likedSongs.map { (songId, serverId) ->
                    LikedSongEntity(
                        songId = songId,
                        likedAt = syncedAt,
                        ownership = LikedSongEntity.OWNERSHIP_SERVER,
                        remoteSongId = serverId,
                        updatedAt = syncedAt
                    )
                }
            )
        }
    }

    /**
     * Media3's MediaController doesn't preserve a MediaItem's local content
     * URI across the session boundary (MediaItem.LocalConfiguration is
     * intentionally dropped during Bundle serialization), so Now Playing
     * resolves the current track's real file URI via this lookup instead
     * of trying to read it back off the controller.
     */
    suspend fun getSongUri(songId: String, timeOffsetMs: Long? = null): String? {
        val song = songDao.getById(songId) ?: return null
        return try {
            val uri = resolveSongUri(song) ?: return null
            if (song.providerId == "navidrome" && timeOffsetMs != null && timeOffsetMs > 0L) {
                Uri.parse(uri).buildUpon()
                    .appendQueryParameter("timeOffset", (timeOffsetMs / 1000L).toString())
                    .build()
                    .toString()
            } else {
                uri
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    suspend fun getSongUris(songIds: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        if (songIds.isEmpty()) return@withContext emptyMap()
        val songsById = songIds.distinct().chunked(800)
            .flatMap { songDao.getByIds(it) }
            .associateBy { it.remoteId }

        val downloadedUris = mutableMapOf<String, String>()
        val readableLocalUris = mutableMapOf<String, String>()
        val serverIdsBySong = mutableMapOf<String, String>()
        val youtubeIdsBySong = mutableMapOf<String, String>()
        songsById.values.forEach { song ->
            val downloaded = song.downloadedUri?.let(Uri::parse)?.takeIf(::isReadableDownload)
            if (downloaded != null) {
                downloadedUris[song.remoteId] = downloaded.toString()
                return@forEach
            }
            if (song.downloadedUri != null) songDao.setDownloadedUri(song.remoteId, null)
            if (song.providerId == "local" && isReadableUri(song.uriString)) {
                readableLocalUris[song.remoteId] = song.uriString
                return@forEach
            }
            if (song.providerId == "youtube") {
                youtubeIdsBySong[song.remoteId] = song.providerRemoteId
                return@forEach
            }
            if (song.providerId == "jamendo") {
                return@forEach
            }
            val serverId = when {
                song.providerId == "navidrome" -> song.providerRemoteId
                !song.navidromeId.isNullOrBlank() -> song.navidromeId
                else -> null
            }
            if (serverId != null) serverIdsBySong[song.remoteId] = serverId
        }
        val serverUrls = try {
            providers["navidrome"]?.resolveStreamUrls(serverIdsBySong.values.distinct()) ?: emptyMap()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }
        val youtubeUrls = try {
            providers["youtube"]?.resolveStreamUrls(youtubeIdsBySong.values.distinct()) ?: emptyMap()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }
        buildMap {
            songsById.values.forEach { song ->
                val serverStreamUri = when (song.providerId) {
                    "youtube" -> youtubeIdsBySong[song.remoteId]?.let(youtubeUrls::get) ?: song.uriString
                    "jamendo" -> song.uriString
                    else -> serverIdsBySong[song.remoteId]?.let(serverUrls::get)
                }
                val uri = resolveTrackPlaybackUri(
                    downloadedUri = downloadedUris[song.remoteId],
                    downloadedAvailable = downloadedUris.containsKey(song.remoteId),
                    providerId = song.providerId,
                    localUri = song.uriString,
                    localAvailable = readableLocalUris.containsKey(song.remoteId),
                    serverStreamUri = serverStreamUri
                )
                if (uri != null) put(song.remoteId, uri)
            }
        }
    }

    /** Resolves an already-loaded playback queue without re-reading every song from Room. */
    suspend fun resolvePlaybackUris(songs: List<Song>): Map<String, String> = withContext(Dispatchers.IO) {
        val serverIdsBySong = mutableMapOf<String, String>()
        val youtubeIdsBySong = mutableMapOf<String, String>()
        val downloadedUris = mutableMapOf<String, String>()

        songs.distinctBy { it.id }.forEach { song ->
            val downloaded = song.downloadedUri?.let(Uri::parse)?.takeIf(::isReadableDownload)
            if (downloaded != null) {
                downloadedUris[song.id] = downloaded.toString()
                return@forEach
            }
            if (song.downloadedUri != null) songDao.setDownloadedUri(song.id, null)

            // Local library URIs are already present on the Song. Avoid opening every
            // local file before starting a queue; Media3 will report a missing file
            // for the active item without delaying playback of the selected track.
            if (song.providerId == "local") return@forEach

            if (song.providerId == "youtube") {
                youtubeIdsBySong[song.id] = song.providerRemoteId
                return@forEach
            }

            if (song.providerId == "jamendo") {
                return@forEach
            }

            serverIdsBySong[song.id] = song.providerRemoteId
        }

        val serverUrls = try {
            providers["navidrome"]?.resolveStreamUrls(serverIdsBySong.values.distinct()) ?: emptyMap()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }

        val youtubeUrls = try {
            providers["youtube"]?.resolveStreamUrls(youtubeIdsBySong.values.distinct()) ?: emptyMap()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }

        buildMap {
            downloadedUris.forEach { (songId, uri) -> put(songId, uri) }
            serverIdsBySong.forEach { (songId, remoteId) ->
                serverUrls[remoteId]?.let { put(songId, it) }
            }
            youtubeIdsBySong.forEach { (songId, remoteId) ->
                val streamUrl = youtubeUrls[remoteId] ?: songs.find { it.id == songId }?.uriString
                if (!streamUrl.isNullOrBlank()) {
                    put(songId, streamUrl)
                }
            }
        }
    }

    private suspend fun resolveSongUri(song: SongEntity): String? {
        val downloaded = song.downloadedUri?.let(Uri::parse)?.takeIf(::isReadableDownload)?.toString()
        if (downloaded != null) {
            return resolveTrackPlaybackUri(downloaded, true, song.providerId, song.uriString, false, null)
        }
        if (song.downloadedUri != null) songDao.setDownloadedUri(song.remoteId, null)
        val localAvailable = song.providerId == "local" && isReadableUri(song.uriString)
        if (localAvailable) {
            return resolveTrackPlaybackUri(null, false, song.providerId, song.uriString, true, null)
        }
        val stream = when {
            song.providerId == "navidrome" -> providers["navidrome"]?.resolveStreamUrl(song.providerRemoteId)
            song.providerId == "youtube" -> providers["youtube"]?.resolveStreamUrl(song.providerRemoteId) ?: song.uriString
            song.providerId == "jamendo" -> song.uriString
            !song.navidromeId.isNullOrBlank() && !localAvailable -> providers["navidrome"]?.resolveStreamUrl(song.navidromeId)
            else -> null
        }
        return resolveTrackPlaybackUri(
            downloadedUri = null,
            downloadedAvailable = false,
            providerId = song.providerId,
            localUri = song.uriString,
            localAvailable = localAvailable,
            serverStreamUri = stream
        )
    }

    suspend fun getSong(songId: String): Song? {
        val song = songDao.getById(songId) ?: return null
        val isLiked = likedSongDao.isLiked(songId)
        return song.toSong(isLiked = isLiked)
    }

    suspend fun getSongsByIds(songIds: List<String>): Map<String, Song> {
        if (songIds.isEmpty()) return emptyMap()
        val distinctIds = songIds.distinct()
        val entities = sqliteQueryBatches(distinctIds).flatMap { batch -> songDao.getByIds(batch) }
        if (entities.isEmpty()) return emptyMap()
        val likedSet = likedSongDao.observeLikedIds().first().toHashSet()
        return entities.associate { it.remoteId to it.toSong(isLiked = it.remoteId in likedSet) }
    }

    /** Re-scans after a completed upload and links only a unique metadata or uploaded-filename match. */
    override suspend fun reconcileUploadedSong(songId: String): Boolean =
        reconcileUploadedSong(songId, uploadedFileName = null)

    override suspend fun reconcileUploadedSong(songId: String, uploadedFileName: String?): Boolean {
        val localSong = resolveLocalSongForUpload(songId, uploadedFileName) ?: return false
        val localSongId = localSong.remoteId
        if (!localSong.navidromeId.isNullOrBlank()) return true

        val candidateNames = listOfNotNull(
            uploadedFileName?.trim()?.takeIf { it.isNotBlank() },
            localSong.folderPath.substringAfterLast('/').substringAfterLast('\\').takeIf { it.isNotBlank() },
            queryDisplayName(localSong.uriString)
        ).map { it.lowercase(java.util.Locale.ROOT) }.distinct()

        triggerServerScanBestEffort()

        val retryDelaysMs = longArrayOf(0L, 2_000L, 4_000L)
        for (waitMs in retryDelaysMs) {
            if (waitMs > 0L) delay(waitMs)
            val result = syncLibrary()
            if ("navidrome" !in result.successfulProviders) continue

            val refreshedLocal = songDao.getById(localSongId) ?: return false
            if (!refreshedLocal.navidromeId.isNullOrBlank()) {
                promoteMatchedLocalLikes()
                playlistDao.markContainingServerPlaylistsPending(localSongId)
                enqueuePlaylistSync()
                return true
            }

            if (candidateNames.isNotEmpty()) {
                val linked = tryLinkByUploadedFileName(refreshedLocal, candidateNames)
                if (linked) {
                    promoteMatchedLocalLikes()
                    playlistDao.markContainingServerPlaylistsPending(localSongId)
                    enqueuePlaylistSync()
                    return true
                }
            }
        }
        return false
    }

    private suspend fun resolveLocalSongForUpload(songId: String, uploadedFileName: String?): SongEntity? {
        if (!songId.startsWith("upload-file:")) {
            return songDao.getById(songId)?.takeIf { it.providerId == "local" }
        }
        val uriString = uploadQueueDao.getAll().firstOrNull { it.songId == songId }?.uriString
            ?: songId.removePrefix("upload-file:")
        songDao.getByUri(uriString)?.takeIf { it.providerId == "local" }?.let { return it }
        val fileName = (uploadedFileName ?: queryDisplayName(uriString))?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val matches = songDao.getAllSongs().filter {
            it.providerId == "local" && it.navidromeId.isNullOrBlank() &&
                fileNameForSong(it).equals(fileName, ignoreCase = true)
        }
        return matches.singleOrNull()
    }

    private suspend fun triggerServerScanBestEffort() {
        try {
            val config = preferencesRepository.awaitServerConnectionConfig()
            if (config.serverUrl.isBlank() || config.username.isBlank() || config.password.isBlank()) return
            val salt = newSubsonicSalt()
            val token = buildSubsonicToken(config.password, salt)
            subsonicApi.startScan(user = config.username, token = token, salt = salt)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Optional trigger: servers without scan permissions still reconcile on scheduled/auto scans.
        }
    }

    private suspend fun tryLinkByUploadedFileName(local: SongEntity, candidateNamesLower: List<String>): Boolean {
        val allSongs = songDao.getAllSongs()
        val alreadyLinkedRemoteIds = allSongs.asSequence()
            .filter { it.providerId == "local" }
            .mapNotNull { it.navidromeId }
            .toHashSet()
        val matches = allSongs.filter { remote ->
            remote.providerId == "navidrome" &&
                remote.providerRemoteId !in alreadyLinkedRemoteIds &&
                remote.folderPath.substringAfterLast('/').substringAfterLast('\\')
                    .lowercase(java.util.Locale.ROOT) in candidateNamesLower &&
                compatibleUploadDuration(local.duration, remote.duration)
        }
        val match = matches.singleOrNull() ?: return false
        return songDao.linkLocalSongToNavidrome(local.remoteId, match.providerRemoteId) == 1
    }

    private suspend fun matchPreviouslyUploadedLocalSongs(
        localSongs: List<SongEntity>,
        remoteSongs: List<SongEntity>,
        alreadyMatchedRemoteIds: Set<String>
    ): Map<String, SongEntity> {
        if (localSongs.isEmpty() || remoteSongs.isEmpty()) return emptyMap()
        val uploadedRows = try {
            uploadQueueDao.getAll().filter {
                it.transferType == UploadQueueManager.TRANSFER_UPLOAD &&
                    it.state in setOf("SUCCESS", "ALREADY_EXISTS")
            }
        } catch (_: Exception) {
            emptyList()
        }
        if (uploadedRows.isEmpty()) return emptyMap()

        val uploadedSongIds = uploadedRows.map { it.songId }.toHashSet()
        val uploadedUris = uploadedRows.map { it.uriString }.toHashSet()
        val uploadedLocals = localSongs.filter {
            it.remoteId in uploadedSongIds || it.uriString in uploadedUris
        }
        if (uploadedLocals.isEmpty()) return emptyMap()

        val unlinkedNavidrome = remoteSongs.filter {
            it.providerId == "navidrome" && it.providerRemoteId !in alreadyMatchedRemoteIds
        }
        if (unlinkedNavidrome.isEmpty()) return emptyMap()

        val remotesByFileName = unlinkedNavidrome
            .mapNotNull { remote ->
                val name = remote.folderPath.substringAfterLast('/').substringAfterLast('\\')
                    .trim().lowercase(java.util.Locale.ROOT)
                if (name.isBlank()) null else name to remote
            }
            .groupBy({ it.first }, { it.second })

        val candidatesByLocal = uploadedLocals.associate { local ->
            val localNames = listOfNotNull(
                fileNameForSong(local),
                queryDisplayName(local.uriString)
            ).map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotBlank() }.distinct()

            val fileMatches = localNames.flatMap { remotesByFileName[it].orEmpty() }
                .distinctBy { it.providerRemoteId }
                .filter { compatibleUploadDuration(local.duration, it.duration) }

            val matches = if (fileMatches.isNotEmpty()) {
                fileMatches
            } else {
                unlinkedNavidrome.filter { remote -> relaxedUploadedMetadataMatches(local, remote) }
            }
            local.remoteId to matches
        }

        val localCountByRemote = candidatesByLocal.values.flatten().groupingBy { it.providerRemoteId }.eachCount()
        return candidatesByLocal.mapNotNull { (localId, candidates) ->
            candidates.singleOrNull()?.takeIf { localCountByRemote[it.providerRemoteId] == 1 }?.let { localId to it }
        }.toMap()
    }

    private fun fileNameForSong(song: SongEntity): String =
        song.folderPath.substringAfterLast('/').substringAfterLast('\\')

    private fun queryDisplayName(uriString: String): String? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (uri.scheme == "file") return uri.path?.substringAfterLast('/')
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun compatibleUploadDuration(localMs: Long, remoteMs: Long): Boolean {
        if (localMs <= 0L || remoteMs <= 0L) return true
        val toleranceMs = maxOf(3_000L, (maxOf(localMs, remoteMs) * 0.02).toLong())
        return kotlin.math.abs(localMs - remoteMs) <= toleranceMs
    }

    private fun relaxedUploadedMetadataMatches(local: SongEntity, remote: SongEntity): Boolean {
        if (!compatibleUploadDuration(local.duration, remote.duration)) return false
        val localTitle = normalizeLooseTag(local.title)
        val remoteTitle = normalizeLooseTag(remote.title)
        if (localTitle.isBlank() || localTitle != remoteTitle) return false

        val localArtist = normalizeLooseTag(local.artist)
        val remoteArtist = normalizeLooseTag(remote.artist)
        val artistCompatible = localArtist == remoteArtist ||
            AudioTagWriter.isPlaceholderMetadata(local.artist) ||
            AudioTagWriter.isPlaceholderMetadata(remote.artist)
        if (!artistCompatible) return false

        val localAlbum = normalizeLooseTag(local.album)
        val remoteAlbum = normalizeLooseTag(remote.album)
        return localAlbum == remoteAlbum ||
            AudioTagWriter.isPlaceholderMetadata(local.album) ||
            AudioTagWriter.isPlaceholderMetadata(remote.album) ||
            localAlbum.isBlank() ||
            remoteAlbum.isBlank()
    }

    private fun normalizeLooseTag(value: String): String = value.lowercase(java.util.Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    suspend fun getUploadMatchCandidates(localSongId: String): List<Song> = withContext(Dispatchers.Default) {
        val local = songDao.getById(localSongId)?.takeIf {
            it.providerId == "local" && it.navidromeId.isNullOrBlank()
        } ?: return@withContext emptyList()
        val all = songDao.getAllSongs()
        val alreadyLinkedRemoteIds = all.asSequence()
            .filter { it.providerId == "local" }
            .mapNotNull { it.navidromeId }
            .toSet()
        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()
        all.asSequence()
            .filter { it.providerId == "navidrome" && it.providerRemoteId !in alreadyLinkedRemoteIds }
            .filter { sameRecordingByMetadata(local, it) }
            .map { it.toSong(isLiked = it.remoteId in likedIds) }
            .toList()
    }

    /** Applies a mapping only after an explicit user choice and a fresh uniqueness check. */
    suspend fun linkUploadedLocalSong(localSongId: String, serverSongId: String) {
        val local = songDao.getById(localSongId)
            ?: throw IOException("Local track no longer exists")
        if (local.providerId != "local") throw IOException("Only local tracks can be linked this way")
        val remote = songDao.getById(serverSongId)
            ?.takeIf { it.providerId == "navidrome" }
            ?: throw IOException("Selected Navidrome track is no longer in the library")
        if (getUploadMatchCandidates(localSongId).none { it.id == remote.remoteId }) {
            throw IOException("This match is no longer available or is already linked")
        }
        if (songDao.linkLocalSongToNavidrome(localSongId, remote.providerRemoteId) != 1) {
            throw IOException("This Navidrome track has already been linked to another local file")
        }
        promoteMatchedLocalLikes()
        playlistDao.markContainingServerPlaylistsPending(localSongId)
        enqueuePlaylistSync()
    }

    suspend fun getSongByUri(uri: String): Song? {
        val song = songDao.getByUri(uri) ?: return null
        return song.toSong(isLiked = likedSongDao.isLiked(song.remoteId))
    }

    override suspend fun downloadSong(
        songId: String,
        force: Boolean,
        onProgress: ((TransferProgress) -> Unit)?
    ): String = downloadSong(songId, force, null, onProgress)

    override suspend fun downloadSong(
        songId: String,
        force: Boolean,
        maxBitRate: Int?,
        onProgress: ((TransferProgress) -> Unit)?
    ): String = withContext(Dispatchers.IO) {
        val song = songDao.getById(songId) ?: throw PermanentTransferException("Track is no longer in the library")
        try {
            val prefs = preferencesRepository.preferences.first()
            val targetBitRate = maxBitRate
            val previousDownloadedUri = song.downloadedUri

            if (!force) {
                val currentUri = song.downloadedUri?.let(Uri::parse)
                if (currentUri != null && isReadableDownload(currentUri)) {
                    metadataEnrichmentScheduler.scheduleSong(songId)
                    return@withContext currentUri.toString()
                }
                if (song.downloadedUri != null) songDao.setDownloadedUri(songId, null)

                val candidateNames = listOfNotNull(
                    DownloadFormatUtils.buildDownloadFileName(song.title, song.artist, song.folderPath, "mp3"),
                    DownloadFormatUtils.buildDownloadFileName(song.title, song.artist, song.folderPath, "flac"),
                    DownloadFormatUtils.buildDownloadFileName(song.title, song.artist, song.folderPath, "m4a"),
                    DownloadFormatUtils.buildDownloadFileName(song.title, song.artist, song.folderPath, "webm"),
                    DownloadFormatUtils.buildDownloadFileName(song.title, song.artist, song.folderPath, "opus"),
                    downloadFileName(song, targetBitRate),
                    downloadFileName(song)
                ).distinct()

                for (candName in candidateNames) {
                    val existing = findExistingDownload(candName, prefs.downloadFolderUri)
                    if (existing != null) {
                        songDao.setDownloadedUri(songId, existing.toString())
                        metadataEnrichmentScheduler.scheduleSong(songId)
                        return@withContext existing.toString()
                    }
                }
            }

            if (song.providerId == "youtube") {
                val ytProvider = providers["youtube"]
                var streamUrl = ytProvider?.resolveDownloadUrl(song.providerRemoteId, targetBitRate)
                    ?: ytProvider?.resolveStreamUrl(song.providerRemoteId)
                    ?: throw PermanentTransferException("Could not resolve YouTube stream URL")
                if (streamUrl.isBlank()) throw IOException("YouTube stream URL is empty")

                var request = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", "Mozilla/5.0")
                    .build()
                var response = okHttpClient.newCall(request).execute()

                // If stream URL expired (403 Forbidden or 410 Gone), refresh format and retry once
                if (!response.isSuccessful && (response.code == 403 || response.code == 410)) {
                    response.close()
                    ytProvider?.invalidateStream(song.providerRemoteId)
                    val refreshedUrl = ytProvider?.resolveDownloadUrl(song.providerRemoteId, targetBitRate)
                        ?: ytProvider?.resolveStreamUrl(song.providerRemoteId)
                    if (!refreshedUrl.isNullOrBlank() && refreshedUrl != streamUrl) {
                        streamUrl = refreshedUrl
                        request = Request.Builder()
                            .url(streamUrl)
                            .header("User-Agent", "Mozilla/5.0")
                            .build()
                        response = okHttpClient.newCall(request).execute()
                    }
                }

                if (!response.isSuccessful) {
                    val code = response.code
                    response.close()
                    val message = "YouTube download failed with HTTP $code"
                    if (code == 404) throw PermanentTransferException(message)
                    if (code == 403) throw PermanentTransferException("YouTube video is restricted or unavailable: $message")
                    throw IOException(message)
                }
                val body = response.body ?: throw IOException("Server returned an empty download")

                val contentType = response.header("Content-Type")
                val contentDisposition = response.header("Content-Disposition")
                val (actualExt, actualMime) = DownloadFormatUtils.resolveFormatFromResponse(
                    contentTypeHeader = contentType,
                    contentDispositionHeader = contentDisposition,
                    fallbackExtension = "m4a"
                )
                val finalName = DownloadFormatUtils.buildDownloadFileName(
                    songTitle = song.title,
                    artist = song.artist,
                    folderPath = song.folderPath,
                    extension = actualExt
                )

                val destination = createDownloadDestination(finalName, actualMime, prefs.downloadFolderUri)
                return@withContext persistDownloadedStream(
                    body = body,
                    destination = destination,
                    song = song,
                    songId = songId,
                    actualExt = actualExt,
                    previousDownloadedUri = previousDownloadedUri,
                    onProgress = onProgress
                )
            }

            val serverTrackId = when {
                song.providerId == "navidrome" -> song.providerRemoteId
                !song.navidromeId.isNullOrBlank() -> song.navidromeId
                else -> throw PermanentTransferException("Only server or YouTube tracks can be downloaded")
            }

            val config = preferencesRepository.awaitServerConnectionConfig()
            if (config.username.isBlank() || config.password.isBlank()) {
                throw PermanentTransferException("Navidrome credentials are missing")
            }
            val salt = newSubsonicSalt()
            val token = buildSubsonicToken(config.password, salt)

            val response: retrofit2.Response<ResponseBody> = if (targetBitRate != null) {
                val streamResp = subsonicApi.stream(
                    id = serverTrackId,
                    user = config.username,
                    token = token,
                    salt = salt,
                    maxBitRate = targetBitRate,
                    targetFormat = "mp3"
                )
                if (streamResp.isSuccessful) {
                    val streamBody = streamResp.body()
                    val contentType = streamResp.headers()["Content-Type"]?.lowercase().orEmpty()
                    if (contentType.contains("json") || contentType.contains("xml")) {
                        val bodyString = streamBody?.string().orEmpty()
                        if (DownloadFormatUtils.isTranscodingFailure(200, bodyString)) {
                            subsonicApi.download(serverTrackId, config.username, token, salt)
                        } else {
                            val msg = "Navidrome streaming error: $bodyString"
                            if (bodyString.contains("40") || bodyString.contains("unauthorized")) {
                                throw PermanentTransferException(msg)
                            }
                            throw IOException(msg)
                        }
                    } else {
                        streamResp
                    }
                } else {
                    val code = streamResp.code()
                    val errorBody = streamResp.errorBody()?.string()
                    if (DownloadFormatUtils.isTranscodingFailure(code, errorBody)) {
                        subsonicApi.download(serverTrackId, config.username, token, salt)
                    } else {
                        val msg = "Navidrome stream failed with HTTP $code: $errorBody"
                        if (code in 400..499) throw PermanentTransferException(msg)
                        throw IOException(msg)
                    }
                }
            } else {
                subsonicApi.download(serverTrackId, config.username, token, salt)
            }

            if (!response.isSuccessful) {
                val code = response.code()
                val err = response.errorBody()?.string()
                val message = "Download failed with HTTP $code: $err"
                if (code in 400..499) throw PermanentTransferException(message)
                throw IOException(message)
            }
            val body = response.body() ?: throw IOException("Server returned an empty download")
            val contentType = response.headers()["Content-Type"]
            val contentDisposition = response.headers()["Content-Disposition"]
            if (contentType?.contains("json", ignoreCase = true) == true) {
                val errBody = body.string()
                throw PermanentTransferException("Server returned an error response: $errBody")
            }

            val fallbackExt = song.folderPath.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "mp3"
            val (actualExt, actualMime) = DownloadFormatUtils.resolveFormatFromResponse(
                contentTypeHeader = contentType,
                contentDispositionHeader = contentDisposition,
                fallbackExtension = fallbackExt
            )
            val finalName = DownloadFormatUtils.buildDownloadFileName(
                songTitle = song.title,
                artist = song.artist,
                folderPath = song.folderPath,
                extension = actualExt
            )

            val destination = createDownloadDestination(finalName, actualMime, prefs.downloadFolderUri)
            return@withContext persistDownloadedStream(
                body = body,
                destination = destination,
                song = song,
                songId = songId,
                actualExt = actualExt,
                previousDownloadedUri = previousDownloadedUri,
                onProgress = onProgress
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw e
        }
    }

    private suspend fun persistDownloadedStream(
        body: ResponseBody,
        destination: DownloadDestination,
        song: SongEntity,
        songId: String,
        actualExt: String,
        previousDownloadedUri: String?,
        onProgress: ((TransferProgress) -> Unit)?
    ): String {
        var tempFile: java.io.File? = null
        try {
            if (audioTagWriter.supportsExtension(actualExt)) {
                tempFile = java.io.File.createTempFile("terminus_dl_", ".$actualExt", context.cacheDir)
            }
            val totalBytes = body.contentLength().takeIf { it >= 0L }
            onProgress?.invoke(TransferProgress(0L, totalBytes, destination.uri.toString()))

            if (tempFile != null) {
                body.use { downloaded ->
                    downloaded.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            copyWithProgress(input, output, totalBytes, onProgress)
                        }
                    }
                }
                audioTagWriter.writeMissingTags(tempFile, song)
                tempFile.inputStream().use { input ->
                    context.contentResolver.openOutputStream(destination.uri, "w")?.use { output ->
                        input.copyTo(output)
                    } ?: throw IOException("Cannot open the selected download folder")
                }
            } else {
                body.use { downloaded ->
                    downloaded.byteStream().use { input ->
                        context.contentResolver.openOutputStream(destination.uri, "w")?.use { output ->
                            copyWithProgress(input, output, totalBytes, onProgress)
                        } ?: throw IOException("Cannot open the selected download folder")
                    }
                }
            }

            destination.publish()
            songDao.setDownloadedUri(songId, destination.uri.toString())
            if (previousDownloadedUri != null && previousDownloadedUri != destination.uri.toString()) {
                cleanupInterruptedDownload(previousDownloadedUri)
            }
            metadataEnrichmentScheduler.scheduleSong(songId)
            return destination.uri.toString()
        } catch (e: CancellationException) {
            destination.delete()
            throw e
        } catch (e: Exception) {
            destination.delete()
            throw e
        } finally {
            tempFile?.delete()
        }
    }

    private fun copyWithProgress(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        totalBytes: Long?,
        onProgress: ((TransferProgress) -> Unit)?
    ) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var bytesTransferred = 0L
        var lastReportedBytes = 0L
        var lastReportedAt = System.currentTimeMillis()
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            bytesTransferred += count
            val now = System.currentTimeMillis()
            if (bytesTransferred - lastReportedBytes >= 256L * 1024L || now - lastReportedAt >= 500L) {
                onProgress?.invoke(TransferProgress(bytesTransferred, totalBytes))
                lastReportedBytes = bytesTransferred
                lastReportedAt = now
            }
        }
        onProgress?.invoke(TransferProgress(bytesTransferred, totalBytes))
    }

    override suspend fun cleanupInterruptedDownload(partialUri: String) = withContext(Dispatchers.IO) {
        val uri = Uri.parse(partialUri)
        if (DocumentsContract.isDocumentUri(context, uri)) {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } else {
            context.contentResolver.delete(uri, null, null)
        }
        Unit
    }

    private data class DownloadDestination(
        val uri: Uri,
        val publish: () -> Unit,
        val delete: () -> Unit
    )

    private suspend fun createDownloadDestination(
        name: String,
        mimeType: String,
        folderUri: String?
    ): DownloadDestination {
        val resolver = context.contentResolver
        if (!folderUri.isNullOrBlank()) {
            try {
                val treeUri = Uri.parse(folderUri)
                val treeDocumentUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri)
                )
                val documentUri = DocumentsContract.createDocument(
                    resolver,
                    treeDocumentUri,
                    mimeType,
                    name
                )
                if (documentUri != null) {
                    return DownloadDestination(
                        uri = documentUri,
                        publish = {},
                        delete = { DocumentsContract.deleteDocument(resolver, documentUri) }
                    )
                }
            } catch (e: SecurityException) {
                runCatching { preferencesRepository.setDownloadFolderUri(null) }
            } catch (e: IllegalArgumentException) {
                runCatching { preferencesRepository.setDownloadFolderUri(null) }
            } catch (_: Exception) {
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Terminus")
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create the download file")
        return DownloadDestination(
            uri = uri,
            publish = {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                    null,
                    null
                )
            },
            delete = { resolver.delete(uri, null, null) }
        )
    }

    private fun isReadableDownload(uri: Uri): Boolean = try {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length != 0L } ?: false
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun findExistingDownload(name: String, folderUri: String?): Uri? {
        return findExistingDownloads(setOf(name), folderUri)[name]
    }

    private fun findExistingDownloads(names: Set<String>, folderUri: String?): Map<String, Uri> {
        if (names.isEmpty()) return emptyMap()
        val resolver = context.contentResolver
        val matches = mutableMapOf<String, Uri>()
        if (!folderUri.isNullOrBlank()) {
            val treeUri = Uri.parse(folderUri)
            val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocumentId)
            resolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (idColumn >= 0 && nameColumn >= 0) {
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameColumn)
                        if (name in names && name !in matches) {
                            val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(idColumn))
                            if (isReadableDownload(documentUri)) matches[name] = documentUri
                        }
                    }
                }
            }
            return matches
        }

        val relativePath = Environment.DIRECTORY_MUSIC + "/Terminus/"
        resolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DISPLAY_NAME),
            "${MediaStore.Audio.Media.RELATIVE_PATH} = ?",
            arrayOf(relativePath),
            null
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
            val sizeColumn = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
            val nameColumn = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                if (idColumn >= 0 && sizeColumn >= 0 && nameColumn >= 0 && cursor.getLong(sizeColumn) > 0L) {
                    val name = cursor.getString(nameColumn)
                    if (name in names) {
                        matches.putIfAbsent(name, ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            cursor.getLong(idColumn)
                        ))
                    }
                }
            }
        }
        return matches
    }

    private fun downloadFileName(song: SongEntity, maxBitRate: Int? = null): String {
        val extension = song.folderPath.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }
        val base = song.folderPath.substringAfterLast('/').substringBeforeLast('.', "")
            .ifBlank { "${song.artist} - ${song.title}" }
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .take(120)
        val ext = when {
            song.providerId == "youtube" -> "m4a"
            maxBitRate != null -> "mp3"
            else -> extension ?: "mp3"
        }
        return "$base.$ext"
    }

    private fun mimeTypeFor(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    suspend fun getLyrics(songId: String): SyncedLyrics? = resolveLyrics(songId, reportCacheErrors = false)

    private suspend fun resolveLyrics(songId: String, reportCacheErrors: Boolean): SyncedLyrics? {
        val song = songDao.getById(songId) ?: return null
        return try {
            val identity = lyricsCacheIdentity(song)
            val prefs = preferencesRepository.preferences.first()
            val fileUri = song.downloadedUri ?: song.uriString.takeIf { song.providerId == "local" }

            var bestLyrics: SyncedLyrics? = null
            var bestPlainFallback: String? = null

            fun consider(candidate: SyncedLyrics?, plainFallback: String? = null) {
                if (!candidate.hasDisplayableLines()) return
                val candidateLyrics = candidate!!
                val currentBest = bestLyrics
                if (currentBest == null || candidateLyrics.syncQuality.rank > currentBest.syncQuality.rank) {
                    bestLyrics = candidateLyrics
                    if (!plainFallback.isNullOrBlank()) {
                        bestPlainFallback = plainFallback
                    }
                }
            }

            if (fileUri != null) {
                val fileLyrics = embeddedLyricsReader.read(fileUri, prefs.downloadFolderUri, reportCacheErrors)
                if (fileLyrics.hasDisplayableLines()) {
                    val savedLocal = saveLyricsSafely(
                        identity = identity,
                        lyrics = fileLyrics!!,
                        plainFallback = null,
                        checkedAtEpochMs = null,
                        reportCacheErrors = reportCacheErrors
                    )
                    consider(savedLocal)
                }
            }

            if (bestLyrics == null) {
                consider(lrclibLyricsRepository.cachedForSong(song, identity))
            }

            if (bestLyrics?.syncQuality == LyricsSyncQuality.WORD_SYNCED) {
                return bestLyrics
            }

            if (!lrclibLyricsRepository.isOnline()) {
                return bestLyrics
            }

            if (bestLyrics != null && !lrclibLyricsRepository.needsWordSyncProbe(identity)) {
                return bestLyrics
            }

            if (bestLyrics == null && lrclibLyricsRepository.hasFreshNegativeMiss(identity)) {
                return null
            }

            val providerId = if (!song.navidromeId.isNullOrBlank()) "navidrome" else song.providerId
            val providerRemoteId = song.navidromeId?.takeIf(String::isNotBlank) ?: song.providerRemoteId
            if (providerId != "local" && (bestLyrics == null || providerId == "navidrome")) {
                val providerLyrics = try {
                    providers[providerId]?.getLyrics(providerRemoteId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                consider(providerLyrics)
                if (bestLyrics?.syncQuality == LyricsSyncQuality.WORD_SYNCED) {
                    return saveLyricsSafely(
                        identity = identity,
                        lyrics = bestLyrics!!,
                        plainFallback = bestPlainFallback,
                        checkedAtEpochMs = System.currentTimeMillis(),
                        reportCacheErrors = reportCacheErrors
                    )
                }
            }

            val wordResult = lrclibLyricsRepository.fetchWordSyncedLyrics(song)
            consider(wordResult?.lyrics, wordResult?.plainFallback)
            if (bestLyrics?.syncQuality == LyricsSyncQuality.WORD_SYNCED) {
                return saveLyricsSafely(
                    identity = identity,
                    lyrics = bestLyrics!!,
                    plainFallback = bestPlainFallback,
                    checkedAtEpochMs = System.currentTimeMillis(),
                    reportCacheErrors = reportCacheErrors
                )
            }

            if (bestLyrics == null || bestLyrics!!.syncQuality.rank < LyricsSyncQuality.WORD_SYNCED.rank) {
                val lrclibResult = lrclibLyricsRepository.lookupLrclib(song)
                consider(lrclibResult?.lyrics, lrclibResult?.plainFallback)
            }

            val checkedAt = System.currentTimeMillis()
            val resolved = bestLyrics
            if (resolved != null && resolved.hasDisplayableLines()) {
                saveLyricsSafely(
                    identity = identity,
                    lyrics = resolved,
                    plainFallback = bestPlainFallback,
                    checkedAtEpochMs = checkedAt,
                    reportCacheErrors = reportCacheErrors
                )
            } else {
                try {
                    lrclibLyricsRepository.recordLookupMiss(identity, checkedAt)
                } catch (e: Exception) {
                    if (reportCacheErrors) throw e
                }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (reportCacheErrors) throw e else null
        }
    }

    private suspend fun saveLyricsSafely(
        identity: LyricsCacheIdentity,
        lyrics: SyncedLyrics,
        plainFallback: String?,
        checkedAtEpochMs: Long?,
        reportCacheErrors: Boolean
    ): SyncedLyrics {
        return try {
            lrclibLyricsRepository.save(identity, lyrics, plainFallback, checkedAtEpochMs)
        } catch (e: Exception) {
            if (reportCacheErrors) throw e
            lyrics
        }
    }

    suspend fun resolveLyricsForEnrichment(songId: String): SyncedLyrics? =
        resolveLyrics(songId, reportCacheErrors = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeLyrics(songId: String): Flow<SyncedLyrics?> =
        songDao.observeById(songId)
            .map { it?.let(::lyricsCacheIdentity) }
            .distinctUntilChanged()
            .flatMapLatest { identity ->
                if (identity == null) {
                    flowOf(null)
                } else {
                    channelFlow {
                        var emittedNonNull = false
                        val fetchJob = launch(Dispatchers.IO) {
                            val resolved = getLyrics(songId)
                            if (resolved != null && !emittedNonNull) {
                                send(resolved)
                            }
                        }
                        lrclibLyricsRepository.observeCached(identity.cacheKey).collect { cached ->
                            if (cached != null) emittedNonNull = true
                            send(cached)
                        }
                        fetchJob.join()
                    }.distinctUntilChanged()
                }
            }

    private fun preserveEnrichedAndManualMetadata(
        scanned: SongEntity,
        existing: SongEntity?,
        enrichment: EnrichmentSyncProjection?
    ): SongEntity {
        if (enrichment == null) return scanned
        val protected = enrichment.manuallyEditedFieldSet()

        val title = when {
            MetadataEnrichmentEntity.FIELD_TITLE in protected && existing != null -> existing.title
            MetadataFieldValidator.isMissingOrInvalidTitle(scanned.title) && !enrichment.enrichedTitle.isNullOrBlank() -> enrichment.enrichedTitle
            else -> scanned.title
        }
        val artist = when {
            MetadataEnrichmentEntity.FIELD_ARTIST in protected && existing != null -> existing.artist
            MetadataFieldValidator.isMissingOrInvalidArtist(scanned.artist) && !enrichment.enrichedArtist.isNullOrBlank() -> enrichment.enrichedArtist
            else -> scanned.artist
        }
        val album = when {
            MetadataEnrichmentEntity.FIELD_ALBUM in protected && existing != null -> existing.album
            MetadataFieldValidator.isMissingOrInvalidAlbum(scanned.album) && !enrichment.enrichedAlbum.isNullOrBlank() -> enrichment.enrichedAlbum
            else -> scanned.album
        }
        val year = when {
            MetadataEnrichmentEntity.FIELD_YEAR in protected && existing != null -> existing.year
            MetadataFieldValidator.isMissingOrInvalidYear(scanned.year) && enrichment.enrichedYear != null && enrichment.enrichedYear > 0 -> enrichment.enrichedYear
            else -> scanned.year
        }
        val artworkUri = when {
            MetadataEnrichmentEntity.FIELD_ARTWORK in protected && existing != null -> existing.artworkUri
            scanned.artworkUri.isNullOrBlank() && !enrichment.enrichedArtworkUrl.isNullOrBlank() -> enrichment.enrichedArtworkUrl
            else -> scanned.artworkUri
        }
        return scanned.copy(
            title = title,
            artist = artist,
            album = album,
            year = year,
            artworkUri = artworkUri
        )
    }

    suspend fun scrobble(songId: String) {
        val song = songDao.getById(songId) ?: return
        try {
            if (song.navidromeId != null) {
                providers["navidrome"]?.scrobble(song.navidromeId)
            } else {
                providers[song.providerId]?.scrobble(song.providerRemoteId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Ignore scrobble failures
        }
    }

    suspend fun getSongsForAlbum(albumTitle: String): List<Song> = withContext(Dispatchers.Default) {
        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()
        songDao.observeSongsByAlbumTitle(albumTitle).first().map { it.toSong(isLiked = it.remoteId in likedIds) }
    }

    fun observeSongsForAlbum(albumTitle: String): Flow<List<Song>> =
        combine(songDao.observeSongsByAlbumTitle(albumTitle), likedSongDao.observeLikedIds()) { songs, likedIds ->
            val likedSet = likedIds.toHashSet()
            collapseExplicitlyLinkedSongs(songs).map { it.toSong(isLiked = it.remoteId in likedSet) }
        }.flowOn(Dispatchers.Default)

    fun observeSong(songId: String): Flow<Song?> =
        combine(songDao.observeById(songId), likedSongDao.observeLikedIds()) { song, likedIds ->
            song?.toSong(isLiked = song.remoteId in likedIds.toHashSet())
        }.flowOn(Dispatchers.Default)

    fun observeSongsByIds(songIds: List<String>): Flow<Map<String, Song>> {
        val distinctIds = songIds.filter { it.isNotBlank() }.distinct()
        if (distinctIds.isEmpty()) return flowOf(emptyMap())
        val baseFlow: Flow<List<SongEntity>> = if (distinctIds.size <= 900) {
            songDao.observeByIds(distinctIds)
        } else {
            val wanted = distinctIds.toHashSet()
            songDao.observeAllSongs().map { all -> all.filter { it.remoteId in wanted } }
        }
        return combine(baseFlow, likedSongDao.observeLikedIds()) { entities, likedIds ->
            val likedSet = likedIds.toHashSet()
            entities.associate { it.remoteId to it.toSong(isLiked = it.remoteId in likedSet) }
        }.flowOn(Dispatchers.Default)
    }

    fun observeSongsForArtist(artist: String): Flow<List<Song>> =
        combine(songDao.observeSongsByArtist(artist), likedSongDao.observeLikedIds()) { songs, likedIds ->
            val likedSet = likedIds.toHashSet()
            collapseExplicitlyLinkedSongs(songs).map { it.toSong(isLiked = it.remoteId in likedSet) }
        }.flowOn(Dispatchers.Default)

    suspend fun getSongsForArtist(artist: String): List<Song> = withContext(Dispatchers.Default) {
        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()
        songDao.observeSongsByArtist(artist).first().map { it.toSong(isLiked = it.remoteId in likedIds) }
    }

    /** Liked songs, most recently liked first — the "Liked Songs" auto-playlist. */
    suspend fun getLikedSongs(): List<Song> = withContext(Dispatchers.Default) {
        val likedIdsOrdered = likedSongDao.getLikedIdsMostRecentFirst()
        if (likedIdsOrdered.isEmpty()) return@withContext emptyList()
        val entitiesById = likedIdsOrdered.chunked(800)
            .flatMap { songDao.getByIds(it) }
            .associateBy { it.remoteId }
        likedIdsOrdered.mapNotNull { id -> entitiesById[id]?.toSong(isLiked = true) }
    }

    /** All-time most-played songs, highest play count first — the "Most Played" auto-playlist. */
    suspend fun getMostPlayed(limit: Int = 100): List<Song> = withContext(Dispatchers.Default) {
        val rows = playEventDao.topPlayedSongIds(limit)
        if (rows.isEmpty()) return@withContext emptyList()
        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()
        val entitiesById = songDao.getByIds(rows.map { it.songId }).associateBy { it.remoteId }
        rows.mapNotNull { row ->
            entitiesById[row.songId]?.toSong(isLiked = row.songId in likedIds)
        }
    }

    /** Most-recently-listened-to distinct songs, most recent first, for the Home screen row. */
    suspend fun getRecentlyPlayed(limit: Int = 20): List<Song> = withContext(Dispatchers.Default) {
        val rows = playEventDao.recentlyPlayedSongIds(limit)
        if (rows.isEmpty()) return@withContext emptyList()
        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()
        val entitiesById = songDao.getByIds(rows.map { it.songId }).associateBy { it.remoteId }
        // Room's IN clause doesn't preserve order, so re-order to match recency.
        rows.mapNotNull { row ->
            entitiesById[row.songId]?.toSong(isLiked = row.songId in likedIds)
        }
    }

    /**
     * "Your Mix" — a lightweight algorithmic mix built from real listening
     * signal rather than a static shuffle:
     *  - Liked songs are always eligible.
     *  - Top-played songs are weighted into the pool proportional to how
     *    often they've been played (capped so one song can't dominate).
     *  - If there isn't enough listening history yet (new install), falls
     *    back to the most recently added songs so the screen never renders
     *    empty on day one.
     * Final pool is shuffled and trimmed to [limit] distinct songs.
     */
    suspend fun getYourMix(limit: Int = 25): List<Song> = withContext(Dispatchers.Default) {
        val likedIds = likedSongDao.observeLikedIds().first()
        val topPlayed = playEventDao.topPlayedSongIds(limit = 50)

        val weightedBag = mutableListOf<String>()
        topPlayed.forEach { row ->
            repeat(row.playCount.coerceIn(1, 5)) { weightedBag += row.songId }
        }
        likedIds.forEach { id ->
            repeat(3) { weightedBag += id }
        }

        val candidateIds: List<String> = if (weightedBag.isEmpty()) {
            songDao.mostRecentlyAdded(limit * 2).map { it.remoteId }
        } else {
            weightedBag.shuffled()
        }

        val distinctOrdered = candidateIds.distinct().take(limit)
        if (distinctOrdered.isEmpty()) return@withContext emptyList()

        val likedSet = likedIds.toHashSet()
        val entitiesById = songDao.getByIds(distinctOrdered).associateBy { it.remoteId }
        distinctOrdered
            .mapNotNull { id -> entitiesById[id]?.toSong(isLiked = id in likedSet) }
            .shuffled()
    }

    /** Build genre mixes from cached tags, then fill missing genres from Navidrome's genre API. */
    suspend fun getGenreMixes(limit: Int = 6, songsPerGenre: Int = 30): List<GenreMix> =
        withContext(Dispatchers.Default) {
            val likedIds = likedSongDao.observeLikedIds().first().toHashSet()
            val groupedTags = songDao.getSongsWithGenres()
                .flatMap { entity ->
                    parseGenreTags(entity.genre).map { genre -> genre to entity }
                }
                .groupBy { (genre, _) -> normalizeGenreKey(genre) }
                .mapValues { (_, taggedSongs) ->
                    taggedSongs.first().first to taggedSongs.map { it.second }.distinctBy { it.remoteId }
                }

            val mixesByGenre = linkedMapOf<String, GenreMix>()
            groupedTags.values
                .filter { (_, songs) -> songs.size >= 3 }
                .sortedByDescending { (_, songs) -> songs.size }
                .take(limit)
                .forEach { (genre, entities) ->
                    val songs = entities.map { it.toSong(isLiked = it.remoteId in likedIds) }
                        .shuffled()
                        .take(songsPerGenre)
                    mixesByGenre[normalizeGenreKey(genre)] = GenreMix(genre, songs)
                }

            if (mixesByGenre.size < limit) {
                fetchNavidromeGenreMixes(
                    count = limit - mixesByGenre.size,
                    songsPerGenre = songsPerGenre,
                    excludedGenres = mixesByGenre.keys,
                    likedIds = likedIds
                ).forEach { mix -> mixesByGenre.putIfAbsent(normalizeGenreKey(mix.genre), mix) }
            }
            mixesByGenre.values.take(limit)
        }

    private suspend fun fetchNavidromeGenreMixes(
        count: Int,
        songsPerGenre: Int,
        excludedGenres: Set<String>,
        likedIds: Set<String>
    ): List<GenreMix> {
        if (count <= 0) return emptyList()
        return try {
            val config = preferencesRepository.awaitServerConnectionConfig()
            if (config.serverUrl.isBlank() || config.username.isBlank() || config.password.isBlank()) {
                return emptyList()
            }
            val salt = newSubsonicSalt()
            val token = buildSubsonicToken(config.password, salt)
            val genresResponse = subsonicApi.getGenres(config.username, token, salt)
            if (genresResponse.response.status != "ok") return emptyList()

            val candidates = genresResponse.response.genres?.genres.orEmpty()
                .filter { (it.songCount ?: 0) >= 3 && normalizeGenreKey(it.value) !in excludedGenres }
                .distinctBy { normalizeGenreKey(it.value) }
                .sortedByDescending { it.songCount ?: 0 }
                .take(count)

            val genreEntries = coroutineScope {
                candidates.map { genre ->
                    async(Dispatchers.IO) {
                        try {
                            val response = subsonicApi.getSongsByGenre(
                                genre = genre.value,
                                count = songsPerGenre.coerceIn(3, 500),
                                user = config.username,
                                token = token,
                                salt = salt
                            )
                            if (response.response.status != "ok") null
                            else genre to response.response.songsByGenre?.songs.orEmpty()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            val entriesByGenre = genreEntries.filter { it.second.isNotEmpty() }
            if (entriesByGenre.isEmpty()) return emptyList()
            val allServerIds = entriesByGenre.flatMap { (_, entries) -> entries.map { it.id } }.distinct()
            val cachedByServerId = allServerIds.chunked(400).flatMap { songDao.getByNavidromeIds(it) }
                .groupBy { if (it.providerId == "navidrome") it.providerRemoteId else it.navidromeId.orEmpty() }
            val resolvedByServerId = mutableMapOf<String, SongEntity>()
            val entitiesToUpsert = linkedMapOf<String, SongEntity>()
            val mixes = entriesByGenre.mapNotNull { (genre, entries) ->
                val songs = entries.mapNotNull { entry ->
                    val existing = resolvedByServerId[entry.id]
                        ?: cachedByServerId[entry.id]?.firstOrNull { it.providerId == "local" }
                        ?: cachedByServerId[entry.id]?.firstOrNull()
                    val baseEntity = existing?.let { entitiesToUpsert[it.remoteId] ?: it }
                        ?: SongEntity(
                            remoteId = namespacedSongId("navidrome", entry.id),
                            providerId = "navidrome",
                            providerRemoteId = entry.id,
                            title = entry.title,
                            artist = entry.artist?.takeIf { it.isNotBlank() } ?: "Unknown Artist",
                            album = entry.album?.takeIf { it.isNotBlank() } ?: "Unknown Album",
                            albumId = entry.albumId.orEmpty(),
                            duration = (entry.duration?.toLong() ?: 0L) * 1_000L,
                            uriString = "terminus://${entry.id}",
                            dateAdded = System.currentTimeMillis(),
                            trackNumber = entry.track ?: 0,
                            year = entry.year ?: 0,
                            folderPath = entry.path.orEmpty(),
                            sizeBytes = entry.size ?: 0L,
                            genre = ""
                        )
                    val mergedGenres = (parseGenreTags(baseEntity.genre) + parseGenreTags(entry.genre) + genre.value)
                        .distinctBy(::normalizeGenreKey)
                        .joinToString("; ")
                    val entity = baseEntity.copy(genre = mergedGenres)
                    resolvedByServerId[entry.id] = entity
                    if (existing == null || entity != baseEntity) {
                        entitiesToUpsert[entity.remoteId] = entity
                    }
                    entity.toSong(isLiked = entity.remoteId in likedIds)
                }.distinctBy { it.id }.shuffled().take(songsPerGenre)
                songs.takeIf { it.size >= 3 }?.let { GenreMix(genre.value, it) }
            }
            entitiesToUpsert.values.toList().chunked(400).forEach { songDao.upsertAll(it) }
            mixes
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---- Custom playlists ------------------------------------------------

    fun observeCustomPlaylists(): Flow<List<Playlist>> =
        playlistDao.observePlaylists().combine(playlistDao.observePlaylistTrackArt()) { rows, artEntries ->
            val artByPlaylist = artEntries.groupBy { it.playlistId }.mapValues { (_, entries) ->
                entries.map { it.artworkUri?.takeIf(::isDisplayableArtworkUri) ?: it.uriString }.distinct().take(4)
            }
            rows.map { row ->
                Playlist(
                    id = row.id,
                    name = row.name,
                    songCount = row.songCount,
                    ownerUsername = row.ownerUsername,
                    isRemote = row.ownership == PlaylistEntity.OWNERSHIP_SERVER,
                    hasSyncConflict = row.hasSyncConflict,
                    serverPlaylistMissing = row.serverPlaylistMissing,
                    serverPlaylistId = row.serverPlaylistId,
                    previewArtworkUris = artByPlaylist[row.id].orEmpty()
                )
            }
        }

    fun observePlaylistIdsForSong(songId: String): Flow<Set<String>> =
        playlistDao.observePlaylistIdsForSong(songId).map { it.toSet() }

    /** Fetches the live playlist from the Navidrome server for side-by-side comparison without mutating local state. */
    suspend fun getServerPlaylistSongs(playlistId: String): List<Song> = withContext(Dispatchers.IO) {
        val serverId = if (playlistId.startsWith(SERVER_PLAYLIST_PREFIX)) {
            playlistId.removePrefix(SERVER_PLAYLIST_PREFIX)
        } else {
            playlistDao.getPlaylist(playlistId)?.serverPlaylistId
        } ?: return@withContext emptyList()

        val (user, token, salt) = subsonicCredentials()
        val response = subsonicApi.getPlaylist(serverId, user, token, salt)
        if (response.response.status != "ok") throw IOException(response.response.error?.message ?: "Could not load playlist from server")
        val remote = response.response.playlist ?: return@withContext emptyList()
        val entries = remote.entries.orEmpty()
        if (entries.isEmpty()) return@withContext emptyList()

        val entryIds = entries.map { it.id }.distinct()
        val existingSongs = entryIds.chunked(400).flatMap { songDao.getByNavidromeIds(it) }
        val serverSongsById = existingSongs
            .filter { it.providerId == "navidrome" }
            .associateBy { it.providerRemoteId }
        val localSongsByServerId = existingSongs
            .filter { it.providerId == "local" && !it.navidromeId.isNullOrBlank() }
            .groupBy { it.navidromeId.orEmpty() }
        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()

        entries.map { entry ->
            val localMatch = localSongsByServerId[entry.id].orEmpty().singleOrNull()
            val existingServer = serverSongsById[entry.id]
            val entity = localMatch ?: existingServer ?: SongEntity(
                remoteId = namespacedSongId("navidrome", entry.id),
                providerId = "navidrome",
                providerRemoteId = entry.id,
                title = entry.title?.takeIf { it.isNotBlank() } ?: entry.id,
                artist = entry.artist?.takeIf { it.isNotBlank() } ?: "Unknown Artist",
                album = entry.album?.takeIf { it.isNotBlank() } ?: "Unknown Album",
                albumId = entry.albumId.orEmpty(),
                duration = (entry.duration?.toLong() ?: 0L) * 1000L,
                uriString = "terminus://${entry.id}",
                dateAdded = System.currentTimeMillis(),
                trackNumber = entry.track ?: 0,
                year = entry.year ?: 0,
                folderPath = entry.path.orEmpty(),
                sizeBytes = entry.size ?: 0L
            )
            entity.toSong(isLiked = entity.remoteId in likedIds)
        }
    }

    suspend fun getSongsForPlaylist(playlistId: String): List<Song> {
        try {
            refreshPlaylistSongsFromServer(playlistId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the cached playlist usable when the server is offline.
        }
        return getCachedSongsForPlaylist(playlistId)
    }

    /** Resolves a playlist identifier (route arg, server ID, or Room UUID) to the canonical Room entity ID. */
    suspend fun resolvePlaylistId(id: String): String = withContext(Dispatchers.IO) {
        if (playlistDao.getPlaylist(id) != null) return@withContext id
        if (id.startsWith(SERVER_PLAYLIST_PREFIX)) {
            val serverId = id.removePrefix(SERVER_PLAYLIST_PREFIX)
            val match = playlistDao.getPlaylistsByServerId(serverId).firstOrNull()
            if (match != null) return@withContext match.id
        } else {
            val match = playlistDao.getPlaylistsByServerId(id).firstOrNull()
            if (match != null) return@withContext match.id
        }
        id
    }

    /** Reads the persisted playlist snapshot without waiting for the network. */
    suspend fun getCachedSongsForPlaylist(playlistId: String): List<Song> = withContext(Dispatchers.Default) {
        val canonicalId = resolvePlaylistId(playlistId)
        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()
        playlistDao.getSongsForPlaylist(canonicalId).map { it.toSong(isLiked = it.remoteId in likedIds) }
    }

    /** Refreshes the stored remote snapshot; callers can show cached songs while this runs. */
    suspend fun refreshPlaylistSongsFromServer(playlistId: String) {
        val canonicalId = resolvePlaylistId(playlistId)
        val playlist = playlistDao.getPlaylist(canonicalId)
        if (playlist?.ownership == PlaylistEntity.OWNERSHIP_SERVER && playlist.serverPlaylistId != null && !playlist.syncPending && !playlist.deletePending) {
            val refreshWindowMs = 5 * 60 * 1000L
            val snapshotIsFresh = playlist.remoteContentSignature != null &&
                playlist.remoteSnapshotSongCount == playlist.remoteSongCount &&
                System.currentTimeMillis() - playlist.remoteSnapshotCheckedAt < refreshWindowMs
            if (snapshotIsFresh) return
            refreshServerPlaylistSongs(playlist)
        }
    }

    /** Checks the current playlist files and prior downloads before offering a transfer. */
    suspend fun getPlaylistDownloadPlan(
        songs: List<Song>,
        expectedTrackCount: Int = songs.size
    ): PlaylistDownloadPlan = withContext(Dispatchers.IO) {
        val prefs = preferencesRepository.preferences.first()
        val lookupKeys = playlistDownloadLookupKeys(songs)
        val playlistEntities = sqliteQueryBatches(lookupKeys.songIds).flatMap { songDao.getByIds(it) }
        val mappedLocalEntities = sqliteQueryBatches(lookupKeys.navidromeIds)
            .flatMap { songDao.getLocalSongsByNavidromeIds(it) }
        val titleCandidates = sqliteQueryBatches(lookupKeys.titles)
            .flatMap { songDao.getLocalSongsByTitles(it) }
        val entitiesById = playlistEntities.associateBy { it.remoteId }
        val localEntities = (playlistEntities.filter { it.providerId == "local" } + mappedLocalEntities + titleCandidates)
            .distinctBy { it.remoteId }
        val localsByServerId = localEntities.filter { !it.navidromeId.isNullOrBlank() }
            .groupBy { it.navidromeId.orEmpty() }
        val localsByTrack = localEntities.groupBy { offlineTrackKey(it.title, it.artist) }
        val offlineIds = mutableSetOf<String>()
        val unavailableIds = mutableSetOf<String>()
        val downloadEntitiesBySong = songs.mapNotNull { song ->
            val entity = entitiesById[song.id]
            val serverId = if (song.providerId == "navidrome") song.providerRemoteId else song.navidromeId.orEmpty()
            val matchingLocals = (localsByServerId[serverId].orEmpty() + localsByTrack[offlineTrackKey(song.title, song.artist)].orEmpty())
                .distinctBy { it.remoteId }
            val localMatch = if (song.providerId == "local") entity else matchingLocals.firstOrNull()
            val downloadEntity = entity ?: localMatch
            if (serverId.isNotBlank() && downloadEntity != null &&
                (song.providerId == "navidrome" || !song.navidromeId.isNullOrBlank())
            ) song.id to downloadEntity else null
        }.toMap()
        val existingDownloads = runCatching {
            val names = downloadEntitiesBySong.values.flatMap { entity ->
                listOf(downloadFileName(entity), downloadFileName(entity, prefs.downloadMaxBitRate))
            }.toSet()
            findExistingDownloads(names, prefs.downloadFolderUri)
        }.getOrDefault(emptyMap())

        songs.forEach { song ->
            val entity = entitiesById[song.id]
            val serverId = when {
                song.providerId == "navidrome" -> song.providerRemoteId
                else -> song.navidromeId.orEmpty()
            }
            val matchingLocals = (localsByServerId[serverId].orEmpty() + localsByTrack[offlineTrackKey(song.title, song.artist)].orEmpty())
                .distinctBy { it.remoteId }
            val localFileAvailable = (matchingLocals + listOfNotNull(entity?.takeIf { it.providerId == "local" }))
                .distinctBy { it.remoteId }
                .any { isReadableUri(it.uriString) }
            if (localFileAvailable) {
                offlineIds += song.id
                return@forEach
            }

            val currentDownload = entity?.downloadedUri?.let(Uri::parse)?.takeIf(::isReadableDownload)
            if (currentDownload != null) {
                offlineIds += song.id
                return@forEach
            }
            if (entity?.downloadedUri != null) songDao.setDownloadedUri(entity.remoteId, null)

            if (song.providerId == "local" && song.navidromeId.isNullOrBlank()) {
                unavailableIds += song.id
                return@forEach
            }
            if (song.providerId != "navidrome" && song.navidromeId.isNullOrBlank()) {
                unavailableIds += song.id
                return@forEach
            }

            val downloadEntity = downloadEntitiesBySong[song.id]
            if (downloadEntity == null || serverId.isBlank()) {
                unavailableIds += song.id
                return@forEach
            }
            val existingFile = existingDownloads[downloadFileName(downloadEntity, prefs.downloadMaxBitRate)]
                ?: existingDownloads[downloadFileName(downloadEntity)]
            if (existingFile != null) {
                songDao.setDownloadedUri(downloadEntity.remoteId, existingFile.toString())
                offlineIds += song.id
            } else if (song.providerId == "navidrome" || !song.navidromeId.isNullOrBlank()) {
                // A valid server identity is enough to queue it; the server will report if it is unavailable.
            } else {
                unavailableIds += song.id
            }
        }

        buildPlaylistDownloadPlan(songs, offlineIds, unavailableIds, expectedTrackCount)
    }

    private fun isReadableUri(uriString: String): Boolean = try {
        context.contentResolver.openAssetFileDescriptor(Uri.parse(uriString), "r")?.use { it.length != 0L } ?: false
    } catch (_: Exception) {
        false
    }

    private fun playlistContentSignature(songIds: List<String>): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(songIds.joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    suspend fun initAccountInfoFromPreferences() {
        val prefs = preferencesRepository.preferences.first()
        if (prefs.username.isNotBlank()) {
            _playlistAccountInfo.value = _playlistAccountInfo.value.copy(
                username = prefs.username,
                isAdmin = _playlistAccountInfo.value.isAdmin || prefs.serverIsAdmin
            )
        }
    }

    suspend fun refreshRemotePlaylists() = withContext(Dispatchers.IO) {
        val (user, token, salt) = subsonicCredentials()
        _playlistAccountInfo.value = _playlistAccountInfo.value.copy(username = user)
        val response = subsonicApi.getPlaylists(user, token, salt)
        if (response.response.status != "ok") throw IOException("Could not load server playlists")
        val remotePlaylists = response.response.playlists?.items.orEmpty()
        val remoteIds = remotePlaylists.mapTo(HashSet(remotePlaylists.size)) { it.id }
        for (localServerPlaylist in playlistDao.getServerPlaylists()) {
            val serverId = localServerPlaylist.serverPlaylistId ?: continue
            if (serverId in remoteIds) continue
            if (localServerPlaylist.syncPending && !localServerPlaylist.deletePending) {
                if (localServerPlaylist.conflictRemoteSignature == null) {
                    playlistDao.savePlaylistConflict(
                        playlistId = localServerPlaylist.id,
                        signature = PlaylistEntity.CONFLICT_SERVER_MISSING,
                        name = localServerPlaylist.remoteSnapshotName ?: localServerPlaylist.name,
                        songIds = "[]"
                    )
                }
            } else if (localServerPlaylist.conflictRemoteSignature == null || localServerPlaylist.deletePending) {
                playlistDao.purgeServerPlaylist(localServerPlaylist.id)
            }
        }
        remotePlaylists.forEach { remote ->
            val matches = playlistDao.getPlaylistsByServerId(remote.id)
            if (matches.size > 1) throw IOException("More than one local playlist is linked to Navidrome playlist ${remote.id}")
            val existing = matches.singleOrNull()
            if (existing == null) {
                val preferredId = SERVER_PLAYLIST_PREFIX + remote.id
                val idCollision = playlistDao.getPlaylist(preferredId)?.let { it.serverPlaylistId != remote.id } == true
                playlistDao.insertPlaylist(
                    PlaylistEntity(
                        id = if (idCollision) java.util.UUID.randomUUID().toString() else preferredId,
                        name = remote.name,
                        createdAt = System.currentTimeMillis(),
                        serverPlaylistId = remote.id,
                        remoteSongCount = remote.songCount ?: 0,
                        ownerUsername = remote.owner,
                        ownership = PlaylistEntity.OWNERSHIP_SERVER,
                        remoteSnapshotName = remote.name
                    )
                )
            } else if (existing.ownership == PlaylistEntity.OWNERSHIP_SERVER) {
                playlistDao.updateRemotePlaylist(
                    remote.id,
                    remote.name,
                    remote.songCount ?: existing.remoteSongCount,
                    remote.owner ?: existing.ownerUsername
                )
            }
        }

        // Pre-cache tracks for server playlists that don't have local cached songs yet
        val serverPlaylists = remotePlaylists.mapNotNull { remote ->
            playlistDao.getPlaylistsByServerId(remote.id).firstOrNull()
        }
        for (pl in serverPlaylists) {
            val hasCachedTracks = playlistDao.getSongsForPlaylist(pl.id).isNotEmpty()
            if (!hasCachedTracks && pl.serverPlaylistId != null && !pl.syncPending && !pl.deletePending) {
                try {
                    refreshServerPlaylistSongs(pl)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Non-fatal, continue caching remaining playlists
                }
            }
        }
        try {
            val accountResponse = subsonicApi.getUser(user, user, token, salt)
            val account = accountResponse.response.user
            if (accountResponse.response.status == "ok" && account != null) {
                preferencesRepository.setServerIsAdmin(account.adminRole)
                _playlistAccountInfo.value = PlaylistAccountInfo(
                    username = account.username?.takeIf { it.isNotBlank() } ?: user,
                    isAdmin = account.adminRole,
                    isLoaded = true
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Playlist browsing remains available if the server lacks getUser support.
            _playlistAccountInfo.value = _playlistAccountInfo.value.copy(username = user, isLoaded = true)
        }
        if (!_playlistAccountInfo.value.isLoaded) {
            _playlistAccountInfo.value = _playlistAccountInfo.value.copy(username = user, isLoaded = true)
        }
    }

    private suspend fun refreshServerPlaylistSongs(playlist: PlaylistEntity, forceReplace: Boolean = false) {
        if (playlist.ownership != PlaylistEntity.OWNERSHIP_SERVER) return
        val serverId = playlist.serverPlaylistId ?: return
        val (user, token, salt) = subsonicCredentials()
        val response = subsonicApi.getPlaylist(serverId, user, token, salt)
        if (response.response.status != "ok") throw IOException("Could not load playlist tracks")
        val remote = response.response.playlist ?: throw IOException("Server returned no playlist data")
        val entries = remote.entries.orEmpty()
        val signature = playlistContentSignature(entries.map { it.id })
        val checkedAt = System.currentTimeMillis()
        if (playlist.remoteContentSignature == signature && !forceReplace) {
            playlistDao.updateRemoteSnapshot(playlist.id, entries.size, signature, checkedAt, remote.name)
            return
        }
        if (!forceReplace && playlist.syncPending) {
            playlistDao.savePlaylistConflict(
                playlistId = playlist.id,
                signature = signature,
                name = remote.name,
                songIds = org.json.JSONArray(entries.map { it.id }).toString()
            )
            return
        }

        val entryIds = entries.map { it.id }.distinct()
        val existingSongs = entryIds.chunked(400).flatMap { songDao.getByNavidromeIds(it) }
        val serverSongsById = existingSongs
            .filter { it.providerId == "navidrome" }
            .associateBy { it.providerRemoteId }
        val localSongsByServerId = existingSongs
            .filter { it.providerId == "local" && !it.navidromeId.isNullOrBlank() }
            .groupBy { it.navidromeId.orEmpty() }
        val missingSongs = entries.distinctBy { it.id }
            .filter { entry -> serverSongsById[entry.id] == null && localSongsByServerId[entry.id].orEmpty().size != 1 }
            .map { entry ->
            SongEntity(
                remoteId = namespacedSongId("navidrome", entry.id),
                providerId = "navidrome",
                providerRemoteId = entry.id,
                title = entry.title?.takeIf { it.isNotBlank() } ?: entry.id,
                artist = entry.artist?.takeIf { it.isNotBlank() } ?: "Unknown Artist",
                album = entry.album?.takeIf { it.isNotBlank() } ?: "Unknown Album",
                albumId = entry.albumId.orEmpty(),
                duration = (entry.duration?.toLong() ?: 0L) * 1000L,
                uriString = "terminus://${entry.id}",
                dateAdded = System.currentTimeMillis(),
                trackNumber = entry.track ?: 0,
                year = entry.year ?: 0,
                folderPath = entry.path.orEmpty(),
                sizeBytes = entry.size ?: 0L
            )
        }
        val mappedIds = entries.map { entry ->
            serverSongsById[entry.id]?.remoteId
                ?: localSongsByServerId[entry.id].orEmpty().singleOrNull()?.remoteId
                ?: namespacedSongId("navidrome", entry.id)
        }
        val newMemberships = mappedIds.mapIndexed { index, id ->
            PlaylistSongEntity(playlist.id, id, index, syncedToServer = true)
        }
        val previousMemberships = playlistDao.getPlaylistSongsForSync(playlist.id)
        val localOnlyEntries = previousMemberships.filter { it.serverSongId.isNullOrBlank() }
        val localEntriesByAnchor = localOnlyEntries.groupBy { localEntry ->
            previousMemberships.count { it.serverSongId != null && it.position < localEntry.position }
                .coerceAtMost(newMemberships.size)
        }
        val mergedMemberships = buildList {
            for (anchor in 0..newMemberships.size) {
                localEntriesByAnchor[anchor].orEmpty().forEach { localEntry ->
                    val nextPosition = size
                    add(PlaylistSongEntity(playlist.id, localEntry.songId, nextPosition, syncedToServer = false, entryId = localEntry.entryId))
                }
                if (anchor < newMemberships.size) {
                    val serverEntry = newMemberships[anchor]
                    val nextPosition = size
                    add(serverEntry.copy(position = nextPosition))
                }
            }
        }

        database.withTransaction {
            missingSongs.chunked(900).forEach { songDao.upsertAll(it) }
            playlistDao.replaceServerPlaylistSnapshot(playlist.id, mergedMemberships, entries.size, signature, checkedAt, remote.name)
            if (forceReplace) {
                playlistDao.resolvePlaylistConflictUseServer(playlist.id, remote.name, signature, entries.size, checkedAt)
            }
        }
    }

    private suspend fun subsonicCredentials(): Triple<String, String, String> {
        val config = preferencesRepository.awaitServerConnectionConfig()
        if (config.username.isBlank() || config.password.isBlank() ||
            com.necroware.terminusplayer.data.provider.parseNavidromeBaseUrl(config.serverUrl) == null
        ) throw IOException("Navidrome server settings are incomplete or invalid")
        val salt = newSubsonicSalt()
        return Triple(config.username, buildSubsonicToken(config.password, salt), salt)
    }

    companion object {
        const val SERVER_PLAYLIST_PREFIX = "server:"
    }

    suspend fun getPlaylistName(playlistId: String): String = withContext(Dispatchers.IO) {
        val canonicalId = resolvePlaylistId(playlistId)
        playlistDao.getPlaylistName(canonicalId) ?: "PLAYLIST"
    }

    suspend fun getRemotePlaylistSongCount(playlistId: String): Int =
        playlistDao.getRemoteSongCount(playlistId) ?: 0

    suspend fun createPlaylist(name: String): String {
        val cleanedName = name.trim()
        require(cleanedName.isNotEmpty()) { "Playlist name cannot be empty" }
        val id = java.util.UUID.randomUUID().toString()
        playlistDao.insertPlaylist(
            PlaylistEntity(id = id, name = cleanedName, createdAt = System.currentTimeMillis())
        )
        return id
    }

    suspend fun renamePlaylist(playlistId: String, name: String) {
        val cleanedName = name.trim()
        require(cleanedName.isNotEmpty()) { "Playlist name cannot be empty" }
        val playlist = playlistDao.getPlaylist(playlistId) ?: throw IOException("Playlist no longer exists")
        if (playlist.ownership == PlaylistEntity.OWNERSHIP_SERVER) {
            playlistDao.renameServerPlaylist(playlistId, cleanedName)
            enqueuePlaylistSync()
        } else {
            playlistDao.renameLocalPlaylist(playlistId, cleanedName)
        }
    }

    /** Creates a server-owned playlist only after the user explicitly requests it. */
    suspend fun createServerPlaylist(name: String): String {
        val cleanedName = name.trim()
        require(cleanedName.isNotEmpty()) { "Playlist name cannot be empty" }
        val (user, token, salt) = subsonicCredentials()
        val response = subsonicApi.createPlaylist(name = cleanedName, user = user, token = token, salt = salt)
        if (response.response.status != "ok") {
            throw IOException(response.response.error?.message ?: "Navidrome could not create the playlist")
        }
        val remote = response.response.playlist ?: throw IOException("Navidrome returned no playlist data")
        val id = SERVER_PLAYLIST_PREFIX + remote.id
        val createdAt = System.currentTimeMillis()
        val matches = playlistDao.getPlaylistsByServerId(remote.id)
        if (matches.size > 1) throw IOException("This Navidrome playlist has ambiguous local associations")
        val existing = matches.singleOrNull()
        if (existing == null) {
            val idCollision = playlistDao.getPlaylist(id)?.let { it.serverPlaylistId != remote.id } == true
            val localId = if (idCollision) java.util.UUID.randomUUID().toString() else id
            playlistDao.insertPlaylist(
                PlaylistEntity(
                    id = localId,
                    name = remote.name.ifBlank { cleanedName },
                    createdAt = createdAt,
                    serverPlaylistId = remote.id,
                    remoteSongCount = remote.songCount ?: 0,
                    ownerUsername = remote.owner ?: user,
                    ownership = PlaylistEntity.OWNERSHIP_SERVER,
                    remoteSnapshotName = remote.name,
                    remoteContentSignature = playlistContentSignature(emptyList()),
                    remoteSnapshotSongCount = remote.songCount ?: 0,
                    remoteSnapshotCheckedAt = createdAt
                )
            )
        } else if (existing.ownership != PlaylistEntity.OWNERSHIP_SERVER) {
            throw IOException("This server playlist is already linked to a local playlist")
        }
        return existing?.id ?: playlistDao.getPlaylistsByServerId(remote.id).single().id
    }

    /** Publishes server-addressable entries while keeping local-only entries in the device playlist. */
    suspend fun publishPlaylistToServer(playlistId: String): Pair<Int, Int> {
        val local = playlistDao.getPlaylist(playlistId) ?: throw IOException("Playlist no longer exists")
        if (local.ownership != PlaylistEntity.OWNERSHIP_LOCAL || local.serverPlaylistId != null) {
            throw IOException("Only an unlinked on-device playlist can be published")
        }
        val memberships = playlistDao.getPlaylistSongsForSync(playlistId)
        val serverMemberships = memberships.filter { !it.serverSongId.isNullOrBlank() }
        val serverSongIds = serverMemberships.map { it.serverSongId!! }
        val (user, token, salt) = subsonicCredentials()
        val response = subsonicApi.createPlaylist(
            name = local.name,
            songIds = serverSongIds,
            user = user,
            token = token,
            salt = salt
        )
        if (response.response.status != "ok") {
            throw IOException(response.response.error?.message ?: "Navidrome could not create the playlist")
        }
        val remote = response.response.playlist ?: throw IOException("Navidrome returned no playlist data")
        val checkedAt = System.currentTimeMillis()
        val signature = playlistContentSignature(serverSongIds)
        database.withTransaction {
            val attached = playlistDao.attachCreatedServerPlaylist(
                playlistId = playlistId,
                serverId = remote.id,
                name = remote.name.ifBlank { local.name },
                songCount = serverSongIds.size,
                ownerUsername = remote.owner ?: user,
                signature = signature,
                checkedAt = checkedAt
            )
            if (attached != 1) throw IOException("Playlist ownership changed while publishing")
            if (serverMemberships.isNotEmpty()) {
                playlistDao.markPlaylistSongsSynced(playlistId, serverMemberships.map { it.entryId })
            }
        }
        return serverSongIds.size to (memberships.size - serverMemberships.size)
    }

    suspend fun deletePlaylist(playlistId: String) {
        val playlist = playlistDao.getPlaylist(playlistId) ?: return
        if (playlist.ownership != PlaylistEntity.OWNERSHIP_SERVER) {
            playlistDao.purgePlaylistSongs(playlistId)
            playlistDao.purgePlaylist(playlistId)
        } else {
            playlistDao.markPlaylistDeletePending(playlistId)
            enqueuePlaylistSync()
        }
    }

    suspend fun addSongToPlaylist(playlistId: String, song: Song): AddSongResult {
        ensureTrackPersisted(song)
        return addSongToPlaylist(playlistId, song.id)
    }

    suspend fun addSongToPlaylist(playlistId: String, songId: String): AddSongResult {
        val playlist = playlistDao.getPlaylist(playlistId) ?: return AddSongResult.NOT_FOUND
        val song = songDao.getById(songId) ?: return AddSongResult.NOT_FOUND
        if (playlistDao.containsSong(playlistId, songId)) return AddSongResult.ALREADY_PRESENT
        val serverOwned = playlist.ownership == PlaylistEntity.OWNERSHIP_SERVER
        val serverSongId = if (song.providerId == "navidrome") song.providerRemoteId else song.navidromeId
        val position = playlistDao.nextSongPosition(playlistId)
        playlistDao.insertPlaylistSongIfMissing(
            PlaylistSongEntity(playlistId, songId, position, syncedToServer = serverOwned && !serverSongId.isNullOrBlank())
        )
        if (serverOwned && !serverSongId.isNullOrBlank()) {
            playlistDao.markPlaylistPending(playlistId)
            enqueuePlaylistSync()
        }
        return AddSongResult.ADDED
    }

    /** Removes selected tracks from a playlist. Server playlists require a live update request. */
    suspend fun removeSongsFromPlaylist(playlistId: String, songIds: List<String>): Int {
        val playlist = playlistDao.getPlaylist(playlistId) ?: return 0
        val memberships = playlistDao.getPlaylistMemberships(playlistId)
        val requested = songIds.toSet()
        val selectedMemberships = memberships.filter { it.songId in requested }
        if (selectedMemberships.isEmpty()) return 0
        val selectedSongsById = songDao.getByIds(selectedMemberships.map { it.songId }).associateBy { it.remoteId }

        database.withTransaction {
            playlistDao.removePlaylistEntries(selectedMemberships.map { it.entryId })
            if (playlist.ownership == PlaylistEntity.OWNERSHIP_SERVER) {
                val removedServerEntries = selectedMemberships.count { membership ->
                    selectedSongsById[membership.songId]?.let { it.providerId == "navidrome" || !it.navidromeId.isNullOrBlank() } == true
                }
                playlistDao.updateRemoteSongCountAndInvalidate(
                    playlistId,
                    (playlist.remoteSongCount - removedServerEntries).coerceAtLeast(0)
                )
                playlistDao.markPlaylistContentPending(playlistId)
            }
        }
        if (playlist.ownership == PlaylistEntity.OWNERSHIP_SERVER) enqueuePlaylistSync()
        return selectedMemberships.size
    }

    suspend fun reorderPlaylistSongs(playlistId: String, orderedEntryIds: List<Long>) {
        val playlist = playlistDao.getPlaylist(playlistId) ?: throw IOException("Playlist no longer exists")
        val current = playlistDao.getPlaylistMemberships(playlistId)
        if (orderedEntryIds.size != current.size || orderedEntryIds.toSet() != current.map { it.entryId }.toSet()) {
            throw IllegalArgumentException("Playlist order does not match its current entries")
        }
        val entriesById = current.associateBy { it.entryId }
        val reordered = orderedEntryIds.mapIndexed { index, entryId ->
            requireNotNull(entriesById[entryId]).copy(position = index)
        }
        database.withTransaction {
            playlistDao.updatePlaylistMemberships(reordered)
            if (playlist.ownership == PlaylistEntity.OWNERSHIP_SERVER) playlistDao.markPlaylistContentPending(playlistId)
        }
        if (playlist.ownership == PlaylistEntity.OWNERSHIP_SERVER) enqueuePlaylistSync()
    }

    suspend fun movePlaylistEntry(playlistId: String, fromIndex: Int, toIndex: Int) {
        val entries = playlistDao.getPlaylistMemberships(playlistId).toMutableList()
        if (fromIndex !in entries.indices || toIndex !in entries.indices || fromIndex == toIndex) return
        val moved = entries.removeAt(fromIndex)
        entries.add(toIndex, moved)
        reorderPlaylistSongs(playlistId, entries.map { it.entryId })
    }

    suspend fun resolvePlaylistConflict(playlistId: String, keepLocalEdits: Boolean) {
        val playlist = playlistDao.getPlaylist(playlistId)
            ?: throw IOException("Playlist no longer exists")
        val conflictSignature = playlist.conflictRemoteSignature
            ?: throw IOException("This playlist has no pending synchronization conflict")
        if (conflictSignature == PlaylistEntity.CONFLICT_SERVER_MISSING) {
            throw IOException("Navidrome no longer has this playlist. Keep it as a local playlist to preserve its tracks.")
        }
        if (keepLocalEdits) {
            val conflictName = playlist.conflictRemoteName
                ?: throw IOException("The saved server playlist conflict is incomplete")
            playlistDao.resolvePlaylistConflictKeepLocal(
                playlistId = playlistId,
                signature = conflictSignature,
                name = conflictName,
                songCount = playlist.conflictRemoteSongIds?.let { org.json.JSONArray(it).length() } ?: 0,
                checkedAt = System.currentTimeMillis()
            )
            enqueuePlaylistSync()
        } else {
            // Fetch again at the explicit user action. If the server changed since the
            // conflict was recorded, the user is explicitly accepting this newest state.
            refreshServerPlaylistSongs(playlist, forceReplace = true)
        }
    }

    suspend fun resolveMissingServerPlaylistAsLocal(playlistId: String) {
        if (playlistDao.resolveMissingServerPlaylistAsLocal(playlistId) != 1) {
            throw IOException("This playlist is not in the server-missing conflict state")
        }
    }

    suspend fun syncPendingPlaylists(): Boolean {
        val config = preferencesRepository.awaitServerConnectionConfig()
        if (config.username.isBlank() || config.password.isBlank() ||
            com.necroware.terminusplayer.data.provider.parseNavidromeBaseUrl(config.serverUrl) == null
        ) return false
        val salt = newSubsonicSalt()
        val token = buildSubsonicToken(config.password, salt)

        for (initial in playlistDao.getPendingPlaylists()) {
            val playlist = playlistDao.getPlaylist(initial.id) ?: continue
            val serverId = playlist.serverPlaylistId
            if (playlist.ownership != PlaylistEntity.OWNERSHIP_SERVER) {
                if (playlist.deletePending) {
                    playlistDao.purgePlaylistSongs(playlist.id)
                    playlistDao.purgePlaylist(playlist.id)
                } else {
                    playlistDao.clearPlaylistSyncPending(playlist.id)
                }
                continue
            }
            // A conflict remains durable and quiescent until the user explicitly resolves it.
            if (playlist.conflictRemoteSignature != null) continue
            if (playlist.deletePending) {
                val remoteId = serverId ?: return false
                val currentRemote = subsonicApi.getPlaylist(remoteId, config.username, token, salt)
                if (currentRemote.response.status != "ok") {
                    if (currentRemote.response.error?.code == 70) {
                        playlistDao.purgeServerPlaylist(playlist.id)
                        continue
                    }
                    return false
                }
                val remoteData = currentRemote.response.playlist ?: return false
                val remoteIds = remoteData.entries.orEmpty().map { it.id }
                val remoteSignature = playlistContentSignature(remoteIds)
                val baselineKnown = playlist.remoteContentSignature != null && playlist.remoteSnapshotName != null
                val remoteChanged = !baselineKnown || remoteSignature != playlist.remoteContentSignature ||
                    remoteData.name != playlist.remoteSnapshotName
                if (remoteChanged) {
                    playlistDao.savePlaylistConflict(
                        playlistId = playlist.id,
                        signature = remoteSignature,
                        name = remoteData.name,
                        songIds = org.json.JSONArray(remoteIds).toString()
                    )
                    continue
                }
                val response = subsonicApi.deletePlaylist(remoteId, config.username, token, salt)
                if (response.response.status != "ok" && response.response.error?.code != 70) return false
                playlistDao.purgeServerPlaylist(playlist.id)
                continue
            }

            // Missing association is ambiguous. Never turn a pending edit into a new remote list.
            val resolvedServerId = serverId ?: return false
            val playlistSongs = playlistDao.getPlaylistSongsForSync(playlist.id)
            val serverPlaylistSongs = playlistSongs.filter { !it.serverSongId.isNullOrBlank() }
            val desiredSongIds = serverPlaylistSongs.map { it.serverSongId!! }

            val remotePlaylist = subsonicApi.getPlaylist(resolvedServerId, config.username, token, salt)
            if (remotePlaylist.response.status != "ok") {
                if (remotePlaylist.response.error?.code == 70) {
                    playlistDao.savePlaylistConflict(
                        playlistId = playlist.id,
                        signature = PlaylistEntity.CONFLICT_SERVER_MISSING,
                        name = playlist.remoteSnapshotName ?: playlist.name,
                        songIds = "[]"
                    )
                    continue
                }
                return false
            }
            val remotePlaylistData = remotePlaylist.response.playlist ?: return false
            val remoteSongIds = remotePlaylistData.entries.orEmpty().map { it.id }
            val remoteSignature = playlistContentSignature(remoteSongIds)
            val localSignature = playlistContentSignature(desiredSongIds)
            val baselineKnown = playlist.remoteContentSignature != null && playlist.remoteSnapshotName != null
            if (requiresPlaylistSyncConflict(
                    baselineKnown = baselineKnown,
                    baselineSignature = playlist.remoteContentSignature,
                    baselineName = playlist.remoteSnapshotName,
                    remoteSignature = remoteSignature,
                    remoteName = remotePlaylistData.name,
                    localSignature = localSignature,
                    localName = playlist.name
                )
            ) {
                playlistDao.savePlaylistConflict(
                    playlistId = playlist.id,
                    signature = remoteSignature,
                    name = remotePlaylistData.name,
                    songIds = org.json.JSONArray(remoteSongIds).toString()
                )
                continue
            }
            val plan = planPlaylistSync(remotePlaylistData.name, playlist.name, remoteSongIds, desiredSongIds)
            if (!plan.isEmpty) {
                val added = subsonicApi.updatePlaylist(
                    playlistId = resolvedServerId,
                    name = plan.nameToSet,
                    songIdsToAdd = plan.songIdsToAdd,
                    songIndicesToRemove = plan.songIndicesToRemove,
                    user = config.username,
                    token = token,
                    salt = salt
                )
                if (added.response.status != "ok") return false
            }
            if (serverPlaylistSongs.isNotEmpty()) playlistDao.markPlaylistSongsSynced(playlist.id, serverPlaylistSongs.map { it.entryId })
            playlistDao.updateRemoteSnapshot(playlist.id, desiredSongIds.size, localSignature, System.currentTimeMillis(), playlist.name)
            playlistDao.markPlaylistSynced(playlist.id)
        }
        return true
    }

    private fun enqueuePlaylistSync() {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "playlist-sync",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    fun retryPendingPlaylistSync() {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "playlist-sync",
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    /**
     * Reads an .m3u/.m3u8 file from [uri], matches each entry against the
     * already-scanned library by normalized filename, and stores whatever
     * matched as a new named playlist. Returns the number of tracks that
     * matched (out of the total entries found in the file) so the caller
     * can tell the user "$matched / $total tracks found" rather than a
     * silent partial import.
     */
    suspend fun importPlaylistFromM3u(uri: Uri, name: String): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val entries = context.contentResolver.openInputStream(uri)?.use { stream ->
            parseM3u(stream.bufferedReader())
        } ?: emptyList()
        if (entries.isEmpty()) return@withContext 0 to 0

        val allSongs = songDao.observeAllSongs().first().map { it.toSong() }
        val byNormalizedTitle = allSongs.groupBy { normalizeForMatch(it.title) }

        val matched = entries.mapNotNull { entry -> matchM3uEntryToSong(entry, byNormalizedTitle) }
        if (matched.isEmpty()) return@withContext 0 to entries.size

        val playlistId = java.util.UUID.randomUUID().toString()
        playlistDao.insertPlaylistWithSongs(
            PlaylistEntity(id = playlistId, name = name, createdAt = System.currentTimeMillis()),
            matched.mapIndexed { index, song -> PlaylistSongEntity(playlistId, song.id, index) }
        )
        metadataEnrichmentScheduler.scheduleBatch(matched.map { it.id }, batchName = "m3u-import")
        matched.size to entries.size
    }

    // ---- Add files ---------------------------------------------------

    /**
     * Copies each picked document into the shared Music/Terminus MediaStore
     * collection (scoped storage — no WRITE_EXTERNAL_STORAGE needed on
     * API 29+ since the app owns what it inserts) and re-syncs the library
     * so the new tracks show up immediately. Returns how many succeeded.
     */
    suspend fun importAudioFiles(uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var successCount = 0

        for (sourceUri in uris) {
            val displayName = queryDisplayName(sourceUri) ?: continue
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Terminus")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
            }
            val destUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: continue

            val copied = try {
                resolver.openInputStream(sourceUri)?.use { input ->
                    resolver.openOutputStream(destUri)?.use { output -> input.copyTo(output) }
                } != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val clearPending = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                resolver.update(destUri, clearPending, null, null)
            }

            if (copied) successCount++ else resolver.delete(destUri, null, null)
        }

        if (successCount > 0) {
            syncLibrary()
            metadataEnrichmentScheduler.scheduleLibrarySweep()
        }
        successCount
    }

    private fun queryDisplayName(uri: Uri): String? {
        val projection = arrayOf(android.provider.OpenableColumns.DISPLAY_NAME)
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment
    }

    suspend fun pingServer(): Long? = providers["navidrome"]?.ping()

    suspend fun resolveLocalMatchesForSongs(songs: List<Song>): List<Song> = withContext(Dispatchers.IO) {
        if (songs.isEmpty()) return@withContext emptyList()

        val unresolvedSongs = songs.filter { song ->
            val hasLocalProvider = song.providerId == "local" && song.uriString.isNotBlank()
            val hasDownload = !song.downloadedUri.isNullOrBlank()
            !hasLocalProvider && !hasDownload
        }

        if (unresolvedSongs.isEmpty()) {
            return@withContext songs
        }

        val lookupKeys = playlistDownloadLookupKeys(unresolvedSongs)
        val mappedLocalEntities = sqliteQueryBatches(lookupKeys.navidromeIds)
            .flatMap { songDao.getLocalSongsByNavidromeIds(it) }
        val titleCandidates = sqliteQueryBatches(lookupKeys.titles)
            .flatMap { songDao.getLocalSongsByTitles(it) }

        val localEntities = (mappedLocalEntities + titleCandidates).distinctBy { it.remoteId }
            .filter { it.uriString.isNotBlank() }

        val likedIds = likedSongDao.observeLikedIds().first().toHashSet()

        resolveOfflineSongMatches(
            songs = songs,
            localEntities = localEntities,
            likedSongIds = likedIds,
            isAlreadyPlayable = { s: Song ->
                (s.providerId == "local" && s.uriString.isNotBlank()) ||
                !s.downloadedUri.isNullOrBlank()
            }
        )
    }

    suspend fun testServerConnection(url: String, user: String, pass: String): ServerConnectionResult {
        val navidromeProvider = providers["navidrome"]
        return navidromeProvider?.testConnection(url, user, pass)
            ?: ServerConnectionResult.Error("Navidrome provider is unavailable.")
    }
}

fun SongEntity.toSong(isLiked: Boolean = false): Song = Song(
    id = remoteId,
    providerId = providerId,
    providerRemoteId = providerRemoteId,
    title = title,
    artist = artist,
    album = album,
    albumId = albumId,
    duration = if (providerId == "jamendo" && duration in 1..36000L) duration * 1000L else duration,
    uriString = uriString,
    trackNumber = trackNumber,
    year = year,
    folderPath = folderPath,
    sizeBytes = sizeBytes,
    dateAdded = dateAdded,
    isLiked = isLiked,
    downloadedUri = downloadedUri,
    genre = genre,
    navidromeId = navidromeId,
    artworkUri = artworkUri
)

private fun namespacedSongId(providerId: String, providerRemoteId: String): String =
    "$providerId:$providerRemoteId"
