import Foundation

// Telemetry pieces without the Sentry SDK (wiki/Telemetry.md). This file is compiled into the app and
// into the ZLinkShare extension (it shares GatewayClient.swift); only the app links Sentry and installs
// a `GatewayTelemetry.sink` (Telemetry.swift). Without a sink requests still carry trace headers.

enum TelemetryContract {
    /// Public key of the ingest-only DSN; it is also the `sentry-public_key` of `baggage`.
    static let publicKey = "55541245a1c340398dac7faf298cab5e"
    static let dsn = "https://\(publicKey)@sen.m42.cx/2"

    /// `zlink-ios@<CFBundleShortVersionString>+<CFBundleVersion>`.
    static func release(bundle: Bundle = .main) -> String {
        "zlink-ios@\(appVersion(bundle: bundle))+\(appBuild(bundle: bundle))"
    }

    static func appVersion(bundle: Bundle = .main) -> String {
        bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
    }

    static func appBuild(bundle: Bundle = .main) -> String {
        bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "0"
    }

    static var environment: String {
        #if DEBUG
        "debug"
        #else
        "production"
        #endif
    }
}

/// The trace a gateway request starts: a fresh 32-hex trace id and a 16-hex span id.
struct GatewayTrace: Equatable {
    let traceID: String
    let spanID: String

    static func fresh() -> GatewayTrace {
        let trace = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let span = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(16))
        return GatewayTrace(traceID: trace, spanID: span)
    }

    /// `sentry-trace`, `baggage` and `X-ZLink-Trace`, as the gateway expects them.
    func headers(release: String = TelemetryContract.release(), environment: String = TelemetryContract.environment) -> [String: String] {
        [
            "sentry-trace": "\(traceID)-\(spanID)-1",
            "baggage": "sentry-trace_id=\(traceID),sentry-public_key=\(TelemetryContract.publicKey),"
                + "sentry-release=\(Self.baggageValue(release)),sentry-environment=\(Self.baggageValue(environment))",
            "X-ZLink-Trace": traceID,
        ]
    }

    /// W3C baggage values are percent-encoded; `+` and `@` of the release stay readable.
    private static func baggageValue(_ value: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~@+")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }
}

/// Redaction and truncation applied to every body, URL and message before it leaves the phone.
enum TelemetryRedaction {
    static let redacted = "[redacted]"
    /// A string value longer than this is cut (file contents, base64 images).
    static let maxStringLength = 4096
    /// A whole body in a structured log.
    static let logBodyLimit = 16 * 1024
    /// A whole body in a breadcrumb.
    static let breadcrumbBodyLimit = 2 * 1024

    private static let secretKeys: Set<String> = ["token", "secret", "password", "private_key", "vapid", "p256dh", "auth", "authorization"]
    private static let secretKeyParts = ["token", "secret", "password", "private_key", "authorization"]

    /// `token`/`secret`/… fields are always replaced. Keys that merely contain such a word
    /// (`device_token`) are replaced when they hold a string, so counters like `input_tokens` stay.
    /// `pairingCode`: on `/v1/pair*` the `code` field is the pairing code.
    static func isSecret(key: String, value: Any, pairingCode: Bool = false) -> Bool {
        let key = key.lowercased()
        if secretKeys.contains(key) { return true }
        if pairingCode && key == "code" { return true }
        guard value is String else { return false }
        return secretKeyParts.contains { key.contains($0) }
    }

    /// A string cut to `maxStringLength` characters with `…(+N chars)`.
    static func truncate(_ text: String, limit: Int = maxStringLength) -> String {
        guard text.count > limit else { return text }
        return String(text.prefix(limit)) + "…(+\(text.count - limit) chars)"
    }

