package dev.zedlink.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.UUID
import java.io.ByteArrayOutputStream
import okhttp3.*

class GatewayException(message: String, val code: String? = null) : IOException(message)

/** `zed.restart` refused because Agent turns are running (`TURNS_RUNNING`). */
class TurnsRunningException(val generating: Int) :
    IOException("Agent turns are running ($generating). Restarting Zed would interrupt them.")

/** The address answered with a different gateway; no credential was sent. */
class ChangedIdentityException : IOException("Gateway identity changed. Pair this address again.")

object GatewayErrors {
    private val unsupportedCodes = setOf("UNSUPPORTED_CAPABILITY", "UNKNOWN_METHOD", "METHOD_NOT_FOUND", "UNSUPPORTED_METHOD", "HTTP 403")

    /**
     * The address could not be reached at all (connect, timeout, TLS, DNS, no route), as opposed to an
     * answer from a gateway. Only these switch between a profile's two configured addresses.
     */
    fun isTransport(error: Throwable): Boolean = when (error) {
        is GatewayException, is ChangedIdentityException, is TurnsRunningException -> false
        is kotlinx.coroutines.CancellationException -> false
        is javax.net.ssl.SSLException, is java.net.UnknownHostException, is java.net.SocketTimeoutException,
        is java.net.ConnectException, is java.net.NoRouteToHostException, is java.net.SocketException -> true
        else -> false
    }

    /** A gateway that predates a gateway-local method answers HTTP 403 `UNSUPPORTED_CAPABILITY`. */
    fun isUnsupported(error: Throwable): Boolean = (error as? GatewayException)?.code in unsupportedCodes

    /** The thread exists but Zed has not loaded it; `thread.open` recovers it. */
    fun isThreadNotLoaded(error: Throwable) = (error as? GatewayException)?.code in setOf("THREAD_NOT_LOADED", "THREAD_NOT_EXPOSED")

    /** The project is known but not open in Zed (a closed SSH project); `workspace.open` opens it. */
    fun isProjectNotOpen(error: Throwable) = (error as? GatewayException)?.code == "PROJECT_NOT_OPEN"
}

/**
 * Which configured address of each profile is in use, shared by every `GatewayClient` of the
 * process. Listeners get real switches so the profile can store `lastWorkingEndpoint`.
 */
object EndpointSelection {
    private val active = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile var onChange: ((profileId: String, endpoint: String) -> Unit)? = null

    fun active(profile: ConnectionProfile): String =
        active[profile.id]?.takeIf { value -> profile.endpoints.any { it.trimEnd('/') == value } } ?: profile.preferredEndpoint.trimEnd('/')

    fun record(endpoint: String, profile: ConnectionProfile) {
        val previous = active.put(profile.id, endpoint)
        if (previous != endpoint) onChange?.invoke(profile.id, endpoint)
    }

    internal fun reset() = active.clear()
}

class GatewayClient(val profile: ConnectionProfile, private val token: String?, val targetId: String? = null) {
    /** The address requests go to now (see `EndpointSelection`). */
    val activeEndpoint: String get() = EndpointSelection.active(profile).trimEnd('/')

    /** Copy bound to another Zed target of the same gateway. */
    fun withTarget(target: String?) = GatewayClient(profile, token, target)

    /** The `gateway_id` at one exact address (the connection editor's "Test" buttons). */
    suspend fun gatewayId(at: String): String = request(at.trimEnd('/'), "/v1/gateway").getString("gateway_id")

    /** The running gateway's release (`gateway-v8+<commit>`); null on gateways that do not say. */
    suspend fun gatewayBuild(): String? = request(activeEndpoint, "/v1/gateway").optString("build").takeIf(String::isNotBlank)

    /** The `gateway_id` at the active address, trying the other address only on a transport failure. */
    suspend fun gatewayId(): String {
        val first = activeEndpoint
        return try { gatewayId(first) } catch (error: Exception) {
            if (!GatewayErrors.isTransport(error)) throw error
            val other = profile.endpoints.map { it.trimEnd('/') }.firstOrNull { it != first } ?: throw error
            try { gatewayId(other) } catch (second: Exception) { if (GatewayErrors.isTransport(second)) throw error else throw second }
        }
    }

