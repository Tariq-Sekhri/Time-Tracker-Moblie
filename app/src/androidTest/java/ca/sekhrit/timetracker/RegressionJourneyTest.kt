package ca.sekhrit.timetracker

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** Packaged React and native SQLite against the runner's real backend. */
@RunWith(AndroidJUnit4::class)
class RegressionJourneyTest : RegressionHarness() {
    @Test
    fun upgradesVersionSevenAndPreservesRulesFromDuplicateCategories() {
        val helper = DatabaseHelper(context)
        SQLiteDatabase.create(null).use { database ->
            helper.onUpgrade(database, 7, 14)
            database.rawQuery("SELECT parent_id FROM categories WHERE name = 'Miscellaneous'", null).use {
                assertTrue("Upgrade did not create the fallback category", it.moveToFirst())
                assertTrue(it.isNull(0))
            }
        }
        SQLiteDatabase.create(null).use { database ->
            database.execSQL("CREATE TABLE categories (id INTEGER PRIMARY KEY, name TEXT NOT NULL, color TEXT, priority INTEGER NOT NULL DEFAULT 0)")
            database.execSQL("CREATE TABLE category_regex (id INTEGER PRIMARY KEY, category_id INTEGER NOT NULL REFERENCES categories(id), pattern TEXT NOT NULL)")
            database.execSQL("INSERT INTO categories (id, name) VALUES (1, 'Duplicate'), (2, 'Duplicate')")
            database.execSQL("INSERT INTO category_regex (category_id, pattern) VALUES (1, 'First'), (2, 'Second')")
            helper.onUpgrade(database, 13, 14)
            database.rawQuery("SELECT pattern, category_id FROM category_regex WHERE pattern IN ('First', 'Second') ORDER BY pattern", null).use {
                assertEquals(2, it.count)
                while (it.moveToNext()) assertEquals(1L, it.getLong(1))
            }
        }
    }

    @Test
    fun sameAddressWithDifferentServerIdentityClearsSyncCursorsAndKeepsLocalEdits() {
        resetAndConnect()
        try {
            launch()
            bridge("sync.now")
            val rules = context.getSharedPreferences(AppRulesStore.PREFS, 0)
            val notes = context.getSharedPreferences(NotesStore.PREFS, 0)
            val connected = context.getSharedPreferences("TimeTrackerPrefs", 0)
            assertTrue(rules.contains("sync_state"))
            assertTrue(notes.contains("sync_state"))
            bridge("skipped.add", JSONObject().put("pattern", "Local offline skip"))
            bridge("notes.save", JSONObject().put("text", "Local offline note"))
            assertTrue(connected.edit().putString("sync_server_id", "previous-server-identity").commit())
            bridge("sync.check", JSONObject().put("server", server))
            assertFalse(rules.contains("sync_state"))
            assertFalse(notes.contains("sync_state"))
            assertFalse(connected.contains("device_token"))
            assertEquals("Local offline note", notes.getString(NotesStore.CONTENT, null))
            assertTrue(DatabaseHelper(context).getSkippedApps().any { it.pattern == "Local offline skip" })
        } finally {
            finishTest()
        }
    }

    @Test
    fun rejectsIncompatiblePatternsBeforeSaving() {
        resetAndConnect()
        try {
            launch()
            val before = bridge("rules.get") as JSONObject
            val category = before.getJSONArray("categories").getJSONObject(0).getLong("id")
            val result = bridgeRejection("rules.regex.create", JSONObject().put("category_id", category).put("pattern", "(?=PDF)"))
            assertTrue(result.contains("not supported by Time Tracker sync"))
            val after = bridge("rules.get") as JSONObject
            assertEquals(before.getJSONArray("regexes").toString(), after.getJSONArray("regexes").toString())
        } finally {
            finishTest()
        }
    }

    @Test
    fun appGroupCombinesUsageFromDifferentPackages() {
        resetAndConnect(role = "logger")
        try {
            launch()
            bridge("rules.group.create", JSONObject().put("name", "Review group").put("pattern", "review[.]group[.]"))
            val start = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(10)
            DatabaseHelper(context).use { helper ->
                for (name in listOf("review.group.one", "review.group.two")) {
                    helper.writableDatabase.execSQL(
                        "INSERT INTO logs (package_name, start_timestamp, end_timestamp, duration) VALUES (?, ?, ?, ?)",
                        arrayOf<Any>(name, start, start + 60_000, 60),
                    )
                }
            }
            val result = bridge("usage", JSONObject().put("startMs", start).put("endMs", start + 60000)) as JSONObject
            val apps = result.getJSONArray("apps")
            val matches = (0 until apps.length()).map(apps::getJSONObject).filter { it.getString("label") == "Review group" }
            assertEquals(1, matches.size)
            assertEquals(120L, matches.single().getLong("seconds"))
        } finally {
            finishTest()
        }
    }

