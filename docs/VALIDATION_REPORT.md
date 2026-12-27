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
