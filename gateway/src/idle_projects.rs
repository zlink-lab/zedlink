//! Frees the memory of projects nobody uses, and restarts a Zed that grew too large anyway.
//!
//! Zed keeps every project it opened loaded until it quits: the file index, language and
//! context servers, agent connections and threads. Projects opened from the phone or by the
//! autopilot pile up over days. Every `POLL` the gateway reads `workspace.list` and unloads
//! (`workspace.close`, Zed `zlink.17` or newer) each loaded project idle for
//! `ZEDLINK_IDLE_PROJECT_HOURS` (default 6, `0` turns it off): not displayed in a window, no
//! thread working or waiting for the user, no running terminal, no unsaved file, no autopilot
//! job for one of its threads due within `JOB_MARGIN_SECONDS`. The bridge checks all of that
//! again before it closes anything. The project stays listed in Zed and on the phone;
//! `workspace.open` or `thread.open` load it back.
//!
//! Safety net: between `NIGHT_START` and `NIGHT_END` local time, a Zed whose process holds more
//! than `ZEDLINK_ZED_MEMORY_LIMIT_GIB` (default 8, `0` turns it off) in RAM and swap is
//! restarted through its unit, once per night, when it has been idle the way `zed_update`
//! requires (no turn running, nothing waiting, no autopilot job due) for `SETTLE`.

use super::zed_control::BridgeState;
use super::*;
use chrono::{Local, NaiveDate, Timelike as _};

const POLL: Duration = Duration::from_secs(5 * 60);
const DEFAULT_IDLE_HOURS: f64 = 6.0;
const DEFAULT_MEMORY_LIMIT_GIB: f64 = 8.0;
/// An autopilot job for one of a project's threads due this soon keeps the project loaded.
const JOB_MARGIN_SECONDS: i64 = 30 * 60;
/// Local hours `[NIGHT_START, NIGHT_END)` in which an oversized idle Zed may be restarted.
const NIGHT_START: u32 = 3;
const NIGHT_END: u32 = 6;
const SETTLE: Duration = Duration::from_secs(10 * 60);

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct Settings {
    /// Unload projects idle this long (seconds); `None` = off.
    pub(super) idle_seconds: Option<u64>,
    /// Restart a Zed above this many bytes (RAM + swap) at night; `None` = off.
    pub(super) memory_limit_bytes: Option<u64>,
}

impl Settings {
    pub(super) fn from_environment() -> Self {
        Self::parse(
            std::env::var("ZEDLINK_IDLE_PROJECT_HOURS").ok().as_deref(),
            std::env::var("ZEDLINK_ZED_MEMORY_LIMIT_GIB")
                .ok()
                .as_deref(),
        )
    }

    fn parse(idle_hours: Option<&str>, memory_limit_gib: Option<&str>) -> Self {
        fn amount(value: Option<&str>, default: f64, name: &str) -> f64 {
            match value.map(str::trim).filter(|value| !value.is_empty()) {
                None => default,
                Some(value) => match value.parse::<f64>() {
                    Ok(number) if number.is_finite() && number >= 0.0 => number,
                    _ => {
                        crate::report!("idle projects: ignoring {name}={value:?}, using {default}");
                        default
                    }
                },
            }
        }
        let hours = amount(idle_hours, DEFAULT_IDLE_HOURS, "ZEDLINK_IDLE_PROJECT_HOURS");
        let gib = amount(
            memory_limit_gib,
            DEFAULT_MEMORY_LIMIT_GIB,
            "ZEDLINK_ZED_MEMORY_LIMIT_GIB",
        );
        Self {
            idle_seconds: (hours > 0.0).then_some((hours * 3600.0) as u64),
            memory_limit_bytes: (gib > 0.0).then_some((gib * 1024.0 * 1024.0 * 1024.0) as u64),
        }
    }
}

#[derive(Debug, PartialEq)]
struct Candidate {
    project_id: String,
    name: String,
    host: String,
    idle_seconds: u64,
}

/// Loaded projects of a `workspace.list` result that may be unloaded: not displayed, nothing
/// running (`busy` empty), idle at least `min_idle_seconds`, no thread in `due_threads`.
/// A bridge without `idle_seconds` (older Zed) yields nothing.
fn unload_candidates(
    list: &Value,
    min_idle_seconds: u64,
    due_threads: &HashSet<String>,
) -> Vec<Candidate> {
    let mut candidates = Vec::new();
    for host in list["hosts"].as_array().into_iter().flatten() {
        for project in host["projects"].as_array().into_iter().flatten() {
            let Some(idle_seconds) = project["idle_seconds"].as_u64() else {
                continue;
            };
            let Some(project_id) = project["project_id"].as_str() else {
                continue;
            };
            let has_due_job = project["threads"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|thread| thread["thread_id"].as_str())
                .any(|thread_id| due_threads.contains(thread_id));
            if project["loaded"] == true
                && project["displayed"] != true
                && project["busy"].is_null()
                && idle_seconds >= min_idle_seconds
                && !has_due_job
            {
                candidates.push(Candidate {
                    project_id: project_id.to_owned(),
                    name: project["name"].as_str().unwrap_or(project_id).to_owned(),
                    host: host["label"].as_str().unwrap_or_default().to_owned(),
                    idle_seconds,
                });
            }
        }
    }
    candidates
}

