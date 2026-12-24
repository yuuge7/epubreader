package com.ebookreader.data.repository

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * When books were last marked unread. A book marked unread and one never opened look the
 * same in the library, and a sync gives a book never opened the place another device (or
 * this one, earlier) left it at: without this, marking a book unread was undone by the
 * next sync.
 */
@Singleton
class ProgressResets @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("progress_resets", Context.MODE_PRIVATE)

    fun mark(bookId: Long) = prefs.edit { putLong(bookId.toString(), System.currentTimeMillis()) }

    fun at(bookId: Long): Long? = prefs.getLong(bookId.toString(), 0L).takeIf { it > 0 }
}
