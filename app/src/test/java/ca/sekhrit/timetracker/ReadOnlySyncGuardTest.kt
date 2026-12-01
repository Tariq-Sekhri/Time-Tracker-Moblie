package ca.sekhrit.timetracker

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadOnlySyncGuardTest {
    @Test
    fun allowsOnlyReadAndDeviceQueryRoutesInReadOnlyMode() {
        for (path in listOf(
            "/v1/check",
            "/v1/info",
            "/v1/devices",
            "/v1/devices/abc",
            "/v1/notes",
            "/v1/rules",
            "/v1/manual/projects",
            "/v1/manual/entries",
            "/v1/manual/timer",
            "/v1/afk/abc",
            "/v1/reader/time-blocks"
        )) {
            assertTrue("GET $path should be allowed", ReadOnlySyncGuard.isAllowed("GET", path))
            assertTrue("HEAD $path should be allowed", ReadOnlySyncGuard.isAllowed("HEAD", path))
        }

        assertTrue(ReadOnlySyncGuard.isAllowed("POST", "/v1/status"))
        assertTrue(ReadOnlySyncGuard.isAllowed("POST", "/v1/devices/"))
        assertTrue(ReadOnlySyncGuard.isAllowed("POST", "/v1/devices"))

        assertFalse(ReadOnlySyncGuard.isAllowed("POST", "/v1/register", allowRegister = false))
        assertTrue(ReadOnlySyncGuard.isAllowed("POST", "/v1/register", allowRegister = true))

        for ((method, path) in listOf(
            "POST" to "/v1/sync",
            "POST" to "/v1/upload_all_logs",
            "POST" to "/v1/notes",
            "POST" to "/v1/rules",
            "PUT" to "/v1/manual/timer",
            "DELETE" to "/v1/manual/timer",
            "POST" to "/v1/manual/entries",
            "PUT" to "/v1/manual/projects",
            "POST" to "/v1/afk"
        )) {
            assertFalse("$method $path must be blocked", ReadOnlySyncGuard.isAllowed(method, path))
        }
    }

    @Test
    fun interceptorBlocksMutationsWhenReadOnlyAndAllowsWhenDisabled() {
        var readOnly = true
        var networkCalls = 0
        val client = OkHttpClient.Builder()
            .addInterceptor(ReadOnlySyncGuard.interceptor { readOnly })
            .addInterceptor { chain ->
                networkCalls++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val json = "application/json".toMediaType()
        val blockedRequests = listOf(
            Request.Builder().url("http://localhost:8765/v1/sync").post("{}".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/upload_all_logs").post("{}".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/notes").post("{}".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/rules").post("{}".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/manual/timer").put("{}".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/manual/timer").delete("{}".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/manual/entries").post("{}".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/manual/projects").put("[]".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/afk").post("[]".toRequestBody(json)).build(),
            Request.Builder().url("http://localhost:8765/v1/register").post("{}".toRequestBody(json)).build()
        )
        for (req in blockedRequests) {
            var blocked = false
            try {
                client.newCall(req).execute().close()
            } catch (_: ReadOnlySyncGuard.WriteBlockedException) {
                blocked = true
            }
            assertTrue("Expected ${req.method} ${req.url.encodedPath} to be blocked", blocked)
        }
        assertEquals(0, networkCalls)

        // Tagged register and reads succeed while read-only is true.
        val taggedRegister = Request.Builder()
            .url("http://localhost:8765/v1/register")
            .post("{}".toRequestBody(json))
            .tag(ReadOnlySyncGuard.AllowRegisterTag::class.java, ReadOnlySyncGuard.AllowRegisterTag)
            .build()
        client.newCall(taggedRegister).execute().use { assertEquals(200, it.code) }
        client.newCall(Request.Builder().url("http://localhost:8765/v1/notes").get().build()).execute().use {
            assertEquals(200, it.code)
        }
        client.newCall(Request.Builder().url("http://localhost:8765/v1/rules").get().build()).execute().use {
            assertEquals(200, it.code)
        }
        client.newCall(Request.Builder().url("http://localhost:8765/v1/devices/").post("[]".toRequestBody(json)).build())
            .execute().use { assertEquals(200, it.code) }
        assertEquals(4, networkCalls)

        // When readOnly is false, normal writes pass through.
        readOnly = false
        client.newCall(blockedRequests.first()).execute().use { assertEquals(200, it.code) }
        assertEquals(5, networkCalls)
    }

    @Test
    fun parsesRawTokensAndProvisionedReaderJson() {
        val raw = ReadOnlySyncGuard.parseCredential("  raw-token-abc  ")
        assertEquals("raw-token-abc", raw.token)
        assertNull(raw.uuid)
        assertNull(raw.serverBaseUrl)

        val provisioned = ReadOnlySyncGuard.parseCredential(
            """{"base_url": "http://127.0.0.1:8765/v1", "uuid": "dev-uuid-1", "token": "secret-tok"}"""
        )
        assertEquals("secret-tok", provisioned.token)
        assertEquals("dev-uuid-1", provisioned.uuid)
        assertEquals("http://127.0.0.1:8765", provisioned.serverBaseUrl)

        val trailingSlash = ReadOnlySyncGuard.parseCredential(
            """{"base_url": "http://10.0.2.2:8765/v1/", "token": "secret-tok-2"}"""
        )
        assertEquals("http://10.0.2.2:8765", trailingSlash.serverBaseUrl)
        assertNull(trailingSlash.uuid)

        for (bad in listOf("", "   ", "bad token", "{}", """{"token":""}""", """{"token":"a","uuid":"bad id"}""", "{not-json")) {
            var threw = false
            try {
                ReadOnlySyncGuard.parseCredential(bad)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected parseCredential(${bad.ifBlank { "<blank>" }}) to fail", threw)
        }
    }

    @Test
    fun formatsReadOnlySyncSummary() {
        assertEquals("Server data refreshed (read-only)", ReadOnlySyncGuard.formatReadOnlySyncSummary(0, 0))
        assertEquals("Pulled 1 log (read-only)", ReadOnlySyncGuard.formatReadOnlySyncSummary(1, 0))
        assertEquals("Pulled 1 manual entry (read-only)", ReadOnlySyncGuard.formatReadOnlySyncSummary(0, 1))
        assertEquals(
            "Pulled 5 logs, 2 manual entries (read-only)",
            ReadOnlySyncGuard.formatReadOnlySyncSummary(5, 2)
        )
        assertEquals(
            "Pulled app rules (read-only)",
            ReadOnlySyncGuard.formatReadOnlySyncSummary(0, 0, pulledRules = true)
        )
        assertEquals(
            "Pulled 3 logs, app rules (read-only)",
            ReadOnlySyncGuard.formatReadOnlySyncSummary(3, 0, pulledRules = true)
        )
    }
}
