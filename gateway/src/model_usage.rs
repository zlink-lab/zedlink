//! Token usage by model and project (`stats.models`).
//!
//! Source: the logs the agents on the gateway computer write themselves — Claude Code
//! (`$CLAUDE_CONFIG_DIR|~/.claude/projects/**/*.jsonl`) and Codex
//! (`$CODEX_HOME|~/.codex/sessions/**/*.jsonl`). Only timestamps, model names, working
//! directories and token counts are kept (`<state>/model-usage.sqlite`); the database can be
//! deleted at any time and is then rebuilt from the logs. Agents running on other computers
//! (SSH projects) log there and are not counted.

use super::*;
use rusqlite::{Connection, OptionalExtension, params};
use std::io::{BufRead, Seek, SeekFrom};

const SCAN_INTERVAL: Duration = Duration::from_secs(300);
const RETENTION_DAYS: i64 = 400;
const MAX_ROWS: i64 = 1000;
const UNKNOWN: &str = "unknown";

const SCHEMA: &str = "
    CREATE TABLE IF NOT EXISTS requests(
        key TEXT PRIMARY KEY, agent TEXT NOT NULL, model TEXT NOT NULL,
        project TEXT NOT NULL, at INTEGER NOT NULL, input INTEGER NOT NULL,
        output INTEGER NOT NULL, cache_read INTEGER NOT NULL,
        cache_write INTEGER NOT NULL) WITHOUT ROWID;
    CREATE INDEX IF NOT EXISTS requests_at ON requests(at);
    CREATE TABLE IF NOT EXISTS files(
        path TEXT PRIMARY KEY, offset INTEGER NOT NULL, model TEXT, project TEXT) WITHOUT ROWID;
    CREATE TABLE IF NOT EXISTS scan(id INTEGER PRIMARY KEY CHECK (id = 1), at INTEGER NOT NULL);";

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) enum Agent {
    Claude,
    Codex,
}

impl Agent {
    fn key(self) -> &'static str {
        match self {
            Agent::Claude => "claude",
            Agent::Codex => "codex",
        }
    }
}

/// One model request found in a log. `input` excludes cached tokens.
#[derive(Debug, PartialEq)]
struct Request {
    key: String,
    model: String,
    at: i64,
    input: i64,
    output: i64,
    cache_read: i64,
    cache_write: i64,
}

/// What earlier lines of a file say about the later ones.
#[derive(Default)]
struct FileState {
    model: Option<String>,
    project: Option<String>,
}

pub(super) fn open(path: &Path) -> rusqlite::Result<Connection> {
    let connection = Connection::open(path)?;
    connection.busy_timeout(Duration::from_secs(30))?;
    connection.query_row("PRAGMA journal_mode = WAL", [], |_| Ok(()))?;
    connection.execute_batch(SCHEMA)?;
    Ok(connection)
}

pub(super) fn log_roots() -> Vec<(Agent, PathBuf)> {
    let home = std::env::var_os("HOME").map(PathBuf::from);
    let root = |variable: &str, default: &str| {
        std::env::var_os(variable)
            .map(PathBuf::from)
            .or_else(|| home.as_ref().map(|home| home.join(default)))
    };
    [
        root("CLAUDE_CONFIG_DIR", ".claude").map(|dir| (Agent::Claude, dir.join("projects"))),
        root("CODEX_HOME", ".codex").map(|dir| (Agent::Codex, dir.join("sessions"))),
    ]
    .into_iter()
    .flatten()
    .collect()
}

/// The project a working directory belongs to: the git repository around it (linked
/// worktrees count for their repository), else the directory itself.
fn project_of(cwd: &str) -> String {
    let cwd = cwd.split("/.claude/worktrees/").next().unwrap_or(cwd);
    let home = std::env::var_os("HOME").map(PathBuf::from);
    for directory in Path::new(cwd).ancestors() {
        if home.as_deref() == Some(directory) {
            break;
        }
        let marker = directory.join(".git");
        if marker.is_dir() {
            return directory.to_string_lossy().into_owned();
        }
        if let Ok(link) = fs::read_to_string(&marker) {
            let main = link
                .trim()
                .strip_prefix("gitdir: ")
                .and_then(|path| path.split_once("/.git/worktrees/"))
                .map(|(main, _)| main.to_owned());
            return main.unwrap_or_else(|| directory.to_string_lossy().into_owned());
        }
    }
    cwd.to_owned()
}

