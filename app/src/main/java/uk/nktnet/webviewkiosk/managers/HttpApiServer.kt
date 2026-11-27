package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandJsonParser
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.utils.getStatus
import uk.nktnet.webviewkiosk.utils.webview.TempUrlRules

/**
 * Minimal loopback HTTP control plane.
 *
 * Runs inside the app process and is bound to 127.0.0.1 only, so it is not reachable
 * from other devices. When a token is configured it must be sent as the
 * `X-Api-Token` header (or the `token` query parameter).
 */
object HttpApiServer {
    private const val TAG = "HttpApiServer"
    private const val MAX_HEADER_BYTES = 8 * 1024
    private const val MAX_BODY_BYTES = 512 * 1024
    private const val SOCKET_TIMEOUT_MILLIS = 10_000
    private const val CONFIG_PREFS = "http_api"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PORT = "port"
    private const val KEY_TOKEN = "token"
    private const val DEFAULT_PORT = 8099

    private var scope: CoroutineScope? = null
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun startIfEnabled(context: Context) {
        val app = context.applicationContext
        if (!isEnabled(app)) {
            return
        }
        start(app, configuredPort(app))
    }

    fun isEnabled(context: Context): Boolean =
        configPrefs(context).getBoolean(KEY_ENABLED, true)

    fun configure(context: Context, enabled: Boolean?, port: Int?, token: String?) {
        configPrefs(context)
            .edit()
            .apply {
                if (enabled != null) {
                    putBoolean(KEY_ENABLED, enabled)
                }
                if (port != null) {
                    putInt(KEY_PORT, port.coerceIn(1024, 65535))
                }
                if (token != null) {
                    putString(KEY_TOKEN, token)
                }
            }
            .apply()
    }

    private fun configPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(
            CONFIG_PREFS,
            Context.MODE_PRIVATE,
        )

