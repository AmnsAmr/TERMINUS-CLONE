package com.necroware.terminusplayer.di

import com.necroware.terminusplayer.BuildConfig
import com.necroware.terminusplayer.data.repository.enrichment.AcoustIdConfig
import com.necroware.terminusplayer.data.repository.enrichment.AcoustIdKeyResolver
import com.necroware.terminusplayer.data.repository.enrichment.AndroidAcoustIdKeyResolver
import com.necroware.terminusplayer.data.repository.enrichment.AndroidLocalArtworkInspector
import com.necroware.terminusplayer.data.repository.enrichment.AudioFingerprintProvider
import com.necroware.terminusplayer.data.repository.enrichment.EnrichmentTransactionRunner
import com.necroware.terminusplayer.data.repository.enrichment.LocalAudioTagUpdater
import com.necroware.terminusplayer.data.repository.enrichment.LocalArtworkInspector
import com.necroware.terminusplayer.data.repository.enrichment.NoOpAudioFingerprintProvider
import com.necroware.terminusplayer.data.repository.enrichment.OkHttpRemoteImageInspector
import com.necroware.terminusplayer.data.repository.enrichment.RemoteImageInspector
import com.necroware.terminusplayer.data.repository.enrichment.RoomEnrichmentTransactionRunner
import com.necroware.terminusplayer.data.repository.enrichment.ScopedStorageAudioTagUpdater
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class EnrichmentModule {
    /**
     * Real Chromaprint audio fingerprinting remains explicitly disabled because no native
     * Chromaprint C/JNI library is bundled in this project; fallback remains MusicBrainz
     * and Cover Art Archive without unnecessary native binary dependencies.
     */
    @Binds
    @Singleton
    abstract fun bindAudioFingerprintProvider(impl: NoOpAudioFingerprintProvider): AudioFingerprintProvider

    @Binds
    @Singleton
    abstract fun bindRemoteImageInspector(impl: OkHttpRemoteImageInspector): RemoteImageInspector

    @Binds
    @Singleton
    abstract fun bindLocalArtworkInspector(impl: AndroidLocalArtworkInspector): LocalArtworkInspector

    @Binds
    @Singleton
    abstract fun bindEnrichmentTransactionRunner(impl: RoomEnrichmentTransactionRunner): EnrichmentTransactionRunner

    @Binds
    @Singleton
    abstract fun bindLocalAudioTagUpdater(impl: ScopedStorageAudioTagUpdater): LocalAudioTagUpdater

    @Binds
    @Singleton
    abstract fun bindAcoustIdKeyResolver(impl: AndroidAcoustIdKeyResolver): AcoustIdKeyResolver

    companion object {
        @Provides
        @Singleton
        fun provideAcoustIdConfig(): AcoustIdConfig =
            AcoustIdConfig(clientApiKey = BuildConfig.ACOUSTID_CLIENT_KEY)
    }
}
