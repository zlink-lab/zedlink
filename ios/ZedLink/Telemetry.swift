import Foundation
import Sentry

/// Errors, crashes, traces and request logs sent to our GlitchTip (wiki/Telemetry.md).
/// Settings › «Диагностика» turns all of it off; it is on by default.
enum Telemetry {
    static let enabledKey = "zlink.telemetry.enabled"
    /// The iOS UI revision (`ui.revision` tag). Bump it when the interface changes, like Android's
    /// `BuildConfig.UI_REVISION`, so a report names the screens the user saw.
    static let uiRevision = "ios-ui-2026-12-13.2"
    /// Random per app launch (`session.id` tag).
    static let sessionID = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()

    private final class State: @unchecked Sendable {
        let lock = NSLock()
        var started = false
        /// `gateway.build` by `gateway_id`, learned from `/v1/gateway`.
        var builds: [String: String] = [:]
        /// The gateway of the open session: its build and device id are the global tags.
        var activeGateway: String?
        /// Last report time per notice template, so a repeating notice is not sent in a loop.
        var noticeSent: [String: Date] = [:]
    }
    private static let state = State()
    private static let sink = SentryGatewaySink()

    static var isEnabled: Bool {
        UserDefaults.standard.object(forKey: enabledKey) as? Bool ?? true
    }

    /// Unit and UI test runs (the app hosts ZedLinkTests) and the demo preview send nothing.
    private static var isTestRun: Bool {
        let info = ProcessInfo.processInfo
        return info.environment["XCTestConfigurationFilePath"] != nil
            || info.arguments.contains("--zedlink-demo")
    }

    /// Called once from `ZedLinkApp.init`.
    static func start() {
        GatewayTelemetry.sink = sink
        guard isEnabled, !isTestRun else { return }
        startSDK()
    }

    /// The «Диагностика» switch.
    static func setEnabled(_ enabled: Bool) {
        UserDefaults.standard.set(enabled, forKey: enabledKey)
        if enabled {
            guard !isTestRun else { return }
            startSDK()
        } else {
            state.lock.lock(); let wasStarted = state.started; state.started = false; state.lock.unlock()
            if wasStarted { SentrySDK.close() }
        }
    }

    private static func startSDK() {
        state.lock.lock()
        if state.started { state.lock.unlock(); return }
        state.started = true
        state.lock.unlock()
        SentrySDK.start { options in
            options.dsn = TelemetryContract.dsn
            options.releaseName = TelemetryContract.release()
            options.environment = TelemetryContract.environment
            // GlitchTip drops sessions, replays and profiles.
            options.enableAutoSessionTracking = false
            options.tracesSampleRate = 1
            options.experimental.enableLogs = true
            options.attachStacktrace = true
            options.maxBreadcrumbs = 200
            options.enableCrashHandler = true
            options.enableAppHangTracking = true
            // GatewayClient reports its own requests (with redacted bodies); no swizzled duplicates.
            options.enableNetworkTracking = false
            options.enableNetworkBreadcrumbs = false
            options.enableCaptureFailedRequests = false
            options.sendDefaultPii = false
            options.beforeSend = { event in
                Telemetry.isEnabled ? event : nil
            }
            options.beforeSendLog = { log in
                guard Telemetry.isEnabled else { return nil }
                // A request's log belongs to the request's trace, not to the scope's.
                if let trace = log.attributes["trace_id"]?.value as? String, trace.count == 32 {
                    log.traceId = SentryId(uuidString: trace)
                }
                return log
            }
        }
        SentrySDK.configureScope { scope in
            scope.setTag(value: "ios", key: "component")
            scope.setTag(value: TelemetryContract.appVersion(), key: "app.version")
            scope.setTag(value: TelemetryContract.appBuild(), key: "app.build")
            scope.setTag(value: uiRevision, key: "ui.revision")
            scope.setTag(value: sessionID, key: "session.id")
        }
        applyGatewayTags()
    }

    private static var running: Bool {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.started && isEnabled
    }

    // MARK: Gateway tags

    private static func deviceKey(_ gatewayID: String) -> String { "zlink.telemetry.device.\(gatewayID.lowercased())" }

    /// The paired device id for a gateway (stored when this phone paired; unknown for older pairings).
    static func deviceID(gatewayID: String) -> String? {
        UserDefaults.standard.string(forKey: deviceKey(gatewayID))
    }

    static func setDeviceID(_ deviceID: String, gatewayID: String) {
        UserDefaults.standard.set(deviceID, forKey: deviceKey(gatewayID))
        applyGatewayTags()
    }

    static func setGatewayBuild(_ build: String, gatewayID: String) {
        state.lock.lock()
        let changed = state.builds[gatewayID.lowercased()] != build
        state.builds[gatewayID.lowercased()] = build
        state.lock.unlock()
        if changed { applyGatewayTags() }
    }