    /**
     * Checks HTTPS and `gateway_id == profile.gatewayId` at the active address. On a transport
     * failure (never on an HTTP answer or a different gateway) the other configured address is
     * checked the same way. The address that passed becomes the active one and is returned.
     */
    suspend fun verifyIdentity(): String {
        val first = activeEndpoint
        try {
            verifyIdentity(first)
            EndpointSelection.record(first, profile)
            return first
        } catch (error: Exception) {
            if (!GatewayErrors.isTransport(error)) throw error
            val other = profile.endpoints.map { it.trimEnd('/') }.firstOrNull { it != first } ?: throw error
            try { verifyIdentity(other) } catch (second: Exception) { if (GatewayErrors.isTransport(second)) throw error else throw second }
            EndpointSelection.record(other, profile)
            return other
        }
    }

    private suspend fun verifyIdentity(endpoint: String) {
        if (!gatewayId(endpoint).equals(profile.gatewayId, ignoreCase = true)) throw ChangedIdentityException()
    }

    suspend fun pair(code: String, deviceName: String): Pair<String, String> {
        val endpoint = verifyIdentity()
        val body = JSONObject().put("code", code).put("device_name", deviceName)
        val result = request(endpoint, "/v1/pair", body)
        if (!result.optString("gateway_id").equals(profile.gatewayId, ignoreCase = true)) throw GatewayException("Pairing identity did not match.")
        val nextToken = result.optString("token")
        if (!nextToken.matches(Regex("[0-9a-f]{64}"))) throw GatewayException("Gateway returned an invalid credential.")
        val deviceId = result.getString("device_id")
        Telemetry.rememberDevice(profile.gatewayId, deviceId)
        return deviceId to nextToken
    }

    /** Opens a one-time pairing window for another phone (gateway-v13+); returns id, 10-digit code, seconds. */
    suspend fun invitePhone(): Triple<String, String, Int> {
        val endpoint = verifyIdentity()
        val result = try {
            request(endpoint, "/v1/pair/invite", JSONObject(), authorized = true)
        } catch (error: GatewayException) {
            // Older gateways answer this path with an empty 404, which is not JSON.
            if (error.message == "Gateway returned an invalid response.") throw GatewayException("Этот gateway не умеет приглашать телефоны. Обновите gateway до v13 или новее.")
            throw error
        }
        val code = result.optString("code")
        if (!code.matches(Regex("[0-9]{10}"))) throw GatewayException("Gateway returned an invalid invite.")
        return Triple(result.getString("pairing_id"), code, result.optInt("expires_seconds", 300))
    }

    /** `waiting` (with seconds left), `paired` (with the new phone's name) or `closed`. */
    suspend fun inviteStatus(pairingId: String): Triple<String, String?, Int?> {
        val endpoint = verifyIdentity()
        val result = request(endpoint, "/v1/pair/invite/status?pairing_id=${java.net.URLEncoder.encode(pairingId, "UTF-8")}", authorized = true)
        return Triple(result.getString("status"), result.optString("device_name").takeIf { it.isNotBlank() },
            if (result.has("expires_seconds")) result.optInt("expires_seconds") else null)
    }

    suspend fun rpc(method: String, params: JSONObject = JSONObject(), requestId: String = UUID.randomUUID().toString()): JSONObject =
        try { rpcOnce(method, params, requestId) } catch (error: Exception) {
            ErrorLog.recordFailure("rpc $method", error, failurePlace(params.optString("thread_id").takeIf(String::isNotBlank)))
            throw error
        }

    /** Where a failure happened, for the error journal: gateway, address, Zed target and thread. */
    private fun failurePlace(threadId: String? = null): String = listOfNotNull(
        "gateway ${profile.name}", runCatching { URI(activeEndpoint).host }.getOrNull()?.let { "адрес $it" },
        targetId?.let { "target $it" }, threadId?.let { "thread $it" }).joinToString(" · ")

    private suspend fun rpcOnce(method: String, params: JSONObject, requestId: String): JSONObject {
        // Recheck before every authenticated call. A changed endpoint never receives the token.
        // The request itself is never retried on the other address: delivery stays unknown.
        val endpoint = verifyIdentity()
        val body = JSONObject()
            .put("version", 1)
            .put("request_id", requestId)
            .put("method", method)
            .put("params", params)
        if (method != "instance.list" && targetId != null) body.put("target_id", targetId)
        val envelope = request(endpoint, "/v1/rpc", body, authorized = true, rpcMethod = method, requestId = requestId)
        if (envelope.optInt("version") != 1 || envelope.optString("request_id") != requestId) {
            throw GatewayException("Gateway response did not match this request.")
        }
        envelope.optJSONObject("error")?.let { throwError(it) }
        return envelope.optJSONObject("result") ?: throw GatewayException("Gateway response was incomplete.")
    }

