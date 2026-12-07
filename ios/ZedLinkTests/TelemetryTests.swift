import XCTest
@testable import ZedLink

final class TelemetryTests: XCTestCase {
    func testSecretFieldsAreRedactedAtAnyDepth() throws {
        let body: [String: Any] = [
            "method": "notifications.register",
            "params": ["token": "abc", "subscription": ["p256dh": "key", "auth": "secret", "endpoint": "https://push.example"],
                       "device_token": "apns", "input_tokens": 1234, "Password": "hunter2"],
            "list": [["private_key": "-----BEGIN"], ["vapid": "v"]],
        ]
        let text = try XCTUnwrap(TelemetryRedaction.body(object: body))
        for secret in ["\"abc\"", "\"key\"", "hunter2", "BEGIN", "\"apns\"", "\"v\""] { XCTAssertFalse(text.contains(secret), secret) }
        let parsed = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
        let params = try XCTUnwrap(parsed["params"] as? [String: Any])
        XCTAssertEqual(params["token"] as? String, "[redacted]")
        XCTAssertEqual(params["device_token"] as? String, "[redacted]")
        XCTAssertEqual(params["input_tokens"] as? Int, 1234, "counters named *_tokens are not secrets")
        XCTAssertEqual((params["subscription"] as? [String: Any])?["endpoint"] as? String, "https://push.example")
        XCTAssertEqual(parsed["method"] as? String, "notifications.register")
    }

