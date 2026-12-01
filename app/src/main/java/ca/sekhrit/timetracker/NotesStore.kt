package ca.sekhrit.timetracker

import android.content.Context
import com.google.gson.Gson
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID

/** One lock for editor saves and sync acknowledgements across all activities/workers. */
object NotesStore {
    const val PREFS = "TimeTrackerNotes"
    const val CONTENT = "notes_content"
    private const val LOCAL_MODIFIED = "local_modified_readonly"
    private const val CONNECTION_GENERATION = "connection_generation"
    private val lock = Any()
    private val syncLock = Any()
    private val gson = Gson()
    private data class State(val server: String = "", val revision: Long = 0, val text: String = "")
    private data class Snapshot(val revision: Long, val text: String)
    private data class Update(val operation_id: String, val base_revision: Long, val text: String)
    private data class SyncSnapshot(val state: State, val text: String, val edit: String, val localModified: Boolean, val generation: String?)

    fun save(context: Context, incoming: String, expected: String? = null) = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = prefs.getString(CONTENT, "") ?: ""
        val text = if(expected != null && expected != current && current != incoming) preserve(current, incoming) else incoming
        if (prefs.getString(CONTENT, "") != text) {
            val editor = prefs.edit().putString(CONTENT, text).putString("edit_id", UUID.randomUUID().toString())
            if (SyncManager.isReadOnly(context)) editor.putBoolean(LOCAL_MODIFIED, true)
            check(editor.commit()) { "Could not save notes" }
        }
        text
    }

    fun hasLocalChanges(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(LOCAL_MODIFIED, false)

    fun clearConnectionState(context: Context) = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        check(prefs.edit().remove("sync_state").remove("edit_id")
            .putString(CONNECTION_GENERATION, UUID.randomUUID().toString()).commit())
    }

    fun resetLocal(context: Context) = synchronized(lock) {
        check(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(CONTENT)
                .remove("sync_state")
                .remove("edit_id")
                .remove(LOCAL_MODIFIED)
                .putString(CONNECTION_GENERATION, UUID.randomUUID().toString())
                .commit()
        ) { "Could not reset notes" }
    }

    private fun preserve(current: String, incoming: String): String {
        val prefix = "<!--time-tracker-rich-notes-->"
        fun html(text: String) = if(text.startsWith(prefix)) text.removePrefix(prefix) else "<p>" + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>") + "</p>"
        if(current.isEmpty()) return incoming
        if(incoming.isEmpty()) return current
        return prefix + html(current) + "<h3>Preserved conflicting edit</h3>" + html(incoming)
    }
    /** Blocking: called only from sync's background thread/callback. */
    fun sync(
        context: Context,
        client: OkHttpClient,
        server: String,
        token: String,
        readOnly: Boolean = false,
        deviceUuid: String? = null
    ) = synchronized(syncLock) {
        val effectiveReadOnly = readOnly || SyncManager.isReadOnly(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val (state, text, edit, localModified, generation) = synchronized(lock) {
            var state = prefs.getString("sync_state", null)?.let { gson.fromJson(it, State::class.java) } ?: State()
            if (state.server != server) state = State(server = server)
            val text = prefs.getString(CONTENT, "") ?: ""
            val edit = prefs.getString("edit_id", null) ?: UUID.randomUUID().toString().also {
                check(prefs.edit().putString("edit_id", it).commit())
            }
            val localModified = prefs.getBoolean(LOCAL_MODIFIED, false)
            SyncSnapshot(state, text, edit, localModified, prefs.getString(CONNECTION_GENERATION, null))
        }
        val builder = Request.Builder().url("$server/v1/notes").header("Authorization", "Bearer $token")
        if (!deviceUuid.isNullOrBlank()) builder.header("X-Device-UUID", deviceUuid)
        if (effectiveReadOnly) {
            if (localModified) return@synchronized
            val snapshot = client.newCall(builder.get().build()).execute().use { response ->
                if (response.code == 404) return@synchronized
                if (!response.isSuccessful) throw IOException("Notes sync failed (${response.code})")
                gson.fromJson(response.body?.string() ?: throw IOException("Empty notes response"), Snapshot::class.java)
            }
            synchronized(lock) {
                if (prefs.getString(CONNECTION_GENERATION, null) == generation &&
                    prefs.getString(CONTENT, "") == text &&
                    prefs.getString("edit_id", null) == edit &&
                    !prefs.getBoolean(LOCAL_MODIFIED, false)
                ) {
                    check(
                        prefs.edit()
                            .putString(CONTENT, snapshot.text)
                            .putString("sync_state", gson.toJson(State(server, snapshot.revision, snapshot.text)))
                            .putBoolean(LOCAL_MODIFIED, false)
                            .commit()
                    )
                }
            }
            return@synchronized
        }
        if (text != state.text) builder.post(gson.toJson(Update(edit, state.revision, text)).toRequestBody("application/json".toMediaType()))
        val snapshot = client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException(if(response.code == 404) "Notes sync requires an updated Time Tracker server" else "Notes sync failed (${response.code})")
            gson.fromJson(response.body?.string() ?: throw IOException("Empty notes response"), Snapshot::class.java)
        }
        synchronized(lock) {
            // Leave a newer local edit pending with its original base: next sync preserves both.
            if (prefs.getString(CONNECTION_GENERATION, null) == generation &&
                prefs.getString(CONTENT, "") == text && prefs.getString("edit_id", null) == edit
            ) {
                check(prefs.edit().putString(CONTENT, snapshot.text).putString("sync_state", gson.toJson(State(server, snapshot.revision, snapshot.text))).commit())
            }
        }
    }
}
