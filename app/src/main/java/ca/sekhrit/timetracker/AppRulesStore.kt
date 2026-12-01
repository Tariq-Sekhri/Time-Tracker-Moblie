package ca.sekhrit.timetracker

import android.content.Context
import com.google.gson.Gson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID

/** Manages Full Sync state and conflict-safe updates for categories, rules, groups, skipped apps, and grouping settings. */
object AppRulesStore {
    const val PREFS = "TimeTrackerAppRules"
    const val LEVEL_STANDARD = "standard"
    const val LEVEL_FULL = "full"

    private const val MAIN_PREFS = "TimeTrackerPrefs"
    private const val PREF_SYNC_LEVEL = "sync_level"
    private const val KEY_SYNC_STATE = "sync_state"
    private const val KEY_EDIT_ID = "edit_id"
    private const val KEY_MANUAL_RULES = "manual_rules_json"
    private const val KEY_LOCAL_MODIFIED = "local_modified_readonly"
    private const val KEY_CONNECTION_GENERATION = "connection_generation"

    private val defaultSettings = AppRulesEngine.SyncedSettings(
        dayStartHour = 6,
        minLogDuration = 1,
        maxAttachDistance = 400,
        lookaheadWindow = 500,
        minTimeblockDuration = 300
    )

    private val lock = Any()
    private val syncLock = Any()
    private val gson = Gson()

    private data class SyncState(
        val server: String = "",
        val revision: Long = 0L,
        val payloadJson: String = "",
        val operationId: String = "",
        val pending: AppRulesEngine.RulesPayload? = null,
        val pendingLocalJson: String? = null,
        val serverPayload: AppRulesEngine.RulesPayload? = null,
    )

    private data class PreparedSync(
        val state: SyncState,
        val payload: AppRulesEngine.RulesPayload,
        val payloadJson: String,
        val editId: String?,
        val localModified: Boolean,
        val generation: String?,
    )

    fun syncLevel(context: Context): String {
        val raw = context.getSharedPreferences(MAIN_PREFS, Context.MODE_PRIVATE)
            .getString(PREF_SYNC_LEVEL, LEVEL_STANDARD)
        return if (raw == LEVEL_FULL) LEVEL_FULL else LEVEL_STANDARD
    }

    fun setSyncLevel(context: Context, level: String): String {
        val clean = if (level == LEVEL_FULL) LEVEL_FULL else LEVEL_STANDARD
        check(
            context.getSharedPreferences(MAIN_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_SYNC_LEVEL, clean)
                .commit()
        ) { "Could not save sync level" }
        return clean
    }

    fun <T> editLocal(context: Context, changed: (T) -> Boolean = { true }, edit: () -> T): T =
        synchronized(lock) {
            val result = edit()
            if (!changed(result)) return@synchronized result
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val editor = prefs.edit()
                .putString(KEY_EDIT_ID, UUID.randomUUID().toString())
            if (SyncManager.isReadOnly(context)) {
                editor.putBoolean(KEY_LOCAL_MODIFIED, true)
            }
            check(editor.commit()) { "Could not record rule change" }
            result
        }

    fun hasLocalChanges(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCAL_MODIFIED, false)

