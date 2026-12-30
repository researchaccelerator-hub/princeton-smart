package com.screenlake.di

import com.screenlake.data.repository.AccessibilityEventRepository
import com.screenlake.data.repository.DataStoreSettingsRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.PackageEventRepository
import com.screenlake.data.repository.RoomAccessibilityEventRepository
import com.screenlake.data.repository.RoomLogRepository
import com.screenlake.data.repository.RoomPackageEventRepository
import com.screenlake.data.repository.SettingsRepository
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
    abstract fun bindAccessibilityEventRepository(impl: RoomAccessibilityEventRepository): AccessibilityEventRepository

    @Binds
    abstract fun bindPackageEventRepository(impl: RoomPackageEventRepository): PackageEventRepository

    @Binds
    abstract fun bindSettingsRepository(impl: DataStoreSettingsRepository): SettingsRepository
}