    /// The JSON value with secrets replaced and long strings cut, recursively.
    static func redact(_ value: Any, pairingCode: Bool = false) -> Any {
        switch value {
        case let object as [String: Any]:
            var result: [String: Any] = [:]
            for (key, item) in object {
                if isSecret(key: key, value: item, pairingCode: pairingCode) { result[key] = redacted }
                else { result[key] = redact(item, pairingCode: pairingCode) }
            }
            return result
        case let array as [Any]:
            return array.map { redact($0, pairingCode: pairingCode) }
        case let text as String:
            return truncate(text)
        default:
            return value
        }
    }

    /// A body (JSON or text) redacted and capped at `limit` UTF-8 bytes.
    static func body(_ data: Data?, path: String, limit: Int = logBodyLimit) -> String? {
        guard let data, !data.isEmpty else { return nil }
        let pairing = path.hasPrefix("/v1/pair")
        if let object = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) {
            return body(object: object, pairingCode: pairing, limit: limit)
        }
        // Not JSON: a short error page or similar. Bearer tokens are masked anyway.
        let text = String(decoding: data, as: UTF8.self)
        return cap(maskBearer(truncate(text)), limit: limit)
    }

    static func body(object: Any, pairingCode: Bool = false, limit: Int = logBodyLimit) -> String? {
        let clean = redact(object, pairingCode: pairingCode)
        guard JSONSerialization.isValidJSONObject(clean) || clean is String || clean is NSNumber,
              let data = try? JSONSerialization.data(withJSONObject: clean, options: [.fragmentsAllowed, .sortedKeys, .withoutEscapingSlashes]) else {
            return cap(String(describing: clean), limit: limit)
        }
        return cap(String(decoding: data, as: UTF8.self), limit: limit)
    }

    /// The text cut to at most `limit` UTF-8 bytes (on a character boundary) with `…(+N bytes)`.
    static func cap(_ text: String, limit: Int) -> String {
        let size = text.utf8.count
        guard size > limit else { return text }
        var result = ""
        var used = 0
        for character in text {
            let length = String(character).utf8.count
            if used + length > limit { break }
            result.append(character)
            used += length
        }
        return result + "…(+\(size - used) bytes)"
    }

    /// `Bearer <anything>` and the `zedlink-token-<hex>` WebSocket protocol become `[redacted]`.
    static func maskBearer(_ text: String) -> String {
        var result = text
        for pattern in ["(?i)bearer\\s+[A-Za-z0-9._~+/=-]+", "zedlink-token-[A-Za-z0-9._~+/=-]+"] {
            result = result.replacingOccurrences(of: pattern, with: redacted, options: .regularExpression)
        }
        return result
    }

    /// The URL without user info and fragment; secret-looking query items are replaced.
    static func url(_ url: URL?) -> String {
        guard let url, var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return "" }
        components.user = nil
        components.password = nil
        components.fragment = nil
        let pairing = components.path.hasPrefix("/v1/pair")
        if let items = components.queryItems {
            components.queryItems = items.map { item in
                guard let value = item.value, isSecret(key: item.name, value: value, pairingCode: pairing) else { return item }
                return URLQueryItem(name: item.name, value: redacted)
            }
        }
        return components.string ?? ""
    }

    /// A user-visible message turned into a grouping template: ids, paths and numbers replaced.
    static func template(_ text: String) -> String {
        var result = maskBearer(text)
        let rules: [(String, String)] = [
            ("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}", "<id>"),
            ("\\b(?=[0-9A-Fa-f]*[0-9])[0-9A-Fa-f]{8,}\\b", "<id>"),
            ("(?<![\\w.~])(?:~|\\.{1,2})?/[^\\s,;:'\"«»()]+", "<path>"),
            ("[0-9]+(?:[.,][0-9]+)*", "<n>"),
        ]
        for (pattern, replacement) in rules {
            result = result.replacingOccurrences(of: pattern, with: replacement, options: .regularExpression)
        }
        return truncate(result, limit: 200)
    }
}