/// Resident plus swapped memory of a process, in bytes.
fn process_memory(pid: i32) -> Option<u64> {
    let status = fs::read_to_string(format!("/proc/{pid}/status")).ok()?;
    let kib = |field: &str| {
        status
            .lines()
            .find_map(|line| line.strip_prefix(field))
            .and_then(|rest| rest.split_whitespace().next())
            .and_then(|value| value.parse::<u64>().ok())
    };
    Some((kib("VmRSS:")? + kib("VmSwap:").unwrap_or(0)) * 1024)
}

fn gib(bytes: u64) -> f64 {
    bytes as f64 / (1024.0 * 1024.0 * 1024.0)
}

fn request(method: &str, params: Value) -> Value {
    json!({"version": 1, "request_id": Uuid::new_v4().to_string(), "method": method, "params": params})
}

#[derive(Default)]
struct NightRestart {
    idle_since: Option<Instant>,
    done_on: Option<NaiveDate>,
}

impl Gateway {
    pub(super) async fn idle_projects_loop(&self) {
        let settings = Settings::from_environment();
        if settings.idle_seconds.is_none() && settings.memory_limit_bytes.is_none() {
            crate::report!("idle projects: off");
            return;
        }
        crate::report!(
            "idle projects: unload after {}, restart Zed above {} at night",
            settings
                .idle_seconds
                .map_or("never".to_owned(), |seconds| format!(
                    "{:.1} h",
                    seconds as f64 / 3600.0
                )),
            settings
                .memory_limit_bytes
                .map_or("never".to_owned(), |bytes| format!("{:.1} GiB", gib(bytes))),
        );
        let mut night = HashMap::<String, NightRestart>::new();
        let mut interval = tokio::time::interval(POLL);
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            interval.tick().await;
            for target in self.0.targets.clone() {
                if self.restart_in_progress(&target.id) {
                    continue;
                }
                let check = self.check_bridge(&target).await;
                if check.state != BridgeState::Up {
                    night.remove(&target.id);
                    continue;
                }
                if let Some(min_idle_seconds) = settings.idle_seconds
                    && let Err(error) = self.unload_idle_projects(&target, min_idle_seconds).await
                {
                    crate::report!("idle projects: {}: {error:#}", target.id);
                }
                if let Some(limit) = settings.memory_limit_bytes {
                    let state = night.entry(target.id.clone()).or_default();
                    self.restart_oversized_zed(&target, check, limit, state)
                        .await;
                }
            }
        }
    }

    async fn unload_idle_projects(
        &self,
        target: &ProbeTarget,
        min_idle_seconds: u64,
    ) -> Result<()> {
        let info = self
            .probe(Some(&target.id), &request("instance.info", json!({})))
            .await?;
        let info = &info["result"];
        let supported = info["capabilities"]
            .as_array()
            .is_some_and(|capabilities| capabilities.iter().any(|name| name == "workspace.close"));
        if !supported {
            return Ok(());
        }
        let instance = json!({"instance_id": info["instance_id"], "epoch": info["epoch"]});
        let list = self
            .probe(
                Some(&target.id),
                &request("workspace.list", instance.clone()),
            )
            .await?;
        let due_threads = {
            let now = now_seconds();
            self.0
                .persisted
                .lock()
                .await
                .autopilot
                .jobs
                .iter()
                .filter(|job| job.target_id == target.id && job.at - now < JOB_MARGIN_SECONDS)
                .map(|job| job.thread_id.clone())
                .collect::<HashSet<_>>()
        };
        for candidate in unload_candidates(&list["result"], min_idle_seconds, &due_threads) {
            let mut params = instance.clone();
            params["project_id"] = json!(candidate.project_id);
            params["min_idle_seconds"] = json!(min_idle_seconds);
            let response = self
                .probe(Some(&target.id), &request("workspace.close", params))
                .await?;
            let result = &response["result"];
            let label = format!("{} ({})", candidate.name, candidate.host);
            if result["closed"] == true {
                crate::report!(
                    "idle projects: unloaded {label}, idle {:.1} h",
                    candidate.idle_seconds as f64 / 3600.0
                );
            } else if let Some(code) = response["error"]["code"].as_str() {
                crate::report!("idle projects: {label} not unloaded: {code}");
            } else if result["reason"] != "recently_used" {
                crate::report!("idle projects: {label} kept: {}", result["reason"]);
            }
        }
        Ok(())
    }

    async fn restart_oversized_zed(
        &self,
        target: &ProbeTarget,
        check: zed_control::BridgeCheck,
        limit: u64,
        state: &mut NightRestart,
    ) {
        let Some(unit) = target.zed_unit.clone() else {
            return;
        };
        let now = Local::now();
        let memory = check.pid.and_then(process_memory).unwrap_or(0);
        if memory < limit
            || !(NIGHT_START..NIGHT_END).contains(&now.hour())
            || state.done_on == Some(now.date_naive())
        {
            state.idle_since = None;
            return;
        }
        if let Some(blocker) = self.update_blocker(target).await {
            if state.idle_since.take().is_some() {
                crate::report!(
                    "idle projects: Zed holds {:.1} GiB, restart waits: {blocker}",
                    gib(memory)
                );
            }
            return;
        }
        if state.idle_since.get_or_insert_with(Instant::now).elapsed() < SETTLE {
            return;
        }
        {
            let Ok(mut restarts) = self.0.zed_restarts.lock() else {
                return;
            };
            if !restarts.insert(target.id.clone()) {
                return;
            }
        }
        state.idle_since = None;
        state.done_on = Some(now.date_naive());
        crate::report!(
            "idle projects: restarting {unit}: Zed holds {:.1} GiB, over {:.1} GiB",
            gib(memory),
            gib(limit)
        );
        let outcome = self.restart_zed(target, &unit, check).await;
        if let Ok(mut restarts) = self.0.zed_restarts.lock() {
            restarts.remove(&target.id);
        }
        let (title, body) = match &outcome {
            Ok(()) => {
                crate::report!("idle projects: restarted {unit}");
                (
                    "Zed перезапущен ночью".to_owned(),
                    format!(
                        "Занимал {:.1} ГБ памяти, все треды стояли. Чаты загрузятся при открытии.",
                        gib(memory)
                    ),
                )
            }
            Err(error) => {
                crate::report!("idle projects: restart of {unit} failed: {error:#}");
                (
                    "Zed не перезапустился".to_owned(),
                    format!(
                        "Ночной перезапуск (Zed занимал {:.1} ГБ) не удался. Нужна проверка на компьютере.",
                        gib(memory)
                    ),
                )
            }
        };
        self.notify_all(&PushMessage {
            title,
            subtitle: Some(target.label.clone()),
            body,
            event: NotificationEvent::ZedUpdate,
            target_id: target.id.clone(),
            thread_id: String::new(),
            instance_id: String::new(),
            epoch: String::new(),
            project_id: None,
            host_id: None,
            entry_index: None,
        })
        .await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn project(id: &str, extra: Value) -> Value {
        let mut value = json!({
            "project_id": id, "name": id, "loaded": true, "displayed": false,
            "idle_seconds": 30_000, "busy": null,
            "threads": [{"thread_id": format!("{id}-thread")}],
        });
        for (key, field) in extra.as_object().unwrap() {
            value[key] = field.clone();
        }
        value
    }

    fn ids(candidates: &[Candidate]) -> Vec<&str> {
        candidates
            .iter()
            .map(|candidate| candidate.project_id.as_str())
            .collect()
    }

    #[test]
    fn picks_only_idle_unused_projects() {
        let list = json!({"hosts": [
            {"label": "This computer", "projects": [
                project("idle", json!({})),
                project("shown", json!({"displayed": true})),
                project("working", json!({"busy": "thread_running"})),
                project("recent", json!({"idle_seconds": 600})),
                project("closed", json!({"loaded": false, "idle_seconds": null})),
            ]},
            {"label": "hotbot2", "projects": [
                project("remote", json!({})),
                project("old-bridge", json!({"idle_seconds": null})),
            ]},
        ]});
        let candidates = unload_candidates(&list, 21_600, &HashSet::new());
        assert_eq!(ids(&candidates), ["idle", "remote"]);
        assert_eq!(candidates[1].host, "hotbot2");
        assert_eq!(candidates[1].idle_seconds, 30_000);
    }

    #[test]
    fn a_due_autopilot_job_keeps_its_project() {
        let list = json!({"hosts": [{"label": "h", "projects": [
            project("a", json!({})),
            project("b", json!({})),
        ]}]});
        let due = HashSet::from(["b-thread".to_owned()]);
        assert_eq!(ids(&unload_candidates(&list, 21_600, &due)), ["a"]);
    }

    #[test]
    fn settings_default_and_off() {
        assert_eq!(
            Settings::parse(None, None),
            Settings {
                idle_seconds: Some(6 * 3600),
                memory_limit_bytes: Some(8 * 1024 * 1024 * 1024),
            }
        );
        assert_eq!(
            Settings::parse(Some("0"), Some("0")),
            Settings {
                idle_seconds: None,
                memory_limit_bytes: None,
            }
        );
        assert_eq!(
            Settings::parse(Some("1.5"), Some("bad")).idle_seconds,
            Some(5400)
        );
        assert_eq!(
            Settings::parse(Some("-2"), None).idle_seconds,
            Some(6 * 3600)
        );
    }

    #[test]
    fn reads_process_memory() {
        let memory = process_memory(std::process::id() as i32).unwrap();
        assert!(memory > 0);
    }
}
