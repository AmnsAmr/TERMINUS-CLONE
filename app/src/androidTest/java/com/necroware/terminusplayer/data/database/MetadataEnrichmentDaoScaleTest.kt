package com.necroware.terminusplayer.data.database

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.necroware.terminusplayer.data.database.entity.MetadataEnrichmentEntity
import com.necroware.terminusplayer.data.database.entity.SongEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MetadataEnrichmentDaoScaleTest {

    private lateinit var database: TerminusDatabase

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, TerminusDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun sqlCandidateSelectionHandles5000SongsWithBoundedLimitAndIncrementalAdvance() = runBlocking {
        val songDao = database.songDao()
        val enrichmentDao = database.metadataEnrichmentDao()
        val now = System.currentTimeMillis()

        val songs = (1..5_000).map { i ->
            val missing = i % 2 == 0
            SongEntity(
                remoteId = "local:$i",
                providerId = "local",
                providerRemoteId = "$i",
                title = "Track $i",
                artist = if (missing) "Unknown Artist" else "Artist $i",
                album = if (missing) "Terminus" else "Album $i",
                albumId = "alb-$i",
                duration = 180_000L,
                uriString = "content://media/$i",
                dateAdded = i.toLong(),
                year = if (missing) 0 else 2020,
                artworkUri = if (missing) null else "https://example.com/art/$i.jpg"
            )
        }
        songs.chunked(900).forEach { songDao.upsertAll(it) }

        // Pre-seed one future-backoff FAILED row and one ENRICHED row to verify filtering.
        enrichmentDao.upsert(
            MetadataEnrichmentEntity(
                songId = "local:2",
                status = MetadataEnrichmentEntity.STATUS_FAILED,
                nextRetryAfterEpochMs = now + 600_000L
            )
        )
        enrichmentDao.upsert(
            MetadataEnrichmentEntity(
                songId = "local:4",
                status = MetadataEnrichmentEntity.STATUS_ENRICHED
            )
        )

        val firstBatch = enrichmentDao.findCandidateSongIds(
            limit = 25,
            nowEpochMs = now,
            maxValidYear = 2027,
            negativeLyricsExpiredBeforeMs = now - 86_400_000L
        )
        assertEquals(25, firstBatch.size)
        assertFalse("local:2" in firstBatch)
        assertFalse("local:4" in firstBatch)
        assertTrue(firstBatch.all { id -> id.removePrefix("local:").toInt() % 2 == 0 })

        // Marking the first batch ENRICHED + LYRICS_CACHED advances cleanly to the next 25 candidates.
        enrichmentDao.upsertAll(
            firstBatch.map { id ->
                MetadataEnrichmentEntity(
                    songId = id,
                    status = MetadataEnrichmentEntity.STATUS_ENRICHED,
                    lyricsStatus = MetadataEnrichmentEntity.LYRICS_CACHED
                )
            }
        )
        val secondBatch = enrichmentDao.findCandidateSongIds(
            limit = 25,
            nowEpochMs = now,
            maxValidYear = 2027,
            negativeLyricsExpiredBeforeMs = now - 86_400_000L
        )
        assertEquals(25, secondBatch.size)
        assertTrue(secondBatch.intersect(firstBatch.toSet()).isEmpty())

        // Also ensure LYRICS_NOT_FOUND respects 24h negative-cache TTL: skipped when fresh, eligible when expired.
        val completeSong = SongEntity(
            remoteId = "local:9001",
            providerId = "local",
            providerRemoteId = "9001",
            title = "Complete Song",
            artist = "Complete Artist",
            album = "Complete Album",
            albumId = "alb-complete",
            duration = 200_000L,
            uriString = "content://media/9001",
            dateAdded = 9001L,
            year = 2021,
            artworkUri = "https://example.com/art/9001.jpg"
        )
        songDao.upsertAll(listOf(completeSong))
        enrichmentDao.upsert(
            MetadataEnrichmentEntity(
                songId = "local:9001",
                status = MetadataEnrichmentEntity.STATUS_PARTIAL,
                lyricsStatus = MetadataEnrichmentEntity.LYRICS_NOT_FOUND,
                updatedAtEpochMs = now - 3_600_000L // 1h ago (< 24h TTL)
            )
        )
        val beforeExpiry = enrichmentDao.findCandidateSongIds(
            limit = 5000,
            nowEpochMs = now,
            maxValidYear = 2027,
            negativeLyricsExpiredBeforeMs = now - 86_400_000L
        )
        assertFalse("local:9001" in beforeExpiry)

        val afterExpiry = enrichmentDao.findCandidateSongIds(
            limit = 5000,
            nowEpochMs = now + 90_000_000L,
            maxValidYear = 2027,
            negativeLyricsExpiredBeforeMs = (now + 90_000_000L) - 86_400_000L
        )
        assertTrue("local:9001" in afterExpiry)
    }

    @Test
    fun sqlCandidateSelectionScalesTo20000SongsUnderBoundedLimit() = runBlocking {
        val songDao = database.songDao()
        val enrichmentDao = database.metadataEnrichmentDao()
        val now = System.currentTimeMillis()

        val songs = (1..20_000).map { i ->
            val eligible = i <= 100
            SongEntity(
                remoteId = "local:20k:$i",
                providerId = "local",
                providerRemoteId = "20k:$i",
                title = "Track $i",
                artist = "Artist ${(i - 1) / 10}",
                album = "Album ${(i - 1) / 10}",
                albumId = "alb-${(i - 1) / 10}",
                duration = 180_000L,
                uriString = "content://media/20k/$i",
                dateAdded = i.toLong(),
                year = if (eligible) 0 else 2020,
                artworkUri = if (eligible) null else "https://example.com/art/$i.jpg"
            )
        }
        songs.chunked(900).forEach { songDao.upsertAll(it) }
        val completedEntities = songs.drop(100).map { s ->
            MetadataEnrichmentEntity(
                songId = s.remoteId,
                status = MetadataEnrichmentEntity.STATUS_ENRICHED,
                lyricsStatus = MetadataEnrichmentEntity.LYRICS_CACHED,
                updatedAtEpochMs = now
            )
        }
        completedEntities.chunked(900).forEach { enrichmentDao.upsertAll(it) }

        val batch = enrichmentDao.findCandidateSongIds(
            limit = 25,
            nowEpochMs = now,
            maxValidYear = 2027,
            negativeLyricsExpiredBeforeMs = now - 86_400_000L
        )
        assertEquals(25, batch.size)
        assertEquals(0, enrichmentDao.getAllSyncProjections().let { projections ->
            projections.count { it.songId in batch }
        })
    }
}
