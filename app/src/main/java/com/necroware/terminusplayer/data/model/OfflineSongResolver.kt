package com.necroware.terminusplayer.data.model

import com.necroware.terminusplayer.data.database.entity.SongEntity
import kotlin.math.abs

fun offlineTrackKey(title: String, artist: String): String =
    "${title.trim().lowercase()}|${artist.trim().lowercase()}"

fun resolveOfflineSongMatches(
    songs: List<Song>,
    localEntities: List<SongEntity>,
    likedSongIds: Set<String>,
    isAlreadyPlayable: (Song) -> Boolean = { it.providerId == "local" || !it.downloadedUri.isNullOrBlank() }
): List<Song> {
    if (songs.isEmpty()) return emptyList()

    val localsByServerId = localEntities.filter { !it.navidromeId.isNullOrBlank() }
        .groupBy { it.navidromeId.orEmpty() }
    val localsByTrack = localEntities.groupBy { offlineTrackKey(it.title, it.artist) }

    return songs.map { song ->
        if (isAlreadyPlayable(song)) return@map song

        val serverId = if (song.providerId == "navidrome") song.providerRemoteId else song.navidromeId.orEmpty()
        val candidateByServerId = localsByServerId[serverId].orEmpty()
        val candidateByTrack = localsByTrack[offlineTrackKey(song.title, song.artist)].orEmpty()

        val candidates = (candidateByServerId + candidateByTrack).distinctBy { it.remoteId }

        if (candidates.isEmpty()) {
            song
        } else {
            val bestMatch = candidates.minWithOrNull(
                compareBy<SongEntity>(
                    { !it.album.equals(song.album, ignoreCase = true) },
                    { abs(it.duration - song.duration) },
                    { it.remoteId }
                )
            ) ?: candidates.first()

            song.copy(
                id = bestMatch.remoteId,
                providerId = "local",
                providerRemoteId = bestMatch.providerRemoteId,
                uriString = bestMatch.uriString,
                downloadedUri = bestMatch.downloadedUri ?: song.downloadedUri,
                duration = if (bestMatch.duration > 0) bestMatch.duration else song.duration,
                albumId = bestMatch.albumId.ifBlank { song.albumId },
                navidromeId = serverId.ifBlank { bestMatch.navidromeId },
                artworkUri = song.artworkUri ?: bestMatch.artworkUri,
                isLiked = song.isLiked || bestMatch.remoteId in likedSongIds
            )
        }
    }
}
