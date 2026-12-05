package com.necroware.terminusplayer.di

import android.content.Context
import androidx.room.Room
import com.necroware.terminusplayer.data.database.TerminusDatabase
import com.necroware.terminusplayer.data.database.dao.LikedSongDao
import com.necroware.terminusplayer.data.database.dao.PlayEventDao
import com.necroware.terminusplayer.data.database.dao.PlaylistDao
import com.necroware.terminusplayer.data.database.dao.SongDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): TerminusDatabase {
        val builder = Room.databaseBuilder(
            context,
            TerminusDatabase::class.java,
            TerminusDatabase.DATABASE_NAME
        )
            .addMigrations(
                TerminusDatabase.MIGRATION_5_6,
                TerminusDatabase.MIGRATION_6_7,
                TerminusDatabase.MIGRATION_7_8,
                TerminusDatabase.MIGRATION_8_9,
                TerminusDatabase.MIGRATION_9_10,
                TerminusDatabase.MIGRATION_10_11,
                TerminusDatabase.MIGRATION_11_12,
                TerminusDatabase.MIGRATION_12_13,
                TerminusDatabase.MIGRATION_13_14,
                TerminusDatabase.MIGRATION_14_15,
                TerminusDatabase.MIGRATION_15_16,
                TerminusDatabase.MIGRATION_16_17,
                TerminusDatabase.MIGRATION_17_18,
                TerminusDatabase.MIGRATION_18_19,
                TerminusDatabase.MIGRATION_19_20,
                TerminusDatabase.MIGRATION_20_21,
                TerminusDatabase.MIGRATION_21_22,
                TerminusDatabase.MIGRATION_22_23,
                TerminusDatabase.MIGRATION_23_24,
                TerminusDatabase.MIGRATION_24_25,
                TerminusDatabase.MIGRATION_25_26,
                TerminusDatabase.MIGRATION_26_27,
                TerminusDatabase.MIGRATION_27_28,
                TerminusDatabase.MIGRATION_28_29
            )
        return builder.build()
    }

    @Provides
    fun provideSongDao(db: TerminusDatabase): SongDao = db.songDao()

    @Provides
    fun provideLikedSongDao(db: TerminusDatabase): LikedSongDao = db.likedSongDao()

    @Provides
    fun providePlayEventDao(db: TerminusDatabase): PlayEventDao = db.playEventDao()

    @Provides
    fun providePlaylistDao(db: TerminusDatabase): PlaylistDao = db.playlistDao()

    @Provides
    fun provideLyricsCacheDao(db: TerminusDatabase): com.necroware.terminusplayer.data.database.dao.LyricsCacheDao = db.lyricsCacheDao()

    @Provides
    fun provideUploadQueueDao(db: TerminusDatabase): com.necroware.terminusplayer.data.database.dao.UploadQueueDao = db.uploadQueueDao()

    @Provides
    fun provideMetadataEnrichmentDao(db: TerminusDatabase): com.necroware.terminusplayer.data.database.dao.MetadataEnrichmentDao = db.metadataEnrichmentDao()
}
