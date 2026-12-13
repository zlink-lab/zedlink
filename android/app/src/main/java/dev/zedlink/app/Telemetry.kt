package dev.zedlink.app

import android.app.Application
import android.content.Context
import io.sentry.Breadcrumb
import io.sentry.IScopes
import io.sentry.ITransaction
import io.sentry.Sentry
import io.sentry.SentryAttribute
import io.sentry.SentryAttributes
import io.sentry.SentryLevel
import io.sentry.SentryLogLevel
import io.sentry.SpanId
import io.sentry.SpanStatus
import io.sentry.TracesSamplingDecision
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.android.core.SentryAndroid
import io.sentry.logger.SentryLogParameters
import io.sentry.protocol.SentryId
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Starts telemetry before any activity so crashes during startup are reported too. */
class ZLinkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Telemetry.start(this)
    }
}

/**
 * Pure helpers of the telemetry contract (wiki/Telemetry.md): trace headers, redaction, truncation,
 * log lines and notice templates. No Android or Sentry calls, so JVM unit tests cover them.
 */
object TelemetryFormat {
    const val Dsn = "https://55541245a1c340398dac7faf298cab5e@sen.m42.cx/2"
    const val PublicKey = "55541245a1c340398dac7faf298cab5e"
    const val MaxString = 4096
    const val MaxLogBody = 16 * 1024
    const val MaxBreadcrumbBody = 2 * 1024
    const val Redacted = "[redacted]"

    private val secretKeys = setOf("token", "secret", "password", "private_key", "vapid", "p256dh", "auth", "authorization")
    private val bearer = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+")
    private val socketToken = Regex("zedlink-token-[A-Za-z0-9._~+/=-]*")
    private val uuid = Regex("(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b")
    /** Hex runs of 8+ characters with at least one digit (gateway, device, turn ids). */
    private val hexId = Regex("(?i)\\b(?=[0-9a-f]*\\d)[0-9a-f]{8,}\\b")
    private val number = Regex("\\d+")

    fun release(versionName: String, versionCode: Int) = "zlink-android@$versionName+$versionCode"
    fun environment(debug: Boolean) = if (debug) "debug" else "production"

    /** A W3C/Sentry trace id: 32 lowercase hex characters, never all zeros. */
    fun newTraceId(): String = UUID.randomUUID().toString().replace("-", "")
    /** A span id: 16 lowercase hex characters. */
    fun newSpanId(): String = UUID.randomUUID().toString().replace("-", "").substring(0, 16)

    fun sentryTrace(traceId: String, spanId: String) = "$traceId-$spanId-1"

