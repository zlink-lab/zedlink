//! Compatibility with service threads created by older gateways.

use super::*;

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(default)]
pub(super) struct State {
    /// Every service thread created, newest last; all of them stay hidden.
    threads: Vec<ServiceThread>,
    last_created: i64,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
struct ServiceThread {
    target_id: String,
    thread_id: String,
}

impl State {
    pub(super) fn is_service_thread(&self, thread_id: &str) -> bool {
        self.threads
            .iter()
            .any(|thread| thread.thread_id == thread_id)
    }
}

/// Removes the service threads from a bridge result the phone is about to receive.
pub(super) fn hide_threads(value: &mut Value, state: &State) {
    match value {
        Value::Array(items) => {
            items.retain(|item| {
                !item["thread_id"]
                    .as_str()
                    .is_some_and(|id| state.is_service_thread(id))
            });
            for item in items {
                hide_threads(item, state);
            }
        }
        Value::Object(fields) => {
            for field in fields.values_mut() {
                hide_threads(field, state);
            }
        }
        _ => {}
    }
}

impl Gateway {
    pub(super) async fn is_service_thread(&self, thread_id: &str) -> bool {
        self.0
            .persisted
            .lock()
            .await
            .codex_status
            .is_service_thread(thread_id)
    }

    pub(super) async fn hide_service_threads(&self, result: &mut Value) {
        let persisted = self.0.persisted.lock().await;
        hide_threads(result, &persisted.codex_status);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn service_threads_are_hidden_everywhere() {
        let state = State {
            threads: vec![ServiceThread {
                target_id: "t".into(),
                thread_id: "service".into(),
            }],
            last_created: 0,
        };
        let mut result = json!({
            "threads": [{"thread_id": "service"}, {"thread_id": "real"}],
            "hosts": [{"projects": [{"threads": [{"thread_id": "service"}]}]}],
        });
        hide_threads(&mut result, &state);
        assert_eq!(result["threads"], json!([{"thread_id": "real"}]));
        assert_eq!(result["hosts"][0]["projects"][0]["threads"], json!([]));
    }
}