/// One gateway request as seen by telemetry. Created by `GatewayClient` for every HTTP request and
/// for the `/v1/events` WebSocket; the sink (Telemetry.swift) turns it into a transaction, a log line,
/// a breadcrumb and, on failure, an issue.
final class GatewayCall: @unchecked Sendable {
    let trace: GatewayTrace
    let httpMethod: String
    /// Redacted URL (`TelemetryRedaction.url`).
    let url: String
    /// Path without the query, e.g. `/v1/rpc`.
    let path: String
    let gatewayID: String
    let rpcMethod: String?
    let requestID: String?
    let targetID: String?
    let threadID: String?
    /// Redacted request body, capped at 16 KiB.
    let requestBody: String?
    let started = Date()

    private let lock = NSLock()
    private var finished = false
    private var closed = false
    private(set) var status: Int?
    private(set) var responseBody: String?
    /// Parsed response, kept for the sink (`/v1/gateway` build, `/v1/pair` device id). Not sent.
    private(set) var response: [String: Any]?
    /// Error code of an envelope answered with HTTP 200 (`{"error":{"code":…}}`).
    private(set) var envelopeCode: String?
    /// Set by the sink (the Sentry transaction).
    var handle: AnyObject?

    /// `rpc thread.send` or `GET /v1/gateway`.
    var name: String { rpcMethod.map { "rpc " + $0 } ?? "\(httpMethod) \(path)" }
    /// The `rpc.method` tag and fingerprint part: the RPC method or `GET /v1/gateway`.
    var operation: String { rpcMethod ?? "\(httpMethod) \(path)" }

    init(trace: GatewayTrace, request: URLRequest, payload: [String: Any]?, gatewayID: String) {
        self.trace = trace
        httpMethod = request.httpMethod ?? "GET"
        url = TelemetryRedaction.url(request.url)
        let components = request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }
        path = components?.path ?? ""
        self.gatewayID = gatewayID
        let query: [String: String] = Dictionary((components?.queryItems ?? []).compactMap { item in item.value.map { (item.name, $0) } },
                                                 uniquingKeysWith: { first, _ in first })
        let params = payload?["params"] as? [String: Any]
        rpcMethod = path == "/v1/rpc" ? payload?["method"] as? String : nil
        requestID = payload?["request_id"] as? String
        targetID = payload?["target_id"] as? String ?? query["target_id"]
        threadID = params?["thread_id"] as? String ?? query["thread_id"]
        requestBody = payload.flatMap { TelemetryRedaction.body(object: $0, pairingCode: components?.path.hasPrefix("/v1/pair") == true) }
    }

    var durationMilliseconds: Int { Int((Date().timeIntervalSince(started) * 1000).rounded()) }

    /// The HTTP answer (before it is judged).
    func received(status: Int, data: Data?) {
        let object = data.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
        lock.lock()
        self.status = status
        responseBody = TelemetryRedaction.body(data, path: path)
        response = object
        if let error = object?["error"] as? [String: Any], let code = error["code"] as? String { envelopeCode = code }
        lock.unlock()
    }

    /// Ends the request once: `error == nil` is a delivered answer (an error envelope still counts as
    /// a failure). Later calls are ignored, except that a stream that already opened reports a later
    /// failure as its own issue.
    func finish(error: Error?) {
        lock.lock()
        if closed { lock.unlock(); return }
        let first = !finished
        finished = true
        lock.unlock()
        guard let sink = GatewayTelemetry.sink else { return }
        if first { sink.finish(self, error: error) }
        else if let error { sink.streamFailed(self, error: error) }
    }

    /// The stream's consumer closed it: what fails afterwards is the closing itself.
    func close() {
        lock.lock()
        let open = !finished
        finished = true
        closed = true
        lock.unlock()
        if open { GatewayTelemetry.sink?.finish(self, error: CancellationError()) }
    }

    /// `rpc.code` of a finished request, nil when it succeeded.
    func code(for error: Error?) -> String? {
        if let error { return GatewayTelemetry.code(for: error) }
        lock.lock(); defer { lock.unlock() }
        if let envelopeCode { return envelopeCode }
        if let status, status != 200, status != 101 { return "HTTP \(status)" }
        return nil
    }
}

