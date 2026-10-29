package com.necroware.terminusplayer.di

import com.necroware.terminusplayer.data.updater.ApkPackageVerifier
import com.necroware.terminusplayer.data.updater.AppUpdateRepository
import com.necroware.terminusplayer.data.updater.DefaultApkPackageVerifier
import com.necroware.terminusplayer.data.updater.DefaultAppUpdateRepository
import com.necroware.terminusplayer.data.updater.DefaultManifestSignatureVerifier
import com.necroware.terminusplayer.data.updater.DefaultSha256ChecksumVerifier
import com.necroware.terminusplayer.data.updater.ManifestSignatureVerifier
import com.necroware.terminusplayer.data.updater.Sha256ChecksumVerifier
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class UpdateModule {

    @Binds
    @Singleton
    abstract fun bindAppUpdateRepository(impl: DefaultAppUpdateRepository): AppUpdateRepository

    @Binds
    @Singleton
    abstract fun bindApkPackageVerifier(impl: DefaultApkPackageVerifier): ApkPackageVerifier

    companion object {
        @Provides
        @Singleton
        fun provideSha256ChecksumVerifier(): Sha256ChecksumVerifier {
            return DefaultSha256ChecksumVerifier()
        }

        @Provides
        @Singleton
        fun provideManifestSignatureVerifier(): ManifestSignatureVerifier {
            // Null public key permits unsigned test manifests during development;
            // when a key is embedded, signature validation is strictly enforced.
            return DefaultManifestSignatureVerifier(publicKeyDerBase64 = null)
        }
    }
}