fn timestamp(value: &Value) -> Option<i64> {
    chrono::DateTime::parse_from_rfc3339(value.as_str()?)
        .ok()
        .map(|time| time.timestamp())
}

fn count(usage: &Value, name: &str) -> i64 {
    usage[name].as_i64().unwrap_or(0).max(0)
}

fn claude_line(line: &Value, state: &mut FileState) -> Option<Request> {
    if state.project.is_none() {
        state.project = line["cwd"].as_str().map(project_of);
    }
    let message = &line["message"];
    let usage = &message["usage"];
    let model = message["model"].as_str()?;
    if !usage.is_object() || model == "<synthetic>" {
        return None;
    }
    Some(Request {
        // Resumed and forked sessions repeat earlier lines under the same ids.
        key: format!(
            "claude:{}:{}",
            message["id"].as_str()?,
            line["requestId"].as_str().unwrap_or("")
        ),
        model: model.to_owned(),
        at: timestamp(&line["timestamp"])?,
        input: count(usage, "input_tokens"),
        output: count(usage, "output_tokens"),
        cache_read: count(usage, "cache_read_input_tokens"),
        cache_write: count(usage, "cache_creation_input_tokens"),
    })
}

fn codex_line(line: &Value, state: &mut FileState) -> Option<Request> {
    let payload = &line["payload"];
    match line["type"].as_str()? {
        "session_meta" | "turn_context" => {
            if state.project.is_none() {
                state.project = payload["cwd"].as_str().map(project_of);
            }
            if let Some(model) = payload["model"].as_str() {
                state.model = Some(model.to_owned());
            }
            None
        }
        "event_msg" if payload["type"] == "token_count" => {
            let total = &payload["info"]["total_token_usage"];
            let last = &payload["info"]["last_token_usage"];
            if !total.is_object() || !last.is_object() {
                return None;
            }
            // Repeated events and the history copied into forked sessions carry the same
            // counters, so the counters identify the request.
            let counters = |usage: &Value| {
                [
                    "input_tokens",
                    "cached_input_tokens",
                    "output_tokens",
                    "reasoning_output_tokens",
                ]
                .map(|name| count(usage, name).to_string())
                .join(",")
            };
            let cache_read = count(last, "cached_input_tokens");
            let cache_write = count(last, "cache_write_input_tokens");
            Some(Request {
                key: format!("codex:{}:{}", counters(total), counters(last)),
                model: state.model.clone().unwrap_or_else(|| UNKNOWN.to_owned()),
                at: timestamp(&line["timestamp"])?,
                // Codex counts cached tokens inside `input_tokens`.
                input: (count(last, "input_tokens") - cache_read - cache_write).max(0),
                output: count(last, "output_tokens"),
                cache_read,
                cache_write,
            })
        }
        _ => None,
    }
}

/// Reads the lines appended to one log since the last scan.
fn scan_file(connection: &mut Connection, agent: Agent, path: &Path) -> Result<()> {
    let name = path.to_string_lossy();
    let (mut offset, mut state) = connection
        .query_row(
            "SELECT offset, model, project FROM files WHERE path = ?1",
            [&name],
            |row| {
                Ok((
                    row.get::<_, i64>(0)? as u64,
                    FileState {
                        model: row.get(1)?,
                        project: row.get(2)?,
                    },
                ))
            },
        )
        .optional()?
        .unwrap_or_default();
    let mut file = fs::File::open(path)?;
    let length = file.metadata()?.len();
    if length == offset {
        return Ok(());
    }
    if length < offset {
        (offset, state) = (0, FileState::default());
    }
    file.seek(SeekFrom::Start(offset))?;
    let mut reader = std::io::BufReader::new(file);
    let transaction = connection.transaction()?;
    {
        let mut insert = transaction.prepare(
            "INSERT INTO requests
                (key, agent, model, project, at, input, output, cache_read, cache_write)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(key) DO UPDATE SET
                input = max(input, excluded.input), output = max(output, excluded.output),
                cache_read = max(cache_read, excluded.cache_read),
                cache_write = max(cache_write, excluded.cache_write)",
        )?;
        let mut line = Vec::new();
        loop {
            line.clear();
            let read = reader.read_until(b'\n', &mut line)?;
            // A line still being written is read by a later scan.
            if read == 0 || line.last() != Some(&b'\n') {
                break;
            }
            offset += read as u64;
            let Ok(value) = serde_json::from_slice::<Value>(&line) else {
                continue;
            };
            let request = match agent {
                Agent::Claude => claude_line(&value, &mut state),
                Agent::Codex => codex_line(&value, &mut state),
            };
            if let Some(request) = request {
                insert.execute(params![
                    request.key,
                    agent.key(),
                    request.model,
                    state.project.as_deref().unwrap_or(UNKNOWN),
                    request.at,
                    request.input,
                    request.output,
                    request.cache_read,
                    request.cache_write,
                ])?;
            }
        }
    }
    transaction.execute(
        "INSERT OR REPLACE INTO files (path, offset, model, project) VALUES (?1, ?2, ?3, ?4)",
        params![name, offset as i64, state.model, state.project],
    )?;
    transaction.commit()?;
    Ok(())
}

