//! Machine load history (`metrics.hosts`, `metrics.history`): CPU, memory, swap and free disk
//! space of the gateway host and of the SSH hosts Zed knows (`workspace.list`).
//!
//! One fixed read-only script is run locally (`sh -s`) or over `ssh … sh -s`, the same way for
//! both; nothing from the phone ever reaches a shell. Samples are taken once a minute and kept
//! for 30 days in the history database.

use super::*;
use rusqlite::{Connection, OptionalExtension, params};
use std::process::Stdio;

const SAMPLE_PERIOD: Duration = Duration::from_secs(60);
const SAMPLE_TIMEOUT: Duration = Duration::from_secs(20);
const DISCOVERY_PERIOD: Duration = Duration::from_secs(600);
/// An unreachable SSH host is retried with a doubling pause, so a server that refuses the key
/// is not hit every minute.
const MAX_BACKOFF: Duration = Duration::from_secs(3600);
const RETENTION_SECONDS: i64 = 30 * 86_400;
const MAX_SSH_HOSTS: usize = 16;
const MAX_OUTPUT: usize = 64 * 1024;
const MAX_DISKS: usize = 8;
const MAX_POINTS: i64 = 240;
const LOCAL_HOST: &str = "local";

const SCRIPT: &str = "LC_ALL=C; export LC_ALL
echo '#stat'; head -n 1 /proc/stat
echo '#cpus'; getconf _NPROCESSORS_ONLN
echo '#load'; cat /proc/loadavg
echo '#mem'; cat /proc/meminfo
echo '#name'; uname -n
echo '#df'; df -P -T -k -l 2>/dev/null
exit 0
";

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub(super) struct Disk {
    pub(super) mount: String,
    pub(super) total: u64,
    pub(super) used: u64,
    pub(super) available: u64,
}

/// Counters of the first `/proc/stat` line; CPU load is the busy share between two readings.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct CpuTimes {
    pub(super) busy: u64,
    pub(super) total: u64,
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct Reading {
    pub(super) name: String,
    pub(super) cpu: Option<CpuTimes>,
    pub(super) cpus: u64,
    pub(super) load1: f64,
    /// Bytes.
    pub(super) mem_used: u64,
    pub(super) mem_total: u64,
    pub(super) swap_used: u64,
    pub(super) swap_total: u64,
    /// Root first.
    pub(super) disks: Vec<Disk>,
}

fn cpu_times(line: &str) -> Option<CpuTimes> {
    let mut fields = line.split_whitespace();
    if fields.next() != Some("cpu") {
        return None;
    }
    // user nice system idle iowait irq softirq steal; guest time is already inside user.
    let values = fields
        .take(8)
        .map(|value| value.parse::<u64>().ok())
        .collect::<Option<Vec<_>>>()?;
    if values.len() < 4 {
        return None;
    }
    let total = values.iter().sum::<u64>();
    let idle = values[3] + values.get(4).copied().unwrap_or(0);
    Some(CpuTimes {
        busy: total.saturating_sub(idle),
        total,
    })
}

pub(super) fn cpu_percent(previous: CpuTimes, current: CpuTimes) -> Option<f64> {
    let total = current.total.checked_sub(previous.total)?;
    // A reboot resets the counters.
    let busy = current.busy.checked_sub(previous.busy)?;
    (total > 0).then(|| (busy as f64 * 100.0 / total as f64).clamp(0.0, 100.0))
}

