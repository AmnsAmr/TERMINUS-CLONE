package com.necroware.terminusplayer.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.necroware.terminusplayer.data.database.entity.SongEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SongDao {

    @Query("SELECT * FROM songs ORDER BY title COLLATE NOCASE ASC")
    fun observeAllSongs(): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE title LIKE '%' || :query || '%' OR artist LIKE '%' || :query || '%' OR album LIKE '%' || :query || '%'")
    fun searchSongs(query: String): Flow<List<SongEntity>>

    @Query("SELECT DISTINCT artist FROM songs ORDER BY artist COLLATE NOCASE ASC")
    fun observeAllArtists(): Flow<List<String>>

    @Query("SELECT * FROM songs WHERE artist = :artist ORDER BY album, trackNumber ASC")
    fun observeSongsByArtist(artist: String): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE albumId = :albumId ORDER BY trackNumber ASC")
    fun observeSongsByAlbum(albumId: String): Flow<List<SongEntity>>

    /**
     * Merges every MediaStore albumId that shares the same album title
     * (case-insensitive). MediaStore commonly assigns a distinct albumId
     * per track when per-track artist/feature tags differ, which otherwise
     * fragments one real album into many list entries.
     */
    @Query("SELECT * FROM songs WHERE TRIM(album) = TRIM(:albumTitle) COLLATE NOCASE ORDER BY trackNumber ASC")
    fun observeSongsByAlbumTitle(albumTitle: String): Flow<List<SongEntity>>

    @Query("SELECT DISTINCT folderPath FROM songs ORDER BY folderPath ASC")
    fun observeAllFolders(): Flow<List<String>>

    @Query("SELECT * FROM songs WHERE folderPath = :folderPath ORDER BY title ASC")
    fun observeSongsByFolder(folderPath: String): Flow<List<SongEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(songs: List<SongEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSong(song: SongEntity)


    @Query("SELECT * FROM songs WHERE remoteId = :id LIMIT 1")
    suspend fun getById(id: String): SongEntity?

    @Query("SELECT * FROM songs WHERE remoteId = :id LIMIT 1")
    fun observeById(id: String): Flow<SongEntity?>

    @Query("SELECT * FROM songs WHERE remoteId IN (:ids)")
    fun observeByIds(ids: List<String>): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE uriString = :uri OR downloadedUri = :uri ORDER BY CASE WHEN providerId = 'local' THEN 0 ELSE 1 END LIMIT 1")
    suspend fun getByUri(uri: String): SongEntity?

    @Query("SELECT * FROM songs WHERE remoteId IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<SongEntity>

    @Query("SELECT * FROM songs WHERE (providerId = 'navidrome' AND providerRemoteId IN (:ids)) OR navidromeId IN (:ids)")
    suspend fun getByNavidromeIds(ids: List<String>): List<SongEntity>

    @Query("SELECT * FROM songs WHERE providerId = 'local' AND navidromeId IN (:ids)")
    suspend fun getLocalSongsByNavidromeIds(ids: List<String>): List<SongEntity>

    @Query("SELECT * FROM songs WHERE providerId = 'local' AND TRIM(title) COLLATE NOCASE IN (:titles)")
    suspend fun getLocalSongsByTitles(titles: List<String>): List<SongEntity>

    @Query("SELECT * FROM songs")
    suspend fun getAllSongs(): List<SongEntity>

    @Query("SELECT * FROM songs WHERE TRIM(genre) != ''")
    suspend fun getSongsWithGenres(): List<SongEntity>

    @Query("SELECT DISTINCT genre FROM songs WHERE TRIM(genre) != '' ORDER BY genre COLLATE NOCASE ASC")
    fun observeGenreTags(): Flow<List<String>>

    @Query("DELETE FROM songs WHERE remoteId IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM songs WHERE providerId = 'local' AND folderPath = :folderPath")
    suspend fun deleteLocalSongsInFolder(folderPath: String)

    @Query("UPDATE songs SET downloadedUri = :uri WHERE remoteId = :songId")
    suspend fun setDownloadedUri(songId: String, uri: String?)

    @Query("UPDATE songs SET navidromeId = :serverId WHERE remoteId = :localSongId AND providerId = 'local' AND (navidromeId IS NULL OR navidromeId = :serverId) AND NOT EXISTS (SELECT 1 FROM songs other WHERE other.providerId = 'local' AND other.navidromeId = :serverId AND other.remoteId != :localSongId)")
    suspend fun linkLocalSongToNavidrome(localSongId: String, serverId: String): Int

    @Query("UPDATE songs SET title = :title, artist = :artist, album = :album, year = :year, artworkUri = :artworkUri WHERE remoteId = :songId")
    suspend fun applyEnrichedMetadata(
        songId: String,
        title: String,
        artist: String,
        album: String,
        year: Int,
        artworkUri: String?
    ): Int

    @Query("SELECT * FROM songs ORDER BY dateAdded DESC LIMIT :limit")
    suspend fun mostRecentlyAdded(limit: Int): List<SongEntity>

    @Query("SELECT genre, COUNT(*) AS songCount FROM songs WHERE TRIM(genre) != '' GROUP BY genre HAVING COUNT(*) >= 3 ORDER BY songCount DESC LIMIT :limit")
    suspend fun getTopGenres(limit: Int): List<GenreWithSongCount>

    @Query("SELECT * FROM songs WHERE genre = :genre ORDER BY RANDOM() LIMIT :limit")
    suspend fun getSongsByGenre(genre: String, limit: Int): List<SongEntity>

    @Query("SELECT artist, COUNT(*) as songCount FROM songs GROUP BY artist ORDER BY artist COLLATE NOCASE ASC")
    fun observeAllArtistsWithSongCount(): Flow<List<ArtistWithSongCount>>

    @Query("SELECT COUNT(*) FROM songs")
    fun observeSongCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM songs")
    suspend fun count(): Int
}

data class ArtistWithSongCount(
    val artist: String,
    val songCount: Int
)

data class GenreWithSongCount(
    val genre: String,
    val songCount: Int
)