/// All `.jsonl` files below `directory`; symbolic links are not followed.
fn log_files(directory: &Path, found: &mut Vec<PathBuf>) {
    let Ok(entries) = fs::read_dir(directory) else {
        return;
    };
    for entry in entries.flatten() {
        let Ok(kind) = entry.file_type() else {
            continue;
        };
        let path = entry.path();
        if kind.is_dir() {
            log_files(&path, found);
        } else if kind.is_file() && path.extension().is_some_and(|ext| ext == "jsonl") {
            found.push(path);
        }
    }
}

pub(super) fn scan(
    connection: &mut Connection,
    roots: &[(Agent, PathBuf)],
    now: i64,
) -> Result<()> {
    for (agent, root) in roots {
        let mut files = Vec::new();
        log_files(root, &mut files);
        // Codex names start with the date: a session is read before its forks.
        files.sort();
        for path in files {
            if let Err(error) = scan_file(connection, *agent, &path) {
                crate::report!("model usage: a log could not be read: {error:#}");
            }
        }
    }
    connection.execute(
        "DELETE FROM requests WHERE at < ?1",
        [now - RETENTION_DAYS * 86_400],
    )?;
    connection.execute("INSERT OR REPLACE INTO scan (id, at) VALUES (1, ?1)", [now])?;
    Ok(())
}

