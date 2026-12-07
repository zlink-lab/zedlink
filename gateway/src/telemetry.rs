//! Errors, panics, traces and request logs sent to our GlitchTip (Sentry protocol).
//! See wiki/Telemetry.md for the shared contract with the phone apps.

use sentry::protocol::{Breadcrumb, Level, Log, LogAttribute, LogLevel, Map, Value as SentryValue};
use serde_json::Value;
use std::{borrow::Cow, sync::OnceLock, time::SystemTime};

/// Ingest-only key of the GlitchTip project `zed` (the same DSN ships inside the apps).
const DEFAULT_DSN: &str = "https://55541245a1c340398dac7faf298cab5e@sen.m42.cx/2";
/// Longest string value kept inside a logged JSON body.
pub const MAX_STRING: usize = 4096;
/// Request and response bodies in log lines.
pub const MAX_LOG_BODY: usize = 16 * 1024;
/// Bodies in breadcrumbs and span data.
pub const MAX_CRUMB_BODY: usize = 2 * 1024;
/// Header the phone sends and the gateway echoes with the trace id.
pub const TRACE_HEADER: &str = "x-zlink-trace";

static SESSION_ID: OnceLock<String> = OnceLock::new();

pub struct Guard(#[allow(dead_code)] Option<sentry::ClientInitGuard>);

pub fn enabled() -> bool {
    sentry::Hub::main()
        .client()
        .is_some_and(|client| client.is_enabled())
}

fn session_id() -> &'static str {
    SESSION_ID.get_or_init(|| uuid::Uuid::new_v4().to_string())
}

/// Starts the Sentry client unless `ZEDLINK_TELEMETRY=off`. Keep the guard alive until exit.
pub fn init(build: &'static str) -> Guard {
    let switch = std::env::var("ZEDLINK_TELEMETRY").unwrap_or_default();
    if matches!(
        switch.trim().to_ascii_lowercase().as_str(),
        "off" | "0" | "false" | "no"
    ) {
        eprintln!("telemetry: off (ZEDLINK_TELEMETRY)");
        return Guard(None);
    }
    let dsn = std::env::var("ZEDLINK_SENTRY_DSN")
        .ok()
        .filter(|dsn| !dsn.trim().is_empty())
        .unwrap_or_else(|| DEFAULT_DSN.to_owned());
    let environment = if build.ends_with("-dev") {
        "debug"
    } else {
        "production"
    };
    let guard = sentry::init(
        sentry::ClientOptions::new()
            .dsn(&dsn)
            .release(format!("zedlink-gateway@{build}"))
            .environment(environment)
            .traces_sample_rate(1.0)
            .attach_stacktrace(true)
            .max_breadcrumbs(200)
            .send_default_pii(false),
    );
    sentry::configure_scope(|scope| {
        scope.set_tag("component", "gateway");
        scope.set_tag("gateway.build", build);
        scope.set_tag("session.id", session_id());
    });
    eprintln!("telemetry: on ({environment}, session {})", session_id());
    Guard(Some(guard))
}

pub fn set_gateway_id(gateway_id: &str) {
    sentry::configure_scope(|scope| scope.set_tag("gateway.id", gateway_id));
}

/// Secret-looking JSON keys; their values never leave the gateway.
fn secret_key(key: &str) -> bool {
    let key = key.to_ascii_lowercase();
    [
        "token",
        "secret",
        "password",
        "private_key",
        "authorization",
        "vapid",
        "p256dh",
        "credential",
    ]
    .iter()
    .any(|word| key.contains(word))
        || key == "auth"
}

fn cut(text: &str, limit: usize) -> Cow<'_, str> {
    match text.char_indices().nth(limit) {
        None => Cow::Borrowed(text),
        Some((index, _)) => {
            let rest = text[index..].chars().count();
            Cow::Owned(format!("{}…(+{rest} chars)", &text[..index]))
        }
    }
}

