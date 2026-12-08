package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryFormatTest {
    @Test fun traceHeadersFollowTheContract() {
        val trace = TelemetryFormat.newTraceId()
        val span = TelemetryFormat.newSpanId()
        assertTrue(trace, trace.matches(Regex("[0-9a-f]{32}")))
        assertTrue(span, span.matches(Regex("[0-9a-f]{16}")))
        assertTrue(TelemetryFormat.newTraceId() != trace)
        assertEquals("$trace-$span-1", TelemetryFormat.sentryTrace(trace, span))
        assertEquals(
            "sentry-trace_id=$trace,sentry-public_key=55541245a1c340398dac7faf298cab5e," +
                "sentry-release=zlink-android%400.5.3%2B24,sentry-environment=production",
            TelemetryFormat.baggage(trace, TelemetryFormat.release("0.5.3", 24), TelemetryFormat.environment(false)),
        )
        assertTrue(TelemetryFormat.Dsn.contains(TelemetryFormat.PublicKey))
    }

    @Test fun callHeadersShareOneTraceId() {
        val call = Telemetry.call("POST", "https://gw.example/v1/rpc", "/v1/rpc", JSONObject(), "thread.send", "r1", "g1", "t1", "th1")
        val headers = call.headers.toMap()
        assertEquals(call.traceId, headers["X-ZLink-Trace"])
        assertEquals("${call.traceId}-${call.spanId}-1", headers["sentry-trace"])
        assertTrue(headers["baggage"]!!.startsWith("sentry-trace_id=${call.traceId},"))
        // Sentry is not running in unit tests: finishing must be a silent no-op.
        call.finish(GatewayException("boom", "HTTP 502"))
    }

    @Test fun releaseAndEnvironment() {
        assertEquals("zlink-android@0.5.3+24", TelemetryFormat.release("0.5.3", 24))
        assertEquals("debug", TelemetryFormat.environment(true))
    }

    @Test fun secretFieldsAreRedactedAtAnyDepth() {
        val body = JSONObject()
            .put("token", "abc").put("device_name", "Pixel")
            .put("params", JSONObject().put("password", "p").put("Authorization", "Bearer x").put("text", "hello")
                .put("subscription", JSONObject().put("p256dh", "k").put("auth", "a").put("endpoint", "https://push")))
            .put("list", JSONArray().put(JSONObject().put("private_key", "pk").put("vapid", "v").put("access_token", "t")))
            .put("error", JSONObject().put("code", "THREAD_NOT_LOADED"))
        val redacted = TelemetryFormat.redact(body) as JSONObject
        assertEquals("[redacted]", redacted.getString("token"))
        assertEquals("Pixel", redacted.getString("device_name"))
        val params = redacted.getJSONObject("params")
        assertEquals("[redacted]", params.getString("password"))
        assertEquals("[redacted]", params.getString("Authorization"))
        assertEquals("hello", params.getString("text"))
        assertEquals("[redacted]", params.getJSONObject("subscription").getString("p256dh"))
        assertEquals("[redacted]", params.getJSONObject("subscription").getString("auth"))
        assertEquals("https://push", params.getJSONObject("subscription").getString("endpoint"))
        val row = redacted.getJSONArray("list").getJSONObject(0)
        listOf("private_key", "vapid", "access_token").forEach { assertEquals("[redacted]", row.getString(it)) }
        // Error codes stay; only pairing requests treat `code` as a secret.
        assertEquals("THREAD_NOT_LOADED", redacted.getJSONObject("error").getString("code"))
        // The original is untouched.
        assertEquals("abc", body.getString("token"))
    }

    @Test fun pairingCodesAreRedactedOnPairPaths() {
        val extra = TelemetryFormat.extraSecretsFor("/v1/pair")
        assertEquals(setOf("code"), extra)
        assertEquals(setOf("code"), TelemetryFormat.extraSecretsFor("/v1/pair/invite"))
        assertTrue(TelemetryFormat.extraSecretsFor("/v1/rpc").isEmpty())
        val text = TelemetryFormat.body(JSONObject().put("code", "1234567890").put("device_name", "A"), 16384, extra)!!
        assertFalse(text, text.contains("1234567890"))
        assertTrue(text, text.contains("[redacted]"))
    }

    @Test fun tokensInFreeTextAreRemoved() {
        val text = TelemetryFormat.redactString("Authorization: Bearer 0123abcd and zedlink-v1, zedlink-token-deadbeef")
        assertFalse(text, text.contains("0123abcd"))
        assertFalse(text, text.contains("deadbeef"))
        assertTrue(text, text.contains("Bearer [redacted]"))
    }

    @Test fun longStringsAreCut() {
        val long = "a".repeat(5000)
        val cut = TelemetryFormat.redactString(long)
        assertEquals("a".repeat(4096) + "…(+904 chars)", cut)
        val nested = TelemetryFormat.redact(JSONObject().put("image", long)) as JSONObject
        assertEquals(cut, nested.getString("image"))
        assertEquals("short", TelemetryFormat.redactString("short"))
    }

    @Test fun bodiesAreCappedForLogsAndBreadcrumbs() {
        val body = JSONObject()
        repeat(10) { body.put("f$it", "x".repeat(4000)) }
        val log = TelemetryFormat.body(body, TelemetryFormat.MaxLogBody)!!
        val crumb = TelemetryFormat.body(body, TelemetryFormat.MaxBreadcrumbBody)!!
        assertTrue(log.startsWith("{"))
        assertEquals(16384, log.substringBefore("…(+").length)
        assertEquals(2048, crumb.substringBefore("…(+").length)
        assertTrue(crumb.endsWith(" chars)"))
        assertNull(TelemetryFormat.body(null, 100))
    }

    @Test fun urlsLoseSecrets() {
        assertEquals("wss://gw.example/v1/events?thread_id=t&token=[redacted]&after_sequence=3",
            TelemetryFormat.redactUrl("wss://gw.example/v1/events?thread_id=t&token=abc&after_sequence=3"))
        assertEquals("https://gw.example/v1/pair?code=[redacted]", TelemetryFormat.redactUrl("https://user:pw@gw.example/v1/pair?code=1234"))
        assertEquals("https://gw.example/v1/gateway", TelemetryFormat.redactUrl("https://gw.example/v1/gateway"))
    }

    @Test fun namesLogLinesAndCodes() {
        assertEquals("rpc thread.send", TelemetryFormat.transactionName("POST", "/v1/rpc", "thread.send"))
        assertEquals("GET /v1/pair/invite/status", TelemetryFormat.transactionName("GET", "/v1/pair/invite/status?pairing_id=1", null))
        val line = TelemetryFormat.logLine("rpc thread.send", "→ 200", 42, "0123456789abcdef0123456789abcdef")
        assertEquals("rpc thread.send → 200 42 ms trace=0123456789abcdef0123456789abcdef", line)
        assertTrue(line.endsWith("trace=0123456789abcdef0123456789abcdef"))
        assertEquals("TIMEOUT", TelemetryFormat.errorCode(GatewayTimeoutException("request", "response", true)))
        assertEquals("HTTP 502", TelemetryFormat.errorCode(GatewayException("x", "HTTP 502")))
        assertEquals("ConnectException", TelemetryFormat.errorCode(java.net.ConnectException("refused")))
    }

    @Test fun noticeTemplatesNormaliseIdsAndNumbers() {
        assertEquals("Agent turns are running (<n>).", TelemetryFormat.noticeTemplate("Agent turns are running (3)."))
        assertEquals("Thread <id> failed after <n> s",
            TelemetryFormat.noticeTemplate("Thread 0f8fad5b-d9cb-469f-a165-70867728950e failed after 12 s"))
        assertEquals("Gateway <id> changed", TelemetryFormat.noticeTemplate("Gateway 9a3f00c4e1d2 changed"))
        assertEquals("Desktop Zed has not loaded this thread (THREAD_NOT_LOADED).",
            TelemetryFormat.noticeTemplate("Desktop Zed has not loaded this thread (THREAD_NOT_LOADED)."))
        // Words made of hex letters only stay.
        assertEquals("deadbeefcafe", TelemetryFormat.noticeTemplate("deadbeefcafe"))
    }

    @Test
    fun unsupportedCapabilityIsNotAnIssue() {
        assertTrue(TelemetryFormat.isExpectedCode("UNSUPPORTED_CAPABILITY"))
        assertFalse(TelemetryFormat.isExpectedCode("TIMEOUT"))
        assertFalse(TelemetryFormat.isExpectedCode("THREAD_NOT_LOADED"))
    }
}