    func testPairingCodeIsRedactedOnlyOnPairPaths() throws {
        let pair = try XCTUnwrap(TelemetryRedaction.body(Data(#"{"code":"1234567890","device_name":"iPhone"}"#.utf8), path: "/v1/pair"))
        XCTAssertFalse(pair.contains("1234567890"))
        XCTAssertTrue(pair.contains("iPhone"))
        let rpc = try XCTUnwrap(TelemetryRedaction.body(Data(#"{"error":{"code":"THREAD_NOT_LOADED"}}"#.utf8), path: "/v1/rpc"))
        XCTAssertTrue(rpc.contains("THREAD_NOT_LOADED"))
    }

    func testLongStringsAndBodiesAreCut() throws {
        let long = String(repeating: "a", count: 5000)
        XCTAssertEqual(TelemetryRedaction.truncate(long), String(repeating: "a", count: 4096) + "…(+904 chars)")
        XCTAssertEqual(TelemetryRedaction.truncate("short"), "short")

        let body = try XCTUnwrap(TelemetryRedaction.body(object: ["files": (0..<10).map { _ in long }]))
        XCTAssertTrue(body.contains("…(+904 chars)"))
        XCTAssertTrue(body.hasSuffix(" bytes)"))
        XCTAssertLessThanOrEqual(body.utf8.count, TelemetryRedaction.logBodyLimit + 32)

        let crumb = TelemetryRedaction.cap(String(repeating: "я", count: 2000), limit: TelemetryRedaction.breadcrumbBodyLimit)
        XCTAssertEqual(crumb, String(repeating: "я", count: 1024) + "…(+1952 bytes)", "cut on a character boundary")
    }

    func testBearerTokensAndWebSocketProtocolAreMasked() {
        XCTAssertEqual(TelemetryRedaction.maskBearer("Authorization: Bearer abc.DEF-123"), "Authorization: [redacted]")
        XCTAssertEqual(TelemetryRedaction.maskBearer("zedlink-v1, zedlink-token-0123abcd"), "zedlink-v1, [redacted]")
        let url = URL(string: "https://gw.example:8443/v1/events?thread_id=t1&token=abc&after_sequence=3#frag")
        let text = TelemetryRedaction.url(url)
        XCTAssertTrue(text.hasPrefix("https://gw.example:8443/v1/events?thread_id=t1&token="), text)
        XCTAssertTrue(text.hasSuffix("&after_sequence=3"), text)
        XCTAssertFalse(text.contains("abc"))
        XCTAssertFalse(text.contains("frag"))
    }

    func testTraceHeadersFollowTheContract() throws {
        let trace = GatewayTrace.fresh()
        XCTAssertEqual(trace.traceID.count, 32)
        XCTAssertEqual(trace.spanID.count, 16)
        XCTAssertTrue((trace.traceID + trace.spanID).allSatisfy { $0.isHexDigit && !$0.isUppercase })
        XCTAssertNotEqual(GatewayTrace.fresh().traceID, trace.traceID)

        let fixed = GatewayTrace(traceID: "0123456789abcdef0123456789abcdef", spanID: "0123456789abcdef")
        let headers = fixed.headers(release: "zlink-ios@0.2.0+42", environment: "production")
        XCTAssertEqual(headers["sentry-trace"], "0123456789abcdef0123456789abcdef-0123456789abcdef-1")
        XCTAssertEqual(headers["X-ZLink-Trace"], "0123456789abcdef0123456789abcdef")
        XCTAssertEqual(headers["baggage"], "sentry-trace_id=0123456789abcdef0123456789abcdef,"
            + "sentry-public_key=55541245a1c340398dac7faf298cab5e,sentry-release=zlink-ios@0.2.0+42,sentry-environment=production")
        XCTAssertNil(headers["Authorization"])
    }

    func testReleaseNameUsesVersionAndBuild() {
        let release = TelemetryContract.release()
        XCTAssertTrue(release.hasPrefix("zlink-ios@"))
        XCTAssertTrue(release.contains("+"))
        XCTAssertEqual(TelemetryContract.dsn, "https://55541245a1c340398dac7faf298cab5e@sen.m42.cx/2")
    }

    func testRequestRecordNamesTheRpcAndItsIds() throws {
        var request = URLRequest(url: try XCTUnwrap(URL(string: "https://gw.example/v1/rpc")))
        request.httpMethod = "POST"
        let payload: [String: Any] = ["version": 1, "request_id": "r-1", "method": "thread.send", "target_id": "zed-1",
                                      "params": ["thread_id": "t-9", "text": "hello"]]
        let call = GatewayCall(trace: .fresh(), request: request, payload: payload, gatewayID: "gw")
        XCTAssertEqual(call.name, "rpc thread.send")
        XCTAssertEqual(call.operation, "thread.send")
        XCTAssertEqual(call.requestID, "r-1")
        XCTAssertEqual(call.targetID, "zed-1")
        XCTAssertEqual(call.threadID, "t-9")

        call.received(status: 200, data: Data(#"{"version":1,"request_id":"r-1","error":{"code":"THREAD_NOT_LOADED"}}"#.utf8))
        XCTAssertEqual(call.code(for: nil), "THREAD_NOT_LOADED", "an error envelope with HTTP 200 is a failure")

        let get = GatewayCall(trace: .fresh(), request: URLRequest(url: try XCTUnwrap(URL(string: "https://gw.example/v1/gateway"))),
                              payload: nil, gatewayID: "gw")
        XCTAssertEqual(get.name, "GET /v1/gateway")
        get.received(status: 502, data: Data("bad gateway".utf8))
        XCTAssertEqual(get.code(for: nil), "HTTP 502")
    }

    func testFailureCodesAreShortAndStable() {
        XCTAssertEqual(GatewayTelemetry.code(for: GatewayFailure.native("Gateway request timed out. Check the phone's private route and retry.")), "TIMEOUT")
        XCTAssertEqual(GatewayTelemetry.code(for: GatewayFailure.native("THREAD_NOT_LOADED")), "THREAD_NOT_LOADED")
        XCTAssertEqual(GatewayTelemetry.code(for: GatewayFailure.native("HTTP 502")), "HTTP 502")
        XCTAssertEqual(GatewayTelemetry.code(for: GatewayFailure.status(404)), "HTTP 404")
        XCTAssertEqual(GatewayTelemetry.code(for: GatewayFailure.invalidResponse), "INVALID_RESPONSE")
        XCTAssertEqual(GatewayTelemetry.code(for: URLError(.timedOut)), "TIMEOUT")
        XCTAssertEqual(GatewayTelemetry.code(for: URLError(.cancelled)), "CANCELLED")
        XCTAssertTrue(GatewayTelemetry.isCancellation(CancellationError()))
    }

    func testNoticeTemplatesGroupRepeatsOfOneMessage() {
        XCTAssertEqual(TelemetryRedaction.template("Agent turns are running (3). Restarting Zed would interrupt them."),
                       "Agent turns are running (<n>). Restarting Zed would interrupt them.")
        XCTAssertEqual(TelemetryRedaction.template("Open /prj/app/a.swift in desktop Zed first."), "Open <path> in desktop Zed first.")
        XCTAssertEqual(TelemetryRedaction.template("thread 3F2504E0-4F89-11D3-9A0C-0305E82C3301 and 0a1b2c3d4e5f6789 gone"),
                       "thread <id> and <id> gone")
        XCTAssertEqual(TelemetryRedaction.template("Files can be up to 25 MiB (FILE_TOO_LARGE)."), "Files can be up to <n> MiB (FILE_TOO_LARGE).")
    }
}
