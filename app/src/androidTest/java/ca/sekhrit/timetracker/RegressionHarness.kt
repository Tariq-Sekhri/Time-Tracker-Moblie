package ca.sekhrit.timetracker

import android.Manifest
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shared driver for regression tests that run the packaged app against the runner's disposable backend. */
abstract class RegressionHarness {
    protected val instrumentation = InstrumentationRegistry.getInstrumentation()
    protected val context = instrumentation.targetContext
    protected lateinit var scenario: ActivityScenario<MainActivity>
    protected val args = InstrumentationRegistry.getArguments()
    protected val server: String by lazy {
        requireNotNull(args.getString("server")).also {
            require(Regex("""http://127\.0\.0\.1:[0-9]{1,5}""").matches(it)) { "Backend must use emulator loopback" }
        }
    }
    protected val uuid: String get() = requireNotNull(args.getString("uuid"))
    protected val token: String get() = requireNotNull(args.getString("token"))
    protected val logger: String get() = requireNotNull(args.getString("logger"))
    protected val http: OkHttpClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).followRedirects(false).build()

    class BridgeRejected(val operation: String, val reason: String) : IllegalStateException("Bridge $operation rejected: $reason")

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findWebView(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    protected fun js(script: String): String {
        val latch = CountDownLatch(1)
        var result = "null"
        scenario.onActivity { activity ->
            val view = findWebView(activity.window.decorView)
            if (view == null) latch.countDown()
            else view.evaluateJavascript(script) { value -> result = value; latch.countDown() }
        }
        check(latch.await(5, TimeUnit.SECONDS)) { "WebView did not respond" }
        return result
    }

    protected fun eventually(message: String, seconds: Long = 25, action: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        do {
            if (action()) return
            Thread.sleep(100)
        } while (System.nanoTime() < until)
        fail(message)
    }

    /** Invokes a native bridge operation; an unexpected rejection fails the test. */
    protected fun bridge(operation: String, payload: JSONObject = JSONObject(), seconds: Long = 25): Any? {
        js("""
            window.__regressionResult = null;
            window.__TAURI_INTERNALS__.invoke('mobile_request', {operation: ${JSONObject.quote(operation)}, payload: $payload})
                .then(value => window.__regressionResult = {ok: true, value})
                .catch(error => window.__regressionResult = {ok: false, error: String(error)});
            true
        """.trimIndent())
        var answer: JSONObject? = null
        eventually("Bridge timed out: $operation", seconds) {
            val raw = js("JSON.stringify(window.__regressionResult)")
            if (raw == "null" || raw == "\"null\"") false
            else {
                answer = JSONObject(JSONArray("[$raw]").getString(0))
                true
            }
        }
        val result = checkNotNull(answer)
        if (!result.getBoolean("ok")) throw BridgeRejected(operation, result.optString("error"))
        return result.opt("value")
    }

    /** For intentional rejections only: returns the reason, and fails if the operation succeeded. */
    protected fun bridgeRejection(operation: String, payload: JSONObject = JSONObject()): String {
        try {
            bridge(operation, payload)
        } catch (rejected: BridgeRejected) {
            return rejected.reason
        }
        fail("$operation unexpectedly succeeded")
        error("unreachable")
    }

    protected fun button(scope: String, label: String) {
        val matched = js("""
            (() => {
                const button = [...document.querySelectorAll(${JSONObject.quote(scope)})]
                    .find(el => el.textContent.trim() === ${JSONObject.quote(label)});
                if (!button || button.disabled || !button.getClientRects().length) return false;
                button.click();
                return true;
            })()
        """.trimIndent())
        assertEquals("Could not click $label", "true", matched)
    }

    protected fun input(selector: String, value: String) {
        val matched = js("""
            (() => {
                const field = document.querySelector(${JSONObject.quote(selector)});
                if (!field) return false;
                Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, ${JSONObject.quote(value)});
                field.dispatchEvent(new Event('input', {bubbles: true}));
                return true;
            })()
        """.trimIndent())
        assertEquals("Could not fill $selector", "true", matched)
    }

    /** Wipes this regression package's local state and points it at the disposable backend. */
    protected fun resetAndConnect(role: String = "consumer") {
        check(context.packageName == "ca.sekhrit.timetracker.regression") { "Use the dedicated regression APK" }
        WorkManager.getInstance(context).cancelAllWork().result.get(10, TimeUnit.SECONDS)
        context.deleteDatabase("time_tracker.db")
        for (name in listOf(AppRulesStore.PREFS, NotesStore.PREFS)) {
            check(context.getSharedPreferences(name, 0).edit().clear().commit())
        }
        ManualTimerStore.resetLocal(context)
        check(context.getSharedPreferences("TimeTrackerPrefs", 0).edit().clear()
            .putString("server_ip", server).putString("device_uuid", uuid).putString("device_token", token)
            .putBoolean("device_active", true).putString("device_name", "Regression Android")
            .putString("sync_device_role", role).putBoolean("sync_read_only", false)
            .putString("sync_level", "full").commit())
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }

    protected fun setServer(address: String) {
        check(context.getSharedPreferences("TimeTrackerPrefs", 0).edit().putString("server_ip", address).commit())
    }

    protected fun launch() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitShell("Packaged mobile app did not start")
        check(js("location.origin").contains("tauri.localhost")) { "WebView is not serving the packaged frontend" }
    }

    protected fun awaitShell(message: String) {
        eventually(message) { js("Boolean(document.querySelector('.bottom-nav'))") == "true" }
    }

    protected fun finishTest() {
        // Closing the last Tauri activity exits the instrumentation process before JUnit can
        // report its result. The runner starts a fresh process for every test or restart phase.
        WorkManager.getInstance(context).cancelAllWork().result.get(10, TimeUnit.SECONDS)
    }

    protected fun api(path: String, bearer: String = token, body: Any? = null, expected: Int = 200): String =
        send(if (body == null) "GET" else "POST", path, bearer, body, expected)

    /** Bearer request to the backend; [body] is a JSONObject or JSONArray. A different status fails the test. */
    protected fun send(method: String, path: String, bearer: String = token, body: Any? = null, expected: Int = 200): String {
        val payload = body?.toString()?.toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$server/v1$path").header("Authorization", "Bearer $bearer")
            .method(method, payload).build()
        return http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            assertEquals("$method $path: $text", expected, response.code)
            text
        }
    }

    /** Clicks a control by its accessible label, failing if it is missing, hidden, or disabled. */
    protected fun press(label: String) {
        val matched = js("""
            (() => {
                const target = [...document.querySelectorAll('button')].find(el => el.getAttribute('aria-label') === ${JSONObject.quote(label)});
                if (!target || target.disabled || !target.getClientRects().length) return false;
                target.click();
                return true;
            })()
        """.trimIndent())
        assertEquals("Could not press $label", "true", matched)
    }

    protected fun state(): JSONObject = bridge("state") as JSONObject

    protected fun rawPost(path: String, body: JSONObject, expected: Int = 200): String =
        http.newCall(Request.Builder().url("$server/v1$path")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            assertEquals("POST $path: $text", expected, response.code)
            text
        }
}