/// Copy of `value` without secrets and with long strings shortened. `pairing` also hides the
/// one-time pairing `code`.
pub fn redact(value: &Value, pairing: bool) -> Value {
    match value {
        Value::Object(object) => Value::Object(
            object
                .iter()
                .map(|(key, value)| {
                    let hidden = secret_key(key) || (pairing && key == "code");
                    let value = if hidden && !value.is_null() {
                        Value::String("[redacted]".into())
                    } else {
                        redact(value, pairing)
                    };
                    (key.clone(), value)
                })
                .collect(),
        ),
        Value::Array(items) => {
            Value::Array(items.iter().map(|item| redact(item, pairing)).collect())
        }
        Value::String(text) => Value::String(cut(text, MAX_STRING).into_owned()),
        other => other.clone(),
    }
}

/// Body as loggable text: redacted JSON, or a short note for anything else.
pub fn body_text(bytes: &[u8], pairing: bool, limit: usize) -> String {
    if bytes.is_empty() {
        return String::new();
    }
    let text = match serde_json::from_slice::<Value>(bytes) {
        Ok(value) => redact(&value, pairing).to_string(),
        Err(_) => match std::str::from_utf8(bytes) {
            Ok(text) if !pairing => text.to_owned(),
            _ => format!("<{} bytes, not JSON>", bytes.len()),
        },
    };
    cut(&text, limit).into_owned()
}

/// Same as [`body_text`] for an already parsed value.
pub fn value_text(value: &Value, limit: usize) -> String {
    cut(&redact(value, false).to_string(), limit).into_owned()
}

/// `TIMEOUT 1234ms` → `TIMEOUT <n>ms`: groups messages that differ only in numbers and ids.
pub fn template(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for word in
        text.split_inclusive(|c: char| c.is_whitespace() || c == '/' || c == '=' || c == ':')
    {
        let trimmed =
            word.trim_end_matches(|c: char| c.is_whitespace() || c == '/' || c == '=' || c == ':');
        let tail = &word[trimmed.len()..];
        let digits = trimmed.chars().filter(char::is_ascii_digit).count();
        if digits > 0 && (digits * 3 >= trimmed.len() || trimmed.len() >= 16) {
            out.push_str("<n>");
        } else {
            out.push_str(trimmed);
        }
        out.push_str(tail);
    }
    out
}

