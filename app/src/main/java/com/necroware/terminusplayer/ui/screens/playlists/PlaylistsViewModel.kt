package com.necroware.terminusplayer.ui.screens.playlists

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.necroware.terminusplayer.data.model.Playlist
import com.necroware.terminusplayer.data.model.PlaylistDownloadPlan
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.data.repository.UploadQueueManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.Immutable
import javax.inject.Inject

@Immutable
data class PlaylistDownloadDialogState(
    val playlistId: String? = null,
    val isLoading: Boolean = false,
    val plan: PlaylistDownloadPlan? = null,
    val error: String? = null
)

@HiltViewModel
class PlaylistsViewModel @Inject constructor(
    private val repository: MusicRepository,
    private val uploadQueueManager: UploadQueueManager,
    private val systemNetworkState: SystemNetworkState
) : ViewModel() {

    val customPlaylists: StateFlow<List<Playlist>> = repository.observeCustomPlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val accountInfo = repository.playlistAccountInfo

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage = _actionMessage.asStateFlow()
    private val _publishingPlaylistIds = MutableStateFlow<Set<String>>(emptySet())
    val publishingPlaylistIds = _publishingPlaylistIds.asStateFlow()
    private val _downloadDialogState = MutableStateFlow(PlaylistDownloadDialogState())
    val downloadDialogState = _downloadDialogState.asStateFlow()
    private val _quickMixArt = MutableStateFlow<Map<PlaylistKind, List<String>>>(emptyMap())
    val quickMixArt = _quickMixArt.asStateFlow()

    private var refreshPlaylistsJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                repository.initAccountInfoFromPreferences()
            } catch (_: Exception) {}
        }
        refreshRemotePlaylists()
        viewModelScope.launch {
            systemNetworkState.isOnline
                .drop(1)
                .filter { it }
                .collect {
                    refreshRemotePlaylists()
                }
        }
        loadQuickMixArt()
    }

    private fun loadQuickMixArt() = viewModelScope.launch {
        try {
            val liked = repository.getLikedSongs().take(4)
                .map { it.artworkUri?.takeIf { u -> u.isNotBlank() } ?: it.uriString }
            val recent = repository.getRecentlyPlayed(4)
                .map { it.artworkUri?.takeIf { u -> u.isNotBlank() } ?: it.uriString }
            val mostPlayed = repository.getMostPlayed(4)
                .map { it.artworkUri?.takeIf { u -> u.isNotBlank() } ?: it.uriString }
            _quickMixArt.value = mapOf(
                PlaylistKind.LIKED to liked,
                PlaylistKind.RECENT to recent,
                PlaylistKind.MOST_PLAYED to mostPlayed
            )
        } catch (_: Exception) {}
    }

    fun refreshRemotePlaylists() {
        refreshPlaylistsJob?.cancel()
        refreshPlaylistsJob = viewModelScope.launch {
            try {
                repository.refreshRemotePlaylists()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Existing server playlists stay available from Room while offline.
            }
        }
    }

    fun createPlaylist(name: String) = viewModelScope.launch {
        try {
            repository.createPlaylist(name)
            _actionMessage.value = "Local playlist created. Add music from either library."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _actionMessage.value = e.message ?: "Couldn't create playlist."
        }
    }

    fun createServerPlaylist(name: String) = viewModelScope.launch {
        try {
            repository.createServerPlaylist(name)
            _actionMessage.value = "Navidrome playlist created. Only server-addressable tracks can be added."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _actionMessage.value = e.message ?: "Couldn't create Navidrome playlist."
        }
    }

    fun publishPlaylistToServer(id: String) = viewModelScope.launch {
        if (id in _publishingPlaylistIds.value) return@launch
        _publishingPlaylistIds.value = _publishingPlaylistIds.value + id
        try {
            val (publishedCount, localOnlyCount) = repository.publishPlaylistToServer(id)
            _actionMessage.value = "Published $publishedCount server-ready tracks to Navidrome; $localOnlyCount local-only tracks remain on this device."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _actionMessage.value = e.message ?: "Couldn't publish playlist to Navidrome."
        } finally {
            _publishingPlaylistIds.value = _publishingPlaylistIds.value - id
        }
    }

    fun deletePlaylist(id: String) = viewModelScope.launch {
        try {
            repository.deletePlaylist(id)
            _actionMessage.value = "Playlist deleted from this device."
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _actionMessage.value = "Couldn't delete playlist."
        }
    }

    fun renamePlaylist(id: String, name: String) = viewModelScope.launch {
        try {
            repository.renamePlaylist(id, name)
            _actionMessage.value = "Playlist renamed${if (customPlaylists.value.find { it.id == id }?.isRemote == true) "; Navidrome sync is queued" else ""}."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _actionMessage.value = e.message ?: "Couldn't rename playlist."
        }
    }

    
    fun inspectPlaylistDownloads(id: String, expectedTrackCount: Int = 0, isRemote: Boolean = false) = viewModelScope.launch {
        _downloadDialogState.value = PlaylistDownloadDialogState(playlistId = id, isLoading = true)
        try {
            val songs = repository.getSongsForPlaylist(id)
            val plan = repository.getPlaylistDownloadPlan(
                songs,
                expectedTrackCount = if (isRemote) expectedTrackCount.coerceAtLeast(songs.size) else songs.size
            )
            _downloadDialogState.value = PlaylistDownloadDialogState(playlistId = id, plan = plan)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _downloadDialogState.value = PlaylistDownloadDialogState(
                playlistId = id,
                error = "Could not check playlist downloads: ${e.message ?: "Unknown error"}"
            )
        }
    }

    fun downloadPlaylist(id: String, force: Boolean = false) = viewModelScope.launch {
        try {
            // Recheck just before queueing because files may have changed since the dialog opened.
            val playlistSongs = repository.getSongsForPlaylist(id)
            val remoteCount = repository.getRemotePlaylistSongCount(id)
            val plan = repository.getPlaylistDownloadPlan(playlistSongs, remoteCount.coerceAtLeast(playlistSongs.size))
            val songsToQueue = if (force) plan.serverSongs else plan.downloadableSongs
            if (songsToQueue.isEmpty()) {
                _actionMessage.value = if (plan.unavailableCount > 0) {
                    "No downloadable tracks are available; ${plan.unavailableCount} tracks have no local or server source."
                } else if (plan.unresolvedTrackCount > 0) {
                    "Some playlist entries are not cached yet. Refresh the playlist while online before downloading them."
                } else {
                    "All available tracks in this playlist are already offline."
                }
                return@launch
            }
            uploadQueueManager.enqueueDownloads(songsToQueue, force)
            _actionMessage.value = "Queued ${songsToQueue.size} of ${plan.serverSongs.size} server tracks for ${if (force) "re-download" else "download"}. Track progress in Stats."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _actionMessage.value = "Could not queue playlist downloads: ${e.message ?: "Unknown error"}"
        }
    }

    fun dismissDownloadDialog() {
        _downloadDialogState.value = PlaylistDownloadDialogState()
    }

    fun dismissActionMessage() { _actionMessage.value = null }
}