protocol GatewayTelemetrySink: AnyObject {
    func begin(_ call: GatewayCall)
    func finish(_ call: GatewayCall, error: Error?)
    /// A `/v1/events` stream that had opened ended with an error.
    func streamFailed(_ call: GatewayCall, error: Error)
}

enum GatewayTelemetry {
    private final class Box: @unchecked Sendable {
        let lock = NSLock()
        var sink: GatewayTelemetrySink?
    }
    private static let box = Box()

    static var sink: GatewayTelemetrySink? {
        get { box.lock.lock(); defer { box.lock.unlock() }; return box.sink }
        set { box.lock.lock(); box.sink = newValue; box.lock.unlock() }
    }

    /// Adds the trace headers to the request and starts its telemetry record (nil without a sink).
    static func begin(_ request: inout URLRequest, payload: [String: Any]?, gatewayID: String) -> GatewayCall? {
        let trace = GatewayTrace.fresh()
        for (field, value) in trace.headers() { request.setValue(value, forHTTPHeaderField: field) }
        guard let sink else { return nil }
        let call = GatewayCall(trace: trace, request: request, payload: payload, gatewayID: gatewayID)
        sink.begin(call)
        return call
    }

    static func isCancellation(_ error: Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? URLError { return error.code == .cancelled }
        return false
    }

    /// Short, stable codes for `rpc.code` and fingerprints.
    /// Answers the apps expect and handle (a method the agent or Zed build does not offer). They stay in
    /// logs and breadcrumbs but do not become issues (ZED-A: one per controls load on Claude threads).
    static func isExpected(code: String) -> Bool { code == "UNSUPPORTED_CAPABILITY" }

    static func code(for error: Error) -> String {
        if isCancellation(error) { return "CANCELLED" }
        if let failure = error as? GatewayFailure {
            switch failure {
            case .invalidEndpoint: return "INVALID_ENDPOINT"
            case .invalidResponse: return "INVALID_RESPONSE"
            case .changedIdentity: return "CHANGED_IDENTITY"
            case .redirected: return "REDIRECTED"
            case .status(let status): return "HTTP \(status)"
            case .turnsRunning: return "TURNS_RUNNING"
            case .native(let message):
                switch message {
                case "No network connection. Check the phone's network settings.": return "OFFLINE"
                case "Gateway name could not be resolved. Check the saved hostname and VPN DNS route.": return "DNS"
                case "Gateway request timed out. Check the phone's private route and retry.": return "TIMEOUT"
                case "Could not connect to the gateway. Check the private route and address.": return "CONNECT"
                case "Gateway connection dropped. Check the phone's private route and retry.": return "CONNECTION_LOST"
                case "Gateway event stream timed out.": return "STREAM_TIMEOUT"
                case GatewayFailure.tlsFailureMessage: return "TLS"
                default:
                    if message.hasPrefix("HTTP ") { return message }
                    if !message.isEmpty, message.count <= 64,
                       message.allSatisfy({ $0.isUppercase || $0.isNumber || $0 == "_" }) { return message }
                    return "NATIVE_ERROR"
                }
            }
        }
        if let error = error as? URLError {
            switch error.code {
            case .timedOut: return "TIMEOUT"
            case .notConnectedToInternet: return "OFFLINE"
            case .cannotFindHost, .dnsLookupFailed: return "DNS"
            case .cannotConnectToHost: return "CONNECT"
            case .networkConnectionLost: return "CONNECTION_LOST"
            default: return "URLERROR \(error.code.rawValue)"
            }
        }
        let error = error as NSError
        return "\(error.domain) \(error.code)"
    }
}