pub type Attributes = Vec<(&'static str, SentryValue)>;

/// One structured log line through the current hub (its span supplies the trace id).
pub fn log(level: LogLevel, body: String, attributes: Attributes) {
    if !enabled() {
        return;
    }
    let mut map = Map::new();
    for (key, value) in attributes {
        map.insert(key.to_owned(), LogAttribute(value));
    }
    map.entry("component".to_owned())
        .or_insert_with(|| LogAttribute("gateway".into()));
    map.entry("session.id".to_owned())
        .or_insert_with(|| LogAttribute(session_id().into()));
    sentry::Hub::current().capture_log(Log {
        level,
        body,
        trace_id: None,
        timestamp: SystemTime::now(),
        severity_number: None,
        attributes: map,
    });
}

/// Breadcrumb on the process-wide hub, so later errors show the requests before them.
pub fn breadcrumb(category: &str, message: String, level: Level, data: Attributes) {
    if !enabled() {
        return;
    }
    let mut crumb = Breadcrumb {
        ty: "default".into(),
        category: Some(category.into()),
        message: Some(message),
        level,
        ..Default::default()
    };
    for (key, value) in data {
        crumb.data.insert(key.to_owned(), value);
    }
    sentry::Hub::main().add_breadcrumb(crumb);
}

/// An issue in GlitchTip, grouped by `fingerprint`, with the current span's trace.
pub fn capture(
    level: Level,
    message: &str,
    fingerprint: Vec<String>,
    tags: Vec<(&'static str, String)>,
    extra: Attributes,
) {
    if !enabled() {
        return;
    }
    let mut event = sentry::protocol::Event {
        level,
        message: Some(message.to_owned()),
        fingerprint: fingerprint.into_iter().map(Cow::Owned).collect(),
        ..Default::default()
    };
    for (key, value) in tags {
        if !value.is_empty() {
            event.tags.insert(key.to_owned(), value);
        }
    }
    for (key, value) in extra {
        event.extra.insert(key.to_owned(), value);
    }
    sentry::Hub::current().capture_event(event);
}

/// A gateway status line: printed to stderr (journal) as before, and sent as a log. Lines that
/// report a failure also become a warning issue grouped by their template.
pub fn line(text: String) {
    eprintln!("{text}");
    if !enabled() {
        return;
    }
    let failure = is_failure(&text);
    let level = if failure {
        LogLevel::Warn
    } else {
        LogLevel::Info
    };
    log(level, text.clone(), vec![("source", "gateway.line".into())]);
    if failure {
        let template = template(&text);
        capture(
            Level::Warning,
            &text,
            vec!["line".into(), template.clone()],
            vec![],
            vec![("template", template.into())],
        );
    }
}

/// A status line about something expected (the phone dropped its socket): journal + info log,
/// never an issue, even if the text quotes an error from the other side.
pub fn note(text: String) {
    eprintln!("{text}");
    if enabled() {
        log(
            LogLevel::Info,
            text,
            vec![("source", "gateway.line".into())],
        );
    }
}

fn is_failure(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    [
        "fail",
        "error",
        "unavailable",
        "stopped",
        "postponed",
        "could not",
        "invalid",
    ]
    .iter()
    .any(|word| lower.contains(word))
}

/// `eprintln!` replacement: journal line + GlitchTip log (+ issue for failures).
#[macro_export]
macro_rules! report {
    ($($arg:tt)*) => { $crate::telemetry::line(format!($($arg)*)) };
}

/// Valid `X-ZLink-Trace` value: 32 lowercase hex digits.
pub fn valid_trace_id(value: &str) -> bool {
    value.len() == 32
        && value
            .bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}

/// Waits (bounded) for queued events and logs; used before a planned exit.
pub fn flush() {
    if let Some(client) = sentry::Hub::main().client() {
        client.flush(Some(std::time::Duration::from_secs(3)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn secrets_are_hidden() {
        let value = json!({"token":"abc","device_id":"d","nested":{"Authorization":"Bearer x","keys":{"p256dh":"k","auth":"a"}},"code":"123"});
        let plain = redact(&value, false);
        assert_eq!(plain["token"], "[redacted]");
        assert_eq!(plain["device_id"], "d");
        assert_eq!(plain["nested"]["Authorization"], "[redacted]");
        assert_eq!(plain["nested"]["keys"]["p256dh"], "[redacted]");
        assert_eq!(plain["nested"]["keys"]["auth"], "[redacted]");
        assert_eq!(plain["code"], "123");
        assert_eq!(redact(&value, true)["code"], "[redacted]");
    }

    #[test]
    fn long_strings_are_cut() {
        let long = "й".repeat(MAX_STRING + 10);
        let cut_value = redact(&json!({"text": long}), false);
        let text = cut_value["text"].as_str().unwrap();
        assert!(text.ends_with("…(+10 chars)"));
        assert_eq!(
            text.chars().count(),
            MAX_STRING + "…(+10 chars)".chars().count()
        );
        let body = body_text(
            json!({"text":"x".repeat(100)}).to_string().as_bytes(),
            false,
            20,
        );
        assert!(body.starts_with("{\"text\":\"xxxxxxxxxxx"));
        assert!(body.contains("chars)"));
    }

    #[test]
    fn pairing_bodies_that_are_not_json_are_not_logged() {
        assert_eq!(body_text(b"code=1234", true, 100), "<9 bytes, not JSON>");
        assert_eq!(body_text(b"plain", false, 100), "plain");
    }

    #[test]
    fn templates_drop_numbers_and_ids() {
        assert_eq!(
            template("probe thread.list target=default failed: timeout after 6000 ms"),
            "probe thread.list target=default failed: timeout after <n> ms"
        );
        assert_eq!(
            template("restart zed-zlink.service failed: 3f2a9c1e-77aa-4c1b-9a1d-0123456789ab"),
            "restart zed-zlink.service failed: <n>"
        );
    }

    #[test]
    fn trace_ids() {
        assert!(valid_trace_id("a611f16ef85543bcb30817d3dc84aac9"));
        assert!(!valid_trace_id("A611F16EF85543BCB30817D3DC84AAC9"));
        assert!(!valid_trace_id("a611f16e"));
    }
}
