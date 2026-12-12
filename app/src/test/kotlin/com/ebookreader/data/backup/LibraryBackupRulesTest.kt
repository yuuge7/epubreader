package com.ebookreader.data.backup

import com.ebookreader.data.repository.settingTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryBackupRulesTest {

    private fun typed(t: String, v: Any) = JSONObject().put("t", t).put("v", v)

    @Test
    fun `only known settings with their own type are restored`() {
        val json = JSONObject()
            .put("font_size", typed("s", "huge"))          // wrong type: a float setting
            .put("line_height", typed("f", 1.6))            // right
            .put("reader_paged", typed("b", true))          // right
            .put("theme", typed("s", "DARK"))               // right
            .put("goal_minutes_day", typed("i", "ten"))     // right tag, wrong value
            .put("not_a_setting", typed("s", "x"))          // unknown
            .put("sync_folder", typed("s", "content://x"))  // device-only
            .put("onboarding_completed", typed("b", false)) // device-only
            .put("opds_catalogs", "not an object")
        val restored = restorableSettings(json, settingTypes())
        assertEquals(setOf("line_height", "reader_paged", "theme"), restored.keys)
    }

    @Test
    fun `string sets need an array`() {
        val known = mapOf<String, Any>("tags" to setOf("a"))
        assertEquals(setOf("tags"), restorableSettings(JSONObject().put("tags", typed("ss", JSONArray(listOf("x")))), known).keys)
        assertEquals(emptySet<String>(), restorableSettings(JSONObject().put("tags", typed("ss", "x")), known).keys)
    }

    @Test
    fun `a cover's extension is never a path`() {
        assertEquals("jpg", coverExtension("covers/3.jpg"))
        assertEquals("png", coverExtension("covers/3.PNG"))
        assertEquals("jpg", coverExtension("covers/0.x/../../shared_prefs/evil"))
        assertEquals("jpg", coverExtension("covers/0"))
        assertEquals("jpg", coverExtension("covers/0.a/b.c d"))
        assertEquals("jpg", coverExtension("covers/0.toolongext"))
    }
}