/// One `df -P -T -k` line, or `None` for pseudo, image and boot file systems.
fn disk_line(line: &str) -> Option<(String, Disk)> {
    let fields = line.split_whitespace().collect::<Vec<_>>();
    if fields.len() < 7 {
        return None;
    }
    let (device, kind) = (fields[0], fields[1]);
    if matches!(
        kind,
        "tmpfs" | "devtmpfs" | "squashfs" | "overlay" | "efivarfs" | "ramfs" | "iso9660"
    ) {
        return None;
    }
    let kib = |index: usize| fields[index].parse::<u64>().ok().map(|v| v * 1024);
    let (total, used, available) = (kib(2)?, kib(3)?, kib(4)?);
    let mount = fields[6..].join(" ");
    let system = ["/boot", "/snap", "/run", "/dev", "/sys", "/proc"]
        .iter()
        .any(|prefix| {
            mount
                .strip_prefix(prefix)
                .is_some_and(|rest| rest.is_empty() || rest.starts_with('/'))
        });
    // Removable media under /run/media are real disks.
    if total == 0 || (system && !mount.starts_with("/run/media/")) {
        return None;
    }
    Some((
        device.to_owned(),
        Disk {
            mount,
            total,
            used,
            available,
        },
    ))
}

pub(super) fn parse_reading(output: &str) -> Option<Reading> {
    let mut section = "";
    let mut reading = Reading {
        name: String::new(),
        cpu: None,
        cpus: 0,
        load1: 0.0,
        mem_used: 0,
        mem_total: 0,
        swap_used: 0,
        swap_total: 0,
        disks: Vec::new(),
    };
    let (mut available, mut swap_free) = (None, 0);
    // Device → position in `disks`.
    let mut devices = HashMap::<String, usize>::new();
    for line in output.lines() {
        if let Some(name) = line.strip_prefix('#') {
            section = name;
            continue;
        }
        match section {
            "stat" => reading.cpu = reading.cpu.or_else(|| cpu_times(line)),
            "cpus" => reading.cpus = line.trim().parse().unwrap_or(0),
            "load" => {
                reading.load1 = line
                    .split_whitespace()
                    .next()
                    .and_then(|value| value.parse::<f64>().ok())
                    .filter(|value| value.is_finite())
                    .unwrap_or(0.0);
            }
            "mem" => {
                let mut fields = line.split_whitespace();
                let key = fields.next().unwrap_or("");
                let Some(bytes) = fields
                    .next()
                    .and_then(|value| value.parse::<u64>().ok())
                    .map(|kib| kib.saturating_mul(1024))
                else {
                    continue;
                };
                match key {
                    "MemTotal:" => reading.mem_total = bytes,
                    "MemAvailable:" => available = Some(bytes),
                    "SwapTotal:" => reading.swap_total = bytes,
                    "SwapFree:" => swap_free = bytes,
                    _ => {}
                }
            }
            "name" => reading.name = line.trim().chars().take(64).collect(),
            "df" => {
                // Bind mounts and btrfs subvolumes repeat a device; the shortest mount wins.
                if let Some((device, disk)) = disk_line(line) {
                    match devices.get(&device) {
                        Some(&index) => {
                            if disk.mount.len() < reading.disks[index].mount.len() {
                                reading.disks[index] = disk;
                            }
                        }
                        None => {
                            devices.insert(device, reading.disks.len());
                            reading.disks.push(disk);
                        }
                    }
                }
            }
            _ => {}
        }
    }
    let available = available?;
    if reading.mem_total == 0 {
        return None;
    }
    reading.mem_used = reading.mem_total.saturating_sub(available);
    reading.swap_used = reading.swap_total.saturating_sub(swap_free);
    reading
        .disks
        .sort_by_key(|disk| (disk.mount != "/", std::cmp::Reverse(disk.total)));
    reading.disks.truncate(MAX_DISKS);
    Some(reading)
}

/// Where to connect for a Zed SSH host.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct SshDestination {
    pub(super) destination: String,
    pub(super) port: Option<u16>,
}

