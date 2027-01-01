# File links open any file

- Zed source: `zlink-lab/zed` branch `zedlink/v1.29.3` at `5dda625b36ab42042b88a511fcfa525ba938d4bb`. Changed `project_file`, `file_request` and `remote_project_file`; unlisted files of SSH projects go through `Project::create_worktree` (invisible) and `Project::download_file`.
- Mac mini, Rust 1.98.1: `cargo test -p agent_ui --lib zedlink` passed 37 tests; `cargo test -p remote_server --lib single_file_worktree` passed, downloading a file outside the project and a symlink to it from a hidden folder through the headless server.
- iOS 27.3 simulator: all 135 `ZedLinkTests` passed. Android: `FileLinksTest` passed.
- Not performed: opening a file on a physical phone through a live SSH host.

# Manual thread handoff

- Zed base `3288af1ecb` in `feature/thread-context-save` and ZedLink base `cf03c69` in `feature/autopilot-context`. The handoff builds on `context_save`, `ThreadView::pause_for_handoff`, the existing `thread.create` record and native submission path. Desktop and paired clients call the same gateway operation.
- Mac mini, Darwin arm64, Xcode 27.3 and Rust 1.98.1. The existing `git_ui` job finished before the CTX sources were synced to their own directories under `/Volumes/ZedBuild`. No local Linux compilation was used.
- `cargo test -p agent_ui -p sidebar -p gpui_apple --features gpui_apple/runtime_shaders --locked --lib -j 4 zedlink` passed 38 filtered tests and compiled `sidebar`. The runtime shader feature uses the existing Xcode installation. Its standalone Metal compiler is absent.
- `OPENSSL_DIR=/Volumes/ZedBuild/tools/ctx-openssl OPENSSL_STATIC=1 cargo test --manifest-path gateway/Cargo.toml --locked -j 4` passed 106 of 108 tests on macOS. The two failures require Linux process metrics (`idle_projects::tests::reads_process_memory` and `metrics::tests::the_script_runs_on_this_machine`). The two handoff tests passed, covering a running source that stops before export, a repeated request, and a large transcript passed by path.
- The macOS gateway rerun passed all 106 selected tests with `-- --skip idle_projects::tests::reads_process_memory --skip metrics::tests::the_script_runs_on_this_machine`.
- `ZEDLINK_IOS_DERIVED_DATA=/Volumes/ZedBuild/target/ctx-ios-derived bash tools/test_ios_local.sh build` passed with XcodeGen 2.44.1. `xcodebuild -project ios/ZedLink.xcodeproj -scheme ZedLink -configuration Debug -destination 'platform=iOS Simulator,id=<disposable iPhone 17>' -derivedDataPath /Volumes/ZedBuild/target/ctx-ios-derived -parallel-testing-enabled NO -only-testing:ZedLinkTests CODE_SIGNING_ALLOWED=NO test-without-building` passed all 132 tests on iOS 27.3.
- Android compilation on the mini needs a macOS arm64 JDK and Android SDK Platform 35. The available SDK contains Platform 36 and Build Tools 35.0.0. The cached JDK archive contains Windows binaries. A paired physical iPhone, a production release and a live Claude-to-Codex switch remain unverified.

# Compaction or a new thread after a limit stop

- Cache warming is removed. When a limit stops or holds a thread whose context is above `compact_percent` (default 25), the gateway sends `/compact` between turns. After a mid-turn cut-off it saves the transcript to `.zlink/ctx/` with `thread.context.save` and continues in a new thread that gets the file path. `compact_enabled` (default on) turns both off from the desktop clock menu and the iOS and Android autopilot settings.
- `claude-agent-acp` 0.120.1, checked live, refuses `/clear` ("would start a new conversation that this session can't follow"), hence the new thread.
- Zed source: `zlink-lab/zed` branch `feature/thread-context-save` at `3288af1ecb` on top of `ea2c472c9a`. `zed-source.env` is not repinned; with an older Zed the gateway continues in the same thread.
- Passed: gateway `cargo test` (106; clippy reports one warning in `main.rs` that predates this change), `cargo test -p agent_ui --lib zedlink` (37), Android `testDebugUnitTest assembleDebug` (120). In an isolated Zed under Xvfb with the deterministic model fixture, the menu switch stored off and then on in the gateway.
- Not performed: an end-to-end run with a real Claude agent (transfer of settings to the new thread is unverified), an iOS build, and a visual check of the phone settings screens.

