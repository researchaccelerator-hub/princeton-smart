package com.screenlake.di

import javax.inject.Qualifier

/** [kotlinx.coroutines.Dispatchers.IO]: blocking disk, database and network work. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher

/** [kotlinx.coroutines.Dispatchers.Default]: CPU-bound work such as image processing and OCR. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class DefaultDispatcher

/** [kotlinx.coroutines.Dispatchers.Main]: UI work. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class MainDispatcher

/**
 * App-wide [kotlinx.coroutines.CoroutineScope] for work that must outlive a screen or a
 * service, such as fire-and-forget log writes. It lives as long as the process.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope
