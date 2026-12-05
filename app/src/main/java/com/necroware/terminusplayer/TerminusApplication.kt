package com.necroware.terminusplayer

import android.app.Application
import androidx.work.Configuration
import androidx.hilt.work.HiltWorkerFactory
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.imageLoader
import com.necroware.terminusplayer.coil.LocalAudioArtFetcher
import com.necroware.terminusplayer.coil.evictLocalArtworkInspectionCache
import com.necroware.terminusplayer.data.repository.enrichment.ArtworkInvalidationBus
import com.necroware.terminusplayer.ui.components.evictLastLoadedArtKeys
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltAndroidApp
class TerminusApplication : Application(), Configuration.Provider, ImageLoaderFactory {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory
    
    @Inject
    lateinit var okHttpClient: OkHttpClient

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(okHttpClient)
            .components {
                add(LocalAudioArtFetcher.Keyer())
                add(LocalAudioArtFetcher.Factory(this@TerminusApplication))
            }
            .build()
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    override fun onCreate() {
        super.onCreate()

        appScope.launch {
            ArtworkInvalidationBus.invalidatedKeys.collect { invalidatedKeys ->
                evictLastLoadedArtKeys(invalidatedKeys)
                evictLocalArtworkInspectionCache(invalidatedKeys)
                evictArtworkFromCoilCaches(imageLoader, invalidatedKeys)
            }
        }
        
        val periodicRequest = androidx.work.PeriodicWorkRequestBuilder<com.necroware.terminusplayer.sync.LibrarySyncWorker>(
            12, java.util.concurrent.TimeUnit.HOURS
        ).build()
        
        val workManager = androidx.work.WorkManager.getInstance(this)
        workManager.enqueueUniquePeriodicWork(
            "LibrarySyncWorker",
            androidx.work.ExistingPeriodicWorkPolicy.KEEP,
            periodicRequest
        )
    }
}

@coil.annotation.ExperimentalCoilApi
internal fun evictArtworkFromCoilCaches(imageLoader: ImageLoader, invalidatedKeys: Set<String>) {
    if (invalidatedKeys.isEmpty()) return
    imageLoader.memoryCache?.let { memCache ->
        memCache.keys.filter { it.key in invalidatedKeys }.forEach { memCache.remove(it) }
    }
    imageLoader.diskCache?.let { disk ->
        invalidatedKeys.forEach { disk.remove(it) }
    }
}