    fun eventStream(threadId: String, afterSequence: Int, onEvent: (JSONObject) -> Unit, onFailure: (Throwable) -> Unit): WebSocket {
        val credential = token ?: throw GatewayException("Pair this device first.")
        // The address the last identity check passed on (every caller made an RPC before).
        val base = URI(activeEndpoint)
        val target = targetId?.let { "&target_id=${java.net.URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        val url = "wss://${base.rawAuthority}/v1/events?thread_id=${java.net.URLEncoder.encode(threadId, "UTF-8")}&after_sequence=$afterSequence$target"
        // The trace covers the upgrade; the token header never reaches telemetry (only the URL does).
        val telemetry = Telemetry.call("GET", url, "/v1/events", null, null, null, profile.gatewayId, targetId, threadId)
        val request = Request.Builder().url(url).header("Sec-WebSocket-Protocol", "zedlink-v1, zedlink-token-$credential")
            .apply { telemetry.headers.forEach { (name, value) -> header(name, value) } }.build()
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        // Set when the app itself ends the stream (thread closed, reconnect): that is not a failure.
        val endedByApp = java.util.concurrent.atomic.AtomicBoolean(false)
        fun failed(error: Throwable) {
            if (!completed.compareAndSet(false, true)) return
            if (!endedByApp.get()) ErrorLog.recordFailure("live updates", error, failurePlace(threadId))
            onFailure(error)
        }
        val socket = socketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                telemetry.status = response.code
                telemetry.finish(null, "events")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val envelope = JSONObject(text)
                    envelope.optJSONObject("error")?.let { throw GatewayException(apiMessage(it.optString("code")), it.optString("code")) }
                    envelope.optJSONObject("result") ?: throw GatewayException("Gateway returned an invalid live update.")
                }.onSuccess(onEvent).onFailure { error ->
                    telemetry.log("message rejected: ${TelemetryFormat.errorCode(error)}", warning = true)
                    telemetry.report(error)
                    failed(error)
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // 1000/1001 are ordinary ends (resync, gateway restart); the app reconnects.
                val ordinary = code in setOf(1000, 1001) || endedByApp.get()
                telemetry.log("closed $code", warning = !ordinary)
                if (!ordinary) telemetry.report(GatewayException("Live connection closed ($code).", "WS $code"))
                failed(GatewayException("Live connection closed. Reconnecting."))
            }
            override fun onFailure(webSocket: WebSocket, throwable: Throwable, response: Response?) {
                response?.code?.let { telemetry.status = it }
                val cancelled = endedByApp.get()
                if (!telemetry.isFinished) telemetry.finish(throwable, "events", endedByApp = cancelled)
                else { telemetry.log("failed ${TelemetryFormat.errorCode(throwable)}", warning = !cancelled); if (!cancelled) telemetry.report(throwable) }
                failed(throwable)
            }
        })
        return object : WebSocket by socket {
            override fun cancel() { endedByApp.set(true); socket.cancel() }
            override fun close(code: Int, reason: String?): Boolean { endedByApp.set(true); return socket.close(code, reason) }
        }
    }

    /**
     * One gateway request with its telemetry (wiki/Telemetry.md): trace headers, an `http.client`
     * transaction, a request log, a breadcrumb and, on failure, an issue. [rpcMethod]/[requestId]
     * name `/v1/rpc` calls.
     */
    private suspend fun request(origin: String, path: String, body: JSONObject? = null, authorized: Boolean = false,
                                rpcMethod: String? = null, requestId: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val threadId = body?.optJSONObject("params")?.optString("thread_id")?.takeIf(String::isNotBlank)
        val telemetry = Telemetry.call(if (body == null) "GET" else "POST", origin + path, path, body, rpcMethod, requestId,
            profile.gatewayId, body?.optString("target_id")?.takeIf(String::isNotBlank) ?: targetId, threadId)
        try {
            send(origin, path, body, authorized, telemetry).also { result ->
                if (path == "/v1/gateway") Telemetry.gatewayInfo(result.optString("gateway_id"), result.optString("build"))
                telemetry.finish(null)
            }
        } catch (error: Throwable) {
            telemetry.finish(error)
            // `/v1/rpc` failures are recorded by `rpc` with the method name.
            if (path != "/v1/rpc" && error is Exception) ErrorLog.recordFailure("${if (body == null) "GET" else "POST"} ${path.substringBefore('?')}", error,
                "gateway ${profile.name} · адрес ${runCatching { URI(origin).host }.getOrNull() ?: origin}")
            throw error
        }
    }

    private fun send(origin: String, path: String, body: JSONObject?, authorized: Boolean, telemetry: TelemetryCall): JSONObject {
        ConnectionLinks.endpoint(origin)
        val url = URL(origin + path)
        if (url.protocol != "https") throw GatewayException("ZLink requires a trusted HTTPS address.")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 10_000
            readTimeout = 20_000
            requestMethod = if (body == null) "GET" else "POST"
            setRequestProperty("Accept", "application/json")
            telemetry.headers.forEach { (name, value) -> setRequestProperty(name, value) }
            if (body != null) setRequestProperty("Content-Type", "application/json")
            if (authorized) {
                val credential = token ?: throw GatewayException("Pair this device first.")
                setRequestProperty("Authorization", "Bearer $credential")
            }
            doOutput = body != null
        }
        var phase = "connect"
        var submissionStarted = false
        try {
            // Keep connect/write inside the cleanup boundary, including timeouts.
            connection.connect()
            if (body != null) {
                phase = "send"
                connection.outputStream.use {
                    submissionStarted = true
                    it.write(body.toString().toByteArray(Charsets.UTF_8))
                }
            }
            phase = "response"
            val status = connection.responseCode
            telemetry.status = status
            if (status in 300..399) throw GatewayException("Gateway redirects are not allowed.")
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (output.size() <= MaxResponseBytes) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: ByteArray(0)
            if (bytes.size > MaxResponseBytes) throw GatewayException("Gateway response was too large.")
            val objectValue = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }
                .getOrElse { throw GatewayException("Gateway returned an invalid response.") }
            telemetry.response = objectValue
            if (status !in 200..299) {
                // Gateway-level methods (zed.*) send `{"error":{"code":…}}`; older paths send a string.
                objectValue.optJSONObject("error")?.let { throwError(it) }
                val code = objectValue.optString("error").takeIf(String::isNotBlank) ?: "HTTP $status"
                throw GatewayException(apiMessage(code), code)
            }
            return objectValue
        } catch (error: java.net.SocketTimeoutException) {
            val operation = when (path) { "/v1/gateway" -> "discovery"; "/v1/pair" -> "pairing"; else -> "request" }
            throw GatewayTimeoutException(operation, phase, submissionStarted).apply { initCause(error) }
        } finally { connection.disconnect() }
    }

    companion object {
        /** Files and images over `project.file` arrive base64 in JSON (iOS allows 4 MiB too). */
        const val MaxResponseBytes = 4_194_304
        private val socketClient = OkHttpClient()

        private fun throwError(error: JSONObject): Nothing {
            val code = error.optString("code")
            if (code == "TURNS_RUNNING") throw TurnsRunningException(error.optInt("generating"))
            throw GatewayException(apiMessage(code), code)
        }

        fun profileFromPairingLink(text: String): Pair<ConnectionProfile, String?> = ConnectionLinks.parse(text)

        private fun apiMessage(code: String): String = when (code) {
            "UNAUTHENTICATED" -> "Device credential was revoked. Pair again."
            "THREAD_NOT_EXPOSED" -> "This thread is no longer exposed in desktop Zed."
            "INSTANCE_UNAVAILABLE" -> "Desktop Zed is unavailable."
            "RESYNC_REQUIRED" -> "Native event history changed; refreshing the conversation."
            "UNSUPPORTED_CAPABILITY" -> "This operation is unavailable in the current Zed build."
            "UNSUPPORTED_FILE" -> "This file is binary or is not UTF-8 text. Open it in desktop Zed."
            "FILE_UNAVAILABLE" -> "This file is missing or excluded from remote project access."
            "FILE_TOO_LARGE" -> "Files can be up to 25 MiB (FILE_TOO_LARGE)."
            "THREAD_NOT_LOADED" -> "Desktop Zed has not loaded this thread (THREAD_NOT_LOADED)."
            "HOST_UNAVAILABLE" -> "Zed could not connect to that host. Check desktop Zed for a password prompt or error."
            "INVALID_COMMAND" -> "Zed could not read that SSH command. Use the form ssh user@host -p 2222."
            "PROJECT_NOT_OPEN" -> "Проект не открыт в Zed (PROJECT_NOT_OPEN). Откройте его в Zed, чтобы работать с файлами."
            else -> code.ifBlank { "Gateway request failed." }
        }
    }
}