    private fun configuredPort(context: Context): Int =
        configPrefs(context).getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)

    private fun configuredToken(context: Context): String =
        configPrefs(context).getString(KEY_TOKEN, "") ?: ""

    @Synchronized
    fun start(context: Context, port: Int) {
        if (isRunning) {
            return
        }
        val app = context.applicationContext
        try {
            val socket = ServerSocket(port, 16, InetAddress.getLoopbackAddress())
            val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = serverScope
            server = socket
            acceptJob = serverScope.launch { acceptLoop(app, socket) }
            isRunning = true
            Log.i(TAG, "listening on 127.0.0.1:$port")
        } catch (e: Exception) {
            Log.e(TAG, "failed to start on port $port", e)
        }
    }

    @Synchronized
    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        try {
            server?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close failed: ${e.message}")
        }
        server = null
        scope = null
        isRunning = false
    }

    private suspend fun acceptLoop(context: Context, socket: ServerSocket) {
        while (scope?.isActive == true) {
            val client =
                try {
                    socket.accept()
                } catch (e: Exception) {
                    Log.w(TAG, "accept stopped: ${e.message}")
                    break
                }
            scope?.launch { serve(context, client) }
        }
    }

    private fun serve(context: Context, client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = SOCKET_TIMEOUT_MILLIS
                val input = BufferedInputStream(socket.getInputStream())
                val request = readRequest(input) ?: return
                val response = route(context, request)
                writeResponse(socket.getOutputStream(), response)
            } catch (e: Exception) {
                Log.w(TAG, "connection error: ${e.message}")
            }
        }
    }

    private data class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class Response(val status: Int, val body: JSONObject)

    private fun readRequest(input: InputStream): Request? {
        val headerBlock = readHeaderBlock(input) ?: return null
        val lines = headerBlock.split("\r\n")
        if (lines.isEmpty()) {
            return null
        }
        val requestLine = lines[0].split(" ")
        if (requestLine.size < 2) {
            return null
        }
        val method = requestLine[0].uppercase(Locale.US)
        val target = requestLine[1]
        val headers = mutableMapOf<String, String>()
        for (index in 1 until lines.size) {
            val line = lines[index]
            if (line.isEmpty()) {
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                continue
            }
            val name = line.substring(0, colon).trim().lowercase(Locale.US)
            headers[name] = line.substring(colon + 1).trim()
        }
        val questionMark = target.indexOf('?')
        val path =
            if (questionMark >= 0) {
                target.substring(0, questionMark)
            } else {
                target
            }
        val query =
            if (questionMark >= 0) {
                parseQuery(target.substring(questionMark + 1))
            } else {
                emptyMap()
            }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body =
            if (contentLength > 0 && contentLength <= MAX_BODY_BYTES) {
                val buffer = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val count = input.read(buffer, read, contentLength - read)
                    if (count < 0) {
                        break
                    }
                    read += count
                }
                String(buffer, 0, read, Charsets.UTF_8)
            } else {
                ""
            }
        return Request(method, path, query, headers, body)
    }

    private fun readHeaderBlock(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var state = 0
        while (buffer.size() < MAX_HEADER_BYTES) {
            val byte = input.read()
            if (byte < 0) {
                return null
            }
            buffer.write(byte)
            state =
                when {
                    byte == '\r'.code && (state == 0 || state == 2) -> state + 1
                    byte == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
            if (state == 4) {
                return buffer.toString("ISO-8859-1")
            }
        }
        return null
    }

    private fun parseQuery(raw: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (pair in raw.split("&")) {
            if (pair.isEmpty()) {
                continue
            }
            val equals = pair.indexOf('=')
            val key =
                if (equals >= 0) {
                    pair.substring(0, equals)
                } else {
                    pair
                }
            val value =
                if (equals >= 0) {
                    pair.substring(equals + 1)
                } else {
                    ""
                }
            result[decode(key)] = decode(value)
        }
        return result
    }

    private fun decode(value: String): String =
        try {
            URLDecoder.decode(value, "UTF-8")
        } catch (e: Exception) {
            value
        }

    private fun writeResponse(output: OutputStream, response: Response) {
        val payload = response.body.toString().toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ${response.status} ${reason(response.status)}")
            append("\r\n")
            append("Content-Type: application/json; charset=utf-8")
            append("\r\n")
            append("Content-Length: ${payload.size}")
            append("\r\n")
            append("Cache-Control: no-store")
            append("\r\n")
            append("Connection: close")
            append("\r\n\r\n")
        }
            .toByteArray(Charsets.ISO_8859_1)
        output.write(header)
        output.write(payload)
        output.flush()
    }

    private fun reason(status: Int): String =
        when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            500 -> "Internal Server Error"
            else -> "OK"
        }

    private fun route(context: Context, request: Request): Response =
        try {
            if (!isAuthorized(context, request)) {
                return Response(401, failure("unauthorized"))
            }
            dispatch(context, request)
        } catch (e: Exception) {
            Log.e(TAG, "request failed", e)
            Response(500, failure(e.message ?: "internal error"))
        }

    private fun isAuthorized(context: Context, request: Request): Boolean {
        val token = configuredToken(context).trim()
        if (token.isEmpty()) {
            return true
        }
        val header = request.headers["x-api-token"]
        val query = request.query["token"]
        return header == token || query == token
    }

    private fun dispatch(context: Context, request: Request): Response {
        val path = request.path.trimEnd('/')
        val method = request.method
        return when {
            path == "/api/v1/ping" && method == "GET" -> Response(200, ping())
            path == "/api/v1/status" && method == "GET" ->
                Response(200, status(context))
            path == "/api/v1/rules" && method == "GET" ->
                Response(200, rules(context))
            path == "/api/v1/rules" && (method == "PUT" || method == "POST") ->
                updateRules(context, request)
            path == "/api/v1/temp" && method == "GET" ->
                Response(200, ok().put("temp", TempUrlRules.snapshot()))
            path == "/api/v1/temp" && method == "POST" -> addTempRule(request)
            path == "/api/v1/temp" && method == "DELETE" -> clearTempRules()
            path == "/api/v1/schedule" && method == "GET" ->
                Response(200, ok().put("windows", AccessSchedule.snapshot()))
            path == "/api/v1/schedule" && (method == "PUT" || method == "POST") ->
                updateSchedule(request)
            path == "/api/v1/command" && method == "POST" ->
                runCommand(context, request)
            else -> Response(404, failure("unknown endpoint: $method $path"))
        }
    }

    private fun ok(): JSONObject = JSONObject().put("ok", true)

    private fun failure(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)

    private fun ping(): JSONObject =
        ok()
            .put("app", "webview-kiosk")
            .put("version", BuildConfig.VERSION_NAME)
            .put("uptime", System.currentTimeMillis())

    private fun status(context: Context): JSONObject {
        val snapshot = getStatus(context)
        val settings = UserSettings(context)
        val status =
            JSONObject()
                .put("currentUrl", snapshot.currentUrl)
                .put("isLocked", snapshot.isLocked)
                .put("lockStateType", snapshot.lockStateType.name)
                .put("batteryPercentage", snapshot.batteryPercentage)
                .put(
                    "mediaVolumePercentage",
                    snapshot.mediaVolumePercentage,
                )
                .put("lastInteractionTime", snapshot.lastInteractionTime)
        return ok()
            .put("status", status)
            .put("homeUrl", settings.homeUrl)
            .put("rules", rules(context).optJSONObject("rules"))
            .put("temp", TempUrlRules.snapshot())
            .put("schedule", AccessSchedule.snapshot())
            .put("scheduleActive", AccessSchedule.isWithinNow())
    }

    private fun rules(context: Context): JSONObject {
        val settings = UserSettings(context)
        val rules =
            JSONObject()
                .put("whitelist", settings.websiteWhitelist)
                .put("blacklist", settings.websiteBlacklist)
        return ok().put("rules", rules)
    }

    private fun updateRules(context: Context, request: Request): Response {
        val body =
            parseBody(request) ?: return Response(400, failure("invalid json"))
        val settings = UserSettings(context)
        val whitelist =
            joinPatterns(body.opt("whitelist")) ?: settings.websiteWhitelist
        val blacklist =
            joinPatterns(body.opt("blacklist")) ?: settings.websiteBlacklist
        settings.websiteWhitelist = whitelist
        settings.websiteBlacklist = blacklist
        return Response(200, rules(context))
    }

    private fun addTempRule(request: Request): Response {
        val body =
            parseBody(request) ?: return Response(400, failure("invalid json"))
        val kind = body.optString("kind", "allow").lowercase(Locale.US)
        val patterns = toStringList(body.opt("patterns"))
        if (patterns.isEmpty()) {
            return Response(400, failure("patterns is empty"))
        }
        val ttlSeconds = body.optLong("ttlSeconds", 600L).coerceIn(1L, 86_400L)
        val ttlMillis = ttlSeconds * 1000L
        when (kind) {
            "allow" -> TempUrlRules.addAllow(patterns, ttlMillis)
            "deny" -> TempUrlRules.addDeny(patterns, ttlMillis)
            else -> return Response(400, failure("kind must be allow or deny"))
        }
        return Response(200, ok().put("temp", TempUrlRules.snapshot()))
    }

    private fun clearTempRules(): Response {
        TempUrlRules.clear()
        return Response(200, ok().put("temp", TempUrlRules.snapshot()))
    }

    private fun updateSchedule(request: Request): Response {
        val body =
            parseBody(request) ?: return Response(400, failure("invalid json"))
        val array = body.optJSONArray("windows")
        if (array == null) {
            return Response(400, failure("windows is required"))
        }
        val windows = mutableListOf<Pair<Int, Int>>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val start = AccessSchedule.parseMinutes(item.optString("start"))
            val end = AccessSchedule.parseMinutes(item.optString("end"))
            if (start == null || end == null) {
                return Response(400, failure("invalid window at index $index"))
            }
            windows.add(start to end)
        }
        AccessSchedule.setWindows(windows)
        return Response(200, ok().put("windows", AccessSchedule.snapshot()))
    }

    private fun runCommand(context: Context, request: Request): Response {
        if (request.body.isBlank()) {
            return Response(400, failure("empty body"))
        }
        val command =
            try {
                InboundCommandJsonParser.decodeFromString<InboundCommandMessage>(
                    request.body
                )
            } catch (e: Exception) {
                return Response(400, failure("invalid command: ${e.message}"))
            }
        RemoteMessageManager.emitCommand(
            command,
            RemoteMessageManager.RemoteMessage.Source.HTTP,
            context,
        )
        return Response(200, ok().put("command", command.toString()))
    }

    private fun parseBody(request: Request): JSONObject? =
        try {
            if (request.body.isBlank()) {
                JSONObject()
            } else {
                JSONObject(request.body)
            }
        } catch (e: Exception) {
            null
        }

    private fun joinPatterns(value: Any?): String? =
        when (value) {
            null,
            JSONObject.NULL -> null
            is String -> value
            else -> toStringList(value).joinToString("\n")
        }

    private fun toStringList(value: Any?): List<String> =
        when (value) {
            is JSONArray -> {
                (0 until value.length()).mapNotNull { index ->
                    value.optString(index).takeIf { it.isNotBlank() }
                }
            }
            is String -> value.split("\n").filter { it.isNotBlank() }
            else -> emptyList()
        }
}