    /** Values are percent-encoded like the Sentry SDKs do (`@` and `+` in the release). */
    fun baggage(traceId: String, release: String, environment: String): String =
        listOf("sentry-trace_id" to traceId, "sentry-public_key" to PublicKey, "sentry-release" to release, "sentry-environment" to environment)
            .joinToString(",") { (key, value) -> key + "=" + java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20") }

    fun isSecretKey(key: String, extra: Set<String> = emptySet()): Boolean {
        val lower = key.lowercase()
        return lower in secretKeys || lower in extra || lower.endsWith("_token") || lower.endsWith("_secret") ||
            lower.endsWith("_password") || lower.endsWith("private_key")
    }

    /** Removes bearer tokens and WebSocket tokens from free text, then caps it at [MaxString]. */
    fun redactString(value: String, limit: Int = MaxString): String =
        truncate(value.replace(bearer, "Bearer $Redacted").replace(socketToken, "zedlink-token-$Redacted"), limit)

    fun truncate(value: String, limit: Int): String =
        if (value.length <= limit) value else value.substring(0, limit) + "…(+${value.length - limit} chars)"

    /** A redacted copy: secret fields become `[redacted]`, long strings are cut. [extra] adds keys (pairing `code`). */
    fun redact(value: Any?, extra: Set<String> = emptySet()): Any? = when (value) {
        is JSONObject -> JSONObject().also { copy ->
            value.keys().forEach { key ->
                copy.put(key, if (isSecretKey(key, extra) && value.opt(key) != JSONObject.NULL) Redacted else redact(value.opt(key), extra))
            }
        }
        is JSONArray -> JSONArray().also { copy -> for (index in 0 until value.length()) copy.put(redact(value.opt(index), extra)) }
        is String -> redactString(value)
        else -> value
    }

    /** The redacted body as text, capped at [limit] characters (16 KiB in logs, 2 KiB in breadcrumbs). */
    fun body(value: JSONObject?, limit: Int, extra: Set<String> = emptySet()): String? =
        value?.let { truncate(redact(it, extra).toString(), limit) }

    /** Pairing requests carry a one-time code in `code`; elsewhere `code` is an error code and stays. */
    fun extraSecretsFor(path: String): Set<String> = if (path.startsWith("/v1/pair")) setOf("code") else emptySet()

    /** The URL without credentials in the user part or secret query parameters. */
    fun redactUrl(url: String): String {
        val withoutUser = url.replace(Regex("^(\\w+://)[^/@]*@"), "$1")
        val queryStart = withoutUser.indexOf('?')
        if (queryStart < 0) return withoutUser
        val query = withoutUser.substring(queryStart + 1).split('&').joinToString("&") { part ->
            val key = part.substringBefore('=')
            if (isSecretKey(key, setOf("code"))) "$key=$Redacted" else part
        }
        return withoutUser.substring(0, queryStart + 1) + query
    }

    /** `rpc thread.send` for RPCs, `POST /v1/pair` otherwise (query removed). */
    fun transactionName(httpMethod: String, path: String, rpcMethod: String?): String =
        if (rpcMethod != null) "rpc $rpcMethod" else "$httpMethod ${path.substringBefore('?')}"

    /** One searchable line; always ends with `trace=<trace_id>`. */
    fun logLine(name: String, outcome: String, durationMs: Long, traceId: String): String =
        "$name $outcome ${durationMs} ms trace=$traceId"

    /** The code an error is grouped by: the gateway code, `TIMEOUT`, or the exception class. */
    /**
     * Answers the apps expect and handle: a method the agent or Zed build does not offer. They stay in
     * logs and breadcrumbs but do not become issues (ZED-A: one per controls load on Claude threads).
     */
    fun isExpectedCode(code: String): Boolean = code == "UNSUPPORTED_CAPABILITY"

    fun errorCode(error: Throwable): String = when (error) {
        is GatewayTimeoutException -> "TIMEOUT"
        is GatewayException -> error.code?.takeIf(String::isNotBlank) ?: error.message.orEmpty().ifBlank { "GatewayException" }
        is TurnsRunningException -> "TURNS_RUNNING"
        is ChangedIdentityException -> "IDENTITY_CHANGED"
        else -> error.javaClass.simpleName.ifBlank { "Exception" }
    }

    /** A notice with ids and numbers replaced, so the same message with other values is one issue. */
    fun noticeTemplate(text: String): String = text
        .replace(uuid, "<id>")
        .replace(hexId, "<id>")
        .replace(number, "<n>")
        .let { truncate(it, 200) }
}

/** Sentry SDK setup, settings and the per-request telemetry of `GatewayClient`. */
object Telemetry {
    private const val Preferences = "zlink-telemetry"
    val sessionId: String = UUID.randomUUID().toString()
    val release = TelemetryFormat.release(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    val environment = TelemetryFormat.environment(BuildConfig.DEBUG)

    @Volatile private var application: Context? = null
    /** The user's choice (Settings › «Диагностика»); on by default. */
    @Volatile var enabled: Boolean = false
        private set
    private val gatewayBuilds = ConcurrentHashMap<String, String>()
    private val deviceIds = ConcurrentHashMap<String, String>()
    @Volatile private var currentGateway: String? = null

    /** Sentry is running and the user allows it. Never true in JVM unit tests. */
    val active: Boolean get() = enabled && Sentry.isEnabled()

    fun start(context: Context) {
        val app = context.applicationContext
        application = app
        val preferences = app.getSharedPreferences(Preferences, 0)
        enabled = preferences.getBoolean("enabled", true)
        preferences.all.forEach { (key, value) -> if (key.startsWith("device.") && value is String) deviceIds[key.removePrefix("device.")] = value }
        if (enabled) initSdk(app)
    }

    fun setEnabled(context: Context, value: Boolean) {
        val app = context.applicationContext
        app.getSharedPreferences(Preferences, 0).edit().putBoolean("enabled", value).apply()
        enabled = value
        if (value) { if (!Sentry.isEnabled()) initSdk(app) } else runCatching { Sentry.close() }
    }

    private fun initSdk(context: Context) = runCatching {
        SentryAndroid.init(context) { options ->
            options.dsn = TelemetryFormat.Dsn
            options.release = release
            options.environment = environment
            options.isEnableAutoSessionTracking = false
            options.tracesSampleRate = 1.0
            options.logs.isEnabled = true
            options.isAttachStacktrace = true
            options.maxBreadcrumbs = 200
            options.isAnrEnabled = true
            // Our own `http.client` transactions are the traces; no automatic screen-load transactions.
            options.isEnableAutoActivityLifecycleTracing = false
            options.isEnableUserInteractionTracing = false
            options.setBeforeSend { event, _ -> if (enabled) event else null }
            options.setBeforeSendTransaction { event, _ -> if (enabled) event else null }
            options.setBeforeBreadcrumb { crumb, _ -> crumb.message = crumb.message?.let(TelemetryFormat::redactString); crumb }
        }
        Sentry.configureScope { scope ->
            scope.setTag("component", "android")
            scope.setTag("app.version", BuildConfig.VERSION_NAME)
            scope.setTag("app.build", BuildConfig.VERSION_CODE.toString())
            scope.setTag("ui.revision", BuildConfig.UI_REVISION)
            scope.setTag("session.id", sessionId)
        }
        currentGateway?.let(::applyGatewayTags)
    }

    /** `/v1/gateway` answered: remember the gateway's build for its tags. */
    fun gatewayInfo(gatewayId: String, build: String?) {
        if (gatewayId.isBlank() || build.isNullOrBlank()) return
        gatewayBuilds[gatewayId.lowercase()] = build
        if (currentGateway.equals(gatewayId, ignoreCase = true)) applyGatewayTags(gatewayId)
    }

    /** Pairing returned this phone's `device_id` for the gateway; kept across launches (it is not secret). */
    fun rememberDevice(gatewayId: String, deviceId: String) {
        if (gatewayId.isBlank() || deviceId.isBlank()) return
        deviceIds[gatewayId.lowercase()] = deviceId
        application?.getSharedPreferences(Preferences, 0)?.edit()?.putString("device.${gatewayId.lowercase()}", deviceId)?.apply()
        if (currentGateway.equals(gatewayId, ignoreCase = true)) applyGatewayTags(gatewayId)
    }

    /** The gateway the app is connected to; its tags go on every event, crashes included. */
    fun selectGateway(gatewayId: String?) {
        if (currentGateway == gatewayId) return
        currentGateway = gatewayId
        if (gatewayId == null) {
            if (Sentry.isEnabled()) Sentry.configureScope { scope -> listOf("gateway.id", "gateway.build", "device.id").forEach(scope::removeTag) }
        } else applyGatewayTags(gatewayId)
    }

    private fun applyGatewayTags(gatewayId: String) {
        if (!Sentry.isEnabled()) return
        Sentry.configureScope { scope -> gatewayTags(gatewayId).forEach { (key, value) -> if (value == null) scope.removeTag(key) else scope.setTag(key, value) } }
    }

    internal fun gatewayTags(gatewayId: String) = listOf(
        "gateway.id" to gatewayId,
        "gateway.build" to gatewayBuilds[gatewayId.lowercase()],
        "device.id" to deviceIds[gatewayId.lowercase()],
    )

    /** A breadcrumb for screen and status changes. */
    fun breadcrumb(category: String, message: String) {
        if (!active) return
        runCatching { Sentry.addBreadcrumb(Breadcrumb(TelemetryFormat.redactString(message, TelemetryFormat.MaxBreadcrumbBody)).apply { this.category = category }) }
    }

    /**
     * An error shown to the user. One issue per message template (digits and ids normalised);
     * tagged with the connection's gateway, target and thread.
     */
    fun notice(field: String, text: String, gatewayId: String?, targetId: String?, threadId: String?) {
        if (!active || text.isBlank()) return
        val template = TelemetryFormat.noticeTemplate(text)
        runCatching {
            Sentry.captureMessage(TelemetryFormat.redactString(text), SentryLevel.WARNING) { scope ->
                scope.fingerprint = listOf("notice", template)
                scope.setTag("notice.field", field)
                gatewayId?.let { gatewayTags(it).forEach { (key, value) -> if (value != null) scope.setTag(key, value) } }
                targetId?.let { scope.setTag("target.id", it) }
                threadId?.let { scope.setTag("thread.id", it) }
                scope.setExtra("notice.template", template)
            }
        }
    }

    /** Starts the telemetry of one gateway request; its headers go on the request in every case. */
    fun call(httpMethod: String, url: String, path: String, body: JSONObject?, rpcMethod: String?, requestId: String?,
             gatewayId: String, targetId: String?, threadId: String?): TelemetryCall =
        TelemetryCall(httpMethod, url, path, body, rpcMethod, requestId, gatewayId, targetId, threadId)
}

/** One gateway request (HTTP or the events WebSocket): trace headers, transaction, log, breadcrumb, event. */
class TelemetryCall internal constructor(
    private val httpMethod: String,
    url: String,
    private val path: String,
    private val requestBody: JSONObject?,
    private val rpcMethod: String?,
    private val requestId: String?,
    private val gatewayId: String,
    private val targetId: String?,
    private val threadId: String?,
) {
    val traceId = TelemetryFormat.newTraceId()
    val spanId = TelemetryFormat.newSpanId()
    private val safeUrl = TelemetryFormat.redactUrl(url)
    private val name = TelemetryFormat.transactionName(httpMethod, path, rpcMethod)
    private val started = System.nanoTime()
    private val extraSecrets = TelemetryFormat.extraSecretsFor(path)
    @Volatile private var finished = false
    /** The HTTP status and parsed answer, set by the request as soon as they are known. */
    @Volatile var status: Int? = null
    @Volatile var response: JSONObject? = null

    /** `sentry-trace`, `baggage` and `X-ZLink-Trace`, sent on every request. */
    val headers: List<Pair<String, String>> = listOf(
        "sentry-trace" to TelemetryFormat.sentryTrace(traceId, spanId),
        "baggage" to TelemetryFormat.baggage(traceId, Telemetry.release, Telemetry.environment),
        "X-ZLink-Trace" to traceId,
    )

    private val scopes: IScopes? = if (Telemetry.active) runCatching { Sentry.forkedScopes("zlink-request") }.getOrNull() else null
    private val transaction: ITransaction? = scopes?.let { forked ->
        runCatching {
            val context = TransactionContext(SentryId(traceId), SpanId(spanId), null, TracesSamplingDecision(true), null)
            context.name = name
            context.operation = "http.client"
            forked.startTransaction(context, TransactionOptions().apply { isBindToScope = true }).also { transaction ->
                transaction.setData("http.request.method", httpMethod)
                transaction.setData("url", safeUrl)
                forked.configureScope { scope -> tags().forEach { (key, value) -> scope.setTag(key, value) } }
            }
        }.getOrNull()
    }

    private fun tags(code: String? = null): List<Pair<String, String>> = listOfNotNull(
        "trace_id" to traceId,
        "gateway.id" to gatewayId,
        rpcMethod?.let { "rpc.method" to it },
        requestId?.let { "rpc.request_id" to it },
        targetId?.let { "target.id" to it },
        threadId?.takeIf(String::isNotBlank)?.let { "thread.id" to it },
        code?.let { "rpc.code" to it },
    )

    val isFinished: Boolean get() = finished

    /** A live-connection failure after the upgrade finished (warning, fingerprint `["events", code]`). */
    fun report(error: Throwable) {
        val forked = scopes ?: return
        runCatching { capture(forked, TelemetryFormat.errorCode(error), error, events = true) }
    }

    private fun capture(forked: IScopes, code: String, error: Throwable?, events: Boolean) {
        val method = rpcMethod ?: path.substringBefore('?')
        val message = "$name failed: $code" + (error?.message?.takeIf { it != code }?.let { " ($it)" } ?: "")
        // A phone that cannot reach the gateway (private route, sleeping network) is not a bug in the app.
        val level = if (events || code == "TIMEOUT") SentryLevel.WARNING else SentryLevel.ERROR
        forked.captureMessage(TelemetryFormat.redactString(message), level) { scope ->
            scope.fingerprint = if (events) listOf("events", code) else listOf("rpc", method, code)
            Telemetry.gatewayTags(gatewayId).forEach { (key, value) -> if (value != null) scope.setTag(key, value) }
            tags(code).forEach { (key, value) -> scope.setTag(key, value) }
            status?.let { scope.setTag("http.status", it.toString()) }
            error?.let { scope.setExtra("exception", TelemetryFormat.redactString("${it.javaClass.name}: ${it.message}")) }
        }
    }

    /** An intermediate note on the same trace (WebSocket open/close). */
    fun log(message: String, warning: Boolean = false) {
        val forked = scopes ?: return
        runCatching {
            val parameters = SentryLogParameters.create(SentryAttributes.of(*attributes(null, null).toTypedArray()))
            parameters.isMessageAlreadyFormatted = true
            forked.logger().log(if (warning) SentryLogLevel.WARN else SentryLogLevel.INFO, parameters, "$name $message trace=$traceId")
        }
    }

    private fun attributes(code: String?, durationMs: Long?): List<SentryAttribute> = buildList {
        add(SentryAttribute.stringAttribute("trace_id", traceId))
        add(SentryAttribute.stringAttribute("http.method", httpMethod))
        add(SentryAttribute.stringAttribute("http.url", safeUrl))
        add(SentryAttribute.stringAttribute("gateway.id", gatewayId))
        status?.let { add(SentryAttribute.integerAttribute("http.status", it)) }
        rpcMethod?.let { add(SentryAttribute.stringAttribute("rpc.method", it)) }
        requestId?.let { add(SentryAttribute.stringAttribute("rpc.request_id", it)) }
        code?.let { add(SentryAttribute.stringAttribute("rpc.code", it)) }
        targetId?.let { add(SentryAttribute.stringAttribute("target.id", it)) }
        threadId?.takeIf(String::isNotBlank)?.let { add(SentryAttribute.stringAttribute("thread.id", it)) }
        durationMs?.let { add(SentryAttribute.integerAttribute("duration_ms", it.toInt())) }
        TelemetryFormat.body(requestBody, TelemetryFormat.MaxLogBody, extraSecrets)?.let { add(SentryAttribute.stringAttribute("request.body", it)) }
        TelemetryFormat.body(response, TelemetryFormat.MaxLogBody, extraSecrets)?.let { add(SentryAttribute.stringAttribute("response.body", it)) }
    }

    /**
     * Ends the request: [error] null is success unless the answer is an RPC error envelope.
     * Cancellation (coroutine, or [endedByApp]) is logged but never reported as an issue.
     * [fingerprintKind] is `rpc` or `events`.
     */
    fun finish(error: Throwable?, fingerprintKind: String = "rpc", endedByApp: Boolean = false) {
        if (finished) return
        finished = true
        val forked = scopes ?: return
        runCatching {
            val durationMs = (System.nanoTime() - started) / 1_000_000
            val envelopeCode = response?.optJSONObject("error")?.optString("code")?.takeIf(String::isNotBlank)
            val cancelled = error is kotlinx.coroutines.CancellationException || (error != null && endedByApp)
            val code = when {
                error != null -> if (cancelled) "CANCELLED" else TelemetryFormat.errorCode(error)
                envelopeCode != null -> envelopeCode
                status != null && status !in 200..299 -> "HTTP $status"
                else -> null
            }
            val failed = code != null && !cancelled
            val outcome = when {
                code == null -> "→ ${status ?: "ok"}"
                status != null -> "→ $status $code"
                else -> "failed $code"
            }
            val line = TelemetryFormat.logLine(name, outcome, durationMs, traceId)
            val parameters = SentryLogParameters.create(SentryAttributes.of(*attributes(code, durationMs).toTypedArray()))
            parameters.isMessageAlreadyFormatted = true
            forked.logger().log(if (!failed) SentryLogLevel.INFO else if (error != null && status == null) SentryLogLevel.ERROR else SentryLogLevel.WARN, parameters, line)

            Sentry.addBreadcrumb(Breadcrumb(line).apply {
                category = "http"
                type = "http"
                level = if (failed) SentryLevel.WARNING else SentryLevel.INFO
                setData("url", safeUrl)
                setData("method", httpMethod)
                status?.let { setData("status_code", it) }
                rpcMethod?.let { setData("rpc.method", it) }
                code?.let { setData("rpc.code", it) }
                TelemetryFormat.body(requestBody, TelemetryFormat.MaxBreadcrumbBody, extraSecrets)?.let { setData("request.body", it) }
                TelemetryFormat.body(response, TelemetryFormat.MaxBreadcrumbBody, extraSecrets)?.let { setData("response.body", it) }
            })

            if (failed && !TelemetryFormat.isExpectedCode(code!!)) capture(forked, code, error, fingerprintKind == "events")
            val httpStatus = status
            transaction?.let { span ->
                httpStatus?.let { span.setData("http.response.status_code", it) }
                span.setStatus(when {
                    cancelled -> SpanStatus.CANCELLED
                    code == "TIMEOUT" -> SpanStatus.DEADLINE_EXCEEDED
                    failed && httpStatus != null && httpStatus !in 200..299 -> SpanStatus.fromHttpStatusCode(httpStatus, SpanStatus.INTERNAL_ERROR)
                    failed -> SpanStatus.INTERNAL_ERROR
                    else -> SpanStatus.OK
                })
                span.finish()
            }
        }
    }
}