# Streaming Codex dictation and draft auto-send

- Zed source: `zlink-lab/zed` commit `ea2c472c9ab5c380b6f10c41165605aecc6b40de`. Inspected `ThreadView::run_dictation`, `ThreadView::insert_dictation_text`, `codex_dictation.mjs`, and `CaptureInput`.
- `python3 script/test-codex-dictation.py`: 10 tests passed locally, including sending PCM before recording ends and the existing WAV path, using a mocked voice service.
- `cargo check -p agent_ui --features audio --offline` and `cargo check -p agent_ui --features audio --tests --offline` passed before the final fixture and helper adjustments. The timer integration test passed with an interrupted-link temporary test executable; a complete hosted test run is required to confirm it. Local attempts to relink were stopped because of memory pressure.
- The existing four-second voice-session finalization delay remains. Real microphone, live transcription latency and a production release were not verified locally.

# Codex dictation without Chromium

- Zed source: `zlink-lab/zed` branch `zedlink/v1.29.3` at `eb04257590560764082966e18ff6fe376ba03d87`. Inspected `ThreadView::stop_dictation`, `codex_dictation.mjs`, and `script/bundle-linux`. The bundle includes the pinned native Node WebRTC package.
- `python3 script/test-codex-dictation.py`: seven tests passed, including isolated Codex home, inert sideband gateway and unexpected agent turn handling. A clean `npm ci` installed the locked package and its native audio and peer APIs loaded successfully.
- `CARGO_TARGET_DIR=/prj/zed/build/target CARGO_BUILD_JOBS=1 cargo build -p zed`: passed. An isolated Linux/Xvfb UI test ran the resulting Zed binary from a temporary bundle layout with the locked WebRTC module inside the bundle and an empty `XDG_DATA_HOME`. A virtual microphone and Codex ChatGPT login added the test phrase to an existing draft and produced no agent turn. The full release archive was not built.
- An experimental shared voice session recognized two different test recordings, but per-recording finalization and routing between chats remain unverified. The shipped implementation starts a new session for each recording.
- iOS: macOS workflow `52072599421` successfully built the iOS simulator app and test bundles at `baafe6e6175bb3fb9baa8a9f84df97574c27201a`. The app source and protocol are unchanged, but this integration also updates an iOS test and gateway files. Fresh simulator build workflows `52088598408` (macos-15) and `52088597461` (macos-26) for integration commit `038505822a1b4fb60cea61b624d2fd9c16512d28` are waiting for runners; the earlier workflows `52085255479` and `52085486078` ended without assigned runners. This Linux host has no Xcode; no new iOS build or simulator execution is claimed.

## Combined branches

- The ACP audio and ignored-file branches only changed older Zed pins. Their features are in the selected source: `adb97f6005aeea199634f7ff9cba8213096f02dd` is an ancestor, and the ACP audio commit `d544e3db3e91407e20a33da05dbd352a068af567` is patch-equivalent to an ancestor.
- The Codex limits and iOS test fixes were merged with the experimental Paseo integration. The existing native patch already contains Paseo's queue-removal and structured-transcript support, so it was kept while the gateway allowlist and request scoping were updated.
- `node --test plugins/paseo-zedlink/server/*.test.mjs`: 24 passed. `CARGO_TARGET_DIR=/prj/zed/build/zedlink-target cargo test --manifest-path gateway/Cargo.toml --locked --offline -j 1`: 97 passed.
- The isolated native Zed fixture passed streaming, replay, cancellation, one-time approvals, exact queued-message removal and structured transcript checks. A gateway transport fixture passed its API and cross-device queue-isolation checks; its browser section was not run because `/usr/bin/geckodriver` is unavailable. The Paseo plugin's physical phone and user's configured model were not retested during this merge.

