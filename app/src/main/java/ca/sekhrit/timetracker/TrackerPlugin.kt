package ca.sekhrit.timetracker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import app.tauri.PermissionState
import app.tauri.annotation.Command
import app.tauri.annotation.Permission
import app.tauri.annotation.PermissionCallback
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.Plugin
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** The only bridge exposed to the bundled React UI. Credentials stay in Kotlin. */
@TauriPlugin(permissions = [Permission(alias = "calendar", strings = [Manifest.permission.READ_CALENDAR])])
class TrackerPlugin(private val host: Activity) : Plugin(host) {
    private val context = host.applicationContext
    private val db by lazy { DatabaseHelper(context) }
    private val sync by lazy { SyncManager(context) }
    private val prefs by lazy { context.getSharedPreferences("TimeTrackerPrefs", Context.MODE_PRIVATE) }
    private val googleCalendar by lazy { GoogleCalendarImport(context, prefs) }
    private val worker = Executors.newSingleThreadExecutor()
    private val labels = mutableMapOf<String, String>()
    private val integerSettings = mapOf("day_start_hour" to 6, "min_app_duration" to 0,
        "min_log_duration" to 1, "max_attach_distance" to 400, "lookahead_window" to 500,
        "min_timeblock_duration" to 300)

    init {
        PerfLog.init(context)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            val sinceStart = android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
            PerfLog.record("app.process_to_plugin", System.currentTimeMillis() - sinceStart, sinceStart.toDouble(), "ok",
                JSONObject(), JSONObject())
        }
    }

    @Command
    fun request(invoke: Invoke) {
        val args = invoke.getArgs()
        val operation = args.optString("operation")
        val payload = args.optJSONObject("payload") ?: JSONObject()
        if (operation == "perf.record") {
            // Timings from the React UI: queue them without waiting behind the worker.
            PerfLog.recordFromJs(payload.optJSONArray("metrics"))
            invoke.resolve()
            PerfLog.flush()
            return
        }
        val queuedAt = System.nanoTime()
        // SQLite/import and note commits must never block the UI thread.
        worker.execute {
            val span = PerfLog.span("native.$operation")
                .note("queue_ms", (System.nanoTime() - queuedAt) / 10_000L / 100.0)
            try {
                PerfLog.withCurrent(span) { when (operation) {
                    "state" -> {
                        val remoteDevices = db.getRemoteDevices()
                        val visibleRemoteUuids = remoteDevices.filter { it.isTracking || it.hasLocalLogs }.map { it.uuid }
                        span.stage("remote_devices")
                        val firstLog = db.earliestLogTimestampMs(includeLocal = true, remoteDeviceUuids = visibleRemoteUuids)
                        span.stage("first_log")
                        val devices = sync.getLocalDevicesSnapshot().map(::managedDeviceMap)
                        span.stage("devices")
                        host.runOnUiThread {
                            span.stage("ui_thread_wait")
                            safely(invoke) { state(firstLog, devices) }
                            span.stage("state").done()
                        }
                    }
                    "logs" -> invoke.resolveObject(logs(payload))
                    "usage" -> invoke.resolveObject(usage(payload))
                    "calendar.desktopProfile" -> {
                        val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
                        val file = File(context.filesDir, "desktop-calendar-profile.json")
                        if (debuggable && file.isFile) invoke.resolveObject(file.readText()) else invoke.resolve()
                    }
                    "calendar.permission" -> host.runOnUiThread {
                        try {
                            when (getPermissionState("calendar")) {
                                PermissionState.GRANTED -> invoke.resolve()
                                PermissionState.DENIED -> {
                                    val appUri = Uri.fromParts("package", context.packageName, null)
                                    host.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri))
                                    invoke.resolve()
                                }
                                else -> requestPermissionForAlias("calendar", invoke, "calendarPermissionResult")
                            }
                        } catch (error: Exception) { invoke.reject(error.message ?: "Could not request calendar access") }
                    }
                    "calendar.sources" -> invoke.resolveObject(googleCalendar.sources())
                    "calendar.select" -> {
                        googleCalendar.select(payload.getString("key"), payload.getBoolean("selected"))
                        invoke.resolve()
                    }
                    "calendar.events" -> {
                        val (start, end) = range(payload)
                        invoke.resolveObject(googleCalendar.events(start, end, payload.getString("firstDay"), payload.getString("endDay")))
                    }
                    "import" -> { UsageLogImporter(context).importNow(); invoke.resolve() }
                    "permission" -> host.runOnUiThread {
                        safely(invoke) {
                            val action = when (payload.getString("kind")) {
                                "usage" -> Settings.ACTION_USAGE_ACCESS_SETTINGS
                                "browser" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                                "media" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                                else -> error("Unknown permission")
                            }
                            host.startActivity(Intent(action)); null
                        }
                    }
                    "settings.save" -> {
                        AppRulesStore.editLocal(context, changed = { it }) { saveSettings(payload) }
                        invoke.resolve()
                    }
                    "rules.get" -> invoke.resolveObject(rulesPayload())
                    "rules.category.create" -> {
                        val id = AppRulesStore.editLocal(context) {
                            db.insertCategory(
                                name = payload.getString("name"),
                                priority = payload.optInt("priority", 0),
                                color = if (payload.isNull("color")) null else payload.optString("color").takeIf { it.isNotBlank() },
                                parentId = if (payload.isNull("parent_id")) null else payload.getLong("parent_id"),
                                regexEnabled = payload.optBoolean("regex_enabled", true),
                                isVisible = payload.optBoolean("is_visible", true),
                                inStats = payload.optBoolean("in_stats", true)
                            )
                        }
                        invoke.resolveObject(id)
                    }
                    "rules.category.update" -> {
                        AppRulesStore.editLocal(context) {
                            db.updateCategory(
                                id = payload.getLong("id"),
                                name = payload.getString("name"),
                                priority = payload.optInt("priority", 0),
                                color = if (payload.isNull("color")) null else payload.optString("color").takeIf { it.isNotBlank() },
                                regexEnabled = payload.optBoolean("regex_enabled", true),
                                isVisible = payload.optBoolean("is_visible", true),
                                inStats = payload.optBoolean("in_stats", true)
                            )
                        }
                        invoke.resolve()
                    }
                    "rules.category.delete" -> {
                        AppRulesStore.editLocal(context) {
                            db.deleteCategory(
                                id = payload.getLong("id"),
                                cascade = payload.optBoolean("cascade", true)
                            )
                        }
                        invoke.resolve()
                    }
                    "rules.regex.create" -> {
                        val id = AppRulesStore.editLocal(context) {
                            db.insertCategoryRegex(
                                categoryId = payload.getLong("category_id"),
                                pattern = payload.getString("pattern")
                            )
                        }
                        invoke.resolveObject(id)
                    }
                    "rules.regex.update" -> {
                        AppRulesStore.editLocal(context) {
                            db.updateCategoryRegex(
                                id = payload.getLong("id"),
                                categoryId = payload.getLong("category_id"),
                                pattern = payload.getString("pattern")
                            )
                        }
                        invoke.resolve()
                    }
                    "rules.regex.delete" -> {
                        AppRulesStore.editLocal(context) {
                            db.deleteCategoryRegex(payload.getLong("id"))
                        }
                        invoke.resolve()
                    }
                    "rules.group.create" -> {
                        val id = AppRulesStore.editLocal(context) {
                            db.insertAppGroup(
                                name = payload.getString("name"),
                                pattern = payload.getString("pattern")
                            )
                        }
                        invoke.resolveObject(id)
                    }
                    "rules.group.update" -> {
                        AppRulesStore.editLocal(context) {
                            db.updateAppGroup(
                                id = payload.getLong("id"),
                                name = payload.getString("name"),
                                pattern = payload.getString("pattern")
                            )
                        }
                        invoke.resolve()
                    }
                    "rules.group.delete" -> {
                        AppRulesStore.editLocal(context) {
                            db.deleteAppGroup(payload.getLong("id"))
                        }
                        invoke.resolve()
                    }
                    "notes.get" -> invoke.resolveObject(mapOf("enabled" to prefs.getBoolean("notes_enabled", true),
                        "text" to context.getSharedPreferences(NotesStore.PREFS, Context.MODE_PRIVATE).getString(NotesStore.CONTENT, "")))
                    "notes.save" -> invoke.resolveObject(NotesStore.save(context, payload.getString("text"),
                        if (payload.isNull("expectedText")) null else payload.getString("expectedText")))
                    "skipped.list" -> invoke.resolveObject(db.getSkippedApps())
                    "skipped.count" -> invoke.resolveObject(db.countMatchingLogs(payload.getString("pattern")))
                    "skipped.add" -> {
                        val pattern = payload.getString("pattern")
                        val count = AppRulesStore.editLocal(context) {
                            db.addSkippedApp(pattern)
                        }
                        invoke.resolveObject(count)
                    }
                    "skipped.update" -> {
                        AppRulesStore.editLocal(context) {
                            db.updateSkippedApp(payload.getLong("id"), payload.getString("pattern"))
                        }
                        invoke.resolve()
                    }
                    "skipped.delete" -> {
                        AppRulesStore.editLocal(context) {
                            db.deleteSkippedApp(payload.getLong("id"))
                        }
                        invoke.resolve()
                    }
                    "skipped.clear" -> {
                        AppRulesStore.editLocal(context) {
                            db.deleteAllSkippedApps()
                        }
                        invoke.resolve()
                    }
                    "log.delete" -> {
                        val id = payload.getLong("id")
                        val isRemote = payload.optBoolean("is_remote", false)
                        val deviceUuid = if (payload.isNull("device_uuid")) null else payload.optString("device_uuid").takeIf { it.isNotBlank() }
                        if (isRemote && deviceUuid != null) db.deleteRemoteLog(deviceUuid, id)
                        else db.deleteLog(id)
                        invoke.resolve()
                    }
                    "sync.check" -> sync.checkServer(payload.getString("server")) { result ->
                        result.fold({
                            host.runOnUiThread { ManualTimerSync.connect(context) }
                            invoke.resolveObject(it)
                        }, { invoke.reject(it.message) })
                    }
                    "sync.setLevel" -> {
                        val saved = sync.setSyncLevel(payload.optString("level", AppRulesStore.LEVEL_STANDARD))
                        invoke.resolveObject(saved)
                    }
                    "sync.change" -> {
                        // Changing server resets only registration, never local logs/notes.
                        host.runOnUiThread { ManualTimerSync.disconnect() }
                        sync.unlockServer(); invoke.resolve()
                    }
                    "sync.register" -> sync.register(payload.optString("name", sync.defaultDeviceName()), payload.optString("role", sync.deviceRole()), completion(invoke))
                    "sync.connectToken" -> sync.connectWithToken(payload.getString("token"), completion(invoke))
                    "sync.approval" -> sync.checkActivation(completion(invoke))
                    "sync.now" -> sync.sync(completion(invoke))
                    "sync.reupload" -> sync.reuploadAllLogs(completion(invoke))
                    "sync.resetLocal" -> {
                        val latch = java.util.concurrent.CountDownLatch(1)
                        host.runOnUiThread {
                            ManualTimerSync.disconnect()
                            latch.countDown()
                        }
                        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                        val result = sync.resetLocalChangesBlocking()
                        if (result.successful) {
                            host.runOnUiThread { ManualTimerSync.connect(context) }
                            invoke.resolveObject(result.message)
                        } else {
                            invoke.reject(result.message)
                        }
                    }
                    "sync.devices" -> invoke.resolveObject(sync.getDevicesBlocking(refreshFromServer = true).map(::managedDeviceMap))
                    "sync.subscribe" -> {
                        val uuid = payload.getString("uuid")
                        val name = if (payload.isNull("name")) null else payload.optString("name").takeIf { it.isNotBlank() }
                        sync.subscribeDeviceBlocking(uuid, name).fold(
                            { count -> invoke.resolveObject(mapOf("downloaded" to count)) },
                            { error -> invoke.reject(error.message ?: "Could not subscribe") }
                        )
                    }
                    "sync.subscribeAll" -> {
                        sync.subscribeAllLoggersBlocking().fold(
                            { (subscribed, downloaded) ->
                                invoke.resolveObject(mapOf("subscribed" to subscribed, "downloaded" to downloaded))
                            },
                            { error -> invoke.reject(error.message ?: "Could not subscribe") }
                        )
                    }
                    "sync.unsubscribe" -> {
                        sync.unsubscribeDeviceBlocking(payload.getString("uuid"))
                        invoke.resolve()
                    }
                    "device.update" -> {
                        val uuid = payload.getString("uuid")
                        val inCal = if (payload.has("in_cal") && !payload.isNull("in_cal")) payload.getBoolean("in_cal") else null
                        val inStats = if (payload.has("in_stats") && !payload.isNull("in_stats")) payload.getBoolean("in_stats") else null
                        sync.updateDeviceVisibility(uuid, inCal, inStats)
                        invoke.resolve()
                    }
                    "manual.category.create" -> {
                        val name = ManualTimerStore.createCategory(context, payload.getString("name"),
                            if (payload.isNull("parent")) null else payload.getString("parent"))
                        if (!sync.isReadOnly()) ManualTimerSync.pushPending()
                        invoke.resolveObject(name)
                    }
                    "timer.save", "timer.stop" -> host.runOnUiThread {
                        val title = payload.optString("title").trim()
                        val project = if (payload.isNull("project")) null else payload.optString("project").takeIf { it.isNotBlank() }
                        if (operation == "timer.save") ManualTimerSync.save(title, project, { invoke.reject(it) }, { invoke.resolve() })
                        else if (ManualTimerSync.timer == null) invoke.reject("No running timer")
                        else ManualTimerSync.stop(title, project, { invoke.reject(it) }, { invoke.resolve() })
                    }
                    else -> invoke.reject("Unknown mobile operation: $operation")
                } }
                // "state" finishes on the UI thread above.
                if (operation != "state") {
                    if (operation in CALLBACK_OPERATIONS) span.note("callback", true)
                    span.done()
                }
            } catch (error: Exception) {
                span.note("error", error.message ?: error.javaClass.simpleName).done("error")
                invoke.reject(error.message ?: "Operation failed")
            }
        }
    }

    private companion object {
        /** Operations that resolve from a callback; their native span covers only the dispatch. */
        val CALLBACK_OPERATIONS = setOf("calendar.permission", "permission", "sync.check", "sync.register",
            "sync.connectToken", "sync.approval", "sync.now", "sync.reupload", "timer.save", "timer.stop")
    }

    @PermissionCallback
    fun calendarPermissionResult(invoke: Invoke) {
        invoke.resolve()
    }

    private fun safely(invoke: Invoke, block: () -> Any?) {
        try { block()?.let { invoke.resolveObject(it) } ?: invoke.resolve() }
        catch (error: Exception) { invoke.reject(error.message ?: "Operation failed") }
    }

    private fun completion(invoke: Invoke): (Boolean, String) -> Unit = { ok, message ->
        if (ok) {
            host.runOnUiThread { ManualTimerSync.connect(context) }
            invoke.resolveObject(message)
        } else invoke.reject(message)
    }

    private fun managedDeviceMap(device: SyncManager.ManagedDevice): Map<String, Any?> = mapOf(
        "uuid" to device.uuid,
        "name" to device.name,
        "is_local" to device.isLocal,
        "is_tracking" to device.isTracking,
        "last_sync_id" to device.lastSyncId,
        "in_cal" to device.inCal,
        "in_stats" to device.inStats,
        "available_on_server" to device.availableOnServer,
        "has_local_logs" to device.hasLocalLogs,
        "role" to device.role
    )

    private fun state(firstLogMs: Long?, devices: List<Map<String, Any?>>): Map<String, Any?> = mapOf(
        "permissions" to mapOf("usage" to UsageLogImporter.hasUsageAccess(context),
            "browser" to ((Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
                .split(':').any { it.substringBefore('/') == context.packageName }),
            "media" to NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)),
        "settings" to (integerSettings.mapValues { (key, default) -> prefs.getInt(key, default) } +
            mapOf("notes_enabled" to prefs.getBoolean("notes_enabled", true), "use_bar_usage_chart" to prefs.getBoolean("use_bar_usage_chart", false))),
        "googleCalendar" to mapOf("allowed" to googleCalendar.allowed(), "selected" to googleCalendar.selected().sorted()),
        "sync" to mapOf("server" to sync.getServerIp(), "registered" to sync.isRegistered(), "active" to sync.isActive(),
            "role" to sync.deviceRole(), "syncLevel" to sync.syncLevel(), "uuid" to sync.getDeviceUuid(), "name" to sync.getLocalDeviceName(),
            "nextSyncSeconds" to sync.secondsUntilNextAutoPush(), "readOnly" to sync.isReadOnly(),
            "hasLocalChanges" to sync.hasLocalChanges()),
        "devices" to devices,
        "timer" to ManualTimerSync.timer, "timerStatus" to ManualTimerSync.status.name,
        "manualEntries" to ManualTimerStore.entries(context),
        "projects" to ManualTimerSync.projects,
        "version" to host.packageManager.getPackageInfo(context.packageName, 0).versionName,
        "firstLogMs" to firstLogMs)

    private fun rulesPayload(): Map<String, Any> {
        val regexes = db.getCategoryRegexes()
        val groups = db.getAppGroups()
        val skipped = db.getSkippedApps()
        val patterns = regexes.map { it.pattern } + groups.map { it.pattern } + skipped.map { it.pattern }
        return mapOf(
            "categories" to db.getCategories().map {
                mapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "priority" to it.priority,
                    "color" to it.color,
                    "regex_enabled" to it.regexEnabled,
                    "is_visible" to it.isVisible,
                    "in_stats" to it.inStats,
                    "parent_id" to it.parentId
                )
            },
            "regexes" to regexes.map {
                mapOf(
                    "id" to it.id,
                    "category_id" to it.categoryId,
                    "pattern" to it.pattern
                )
            },
            "appGroups" to groups.map {
                mapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "pattern" to it.pattern
                )
            },
            "skippedApps" to skipped.map {
                mapOf(
                    "id" to it.id,
                    "pattern" to it.pattern
                )
            },
            "unsupportedPatterns" to patterns.distinct().filter {
                runCatching { AppRulesEngine.validatePattern(it) }.isFailure
            }
        )
    }

    private fun saveSettings(payload: JSONObject): Boolean {
        val syncedKeys = setOf("day_start_hour", "min_log_duration", "max_attach_distance", "lookahead_window", "min_timeblock_duration")
        var groupingChanged = false
        val editor = prefs.edit()
        payload.keys().forEach { key ->
            when {
                integerSettings.containsKey(key) -> {
                    val value = payload.getInt(key)
                    val minimum = if (key == "min_log_duration" || key == "min_timeblock_duration") 1 else 0
                    val maximum = if (key == "day_start_hour") 23 else 86400
                    require(value in minimum..maximum) { "Invalid value for $key" }
                    if (key in syncedKeys && prefs.getInt(key, integerSettings[key]!!) != value) {
                        groupingChanged = true
                    }
                    editor.putInt(key, value)
                }
                key == "notes_enabled" || key == "use_bar_usage_chart" -> editor.putBoolean(key, payload.getBoolean(key))
                else -> error("Unknown setting: $key")
            }
        }
        check(editor.commit()) { "Could not save settings" }
        return groupingChanged
    }

    private fun range(payload: JSONObject): Pair<Long, Long> {
        val start = payload.getLong("startMs"); val end = payload.getLong("endMs")
        require(start >= 0 && end > start) { "Invalid time range" }
        return start to end
    }

    private fun appName(pkg: String): String = labels.getOrPut(pkg) {
        runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
    }

    private fun logs(payload: JSONObject): List<Map<String, Any?>> {
        val (start, end) = range(payload)
        val limit = payload.optInt("limit", 100).coerceIn(1, 500)
        val offset = payload.optInt("offset", 0).coerceAtLeast(0)
        val scope = payload.optString("scope", "logs")
        val requestedDeviceUuid = if (payload.isNull("deviceUuid")) null else payload.optString("deviceUuid").takeIf { it.isNotBlank() }
        val remoteDevices = db.getRemoteDevices()
        val remoteNameByUuid = remoteDevices.associate { it.uuid to it.name }
        val localFilterUuid = sync.localDeviceFilterUuid()
        val localUuid = localFilterUuid ?: RemoteLogSync.LOCAL_DEVICE_KEY
        val localName = sync.getLocalDeviceName()
        val selection = RemoteLogSync.resolveDeviceFilter(
            scope = scope,
            requestedDeviceUuid = requestedDeviceUuid,
            localUuid = localFilterUuid,
            localInCal = sync.isLocalInCal(),
            localInStats = sync.isLocalInStats(),
            remoteDevices = remoteDevices
        )
        PerfLog.note("scope", scope); PerfLog.note("offset", offset); PerfLog.note("limit", limit)
        PerfLog.note("range_hours", (end - start) / 3_600_000.0)
        PerfLog.note("remote_devices", selection.remoteUuids.size); PerfLog.note("local", selection.includeLocal)
        PerfLog.stage("devices")
        if (!selection.includeLocal && selection.remoteUuids.isEmpty()) return emptyList()

        val branches = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (selection.includeLocal) {
            branches.add(
                """SELECT id, package_name, app_label, activity_class, start_timestamp, end_timestamp, duration, category,
                          last_time_used, total_time_in_foreground_ms, last_time_visible, total_time_visible_ms,
                          last_time_fgs_used, total_time_fgs_used_ms, is_system_app, version_name, version_code,
                          install_time, update_time, task_root_package, task_root_class, instance_id,
                          start_event_type, end_event_type,
                          NULL AS device_uuid, 0 AS is_remote
                   FROM logs
                   WHERE start_timestamp < CAST(? AS INTEGER)
                     AND COALESCE(end_timestamp, start_timestamp + duration * 1000) > CAST(? AS INTEGER)"""
            )
            args.add(end.toString())
            args.add(start.toString())
        }
        if (selection.remoteUuids.isNotEmpty()) {
            val placeholders = selection.remoteUuids.joinToString(",") { "?" }
            branches.add(
                """SELECT id, app AS package_name, app AS app_label, NULL AS activity_class, start_timestamp, end_timestamp, duration, NULL AS category,
                          NULL AS last_time_used, NULL AS total_time_in_foreground_ms, NULL AS last_time_visible, NULL AS total_time_visible_ms,
                          NULL AS last_time_fgs_used, NULL AS total_time_fgs_used_ms, NULL AS is_system_app, NULL AS version_name, NULL AS version_code,
                          NULL AS install_time, NULL AS update_time, NULL AS task_root_package, NULL AS task_root_class, NULL AS instance_id,
                          'REMOTE_SYNC' AS start_event_type, NULL AS end_event_type,
                          device_uuid, 1 AS is_remote
                   FROM remote_logs
                   WHERE device_uuid IN ($placeholders)
                     AND start_timestamp < CAST(? AS INTEGER)
                     AND end_timestamp > CAST(? AS INTEGER)"""
            )
            args.addAll(selection.remoteUuids)
            args.add(end.toString())
            args.add(start.toString())
        }
        args.add(limit.toString())
        args.add(offset.toString())

        val result = mutableListOf<Map<String, Any?>>()
        val sql = """SELECT * FROM (${branches.joinToString(" UNION ALL ")})
            ORDER BY start_timestamp DESC, is_remote ASC, device_uuid ASC, id DESC
            LIMIT CAST(? AS INTEGER) OFFSET CAST(? AS INTEGER)"""
        db.readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
            var first = true
            while (cursor.moveToNext()) {
                if (first) { PerfLog.stage("query_first_row"); first = false }
                val row = mutableMapOf<String, Any?>()
                cursor.columnNames.forEachIndexed { index, name ->
                    row[name] = when (cursor.getType(index)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> null
                        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        else -> cursor.getString(index)
                    }
                }
                val isRemote = (row["is_remote"] as? Long ?: 0L) == 1L
                row["is_remote"] = isRemote
                if (isRemote) {
                    val uuid = row["device_uuid"]?.toString().orEmpty()
                    row["app_name"] = row["package_name"].toString()
                    row["device_name"] = remoteNameByUuid[uuid] ?: uuid
                } else {
                    row["app_name"] = appName(row["package_name"].toString())
                    row["device_uuid"] = localUuid
                    row["device_name"] = localName
                }
                result.add(row)
            }
        }
        PerfLog.stage("read_rows")
        PerfLog.note("rows", result.size)
        return result
    }

    private fun usage(payload: JSONObject): Map<String, Any?> {
        val (start, end) = range(payload)
        val browserOnly = payload.optBoolean("browserOnly", false)
        val scope = payload.optString("scope", "stats")
        val requestedDeviceUuid = if (payload.isNull("deviceUuid")) null else payload.optString("deviceUuid").takeIf { it.isNotBlank() }
        val selection = RemoteLogSync.resolveDeviceFilter(
            scope = scope,
            requestedDeviceUuid = requestedDeviceUuid,
            localUuid = sync.localDeviceFilterUuid(),
            localInCal = sync.isLocalInCal(),
            localInStats = sync.isLocalInStats(),
            remoteDevices = db.getRemoteDevices()
        )
        val apps = linkedMapOf<Triple<Boolean, String?, String>, MutableMap<String, Any>>()
        val localPackagesByLabel = mutableMapOf<String, MutableSet<String>>()
        val days = linkedMapOf<String, Long>()
        var total = 0L

        fun accumulateUsage(pkg: String, display: String, group: String?, rawStart: Long, rawEnd: Long, rawDuration: Long, isRemote: Boolean) {
            val from = maxOf(start, rawStart)
            val to = minOf(end, rawEnd)
            val seconds = minOf(rawDuration, maxOf(0L, (to - from) / 1000L))
            if (seconds <= 0L) return
            if (group == null && !isRemote && !browserOnly) {
                localPackagesByLabel.getOrPut(display) { mutableSetOf() }.add(pkg)
            }
            // Remote logs only carry a display name. Combine with a local app only when that name is unambiguous.
            val packageIdentity = if (group != null) null else if (isRemote) localPackagesByLabel[display]?.singleOrNull() else pkg
            val label = group ?: display
            val row = apps.getOrPut(Triple(group != null, packageIdentity, label)) {
                mutableMapOf("packageName" to (group?.let { "group:$it" } ?: packageIdentity ?: pkg), "label" to label, "seconds" to 0L)
            }
            row["seconds"] = (row["seconds"] as Long) + seconds
            total += seconds
            // Split across local calendar days, respecting the configured start hour and DST.
            var current = from
            var remaining = seconds
            while (current < to && remaining > 0L) {
                val day = java.util.Calendar.getInstance().apply {
                    timeInMillis = current; set(java.util.Calendar.HOUR_OF_DAY, prefs.getInt("day_start_hour", 6))
                    set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
                    if (timeInMillis > current) add(java.util.Calendar.DAY_OF_YEAR, -1)
                }
                val keyDay = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(day.time)
                day.add(java.util.Calendar.DAY_OF_YEAR, 1)
                val boundary = minOf(to, day.timeInMillis)
                val part = minOf(remaining, maxOf(0L, (boundary - current) / 1000L))
                days[keyDay] = (days[keyDay] ?: 0L) + part
                remaining -= part; current = boundary
            }
        }

        val skippedPatterns = db.getSkippedApps().map { it.pattern }
        val appGroups = db.getAppGroups().asReversed().map { AppRulesEngine.SyncedAppGroup(it.name, it.pattern) }
        PerfLog.note("scope", scope); PerfLog.note("browser_only", browserOnly)
        PerfLog.note("range_hours", (end - start) / 3_600_000.0); PerfLog.note("remote_devices", selection.remoteUuids.size)
        PerfLog.stage("setup")
        var localRows = 0
        var remoteRows = 0

        if (selection.includeLocal) {
            // Iterate the range without sending the full log history across the bridge.
            db.readableDatabase.rawQuery("""SELECT package_name, app_label, start_timestamp,
                COALESCE(end_timestamp, start_timestamp + duration * 1000), duration FROM logs
                WHERE start_timestamp < CAST(? AS INTEGER) AND COALESCE(end_timestamp, start_timestamp + duration * 1000) > CAST(? AS INTEGER)""",
                arrayOf(end.toString(), start.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    localRows++
                    val pkg = cursor.getString(0)
                    val rawAppLabel = cursor.getString(1)
                    if (skippedPatterns.any { AppRulesEngine.matchesSkipped(it, pkg, rawAppLabel ?: appName(pkg)) }) continue
                    if (browserOnly && !BrowserTitleCache.isBrowserPackage(pkg)) continue
                    val rawDisplay = if (browserOnly) rawAppLabel ?: appName(pkg) else appName(pkg)
                    val group = AppRulesEngine.matchingAppGroup(rawDisplay, appGroups)
                    accumulateUsage(pkg, rawDisplay, group, cursor.getLong(2), cursor.getLong(3), cursor.getLong(4), isRemote = false)
                }
            }
            PerfLog.stage("local")
        }
        if (selection.remoteUuids.isNotEmpty()) {
            val placeholders = selection.remoteUuids.joinToString(",") { "?" }
            val args = selection.remoteUuids.toTypedArray() + arrayOf(end.toString(), start.toString())
            db.readableDatabase.rawQuery("""SELECT app, start_timestamp, end_timestamp, duration FROM remote_logs
                WHERE device_uuid IN ($placeholders)
                  AND start_timestamp < CAST(? AS INTEGER) AND end_timestamp > CAST(? AS INTEGER)""",
                args).use { cursor ->
                while (cursor.moveToNext()) {
                    remoteRows++
                    val rawApp = cursor.getString(0)
                    if (skippedPatterns.any { AppRulesEngine.matchesSkipped(it, rawApp, rawApp) }) continue
                    if (browserOnly && !RemoteLogSync.isBrowserAppName(rawApp)) continue
                    val group = AppRulesEngine.matchingAppGroup(rawApp, appGroups)
                    accumulateUsage(rawApp, rawApp, group, cursor.getLong(1), cursor.getLong(2), cursor.getLong(3), isRemote = true)
                }
            }
            PerfLog.stage("remote")
        }
        PerfLog.note("local_rows", localRows); PerfLog.note("remote_rows", remoteRows); PerfLog.note("apps", apps.size)
        return mapOf("total" to total, "apps" to apps.values.sortedByDescending { it["seconds"] as Long },
            "days" to days.toSortedMap().map { mapOf("date" to it.key, "seconds" to it.value) })
    }
}
