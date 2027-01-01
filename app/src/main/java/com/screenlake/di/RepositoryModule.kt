package com.screenlake.di

import com.screenlake.data.repository.AccessibilityEventRepository
import com.screenlake.data.repository.DataStoreSettingsRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.PackageEventRepository
import com.screenlake.data.repository.RoomAccessibilityEventRepository
import com.screenlake.data.repository.RoomLogRepository
import com.screenlake.data.repository.RoomPackageEventRepository
import com.screenlake.data.repository.RoomScreenshotRepository
import com.screenlake.data.repository.RoomScreenshotZipRepository
import com.screenlake.data.repository.RoomSessionRepository
import com.screenlake.data.repository.RoomUploadStatsRepository
import com.screenlake.data.repository.ScreenshotRepository
import com.screenlake.data.repository.ScreenshotZipRepository
import com.screenlake.data.repository.SessionRepository
import com.screenlake.data.repository.SettingsRepository
import com.screenlake.data.repository.UploadStatsRepository
import com.screenlake.recorder.authentication.AmplifyAuthRepository
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.CredentialStore
import com.screenlake.recorder.authentication.EncryptedCredentialsStore
import com.screenlake.recorder.upload.S3UploadGateway
import com.screenlake.recorder.upload.UploadGateway
import com.screenlake.recorder.utilities.AndroidPermissionChecks
import com.screenlake.recorder.utilities.AppIcons
import com.screenlake.recorder.utilities.PackageManagerAppIcons
import com.screenlake.recorder.utilities.PermissionChecks
import com.screenlake.ui.record.RecordingCommands
import com.screenlake.ui.record.ServiceRecordingCommands
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Binds each repository interface to its implementation. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class RepositoryModule {

    @Binds
    abstract fun bindLogRepository(impl: RoomLogRepository): LogRepository

    @Binds
    abstract fun bindPermissionChecks(impl: AndroidPermissionChecks): PermissionChecks

    @Binds
    abstract fun bindAppIcons(impl: PackageManagerAppIcons): AppIcons

    @Binds
    abstract fun bindRecordingCommands(impl: ServiceRecordingCommands): RecordingCommands

    @Binds
    abstract fun bindAccessibilityEventRepository(impl: RoomAccessibilityEventRepository): AccessibilityEventRepository

    @Binds
    abstract fun bindPackageEventRepository(impl: RoomPackageEventRepository): PackageEventRepository

    @Binds
    abstract fun bindScreenshotRepository(impl: RoomScreenshotRepository): ScreenshotRepository

    @Binds
    abstract fun bindScreenshotZipRepository(impl: RoomScreenshotZipRepository): ScreenshotZipRepository

    @Binds
    abstract fun bindSessionRepository(impl: RoomSessionRepository): SessionRepository

    @Binds
    abstract fun bindSettingsRepository(impl: DataStoreSettingsRepository): SettingsRepository

    @Binds
    abstract fun bindUploadStatsRepository(impl: RoomUploadStatsRepository): UploadStatsRepository

    @Binds
    abstract fun bindCredentialStore(impl: EncryptedCredentialsStore): CredentialStore

    @Binds
    abstract fun bindAuthRepository(impl: AmplifyAuthRepository): AuthRepository

    @Binds
    abstract fun bindUploadGateway(impl: S3UploadGateway): UploadGateway
}
