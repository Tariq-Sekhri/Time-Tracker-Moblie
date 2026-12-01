package ca.sekhrit.timetracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Sync regressions reported from real use, driven through the packaged app and the runner's disposable backend. */
@RunWith(AndroidJUnit4::class)
class RegressionSyncTest : RegressionHarness() {
    private val loggerToken: String get() = requireNotNull(args.getString("loggerToken"))
    private val seeded: Int get() = requireNotNull(args.getString("seeded")).toInt()

    private fun remoteIds(): List<Long> =
        DatabaseHelper(context).readableDatabase.rawQuery(
            "SELECT id FROM ${DatabaseHelper.TABLE_REMOTE_LOGS} WHERE device_uuid = ? ORDER BY id", arrayOf(logger)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    private fun serverLogCount(): Int = JSONArray(api("/devices/$logger?after=0")).length()

    private fun syncUntil(message: String, condition: () -> Boolean) {
        repeat(8) {
            bridge("sync.now", seconds = 60)
            if (condition()) return
        }
        fail(message)
    }

    @Test
    fun pagedRemoteLogsDownloadExactlyOnce() {
        assertTrue("Runner must seed more than one download page", seeded > 1000)
        resetAndConnect()
        try {
            launch()
            bridge("sync.now", seconds = 60)
            bridge("sync.subscribe", JSONObject().put("uuid", logger).put("name", "Regression Desktop"))
            syncUntil("Seeded logs did not finish downloading") { remoteIds().size >= seeded }
            assertEquals((1L..seeded.toLong()).toList(), remoteIds())
        } finally {
            finishTest()
        }
    }

    @Test
    fun pagedRemoteLogsSurviveProcessRestart() {
        try {
            launch()
            bridge("sync.now", seconds = 60)
            assertEquals("Restart re-downloaded or lost rows", (1L..seeded.toLong()).toList(), remoteIds())

            val now = System.currentTimeMillis() / 1000
            val extra = JSONArray()
            for (id in seeded + 1..seeded + 5) {
                extra.put(JSONObject().put("id", id).put("device_uuid", logger).put("app", "Regression editor")
                    .put("timestamp", now - 600 + id % 60).put("duration", 30))
            }
            rawPost("/upload_all_logs", JSONObject().put("token", loggerToken).put("logs", extra))
            val expected = (1L..seeded.toLong() + 5).toList()
            syncUntil("New logs after restart were not downloaded") { remoteIds().size >= expected.size }
            assertEquals(expected, remoteIds())

            // Intentional rejection: a consumer must not upload activity, and the server must stay unchanged.
            val before = serverLogCount()
            val denied = rawPost("/upload_all_logs", JSONObject().put("token", token).put("logs", JSONArray()
                .put(JSONObject().put("id", 1).put("device_uuid", uuid).put("app", "Injected").put("timestamp", now).put("duration", 5))),
                expected = 403)
            assertEquals("Only logger devices can upload activity", denied)
            assertEquals(before, serverLogCount())
            assertEquals(expected.size, before)
        } finally {
            finishTest()
        }
    }

    @Test
    fun offlineNoteEditMergesWithConcurrentDesktopEditAfterReconnect() {
        resetAndConnect()
        fun serverNotes() = JSONObject(api("/notes"))
        fun localNotes() = (bridge("notes.get") as JSONObject).getString("text")
        try {
            launch()
            val start = serverNotes()
            val shared = JSONObject(api("/notes", loggerToken, JSONObject().put("operation_id", "regression-shared-${System.nanoTime()}")
                .put("base_revision", start.getLong("revision")).put("text", "Shared regression note")))
            syncUntil("Shared note did not reach Android") { localNotes().contains("Shared regression note") }
            assertFalse(NotesStore.hasLocalChanges(context))

            setServer("http://127.0.0.1:9")
            bridge("notes.save", JSONObject().put("text", "Shared regression note\nAndroid offline change").put("expectedText", localNotes()))
            val reason = bridgeRejection("sync.now")
            assertTrue("Unexpected offline failure: $reason", reason.contains("Failed to connect to /127.0.0.1:9"))
            assertTrue("Offline edit was dropped", localNotes().contains("Android offline change"))
            assertFalse("Offline edits must still be eligible for upload", NotesStore.hasLocalChanges(context))
            assertEquals(shared.getLong("revision"), serverNotes().getLong("revision"))

            val desktop = JSONObject(api("/notes", loggerToken, JSONObject().put("operation_id", "regression-desktop-${System.nanoTime()}")
                .put("base_revision", shared.getLong("revision")).put("text", "Shared regression note\nDesktop offline change")))

            setServer(server)
            syncUntil("Android edit did not reach the server") { serverNotes().getLong("revision") > desktop.getLong("revision") }
            val merged = serverNotes()
            assertTrue(merged.getString("text").contains("Android offline change"))
            assertTrue(merged.getString("text").contains("Desktop offline change"))
            syncUntil("Merged note did not reach Android") { localNotes() == merged.getString("text") }
            assertFalse(NotesStore.hasLocalChanges(context))

            bridge("sync.now", seconds = 60)
            assertEquals("Replaying a settled sync created a new revision", merged.getLong("revision"), serverNotes().getLong("revision"))
        } finally {
            finishTest()
        }
    }
}
