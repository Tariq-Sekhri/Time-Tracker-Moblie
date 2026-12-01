package ca.sekhrit.timetracker

import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.Interceptor
import java.io.IOException

/**
 * Enforces read-only transport rules for mobile dev/test builds so local edits
 * never reach a real sync server. Pure Kotlin (no android.* dependencies).
 */
object ReadOnlySyncGuard {
    class WriteBlockedException(message: String) : IOException(message)

    /** Request tag set exclusively by [SyncManager.register]. */
    object AllowRegisterTag

    private data class CredentialJson(
        val token: String? = null,
        val uuid: String? = null,
        val base_url: String? = null
    )

    data class ParsedCredential(
        val token: String,
        val uuid: String?,
        val serverBaseUrl: String?
    )

    fun isAllowed(method: String, encodedPath: String, allowRegister: Boolean = false): Boolean {
        return when (method.uppercase()) {
            "GET", "HEAD" -> true
            "POST" -> encodedPath == "/v1/status" ||
                encodedPath == "/v1/devices/" ||
                encodedPath == "/v1/devices" ||
                (encodedPath == "/v1/register" && allowRegister)
            else -> false
        }
    }

    fun interceptor(isReadOnly: () -> Boolean): Interceptor = Interceptor { chain ->
        val request = chain.request()
        if (isReadOnly()) {
            val allowRegister = request.tag(AllowRegisterTag::class.java) != null
            val path = request.url.encodedPath
            if (!isAllowed(request.method, path, allowRegister)) {
                throw WriteBlockedException("Read-only mode blocked ${request.method} $path")
            }
        }
        chain.proceed(request)
    }

    fun parseCredential(raw: String): ParsedCredential {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Enter a device token or reader credential JSON" }
        if (trimmed.startsWith("{")) {
            val parsed = runCatching {
                val root = JsonParser.parseString(trimmed)
                require(root.isJsonObject) { "Invalid credential JSON" }
                Gson().fromJson(root, CredentialJson::class.java)
            }.getOrElse {
                throw IllegalArgumentException("Invalid credential JSON", it)
            }
            val token = parsed?.token?.trim().orEmpty()
            require(token.isNotEmpty() && token.none { it.isWhitespace() || it.isISOControl() }) {
                "Credential JSON is missing a valid token"
            }
            val uuid = parsed?.uuid?.trim()?.takeIf { it.isNotEmpty() }
            if (uuid != null) {
                require(uuid.none { it.isWhitespace() || it.isISOControl() }) {
                    "Credential JSON has an invalid device UUID"
                }
            }
            val baseUrl = parsed?.base_url?.trim()?.takeIf { it.isNotEmpty() }?.let(::stripApiVersionSuffix)
            return ParsedCredential(token = token, uuid = uuid, serverBaseUrl = baseUrl)
        }
        require(trimmed.none { it.isWhitespace() || it.isISOControl() }) {
            "Enter a valid token without spaces"
        }
        return ParsedCredential(token = trimmed, uuid = null, serverBaseUrl = null)
    }

    private fun stripApiVersionSuffix(rawUrl: String): String {
        val noTrailingSlash = rawUrl.trimEnd('/')
        val withoutV1 = if (noTrailingSlash.endsWith("/v1")) {
            noTrailingSlash.removeSuffix("/v1")
        } else {
            noTrailingSlash
        }
        return withoutV1.trimEnd('/')
    }

    fun formatReadOnlySyncSummary(
        downloadedLogs: Int,
        pulledManualEntries: Int,
        pulledRules: Boolean = false
    ): String {
        val parts = mutableListOf<String>()
        if (downloadedLogs > 0) {
            parts.add("$downloadedLogs ${if (downloadedLogs == 1) "log" else "logs"}")
        }
        if (pulledManualEntries > 0) {
            parts.add("$pulledManualEntries ${if (pulledManualEntries == 1) "manual entry" else "manual entries"}")
        }
        if (pulledRules) {
            parts.add("app rules")
        }
        if (parts.isEmpty()) return "Server data refreshed (read-only)"
        return "Pulled ${parts.joinToString(", ")} (read-only)"
    }
}
