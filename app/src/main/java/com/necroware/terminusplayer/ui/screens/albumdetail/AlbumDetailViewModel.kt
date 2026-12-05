package com.necroware.terminusplayer.ui.screens.albumdetail

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.necroware.terminusplayer.data.model.Song
import com.necroware.terminusplayer.data.model.isDisplayableArtworkUri
import com.necroware.terminusplayer.data.repository.GroupListenStats
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.data.repository.StatsRepository
import com.necroware.terminusplayer.playback.PlaybackController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@Immutable
data class AlbumDetailUiState(
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val albumId: String = "",
    val representativeUriString: String = "",
    val albumTitle: String = "",
    val artist: String = "",
    val songs: List<Song> = emptyList(),
    val stats: GroupListenStats = GroupListenStats(0, 0L, null),
    val topSongTitle: String? = null
)

@HiltViewModel
class AlbumDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: MusicRepository,
    private val statsRepository: StatsRepository,
    private val playbackController: PlaybackController
) : ViewModel() {

    // Keyed by TITLE, not MediaStore albumId — see Destination.AlbumDetail
    // for why (MediaStore fragments one album across several albumIds).
    private val albumTitle: String = savedStateHandle.get<String>("albumTitle").orEmpty()

    private val _uiState = MutableStateFlow(AlbumDetailUiState(albumTitle = albumTitle))
    val uiState: StateFlow<AlbumDetailUiState> = _uiState.asStateFlow()

    init {
        if (albumTitle.isBlank()) {
            _uiState.value = AlbumDetailUiState(
                isLoading = false,
                errorMessage = "Album details are unavailable.",
                albumTitle = "Unavailable"
            )
        } else {
            viewModelScope.launch {
                var stats: GroupListenStats? = null
                repository.observeSongsForAlbum(albumTitle).collect { songs ->
                    val currentStats = stats ?: statsRepository.getStatsForAlbum(albumTitle).also { stats = it }
                    val topSongTitle = currentStats.topSongId?.let { id -> songs.firstOrNull { it.id == id }?.title }
                    val representativeArt = songs.firstNotNullOfOrNull {
                        it.artworkUri?.takeIf(::isDisplayableArtworkUri)
                    } ?: songs.firstOrNull()?.uriString.orEmpty()

                    _uiState.value = AlbumDetailUiState(
                        isLoading = false,
                        albumId = songs.firstOrNull()?.albumId ?: "",
                        representativeUriString = representativeArt,
                        albumTitle = songs.firstOrNull()?.album ?: albumTitle,
                        artist = songs.firstOrNull()?.artist.orEmpty(),
                        songs = songs,
                        stats = currentStats,
                        topSongTitle = topSongTitle
                    )
                }
            }
        }
    }

    fun playAll() {
        val songs = _uiState.value.songs
        if (songs.isNotEmpty()) playbackController.playSongsFromSongs(songs, 0)
    }

    fun playFrom(song: Song) {
        val songs = _uiState.value.songs
        val index = songs.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
        playbackController.playSongsFromSongs(songs, index)
    }
}
