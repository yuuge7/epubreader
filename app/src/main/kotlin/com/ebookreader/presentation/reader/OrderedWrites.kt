package com.ebookreader.presentation.reader

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Database writes that land in the order they were asked for, on a [scope] that outlives
 * the screen. Launched separately, a page saved before "finished" could be written after
 * it and take the book back to "reading", and an older place could replace a newer one.
 */
class OrderedWrites(private val scope: CoroutineScope) {
    private var last: Job? = null

    @Synchronized
    fun launch(write: suspend () -> Unit): Job {
        val before = last
        return scope.launch {
            before?.join()
            write()
        }.also { last = it }
    }
}