    static func gatewayBuild(gatewayID: String) -> String? {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.builds[gatewayID.lowercased()]
    }

    /// The gateway of the open session (nil after disconnecting).
    static func setActiveGateway(_ gatewayID: String?) {
        state.lock.lock()
        let changed = state.activeGateway != gatewayID?.lowercased()
        state.activeGateway = gatewayID?.lowercased()
        state.lock.unlock()
        if changed { applyGatewayTags() }
    }

    private static func applyGatewayTags() {
        guard running else { return }
        state.lock.lock()
        let gateway = state.activeGateway
        let build = gateway.flatMap { state.builds[$0] }
        state.lock.unlock()
        let device = gateway.flatMap { deviceID(gatewayID: $0) }
        SentrySDK.configureScope { scope in
            for (key, value) in [("gateway.id", gateway), ("gateway.build", build), ("device.id", device)] {
                if let value { scope.setTag(value: value, key: key) } else { scope.removeTag(key: key) }
            }
        }
    }

    // MARK: Notices and screens

    /// An error shown to the user: one issue per message template (`["notice", template]`).
    static func notice(_ text: String, source: String) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, running else { return }
        let message = TelemetryRedaction.truncate(TelemetryRedaction.maskBearer(text), limit: 1024)
        let template = TelemetryRedaction.template(text)
        let crumb = Breadcrumb(level: .warning, category: "notice")
        crumb.message = message
        crumb.data = ["source": source]
        SentrySDK.addBreadcrumb(crumb)
        state.lock.lock()
        let now = Date()
        let recent = state.noticeSent[template].map { now.timeIntervalSince($0) < 60 } ?? false
        if !recent { state.noticeSent[template] = now }
        state.lock.unlock()
        guard !recent else { return }
        SentrySDK.capture(message: message) { scope in
            scope.setLevel(.warning)
            scope.setFingerprint(["notice", template])
            scope.setTag(value: source, key: "notice.source")
        }
    }

    /// A screen change, as a navigation breadcrumb.
    static func screen(_ name: String) {
        guard running else { return }
        let crumb = Breadcrumb(level: .info, category: "navigation")
        crumb.type = "navigation"
        crumb.message = name
        SentrySDK.addBreadcrumb(crumb)
    }

    // MARK: Requests

    fileprivate static func record(_ call: GatewayCall, error: Error?) {
        // Learned even while reporting is off: the tags are ready when it is turned on.
        if error == nil, call.code(for: nil) == nil, let response = call.response {
            if call.path == "/v1/gateway", let build = response["build"] as? String {
                setGatewayBuild(build, gatewayID: response["gateway_id"] as? String ?? call.gatewayID)
            }
            if call.path == "/v1/pair", let device = response["device_id"] as? String {
                setDeviceID(device, gatewayID: response["gateway_id"] as? String ?? call.gatewayID)
            }
        }
        guard running else { return }
        let transaction = call.handle as? Sentry.Span
        let cancelled = error.map(GatewayTelemetry.isCancellation) ?? false
        let code = cancelled ? "CANCELLED" : call.code(for: error)
        let milliseconds = call.durationMilliseconds
        let statusText = call.status.map { String($0) } ?? "-"

        var attributes: [String: Any] = [
            "http.url": call.url,
            "http.method": call.httpMethod,
            "http.status": call.status ?? 0,
            "rpc.method": call.operation,
            "duration_ms": milliseconds,
            "trace_id": call.trace.traceID,
            "gateway.id": call.gatewayID,
        ]
        if let value = call.requestID { attributes["rpc.request_id"] = value }
        if let code { attributes["rpc.code"] = code }
        if let value = call.targetID { attributes["target.id"] = value }
        if let value = call.threadID { attributes["thread.id"] = value }
        if let value = call.requestBody { attributes["request.body"] = value }
        if let value = call.responseBody { attributes["response.body"] = value }
        let line = "\(call.name) \(code ?? "ok") status=\(statusText) \(milliseconds)ms trace=\(call.trace.traceID)"
        if code == nil || cancelled { SentrySDK.logger.info(line, attributes: attributes) }
        else { SentrySDK.logger.warn(line, attributes: attributes) }

        let crumb = Breadcrumb(level: code == nil || cancelled ? .info : .warning, category: "http")
        crumb.type = "http"
        crumb.message = "\(call.name) \(code ?? "ok")"
        var data: [String: Any] = ["url": call.url, "method": call.httpMethod, "status_code": call.status ?? 0,
                                   "duration_ms": milliseconds, "trace_id": call.trace.traceID]
        if let value = call.requestID { data["rpc.request_id"] = value }
        if let value = call.requestBody { data["request.body"] = TelemetryRedaction.cap(value, limit: TelemetryRedaction.breadcrumbBodyLimit) }
        if let value = call.responseBody { data["response.body"] = TelemetryRedaction.cap(value, limit: TelemetryRedaction.breadcrumbBodyLimit) }
        crumb.data = data
        SentrySDK.addBreadcrumb(crumb)

        if let transaction {
            if let status = call.status { transaction.setData(value: status, key: "http.response.status_code") }
            if let code { transaction.setTag(value: code, key: "rpc.code") }
            transaction.finish(status: spanStatus(code: code, httpStatus: call.status))
        }

        guard let code, !cancelled, !GatewayTelemetry.isExpected(code: code) else { return }
        capture(call, code: code, error: error, transaction: transaction)
    }

    fileprivate static func capture(_ call: GatewayCall, code: String, error: Error?, transaction: Sentry.Span?) {
        guard running else { return }
        let detail = error.map { TelemetryRedaction.maskBearer($0.localizedDescription) } ?? "HTTP \(call.status ?? 0)"
        let message = "\(call.name) failed: \(code) — \(TelemetryRedaction.truncate(detail, limit: 512)) trace=\(call.trace.traceID)"
        SentrySDK.capture(message: message) { scope in
            // A phone that cannot reach the gateway (private route, sleeping network) is not a bug in the app.
            scope.setLevel(code == "TIMEOUT" || code == "STREAM_TIMEOUT" ? .warning : .error)
            scope.setFingerprint(["rpc", call.operation, code])
            scope.setTag(value: call.operation, key: "rpc.method")
            scope.setTag(value: code, key: "rpc.code")
            scope.setTag(value: call.trace.traceID, key: "trace_id")
            scope.setTag(value: call.gatewayID, key: "gateway.id")
            if let value = call.requestID { scope.setTag(value: value, key: "rpc.request_id") }
            if let value = call.targetID { scope.setTag(value: value, key: "target.id") }
            if let value = call.threadID { scope.setTag(value: value, key: "thread.id") }
            if let build = gatewayBuild(gatewayID: call.gatewayID) { scope.setTag(value: build, key: "gateway.build") }
            var request: [String: Any] = ["url": call.url, "method": call.httpMethod, "duration_ms": call.durationMilliseconds]
            if let status = call.status { request["status"] = status }
            if let body = call.requestBody { request["request.body"] = body }
            if let body = call.responseBody { request["response.body"] = body }
            scope.setContext(value: request, key: "gateway_request")
            // The issue links to the request's trace.
            if let transaction { scope.span = transaction }
        }
    }

    private static func spanStatus(code: String?, httpStatus: Int?) -> SentrySpanStatus {
        guard let code else { return .ok }
        switch code {
        case "CANCELLED": return .cancelled
        case "TIMEOUT", "STREAM_TIMEOUT": return .deadlineExceeded
        case "UNAUTHENTICATED": return .unauthenticated
        case "OFFLINE", "DNS", "CONNECT", "CONNECTION_LOST", "TLS": return .unavailable
        default:
            switch httpStatus ?? 0 {
            case 401: return .unauthenticated
            case 403: return .permissionDenied
            case 404: return .notFound
            case 400..<500: return .invalidArgument
            case 500...: return .internalError
            default: return .unknownError
            }
        }
    }
}

