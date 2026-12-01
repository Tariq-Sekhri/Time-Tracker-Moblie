package ca.sekhrit.timetracker

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** End-to-end verification of debug read-only real-server mode over Tauri -> Kotlin -> MockWebServer. */
@RunWith(AndroidJUnit4::class)
class ReadOnlySyncTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<MainActivity>

    private data class RequestLog(val method: String, val path: String, val query: String?, val deviceUuidHeader: String?)

    private fun webView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) webView(view.getChildAt(index))?.let { return it }
        return null
    }

    private fun js(script: String): String {
        val latch = CountDownLatch(1)
        var result = "null"
        scenario.onActivity { activity ->
            val web = webView(activity.window.decorView)
            if (web == null) latch.countDown()
            else web.evaluateJavascript(script) { value -> result = value; latch.countDown() }
        }
        check(latch.await(5, TimeUnit.SECONDS)) { "WebView did not respond" }
        return result
    }

    private fun eventually(message: String, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(100)
        }
        fail(message)
    }

    private fun bridge(operation: String, payload: JSONObject = JSONObject()): Any? {
        val result = bridgeRaw(operation, payload)
        check(result.getBoolean("ok")) { "Bridge $operation: ${result.optString("error")}" }
        return result.opt("value")
    }

    private fun bridgeRaw(operation: String, payload: JSONObject = JSONObject()): JSONObject {
        js("window.__qaRoResult = null; window.__TAURI_INTERNALS__.invoke('mobile_request', {operation:${JSONObject.quote(operation)},payload:$payload}).then(value => window.__qaRoResult = {ok:true,value}).catch(error => window.__qaRoResult = {ok:false,error:String(error)}); true")
        var result: JSONObject? = null
        eventually("Bridge timed out: $operation") {
            val raw = js("JSON.stringify(window.__qaRoResult)")
            if (raw == "null" || raw == "\"null\"") false else {
                val decoded = JSONArray("[$raw]").getString(0)
                result = JSONObject(decoded)
                true
            }
        }
        return result!!
    }

    @Test
    fun readsRealServerDataAllowsLocalEditsBlocksAllWritesAndResetsCleanly() {
        check(context.packageName == "ca.sekhrit.timetracker.dev") {
            "Read-only QA must never run against the production app"
        }
        context.getSharedPreferences("TimeTrackerPrefs", 0).edit().clear().putInt("day_start_hour", 0).commit()
        context.getSharedPreferences(NotesStore.PREFS, 0).edit().clear().commit()
        context.getSharedPreferences("TimeTrackerManualTimers", 0).edit().clear().commit()
        context.getSharedPreferences("AndroidUsageImporter", 0).edit().clear().commit()
        val helper = DatabaseHelper(context)
        helper.wipeEverything()

        val now = System.currentTimeMillis()
        val nowSec = now / 1000L
        val recordedRequests = mutableListOf<RequestLog>()
        var socket: WebSocket? = null
        val server = MockWebServer()

        val deskLogs = JSONArray(
            """[
            {"id":1,"device_uuid":"desk-1","app":"Visual Studio Code","timestamp":${nowSec - 180},"duration":40},
            {"id":2,"device_uuid":"desk-1","app":"Terminal","timestamp":${nowSec - 120},"duration":30}
        ]"""
        )
        val laptopLogs = JSONArray(
            """[
            {"id":1,"device_uuid":"lap-1","app":"Firefox","timestamp":${nowSec - 90},"duration":20}
        ]"""
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val path = url.encodedPath
                synchronized(recordedRequests) {
                    recordedRequests.add(
                        RequestLog(
                            method = request.method ?: "",
                            path = path,
                            query = url.encodedQuery,
                            deviceUuidHeader = request.getHeader("X-Device-UUID")
                        )
                    )
                }
                fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                return when (path) {
                    "/v1/check" -> json(JSONObject.quote(SyncManager.EXPECTED_CHECK_RESPONSE))
                    "/v1/info" -> json("""{"id":"qa-ro-server","device_roles":true}""")
                    "/v1/status" -> json("""{"uuid":"reader-uuid-1","name":"Life Game (read-only)","is_active":true}""")
                    "/v1/devices" -> json(
                        """[
                        {"uuid":"reader-uuid-1","name":"Life Game (read-only)","last_sync_id":0,"is_active":true,"role":"integration"},
                        {"uuid":"desk-1","name":"Desktop PC","last_sync_id":2,"is_active":true,"role":"logger"},
                        {"uuid":"lap-1","name":"Laptop","last_sync_id":1,"is_active":true,"role":"logger"}
                    ]"""
                    )
                    "/v1/devices/" -> {
                        val requested = JSONArray(request.body.readUtf8())
                        val out = JSONArray()
                        for (i in 0 until requested.length()) {
                            val dev = requested.getJSONObject(i)
                            val uuid = dev.getString("uuid")
                            val after = dev.getLong("last_sync_id")
                            val source = when (uuid) {
                                "desk-1" -> deskLogs
                                "lap-1" -> laptopLogs
                                else -> null
                            } ?: continue
                            for (j in 0 until source.length()) {
                                val row = source.getJSONObject(j)
                                if (row.getLong("id") > after) out.put(row)
                            }
                        }
                        json(out.toString())
                    }
                    "/v1/manual/projects" -> json("""[{"name":"Client","color":"#3b82f6"}]""")
                    "/v1/manual/entries" -> {
                        val after = url.queryParameter("after")?.toLongOrNull() ?: 0L
                        if (after >= 10L) json("[]")
                        else json(
                            """[{"id":10,"session_id":"server-entry-1","title":"Server session","project_name":"Client","start_time":${nowSec - 600},"end_time":${nowSec - 300}}]"""
                        )
                    }
                    "/v1/manual/timer" -> json("null")
                    "/v1/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            socket = webSocket
                            webSocket.send("""{"type":"timer","timer":null}""")
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                    "/v1/notes" -> {
                        if (request.method == "POST") {
                            MockResponse().setResponseCode(500)
                        } else {
                            json("""{"revision":3,"text":"<!--time-tracker-rich-notes--><p>Server original note</p>"}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }
        server.start(0)
        val serverBase = server.url("/").toString().trimEnd('/')

        try {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            eventually("Bundled React UI did not start") { js("Boolean(document.querySelector('.bottom-nav'))") == "true" }

            val initialState = bridge("state") as JSONObject
            assertTrue("Debug build must default to readOnly=true", initialState.getJSONObject("sync").getBoolean("readOnly"))

            bridge("sync.check", JSONObject().put("server", serverBase))
            val credJson = JSONObject()
                .put("base_url", "$serverBase/v1")
                .put("uuid", "reader-uuid-1")
                .put("token", "reader-secret-token")
                .toString()
            bridge("sync.connectToken", JSONObject().put("token", credJson))

            eventually("Manual timer socket did not connect") {
                js("true")
                ManualTimerSync.status == ManualTimerSync.Status.CONNECTED
            }

            // Verify X-Device-UUID header was attached on Bearer calls and initial server data arrived.
            synchronized(recordedRequests) {
                val bearerReads = recordedRequests.filter { it.path in setOf("/v1/devices", "/v1/manual/projects", "/v1/manual/entries", "/v1/notes") }
                assertTrue("Expected server reads on connect", bearerReads.isNotEmpty())
                assertTrue(
                    "All Bearer requests should send X-Device-UUID=reader-uuid-1",
                    bearerReads.all { it.deviceUuidHeader == "reader-uuid-1" }
                )
            }

            val notesInitial = bridge("notes.get") as JSONObject
            assertTrue(notesInitial.getString("text").contains("Server original note"))

            val connectedState = bridge("state") as JSONObject
            val initialProjects = connectedState.getJSONArray("projects")
            assertTrue((0 until initialProjects.length()).any { initialProjects.getJSONObject(it).getString("name") == "Client" })
            val initialEntries = connectedState.getJSONArray("manualEntries")
            assertTrue((0 until initialEntries.length()).any { initialEntries.getJSONObject(it).getString("session_id") == "server-entry-1" })

            // Subscribe to all server loggers and verify downloaded logs.
            val subAll = bridge("sync.subscribeAll") as JSONObject
            assertEquals(2, subAll.getInt("subscribed"))
            assertEquals(3, subAll.getInt("downloaded"))
            val range = JSONObject().put("startMs", now - 300_000L).put("endMs", now + 60_000L)
            fun remoteRows(arr: JSONArray) = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optBoolean("is_remote") }
            val rowsBeforeDelete = remoteRows(bridge("logs", range) as JSONArray)
            assertEquals(3, rowsBeforeDelete.size)

            // Perform local mutations across notes, categories, timers, remote logs, local logs, and skipped apps.
            bridge("notes.save", JSONObject().put("text", "<!--time-tracker-rich-notes--><p>Local test edit</p>"))
            bridge("manual.category.create", JSONObject().put("name", "Test Category").put("parent", JSONObject.NULL))
            bridge("timer.save", JSONObject().put("title", "Local Timer").put("project", "Test Category"))
            bridge("timer.stop", JSONObject().put("title", "Local Timer").put("project", "Test Category"))

            bridge("log.delete", JSONObject().put("id", 1L).put("device_uuid", "desk-1").put("is_remote", true))
            val localId = helper.insertLog(
                RichLogMetadata(packageName = "ca.test.local", appLabel = "Local Test App"),
                now - 50_000L,
                category = null
            )
            helper.endLog(localId, now - 20_000L, "TEST_END")
            bridge("log.delete", JSONObject().put("id", localId))
            assertTrue(helper.getDeletedLogIds().contains(localId))
            bridge("skipped.add", JSONObject().put("pattern", "com.test.skip"))

            // Trigger manual pull/sync and verify reupload is rejected.
            val syncMsg = bridge("sync.now") as String
            assertTrue(syncMsg.contains("read-only"))
            val reuploadResult = bridgeRaw("sync.reupload")
            assertFalse("sync.reupload must fail in read-only mode", reuploadResult.getBoolean("ok"))

            // Confirm local mutations survived sync.now without overwriting notes or pushing to server.
            val notesAfterSync = bridge("notes.get") as JSONObject
            assertTrue(notesAfterSync.getString("text").contains("Local test edit"))

            val mutatedState = bridge("state") as JSONObject
            assertTrue(mutatedState.getJSONObject("sync").getBoolean("hasLocalChanges"))
            val mutatedProjects = mutatedState.getJSONArray("projects")
            assertTrue((0 until mutatedProjects.length()).any { mutatedProjects.getJSONObject(it).getString("name") == "Test Category" })
            val mutatedEntries = mutatedState.getJSONArray("manualEntries")
            assertTrue((0 until mutatedEntries.length()).any {
                mutatedEntries.getJSONObject(it).getString("title") == "Local Timer" &&
                    !mutatedEntries.getJSONObject(it).getBoolean("synced")
            })
            assertTrue(helper.getDeletedLogIds().contains(localId))

            val rowsAfterDelete = remoteRows(bridge("logs", range) as JSONArray)
            assertEquals(2, rowsAfterDelete.size)

            // Assert ZERO write requests hit the server.
            val forbiddenMutations = setOf(
                "POST /v1/sync",
                "POST /v1/upload_all_logs",
                "POST /v1/notes",
                "POST /v1/rules",
                "PUT /v1/manual/timer",
                "DELETE /v1/manual/timer",
                "POST /v1/manual/entries",
                "PUT /v1/manual/projects",
                "POST /v1/afk"
            )
            synchronized(recordedRequests) {
                val leaks = recordedRequests.filter { "${it.method} ${it.path}" in forbiddenMutations }
                assertTrue("Read-only mode leaked write requests: $leaks", leaks.isEmpty())
            }

            // Reset local changes and verify fresh server data is restored.
            bridge("sync.resetLocal")
            val notesReset = bridge("notes.get") as JSONObject
            assertTrue(notesReset.getString("text").contains("Server original note"))
            assertFalse(notesReset.getString("text").contains("Local test edit"))

            val resetState = bridge("state") as JSONObject
            assertFalse(resetState.getJSONObject("sync").getBoolean("hasLocalChanges"))
            val resetProjects = resetState.getJSONArray("projects")
            assertTrue((0 until resetProjects.length()).any { resetProjects.getJSONObject(it).getString("name") == "Client" })
            assertFalse((0 until resetProjects.length()).any { resetProjects.getJSONObject(it).getString("name") == "Test Category" })
            val resetEntries = resetState.getJSONArray("manualEntries")
            assertTrue((0 until resetEntries.length()).any { resetEntries.getJSONObject(it).getString("session_id") == "server-entry-1" })
            assertFalse((0 until resetEntries.length()).any { resetEntries.getJSONObject(it).getString("title") == "Local Timer" })
            assertTrue(helper.getDeletedLogIds().isEmpty())

            val restoredLogs = remoteRows(bridge("logs", range) as JSONArray)
            assertEquals(3, restoredLogs.size)
        } finally {
            instrumentation.runOnMainSync { ManualTimerSync.disconnect() }
            runCatching { socket?.close(1000, null) }
            server.shutdown()
            helper.close()
        }
    }
}
