package com.screenlake.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Coroutine dispatchers and the application scope (AC-1562).
 *
 * Classes take dispatchers as constructor parameters instead of writing `Dispatchers.IO`
 * inline, so tests can swap in a test dispatcher. Work that must outlive its caller runs in
 * the [ApplicationScope] scope instead of `GlobalScope` or an ad hoc `CoroutineScope(...)`.
 */
@Module
@InstallIn(SingletonComponent::class)
object DispatchersModule {

    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default

    @Provides
    @MainDispatcher
    fun provideMainDispatcher(): CoroutineDispatcher = Dispatchers.Main

    /**
     * One scope for the whole process. [SupervisorJob] keeps one failed child from cancelling
     * the others. There is no exception handler on purpose: an uncaught failure still reaches
     * the thread's default handler (and Crashlytics), the same as the `GlobalScope` launches
     * this scope replaces.
     */
    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(@DefaultDispatcher dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher)
}