/// Starts a transaction per gateway request whose trace id is the one in the request's headers.
private final class SentryGatewaySink: GatewayTelemetrySink {
    func begin(_ call: GatewayCall) {
        guard SentrySDK.isEnabled, Telemetry.isEnabled else { return }
        let context = TransactionContext(name: call.name, operation: "http.client",
                                         trace: SentryId(uuidString: call.trace.traceID),
                                         spanId: SpanId(value: call.trace.spanID),
                                         parentSpanId: nil, parentSampled: .yes,
                                         parentSampleRate: 1, parentSampleRand: nil)
        let transaction = SentrySDK.startTransaction(transactionContext: context)
        transaction.setData(value: call.url, key: "http.url")
        transaction.setData(value: call.httpMethod, key: "http.request.method")
        transaction.setTag(value: call.operation, key: "rpc.method")
        transaction.setTag(value: call.trace.traceID, key: "trace_id")
        transaction.setTag(value: call.gatewayID, key: "gateway.id")
        if let value = call.requestID { transaction.setTag(value: value, key: "rpc.request_id") }
        if let value = call.targetID { transaction.setTag(value: value, key: "target.id") }
        if let value = call.threadID { transaction.setTag(value: value, key: "thread.id") }
        call.handle = transaction
    }

    func finish(_ call: GatewayCall, error: Error?) {
        Telemetry.record(call, error: error)
    }

    func streamFailed(_ call: GatewayCall, error: Error) {
        guard !GatewayTelemetry.isCancellation(error) else { return }
        Telemetry.capture(call, code: GatewayTelemetry.code(for: error), error: error, transaction: nil)
    }
}
