package ca.sekhrit.timetracker

import android.content.Context
import android.os.Build
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.stream.JsonReader
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.max

class SyncManager(private val context: Context) {
    private val prefs = context.getSharedPreferences("TimeTrackerPrefs", Context.MODE_PRIVATE)
    private val dbHelper = DatabaseHelper(context)
    private val client: OkHttpClient by lazy {
        sharedClient.newBuilder()
            .addInterceptor(ReadOnlySyncGuard.interceptor { isReadOnly() })
            .build()
    }
    private val gson = Gson()

    init {
        runCatching { PerfLog.init(context) }
        clearUnregisteredServerAddress()
    }

    /** Older versions saved a server address on install. Once, forget an address this device never
     *  registered with, so the user has to enter their own. */
    private fun clearUnregisteredServerAddress() = synchronized(connectionLock) {
        if (prefs.getBoolean(PREF_UNREGISTERED_SERVER_CLEARED, false)) return@synchronized
        val edit = prefs.edit()
        if (!isRegistered()) edit.remove(PREF_SERVER_IP).remove(PREF_SERVER_ID)
        edit.putBoolean(PREF_UNREGISTERED_SERVER_CLEARED, true).apply()
    }

    fun isReadOnly(): Boolean = isReadOnly(context)

    /** Posts a `{"metrics":[...]}` body to the server. False when this device must not upload. */
    fun uploadPerfMetrics(body: String): Boolean {
        if (isReadOnly() || !isActive()) return false
        val (ip, token, uuid) = connection() ?: return false
        val request = authorizedRequest(baseUrl(ip) + "/v1/perf", token, uuid)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Perf upload failed: HTTP ${response.code}")
        }
        return true
    }

    fun hasServerIp(): Boolean = !getServerIp().isNullOrBlank()

    fun getServerIp(): String? = prefs.getString(PREF_SERVER_IP, null)

    fun deviceRole(): String = if (isConsumer(context)) CONSUMER else LOGGER
    fun syncLevel(): String = AppRulesStore.syncLevel(context)
    fun setSyncLevel(level: String): String = AppRulesStore.setSyncLevel(context, level)
    fun getDeviceUuid(): String? = prefs.getString(PREF_DEVICE_UUID, null)

    fun isRegistered(): Boolean =
        !getDeviceToken().isNullOrBlank() && !getDeviceUuid().isNullOrBlank()

    fun isConfigured(): Boolean = hasServerIp() && isRegistered()

    fun isActive(): Boolean = isRegistered() && prefs.getBoolean(PREF_DEVICE_ACTIVE, false)

    fun serverBaseUrl(): String? = getServerIp()?.takeIf { it.isNotBlank() }?.let(::baseUrl)

    fun deviceToken(): String? = getDeviceToken()

    data class ActiveConnection(val baseUrl: String, val token: String, val uuid: String)

    private data class Connection(val address: String, val token: String, val uuid: String)
    private fun connection(): Connection? = synchronized(connectionLock) {
        val address = getServerIp() ?: return@synchronized null
        val token = getDeviceToken() ?: return@synchronized null
        val uuid = getDeviceUuid() ?: return@synchronized null
        Connection(address, token, uuid)
    }

    private class ConnectionChangedException : IOException("Sync server connection changed")

    private fun <T> updateFromServer(expected: Connection, action: () -> T): T = synchronized(connectionLock) {
        if (connection() != expected) throw ConnectionChangedException()
        synchronized(remoteDbLock, action)
    }

    fun activeConnection(): Pair<String, String>? = activeConnectionDetails()?.let { it.baseUrl to it.token }

    fun activeConnectionDetails(): ActiveConnection? = synchronized(connectionLock) {
        if (!isActive()) return@synchronized null
        connection()?.let { ActiveConnection(baseUrl(it.address), it.token, it.uuid) }
    }

    fun unlockServer() = synchronized(connectionLock) {
        prefs.edit()
            .remove(PREF_SERVER_IP)
            .remove(PREF_SERVER_ID)
            .remove(PREF_DEVICE_ROLES)
            .remove(PREF_DEVICE_UUID)
            .remove(PREF_DEVICE_TOKEN)
            .remove(PREF_DEVICE_ACTIVE)
            .remove(PREF_DEVICE_NAME)
            .remove(PREF_LAST_PUSHED_LOG_ID)
            .remove(PREF_NEXT_AUTO_PUSH_AT_MS)
            .remove(PREF_LOCAL_IN_CAL)
            .remove(PREF_LOCAL_IN_STATS)
            .remove(PREF_LEGACY_BACKOFF_UNTIL_MS)
            .apply()
        clearRemoteData()
        AppRulesStore.clearConnectionState(context)
        NotesStore.clearConnectionState(context)
    }

    /** Remote logs and cursors belong to one server; drop them when switching servers. */
    private fun clearRemoteData() {
        synchronized(remoteDbLock) { dbHelper.clearRemoteDevicesAndLogs() }
    }

    private fun saveConnection(address: String, info: ServerInfo?) {
        synchronized(connectionLock) {
            val oldAddress = getServerIp()?.let(::baseUrl)
            val oldId = prefs.getString(PREF_SERVER_ID, null)
            val sameServer = if (oldId != null && info?.id != null) oldId == info.id else oldAddress == address
            if (!sameServer) {
                clearRemoteData()
                AppRulesStore.clearConnectionState(context)
                NotesStore.clearConnectionState(context)
                prefs.edit().remove(PREF_LEGACY_BACKOFF_UNTIL_MS).apply()
            }
            prefs.edit().apply {
                if (!sameServer) {
                    remove(PREF_DEVICE_UUID)
                    remove(PREF_DEVICE_TOKEN)
                    remove(PREF_DEVICE_ACTIVE)
                    remove(PREF_DEVICE_NAME)
                    remove(PREF_LAST_PUSHED_LOG_ID)
                    remove(PREF_NEXT_AUTO_PUSH_AT_MS)
                }
                putString(PREF_SERVER_IP, address)
                putString(PREF_SERVER_ID, info?.id)
                putBoolean(PREF_DEVICE_ROLES, info?.deviceRoles == true)
            }.apply()
        }
    }

    fun resetNextAutoPush(inSeconds: Int = AUTO_PUSH_INTERVAL_SECONDS) {
        if (!isConfigured()) return
        prefs.edit()
            .putLong(PREF_NEXT_AUTO_PUSH_AT_MS, System.currentTimeMillis() + inSeconds * 1000L)
            .apply()
    }

    fun secondsUntilNextAutoPush(): Long? {
        if (!isConfigured()) return null
        val nextPushAt = prefs.getLong(PREF_NEXT_AUTO_PUSH_AT_MS, 0L)
        if (nextPushAt <= 0L) return null
        return max(0L, (nextPushAt - System.currentTimeMillis() + 999L) / 1000L)
    }

    fun checkServer(ip: String, onComplete: (Result<String>) -> Unit) {
        val url = normalizeServerAddress(ip)
        if (url == null) {
            onComplete(Result.failure(IOException("Enter an HTTP or HTTPS server address, optionally with a port")))
            return
        }
        val normalized = url.toString().trimEnd('/')
        val request = Request.Builder().url("$normalized/v1/check").build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onComplete(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()?.trim()?.replace("\"", "")
                val ok = response.isSuccessful
                response.close()
                if (ok && body == EXPECTED_CHECK_RESPONSE) {
                    onComplete(fetchInfoAndSaveServer(normalized))
                } else {
                    onComplete(Result.failure(IOException("Invalid response from server: $body")))
                }
            }
        })
    }

    private fun checkServerBlocking(ip: String): Result<String> {
        val url = normalizeServerAddress(ip)
            ?: return Result.failure(IOException("Enter an HTTP or HTTPS server address, optionally with a port"))
        val normalized = url.toString().trimEnd('/')
        return try {
            val request = Request.Builder().url("$normalized/v1/check").build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string()?.trim()?.replace("\"", "")
                if (response.isSuccessful && body == EXPECTED_CHECK_RESPONSE) {
                    fetchInfoAndSaveServer(normalized)
                } else {
                    Result.failure(IOException("Invalid response from server: $body"))
                }
            }
        } catch (e: IOException) {
            Result.failure(e)
        }
    }

    private fun fetchInfoAndSaveServer(normalized: String): Result<String> = runCatching {
        val infoRequest = Request.Builder().url("$normalized/v1/info").build()
        val info = client.newCall(infoRequest).execute().use { result ->
            when {
                result.code == 404 -> null
                result.isSuccessful -> gson.fromJson(result.body?.string(), ServerInfo::class.java)
                else -> throw IOException("Could not identify sync server: HTTP ${result.code}")
            }
        }
        saveConnection(normalized, info)
        normalized
    }

    fun defaultDeviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    fun register(deviceName: String = defaultDeviceName(), role: String = deviceRole(), onComplete: (Boolean, String) -> Unit) {
        val ip = getServerIp() ?: return onComplete(false, "No server configured")
        val readOnly = isReadOnly()
        val serverRole = if (readOnly) {
            if (prefs.getBoolean(PREF_DEVICE_ROLES, false)) CONSUMER else LOGGER
        } else {
            if (role != LOGGER && role != CONSUMER) return onComplete(false, "Choose a logger or consumer device")
            if (role == CONSUMER && !prefs.getBoolean(PREF_DEVICE_ROLES, false)) {
                return onComplete(false, "Reconnect to an updated sync server to use a consumer device")
            }
            role
        }
        if (isRegistered()) return onComplete(false, "This device is already registered")
        val url = baseUrl(ip) + "/v1/register"
        val name = deviceName.trim().ifBlank { defaultDeviceName() }
        val body = gson.toJson(RegisterPayload(name, serverRole)).toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(url)
            .post(body)
            .tag(ReadOnlySyncGuard.AllowRegisterTag::class.java, ReadOnlySyncGuard.AllowRegisterTag)
            .build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onComplete(false, "Register failed: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                if (!response.isSuccessful) {
                    response.close()
                    onComplete(false, "Register error: ${response.code}")
                    return
                }
                val responseBody = response.body?.string() ?: ""
                response.close()
                val result = runCatching { gson.fromJson(responseBody, RegisterResponse::class.java) }.getOrNull()
                if (result == null || result.uuid.isNullOrBlank() || result.token.isNullOrBlank() ||
                    (result.role ?: LOGGER) != serverRole) {
                    onComplete(false, "The server did not assign the requested device role")
                    return
                }
                synchronized(connectionLock) {
                    if (getServerIp() != ip || isRegistered()) {
                        onComplete(false, "The server connection changed. Register again.")
                        return
                    }
                    prefs.edit()
                        .putString(PREF_DEVICE_ROLE, if (readOnly) CONSUMER else serverRole)
                        .putString(PREF_DEVICE_UUID, result.uuid)
                        .putString(PREF_DEVICE_TOKEN, result.token)
                        .putBoolean(PREF_DEVICE_ACTIVE, result.is_active)
                        .putString(PREF_DEVICE_NAME, name)
                        .putLong(PREF_LAST_PUSHED_LOG_ID, 0L)
                        .apply()
                }
                if (result.is_active && readOnly) {
                    pullReadOnlySnapshotBestEffort()
                }
                onComplete(
                    true,
                    when {
                        result.is_active && readOnly -> "Registered read-only and active"
                        result.is_active -> "Registered and active"
                        else -> "Registered; waiting for admin approval"
                    }
                )
            }
        })
    }

    fun connectWithToken(rawInput: String, onComplete: (Boolean, String) -> Unit) {
        if (!isReadOnly()) return onComplete(false, "Token sign-in is only available in read-only mode")
        val cred = try {
            ReadOnlySyncGuard.parseCredential(rawInput)
        } catch (e: IllegalArgumentException) {
            return onComplete(false, e.message ?: "Invalid token")
        }
        Thread {
            var serverAddress = getServerIp()?.let(::baseUrl)
            if (serverAddress == null) {
                val candidate = cred.serverBaseUrl
                if (candidate.isNullOrBlank()) {
                    onComplete(false, "Connect to a server first, or paste a credential JSON with base_url")
                    return@Thread
                }
                serverAddress = checkServerBlocking(candidate).getOrElse { error ->
                    onComplete(false, error.message ?: "Could not connect to server")
                    return@Thread
                }
            }
            val status = try {
                client.newCall(statusRequest(serverAddress, cred.token)).execute().use { response ->
                    when {
                        response.code == 401 -> {
                            onComplete(false, "Invalid token")
                            return@Thread
                        }
                        !response.isSuccessful -> {
                            onComplete(false, "Token check error: ${response.code}")
                            return@Thread
                        }
                        else -> {
                            val responseBody = response.body?.string() ?: ""
                            runCatching { gson.fromJson(responseBody, StatusResponse::class.java) }.getOrNull()
                        }
                    }
                }
            } catch (e: IOException) {
                onComplete(false, "Token check failed: ${e.message}")
                return@Thread
            }
            if (status == null || status.uuid.isBlank()) {
                onComplete(false, "Invalid status response")
                return@Thread
            }
            if (cred.uuid != null && cred.uuid != status.uuid) {
                onComplete(false, "Credential UUID does not match token")
                return@Thread
            }
            synchronized(connectionLock) {
                val currentAddress = getServerIp()?.let(::baseUrl)
                if (currentAddress != serverAddress) {
                    onComplete(false, "The server connection changed. Try again.")
                    return@Thread
                }
                prefs.edit()
                    .putString(PREF_DEVICE_UUID, status.uuid)
                    .putString(PREF_DEVICE_TOKEN, cred.token)
                    .putBoolean(PREF_DEVICE_ACTIVE, status.is_active)
                    .putString(PREF_DEVICE_NAME, status.name.ifBlank { defaultDeviceName() })
                    .putString(PREF_DEVICE_ROLE, CONSUMER)
                    .putLong(PREF_LAST_PUSHED_LOG_ID, 0L)
                    .putLong(PREF_LEGACY_BACKOFF_UNTIL_MS, 0L)
                    .apply()
            }
            if (status.is_active) {
                pullReadOnlySnapshotBestEffort()
            }
            onComplete(
                true,
                if (status.is_active) "Connected read-only as ${status.name}" else "Connected; waiting for admin approval"
            )
        }.start()
    }

    private fun pullReadOnlySnapshotBestEffort() {
        val current = connection() ?: return
        if (!isActive()) return
        runCatching { syncDevicesFromServerOutcome(current) }
        runCatching { ManualTimerStore.pullFromServer(context, client, baseUrl(current.address), current.token, current.uuid) }
        runCatching { NotesStore.sync(context, client, baseUrl(current.address), current.token, readOnly = true, deviceUuid = current.uuid) }
        runCatching { AppRulesStore.sync(context, dbHelper, client, baseUrl(current.address), current.token, readOnly = true, deviceUuid = current.uuid) }
    }

    fun checkActivation(onComplete: (Boolean, String) -> Unit) {
        val (ip, token) = connection() ?: return onComplete(false, "Not registered")
        val request = statusRequest(ip, token)
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onComplete(false, "Status check failed: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                var activeStatus: StatusResponse? = null
                var errorMessage: String? = null
                var invalid = false
                response.use {
                    when {
                        response.isSuccessful -> {
                            val status = parseAndSaveStatus(response)
                            if (status == null) {
                                errorMessage = "Invalid status response"
                            } else {
                                activeStatus = status
                            }
                        }
                        response.code == 401 -> {
                            clearRegistration()
                            errorMessage = "Device registration was removed. Register again."
                            invalid = true
                        }
                        else -> errorMessage = "Status check error: ${response.code}"
                    }
                }
                if (invalid || errorMessage != null) {
                    onComplete(false, errorMessage!!)
                    return
                }
                val status = activeStatus!!
                if (status.is_active && isReadOnly()) {
                    pullReadOnlySnapshotBestEffort()
                }
                onComplete(
                    status.is_active,
                    if (status.is_active) "Device is active" else "Waiting for admin approval"
                )
            }
        })
    }

    fun localDeviceFilterUuid(): String? {
        val uuid = getDeviceUuid() ?: return null
        if (isReadOnly() && dbHelper.getRemoteDevices().any { it.uuid == uuid }) {
            return null
        }
        return uuid
    }

    fun getLocalDeviceName(): String =
        prefs.getString(PREF_DEVICE_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultDeviceName()

    fun isLocalInCal(): Boolean = prefs.getBoolean(PREF_LOCAL_IN_CAL, true)

    fun isLocalInStats(): Boolean = prefs.getBoolean(PREF_LOCAL_IN_STATS, true)

    fun updateDeviceVisibility(uuid: String, inCal: Boolean?, inStats: Boolean?) {
        val localUuid = localDeviceFilterUuid()
        if (uuid == RemoteLogSync.LOCAL_DEVICE_KEY || (localUuid != null && uuid == localUuid)) {
            val edit = prefs.edit()
            if (inCal != null) edit.putBoolean(PREF_LOCAL_IN_CAL, inCal)
            if (inStats != null) edit.putBoolean(PREF_LOCAL_IN_STATS, inStats)
            edit.apply()
        } else {
            dbHelper.updateRemoteDeviceVisibility(uuid, inCal, inStats)
        }
    }

    fun getLocalDevicesSnapshot(): List<ManagedDevice> = getDevicesBlocking(refreshFromServer = false)

    fun getDevicesBlocking(refreshFromServer: Boolean = true): List<ManagedDevice> {
        val serverUuids: Set<String>? = if (refreshFromServer && isActive()) {
            val current = connection()
            if (current != null) {
                when (val outcome = syncDevicesFromServerOutcome(current)) {
                    is DeviceSyncOutcome.Ok -> outcome.byUuid.keys
                    is DeviceSyncOutcome.AuthFailed -> throw IOException(outcome.message)
                    is DeviceSyncOutcome.TransientFailed -> null
                }
            } else {
                null
            }
        } else {
            null
        }

        val localDevice = ManagedDevice(
            uuid = localDeviceFilterUuid() ?: RemoteLogSync.LOCAL_DEVICE_KEY,
            name = getLocalDeviceName(),
            isLocal = true,
            isTracking = false,
            lastSyncId = prefs.getLong(PREF_LAST_PUSHED_LOG_ID, 0L),
            inCal = isLocalInCal(),
            inStats = isLocalInStats(),
            availableOnServer = true,
            hasLocalLogs = true,
            role = deviceRole()
        )
        val remoteDevices = dbHelper.getRemoteDevices().map { row ->
            ManagedDevice(
                uuid = row.uuid,
                name = row.name,
                isLocal = false,
                isTracking = row.isTracking,
                lastSyncId = row.lastSyncId,
                inCal = row.inCal,
                inStats = row.inStats,
                availableOnServer = serverUuids?.contains(row.uuid) ?: true,
                hasLocalLogs = row.hasLocalLogs,
                role = row.role
            )
        }
        return listOf(localDevice) + remoteDevices
    }

    private sealed class DeviceSyncOutcome {
        data class Ok(val byUuid: Map<String, ServerDevice>) : DeviceSyncOutcome()
        data class AuthFailed(val message: String) : DeviceSyncOutcome()
        data class TransientFailed(val message: String) : DeviceSyncOutcome()
    }

    private fun authorizedRequest(url: String, token: String, deviceUuid: String?): Request.Builder {
        val builder = Request.Builder().url(url).header("Authorization", "Bearer $token")
        if (!deviceUuid.isNullOrBlank()) builder.header("X-Device-UUID", deviceUuid)
        return builder
    }

    private fun syncDevicesFromServerOutcome(expected: Connection): DeviceSyncOutcome {
        val request = authorizedRequest(baseUrl(expected.address) + "/v1/devices", expected.token, expected.uuid)
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> {
                        val body = response.body?.string() ?: "[]"
                        val list = gson.fromJson(body, Array<ServerDevice>::class.java)?.toList() ?: emptyList()
                        val serverUuids = list.map { it.uuid }.toSet()
                        updateFromServer(expected) {
                            if (isActive() && expected.uuid !in serverUuids) {
                                clearRegistration()
                                DeviceSyncOutcome.AuthFailed("Device registration was removed. Register again.")
                            } else {
                                val excludeUuid = if (isReadOnly() && list.any { it.uuid == expected.uuid && it.isLogger() }) {
                                    null
                                } else {
                                    expected.uuid
                                }
                                dbHelper.upsertRemoteDevicesFromServer(list, excludeUuid)
                                DeviceSyncOutcome.Ok(list.associateBy { it.uuid })
                            }
                        }
                    }
                    response.code == 401 || response.code == 403 -> updateFromServer(expected) {
                        DeviceSyncOutcome.AuthFailed(syncErrorMessage(response.code, "Device list"))
                    }
                    else ->
                        DeviceSyncOutcome.TransientFailed(syncErrorMessage(response.code, "Device list"))
                }
            }
        } catch (e: ConnectionChangedException) {
            DeviceSyncOutcome.AuthFailed(e.message.orEmpty())
        } catch (e: IOException) {
            DeviceSyncOutcome.TransientFailed("Device list failed: ${e.message}")
        } catch (e: Exception) {
            DeviceSyncOutcome.TransientFailed("Device list error: ${e.message}")
        }
    }

    fun subscribeDeviceBlocking(uuid: String, name: String?): Result<Int> = synchronized(downloadLock) {
        if (!isActive()) return@synchronized Result.failure(IOException("Device is waiting for admin approval"))
        if (uuid.isBlank() || uuid == RemoteLogSync.LOCAL_DEVICE_KEY || (!isReadOnly() && uuid == getDeviceUuid())) {
            return@synchronized Result.failure(IOException("Cannot subscribe to this device"))
        }
        val expected = connection() ?: return@synchronized Result.failure(IOException("Not registered"))
        val source = when (val outcome = syncDevicesFromServerOutcome(expected)) {
            is DeviceSyncOutcome.Ok -> outcome.byUuid[uuid]
            is DeviceSyncOutcome.AuthFailed -> return@synchronized Result.failure(IOException(outcome.message))
            is DeviceSyncOutcome.TransientFailed -> return@synchronized Result.failure(IOException(outcome.message))
        }
        if (source == null || !source.isLogger()) {
            return@synchronized Result.failure(IOException("Only active logger devices can be subscribed to"))
        }
        val isNewSubscription = try {
            updateFromServer(expected) {
                val existing = dbHelper.getRemoteDevices().find { it.uuid == uuid }
                dbHelper.setRemoteDeviceTracking(uuid, name, true)
                existing?.isTracking != true && existing?.hasLocalLogs != true
            }
        } catch (e: ConnectionChangedException) {
            return@synchronized Result.failure(e)
        }
        when (val result = downloadDeviceLogsBlocking(uuid, expected)) {
            is DownloadResult.Success -> Result.success(result.count)
            is DownloadResult.Failed -> {
                if (isNewSubscription) {
                    // Drop any partial batches committed before the failure.
                    try {
                        updateFromServer(expected) { dbHelper.unsubscribeRemoteDevice(uuid) }
                    } catch (_: ConnectionChangedException) {
                        // Switching servers already cleared the previous subscription.
                    }
                }
                Result.failure(IOException(result.message))
            }
        }
    }

    fun subscribeAllLoggersBlocking(): Result<Pair<Int, Int>> {
        if (!isActive()) return Result.failure(IOException("Device is waiting for admin approval"))
        val current = connection() ?: return Result.failure(IOException("Not registered"))
        val serverDevices = when (val outcome = syncDevicesFromServerOutcome(current)) {
            is DeviceSyncOutcome.Ok -> outcome.byUuid
            is DeviceSyncOutcome.AuthFailed -> return Result.failure(IOException(outcome.message))
            is DeviceSyncOutcome.TransientFailed -> return Result.failure(IOException(outcome.message))
        }
        val candidates = dbHelper.getRemoteDevices().filter { row ->
            row.role == LOGGER && !row.isTracking && serverDevices[row.uuid]?.isLogger() == true
        }
        var subscribed = 0
        var downloaded = 0
        for (device in candidates) {
            val result = subscribeDeviceBlocking(device.uuid, device.name)
            if (result.isFailure) {
                return Result.failure(result.exceptionOrNull() ?: IOException("Could not subscribe to ${device.name}"))
            }
            subscribed++
            downloaded += result.getOrDefault(0)
        }
        return Result.success(subscribed to downloaded)
    }

    fun unsubscribeDeviceBlocking(uuid: String) {
        synchronized(remoteDbLock) {
            dbHelper.unsubscribeRemoteDevice(uuid)
        }
    }

    sealed class DownloadResult {
        data class Success(val count: Int) : DownloadResult()
        data class Failed(val message: String, val retry: Boolean) : DownloadResult()
    }

    fun downloadDeviceLogsBlocking(deviceUuid: String? = null): DownloadResult =
        downloadDeviceLogsBlocking(deviceUuid, null)

    private fun downloadDeviceLogsBlocking(deviceUuid: String?, expected: Connection?): DownloadResult {
        val span = PerfLog.span("sync.download").note("device", deviceUuid ?: "all")
        val result = try {
            PerfLog.withCurrent(span) { downloadDeviceLogsUntimed(deviceUuid, expected) }
        } catch (error: Exception) {
            span.note("error", error.message).done("error")
            throw error
        }
        when (result) {
            is DownloadResult.Success -> span.note("rows", result.count).done()
            is DownloadResult.Failed -> span.note("error", result.message).done("error")
        }
        return result
    }

    private fun downloadDeviceLogsUntimed(deviceUuid: String?, expected: Connection?): DownloadResult = synchronized(downloadLock) {
        PerfLog.stage("lock")
        val current = connection()
        if (expected != null && expected != current) {
            return@synchronized DownloadResult.Failed("Sync server connection changed", retry = false)
        }
        if (!isActive()) return@synchronized DownloadResult.Success(0)
        if (current == null) return@synchronized DownloadResult.Failed("Not registered", retry = false)
        val (ip, token) = current

        if (deviceUuid == null && dbHelper.getTrackedRemoteDevices(null).isEmpty()) {
            return@synchronized DownloadResult.Success(0)
        }

        val serverByUuid = when (val outcome = syncDevicesFromServerOutcome(current)) {
            is DeviceSyncOutcome.Ok -> outcome.byUuid
            is DeviceSyncOutcome.AuthFailed -> return@synchronized DownloadResult.Failed(outcome.message, retry = false)
            is DeviceSyncOutcome.TransientFailed -> emptyMap()
        }
        PerfLog.stage("device_list")

        val devices = dbHelper.getTrackedRemoteDevices(deviceUuid)
        if (devices.isEmpty()) return@synchronized DownloadResult.Success(0)
        PerfLog.note("devices", devices.size)

        val payload = devices.map { DeviceLogsRequest(it.uuid, it.name, it.lastSyncId, true) }
        val request = authorizedRequest(baseUrl(ip) + "/v1/devices/", token, current.uuid)
            .post(gson.toJson(payload).toRequestBody("application/json".toMediaType()))
            .build()

        return@synchronized try {
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> {
                        PerfLog.stage("response")
                        val body = response.body ?: return@synchronized DownloadResult.Success(0)
                        val allowed = devices.map { it.uuid }.toSet()
                        val cursors = devices.associate { it.uuid to it.lastSyncId }
                        val (count, maxIds) = JsonReader(body.charStream()).use { reader ->
                            RemoteLogSync.parseBackendLogStream(reader, gson, allowed, cursors) { batch ->
                                updateFromServer(current) {
                                    val stillTracked = batch.filter { dbHelper.isRemoteDeviceTracked(it.deviceUuid) }
                                    if (stillTracked.isNotEmpty()) {
                                        dbHelper.insertRemoteLogsBatch(stillTracked)
                                    }
                                }
                            }
                        }
                        PerfLog.stage("parse_insert")
                        updateFromServer(current) {
                            for ((uuid, maxId) in maxIds) {
                                if (dbHelper.isRemoteDeviceTracked(uuid)) {
                                    dbHelper.advanceRemoteDeviceSyncId(uuid, maxId)
                                }
                            }
                        }
                        DownloadResult.Success(count)
                    }
                    response.code == 405 -> downloadLegacyDeviceLogs(current, devices, serverByUuid)
                    response.code == 401 || response.code == 403 -> updateFromServer(current) {
                        DownloadResult.Failed(syncErrorMessage(response.code, "Download"), retry = false)
                    }
                    else -> {
                        val retry = response.code >= 500 || response.code == 408 || response.code == 429
                        DownloadResult.Failed(syncErrorMessage(response.code, "Download"), retry)
                    }
                }
            }
        } catch (e: ConnectionChangedException) {
            DownloadResult.Failed(e.message.orEmpty(), retry = false)
        } catch (e: IOException) {
            DownloadResult.Failed("Download failed: ${e.message}", retry = true)
        } catch (e: Exception) {
            DownloadResult.Failed("Download error: ${e.message}", retry = true)
        }
    }

    private fun downloadLegacyDeviceLogs(
        expected: Connection,
        devices: List<RemoteDeviceRow>,
        serverByUuid: Map<String, ServerDevice>
    ): DownloadResult {
        var total = 0
        var backedOff = RemoteLogSync.legacyFetchBackedOff(
            prefs.getLong(PREF_LEGACY_BACKOFF_UNTIL_MS, 0L), System.currentTimeMillis()
        )
        var updateRequired = false
        for (device in devices) {
            if (RemoteLogSync.shouldSkipLegacyDeviceFetch(device.lastSyncId, serverByUuid[device.uuid]?.last_sync_id)) {
                continue
            }
            if (backedOff && device.lastSyncId > 0L) {
                updateRequired = true
                continue
            }
            val request = authorizedRequest(
                baseUrl(expected.address) + "/v1/devices/${device.uuid}?after=${device.lastSyncId}",
                expected.token,
                expected.uuid
            ).get().build()
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 404 -> {
                        updateFromServer(expected) {
                            dbHelper.setRemoteDeviceTracking(device.uuid, null, false)
                        }
                    }
                    response.code == 401 || response.code == 403 -> return updateFromServer(expected) {
                        DownloadResult.Failed(syncErrorMessage(response.code, "Download"), retry = false)
                    }
                    !response.isSuccessful -> {
                        val retry = response.code >= 500 || response.code == 408 || response.code == 429
                        return DownloadResult.Failed(syncErrorMessage(response.code, "Download"), retry)
                    }
                    else -> {
                        val body = response.body ?: return@use
                        val allowed = setOf(device.uuid)
                        val cursors = mapOf(device.uuid to device.lastSyncId)
                        val (count, maxIds) = try {
                            JsonReader(body.charStream()).use { reader ->
                                RemoteLogSync.parseBackendLogStream(
                                    reader, gson, allowed, cursors, abortWhenCursorIgnored = true
                                ) { batch ->
                                    updateFromServer(expected) {
                                        val stillTracked = batch.filter { dbHelper.isRemoteDeviceTracked(it.deviceUuid) }
                                        if (stillTracked.isNotEmpty()) {
                                            dbHelper.insertRemoteLogsBatch(stillTracked)
                                        }
                                    }
                                }
                            }
                        } catch (_: RemoteLogSync.CursorIgnoredException) {
                            // Old server ignores ?after= and sends its full history; stop and do not retry soon.
                            updateFromServer(expected) {
                                prefs.edit().putLong(
                                    PREF_LEGACY_BACKOFF_UNTIL_MS,
                                    System.currentTimeMillis() + RemoteLogSync.LEGACY_FULL_DOWNLOAD_BACKOFF_MS
                                ).apply()
                            }
                            backedOff = true
                            updateRequired = true
                            return@use
                        }
                        updateFromServer(expected) {
                            maxIds[device.uuid]?.let { maxId ->
                                if (dbHelper.isRemoteDeviceTracked(device.uuid)) {
                                    dbHelper.advanceRemoteDeviceSyncId(device.uuid, maxId)
                                }
                            }
                        }
                        total += count
                    }
                }
            }
        }
        return if (updateRequired) {
            DownloadResult.Failed("Update the sync server to keep downloaded device logs up to date.", retry = false)
        } else {
            DownloadResult.Success(total)
        }
    }

    fun fetchActiveDevices(onComplete: (Result<List<ServerDevice>>) -> Unit) {
        val (ip, token, uuid) = connection() ?: return onComplete(Result.failure(IOException("Not registered")))
        val request = authorizedRequest(baseUrl(ip) + "/v1/devices", token, uuid).get().build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call,e: IOException) = onComplete(Result.failure(e))
            override fun onResponse(call: Call,response: Response) {
                val body=response.body?.string() ?: ""; val code=response.code; response.close()
                if(!response.isSuccessful) onComplete(Result.failure(IOException("Device list error: $code")))
                else onComplete(runCatching { gson.fromJson(body,Array<ServerDevice>::class.java).filter { it.isLogger() } })
            }
        })
    }

    fun uploadAllLogs(onComplete: (Boolean, String) -> Unit) {
        if (isReadOnly()) return onComplete(false, "Uploads are disabled in read-only mode")
        Thread {
            UsageLogImporter(context).importNow()
            postAllLogs(reupload = false, onComplete)
        }.start()
    }

    fun reuploadAllLogs(onComplete: (Boolean, String) -> Unit) {
        if (isReadOnly()) return onComplete(false, "Uploads are disabled in read-only mode")
        if (!isRegistered()) {
            onComplete(false, "Not registered")
            return
        }
        prefs.edit().putLong(PREF_LAST_PUSHED_LOG_ID, 0L).apply()
        Thread {
            UsageLogImporter(context).importNow()
            postAllLogs(reupload = true, onComplete)
        }.start()
    }

    private fun postAllLogs(reupload: Boolean, onComplete: (Boolean, String) -> Unit) {
        if (isReadOnly()) return onComplete(false, "Uploads are disabled in read-only mode")
        if (isConsumer(context)) return onComplete(false, "Consumer devices cannot upload activity")
        val (ip, token, deviceUuid) = connection() ?: return onComplete(false, "Not registered")

        var uploaded = 0
        val failure: String? = synchronized(uploadLock) {
            val logs = RunningLogs.finished { dbHelper.getAllLogs() }
            if (logs.isEmpty()) return@synchronized null
            val request = jsonPost(ip, "/v1/upload_all_logs", UploadPayload(token, logs.map { mapLog(it, deviceUuid) }))
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@synchronized syncErrorMessage(response.code, "Upload")
                }
            } catch (e: IOException) {
                return@synchronized "Upload failed: ${e.message}"
            }
            setActive(true)
            advanceLastPushedLogId(logs.maxOf { it.id })
            resetNextAutoPush()
            uploaded = logs.size
            null
        }
        if (failure != null) return onComplete(false, failure)
        if (uploaded == 0) return finishNotesSync(ip, token, deviceUuid, "Notes synced", onComplete)
        finishNotesSync(ip, token, deviceUuid, "${if (reupload) "Re-uploaded" else "Uploaded"} $uploaded logs", onComplete)
    }

    fun sync(onComplete: (Boolean, String) -> Unit) {
        Thread {
            val span = PerfLog.span("sync.run")
            try {
                PerfLog.withCurrent(span) {
                    if (!isReadOnly()) UsageLogImporter(context).importNow()
                    PerfLog.stage("import")
                    syncImported { ok, message ->
                        span.note("message", message.take(200)).done(if (ok) "ok" else "error")
                        PerfLog.flush(force = true)
                        onComplete(ok, message)
                    }
                }
            } catch (error: Exception) {
                span.note("error", error.message).done("error")
                throw error
            }
        }.start()
    }

    private fun syncImported(onComplete: (Boolean, String) -> Unit) {
        if (!isConfigured()) return onComplete(false, "Not configured")
        val (ip, token, deviceUuid) = connection() ?: return onComplete(false, "Not configured")
        val readOnly = isReadOnly()

        val uploadResult = uploadChanges(ip, token, deviceUuid)
        PerfLog.stage("upload")
        if (uploadResult is UploadResult.Failed) {
            return onComplete(false, uploadResult.message)
        }
        val pulledManualEntries = try {
            ManualTimerStore.sync(context, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
        } catch (e: Exception) {
            return onComplete(false, "Manual timer sync failed: ${e.message}")
        }
        PerfLog.stage("manual")
        try {
            NotesStore.sync(context, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
        } catch (e: Exception) {
            return onComplete(false, "Notes sync failed: ${e.message}")
        }
        PerfLog.stage("notes")
        val pulledRules = try {
            AppRulesStore.sync(context, dbHelper, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
        } catch (e: Exception) {
            return onComplete(false, "App rules sync failed: ${e.message}")
        }
        PerfLog.stage("rules")

        val downloaded = when (val downloadResult = downloadDeviceLogsBlocking(null).also { PerfLog.stage("download") }) {
            is DownloadResult.Success -> downloadResult.count
            is DownloadResult.Failed -> {
                resetNextAutoPush()
                return onComplete(false, downloadResult.message)
            }
        }
        resetNextAutoPush()
        val summary = if (readOnly) {
            ReadOnlySyncGuard.formatReadOnlySyncSummary(downloaded, pulledManualEntries, pulledRules)
        } else {
            val pushed = (uploadResult as? UploadResult.Sent)?.logs ?: 0
            val deleted = (uploadResult as? UploadResult.Sent)?.deleted ?: 0
            RemoteLogSync.formatSyncSummary(pushed, deleted, downloaded)
        }
        onComplete(true, summary)
    }

    private sealed class UploadResult {
        object NothingToSend : UploadResult()
        data class Sent(val logs: Int, val deleted: Int) : UploadResult()
        data class Failed(val message: String, val retry: Boolean) : UploadResult()
    }

    /** True when a sync would send finished logs or deletions to the server. Reads the database only. */
    fun hasChangesToUpload(): Boolean =
        !isReadOnly() && !isConsumer(context) && isConfigured() && (finishedLogsToUpload().isNotEmpty() || dbHelper.getDeletedLogIds().isNotEmpty())

    private fun finishedLogsToUpload(): List<LogEntry> =
        RunningLogs.finished { dbHelper.getLogsAfter(prefs.getLong(PREF_LAST_PUSHED_LOG_ID, 0L)) }

    /** Uploads finished logs and deletions. Blocks on the network. */
    private fun uploadChanges(ip: String, token: String, deviceUuid: String): UploadResult = synchronized(uploadLock) {
        if (isReadOnly() || isConsumer(context)) return@synchronized UploadResult.NothingToSend
        val logs = finishedLogsToUpload()
        val deletedIds = dbHelper.getDeletedLogIds()
        if (logs.isEmpty() && deletedIds.isEmpty()) return@synchronized UploadResult.NothingToSend

        val request = jsonPost(ip, "/v1/sync", SyncPayload(token, logs.map { mapLog(it, deviceUuid) }, deletedIds))
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val retry = response.code >= 500 || response.code == 408 || response.code == 429
                    return@synchronized UploadResult.Failed(syncErrorMessage(response.code, "Sync"), retry)
                }
            }
        } catch (e: IOException) {
            return@synchronized UploadResult.Failed("Sync failed: ${e.message}", true)
        }
        setActive(true)
        if (logs.isNotEmpty()) advanceLastPushedLogId(logs.maxOf { it.id })
        if (deletedIds.isNotEmpty()) dbHelper.clearDeletedLogs(deletedIds)
        resetNextAutoPush()
        UploadResult.Sent(logs.size, deletedIds.size)
    }

    private fun jsonPost(ip: String, path: String, payload: Any): Request = Request.Builder()
        .url(baseUrl(ip) + path)
        .post(gson.toJson(payload).toRequestBody("application/json".toMediaType()))
        .build()

    private fun finishNotesSync(ip: String, token: String, deviceUuid: String, message: String, onComplete: (Boolean, String) -> Unit) {
        val readOnly = isReadOnly()
        try { ManualTimerStore.sync(context, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid) }
        catch (e: Exception) { return onComplete(false, "Manual timer sync failed: ${e.message}") }
        try {
            NotesStore.sync(context, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
        } catch (e: Exception) {
            return onComplete(false, "Notes sync failed: ${e.message}")
        }
        try {
            AppRulesStore.sync(context, dbHelper, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
            resetNextAutoPush()
            onComplete(true, message)
        } catch (e: Exception) {
            onComplete(false, "App rules sync failed: ${e.message}")
        }
    }

    fun pushLogs(onComplete: (Boolean, String) -> Unit) = sync(onComplete)

    data class BlockingSyncResult(
        val successful: Boolean,
        val message: String,
        val shouldRetry: Boolean = false
    )

    fun hasLocalChanges(): Boolean =
        isReadOnly() && (
            NotesStore.hasLocalChanges(context) ||
                ManualTimerStore.hasLocalChanges(context) ||
                AppRulesStore.hasLocalChanges(context) ||
                dbHelper.getDeletedLogIds().isNotEmpty()
            )

    fun resetLocalChangesBlocking(): BlockingSyncResult {
        if (!isReadOnly()) return BlockingSyncResult(false, "Reset is only available in read-only mode")
        if (!isConfigured()) return BlockingSyncResult(false, "Not configured")
        if (!isActive()) return BlockingSyncResult(false, "Device is waiting for admin approval")
        NotesStore.resetLocal(context)
        ManualTimerStore.resetLocal(context)
        AppRulesStore.resetLocal(context, dbHelper)
        synchronized(remoteDbLock) {
            dbHelper.clearAllDeletedLogs()
            dbHelper.resetTrackedRemoteLogsForRedownload()
        }
        prefs.edit().remove(PREF_LEGACY_BACKOFF_UNTIL_MS).commit()
        val result = syncBlocking()
        return if (result.successful) {
            BlockingSyncResult(true, "Reloaded fresh data from server (read-only)")
        } else {
            result
        }
    }

    fun syncBlocking(): BlockingSyncResult {
        val span = PerfLog.span("sync.blocking")
        val result = try {
            PerfLog.withCurrent(span) { syncBlockingUntimed() }
        } catch (error: Exception) {
            span.note("error", error.message).done("error")
            throw error
        }
        span.note("message", result.message.take(200)).done(if (result.successful) "ok" else "error")
        PerfLog.flush()
        return result
    }

    private fun syncBlockingUntimed(): BlockingSyncResult {
        if (!isConfigured()) return BlockingSyncResult(false, "Not configured")
        val (ip, token, deviceUuid) = connection() ?: return BlockingSyncResult(false, "Not configured")
        val readOnly = isReadOnly()
        val statusResult = checkActivationBlocking(ip, token)
        PerfLog.stage("status")
        if (!statusResult.successful || !isActive()) return statusResult
        val pulledManualEntries = try {
            ManualTimerStore.sync(context, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
        } catch (e: Exception) {
            return BlockingSyncResult(false, "Manual timer sync failed: ${e.message}", shouldRetry = true)
        }
        PerfLog.stage("manual")
        try {
            NotesStore.sync(context, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
        } catch (e: Exception) {
            return BlockingSyncResult(false, "Notes sync failed: ${e.message}", shouldRetry = true)
        }
        PerfLog.stage("notes")
        val pulledRules = try {
            AppRulesStore.sync(context, dbHelper, client, baseUrl(ip), token, readOnly = readOnly, deviceUuid = deviceUuid)
        } catch (e: Exception) {
            return BlockingSyncResult(false, "App rules sync failed: ${e.message}", shouldRetry = true)
        }
        PerfLog.stage("rules")
        val uploadResult = uploadChanges(ip, token, deviceUuid)
        PerfLog.stage("upload")
        if (uploadResult is UploadResult.Failed) {
            return BlockingSyncResult(false, uploadResult.message, uploadResult.retry)
        }
        val downloadResult = downloadDeviceLogsBlocking(null)
        PerfLog.stage("download")
        if (downloadResult is DownloadResult.Failed) {
            return BlockingSyncResult(false, downloadResult.message, downloadResult.retry)
        }
        val downloaded = (downloadResult as DownloadResult.Success).count
        val hasSent = uploadResult is UploadResult.Sent || downloaded > 0 || pulledManualEntries > 0 || pulledRules
        return BlockingSyncResult(true, if (hasSent) "Synced" else "Nothing to sync")
    }

    private fun checkActivationBlocking(ip: String, token: String): BlockingSyncResult {
        return try {
            client.newCall(statusRequest(ip, token)).execute().use { response ->
                when {
                    response.isSuccessful -> {
                        val status = parseAndSaveStatus(response)
                            ?: return BlockingSyncResult(false, "Invalid status response", true)
                        if (status.is_active) {
                            BlockingSyncResult(true, "Device is active")
                        } else {
                            BlockingSyncResult(false, "Waiting for admin approval")
                        }
                    }
                    response.code == 401 -> {
                        clearRegistration()
                        BlockingSyncResult(false, "Device registration was removed. Register again.")
                    }
                    else -> BlockingSyncResult(
                        false,
                        "Status check error: ${response.code}",
                        response.code >= 500 || response.code == 408 || response.code == 429
                    )
                }
            }
        } catch (e: IOException) {
            BlockingSyncResult(false, "Status check failed: ${e.message}", true)
        }
    }

    private fun statusRequest(ip: String, token: String): Request {
        val body = gson.toJson(StatusPayload(token))
            .toRequestBody("application/json".toMediaType())
        return Request.Builder()
            .url(baseUrl(ip) + "/v1/status")
            .post(body)
            .build()
    }

    private fun parseAndSaveStatus(response: Response): StatusResponse? {
        val responseBody = response.body?.string() ?: return null
        val status = runCatching {
            gson.fromJson(responseBody, StatusResponse::class.java)
        }.getOrNull() ?: return null
        if (status.uuid.isBlank()) return null
        val edit = prefs.edit()
            .putString(PREF_DEVICE_UUID, status.uuid)
            .putBoolean(PREF_DEVICE_ACTIVE, status.is_active)
        if (status.name.isNotBlank()) edit.putString(PREF_DEVICE_NAME, status.name)
        edit.apply()
        return status
    }

    private fun syncErrorMessage(code: Int, operation: String): String {
        return when (code) {
            401 -> {
                clearRegistration()
                "Device registration was removed. Register again."
            }
            403 -> {
                setActive(false)
                "Waiting for admin approval"
            }
            else -> "$operation error: $code"
        }
    }

    private fun clearRegistration() {
        prefs.edit()
            .remove(PREF_DEVICE_UUID)
            .remove(PREF_DEVICE_TOKEN)
            .remove(PREF_DEVICE_ACTIVE)
            .remove(PREF_DEVICE_NAME)
            .remove(PREF_LAST_PUSHED_LOG_ID)
            .remove(PREF_NEXT_AUTO_PUSH_AT_MS)
            .apply()
    }

    private fun setActive(active: Boolean) {
        prefs.edit().putBoolean(PREF_DEVICE_ACTIVE, active).apply()
    }

    private fun advanceLastPushedLogId(uploadedId: Long) {
        val current = prefs.getLong(PREF_LAST_PUSHED_LOG_ID, 0L)
        if (uploadedId > current) {
            prefs.edit().putLong(PREF_LAST_PUSHED_LOG_ID, uploadedId).apply()
        }
    }

    private fun getDeviceToken(): String? = prefs.getString(PREF_DEVICE_TOKEN, null)

    private fun mapLog(entry: LogEntry, deviceUuid: String) = BackendLog(
        id = entry.id,
        device_uuid = deviceUuid,
        app = entry.appLabel ?: entry.packageName,
        timestamp = entry.startTimestamp / 1000,
        duration = entry.duration
    )

    private fun baseUrl(address: String): String =
        requireNotNull(normalizeServerAddress(address)) { "Invalid saved sync server address" }.toString().trimEnd('/')

    private data class ServerInfo(
        val id: String?,
        @SerializedName("device_roles") val deviceRoles: Boolean,
        @SerializedName("full_sync") val fullSync: Boolean = false
    )
    data class RegisterPayload(val name: String, val role: String)
    data class ServerDevice(
        val uuid: String,
        val name: String,
        @SerializedName("last_sync_id") val last_sync_id: Long? = null,
        @SerializedName("last_log_received_at") val last_log_received_at: Long? = null,
        @SerializedName("is_active") val is_active: Boolean? = null,
        val role: String? = null
    ) {
        fun isLogger(): Boolean = (role ?: LOGGER) == LOGGER
    }

    data class DeviceLogsRequest(
        val uuid: String,
        val name: String,
        @SerializedName("last_sync_id") val last_sync_id: Long,
        @SerializedName("is_active") val is_active: Boolean = true
    )

    data class ManagedDevice(
        val uuid: String,
        val name: String,
        val isLocal: Boolean,
        val isTracking: Boolean,
        val lastSyncId: Long,
        val inCal: Boolean,
        val inStats: Boolean,
        val availableOnServer: Boolean,
        val hasLocalLogs: Boolean,
        val role: String = LOGGER
    )

    data class RegisterResponse(
        val uuid: String,
        val token: String,
        val is_active: Boolean,
        val role: String? = null
    )

    data class StatusPayload(val token: String)

    data class StatusResponse(
        val uuid: String,
        val name: String,
        val is_active: Boolean
    )

    data class BackendLog(
        val id: Long,
        @SerializedName("device_uuid") val device_uuid: String?,
        val app: String?,
        val timestamp: Long,
        val duration: Long
    )

    data class UploadPayload(val token: String, val logs: List<BackendLog>)

    data class SyncPayload(
        val token: String,
        val logs: List<BackendLog>,
        @SerializedName("deleted_log_ids") val deleted_log_ids: List<Long>
    )

    companion object {
        const val LOGGER = "logger"
        const val CONSUMER = "consumer"
        private const val PREF_DEVICE_ROLE = "sync_device_role"

        fun isConsumer(context: Context): Boolean =
            context.getSharedPreferences("TimeTrackerPrefs", Context.MODE_PRIVATE)
                .getString(PREF_DEVICE_ROLE, LOGGER) == CONSUMER

        fun isReadOnly(context: Context): Boolean =
            BuildConfig.DEBUG && context.getSharedPreferences("TimeTrackerPrefs", Context.MODE_PRIVATE)
                .getBoolean(PREF_SYNC_READ_ONLY, true)

        fun setReadOnly(context: Context, readOnly: Boolean) {
            if (BuildConfig.DEBUG) {
                context.getSharedPreferences("TimeTrackerPrefs", Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_SYNC_READ_ONLY, readOnly)
                    .commit()
            }
        }

        internal fun normalizeServerAddress(raw: String): HttpUrl? {
            val address = raw.trim()
            if (address.isEmpty() || address.contains('\\') || address.contains('@')) return null
            val hasScheme = address.contains("://")
            val url = (if (hasScheme) address else "http://$address").toHttpUrlOrNull() ?: return null
            if (url.encodedPath != "/" || url.query != null || url.fragment != null) return null
            val authority = address.trimEnd('/')
            val bareHost = !hasScheme && (if (authority.startsWith("[")) authority.endsWith("]") else !authority.contains(':'))
            return if (bareHost) url.newBuilder().port(8765).build() else url
        }
        const val AUTO_PUSH_INTERVAL_SECONDS = 60
        const val EXPECTED_CHECK_RESPONSE = "Time Tracker Backend v1"
        private const val PREF_SERVER_IP = "server_ip"
        private const val PREF_SERVER_ID = "sync_server_id"
        private const val PREF_UNREGISTERED_SERVER_CLEARED = "unregistered_server_cleared_v1"
        private const val PREF_DEVICE_ROLES = "sync_device_roles"
        private const val PREF_SYNC_READ_ONLY = "sync_read_only"
        private val connectionLock = Any()
        private const val PREF_DEVICE_UUID = "device_uuid"
        private const val PREF_DEVICE_TOKEN = "device_token"
        private const val PREF_DEVICE_ACTIVE = "device_active"
        private const val PREF_DEVICE_NAME = "device_name"
        private const val PREF_LAST_PUSHED_LOG_ID = "last_pushed_log_id"
        private const val PREF_NEXT_AUTO_PUSH_AT_MS = "next_auto_push_at_ms"
        private const val PREF_LEGACY_BACKOFF_UNTIL_MS = "legacy_full_download_backoff_until_ms"
        private const val PREF_LOCAL_IN_CAL = "local_in_cal"
        private const val PREF_LOCAL_IN_STATS = "local_in_stats"
        /** One upload at a time, so two syncs never send the same logs or race on the cursor. */
        private val uploadLock = Any()
        /** One remote log download at a time. */
        private val downloadLock = Any()
        /** Protects remote log writes against concurrent unsubscriptions. */
        private val remoteDbLock = Any()
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                // The server's disk can stall for about two minutes; waiting
                // it out beats failing and resending the whole sync.
                .readTimeout(180, TimeUnit.SECONDS)
                .writeTimeout(180, TimeUnit.SECONDS)
                .build()
        }
    }
}