# Mobile steering validation

- Zed source: `zlink-lab/zed` branch `zedlink/v1.29.3` at `37a0b680c6284036bc030acb6a193894a74c7a00` (mobile steering and Codex dictation). Inspected `ThreadView::steer_draft`, `AcpThread::steer`, `zedlink_probe::send_request`, and the gateway's `thread.send` forwarding and `request.status` handling.
- `CARGO_TARGET_DIR=/prj/zed/build/target CARGO_BUILD_JOBS=1 cargo check -p agent_ui --offline` in the patched Zed checkout: passed.
- `CARGO_TARGET_DIR=/prj/zed/build/target CARGO_BUILD_JOBS=1 cargo check -p agent_ui --features audio --offline` at the combined Zed pin: passed.
- `python3 script/test-codex-dictation.py`: six tests passed against the combined Zed source.
- `git diff --check` in ZedLink: passed.
- Added iOS tests for the persisted request identity, exclusion of message text, compatibility with older pending records, and expired turns. GitHub Actions run `52072599421` successfully built the iOS simulator app and test bundles; it did not execute the simulator tests.
- Android: `:app:testDebugUnitTest` with the installed SDK 35 and Gradle 8.14.2 passed all 120 tests, including steering availability, status reconciliation and older pending records. Gradle was limited to one worker, a 1 GB heap and in-process Kotlin compilation. The initial offline run could not resolve all dependencies; the successful run used the existing disk-backed Gradle cache and resolved the missing project libraries.
- Android emulator: GitHub Actions run `52053482632` passed all 16 instrumentation tests on Android 16 after fixing the test harness and its navigation fixture.
- `:app:assembleDebug` passed; `aapt dump badging` reports `cx.m42.zlink` 0.5.14 (35), and `apksigner verify --print-certs` confirms an Android Debug certificate. This APK cannot update an installation signed with a different key.
- GitHub Actions run `52049738407` passed 98 release-mode gateway tests and published `gateway-v18+c50593802cca`; the published archive's checksum and binary version were verified after download. Run `52049707287` built Zed and passed its native agent smoke test. Release `zed-v1.29.3-zlink.23` was published, and its downloaded archive checksum was verified.
- `adb devices -l`: no Android devices connected. A real Android-to-Zed steering round trip, including reconnection and a turn ending during submission, remains untested.
- Not performed: a real Zed-to-gateway-to-iPhone steering round trip, including Codex, disconnect/reconnect, and an agent that completes the turn during submission. These require a paired physical iPhone and configured agents. GitHub Actions macOS simulator runs `52049289780`, `52049707302`, `52072116756`, and `52072637045` ended without starting any job steps because no runner was assigned. No TestFlight upload was performed.

The existing Zed build workflows compile the pinned source. A steer request names the current turn and uses the existing device-scoped `thread.send` request ID and `request.status` lookup. A declined or uncertain delivery is not automatically resent. An agent may keep the request pending until its concurrent prompt completes; while that request is pending the mobile composer waits for confirmation.

## Codex limits without a service chat

- `cargo test --offline --manifest-path gateway/Cargo.toml`: 97 passed.
- `cargo fmt --manifest-path gateway/Cargo.toml -- --check`: passed.
- The remote helper was exercised against a disposable rollout containing private text; only limit fields and a timestamp were emitted.
- Live SSH, the running gateway, Zed UI and physical phone were not tested. The change must be installed before it affects the running gateway. Existing service chats in Zed are not deleted.
- Remote readings require a known SSH host, non-interactive SSH and Python 3. Rollout events reflect the last recorded usage, so they can be stale when Codex is idle.
