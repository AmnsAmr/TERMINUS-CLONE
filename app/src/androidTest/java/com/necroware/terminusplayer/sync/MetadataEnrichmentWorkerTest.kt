package com.necroware.terminusplayer.sync

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.necroware.terminusplayer.coil.LocalArtworkDimensions
import com.necroware.terminusplayer.data.network.SystemNetworkState
import com.necroware.terminusplayer.data.prefs.OptionalWorkGate
import com.necroware.terminusplayer.data.prefs.SystemPowerSaverState
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.data.repository.enrichment.AcoustIdConfig
import com.necroware.terminusplayer.data.repository.enrichment.ArtworkQualityAssessor
import com.necroware.terminusplayer.data.repository.enrichment.BatchEnrichmentResult
import com.necroware.terminusplayer.data.repository.enrichment.EnrichmentOutcome
import com.necroware.terminusplayer.data.repository.enrichment.EnrichmentTransactionRunner
import com.necroware.terminusplayer.data.repository.enrichment.LocalArtworkInspector
import com.necroware.terminusplayer.data.repository.enrichment.MetadataEnrichmentRepository
import com.necroware.terminusplayer.data.repository.enrichment.NoOpAudioFingerprintProvider
import com.necroware.terminusplayer.data.repository.enrichment.ProbedImageMetadata
import com.necroware.terminusplayer.data.repository.enrichment.RemoteImageInspector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import javax.inject.Provider

@RunWith(AndroidJUnit4::class)
class MetadataEnrichmentWorkerTest {

    private lateinit var context: Context
    private lateinit var fakeRepo: FakeEnrichmentRepository
    private lateinit var fakeGate: FakeOptionalWorkGate
    private lateinit var fakeScheduler: FakeScheduler

    private class FakeOptionalWorkGate(context: Context) : OptionalWorkGate(
        UserPreferencesRepository(unusedProxy<androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>>(), null),
        SystemPowerSaverState(context)
    ) {
        var defer = false
        override suspend fun shouldDefer(): Boolean = defer
    }

    private class FakeScheduler(context: Context) : MetadataEnrichmentScheduler(context) {
        val scheduledSongs = mutableListOf<Pair<String, Boolean>>()
        val scheduledConnectedSongs = mutableListOf<Pair<String, Boolean>>()
        val scheduledBatches = mutableListOf<Triple<List<String>, String, Boolean>>()
        val continuations = mutableListOf<Triple<Int, Int, Boolean>>()
        val legacySweeps = mutableListOf<Boolean>()

        override fun scheduleSong(songId: String, force: Boolean) {
            scheduledSongs += songId to force
        }

        override fun scheduleSongWhenConnected(songId: String, force: Boolean) {
            scheduledConnectedSongs += songId to force
        }

        override fun scheduleBatch(songIds: List<String>, batchName: String, force: Boolean) {
            scheduledBatches += Triple(songIds, batchName, force)
        }

        override fun scheduleLibrarySweep(limit: Int, legacyMigration: Boolean) {
            legacySweeps += legacyMigration
        }

        override fun scheduleSweepContinuation(limit: Int, continuationStep: Int, legacyMigration: Boolean) {
            continuations += Triple(limit, continuationStep, legacyMigration)
        }
    }

