//! The notification feed (`notifications.list`): every push the gateway raises, kept 30 days,
//! so the phone can read it again — also the ones that belong to no thread.

use super::*;
use rusqlite::{Connection, params};

const RETENTION_SECONDS: i64 = 30 * 86_400;
const MAX_ROWS: i64 = 2000;

pub(super) fn insert(
    connection: &Connection,
    message: &PushMessage,
    now: i64,
) -> rusqlite::Result<i64> {
    connection.execute(
        "INSERT INTO notifications
            (at, event, title, subtitle, body, target, thread, project, host, entry_index)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
        params![
            now,
            message.event.kind(),
            message.title,
            message.subtitle,
            message.body,
            message.target_id,
            message.thread_id,
            message.project_id,
            message.host_id,
            message.entry_index.map(|index| index as i64),
        ],
    )?;
    let id = connection.last_insert_rowid();
    connection.execute(
        "DELETE FROM notifications WHERE at < ?1 OR id <= ?2",
        params![now - RETENTION_SECONDS, id - MAX_ROWS],
    )?;
    Ok(id)
}

/// Newest first; `before_id` pages back.
pub(super) fn list(
    connection: &Connection,
    before_id: Option<i64>,
    limit: i64,
    now: i64,
) -> rusqlite::Result<Value> {
    let rows = connection
        .prepare(
            "SELECT id, at, event, title, subtitle, body, target, thread, project, host,
                    entry_index
             FROM notifications
             WHERE (?1 IS NULL OR id < ?1) AND at >= ?2
             ORDER BY id DESC LIMIT ?3",
        )?
        .query_map(params![before_id, now - RETENTION_SECONDS, limit], |row| {
            let thread = row.get::<_, String>(7)?;
            Ok(json!({
                "id": row.get::<_, i64>(0)?,
                "at": row.get::<_, i64>(1)?,
                "event": row.get::<_, String>(2)?,
                "title": row.get::<_, String>(3)?,
                "subtitle": row.get::<_, Option<String>>(4)?,
                "body": row.get::<_, String>(5)?,
                "target_id": row.get::<_, String>(6)?,
                "thread_id": (!thread.is_empty()).then_some(thread),
                "project_id": row.get::<_, Option<String>>(8)?,
                "host_id": row.get::<_, Option<String>>(9)?,
                "entry_index": row.get::<_, Option<i64>>(10)?,
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({ "items": rows }))
}

impl Gateway {
    pub(super) async fn feed_rpc(
        &self,
        method: &str,
        params: &Value,
    ) -> (StatusCode, Result<Value, Value>) {
        if method != "notifications.list" {
            return (
                StatusCode::FORBIDDEN,
                Err(json!({"code": "UNSUPPORTED_CAPABILITY"})),
            );
        }
        let limit = match &params["limit"] {
            Value::Null => Some(50),
            value => value.as_i64().filter(|limit| (1..=100).contains(limit)),
        };
        let before_id = match &params["before_id"] {
            Value::Null => Some(None),
            value => value.as_i64().map(Some),
        };
        let (Some(limit), Some(before_id)) = (limit, before_id) else {
            return (
                StatusCode::BAD_REQUEST,
                Err(json!({"code": "INVALID_REQUEST"})),
            );
        };
        let now = now_seconds();
        match self
            .0
            .database
            .run(move |connection| list(connection, before_id, limit, now))
            .await
        {
            Some(result) => (StatusCode::OK, Ok(result)),
            None => (
                StatusCode::SERVICE_UNAVAILABLE,
                Err(json!({"code": "HISTORY_UNAVAILABLE"})),
            ),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_thirty_days_and_pages_newest_first() {
        let mut connection = Connection::open_in_memory().unwrap();
        db::migrate(&mut connection).unwrap();
        let mut message = PushMessage {
            title: "Zed обновлён".into(),
            subtitle: None,
            body: "Установлен.".into(),
            event: NotificationEvent::ZedUpdate,
            target_id: "default".into(),
            thread_id: String::new(),
            instance_id: String::new(),
            epoch: String::new(),
            project_id: None,
            host_id: None,
            entry_index: None,
        };
        let now = 100 * 86_400;
        insert(&connection, &message, now - 31 * 86_400).unwrap();
        let threadless = insert(&connection, &message, now - 60).unwrap();
        message.thread_id = "t1".into();
        message.event = NotificationEvent::Done;
        message.entry_index = Some(7);
        let latest = insert(&connection, &message, now).unwrap();

        let all = list(&connection, None, 50, now).unwrap();
        let items = all["items"].as_array().unwrap();
        assert_eq!(items.len(), 2);
        assert_eq!(items[0]["thread_id"], "t1");
        assert_eq!(items[0]["entry_index"], 7);
        assert_eq!(items[1]["thread_id"], Value::Null);
        assert_eq!(items[1]["body"], "Установлен.");
        let older = list(&connection, Some(latest), 50, now).unwrap();
        assert_eq!(older["items"][0]["id"], threadless);
    }
}
