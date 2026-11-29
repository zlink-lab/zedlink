//! `gateway.update` from the phone: the running build, whether GitHub has a newer gateway, and
//! starting the updaters. Only the fixed updater script and user units are run; nothing from
//! the request reaches a command line.

use super::zed_control::systemctl;
use super::*;
use tokio::process::Command;

const UPDATER: &str = "systemd/zedlink-gateway-update";
const GATEWAY_UNIT: &str = "zedlink-gateway-update.service";
const ZED_UNIT: &str = "zed-zlink-update.service";
/// Below the phone's request timeout.
const CHECK_LIMIT: Duration = Duration::from_secs(8);

fn failure(status: StatusCode, code: &str) -> (StatusCode, Result<Value, Value>) {
    (status, Err(json!({"code": code})))
}

/// The updater ships next to the released binary; a hand-built gateway has none.
fn updater_script() -> Option<PathBuf> {
    let script = std::env::current_exe().ok()?.parent()?.join(UPDATER);
    script.is_file().then_some(script)
}

/// Starts a user unit without waiting: the gateway updater restarts this very process.
async fn start_detached(unit: &str) -> bool {
    let output = tokio::time::timeout(
        Duration::from_secs(10),
        Command::new("systemctl")
            .args(["--user", "start", "--no-block", "--", unit])
            .output(),
    )
    .await;
    matches!(output, Ok(Ok(output)) if output.status.success())
}

/// `current`, `available` or `failed_earlier`, from the updater's `--check --json` line.
fn check_result(build: &str, output: &str) -> Option<Value> {
    let report: Value = serde_json::from_str(output.lines().last()?).ok()?;
    let latest = report["latest"].as_str()?;
    let running = build.split('+').next().unwrap_or(build);
    let state = if latest == running {
        "current"
    } else if report["failed"] == true {
        "failed_earlier"
    } else {
        "available"
    };
    Some(json!({"build": build, "latest": latest, "state": state}))
}

impl Gateway {
    /// `gateway.update {"action": "check" | "install"}`.
    pub(super) async fn self_update_rpc(
        &self,
        params: &Value,
    ) -> (StatusCode, Result<Value, Value>) {
        match params["action"].as_str() {
            Some("check") => {
                // Zed first: staging a new release does not depend on the gateway's answer.
                let zed_started = systemctl("cat", ZED_UNIT)
                    .await
                    .is_ok_and(|(found, _)| found)
                    && start_detached(ZED_UNIT).await;
                let Some(script) = updater_script() else {
                    return failure(StatusCode::NOT_IMPLEMENTED, "UPDATER_MISSING");
                };
                let output = tokio::time::timeout(
                    CHECK_LIMIT,
                    Command::new("/usr/bin/python3")
                        .arg("-I")
                        .arg(script)
                        .args(["--check", "--json"])
                        .kill_on_drop(true)
                        .output(),
                )
                .await;
                let result = match output {
                    Ok(Ok(output)) if output.status.success() => {
                        check_result(GATEWAY_BUILD, &String::from_utf8_lossy(&output.stdout))
                    }
                    _ => None,
                };
                match result {
                    Some(mut result) => {
                        result["zed_checked"] = json!(zed_started);
                        (StatusCode::OK, Ok(result))
                    }
                    None => failure(StatusCode::BAD_GATEWAY, "UPDATE_CHECK_FAILED"),
                }
            }
            Some("install") => {
                if start_detached(GATEWAY_UNIT).await {
                    (StatusCode::OK, Ok(json!({"started": true})))
                } else {
                    failure(StatusCode::NOT_IMPLEMENTED, "UPDATE_UNIT_MISSING")
                }
            }
            _ => failure(StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compares_the_running_tag_with_the_newest_release() {
        let report = r#"{"latest": "gateway-v9", "installed": "gateway-v8", "failed": false}"#;
        let state =
            |build: &str, report: &str| check_result(build, report).unwrap()["state"].clone();
        assert_eq!(state("gateway-v8+abc", report), "available");
        assert_eq!(state("gateway-v9+abc", report), "current");
        let failed = r#"{"latest": "gateway-v9", "failed": true}"#;
        assert_eq!(state("gateway-v8+abc", failed), "failed_earlier");
        assert!(check_result("gateway-v8", "zedlink-gateway-update: busy").is_none());
    }
}
