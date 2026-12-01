package ca.sekhrit.timetracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Shared timers, read-only isolation, subscriptions, and week navigation against the runner's disposable backend. */
@RunWith(AndroidJUnit4::class)
class RegressionManualTimerTest : RegressionHarness() {
    private val loggerToken: String get() = requireNotNull(args.getString("loggerToken"))
    private val seeded: Int get() = requireNotNull(args.getString("seeded")).toInt()
    private fun now() = System.currentTimeMillis() / 1000

    private fun serverTimer(): JSONObject? = api("/manual/timer").let { if (it == "null") null else JSONObject(it) }
    private fun serverEntries(): List<JSONObject> = JSONArray(api("/manual/entries?after=0")).let { rows -> (0 until rows.length()).map(rows::getJSONObject) }
    private fun localTimer(): JSONObject? = state().optJSONObject("timer")
    private fun localEntries(): List<JSONObject> = state().optJSONArray("manualEntries")?.let { rows -> (0 until rows.length()).map(rows::getJSONObject) }.orEmpty()
    private fun connectTimer() {
        bridge("sync.now", seconds = 60)
        eventually("Manual timer socket did not connect", 30) { state().optString("timerStatus") == "CONNECTED" }
    }
    private fun timer(session: String, title: String, start: Long) =
        JSONObject().put("session_id", session).put("title", title).put("project_name", JSONObject.NULL).put("start_time", start)

