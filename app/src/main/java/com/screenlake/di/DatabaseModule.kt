package com.screenlake.di

import android.content.Context
import androidx.room.Room
import com.amplifyframework.auth.AuthCategoryBehavior
import com.amplifyframework.core.Amplify
import com.screenlake.data.database.MIGRATION_2_3
import com.screenlake.data.database.MIGRATION_3_4
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.dao.AccessibilityEventDao
import com.screenlake.data.database.dao.AppSegmentDao
import com.screenlake.data.database.dao.LogEventDao
import com.screenlake.data.database.dao.PackageEventDao
import com.screenlake.data.database.dao.PanelDao
import com.screenlake.data.database.dao.RestrictedAppDao
import com.screenlake.data.database.dao.ScreenshotDao
import com.screenlake.data.database.dao.ScreenshotZipDao
import com.screenlake.data.database.dao.ScrollEventDao
import com.screenlake.data.database.dao.SessionDao
import com.screenlake.data.database.dao.SettingsDao
import com.screenlake.data.database.dao.TopicSeenDao
import com.screenlake.data.database.dao.UploadDailyDao
import com.screenlake.data.database.dao.UploadHistoryDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.AwsService
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.ScreenshotZipRepository
import com.screenlake.recorder.authentication.CognitoSessionAuthenticator
import com.screenlake.recorder.authentication.RealCognitoSessionAuthenticator
import com.screenlake.recorder.services.RealUploadHandler
import com.screenlake.recorder.services.UploadHandler
import com.screenlake.recorder.upload.UploadGateway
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
    fun provideDatabase(@ApplicationContext context: Context): ScreenshotDatabase = Room.databaseBuilder(
        context = context,
        klass = ScreenshotDatabase::class.java,
        name = ScreenshotDatabase.DATABASE_NAME
    )
        // Keeps pending data from schema 2 (1.50.x) and later. Schema 1 has no migration
        // path and is still recreated.
        .addMigrations(MIGRATION_2_3, MIGRATION_3_4)
        .fallbackToDestructiveMigration()
        .build()

    // Built here, not resolved through Hilt: RealUploadHandler is annotated @Singleton and holds
    // per-run state, and this binding has always given each resolution its own instance.
    @Provides
    fun provideUploadHandler(
        context: Context,
        awsService: AwsService,
        accountRepository: AccountRepository,
        screenshotZipRepository: ScreenshotZipRepository,
        logRepository: LogRepository,
        uploadGateway: UploadGateway,
        captureState: CaptureStateRepository
    ): UploadHandler = RealUploadHandler(
        context,
        awsService,
        accountRepository,
        screenshotZipRepository,
        logRepository,
        uploadGateway,
        captureState
    )

    /** Amplify's Auth category, behind [com.screenlake.recorder.authentication.AuthRepository]. */
    @Provides
    fun provideAuthCategory(): AuthCategoryBehavior = Amplify.Auth

    // Fixes a pre-existing gap from Task 3 of the AC-1043 plan: CognitoSessionAuthenticator
    // (interface) and RealCognitoSessionAuthenticator (impl) were added without ever wiring a
    // Hilt binding between them. This went unnoticed because nothing routed Util (now S3UploadGateway) through Hilt
    // until this task, so the AuthRecoveryManager -> CognitoSessionAuthenticator chain was never
    // actually resolved by the DI graph before now.
    @Provides
    fun provideCognitoSessionAuthenticator(impl: RealCognitoSessionAuthenticator): CognitoSessionAuthenticator = impl

    @Provides
    fun provideRestrictedAppDao(database: ScreenshotDatabase): RestrictedAppDao = database.getRestrictedAppDao()

    @Provides
    fun provideSettingsDao(database: ScreenshotDatabase): SettingsDao = database.getSettingsDao()

    @Provides
    fun provideScreenshotDao(database: ScreenshotDatabase): ScreenshotDao = database.getScreenshotDao()

    @Provides
    fun provideScreenshotZipDao(database: ScreenshotDatabase): ScreenshotZipDao = database.getScreenshotZipDao()

    @Provides
    fun provideUserDao(database: ScreenshotDatabase): UserDao = database.getUserDao()

    @Provides
    fun provideLogEventDao(database: ScreenshotDatabase): LogEventDao = database.getLogEventDao()

    @Provides
    fun provideScrollEventDao(database: ScreenshotDatabase): ScrollEventDao = database.getScrollEventDao()

    @Provides
    fun provideAccessibilityEventDao(database: ScreenshotDatabase): AccessibilityEventDao =
        database.getAccessibilityEventDao()

    @Provides
    fun provideAppSegmentDao(database: ScreenshotDatabase): AppSegmentDao = database.getAppSegmentDao()

    @Provides
    fun providePanelDao(database: ScreenshotDatabase): PanelDao = database.getPanelDao()

    @Provides
    fun provideSessionDao(database: ScreenshotDatabase): SessionDao = database.getSessionDao()

    @Provides
    fun provideUploadHistoryDao(database: ScreenshotDatabase): UploadHistoryDao = database.getUploadHistoryDao()

    @Provides
    fun provideUploadDailyDao(database: ScreenshotDatabase): UploadDailyDao = database.getUploadDailyDao()

    @Provides
    fun provideTopicSeenDao(database: ScreenshotDatabase): TopicSeenDao = database.getTopicSeenDao()

    @Provides
    fun providePackageEventDao(database: ScreenshotDatabase): PackageEventDao = database.getPackageEventDao()
}