/// Parses Zed's `[user@]host[:port]` (IPv6 hosts in brackets). Anything that could be read as
/// an ssh option or contains other characters is refused.
pub(super) fn ssh_destination(connection: &str) -> Option<SshDestination> {
    if connection.is_empty() || connection.len() > 255 {
        return None;
    }
    let (user, rest) = match connection.rsplit_once('@') {
        Some((user, rest)) => (Some(user), rest),
        None => (None, connection),
    };
    let (host, port) = if let Some(bracketed) = rest.strip_prefix('[') {
        let (host, tail) = bracketed.split_once(']')?;
        host.parse::<std::net::Ipv6Addr>().ok()?;
        let port = match tail {
            "" => None,
            _ => Some(tail.strip_prefix(':')?.parse::<u16>().ok()?),
        };
        (host, port)
    } else {
        let (host, port) = match rest.split_once(':') {
            Some((host, port)) => (host, Some(port.parse::<u16>().ok()?)),
            None => (rest, None),
        };
        let plain = !host.is_empty()
            && !host.starts_with('-')
            && host
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'-' | b'_'));
        if !plain {
            return None;
        }
        (host, port)
    };
    let destination = match user {
        Some(user) => {
            let plain = !user.is_empty()
                && !user.starts_with('-')
                && user.bytes().all(|byte| {
                    byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'-' | b'_' | b'\\')
                });
            if !plain {
                return None;
            }
            format!("{user}@{host}")
        }
        None => host.to_owned(),
    };
    Some(SshDestination { destination, port })
}

pub(super) fn sampler_command(ssh: Option<&SshDestination>) -> tokio::process::Command {
    let Some(ssh) = ssh else {
        let mut command = tokio::process::Command::new("sh");
        command.arg("-s");
        return command;
    };
    let mut command = tokio::process::Command::new("ssh");
    command.args([
        "-T",
        "-o",
        "BatchMode=yes",
        "-o",
        "ConnectTimeout=8",
        "-o",
        "ClearAllForwardings=yes",
        "-o",
        "ForwardAgent=no",
    ]);
    // One connection is reused between samples instead of a new login every minute.
    if let Some(runtime) = std::env::var_os("XDG_RUNTIME_DIR") {
        let path = Path::new(&runtime).join("zlink-ssh-%C");
        // `%C` expands to 40 characters; Unix socket paths are limited to about 104.
        if path.as_os_str().len() + 38 < 100 {
            command.args(["-o", "ControlMaster=auto", "-o", "ControlPersist=180", "-o"]);
            command.arg(format!("ControlPath={}", path.display()));
        }
    }
    if let Some(port) = ssh.port {
        command.arg("-p").arg(port.to_string());
    }
    command.arg("--").arg(&ssh.destination).args(["sh", "-s"]);
    command
}

/// Runs the script; the error is a short code that is safe to show on the phone.
async fn read_host(ssh: Option<&SshDestination>) -> Result<Reading, &'static str> {
    let mut command = sampler_command(ssh);
    command
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    let work = async {
        let mut child = command.spawn().map_err(|_| "SPAWN_FAILED")?;
        let mut stdin = child.stdin.take().ok_or("SPAWN_FAILED")?;
        // A failed write means the command already exited; its status says why.
        stdin.write_all(SCRIPT.as_bytes()).await.ok();
        drop(stdin);
        let mut output = Vec::new();
        child
            .stdout
            .take()
            .ok_or("SPAWN_FAILED")?
            .take(MAX_OUTPUT as u64)
            .read_to_end(&mut output)
            .await
            .map_err(|_| "READ_FAILED")?;
        let status = child.wait().await.map_err(|_| "READ_FAILED")?;
        if status.code() == Some(255) && ssh.is_some() {
            return Err("SSH_FAILED");
        }
        parse_reading(&String::from_utf8_lossy(&output)).ok_or("UNSUPPORTED_HOST")
    };
    tokio::time::timeout(SAMPLE_TIMEOUT, work)
        .await
        .unwrap_or(Err("TIMEOUT"))
}

#[derive(Clone, Debug)]
struct KnownHost {
    id: String,
    label: String,
    ssh: Option<SshDestination>,
}