/// Usage in `[since, until)` per agent, model and project, largest first.
pub(super) fn report(connection: &Connection, since: i64, until: i64) -> rusqlite::Result<Value> {
    let mut statement = connection.prepare(
        "SELECT agent, model, project, COUNT(*), SUM(input), SUM(output), SUM(cache_read),
                SUM(cache_write)
         FROM requests WHERE at >= ?1 AND at < ?2 GROUP BY agent, model, project
         ORDER BY SUM(input + output + cache_read + cache_write) DESC LIMIT ?3",
    )?;
    let rows = statement
        .query_map(params![since, until, MAX_ROWS], |row| {
            let tokens = [
                row.get::<_, i64>(4)?,
                row.get::<_, i64>(5)?,
                row.get::<_, i64>(6)?,
                row.get::<_, i64>(7)?,
            ];
            Ok(json!({
                "agent": row.get::<_, String>(0)?,
                "model": row.get::<_, String>(1)?,
                "project": row.get::<_, String>(2)?,
                "requests": row.get::<_, i64>(3)?,
                "input_tokens": tokens[0],
                "output_tokens": tokens[1],
                "cache_read_tokens": tokens[2],
                "cache_write_tokens": tokens[3],
                "total_tokens": tokens.iter().sum::<i64>(),
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let scanned_at = connection
        .query_row("SELECT at FROM scan WHERE id = 1", [], |row| {
            row.get::<_, i64>(0)
        })
        .optional()?;
    let truncated = rows.len() as i64 == MAX_ROWS;
    Ok(json!({
        "since": since, "until": until, "scanned_at": scanned_at,
        "truncated": truncated, "rows": rows,
    }))
}

fn local_midnight(day: chrono::NaiveDate) -> Option<i64> {
    use chrono::{Local, TimeZone};
    Local
        .from_local_datetime(&day.and_hms_opt(0, 0, 0)?)
        .earliest()
        .map(|time| time.timestamp())
}

/// `{days}` (ending today) or `{from, to}` (local dates, both included).
pub(super) fn period(params: &Value, today: chrono::NaiveDate) -> Option<(i64, i64)> {
    let date =
        |name: &str| chrono::NaiveDate::parse_from_str(params[name].as_str()?, "%Y-%m-%d").ok();
    let (from, to) = if params["from"].is_null() && params["to"].is_null() {
        let days = match &params["days"] {
            Value::Null => 30,
            value => value
                .as_i64()
                .filter(|days| (1..=RETENTION_DAYS).contains(days))?,
        };
        (
            today.checked_sub_days(chrono::Days::new(days as u64 - 1))?,
            today,
        )
    } else {
        (date("from")?, date("to")?)
    };
    if from > to {
        return None;
    }
    Some((local_midnight(from)?, local_midnight(to.succ_opt()?)?))
}

/// `usage [days]` or `usage <from> <to>`: reads the logs and prints the report, without a
/// running gateway.
pub(super) fn print_report(args: &[String]) -> Result<()> {
    let params = match args {
        [] => json!({}),
        [days] => json!({"days": days.parse::<i64>().context("days must be a number")?}),
        [from, to, ..] => json!({"from": from, "to": to}),
    };
    let (since, until) = period(&params, chrono::Local::now().date_naive())
        .context("expected 1 to 400 days or two dates as YYYY-MM-DD")?;
    let mut connection = open(Path::new(":memory:"))?;
    scan(&mut connection, &log_roots(), now_seconds())?;
    let report = report(&connection, since, until)?;
    let rows = report["rows"].as_array().cloned().unwrap_or_default();
    for (title, field) in [("By model", "model"), ("By project", "project")] {
        let mut groups = std::collections::BTreeMap::<&str, [i64; 6]>::new();
        for row in &rows {
            let sums = groups
                .entry(row[field].as_str().unwrap_or(UNKNOWN))
                .or_default();
            for (sum, name) in sums.iter_mut().zip([
                "total_tokens",
                "requests",
                "input_tokens",
                "output_tokens",
                "cache_read_tokens",
                "cache_write_tokens",
            ]) {
                *sum += count(row, name);
            }
        }
        let mut groups = groups.into_iter().collect::<Vec<_>>();
        groups.sort_by_key(|(_, sums)| std::cmp::Reverse(sums[0]));
        println!("\n{title}\ntotal\trequests\tinput\toutput\tcache read\tcache write\tname");
        for (name, sums) in groups {
            println!("{}\t{name}", sums.map(|sum| sum.to_string()).join("\t"));
        }
    }
    Ok(())
}

impl Gateway {
    /// Keeps the usage database up to date with the logs.
    pub(super) async fn model_usage_scanner(&self) {
        let path = self.0.directory.join("model-usage.sqlite");
        let mut interval = tokio::time::interval(SCAN_INTERVAL);
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            interval.tick().await;
            let path = path.clone();
            let result = tokio::task::spawn_blocking(move || {
                scan(&mut open(&path)?, &log_roots(), now_seconds())
            })
            .await;
            match result {
                Ok(Ok(())) => {}
                Ok(Err(error)) => crate::report!("model usage scan failed: {error:#}"),
                Err(error) => crate::report!("model usage task failed: {error}"),
            }
        }
    }

    /// The report for `stats.models`; `None` when the database cannot be read.
    pub(super) async fn model_usage_report(&self, since: i64, until: i64) -> Option<Value> {
        let path = self.0.directory.join("model-usage.sqlite");
        let result = tokio::task::spawn_blocking(move || report(&open(&path)?, since, until)).await;
        match result {
            Ok(Ok(value)) => Some(value),
            Ok(Err(error)) => {
                crate::report!("model usage database error: {error}");
                None
            }
            Err(error) => {
                crate::report!("model usage task failed: {error}");
                None
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn claude(id: &str, model: &str, output: i64) -> String {
        json!({"type": "assistant", "cwd": "/nowhere/app", "requestId": "r",
            "timestamp": "2026-11-20T10:00:00.000Z",
            "message": {"id": id, "model": model, "usage": {"input_tokens": 1,
                "output_tokens": output, "cache_read_input_tokens": 10,
                "cache_creation_input_tokens": 2}}})
        .to_string()
            + "\n"
    }

    fn codex(total: i64) -> String {
        json!({"type": "event_msg", "timestamp": "2026-11-20T11:00:00Z",
            "payload": {"type": "token_count", "info": {
                "total_token_usage": {"input_tokens": total},
                "last_token_usage": {"input_tokens": 100, "cached_input_tokens": 60,
                    "output_tokens": 7, "reasoning_output_tokens": 3}}}})
        .to_string()
            + "\n"
    }

    #[test]
    fn logs_are_counted_once_per_model_and_project() -> Result<()> {
        let root = std::env::temp_dir().join(format!("zlink-usage-{}", Uuid::new_v4()));
        let (claude_dir, codex_dir) = (root.join("claude"), root.join("codex"));
        fs::create_dir_all(claude_dir.join("p/s/subagents"))?;
        fs::create_dir_all(&codex_dir)?;
        let main = claude_dir.join("p/s.jsonl");
        // One request written twice while streaming, and a line still being written.
        let partial = claude("c", "small", 4);
        fs::write(
            &main,
            claude("a", "big", 3) + &claude("a", "big", 9) + &partial[..20],
        )?;
        fs::write(
            claude_dir.join("p/s/subagents/x.jsonl"),
            claude("b", "small", 5) + &claude("a", "big", 9),
        )?;
        let context = json!({"type": "turn_context", "payload": {"cwd": "/nowhere/tool",
            "model": "gpt"}})
        .to_string()
            + "\n";
        fs::write(
            codex_dir.join("1.jsonl"),
            context.clone() + &codex(100) + &codex(100),
        )?;
        fs::write(
            codex_dir.join("2-fork.jsonl"),
            context + &codex(100) + &codex(200),
        )?;
        let roots = [(Agent::Claude, claude_dir), (Agent::Codex, codex_dir)];
        let mut connection = open(&root.join("usage.sqlite"))?;
        let now = timestamp(&json!("2026-11-21T00:00:00Z")).context("time")?;
        scan(&mut connection, &roots, now)?;
        fs::OpenOptions::new()
            .append(true)
            .open(&main)?
            .write_all(&partial.as_bytes()[20..])?;
        scan(&mut connection, &roots, now)?;

        let result = report(&connection, 0, now)?;
        let row = |model: &str| {
            result["rows"]
                .as_array()
                .into_iter()
                .flatten()
                .find(|row| row["model"] == model)
                .cloned()
                .unwrap_or_default()
        };
        assert_eq!(row("big")["requests"], 1);
        assert_eq!(row("big")["output_tokens"], 9);
        assert_eq!(row("big")["total_tokens"], 1 + 9 + 10 + 2);
        assert_eq!(row("small")["requests"], 2);
        assert_eq!(row("small")["project"], "/nowhere/app");
        assert_eq!(row("gpt")["requests"], 2);
        assert_eq!(row("gpt")["input_tokens"], 80);
        assert_eq!(row("gpt")["total_tokens"], 2 * 107);
        assert_eq!(row("gpt")["project"], "/nowhere/tool");
        assert_eq!(result["scanned_at"], now);
        assert_eq!(report(&connection, now, now + 1)?["rows"], json!([]));
        fs::remove_dir_all(root)?;
        Ok(())
    }

    #[test]
    fn periods_are_whole_local_days() {
        let today = chrono::NaiveDate::from_ymd_opt(2026, 11, 30).unwrap_or_default();
        let week = period(&json!({"days": 7}), today);
        assert_eq!(
            week,
            period(&json!({"from": "2026-11-24", "to": "2026-11-30"}), today)
        );
        assert!(week.is_some_and(|(since, until)| until - since == 7 * 86_400));
        for invalid in [
            json!({"days": 0}),
            json!({"days": 401}),
            json!({"from": "2026-11-30"}),
            json!({"from": "2026-11-30", "to": "2026-11-01"}),
        ] {
            assert_eq!(period(&invalid, today), None, "{invalid}");
        }
    }
}