    @Test
    fun backingOutAndReopeningKeepsThePackagedAppAlive() {
        resetAndConnect()
        try {
            launch()
            eventually("The packaged home screen did not open") {
                js("document.querySelector('.bottom-nav [aria-current=page]')?.textContent") == "\"Home\""
            }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            eventually("Back did not move the app to the background") {
                scenario.state == Lifecycle.State.CREATED
            }
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            eventually("The packaged app did not return to the foreground") {
                scenario.state == Lifecycle.State.RESUMED
            }
            awaitShell("The WebView did not survive Back and return")
        } finally {
            finishTest()
        }
    }

    private fun editRule(before: String, after: String) {
        button(".bottom-nav button", "Rules")
        val search = "input[aria-label='Search matching rules']"
        eventually("Matching rules search did not appear") { js("Boolean(document.querySelector(${JSONObject.quote(search)}))") == "true" }
        input(search, before)
        val label = JSONObject.quote("Edit rule $before")
        eventually("Rule did not appear: $before") {
            js("[...document.querySelectorAll('.rule-actions button')].some(el => el.getAttribute('aria-label') === $label)") == "true"
        }
        assertEquals("true", js("""
            (() => {
                const edit = [...document.querySelectorAll('.rule-actions button')].find(el => el.getAttribute('aria-label') === $label);
                if (!edit) return false;
                edit.click();
                return true;
            })()
        """.trimIndent()))
        val pattern = "dialog[open] input.mono-input"
        eventually("Regex editor did not open") { js("Boolean(document.querySelector(${JSONObject.quote(pattern)}))") == "true" }
        input(pattern, after)
        button("dialog[open] button", "Save")
        eventually("Rule save did not finish") {
            js("!document.querySelector('dialog[open]')") == "true"
        }
        val rules = (bridge("rules.get") as JSONObject).getJSONArray("regexes")
        assertTrue((0 until rules.length()).any { rules.getJSONObject(it).getString("pattern") == after })
    }

    @Test
    fun desktopRulesClassifyActivityAndAndroidEditsReachTheServer() {
        resetAndConnect()
        fun snapshot(): JSONObject = JSONObject(api("/rules"))
        val initialRevision = snapshot().getLong("revision")
        assertTrue(initialRevision > 0)
        val logStart = requireNotNull(args.getString("logStart")).toLong()
        val range = JSONObject().put("startMs", logStart).put("endMs", logStart + TimeUnit.HOURS.toMillis(2))
        val original = "^Regression editor$"
        val edited = "^Regression editor for Android$"
        try {
            launch()
            bridge("sync.now")
            bridge("sync.subscribe", JSONObject().put("uuid", logger).put("name", "Regression Desktop"))
            bridge("sync.now")
            bridge("sync.now")
            val downloaded = bridge("logs", range) as JSONArray
            val log = (0 until downloaded.length()).map(downloaded::getJSONObject).single {
                it.optString("device_uuid") == logger && it.optString("app_name") == "Regression editor"
            }
            button(".bottom-nav button", "Calendar")
            eventually("Calendar view controls were not rendered") {
                js("Boolean(document.querySelector('.calendar-views button'))") == "true"
            }
            val dayStart = (bridge("state") as JSONObject).getJSONObject("settings").getInt("day_start_hour")
            val dateJson = js("""
                (() => {
                    const date = new Date(${log.getLong("start_timestamp")});
                    if (date.getHours() < $dayStart) date.setDate(date.getDate() - 1);
                    return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, '0'),
                        String(date.getDate()).padStart(2, '0')].join('-');
                })()
            """.trimIndent())
            input("input[aria-label='Selected day']", JSONArray("[$dateJson]").getString(0))
            button(".calendar-views button", "Week")
            eventually("Synced rule did not classify the activity in the week grid") {
                js("[...document.querySelectorAll('.mobile-calendar .fc-event')].some(el => el.textContent.includes('Coding'))") == "true"
            }
            button(".zoom-controls button", "+")
            eventually("Calendar zoom did not change") { js("document.querySelector('.zoom-level')?.textContent") == "\"150%\"" }

            editRule(original, edited)
            bridge("sync.now")
            val saved = snapshot()
            assertTrue(saved.getLong("revision") > initialRevision)
            val serverRules = saved.getJSONObject("payload").getJSONArray("category_rules")
            assertTrue((0 until serverRules.length()).any { serverRules.getJSONObject(it).getString("regex") == edited })
            assertFalse((0 until serverRules.length()).any { serverRules.getJSONObject(it).getString("regex") == original })
        } finally {
            finishTest()
        }
    }

    @Test
    fun readOnlyRuleEditsStayLocalAfterProcessRestart() {
        val edited = "^Regression editor for Android$"
        val readonly = "^Regression editor readonly$"
        fun snapshot(): JSONObject = JSONObject(api("/rules"))
        val saved = snapshot()
        try {
            launch()
            SyncManager.setReadOnly(context, true)
            editRule(edited, readonly)
            bridge("sync.now")
            val after = snapshot()
            assertEquals(saved.getLong("revision"), after.getLong("revision"))
            assertEquals(saved.getJSONObject("payload").toString(), after.getJSONObject("payload").toString())
        } finally {
            finishTest()
        }
    }
}