    private fun remoteIds(): List<Long> =
        DatabaseHelper(context).readableDatabase.rawQuery(
            "SELECT id FROM ${DatabaseHelper.TABLE_REMOTE_LOGS} WHERE device_uuid = ? ORDER BY id", arrayOf(logger)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    private fun syncUntil(message: String, condition: () -> Boolean) {
        repeat(8) {
            bridge("sync.now", seconds = 60)
            if (condition()) return
        }
        fail(message)
    }

    @Test
    fun timerStartedOnDesktopIsStoppedFromTheAndroidUiAndRecordedOnce() {
        resetAndConnect()
        try {
            launch()
            connectTimer()
            val session = requireNotNull(args.getString("desktopTimerSession"))
            val start = now() - 900
            send("PUT", "/manual/timer", loggerToken, timer(session, "Desktop regression timer", start))

            // The socket push, not a manual refresh, must bring the running timer into the visible card.
            eventually("Desktop timer did not reach the Android timer card", 30) {
                js("""(() => {
                    const card = document.querySelector('.timer-card.running');
                    return Boolean(card && card.querySelector('.timer-elapsed') &&
                        card.querySelector("input[aria-label='What are you working on?']").value === 'Desktop regression timer');
                })()""") == "true"
            }
            assertEquals(session, localTimer()?.getString("session_id"))
            button(".timer-card button", "Stop")

            eventually("Stopped timer was not recorded on the server", 30) {
                serverEntries().any { it.getString("session_id") == session && it.getString("device_uuid") == uuid }
            }
            assertNull("Stopping on Android must clear the shared timer", serverTimer())
            eventually("Local entry was not acknowledged") {
                localEntries().any { it.getString("session_id") == session && it.getBoolean("synced") }
            }
            val recorded = serverEntries().single { it.getString("session_id") == session }
            assertEquals(start, recorded.getLong("start_time"))
            assertTrue(recorded.getLong("end_time") > start + 800)
            eventually("Timer card did not return to idle") { js("Boolean(document.querySelector('.timer-card:not(.running)'))") == "true" }
        } finally {
            finishTest()
        }
    }

    @Test
    fun desktopTimerEntrySurvivesProcessRestart() {
        val session = requireNotNull(args.getString("desktopTimerSession"))
        try {
            launch()
            connectTimer()
            assertEquals("Restart re-uploaded the session", 1, serverEntries().count { it.getString("session_id") == session })
            assertEquals(1, localEntries().count { it.getString("session_id") == session })
            assertNull(localTimer())

            // Intentional rejection: nothing is running, so nothing must be recorded.
            val entriesBefore = serverEntries().size
            assertEquals("No running timer", bridgeRejection("timer.stop", JSONObject().put("title", "Ghost").put("project", JSONObject.NULL)))
            assertEquals(entriesBefore, serverEntries().size)
        } finally {
            finishTest()
        }
    }

    @Test
    fun timerStartedOnAndroidIsSharedAndStoppedFromDesktop() {
        resetAndConnect()
        try {
            launch()
            connectTimer()
            input(".timer-card input[aria-label='What are you working on?']", "Android regression timer")
            button(".timer-card button", "Start")
            eventually("Android timer did not reach the server", 30) { serverTimer()?.optString("device_uuid") == uuid }
            val shared = checkNotNull(serverTimer())
            assertEquals("Android regression timer", shared.getString("title"))
            eventually("Android does not show its own shared timer") { localTimer()?.getString("session_id") == shared.getString("session_id") }

            // Intentional rejection: the desktop cannot start a second timer over the shared one.
            val conflict = JSONObject(send("PUT", "/manual/timer", loggerToken, timer(UUID.randomUUID().toString(), "Desktop rival", now() - 10), expected = 409))
            assertEquals(shared.getString("session_id"), conflict.getString("session_id"))
            assertEquals(shared.getString("session_id"), localTimer()?.getString("session_id"))

            val start = shared.getLong("start_time")
            // Match the desktop timer's one-second minimum when both actions happen in the same second.
            api("/manual/entries", loggerToken, JSONObject().put("session_id", shared.getString("session_id"))
                .put("title", "Android regression timer").put("project_name", JSONObject.NULL)
                .put("start_time", start).put("end_time", maxOf(now(), start + 1)))
            eventually("Desktop stop did not clear the Android timer", 30) { localTimer() == null }
            eventually("Timer card did not return to idle") { js("Boolean(document.querySelector('.timer-card:not(.running)'))") == "true" }
            assertNull(serverTimer())
            assertEquals(1, serverEntries().count { it.getString("session_id") == shared.getString("session_id") })
        } finally {
            finishTest()
        }
    }

    @Test
    fun readOnlyEditsStayOnTheDeviceAndRemoteEntriesStillArrive() {
        resetAndConnect()
        try {
            launch()
            connectTimer()
            SyncManager.setReadOnly(context, true)
            val notesBefore = JSONObject(api("/notes"))
            val projectsBefore = api("/manual/projects")
            val entriesBefore = serverEntries().size

            bridge("notes.save", JSONObject().put("text", "Read-only local note").put("expectedText", notesBefore.optString("text")))
            bridge("timer.save", JSONObject().put("title", "Read-only timer").put("project", JSONObject.NULL))
            assertEquals("Read-only timer", localTimer()?.getString("title"))
            bridge("manual.category.create", JSONObject().put("name", "Read-only project").put("parent", JSONObject.NULL))
            bridge("timer.stop", JSONObject().put("title", "Read-only timer").put("project", "Read-only project"))
            val local = localEntries().single { it.getString("title") == "Read-only timer" }
            assertFalse(local.getBoolean("synced"))
            bridge("sync.now", seconds = 60)
            bridge("sync.now", seconds = 60)

            assertEquals("Read-only note reached the server", notesBefore.getLong("revision"), JSONObject(api("/notes")).getLong("revision"))
            assertNull(serverTimer())
            assertEquals(entriesBefore, serverEntries().size)
            assertEquals(projectsBefore, api("/manual/projects"))
            assertEquals("Read-only local note", (bridge("notes.get") as JSONObject).getString("text"))
            assertFalse(localEntries().single { it.getString("title") == "Read-only timer" }.getBoolean("synced"))

            // Pulling must still work: a desktop session appears on the read-only phone.
            val desktopSession = UUID.randomUUID().toString()
            api("/manual/entries", loggerToken, JSONObject().put("session_id", desktopSession).put("title", "Desktop while read-only")
                .put("project_name", JSONObject.NULL).put("start_time", now() - 600).put("end_time", now() - 60))
            eventually("Read-only device did not pull the desktop entry", 40) {
                localEntries().any { it.getString("session_id") == desktopSession } ||
                    run { bridge("sync.now", seconds = 60); false }
            }
            assertEquals(entriesBefore + 1, serverEntries().size)
        } finally {
            SyncManager.setReadOnly(context, false)
            finishTest()
        }
    }

    @Test
    fun unsubscribeAndResubscribeKeepRemoteLogsExactAndWeekNavigationShowsOlderWeeks() {
        resetAndConnect()
        try {
            launch()
            bridge("sync.now", seconds = 60)
            bridge("sync.subscribe", JSONObject().put("uuid", logger).put("name", "Regression Desktop"))
            syncUntil("Seeded logs did not download") { remoteIds().size >= seeded }
            assertEquals((1L..seeded.toLong()).toList(), remoteIds())

            bridge("sync.unsubscribe", JSONObject().put("uuid", logger))
            assertEquals("Unsubscribe kept remote logs", emptyList<Long>(), remoteIds())
            bridge("sync.now", seconds = 60)
            assertEquals("Sync re-downloaded an unsubscribed device", emptyList<Long>(), remoteIds())

            bridge("sync.subscribe", JSONObject().put("uuid", logger).put("name", "Regression Desktop"))
            syncUntil("Resubscribe did not restore logs") { remoteIds().size >= seeded }
            assertEquals("Resubscribe duplicated or lost rows", (1L..seeded.toLong()).toList(), remoteIds())

            button(".bottom-nav button", "Calendar")
            eventually("Calendar view controls were not rendered") { js("Boolean(document.querySelector('.calendar-views button'))") == "true" }
            button(".calendar-views button", "Week")
            // A remembered day from an earlier session must not shift the reference week.
            js("[...document.querySelectorAll('.day-picker button')].find(el => el.textContent.trim() === 'Today' && !el.disabled)?.click(); true")
            eventually("Today did not settle") { js("[...document.querySelectorAll('.day-picker button')].find(el => el.textContent.trim() === 'Today')?.disabled") == "true" }
            val today = LocalDate.parse(JSONArray("[${js("document.querySelector(\"input[aria-label='Selected day']\").value")}]").getString(0))
            val older = today.minusDays(7)
            val noon = older.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
            rawPost("/upload_all_logs", JSONObject().put("token", loggerToken).put("logs", JSONArray().put(JSONObject()
                .put("id", seeded + 1).put("device_uuid", logger).put("app", "Regression editor").put("timestamp", noon).put("duration", 1800))))
            syncUntil("Week-old log was not downloaded") { remoteIds().size == seeded + 1 }

            fun selected() = JSONArray("[${js("document.querySelector(\"input[aria-label='Selected day']\").value")}]").getString(0)
            fun disabled(label: String) = js("[...document.querySelectorAll('button')].find(el => el.getAttribute('aria-label') === ${JSONObject.quote(label)})?.disabled") == "true"
            fun columns() = js("[...document.querySelectorAll('.mobile-calendar .fc-col-header-cell[data-date]')].map(el => el.dataset.date).join(',')")
            assertTrue("Next week must be disabled on the current week", disabled("Next week"))

            press("Previous week")
            eventually("Previous week did not move back seven days") { selected() == older.toString() }
            eventually("Week view did not show seven days including ${older}") {
                val days = JSONArray("[${columns()}]").getString(0).split(",")
                days.size == 7 && older.toString() in days && today.toString() !in days
            }
            eventually("Week-old activity was not classified in the previous week") {
                js("""[...document.querySelectorAll(".mobile-calendar .fc-timegrid-col[data-date='$older'] .fc-event")]
                    .some(el => el.textContent.includes('Coding'))""") == "true"
            }
            assertFalse(disabled("Next week"))

            press("Previous week")
            eventually("Second step back did not land two weeks ago") { selected() == today.minusDays(14).toString() }
            press("Next week")
            eventually("Next week did not move forward") { selected() == older.toString() }
            button(".day-picker button", "Today")
            eventually("Today did not return to the current day") { selected() == today.toString() }
            assertTrue(disabled("Next week"))
            eventually("Current week columns did not return") { JSONArray("[${columns()}]").getString(0).split(",").contains(today.toString()) }
        } finally {
            finishTest()
        }
    }
}
