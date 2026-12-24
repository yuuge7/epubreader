package com.ebookreader.di

import android.util.Log
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Scope that outlives any single ViewModel.
 *
 * Needed for the last write of a reading session: `ViewModel.clear()` cancels
 * `viewModelScope` *before* it calls `onCleared()`, so anything launched there is
 * dropped on the floor. Final position/time flushes go through this scope instead.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

@Module
@InstallIn(SingletonComponent::class)
object CoroutinesModule {

    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            // Work with no screen to report to: one write that fails (a full disk) is lost
            // and logged, rather than taking down the book being read.
            CoroutineExceptionHandler { _, e -> Log.e("EBookReader", "Background work failed", e) }
    )
}
