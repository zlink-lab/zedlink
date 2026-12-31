//! Requests of the desktop Zed on this machine, sent over the private admin socket. The same
//! user already owns that socket, so no device pairing is involved.

use super::Gateway;
use serde_json::{Value, json};
use std::{fs, path::Path};

/// A series of ten full messages with JSON escaping fits with room to spare.
pub(super) const MAX_ADMIN_REQUEST: usize = 128 * 1024;

/// What the desktop may ask: scheduling, the limits shown next to it, and the one global switch
/// its menu has.
fn desktop_method(method: &str) -> bool {
    super::handoff::is_method(method)
        || matches!(
            method,
            "autopilot.status"
                | "autopilot.thread"
                | "autopilot.schedule"
                | "autopilot.update"
                | "autopilot.run_now"
                | "autopilot.cancel"
                | "autopilot.settings"
                | "limits.list"
        )
}

fn switches_only(settings: &Value) -> bool {
    settings
        .as_object()
        .is_some_and(|settings| settings.keys().all(|key| key == "compact_enabled"))
}

/// Compares the files, not the spelling: Zed and the gateway may reach one socket through
/// different symlinks.
fn same_socket(left: &Path, right: &Path) -> bool {
    let canonical = |path: &Path| fs::canonicalize(path).unwrap_or_else(|_| path.to_owned());
    canonical(left) == canonical(right)
}

fn failure(code: &str) -> Value {
    json!({"error": {"code": code}})
}

impl Gateway {
    /// `{"method":"rpc","rpc":NAME,"probe_socket":PATH,"params":{…}}` answered with
    /// `{"result":…}` or `{"error":{"code":…}}`. `probe_socket` names the calling Zed, which
    /// decides the target of its threads.
    pub(super) async fn desktop_rpc(&self, request: &Value) -> Value {
        let Some(method) = request["rpc"]
            .as_str()
            .filter(|method| desktop_method(method))
        else {
            return failure("UNSUPPORTED_CAPABILITY");
        };
        let Some(socket) = request["probe_socket"].as_str().map(Path::new) else {
            return failure("INVALID_REQUEST");
        };
        let Some(target) = self
            .0
            .targets
            .iter()
            .find(|target| same_socket(&target.probe, socket))
        else {
            return failure("UNKNOWN_TARGET");
        };
        let mut params = match &request["params"] {
            Value::Null => json!({}),
            params @ Value::Object(_) => params.clone(),
            _ => return failure("INVALID_REQUEST"),
        };
        if method == "limits.list" {
            return json!({"result": self.limits_list().await});
        }
        if super::handoff::is_method(method) {
            return match self.handoff_rpc(method, Some(&target.id), &params).await.1 {
                Ok(result) => json!({"result": result}),
                Err(error) => json!({"error": error}),
            };
        }
        if method != "autopilot.settings" {
            params["target_id"] = json!(target.id);
        } else if !switches_only(&params) {
            return failure("UNSUPPORTED_CAPABILITY");
        }
        match self
            .autopilot_rpc(method, Some(&target.id), &params)
            .await
            .1
        {
            Ok(result) => json!({"result": result}),
            Err(error) => json!({"error": error}),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn desktop_gets_scheduling_and_one_global_switch() {
        for method in [
            "autopilot.thread",
            "autopilot.schedule",
            "autopilot.settings",
            "limits.list",
        ] {
            assert!(desktop_method(method), "{method}");
        }
        for method in ["thread.send", "gateway.update", ""] {
            assert!(!desktop_method(method), "{method}");
        }
        assert!(switches_only(&json!({"compact_enabled": false})));
        assert!(!switches_only(
            &json!({"compact_enabled": false, "daily_limit": 50})
        ));
    }

    #[test]
    fn a_symlinked_socket_is_the_same_socket() {
        let directory = std::env::temp_dir().join(format!("zl-desktop-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&directory).unwrap();
        let socket = directory.join("zedlink.sock");
        fs::write(&socket, "").unwrap();
        let link = directory.join("link.sock");
        std::os::unix::fs::symlink(&socket, &link).unwrap();
        assert!(same_socket(&socket, &link));
        assert!(!same_socket(&socket, &directory.join("other.sock")));
        fs::remove_dir_all(&directory).unwrap();
    }
}
