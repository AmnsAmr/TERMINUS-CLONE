package com.necroware.terminusplayer.ui.screens.artistdetail

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.necroware.terminusplayer.data.model.Song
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

data class ArtistDetailUiState(
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val artist: String = "",
    val songs: List<Song> = emptyList(),
    val stats: GroupListenStats = GroupListenStats(0, 0L, null),
    val topSongTitle: String? = null
)

@HiltViewModel
class ArtistDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: MusicRepository,
    private val statsRepository: StatsRepository,
    private val playbackController: PlaybackController
) : ViewModel() {

    private val artist: String = savedStateHandle.get<String>("artist").orEmpty()

    private val _uiState = MutableStateFlow(ArtistDetailUiState(artist = artist))
    val uiState: StateFlow<ArtistDetailUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            if (artist.isBlank()) {
                _uiState.value = ArtistDetailUiState(
                    isLoading = false,
                    artist = "Unavailable",
                    errorMessage = "Artist details are unavailable."
                )
                return@launch
            }
            var stats: GroupListenStats? = null
            repository.observeSongsForArtist(artist).collect { songs ->
                val currentStats = stats ?: statsRepository.getStatsForArtist(artist).also { stats = it }
                val topSongTitle = currentStats.topSongId?.let { id -> songs.firstOrNull { it.id == id }?.title }

                _uiState.value = ArtistDetailUiState(
                    isLoading = false,
                    artist = artist,
                    songs = songs,
                    stats = currentStats,
                    topSongTitle = topSongTitle
                )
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