    private class FakeEnrichmentRepository : MetadataEnrichmentRepository(
        songDao = unusedProxy(),
        enrichmentDao = unusedProxy(),
        lyricsCacheDao = unusedProxy(),
        musicBrainzApi = unusedProxy(),
        coverArtArchiveApi = unusedProxy(),
        acoustIdApi = unusedProxy(),
        audioFingerprintProvider = NoOpAudioFingerprintProvider(),
        acoustIdConfig = AcoustIdConfig(),
        artworkQualityAssessor = ArtworkQualityAssessor(object : RemoteImageInspector {
            override suspend fun inspect(url: String): ProbedImageMetadata? = null
        }),
        localArtworkInspector = object : LocalArtworkInspector {
            override fun inspectLocalArtwork(uriString: String): LocalArtworkDimensions =
                LocalArtworkDimensions(exists = false)
        },
        transactionRunner = object : EnrichmentTransactionRunner {
            override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
        },
        musicRepositoryProvider = Provider<MusicRepository> {
            throw UnsupportedOperationException("Unused in FakeEnrichmentRepository")
        },
        systemNetworkState = unusedNetworkState()
    ) {
        val singleCalls = mutableListOf<Pair<String, Boolean>>()
        var singleOutcome: EnrichmentOutcome = EnrichmentOutcome.Enriched("local:1", "ENRICHED", 0.95, setOf("album"), true)
        var batchOutcome: BatchEnrichmentResult = BatchEnrichmentResult(processed = 2, enriched = 2, skipped = 0)
        var moreCandidates = false

        override suspend fun enrichSong(songId: String, force: Boolean): EnrichmentOutcome {
            singleCalls += songId to force
            return singleOutcome
        }

        override suspend fun enrichBatch(
            songIds: List<String>?,
            limit: Int,
            force: Boolean,
            prioritizeMissingLyrics: Boolean
        ): BatchEnrichmentResult = batchOutcome

        override suspend fun hasMoreCandidates(prioritizeMissingLyrics: Boolean): Boolean = moreCandidates
    }

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        fakeRepo = FakeEnrichmentRepository()
        fakeGate = FakeOptionalWorkGate(context)
        fakeScheduler = FakeScheduler(context)
    }

    @Test
    fun defersWhenOptionalWorkGateBlocks() = runBlocking {
        fakeGate.defer = true
        val worker = buildWorker(workDataOf(MetadataEnrichmentWorker.KEY_SONG_ID to "local:1"))
        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertEquals(0, fakeRepo.singleCalls.size)
    }

    @Test
    fun runsSingleSongAndChainsLibrarySweepContinuation() = runBlocking {
        val singleWorker = buildWorker(workDataOf(MetadataEnrichmentWorker.KEY_SONG_ID to "local:1"))
        assertEquals(ListenableWorker.Result.success(), singleWorker.doWork())
        assertEquals(listOf("local:1" to false), fakeRepo.singleCalls)

        fakeRepo.moreCandidates = true
        fakeRepo.batchOutcome = BatchEnrichmentResult(processed = 25, enriched = 20, skipped = 5)
        val sweepWorker = buildWorker(
            workDataOf(
                MetadataEnrichmentWorker.KEY_BATCH_LIMIT to 25,
                MetadataEnrichmentWorker.KEY_CONTINUATION_STEP to 0
            )
        )
        val result = sweepWorker.doWork()
        assertEquals(
            ListenableWorker.Result.success(
                workDataOf(
                    MetadataEnrichmentWorker.KEY_PROCESSED_COUNT to 25,
                    MetadataEnrichmentWorker.KEY_ENRICHED_COUNT to 20
                )
            ),
            result
        )
        assertEquals(listOf(Triple(25, 1, false)), fakeScheduler.continuations)
    }

    @Test
    fun retriesMixedBatchWhenAnyTrackDeferred() = runBlocking {
        fakeRepo.moreCandidates = true
        fakeRepo.batchOutcome = BatchEnrichmentResult(
            processed = 25,
            enriched = 1,
            skipped = 0,
            deferredRetryIds = (2..25).map { "local:$it" }
        )
        val sweepWorker = buildWorker(workDataOf(MetadataEnrichmentWorker.KEY_BATCH_LIMIT to 25))
        assertEquals(ListenableWorker.Result.retry(), sweepWorker.doWork())
        assertEquals(0, fakeScheduler.continuations.size)
    }

    @Test
    fun offlineSingleSongSchedulesConnectedFollowUpWithoutBurningRetries() = runBlocking {
        fakeRepo.singleOutcome = EnrichmentOutcome.DeferredOffline("local:99", "Device offline")
        val worker = buildWorker(workDataOf(MetadataEnrichmentWorker.KEY_SONG_ID to "local:99"))
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals(listOf("local:99" to false), fakeScheduler.scheduledConnectedSongs)
    }

    @Test
    fun explicitMixedBatchSchedulesOnlyDeferredItemsIndependently() = runBlocking {
        fakeRepo.batchOutcome = BatchEnrichmentResult(
            processed = 3,
            enriched = 1,
            skipped = 0,
            deferredRetryIds = listOf("local:2"),
            deferredOfflineIds = listOf("local:3")
        )
        val worker = buildWorker(
            workDataOf(
                MetadataEnrichmentWorker.KEY_SONG_IDS to arrayOf("local:1", "local:2", "local:3")
            )
        )
        val result = worker.doWork()
        assertEquals(
            ListenableWorker.Result.success(
                workDataOf(
                    MetadataEnrichmentWorker.KEY_PROCESSED_COUNT to 3,
                    MetadataEnrichmentWorker.KEY_ENRICHED_COUNT to 1
                )
            ),
            result
        )
        assertEquals(2, fakeScheduler.scheduledBatches.size)
        assertTrue(fakeScheduler.scheduledBatches.any { it.first == listOf("local:3") && it.second == "offline-resume" })
        assertTrue(fakeScheduler.scheduledBatches.any { it.first == listOf("local:2") && it.second == "retry-resume" })
    }

    @Test
    fun sweepSupports20000SongLibrariesPastStep250WithoutExhaustingCap() = runBlocking {
        fakeRepo.moreCandidates = true
        fakeRepo.batchOutcome = BatchEnrichmentResult(processed = 25, enriched = 25, skipped = 0)
        val deepSweepWorker = buildWorker(
            workDataOf(
                MetadataEnrichmentWorker.KEY_BATCH_LIMIT to 25,
                MetadataEnrichmentWorker.KEY_CONTINUATION_STEP to 300
            )
        )
        assertEquals(
            ListenableWorker.Result.success(
                workDataOf(
                    MetadataEnrichmentWorker.KEY_PROCESSED_COUNT to 25,
                    MetadataEnrichmentWorker.KEY_ENRICHED_COUNT to 25
                )
            ),
            deepSweepWorker.doWork()
        )
        assertEquals(listOf(Triple(25, 301, false)), fakeScheduler.continuations)
    }

    @Test
    @Suppress("DEPRECATION")
    fun legacyLyricsCacheWorkerForwardsToMetadataEnrichmentScheduler() = runBlocking {
        val legacyWorker = TestListenableWorkerBuilder<LyricsCacheWorker>(context)
            .setInputData(workDataOf(LyricsCacheWorker.KEY_SONG_ID to "local:77"))
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = LyricsCacheWorker(appContext, workerParameters, fakeScheduler)
            })
            .build()

        assertEquals(ListenableWorker.Result.success(), legacyWorker.doWork())
        assertEquals(listOf("local:77" to false), fakeScheduler.scheduledSongs)
    }

    private fun buildWorker(inputData: androidx.work.Data): MetadataEnrichmentWorker =
        TestListenableWorkerBuilder<MetadataEnrichmentWorker>(context)
            .setInputData(inputData)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = MetadataEnrichmentWorker(appContext, workerParameters, fakeRepo, fakeGate, fakeScheduler)
            })
            .build()

    private companion object {
        inline fun <reified T> unusedProxy(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, _ ->
            if (method.name == "getData") kotlinx.coroutines.flow.flowOf(androidx.datastore.preferences.core.emptyPreferences())
            else throw UnsupportedOperationException("Unused in worker fake")
        } as T

        fun unusedNetworkState(): SystemNetworkState =
            SystemNetworkState(InstrumentationRegistry.getInstrumentation().targetContext)
    }
}