/// SSH hosts of a `workspace.list` result.
fn discovered_hosts(result: &Value) -> Vec<(String, String)> {
    result["hosts"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|host| host["kind"] == "ssh")
        .filter_map(|host| {
            let id = host["host_id"].as_str()?;
            let connection = id.strip_prefix("ssh:")?;
            ssh_destination(connection)?;
            let label = nonempty(&host["label"]).unwrap_or(connection);
            Some((id.to_owned(), truncate_chars(label, 64)))
        })
        .collect()
}

// MARK: Database

fn sql(value: u64) -> i64 {
    i64::try_from(value).unwrap_or(i64::MAX)
}

/// `listed`: the host is sampled (the local one, and SSH hosts Zed currently knows).
fn upsert_host(connection: &Connection, id: &str, label: &str) -> rusqlite::Result<()> {
    connection.execute(
        "INSERT INTO metric_hosts (host, label, listed, error, disks)
         VALUES (?1, ?2, 1, '', '[]')
         ON CONFLICT(host) DO UPDATE SET label = ?2, listed = 1",
        params![id, label],
    )?;
    Ok(())
}

/// Takes over the SSH hosts Zed reported. Only a `complete` answer (every Zed replied) may stop
/// sampling a host that is missing from it.
fn store_discovered(
    connection: &Connection,
    found: &[(String, String)],
    complete: bool,
) -> rusqlite::Result<()> {
    let transaction = connection.unchecked_transaction()?;
    if complete {
        transaction.execute(
            "UPDATE metric_hosts SET listed = 0 WHERE host LIKE 'ssh:%'",
            [],
        )?;
    }
    for (id, label) in found {
        upsert_host(&transaction, id, label)?;
    }
    transaction.commit()
}

pub(super) fn insert_sample(
    connection: &Connection,
    host: &str,
    at: i64,
    cpu: Option<f64>,
    reading: &Reading,
) -> rusqlite::Result<()> {
    let root = reading.disks.first();
    connection.execute(
        "INSERT OR REPLACE INTO host_metrics
            (host, at, cpu, load1, cpus, mem_used, mem_total, swap_used, swap_total,
             disk_used, disk_total, disk_available)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
        params![
            host,
            at,
            cpu,
            reading.load1,
            sql(reading.cpus),
            sql(reading.mem_used),
            sql(reading.mem_total),
            sql(reading.swap_used),
            sql(reading.swap_total),
            root.map(|disk| sql(disk.used)),
            root.map(|disk| sql(disk.total)),
            root.map(|disk| sql(disk.available)),
        ],
    )?;
    let disks = serde_json::to_string(&reading.disks).unwrap_or_else(|_| "[]".into());
    connection.execute(
        "UPDATE metric_hosts SET error = '', disks = ?2 WHERE host = ?1",
        params![host, disks],
    )?;
    Ok(())
}

/// Drops samples past retention, then hosts that have none left and Zed no longer lists.
fn prune_metrics(connection: &Connection, now: i64) -> rusqlite::Result<()> {
    let cutoff = now - RETENTION_SECONDS;
    connection.execute("DELETE FROM host_metrics WHERE at < ?1", [cutoff])?;
    connection.execute(
        "DELETE FROM metric_hosts WHERE listed = 0
           AND host NOT IN (SELECT DISTINCT host FROM host_metrics)",
        [],
    )?;
    Ok(())
}