    fun clearConnectionState(context: Context) = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        check(prefs.edit().remove(KEY_SYNC_STATE).remove(KEY_MANUAL_RULES)
            .putString(KEY_CONNECTION_GENERATION, UUID.randomUUID().toString()).commit())
    }

    fun resetLocal(context: Context, dbHelper: DatabaseHelper) {
        synchronized(lock) {
            check(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .putString(KEY_CONNECTION_GENERATION, UUID.randomUUID().toString())
                    .commit()
            ) { "Could not reset app rules sync state" }
            saveSettings(context, defaultSettings)
            dbHelper.resetRulesToDefaults()
        }
    }

    fun readSettings(context: Context): AppRulesEngine.SyncedSettings {
        val prefs = context.getSharedPreferences(MAIN_PREFS, Context.MODE_PRIVATE)
        return AppRulesEngine.SyncedSettings(
            dayStartHour = prefs.getInt("day_start_hour", defaultSettings.dayStartHour),
            minLogDuration = prefs.getInt("min_log_duration", defaultSettings.minLogDuration),
            maxAttachDistance = prefs.getInt("max_attach_distance", defaultSettings.maxAttachDistance),
            lookaheadWindow = prefs.getInt("lookahead_window", defaultSettings.lookaheadWindow),
            minTimeblockDuration = prefs.getInt("min_timeblock_duration", defaultSettings.minTimeblockDuration)
        )
    }

    private fun saveSettings(context: Context, settings: AppRulesEngine.SyncedSettings) {
        check(
            context.getSharedPreferences(MAIN_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt("day_start_hour", settings.dayStartHour.coerceIn(0, 23))
                .putInt("min_log_duration", settings.minLogDuration.coerceIn(1, 86_400))
                .putInt("max_attach_distance", settings.maxAttachDistance.coerceIn(0, 86_400))
                .putInt("lookahead_window", settings.lookaheadWindow.coerceIn(0, 86_400))
                .putInt("min_timeblock_duration", settings.minTimeblockDuration.coerceIn(1, 86_400))
                .commit()
        ) { "Could not apply synced settings" }
    }

    private fun readManualRules(prefs: android.content.SharedPreferences): List<AppRulesEngine.SyncedManualRule> {
        val raw = prefs.getString(KEY_MANUAL_RULES, null) ?: return emptyList()
        return runCatching {
            gson.fromJson(raw, Array<AppRulesEngine.SyncedManualRule>::class.java)?.toList() ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** Blocking sync call executed on background sync threads. Returns true if local rules changed. */
    fun sync(
        context: Context,
        dbHelper: DatabaseHelper,
        client: OkHttpClient,
        server: String,
        token: String,
        readOnly: Boolean = false,
        deviceUuid: String? = null
    ): Boolean = synchronized(syncLock) {
        if (syncLevel(context) != LEVEL_FULL) return@synchronized false

        val effectiveReadOnly = readOnly || SyncManager.isReadOnly(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val prepared = synchronized(lock) {
            var state = prefs.getString(KEY_SYNC_STATE, null)?.let {
                runCatching { gson.fromJson(it, SyncState::class.java) }.getOrNull()
            } ?: SyncState()
            if (state.server != server) {
                state = SyncState(server = server)
            }
            val editId = prefs.getString(KEY_EDIT_ID, null)
            val localModified = prefs.getBoolean(KEY_LOCAL_MODIFIED, false)
            val manualRules = readManualRules(prefs)
            val payload = dbHelper.exportRulesPayload(readSettings(context), manualRules)
            val payloadJson = AppRulesEngine.canonicalJson(payload)
            PreparedSync(state, payload, payloadJson, editId, localModified, prefs.getString(KEY_CONNECTION_GENERATION, null))
        }
        fun currentConnection() = prefs.getString(KEY_CONNECTION_GENERATION, null) == prepared.generation

        fun authorized(builder: Request.Builder = Request.Builder()): Request.Builder {
            builder.url("$server/v1/rules").header("Authorization", "Bearer $token")
            if (!deviceUuid.isNullOrBlank()) builder.header("X-Device-UUID", deviceUuid)
            return builder
        }

        fun fetchSnapshot(ignore404: Boolean): AppRulesEngine.RulesSnapshot? {
            return client.newCall(authorized().get().build()).execute().use { response ->
                when {
                    response.code == 404 -> {
                        if (ignore404) null
                        else throw IOException("Full sync requires an updated Time Tracker server")
                    }
                    !response.isSuccessful -> throw IOException("App rules sync failed (${response.code})")
                    else -> {
                        val body = response.body?.string() ?: throw IOException("Empty app rules response")
                        gson.fromJson(body, AppRulesEngine.RulesSnapshot::class.java)
                            ?: throw IOException("Invalid app rules response")
                    }
                }
            }
        }

        fun postSnapshot(operationId: String, baseRevision: Long, payload: AppRulesEngine.RulesPayload): AppRulesEngine.RulesSnapshot {
            val update = AppRulesEngine.RulesUpdate(operationId, baseRevision, payload)
            val req = authorized()
                .post(gson.toJson(update).toRequestBody("application/json".toMediaType()))
                .build()
            return client.newCall(req).execute().use { response ->
                when {
                    response.code == 404 -> throw IOException("Full sync requires an updated Time Tracker server")
                    response.code == 400 -> {
                        val reason = response.body?.string()?.trim()?.take(200).orEmpty()
                        synchronized(lock) {
                            if (currentConnection()) {
                                val retryState = if (reason == "rules revision belongs to a different server") {
                                    SyncState(server = server)
                                } else {
                                    prepared.state.copy(operationId = "", pending = null, pendingLocalJson = null)
                                }
                                check(prefs.edit().putString(KEY_SYNC_STATE, gson.toJson(retryState)).commit())
                            }
                        }
                        throw IOException(if (reason.isEmpty()) "Server rejected app rules" else "Server rejected app rules: $reason")
                    }
                    !response.isSuccessful -> throw IOException("App rules sync failed (${response.code})")
                    else -> {
                        val body = response.body?.string() ?: throw IOException("Empty app rules response")
                        gson.fromJson(body, AppRulesEngine.RulesSnapshot::class.java)
                            ?: throw IOException("Invalid app rules response")
                    }
                }
            }
        }

        if (effectiveReadOnly) {
            if (prepared.localModified) return@synchronized false
            val snapshot = fetchSnapshot(ignore404 = true) ?: return@synchronized false
            val normalizedRemote = AppRulesEngine.normalize(snapshot.payload)
            val remoteJson = AppRulesEngine.canonicalJson(normalizedRemote)
            if (snapshot.revision == 0L && normalizedRemote.categories.isEmpty()) {
                synchronized(lock) {
                    if (currentConnection() && prefs.getString(KEY_EDIT_ID, null) == prepared.editId && !prefs.getBoolean(KEY_LOCAL_MODIFIED, false)) {
                        check(
                            prefs.edit()
                                .putString(KEY_SYNC_STATE, gson.toJson(SyncState(server, 0L, prepared.payloadJson, "")))
                                .commit()
                        )
                    }
                }
                return@synchronized false
            }
            var changed = false
            synchronized(lock) {
                if (currentConnection() && prefs.getString(KEY_EDIT_ID, null) == prepared.editId &&
                    !prefs.getBoolean(KEY_LOCAL_MODIFIED, false)
                ) {
                    if (remoteJson != prepared.payloadJson) {
                        dbHelper.applyRulesPayload(normalizedRemote)
                        normalizedRemote.settings?.let { saveSettings(context, it) }
                        changed = true
                    }
                    val postApply = dbHelper.exportRulesPayload(readSettings(context), normalizedRemote.manualRules)
                    val postApplyJson = AppRulesEngine.canonicalJson(postApply)
                    check(
                        prefs.edit()
                            .putString(KEY_MANUAL_RULES, gson.toJson(normalizedRemote.manualRules))
                            .putString(KEY_SYNC_STATE, gson.toJson(SyncState(server, snapshot.revision, postApplyJson, serverPayload = normalizedRemote)))
                            .putBoolean(KEY_LOCAL_MODIFIED, false)
                            .commit()
                    )
                }
            }
            return@synchronized changed
        }

        val initialState = prepared.state
        var sentLocalJson = prepared.payloadJson
        var posted = false

        fun upload(payload: AppRulesEngine.RulesPayload, baseRevision: Long): AppRulesEngine.RulesSnapshot {
            val pending = initialState.copy(
                revision = baseRevision,
                operationId = UUID.randomUUID().toString(),
                pending = payload,
                pendingLocalJson = prepared.payloadJson,
            )
            synchronized(lock) {
                if (!currentConnection()) throw IOException("Sync server connection changed")
                check(prefs.edit().putString(KEY_SYNC_STATE, gson.toJson(pending)).commit())
            }
            posted = true
            return postSnapshot(pending.operationId, baseRevision, payload)
        }

        val pending = initialState.pending
        val pendingLocalJson = initialState.pendingLocalJson
        val snapshot = if (pending != null && pendingLocalJson != null) {
            synchronized(lock) {
                if (!currentConnection()) throw IOException("Sync server connection changed")
            }
            sentLocalJson = pendingLocalJson
            posted = true
            postSnapshot(initialState.operationId, initialState.revision, pending)
        } else if (initialState.revision == 0L && initialState.payloadJson.isEmpty()) {
            val remote = fetchSnapshot(ignore404 = false)!!
            val normalizedRemote = AppRulesEngine.normalize(remote.payload)
            val factory = AppRulesEngine.factoryRules(defaultSettings)
            if (remote.revision == 0L) {
                if (prepared.payload == factory) return@synchronized false
                upload(prepared.payload, 0L)
            } else {
                val projected = AppRulesEngine.applyLocalDelta(factory, prepared.payload, normalizedRemote)
                if (projected == normalizedRemote) remote else upload(projected, remote.revision)
            }
        } else if (prepared.payloadJson == initialState.payloadJson) {
            fetchSnapshot(ignore404 = false)!!
        } else {
            val remote = initialState.serverPayload
            if (remote == null) {
                // Older clients did not save the complete server snapshot.
                val current = fetchSnapshot(ignore404 = false)!!
                val normalized = AppRulesEngine.normalize(current.payload)
                val base = gson.fromJson(initialState.payloadJson, AppRulesEngine.RulesPayload::class.java)
                val uploadPayload = AppRulesEngine.applyLocalDelta(base, prepared.payload, normalized)
                if (uploadPayload == normalized) current else upload(uploadPayload, current.revision)
            } else {
                val base = gson.fromJson(initialState.payloadJson, AppRulesEngine.RulesPayload::class.java)
                val projected = AppRulesEngine.applyLocalDelta(base, prepared.payload, remote)
                if (projected == remote) fetchSnapshot(ignore404 = false)!! else upload(projected, initialState.revision)
            }
        }

        val normalizedRemote = AppRulesEngine.normalize(snapshot.payload)
        val remoteJson = AppRulesEngine.canonicalJson(normalizedRemote)
        var changed = false
        synchronized(lock) applyResult@ {
            if (!currentConnection() || syncLevel(context) != LEVEL_FULL || SyncManager.isReadOnly(context)) return@applyResult
            if (!posted && snapshot.revision < initialState.revision) {
                check(prefs.edit().remove(KEY_SYNC_STATE).commit())
                return@applyResult
            }
            val local = dbHelper.exportRulesPayload(readSettings(context), readManualRules(prefs))
            val unchanged = AppRulesEngine.canonicalJson(local) == sentLocalJson &&
                prefs.getString(KEY_EDIT_ID, null) == prepared.editId
            if (!unchanged && !posted) return@applyResult
            val editor = prefs.edit()
            val acknowledgedLocalJson = if (unchanged) {
                if (remoteJson != sentLocalJson) {
                    dbHelper.applyRulesPayload(normalizedRemote)
                    normalizedRemote.settings?.let { saveSettings(context, it) }
                    changed = true
                }
                editor.putString(KEY_MANUAL_RULES, gson.toJson(normalizedRemote.manualRules)).remove(KEY_EDIT_ID)
                val postApply = dbHelper.exportRulesPayload(readSettings(context), normalizedRemote.manualRules)
                AppRulesEngine.canonicalJson(postApply)
            } else {
                // Keep the newer local edit and use the sent payload as its next base.
                sentLocalJson
            }
            val state = SyncState(server, snapshot.revision, acknowledgedLocalJson, serverPayload = normalizedRemote)
            check(editor.putString(KEY_SYNC_STATE, gson.toJson(state)).commit())
        }
        changed
    }
}
