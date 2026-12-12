package com.ebookreader.data.repository

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import com.ebookreader.domain.model.AppSettings
import com.ebookreader.domain.model.ReaderTypography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A value stored under a setting's key with another type (from a hand-edited backup, or
 * a key whose type changed) used to throw ClassCastException on every read, which
 * crashed the app at every launch.
 */
class SettingsTypeSafetyTest {

    @Test
    fun `a wrongly typed value reads as unset instead of crashing`() {
        val prefs = mutablePreferencesOf().apply {
            this[stringPreferencesKey("font_size")] = "huge"
            this[stringPreferencesKey("reader_paged")] = "yes"
            this[intPreferencesKey("theme")] = 3
        }
        val s = settingsFrom(prefs)
        assertEquals(ReaderTypography().fontSize, s.typography.fontSize)
        assertEquals(ReaderTypography().paged, s.typography.paged)
        assertEquals(AppSettings().theme, s.theme)
    }

    @Test
    fun `the next edit writes a wrongly typed key back with its own type`() {
        val prefs = mutablePreferencesOf().apply { this[stringPreferencesKey("font_size")] = "huge" }
        val edited = settingsFrom(prefs).let { it.copy(typography = it.typography.copy(fontSize = 21f)) }
        prefs.applyChanges(edited)
        assertEquals(21f, prefs.safe(SettingsKeys.FONT_SIZE))
    }

    @Test
    fun `every written setting has a type`() {
        val types = settingTypes()
        assertTrue(types["font_size"] is Float)
        assertTrue(types["reader_paged"] is Boolean)
        assertTrue(types["goal_minutes_day"] is Int)
        assertTrue(types["theme"] is String)
    }
}