/// Hosts to sample besides the local one.
pub(super) fn stored_ssh_hosts(connection: &Connection) -> rusqlite::Result<Vec<(String, String)>> {
    connection
        .prepare(
            "SELECT host, label FROM metric_hosts WHERE listed = 1 AND host LIKE 'ssh:%'
             ORDER BY host LIMIT ?1",
        )?
        .query_map([MAX_SSH_HOSTS as i64], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect()
}

/// `column / total` in percent; `NULL` when the host has no such resource.
fn share(used: &str, total: &str) -> String {
    format!("CASE WHEN {total} > 0 THEN {used} * 100.0 / {total} END")
}

pub(super) fn history(
    connection: &Connection,
    host: &str,
    since: i64,
    bucket: i64,
) -> rusqlite::Result<Value> {
    let mem = share("mem_used", "mem_total");
    let swap = share("swap_used", "swap_total");
    let mut statement = connection.prepare(&format!(
        "SELECT (at / ?3) * ?3 AS slot, AVG(cpu), MAX(cpu), AVG(load1),
                AVG({mem}), MAX({mem}), AVG({swap}), MAX({swap}),
                MIN(disk_available), MAX(disk_total)
         FROM host_metrics WHERE host = ?1 AND at >= ?2 GROUP BY slot ORDER BY slot"
    ))?;
    let points = statement
        .query_map(params![host, since, bucket], |row| {
            Ok(json!({
                "at": row.get::<_, i64>(0)?,
                "cpu": row.get::<_, Option<f64>>(1)?,
                "cpu_max": row.get::<_, Option<f64>>(2)?,
                "load1": row.get::<_, Option<f64>>(3)?,
                "mem": row.get::<_, Option<f64>>(4)?,
                "mem_max": row.get::<_, Option<f64>>(5)?,
                "swap": row.get::<_, Option<f64>>(6)?,
                "swap_max": row.get::<_, Option<f64>>(7)?,
                "disk_available": row.get::<_, Option<i64>>(8)?,
                "disk_total": row.get::<_, Option<i64>>(9)?,
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"host_id": host, "bucket_seconds": bucket, "points": points}))
}

/// Every host with its latest sample.
pub(super) fn latest(connection: &Connection) -> rusqlite::Result<Value> {
    let hosts = connection
        .prepare(
            "SELECT host, label, error, disks FROM metric_hosts
             ORDER BY host != 'local', label, host",
        )?
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
            ))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut rows = Vec::with_capacity(hosts.len());
    let mut statement = connection.prepare(
        "SELECT at, cpu, load1, cpus, mem_used, mem_total, swap_used, swap_total
         FROM host_metrics WHERE host = ?1 ORDER BY at DESC LIMIT 1",
    )?;
    for (host, label, error, disks) in hosts {
        let mut row = json!({
            "host_id": host,
            "kind": if host == LOCAL_HOST { "local" } else { "ssh" },
            "label": label,
            "error": (!error.is_empty()).then_some(error),
            "disks": serde_json::from_str::<Value>(&disks).unwrap_or_else(|_| json!([])),
        });
        let sample = statement
            .query_row([&host], |sample| {
                Ok(json!({
                    "sampled_at": sample.get::<_, i64>(0)?,
                    "cpu_percent": sample.get::<_, Option<f64>>(1)?,
                    "load1": sample.get::<_, f64>(2)?,
                    "cpus": sample.get::<_, i64>(3)?,
                    "mem_used": sample.get::<_, i64>(4)?,
                    "mem_total": sample.get::<_, i64>(5)?,
                    "swap_used": sample.get::<_, i64>(6)?,
                    "swap_total": sample.get::<_, i64>(7)?,
                }))
            })
            .optional()?;
        if let (Some(row), Some(Value::Object(sample))) = (row.as_object_mut(), sample) {
            row.extend(sample);
        }
        rows.push(row);
    }
    Ok(json!({ "hosts": rows }))
}

fn ssh_enabled() -> bool {
    std::env::var("ZEDLINK_METRICS_SSH").map_or(true, |value| value.trim() != "0")
}

impl Gateway {
    /// Asks every reachable Zed which SSH hosts it knows; false when none answered.
    async fn discover_ssh_hosts(&self) -> bool {
        let mut found = Vec::new();
        let mut answered = 0;
        for target in &self.0.targets {
            // A closed or older Zed is simply "no answer"; the stored hosts stay.
            let info = json!({"version": 1, "request_id": Uuid::new_v4().to_string(),
                "method": "instance.info", "params": {}});
            let Ok(info) = self.probe_native(Some(&target.id), &info).await else {
                continue;
            };
            let list = json!({"version": 1, "request_id": Uuid::new_v4().to_string(),
                "method": "workspace.list", "params": {
                    "instance_id": info["result"]["instance_id"],
                    "epoch": info["result"]["epoch"]}});
            if let Ok(list) = self.probe_native(Some(&target.id), &list).await
                && list["result"]["hosts"].is_array()
            {
                answered += 1;
                found.extend(discovered_hosts(&list["result"]));
            }
        }
        if answered == 0 {
            return false;
        }
        let complete = answered == self.0.targets.len();
        self.0
            .database
            .run(move |connection| store_discovered(connection, &found, complete))
            .await;
        true
    }

    async fn sample_host(&self, host: &KnownHost, previous: Option<CpuTimes>) -> Option<CpuTimes> {
        let outcome = read_host(host.ssh.as_ref()).await;
        let now = now_seconds();
        let id = host.id.clone();
        match outcome {
            Ok(reading) => {
                let cpu = previous
                    .zip(reading.cpu)
                    .and_then(|(previous, current)| cpu_percent(previous, current));
                let times = reading.cpu;
                // The local machine is named by its own host name.
                let label = if host.ssh.is_none() && !reading.name.is_empty() {
                    reading.name.clone()
                } else {
                    host.label.clone()
                };
                let local = host.ssh.is_none();
                self.0
                    .database
                    .run(move |connection| {
                        if local {
                            upsert_host(connection, &id, &label)?;
                        }
                        insert_sample(connection, &id, now, cpu, &reading)
                    })
                    .await;
                times
            }
            Err(code) => {
                self.0
                    .database
                    .run(move |connection| {
                        connection.execute(
                            "UPDATE metric_hosts SET error = ?2 WHERE host = ?1",
                            params![id, code],
                        )
                    })
                    .await;
                None
            }
        }
    }

    pub(super) async fn metrics_sampler(&self) {
        let mut interval = tokio::time::interval(SAMPLE_PERIOD);
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let mut counters = HashMap::<String, CpuTimes>::new();
        let mut backoff = HashMap::<String, (Instant, Duration)>::new();
        let mut discovered_at: Option<Instant> = None;
        let mut pruned_at: Option<Instant> = None;
        loop {
            interval.tick().await;
            let mut hosts = vec![KnownHost {
                id: LOCAL_HOST.into(),
                label: "Gateway".into(),
                ssh: None,
            }];
            if ssh_enabled() {
                // Retried every minute until a Zed has answered.
                if discovered_at.is_none_or(|at| at.elapsed() >= DISCOVERY_PERIOD)
                    && self.discover_ssh_hosts().await
                {
                    discovered_at = Some(Instant::now());
                }
                let stored = self.0.database.run(stored_ssh_hosts).await;
                hosts.extend(
                    stored
                        .unwrap_or_default()
                        .into_iter()
                        .filter_map(|(id, label)| {
                            let ssh = ssh_destination(id.strip_prefix("ssh:")?)?;
                            Some(KnownHost {
                                id,
                                label,
                                ssh: Some(ssh),
                            })
                        }),
                );
            }
            let mut running = JoinSet::new();
            for host in hosts {
                if backoff
                    .get(&host.id)
                    .is_some_and(|(retry_at, _)| Instant::now() < *retry_at)
                {
                    continue;
                }
                let state = self.clone();
                let previous = counters.get(&host.id).copied();
                running.spawn(async move {
                    let times = state.sample_host(&host, previous).await;
                    (host.id, times)
                });
            }
            while let Some(finished) = running.join_next().await {
                let Ok((id, times)) = finished else {
                    continue;
                };
                match times {
                    Some(times) => {
                        backoff.remove(&id);
                        counters.insert(id, times);
                    }
                    None => {
                        counters.remove(&id);
                        let pause = backoff
                            .get(&id)
                            .map_or(SAMPLE_PERIOD, |(_, pause)| (*pause * 2).min(MAX_BACKOFF));
                        backoff.insert(id, (Instant::now() + pause, pause));
                    }
                }
            }
            if pruned_at.is_none_or(|at| at.elapsed() >= Duration::from_secs(3600)) {
                pruned_at = Some(Instant::now());
                let now = now_seconds();
                self.0
                    .database
                    .run(move |connection| prune_metrics(connection, now))
                    .await;
            }
        }
    }

    /// `metrics.hosts` and `metrics.history`.
    pub(super) async fn metrics_rpc(
        &self,
        method: &str,
        params: &Value,
    ) -> (StatusCode, Result<Value, Value>) {
        let result = match method {
            "metrics.hosts" => self.0.database.run(latest).await,
            "metrics.history" => {
                let host = params["host_id"]
                    .as_str()
                    .filter(|host| !host.is_empty() && host.len() <= 300);
                let hours = match &params["hours"] {
                    Value::Null => Some(24),
                    value => value.as_i64().filter(|hours| (1..=720).contains(hours)),
                };
                let (Some(host), Some(hours)) = (host, hours) else {
                    return (
                        StatusCode::BAD_REQUEST,
                        Err(json!({"code": "INVALID_REQUEST"})),
                    );
                };
                let host = host.to_owned();
                let span = hours * 3600;
                let bucket = (span / MAX_POINTS).max(SAMPLE_PERIOD.as_secs() as i64);
                let since = now_seconds() - span;
                self.0
                    .database
                    .run(move |connection| history(connection, &host, since, bucket))
                    .await
            }
            _ => {
                return (
                    StatusCode::FORBIDDEN,
                    Err(json!({"code": "UNSUPPORTED_CAPABILITY"})),
                );
            }
        };
        match result {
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

    const OUTPUT: &str = "#stat
cpu  100 0 50 800 50 0 0 0 0 0
#cpus
8
#load
1.50 1.00 0.50 2/900 123
#mem
MemTotal:       16000 kB
MemFree:         1000 kB
MemAvailable:    4000 kB
SwapTotal:       8000 kB
SwapFree:        6000 kB
#name
laptop
#df
Filesystem     Type  1024-blocks  Used Available Capacity Mounted on
tmpfs          tmpfs        1000     0      1000       0% /dev/shm
/dev/sdb1      ext4         9000  1000      8000      12% /data disk
/dev/sda2      btrfs        5000  4000      1000      80% /home
/dev/sda2      btrfs        5000  4000      1000      80% /
/dev/sda1      vfat          500   100       400      20% /boot/efi
";

    #[test]
    fn parses_the_script_output() {
        let reading = parse_reading(OUTPUT).unwrap();
        assert_eq!(reading.name, "laptop");
        assert_eq!(reading.cpus, 8);
        assert_eq!(reading.load1, 1.5);
        assert_eq!(reading.mem_total, 16000 * 1024);
        assert_eq!(reading.mem_used, 12000 * 1024);
        assert_eq!(reading.swap_used, 2000 * 1024);
        assert_eq!(
            reading.cpu,
            Some(CpuTimes {
                busy: 150,
                total: 1000
            })
        );
        let mounts = reading
            .disks
            .iter()
            .map(|disk| disk.mount.as_str())
            .collect::<Vec<_>>();
        assert_eq!(mounts, ["/", "/data disk"]);
        assert!(parse_reading("#stat\n").is_none());
    }

    #[test]
    fn cpu_load_is_the_busy_share_between_readings() {
        let first = CpuTimes {
            busy: 100,
            total: 1000,
        };
        let second = CpuTimes {
            busy: 150,
            total: 1200,
        };
        assert_eq!(cpu_percent(first, second), Some(25.0));
        // Counters restart after a reboot.
        assert_eq!(cpu_percent(second, first), None);
        assert_eq!(cpu_percent(first, first), None);
    }

    #[test]
    fn ssh_destinations_never_become_options() {
        let parsed = ssh_destination("dev@build.local:2222").unwrap();
        assert_eq!(parsed.destination, "dev@build.local");
        assert_eq!(parsed.port, Some(2222));
        assert_eq!(ssh_destination("gpu").unwrap().port, None);
        assert_eq!(
            ssh_destination("root@[fe80::1]:22").unwrap().destination,
            "root@fe80::1"
        );
        for bad in [
            "",
            "-oProxyCommand=x",
            "user@-host",
            "-l@host",
            "host name",
            "host;id",
            "host:port",
            "a@b@host",
        ] {
            assert_eq!(ssh_destination(bad), None, "{bad}");
        }
    }

    #[test]
    fn only_ssh_hosts_are_discovered() {
        let found = discovered_hosts(&json!({"hosts": [
            {"host_id": "local", "kind": "local", "label": "This computer"},
            {"host_id": "ssh:dev@gpu", "kind": "ssh", "label": "GPU box"},
            {"host_id": "ssh:-bad", "kind": "ssh", "label": "x"},
        ]}));
        assert_eq!(found, [("ssh:dev@gpu".to_owned(), "GPU box".to_owned())]);
    }

    #[test]
    fn samples_are_bucketed_and_expire_after_thirty_days() {
        let mut connection = Connection::open_in_memory().unwrap();
        db::migrate(&mut connection).unwrap();
        let reading = parse_reading(OUTPUT).unwrap();
        let now = 100 * 86_400;
        upsert_host(&connection, "local", "laptop").unwrap();
        insert_sample(&connection, "local", now - 31 * 86_400, None, &reading).unwrap();
        insert_sample(&connection, "local", now - 120, Some(10.0), &reading).unwrap();
        insert_sample(&connection, "local", now - 60, Some(30.0), &reading).unwrap();
        prune_metrics(&connection, now).unwrap();

        let result = history(&connection, "local", 0, 600).unwrap();
        let points = result["points"].as_array().unwrap();
        assert_eq!(points.len(), 1);
        assert_eq!(points[0]["cpu"], 20.0);
        assert_eq!(points[0]["cpu_max"], 30.0);
        assert_eq!(points[0]["mem"], 75.0);
        assert_eq!(points[0]["swap"], 25.0);
        assert_eq!(points[0]["disk_available"], 1000 * 1024);

        let hosts = latest(&connection).unwrap();
        assert_eq!(hosts["hosts"][0]["cpu_percent"], 30.0);
        assert_eq!(hosts["hosts"][0]["sampled_at"], now - 60);
        assert_eq!(hosts["hosts"][0]["disks"][0]["mount"], "/");

        // A partial answer keeps every host; a complete one stops sampling the missing host,
        // which is forgotten once it has no samples.
        let old = [("ssh:old".to_owned(), "old".to_owned())];
        store_discovered(&connection, &old, true).unwrap();
        store_discovered(&connection, &[], false).unwrap();
        assert_eq!(stored_ssh_hosts(&connection).unwrap(), old);
        store_discovered(&connection, &[], true).unwrap();
        assert!(stored_ssh_hosts(&connection).unwrap().is_empty());
        prune_metrics(&connection, now).unwrap();
        assert_eq!(
            latest(&connection).unwrap()["hosts"]
                .as_array()
                .unwrap()
                .len(),
            1
        );
    }

    #[tokio::test]
    async fn the_script_runs_on_this_machine() {
        let reading = read_host(None).await.unwrap();
        assert!(reading.mem_total > 0 && reading.cpus > 0);
        assert!(reading.cpu.is_some());
    }
}
