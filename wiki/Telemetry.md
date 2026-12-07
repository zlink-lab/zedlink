# Telemetry: errors, crashes, traces and request logs (GlitchTip)

All ZLink parts (gateway, Android app, iOS app) send diagnostics to our self-hosted GlitchTip
(Sentry-compatible): `https://sen.m42.cx`, organization `m42`, project `zed` (id 2).

DSN (ingest-only key, the same in every component):

```
https://55541245a1c340398dac7faf298cab5e@sen.m42.cx/2
```

GlitchTip stores issues (errors, crashes, logic failures), transactions (traces) and structured logs.
It drops sessions (release health), replays and profiles, so those are disabled in every SDK.

## What is collected

| Kind | Gateway | Android / iOS |
|---|---|---|
| Crashes / panics | Rust panics with backtrace | uncaught exceptions (and ANR on Android) via the Sentry SDK |
| Logic errors | every RPC answered with an error, failed Zed probes, `eprintln!` warnings | every failed gateway request, every error shown to the user |
| Request log | one structured log per `/v1/*` request: method, request and response bodies, status, ms | one structured log per gateway request: URL, method, request and response bodies, status, ms |
| Traces | a transaction per RPC that continues the app's trace; a child span per call into Zed | a transaction per gateway request (`http.client`) |
| Breadcrumbs | every request and Zed call | every gateway request, screen/notice changes |

## One trace id across app → gateway → Zed

The app starts a trace for every gateway request and sends:

```
sentry-trace: <trace_id 32 hex>-<span_id 16 hex>-1
baggage: sentry-trace_id=<trace_id>,sentry-public_key=55541245a1c340398dac7faf298cab5e,sentry-release=<release>,sentry-environment=<env>
X-ZLink-Trace: <trace_id>
```

on `/v1/gateway`, `/v1/pair*`, `/v1/rpc` and on the `/v1/events` WebSocket upgrade. The gateway
continues that trace (its transaction and log lines use the same `trace_id`), answers with
`X-ZLink-Trace: <trace_id>` and records its calls into Zed as child spans. A request without the header
gets a fresh trace id from the gateway.

## Tags (searchable in GlitchTip: `tag:value` in the issue search)

| Tag | Meaning | Set by |
|---|---|---|
| `component` | `gateway`, `android`, `ios` | all |
| `app.version`, `app.build` | versionName/versionCode (Android), CFBundleShortVersionString/CFBundleVersion (iOS) | apps |
| `ui.revision` | `BuildConfig.UI_REVISION` / iOS UI revision | apps |
| `gateway.build` | `gateway-v13+<commit>` (`/v1/gateway` → `build`) | all |
| `gateway.id` | `gateway_id` of the gateway | all |
| `device.id` | paired device id (`device_id`) | all |
| `session.id` | random id per app launch / gateway process | all |
| `rpc.method` | e.g. `thread.send` | all |
| `rpc.request_id` | `request_id` of the RPC | all |
| `rpc.code` | error code, e.g. `THREAD_NOT_LOADED`, `HTTP 502`, `TIMEOUT` | all |
| `target.id`, `thread.id` | Zed target and thread | all |
| `trace_id` | the trace id above | all |

Releases: `zlink-android@<versionName>+<versionCode>`, `zlink-ios@<version>+<build>`,
`zedlink-gateway@<build>`. Environment: `production` for release builds, `debug` otherwise.

Error issues are grouped by fingerprint `["rpc", <method>, <code>]` (requests) or
`["notice", <text template>]` (errors shown to the user), so a repeating failure is one issue with a count.

## Redaction (always, before anything leaves the device or gateway)

- Never sent: `Authorization`, bearer tokens, the `zedlink-token-*` WebSocket protocol, pairing codes,
  `token`/`secret`/`password`/`private_key`/`vapid`/`p256dh`/`auth` JSON fields (replaced by `"[redacted]"`).
- String values longer than 4096 characters (file contents, base64 images) are cut to 4096 characters
  with `…(+N chars)`; a whole body is capped at 16 KiB in logs and 2 KiB in breadcrumbs.

## Turning it off

- Gateway: `ZEDLINK_TELEMETRY=off`; another DSN: `ZEDLINK_SENTRY_DSN=…`.
- Apps: Settings › «Диагностика» switch (on by default).

## Looking things up

```bash
TOK=$(sed -n 's/^token=//p' /prj/m42cx-network/keys/glitchtip-api-token-readonly)
tools/zlink-trace.sh <trace_id>        # issues + logs of one trace
curl -H "Authorization: Bearer $TOK" 'https://sen.m42.cx/api/0/projects/m42/zed/issues/?query=rpc.method:thread.send'
curl -H "Authorization: Bearer $TOK" 'https://sen.m42.cx/api/0/organizations/m42/logs/?project=2&query=<trace_id>'
```

Logs are searched by text, so every log line ends with `trace=<trace_id>`.

## Triage skill for agents

`.claude/skills/glitchtip-fix/` (Claude Code skill, `/glitchtip-fix`): reads open issues, events, traces and logs
through the API (`scripts/gt.sh`), finds the cause, fixes it, commits to local `main` without pushing, then comments
the commit on the issue and resolves it. Tokens come from `GLITCHTIP_TOKEN_RO`/`GLITCHTIP_TOKEN_RW` or
`$GLITCHTIP_KEYS` (never from the repository).
