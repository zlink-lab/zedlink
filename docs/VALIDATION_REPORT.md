# Mobile steering validation

- Zed source: `zlink-lab/zed` branch `zedlink/v1.29.3` at `37a0b680c6284036bc030acb6a193894a74c7a00` (mobile steering and Codex dictation). Inspected `ThreadView::steer_draft`, `AcpThread::steer`, `zedlink_probe::send_request`, and the gateway's `thread.send` forwarding and `request.status` handling.
- `CARGO_TARGET_DIR=/prj/zed/build/target CARGO_BUILD_JOBS=1 cargo check -p agent_ui --offline` in the patched Zed checkout: passed.
- `CARGO_TARGET_DIR=/prj/zed/build/target CARGO_BUILD_JOBS=1 cargo check -p agent_ui --features audio --offline` at the combined Zed pin: passed.
- `python3 script/test-codex-dictation.py`: six tests passed against the combined Zed source.
- `git diff --check` in ZedLink: passed.
- Added iOS tests for the persisted request identity, exclusion of message text, compatibility with older pending records, and expired turns. Not run: Xcode and Swift are unavailable on this Linux host.
- Android: `:app:testDebugUnitTest` with the installed SDK 35 and Gradle 8.14.2 passed all 120 tests, including steering availability, status reconciliation and older pending records. Gradle was limited to one worker, a 1 GB heap and in-process Kotlin compilation. The initial offline run could not resolve all dependencies; the successful run used the existing disk-backed Gradle cache and resolved the missing project libraries.
- `:app:assembleDebug` passed; `aapt dump badging` reports `cx.m42.zlink` 0.5.14 (35), and `apksigner verify --print-certs` confirms an Android Debug certificate. This APK cannot update an installation signed with a different key.
- `adb devices -l`: no Android devices connected. A real Android-to-Zed steering round trip, including reconnection and a turn ending during submission, remains untested.
- Not performed: a real Zed-to-gateway-to-iPhone steering round trip, including Codex, disconnect/reconnect, and an agent that completes the turn during submission. These require a built patched Zed, an iOS build, a paired physical iPhone, and configured agents. The change has not been released.

The existing Zed build workflows compile the pinned source. A steer request names the current turn and uses the existing device-scoped `thread.send` request ID and `request.status` lookup. A declined or uncertain delivery is not automatically resent. An agent may keep the request pending until its concurrent prompt completes; while that request is pending the mobile composer waits for confirmation.
