//! Autopilot: scheduled and automatic "continue" messages for exposed threads.
//!
//! State lives in `state.json` (`autopilot: {settings, jobs, threads, log}`); the full log is
//! also written to the history database. Jobs go through the same bridge methods as the phone
//! (`thread.open`, `thread.snapshot`, `thread.send`, `thread.cancel`), never approve anything,
//! and wait while a thread needs approval or input. Every thread is on unless the phone turned
//! it off. The log keeps short codes only, never thread text or error messages.
//!
//! A long context is costly to reread once a limit resets and its cache is gone. So a thread held
//! by a limit between turns is compacted; one cut off mid-work, or one compaction did not reach,
//! is continued in a new thread that gets the path of the saved conversation.

use super::*;
use chrono::{DateTime, Days, Local, TimeZone};

pub(super) const JOB_POLL: Duration = Duration::from_secs(15);
const MAX_JOBS: usize = 100;
const MAX_LOG: usize = 50;
const MAX_THREADS: usize = 256;
/// Defers (not ready, Zed down, transient failures) before a job is dropped with a push.
const MAX_DEFERS: u32 = 12;
const SCHEDULE_HORIZON: i64 = 7 * 86_400;
const BRIDGE_WAIT: Duration = Duration::from_secs(90);
const THREAD_OPEN_WAIT: Duration = Duration::from_secs(30);
const NOT_READY_DEFER: i64 = 5 * 60;
/// A job that keeps failing (Zed down, thread not loading, project offline) is retried this
/// long after it first failed, then dropped.
const RETRY_WINDOW: i64 = 6 * 3600;
/// The wall clock ahead of the monotonic one by this much means the machine slept.
const SLEEP_DETECT: i64 = 60;
/// No sends this long after a wake-up: Zed notices dead SSH links within about four minutes.
const AFTER_WAKE: i64 = 5 * 60;
/// When a sent message is looked for in the thread, and how often.
const CONFIRM_AFTER: Duration = Duration::from_secs(3 * 60);
const CONFIRM_CHECKS: u32 = 3;
const ZED_DEFER: i64 = 10 * 60;
const AFTER_RESET: i64 = 2 * 60;
const SOON: i64 = 30;
const RATE_LIMIT_FALLBACK: i64 = 30 * 60;
const MAX_TEXT_BYTES: usize = 3000;
const MAX_SEQUENCE_MESSAGES: usize = 10;
const MAX_SEQUENCE_CYCLES: u32 = 50;
const MAX_SEQUENCE_PAUSE_MINUTES: u32 = 24 * 60;
/// The shortest wait between two steps; also how often a busy thread is rechecked.
const SEQUENCE_RECHECK: i64 = 60;
const COMPACT_COMMAND: &str = "/compact";
/// `/compact` is not sent at or above this: the limit would cut it off.
const COMPACT_MAX_PERCENT: f64 = 99.0;
const HANDOFF_SUFFIX: &str = " (продолжение)";

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(default)]
pub(super) struct Settings {
    /// Master switch: off stops automatic triggers, automatic jobs and hard stops; times the
    /// user scheduled still run.
    pub(super) enabled: bool,
    pub(super) continue_text: String,
    pub(super) daily_limit: u32,
    pub(super) allow_zed_start: bool,
    pub(super) allow_zed_restart: bool,
    pub(super) hold_percent: u32,
    /// At or above this, Generating turns are cancelled while the reset is far away.
    pub(super) stop_percent: u32,
    pub(super) hold_min_reset_minutes: u32,
    /// Turns the user started (phone send or a message typed in Zed) are never hard-stopped.
    /// Off (default): the stop threshold applies to them as to automatic turns.
    pub(super) user_turns_bypass_limits: bool,
    /// Compaction and the move to a new thread after a limit stop.
    pub(super) compact_enabled: bool,
    /// The share of the context window above which they happen.
    pub(super) compact_percent: u32,
    pub(super) stall_minutes: u32,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            enabled: true,
            continue_text: "продолжай".into(),
            daily_limit: 5,
            allow_zed_start: true,
            allow_zed_restart: false,
            hold_percent: 95,
            stop_percent: 98,
            hold_min_reset_minutes: 60,
            user_turns_bypass_limits: false,
            compact_enabled: true,
            compact_percent: 25,
            stall_minutes: 15,
        }
    }
}

impl Settings {
    /// A context this full is worth compacting or leaving behind after a limit stop.
    fn too_full(&self, percent: u32) -> bool {
        self.compact_enabled && percent > self.compact_percent
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct Job {
    pub(super) job_id: Uuid,
    pub(super) target_id: String,
    pub(super) thread_id: String,
    /// `continue`.
    pub(super) kind: String,
    pub(super) at: i64,
    pub(super) text: String,
    /// `user`, `rate_limit`, `max_turn_requests`, `stalled`, `budget_hold`, `budget_stop`,
    /// `zed_restarted`.
    pub(super) reason: String,
    pub(super) created_at: i64,
    pub(super) attempts: u32,
    /// `autopilot:<uuid>`, kept across retries so the bridge deduplicates a resend.
    #[serde(default)]
    pub(super) request_id: String,
    /// A user-scheduled series; `text` is the current step.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(super) sequence: Option<Sequence>,
    /// "Send now": the next run skips the waits and interrupts a running turn.
    #[serde(default)]
    pub(super) forced: bool,
    /// When the job was due as it first failed; cleared by any other kind of wait.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(super) failing_since: Option<i64>,
    /// A limit stopped or held the thread: its context then, in percent (0: unknown).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(super) stopped_context: Option<u32>,
}

/// Messages sent in turn, `cycles` times over, each one after the thread is Idle again.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct Sequence {
    pub(super) messages: Vec<String>,
    pub(super) cycles: u32,
    /// Zero-based index of the current step among `messages.len() * cycles`.
    pub(super) position: u32,
    pub(super) pause_minutes: u32,
}

impl Sequence {
    fn text(&self) -> Option<&str> {
        let total = self.messages.len() as u64 * u64::from(self.cycles);
        if u64::from(self.position) >= total {
            return None;
        }
        let index = self.position as usize % self.messages.len();
        self.messages.get(index).map(String::as_str)
    }

    /// This series with a new plan. Finished cycles stay finished; `next_step` is the message of
    /// the current cycle that goes out next (the message count itself: the next cycle starts),
    /// by default the same step as before. None when the new plan has nothing left to send.
    fn replanned(&self, mut plan: Sequence, next_step: Option<u32>) -> Option<Sequence> {
        let old_count = u32::try_from(self.messages.len()).ok()?.max(1);
        let count = u32::try_from(plan.messages.len()).ok()?;
        let step = next_step.unwrap_or(self.position % old_count);
        if next_step.is_some_and(|step| step > count) {
            return None;
        }
        plan.position = (self.position / old_count)
            .checked_mul(count)?
            .checked_add(step.min(count))?;
        plan.text()?;
        Some(plan)
    }
}

/// A new plan for a waiting series, made against the step the phone was showing.
struct SeriesEdit {
    plan: Sequence,
    position: u32,
    next_step: Option<u32>,
}

#[derive(Debug, PartialEq, Eq)]
enum EditError {
    /// The series moved on since the phone read it.
    Changed,
    Invalid,
}

impl Job {
    /// The user asked for it at once; it becomes their job, whatever scheduled it.
    fn send_now(&mut self, now: i64) {
        self.at = now;
        self.forced = true;
        self.attempts = 0;
        self.failing_since = None;
        self.reason = "user".to_owned();
    }

    /// New text (for a series: of the current step, in every cycle) and/or time.
    fn edit(&mut self, text: Option<String>, at: Option<i64>) {
        if let Some(text) = text {
            if let Some(sequence) = self.sequence.as_mut() {
                let count = sequence.messages.len().max(1);
                if let Some(message) = sequence
                    .messages
                    .get_mut(sequence.position as usize % count)
                {
                    *message = text.clone();
                }
            }
            self.text = text;
            // The bridge refuses a reused id with different content.
            self.request_id = format!("autopilot:{}", Uuid::new_v4());
        }
        if let Some(at) = at {
            self.at = at;
            self.attempts = 0;
            self.failing_since = None;
        }
        self.reason = "user".to_owned();
    }

    /// Replaces the plan of a series and, with `at`, moves its next message.
    fn replan(&mut self, edit: SeriesEdit, at: Option<i64>) -> Result<(), EditError> {
        let sequence = self.sequence.as_ref().ok_or(EditError::Invalid)?;
        if sequence.position != edit.position {
            return Err(EditError::Changed);
        }
        let next = sequence
            .replanned(edit.plan, edit.next_step)
            .ok_or(EditError::Invalid)?;
        let text = next.text().ok_or(EditError::Invalid)?.to_owned();
        if text != self.text {
            self.text = text;
            // The bridge refuses a reused id with different content.
            self.request_id = format!("autopilot:{}", Uuid::new_v4());
        }
        self.sequence = Some(next);
        self.edit(None, at);
        Ok(())
    }

    /// Moves a series to its next step; false when there is none.
    fn advance(&mut self, now: i64) -> bool {
        let Some(sequence) = self.sequence.as_mut() else {
            return false;
        };
        sequence.position = sequence.position.saturating_add(1);
        let Some(text) = sequence.text() else {
            return false;
        };
        self.text = text.to_owned();
        self.at = now + (i64::from(sequence.pause_minutes) * 60).max(SEQUENCE_RECHECK);
        self.attempts = 0;
        self.failing_since = None;
        self.forced = false;
        self.stopped_context = None;
        self.request_id = format!("autopilot:{}", Uuid::new_v4());
        true
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct ThreadFlags {
    pub(super) target_id: String,
    pub(super) thread_id: String,
    pub(super) auto_continue: bool,
    pub(super) actions_today: u32,
    pub(super) day: String,
    /// Day on which the daily-limit push was sent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(super) limit_notified: Option<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct LogEntry {
    pub(super) at: i64,
    pub(super) target_id: String,
    pub(super) thread_id: String,
    pub(super) action: String,
    #[serde(default)]
    pub(super) reason: String,
    pub(super) detail: String,
}

/// Hard-stop bookkeeping that does not need to survive a gateway restart.
#[derive(Default)]
pub(super) struct Runtime {
    pub(super) thread_operations: HashMap<String, Arc<tokio::sync::Mutex<()>>>,
    /// Wakes the job runner before its next poll.
    wake: Arc<tokio::sync::Notify>,
    /// `target:thread` → a turn started before this is not hard-stopped: a compaction
    /// (`by_user` false) always, a user turn only with `user_turns_bypass_limits`.
    exempt_until: HashMap<String, (Instant, bool)>,
    /// `target:thread` → (turn, by_user) that took such an exemption; it lasts the whole turn.
    exempt_turns: HashMap<String, (u64, bool)>,
    /// `target:thread` → the turn a hard stop already cancelled.
    stopped_turns: HashMap<String, u64>,
    /// Request ids of series steps whose "waits for you" push was sent.
    asked_user: HashSet<String>,
    /// `target:thread` → the reset whose hard-stop push was sent.
    stop_pushed: HashMap<String, i64>,
}

/// How long after a send its turn may start and still take the exemption.
const USER_OVERRIDE: Duration = Duration::from_secs(10 * 60);

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(default)]
pub(super) struct AutopilotState {
    pub(super) handoffs: HashMap<String, handoff::Handoff>,
    pub(super) settings: Settings,
    pub(super) jobs: Vec<Job>,
    pub(super) threads: Vec<ThreadFlags>,
    pub(super) log: Vec<LogEntry>,
    /// Series whose last message went out and whose completion is not announced yet.
    pub(super) finished_series: Vec<FinishedSeries>,
    /// Threads last seen Generating. Kept on disk so that a turn cut short by a Zed restart
    /// is noticed even when the gateway restarted too.
    pub(super) running: Vec<RunningTurn>,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct RunningTurn {
    pub(super) target_id: String,
    pub(super) thread_id: String,
    /// The bridge epoch of the Zed run the turn belongs to.
    pub(super) epoch: String,
    pub(super) since: i64,
    #[serde(default)]
    pub(super) title: String,
    #[serde(default)]
    pub(super) host_label: String,
    #[serde(default)]
    pub(super) workspace_label: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct FinishedSeries {
    pub(super) target_id: String,
    pub(super) thread_id: String,
    pub(super) at: i64,
    pub(super) messages: u64,
}

/// An idle thread this long after the last message has finished it, even if no turn was seen.
const SERIES_SETTLE: i64 = 60;
/// A completion that could not be announced for this long is forgotten.
const SERIES_ANNOUNCE_TTL: i64 = 86_400;

/// How a thread's series changes the "turn finished" alerts.
#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) enum SeriesAlert {
    /// No series says anything about this moment.
    Usual,
    /// A step of a running series finished: nobody needs to know yet.
    Silent,
    /// All cycles are done: announce it once.
    Completed(u64),
}

fn today() -> String {
    Local::now().format("%Y-%m-%d").to_string()
}

fn default_flags(target_id: &str, thread_id: &str, day: &str) -> ThreadFlags {
    ThreadFlags {
        target_id: target_id.to_owned(),
        thread_id: thread_id.to_owned(),
        auto_continue: true,
        actions_today: 0,
        day: day.to_owned(),
        limit_notified: None,
    }
}

impl AutopilotState {
    /// Decides about one monitor observation of a thread, and forgets an announced series.
    fn series_alert(
        &mut self,
        target_id: &str,
        thread_id: &str,
        event: Option<NotificationEvent>,
        settled_idle: bool,
        now: i64,
    ) -> SeriesAlert {
        self.finished_series
            .retain(|series| now - series.at < SERIES_ANNOUNCE_TTL);
        let running = self.jobs.iter().any(|job| {
            job.target_id == target_id
                && job.thread_id == thread_id
                && job
                    .sequence
                    .as_ref()
                    .is_some_and(|sequence| sequence.position > 0)
        });
        if running {
            return if event == Some(NotificationEvent::Done) {
                SeriesAlert::Silent
            } else {
                SeriesAlert::Usual
            };
        }
        let Some(index) = self
            .finished_series
            .iter()
            .position(|series| series.target_id == target_id && series.thread_id == thread_id)
        else {
            return SeriesAlert::Usual;
        };
        match event {
            Some(NotificationEvent::Done) => {}
            None if settled_idle && now - self.finished_series[index].at >= SERIES_SETTLE => {}
            // The last turn was cut short: its own alert says so.
            Some(NotificationEvent::Stopped(_)) => {
                self.finished_series.remove(index);
                return SeriesAlert::Usual;
            }
            _ => return SeriesAlert::Usual,
        }
        SeriesAlert::Completed(self.finished_series.remove(index).messages)
    }
    /// A thread without a record is on (wave 3 §6.1).
    pub(super) fn auto_continue(&self, target_id: &str, thread_id: &str) -> bool {
        !self.handoff_paused(target_id, thread_id)
            && self
                .flags(target_id, thread_id)
                .is_none_or(|flags| flags.auto_continue)
    }

    fn handoff_paused(&self, target_id: &str, thread_id: &str) -> bool {
        self.handoffs
            .get(&remote_thread_key(target_id, thread_id))
            .is_some_and(|handoff| handoff.paused)
    }

    pub(super) fn pause_for_handoff(&mut self, target_id: &str, thread_id: &str) {
        self.flags_mut(target_id, thread_id, &today()).auto_continue = false;
    }

    /// Automatic actions may happen on this thread.
    pub(super) fn active(&self, target_id: &str, thread_id: &str) -> bool {
        self.settings.enabled && self.auto_continue(target_id, thread_id)
    }

    fn flags(&self, target_id: &str, thread_id: &str) -> Option<&ThreadFlags> {
        self.threads
            .iter()
            .find(|flags| flags.target_id == target_id && flags.thread_id == thread_id)
    }

    fn flags_mut(&mut self, target_id: &str, thread_id: &str, day: &str) -> &mut ThreadFlags {
        let index = match self
            .threads
            .iter()
            .position(|flags| flags.target_id == target_id && flags.thread_id == thread_id)
        {
            Some(index) => index,
            None => {
                if self.threads.len() >= MAX_THREADS {
                    // An explicit "off" is kept longest; an "on" record equals the default.
                    let evict = self
                        .threads
                        .iter()
                        .position(|flags| flags.auto_continue && flags.day != day)
                        .or_else(|| self.threads.iter().position(|flags| flags.auto_continue))
                        .unwrap_or(0);
                    self.threads.remove(evict);
                }
                self.threads.push(default_flags(target_id, thread_id, day));
                self.threads.len() - 1
            }
        };
        let flags = &mut self.threads[index];
        if flags.day != day {
            flags.day = day.to_owned();
            flags.actions_today = 0;
        }
        flags
    }

    fn push_log(&mut self, entry: LogEntry) {
        self.log.push(entry);
        if self.log.len() > MAX_LOG {
            let excess = self.log.len() - MAX_LOG;
            self.log.drain(..excess);
        }
    }

    fn add_job(&mut self, job: Job) -> bool {
        if self.jobs.len() >= MAX_JOBS {
            return false;
        }
        self.jobs.push(job);
        self.jobs.sort_by_key(|job| job.at);
        true
    }

    fn recent_history(&self, query: &db::HistoryQuery) -> Value {
        let rows = self
            .log
            .iter()
            .rev()
            .filter(|entry| {
                query
                    .target_id
                    .as_ref()
                    .is_none_or(|id| *id == entry.target_id)
                    && query
                        .thread_id
                        .as_ref()
                        .is_none_or(|id| *id == entry.thread_id)
                    && query.before.is_none_or(|before| entry.at < before)
            })
            .take(query.limit as usize)
            .collect::<Vec<_>>();
        json!({ "rows": rows })
    }

    fn status(&self) -> Value {
        json!({
            "settings": self.settings,
            "jobs": self.jobs,
            "threads": self.threads,
            "log": self.log,
        })
    }
}

pub(super) fn new_job(
    target_id: &str,
    thread_id: &str,
    kind: &str,
    at: i64,
    text: &str,
    reason: &str,
    now: i64,
) -> Job {
    Job {
        job_id: Uuid::new_v4(),
        target_id: target_id.to_owned(),
        thread_id: thread_id.to_owned(),
        kind: kind.to_owned(),
        at,
        text: text.to_owned(),
        reason: reason.to_owned(),
        created_at: now,
        attempts: 0,
        request_id: format!("autopilot:{}", Uuid::new_v4()),
        sequence: None,
        forced: false,
        failing_since: None,
        stopped_context: None,
    }
}

// ---------------------------------------------------------------------------------------------
// Pure decisions (unit tested)

/// The wall clock ran ahead of the monotonic one (which stops while the machine sleeps):
/// SSH projects are dead until Zed notices, a few minutes later, and reconnects them.
fn woke_up_quiet_until(before: (i64, Instant), after: (i64, Instant)) -> Option<i64> {
    let monotonic = after.1.saturating_duration_since(before.1).as_secs() as i64;
    (after.0 - before.0 - monotonic >= SLEEP_DETECT).then_some(after.0 + AFTER_WAKE)
}

/// `project @ host` for the service log; never the thread title or text.
fn job_place(snapshot: &Value) -> String {
    let project = nonempty(&snapshot["workspace_label"]).unwrap_or("?");
    match nonempty(&snapshot["host_label"]) {
        Some(host) => format!("{project} @ {host}"),
        None => project.to_owned(),
    }
}

/// Whether the tail of a snapshot holds a user message with this text.
fn has_user_message(snapshot: &Value, text: &str) -> bool {
    let text = text.trim();
    snapshot["entries_markdown"]
        .as_array()
        .is_some_and(|entries| {
            entries.iter().filter_map(Value::as_str).any(|entry| {
                entry
                    .strip_prefix("## User")
                    .is_some_and(|body| body.contains(text))
            })
        })
}

#[derive(Debug, PartialEq)]
struct RetryDecision {
    exhausted: bool,
    /// Whether this wait uses up an attempt.
    counted: bool,
    failing_since: Option<i64>,
    first_failure: bool,
}

/// How a deferred job goes on. The user's own sends spend no attempts on failures: a night
/// with Zed or the project offline must not use them up before `RETRY_WINDOW` does.
fn retry_decision(job: &Job, counted: bool, failure: bool, now: i64) -> RetryDecision {
    let counted = counted && !(failure && job.reason == "user");
    let failing_since = failure.then(|| job.failing_since.unwrap_or(job.at));
    let window_over = failing_since.is_some_and(|since| now - since >= RETRY_WINDOW);
    RetryDecision {
        exhausted: window_over || (counted && job.attempts + 1 >= MAX_DEFERS),
        counted,
        failing_since,
        first_failure: failure && job.failing_since.is_none(),
    }
}

/// Texts the bridge accepts as a plain message (not a slash command).
pub(super) fn valid_job_text(text: &str) -> bool {
    !text.trim().is_empty()
        && text.len() <= MAX_TEXT_BYTES
        && !text.trim_start().starts_with('/')
        && !text
            .chars()
            .any(|character| character.is_control() && character != '\n' && character != '\t')
}

/// A message the user schedules: plain text, or the one command `/compact` ("compact" alone
/// means the command too).
pub(super) fn scheduled_text(text: &str) -> Option<String> {
    let word = text.trim();
    if word.eq_ignore_ascii_case(COMPACT_COMMAND) || word.eq_ignore_ascii_case("compact") {
        return Some(COMPACT_COMMAND.to_owned());
    }
    valid_job_text(text).then(|| text.to_owned())
}

/// `messages`, `cycles` (default 1) and `pause_minutes` (default 0) of `autopilot.schedule`.
pub(super) fn parse_sequence(params: &Value) -> Option<Sequence> {
    let rows = params["messages"].as_array()?;
    if rows.is_empty() || rows.len() > MAX_SEQUENCE_MESSAGES {
        return None;
    }
    let messages = rows
        .iter()
        .map(|row| row.as_str().and_then(scheduled_text))
        .collect::<Option<Vec<_>>>()?;
    let number = |name: &str, default: u32, range: std::ops::RangeInclusive<u32>| match params
        .get(name)
        .filter(|value| !value.is_null())
    {
        None => Some(default),
        Some(value) => value
            .as_u64()
            .and_then(|value| u32::try_from(value).ok())
            .filter(|value| range.contains(value)),
    };
    Some(Sequence {
        messages,
        cycles: number("cycles", 1, 1..=MAX_SEQUENCE_CYCLES)?,
        position: 0,
        pause_minutes: number("pause_minutes", 0, 0..=MAX_SEQUENCE_PAUSE_MINUTES)?,
    })
}

/// `autopilot.update` with `messages`: the whole plan (`cycles` is required), the `position`
/// the phone edited and optionally the `next_step` of the current cycle.
fn parse_series_edit(params: &Value) -> Option<SeriesEdit> {
    let number = |name: &str| {
        params[name]
            .as_u64()
            .and_then(|value| u32::try_from(value).ok())
    };
    number("cycles")?;
    let next_step = match params.get("next_step").filter(|value| !value.is_null()) {
        None => None,
        Some(_) => Some(number("next_step")?),
    };
    Some(SeriesEdit {
        plan: parse_sequence(params)?,
        position: number("position")?,
        next_step,
    })
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum AutoCommand {
    On,
    Off,
    At(u32, u32),
    Status,
}

/// A `thread.send` text that starts with `/auto` (as a whole word).
pub(super) fn parse_auto(text: &str) -> Option<AutoCommand> {
    let rest = text.trim().strip_prefix("/auto")?;
    if !(rest.is_empty() || rest.starts_with(char::is_whitespace)) {
        return None;
    }
    let words = rest
        .split_whitespace()
        .map(str::to_lowercase)
        .collect::<Vec<_>>();
    let words = words.iter().map(String::as_str).collect::<Vec<_>>();
    Some(match words.as_slice() {
        ["continue"] | ["on"] => AutoCommand::On,
        ["off"] => AutoCommand::Off,
        ["at", time] => match parse_hh_mm(time) {
            Some((hour, minute)) => AutoCommand::At(hour, minute),
            None => AutoCommand::Status,
        },
        _ => AutoCommand::Status,
    })
}

fn parse_hh_mm(text: &str) -> Option<(u32, u32)> {
    let (hour, minute) = text.split_once(':')?;
    if hour.is_empty() || hour.len() > 2 || minute.len() != 2 {
        return None;
    }
    let hour = hour.parse::<u32>().ok()?;
    let minute = minute.parse::<u32>().ok()?;
    (hour < 24 && minute < 60).then_some((hour, minute))
}

/// The next moment after `now` at `hour:minute` local time of `now`'s zone.
pub(super) fn next_occurrence<Tz: TimeZone>(
    now: &DateTime<Tz>,
    hour: u32,
    minute: u32,
) -> Option<i64> {
    let date = now.date_naive();
    (0..3).find_map(|offset| {
        let naive = date
            .checked_add_days(Days::new(offset))?
            .and_hms_opt(hour, minute, 0)?;
        let moment = now.timezone().from_local_datetime(&naive).earliest()?;
        (moment.timestamp() > now.timestamp()).then(|| moment.timestamp())
    })
}

/// Agent error texts that mean a usage or rate limit.
pub(super) fn looks_like_rate_limit(text: &str) -> bool {
    let text = text.to_lowercase();
    [
        "usage limit",
        "rate limit",
        "rate_limit",
        "rate-limit",
        "429",
        "limit reached",
        "hit your limit",
        "resets at",
        "try again at",
        "лимит",
    ]
    .iter()
    .any(|needle| text.contains(needle))
}

fn digit_runs(text: &str) -> impl Iterator<Item = &str> {
    text.split(|character: char| !character.is_ascii_digit())
        .filter(|run| !run.is_empty())
}

fn unix_stamp(text: &str, now: i64) -> Option<i64> {
    digit_runs(text).find_map(|run| {
        let value = run.parse::<i64>().ok()?;
        let seconds = match run.len() {
            10 => value,
            13 => value / 1000,
            _ => return None,
        };
        (now - 86_400..=now + 8 * 86_400)
            .contains(&seconds)
            .then_some(seconds)
    })
}

fn rfc3339_stamp(text: &str) -> Option<i64> {
    text.split_whitespace().find_map(|token| {
        let token = token.trim_matches(|character: char| "()[]{},;\"'«»".contains(character));
        let token = token.strip_suffix('.').unwrap_or(token);
        DateTime::parse_from_rfc3339(token)
            .ok()
            .map(|stamp| stamp.timestamp())
    })
}

fn unit_seconds(unit: &str) -> Option<i64> {
    let unit = unit.trim_end_matches('.');
    match unit {
        "d" | "day" | "days" | "д" | "дн" | "день" | "дня" | "дней" => Some(86_400),
        "h" | "hr" | "hrs" | "hour" | "hours" | "ч" | "час" | "часа" | "часов" => {
            Some(3_600)
        }
        "m" | "min" | "mins" | "minute" | "minutes" | "мин" | "минута" | "минуту" | "минуты"
        | "минут" => Some(60),
        "s" | "sec" | "secs" | "second" | "seconds" | "с" | "сек" | "секунд" | "секунды" => {
            Some(1)
        }
        _ => None,
    }
}

/// "in 2 hours 5 minutes", "in 4h12m", "через 3 ч 10 мин".
fn relative_delay(text: &str) -> Option<i64> {
    for marker in ["in ", "через "] {
        for (index, _) in text.match_indices(marker) {
            if index > 0
                && text[..index]
                    .chars()
                    .next_back()
                    .is_some_and(char::is_alphanumeric)
            {
                continue;
            }
            let mut tokens = Vec::<String>::new();
            let mut current = String::new();
            for character in text[index + marker.len()..].chars() {
                let same_class = current
                    .chars()
                    .next()
                    .is_some_and(|first| first.is_ascii_digit() == character.is_ascii_digit());
                if character.is_ascii_digit() || character.is_alphabetic() || character == '.' {
                    if !current.is_empty() && !same_class {
                        tokens.push(std::mem::take(&mut current));
                    }
                    current.push(character);
                } else if character.is_whitespace() || character == ',' {
                    if !current.is_empty() {
                        tokens.push(std::mem::take(&mut current));
                    }
                } else {
                    break;
                }
                if tokens.len() > 8 {
                    break;
                }
            }
            if !current.is_empty() {
                tokens.push(current);
            }
            let mut total = 0;
            let mut pairs = 0;
            let mut iterator = tokens.iter().peekable();
            while let Some(token) = iterator.next() {
                if matches!(token.as_str(), "and" | "и") {
                    continue;
                }
                let Ok(number) = token.parse::<i64>() else {
                    break;
                };
                let Some(unit) = iterator.next().and_then(|unit| unit_seconds(unit)) else {
                    break;
                };
                total += number.min(1_000) * unit;
                pairs += 1;
            }
            if pairs > 0 {
                return Some(total);
            }
        }
    }
    None
}

/// The first clock time ("15:30", "3pm", "3:45 PM") in a lowercased text.
fn clock_time(text: &str) -> Option<(u32, u32)> {
    let characters = text.chars().collect::<Vec<_>>();
    let digits_at = |start: usize| {
        characters[start..]
            .iter()
            .take_while(|character| character.is_ascii_digit())
            .count()
    };
    let mut index = 0;
    while index < characters.len() {
        let starts_number = characters[index].is_ascii_digit()
            && (index == 0
                || !(characters[index - 1].is_ascii_digit() || characters[index - 1] == ':'));
        if !starts_number {
            index += 1;
            continue;
        }
        let hour_digits = digits_at(index);
        let mut cursor = index + hour_digits;
        let hour = characters[index..cursor].iter().collect::<String>();
        let mut minute = None;
        if hour_digits <= 2 && characters.get(cursor) == Some(&':') && digits_at(cursor + 1) == 2 {
            minute = characters[cursor + 1..cursor + 3]
                .iter()
                .collect::<String>()
                .parse::<u32>()
                .ok();
            cursor += 3;
            // Seconds.
            if characters.get(cursor) == Some(&':') && digits_at(cursor + 1) == 2 {
                cursor += 3;
            }
        }
        let rest = characters[cursor..].iter().collect::<String>();
        let rest = rest.trim_start();
        let meridiem = if rest.starts_with("am") || rest.starts_with("a.m.") {
            Some(false)
        } else if rest.starts_with("pm") || rest.starts_with("p.m.") {
            Some(true)
        } else {
            None
        };
        if hour_digits <= 2
            && (minute.is_some() || meridiem.is_some())
            && let Ok(mut hour) = hour.parse::<u32>()
        {
            let minute = minute.unwrap_or(0);
            let valid = match meridiem {
                Some(pm) if (1..=12).contains(&hour) => {
                    hour = match (pm, hour) {
                        (false, 12) => 0,
                        (true, 12) => 12,
                        (true, hour) => hour + 12,
                        (false, hour) => hour,
                    };
                    true
                }
                Some(_) => false,
                None => hour < 24,
            };
            if valid && minute < 60 {
                return Some((hour, minute));
            }
        }
        index = cursor.max(index + 1);
    }
    None
}

/// The reset moment named in an error text, if any.
pub(super) fn parse_reset_text<Tz: TimeZone>(text: &str, now: &DateTime<Tz>) -> Option<i64> {
    let seconds = now.timestamp();
    let lower = text.to_lowercase();
    unix_stamp(&lower, seconds)
        .or_else(|| rfc3339_stamp(text))
        .or_else(|| relative_delay(&lower).map(|delay| seconds + delay))
        .or_else(|| {
            let (hour, minute) = clock_time(&lower)?;
            next_occurrence(now, hour, minute)
        })
        .filter(|at| *at > seconds - 3_600)
}

/// The latest reset among windows at or above `hold_percent` that have not reset yet.
pub(super) fn holding_until(
    windows: &[limits::WindowView],
    now: i64,
    hold_percent: u32,
) -> Option<i64> {
    windows
        .iter()
        .filter(|window| !window.reset && window.used_percent >= f64::from(hold_percent))
        .filter_map(|window| window.resets_at.filter(|at| *at > now))
        .max()
}

/// Budget hold for a `continue` job: the reset to wait for, when it is far enough away.
pub(super) fn hold_until(
    windows: &[limits::WindowView],
    now: i64,
    hold_percent: u32,
    hold_min_reset_minutes: u32,
) -> Option<i64> {
    holding_until(windows, now, hold_percent)
        .filter(|reset| reset - now > i64::from(hold_min_reset_minutes) * 60)
}

/// How full the context window of a `thread.list` row is, in percent.
pub(super) fn context_percent(row: &Value) -> Option<u32> {
    let used = row["context"]["used_tokens"].as_u64()?;
    let max = row["context"]["max_tokens"]
        .as_u64()
        .filter(|max| *max > 0)?;
    u32::try_from(used.saturating_mul(100) / max).ok()
}

/// The new thread's title: the old one, marked once.
pub(super) fn handoff_title(title: &str) -> String {
    let mut base = truncate_chars(title.trim_end_matches(HANDOFF_SUFFIX), 40);
    // The bridge limits titles in bytes.
    while base.len() > 96 {
        base.pop();
    }
    format!("{base}{HANDOFF_SUFFIX}")
}

/// The first message of the new thread.
fn handoff_text(path: &str, text: &str) -> String {
    format!(
        "Это продолжение работы из другого треда: там её остановил лимит. Вся переписка сохранена \
         в файле {path}. Не читай его целиком: в начале файла список сообщений пользователя с \
         номерами строк, возьми только нужное и начни с конца. Проверь, что уже сделано \
         (часть правок могла остаться незаконченной).\n\n{text}"
    )
}

/// The `thread.settings.update` calls that give a new thread the old one's model and mode, so
/// that it does not start asking for approvals the old one did not. The model goes first (it can
/// change the other options), the mode last.
fn settings_changes(old: &Value, new: &Value) -> Vec<Value> {
    let mut changes = Vec::new();
    if let Some(model_id) = old["model"]["id"].as_str()
        && new["model"]["id"] != old["model"]["id"]
    {
        changes.push(if old["configuration_owner"] == "external_agent" {
            json!({"model_id": model_id})
        } else {
            json!({"provider_id": old["model"]["provider_id"], "model_id": model_id})
        });
    }
    for field in ["profile_id", "thinking_enabled"] {
        if !old[field].is_null() && old[field] != new[field] {
            changes.push(json!({field: old[field]}));
        }
    }
    let empty = Vec::new();
    let new_options = new["config_options"].as_array().unwrap_or(&empty);
    let mut options = old["config_options"]
        .as_array()
        .unwrap_or(&empty)
        .iter()
        .filter(|option| !option["current_value"].is_null())
        .filter(|option| {
            new_options.iter().any(|other| {
                other["id"] == option["id"] && other["current_value"] != option["current_value"]
            })
        })
        .collect::<Vec<_>>();
    options.sort_by_key(|option| match option["category"].as_str() {
        Some("model") => 0,
        Some("mode") => 2,
        _ => 1,
    });
    changes.extend(options.into_iter().map(
        |option| json!({"config_option": {"id": option["id"], "value": option["current_value"]}}),
    ));
    if let Some(mode_id) = old["modes"]["current"].as_str()
        && new["modes"]["current"] != old["modes"]["current"]
    {
        changes.push(json!({"mode_id": mode_id}));
    }
    changes
}

/// When to continue after a rate-limit error.
pub(super) fn rate_limit_resume_at<Tz: TimeZone>(
    text: &str,
    now: &DateTime<Tz>,
    windows: &[limits::WindowView],
    hold_percent: u32,
) -> i64 {
    let seconds = now.timestamp();
    let reset = parse_reset_text(text, now)
        .filter(|at| *at > seconds)
        .or_else(|| holding_until(windows, seconds, hold_percent))
        .unwrap_or(seconds + RATE_LIMIT_FALLBACK);
    reset + AFTER_RESET
}

fn short_title(snapshot: &Value) -> String {
    nonempty(&snapshot["title"])
        .map_or_else(|| "тред".to_owned(), |title| truncate_chars(title, 60))
}

fn local_clock(at: i64) -> String {
    let Some(moment) = Local.timestamp_opt(at, 0).single() else {
        return String::new();
    };
    if moment.date_naive() == Local::now().date_naive() {
        moment.format("%H:%M").to_string()
    } else {
        moment.format("%d.%m %H:%M").to_string()
    }
}

enum Outcome {
    Sent,
    /// The jobs now point at a new thread; the runner takes them up again at once.
    Moved,
    Defer {
        at: i64,
        action: &'static str,
        detail: String,
        counted: bool,
        /// Zed, the thread or its project is not reachable (as opposed to a thread that is
        /// busy, waiting for the user or for the budget): limited by `RETRY_WINDOW`.
        failure: bool,
        reason: Option<&'static str>,
    },
    Drop {
        action: &'static str,
        detail: String,
        push: Option<String>,
    },
}

fn defer(seconds: i64, action: &'static str, detail: impl Into<String>) -> Outcome {
    Outcome::Defer {
        at: now_seconds() + seconds,
        action,
        detail: detail.into(),
        counted: true,
        failure: true,
        reason: None,
    }
}

/// Zed is not running or not answering. Waiting for it uses up no attempts: the job runs as
/// soon as a new Zed run is seen, within `RETRY_WINDOW`.
fn defer_zed(action: &'static str, detail: impl Into<String>) -> Outcome {
    Outcome::Defer {
        at: now_seconds() + ZED_DEFER,
        action,
        detail: detail.into(),
        counted: false,
        failure: true,
        reason: None,
    }
}

fn drop_job(action: &'static str, detail: impl Into<String>, push: Option<String>) -> Outcome {
    Outcome::Drop {
        action,
        detail: detail.into(),
        push,
    }
}

fn bad_request() -> (StatusCode, Result<Value, Value>) {
    (
        StatusCode::BAD_REQUEST,
        Err(json!({"code": "INVALID_REQUEST"})),
    )
}

fn log_entry(
    target_id: &str,
    thread_id: &str,
    action: &str,
    reason: &str,
    detail: &str,
) -> LogEntry {
    LogEntry {
        at: now_seconds(),
        target_id: target_id.to_owned(),
        thread_id: thread_id.to_owned(),
        action: action.to_owned(),
        reason: reason.chars().take(32).collect(),
        detail: detail.chars().take(64).collect(),
    }
}

fn agent_of(snapshot: &Value) -> Option<&'static str> {
    limits::agent_key(
        snapshot["agent"]["id"].as_str().unwrap_or(""),
        snapshot["agent"]["name"].as_str().unwrap_or(""),
    )
}

impl Gateway {
    pub(super) async fn native_call(
        &self,
        target_id: &str,
        method: &str,
        params: Value,
        request_id: Option<&str>,
    ) -> Result<Value, String> {
        let request = json!({
            "version": 1,
            "request_id": request_id.map_or_else(|| Uuid::new_v4().to_string(), str::to_owned),
            "method": method,
            "params": params,
        });
        match self.probe(Some(target_id), &request).await {
            Ok(response) => match response.get("result") {
                Some(result) if response.get("error").is_none_or(Value::is_null) => {
                    Ok(result.clone())
                }
                _ => Err(response["error"]["code"]
                    .as_str()
                    .or_else(|| response["error"].as_str())
                    .unwrap_or("UNKNOWN")
                    .chars()
                    .take(48)
                    .collect()),
            },
            Err(_) => Err("TRANSPORT".to_owned()),
        }
    }

    async fn autopilot_push(
        &self,
        target_id: &str,
        thread_id: &str,
        snapshot: &Value,
        body: String,
    ) {
        let (title, subtitle) = push_heading(snapshot, snapshot);
        self.notify_all(&PushMessage {
            title,
            subtitle,
            body,
            event: NotificationEvent::Autopilot,
            target_id: target_id.to_owned(),
            thread_id: thread_id.to_owned(),
            instance_id: snapshot["instance_id"].as_str().unwrap_or("").to_owned(),
            epoch: snapshot["epoch"].as_str().unwrap_or("").to_owned(),
            project_id: nonempty(&snapshot["project_id"]).map(str::to_owned),
            host_id: nonempty(&snapshot["host_id"]).map(str::to_owned),
            entry_index: None,
        })
        .await;
    }

    /// Appends to the recent log in `state.json` and to the history database.
    async fn autopilot_log(&self, entry: LogEntry) {
        let row = db::LogRow {
            at: entry.at,
            target_id: entry.target_id.clone(),
            thread_id: entry.thread_id.clone(),
            action: entry.action.clone(),
            reason: entry.reason.clone(),
            detail: entry.detail.clone(),
        };
        self.mutate_persisted(|state| state.autopilot.push_log(entry))
            .await;
        self.0
            .database
            .run(move |connection| db::insert_log(connection, &row))
            .await;
    }

    async fn job_log(&self, job: &Job, action: &str, detail: &str) {
        self.autopilot_log(log_entry(
            &job.target_id,
            &job.thread_id,
            action,
            &job.reason,
            detail,
        ))
        .await;
    }

    /// Adds an automatic continue job unless the thread already has one.
    async fn schedule_auto_continue(
        &self,
        target_id: &str,
        thread_id: &str,
        at: i64,
        reason: &str,
    ) -> bool {
        self.change_persisted(|state| {
            let autopilot = &mut state.autopilot;
            if autopilot.handoff_paused(target_id, thread_id) {
                return (false, false);
            }
            if autopilot.jobs.iter().any(|job| {
                job.target_id == target_id
                    && job.thread_id == thread_id
                    && job.kind == "continue"
                    && job
                        .sequence
                        .as_ref()
                        .is_none_or(|sequence| sequence.position > 0)
            }) {
                return (false, false);
            }
            let text = autopilot.settings.continue_text.clone();
            let added = autopilot.add_job(new_job(
                target_id,
                thread_id,
                "continue",
                at,
                &text,
                reason,
                now_seconds(),
            ));
            (added, added)
        })
        .await
    }

    /// The thread's context in percent, as Zed reports it now.
    async fn thread_context(&self, target_id: &str, thread_id: &str) -> Option<u32> {
        let list = self
            .native_call(target_id, "thread.list", json!({}), None)
            .await
            .ok()?;
        let row = list["threads"]
            .as_array()?
            .iter()
            .find(|row| row["thread_id"] == thread_id)?;
        context_percent(row)
    }

    /// Notes on the thread's jobs that a limit stopped it: before sending, they look at the
    /// context.
    async fn mark_limit_stop(&self, target_id: &str, thread_id: &str, context: Option<u32>) {
        self.change_persisted(|state| {
            let mut changed = false;
            for job in state
                .autopilot
                .jobs
                .iter_mut()
                .filter(|job| job.target_id == target_id && job.thread_id == thread_id)
            {
                let next = Some(context.or(job.stopped_context).unwrap_or(0));
                changed |= job.stopped_context != next;
                job.stopped_context = next;
            }
            (changed, ())
        })
        .await;
    }

    /// The user wrote into the thread after the stop: the autopilot stays in it.
    pub(super) async fn autopilot_user_took_over(&self, target_id: &str, thread_id: &str) {
        self.change_persisted(|state| {
            let mut changed = false;
            for job in state
                .autopilot
                .jobs
                .iter_mut()
                .filter(|job| job.target_id == target_id && job.thread_id == thread_id)
            {
                changed |= job.stopped_context.take().is_some();
            }
            (changed, ())
        })
        .await;
    }

    /// Has Zed write the whole conversation into the project's `.zlink/ctx/`; no model is
    /// involved, so it works with the limit used up. Returns the file's path.
    async fn save_context(
        &self,
        target_id: &str,
        instance: &Value,
        epoch: &Value,
        thread_id: &str,
        stamp: &str,
    ) -> Result<String, String> {
        let name = format!(
            "{}-{stamp}",
            thread_id
                .chars()
                .filter(char::is_ascii_alphanumeric)
                .take(8)
                .collect::<String>()
        );
        let saved = self
            .native_call(
                target_id,
                "thread.context.save",
                json!({"instance_id": instance, "epoch": epoch, "thread_id": thread_id,
                    "name": name}),
                None,
            )
            .await?;
        saved["abs_path"]
            .as_str()
            .map(str::to_owned)
            .ok_or_else(|| "UNKNOWN".to_owned())
    }

    /// Keeps a copy of a long conversation the moment a limit cuts it off.
    async fn save_stopped_context(
        &self,
        target_id: &str,
        thread_id: &str,
        snapshot: &Value,
        context: Option<u32>,
        settings: &Settings,
        reason: &str,
    ) {
        if context.is_none_or(|percent| !settings.too_full(percent)) {
            return;
        }
        let (action, detail) = match self
            .save_context(
                target_id,
                &snapshot["instance_id"],
                &snapshot["epoch"],
                thread_id,
                &format!("stop-{}", now_seconds()),
            )
            .await
        {
            Ok(_) => ("context_saved", String::new()),
            Err(code) => ("failed", format!("context {code}")),
        };
        self.autopilot_log(log_entry(target_id, thread_id, action, reason, &detail))
            .await;
    }

    /// A job held by the limit between turns: a long context is compacted while the limit still
    /// allows it. Whether that worked shows when the job runs after the reset.
    async fn compact_before_hold(
        &self,
        job: &Job,
        snapshot: &Value,
        windows: &[limits::WindowView],
        settings: &Settings,
        reset: i64,
    ) {
        let context = self.thread_context(&job.target_id, &job.thread_id).await;
        self.mark_limit_stop(&job.target_id, &job.thread_id, context)
            .await;
        if job.text == COMPACT_COMMAND || context.is_none_or(|percent| !settings.too_full(percent))
        {
            return;
        }
        if windows
            .iter()
            .any(|window| !window.reset && window.used_percent >= COMPACT_MAX_PERCENT)
        {
            self.job_log(job, "skipped", "compact_budget_99").await;
            return;
        }
        self.autopilot_exempt_turns(&job.target_id, &job.thread_id, false);
        let sent = self
            .native_call(
                &job.target_id,
                "thread.send",
                json!({"instance_id": snapshot["instance_id"], "epoch": snapshot["epoch"],
                    "thread_id": job.thread_id, "text": COMPACT_COMMAND}),
                Some(&format!("autopilot:{}", Uuid::new_v4())),
            )
            .await;
        if let Err(code) = sent {
            self.job_log(job, "skipped", &format!("compact {code}"))
                .await;
            return;
        }
        self.set_remote_thread(&job.target_id, &job.thread_id, true)
            .await;
        self.job_log(job, "compacted", "").await;
        self.autopilot_push(
            &job.target_id,
            &job.thread_id,
            snapshot,
            format!(
                "Автопилот: сжимаю контекст «{}», продолжу после сброса в {}",
                short_title(snapshot),
                local_clock(reset + AFTER_RESET)
            ),
        )
        .await;
    }

    /// Saves the conversation, starts a thread with the same agent, model and mode, and moves the
    /// old thread's jobs there; the current job's message gets the file's path. `None`: this Zed
    /// cannot do that, so the job goes into the old thread after all.
    async fn continue_in_new_thread(
        &self,
        job: &Job,
        instance: &Value,
        epoch: &Value,
        snapshot: &Value,
    ) -> Option<Outcome> {
        let cannot = |code: &str| matches!(code, "UNSUPPORTED_CAPABILITY" | "INVALID_REQUEST");
        let attempt = job.request_id.rsplit(':').next().unwrap_or_default();
        let stamp = attempt.chars().take(8).collect::<String>();
        let path = match self
            .save_context(&job.target_id, instance, epoch, &job.thread_id, &stamp)
            .await
        {
            Ok(path) => path,
            Err(code) if cannot(&code) => {
                self.job_log(job, "skipped", &format!("context {code}"))
                    .await;
                return None;
            }
            Err(code) => {
                return Some(defer(
                    NOT_READY_DEFER,
                    "deferred",
                    format!("context {code}"),
                ));
            }
        };

        let title = handoff_title(&short_title(snapshot));
        let mut params = json!({"instance_id": instance, "epoch": epoch, "title": title,
            "agent_id": snapshot["agent"]["id"]});
        if let Some(project_id) = nonempty(&snapshot["project_id"]) {
            params["project_id"] = json!(project_id);
        }
        // The same id on every poll and retry: Zed answers with the thread it already made.
        let request_id = format!("autopilot-new:{attempt}");
        let deadline = Instant::now() + THREAD_OPEN_WAIT;
        let new_thread = loop {
            match self
                .native_call(
                    &job.target_id,
                    "thread.create",
                    params.clone(),
                    Some(&request_id),
                )
                .await
            {
                Ok(created) => {
                    if let Some(thread_id) = created["thread_id"].as_str() {
                        break thread_id.to_owned();
                    }
                }
                Err(code) if cannot(&code) => {
                    self.job_log(job, "skipped", &format!("new_thread {code}"))
                        .await;
                    return None;
                }
                Err(code) => {
                    return Some(defer(
                        NOT_READY_DEFER,
                        "deferred",
                        format!("new_thread {code}"),
                    ));
                }
            }
            if Instant::now() >= deadline {
                return Some(defer(NOT_READY_DEFER, "deferred", "thread_creating"));
            }
            tokio::time::sleep(Duration::from_secs(2)).await;
        };
        self.copy_thread_settings(job, instance, epoch, &new_thread)
            .await;

        let day = today();
        self.mutate_persisted(|state| {
            let autopilot = &mut state.autopilot;
            for item in autopilot
                .jobs
                .iter_mut()
                .filter(|item| item.target_id == job.target_id && item.thread_id == job.thread_id)
            {
                item.thread_id = new_thread.clone();
                item.stopped_context = None;
                if item.job_id == job.job_id {
                    item.text = handoff_text(&path, &item.text);
                    item.request_id = format!("autopilot:{}", Uuid::new_v4());
                }
            }
            if let Some(old) = autopilot.flags(&job.target_id, &job.thread_id).cloned() {
                let flags = autopilot.flags_mut(&job.target_id, &new_thread, &day);
                flags.auto_continue = old.auto_continue;
                flags.actions_today = if old.day == day { old.actions_today } else { 0 };
            }
        })
        .await;
        self.job_log(job, "new_thread", "").await;
        self.autopilot_push(
            &job.target_id,
            &new_thread,
            snapshot,
            format!(
                "Автопилот: продолжаю «{}» в новом треде с чистым контекстом",
                short_title(snapshot)
            ),
        )
        .await;
        Some(Outcome::Moved)
    }

    async fn copy_thread_settings(&self, job: &Job, instance: &Value, epoch: &Value, to: &str) {
        let read = |thread_id: &str| {
            let params = json!({"instance_id": instance, "epoch": epoch, "thread_id": thread_id});
            async move {
                self.native_call(&job.target_id, "thread.settings", params, None)
                    .await
            }
        };
        let (old, new) = match (read(&job.thread_id).await, read(to).await) {
            (Ok(old), Ok(new)) => (old, new),
            (Err(code), _) | (_, Err(code)) => {
                self.job_log(job, "skipped", &format!("settings {code}"))
                    .await;
                return;
            }
        };
        for mut change in settings_changes(&old, &new) {
            change["instance_id"] = instance.clone();
            change["epoch"] = epoch.clone();
            change["thread_id"] = json!(to);
            if let Err(code) = self
                .native_call(&job.target_id, "thread.settings.update", change, None)
                .await
            {
                self.job_log(job, "skipped", &format!("setting {code}"))
                    .await;
            }
            // Zed applies it in the background, and the next one may depend on it.
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    }

    async fn autopilot_active(&self, target_id: &str, thread_id: &str) -> (bool, Settings) {
        let persisted = self.0.persisted.lock().await;
        (
            persisted.autopilot.active(target_id, thread_id),
            persisted.autopilot.settings.clone(),
        )
    }

    /// Monitor hook for a detected agent event: stop reasons and errors.
    pub(super) async fn autopilot_observe(
        &self,
        target_id: &str,
        thread_id: &str,
        event: NotificationEvent,
        stop_reason: Option<&str>,
        snapshot: &Value,
        context: Option<u32>,
    ) {
        let (active, settings) = self.autopilot_active(target_id, thread_id).await;
        if event == NotificationEvent::Error {
            // A series must not run on into an error, whether or not auto-continue is on.
            self.postpone_sequences(target_id, thread_id, snapshot, settings.hold_percent)
                .await;
        }
        if !active {
            return;
        }
        let now = now_seconds();
        if stop_reason == Some("max_turn_requests") {
            if self
                .schedule_auto_continue(target_id, thread_id, now + SOON, "max_turn_requests")
                .await
            {
                self.autopilot_log(log_entry(
                    target_id,
                    thread_id,
                    "scheduled",
                    "max_turn_requests",
                    "",
                ))
                .await;
            }
            return;
        }
        if event != NotificationEvent::Error {
            return;
        }
        // The error text is only classified here; it is never logged or stored.
        let error = &snapshot["agent_error"];
        let text = ["kind", "title", "message"]
            .iter()
            .filter_map(|field| error[*field].as_str())
            .collect::<Vec<_>>()
            .join(" ");
        if !looks_like_rate_limit(&text) {
            return;
        }
        let windows = self.agent_windows(agent_of(snapshot)).await;
        let at = rate_limit_resume_at(&text, &Local::now(), &windows, settings.hold_percent);
        let scheduled = self
            .schedule_auto_continue(target_id, thread_id, at, "rate_limit")
            .await;
        // A shorter wait ends while the context is still cached: the thread just goes on.
        if at - AFTER_RESET - now > i64::from(settings.hold_min_reset_minutes) * 60 {
            self.mark_limit_stop(target_id, thread_id, context).await;
            self.save_stopped_context(
                target_id,
                thread_id,
                snapshot,
                context,
                &settings,
                "rate_limit",
            )
            .await;
        }
        if scheduled {
            self.autopilot_log(log_entry(
                target_id,
                thread_id,
                "scheduled",
                "rate_limit",
                &format!("at {}", local_clock(at)),
            ))
            .await;
        }
    }

    /// After an agent error the running series of the thread waits: for the limit reset, or
    /// ten minutes.
    async fn postpone_sequences(
        &self,
        target_id: &str,
        thread_id: &str,
        snapshot: &Value,
        hold_percent: u32,
    ) {
        let matches = |job: &Job| {
            job.target_id == target_id
                && job.thread_id == thread_id
                && job
                    .sequence
                    .as_ref()
                    .is_some_and(|sequence| sequence.position > 0)
        };
        if !self
            .0
            .persisted
            .lock()
            .await
            .autopilot
            .jobs
            .iter()
            .any(matches)
        {
            return;
        }
        let error = &snapshot["agent_error"];
        let text = ["kind", "title", "message"]
            .iter()
            .filter_map(|field| error[*field].as_str())
            .collect::<Vec<_>>()
            .join(" ");
        let at = if looks_like_rate_limit(&text) {
            let windows = self.agent_windows(agent_of(snapshot)).await;
            rate_limit_resume_at(&text, &Local::now(), &windows, hold_percent)
        } else {
            now_seconds() + ZED_DEFER
        };
        self.mutate_persisted(|state| {
            for job in state.autopilot.jobs.iter_mut().filter(|job| matches(job)) {
                job.at = job.at.max(at);
            }
            state.autopilot.jobs.sort_by_key(|job| job.at);
        })
        .await;
    }

    /// Monitor hook, after each thread observation: remembers which threads are Generating in
    /// which Zed run.
    pub(super) async fn autopilot_track_turn(
        &self,
        target_id: &str,
        epoch: &str,
        thread: &Value,
        thread_id: &str,
        generating: bool,
    ) {
        let matches =
            |turn: &RunningTurn| turn.target_id == target_id && turn.thread_id == thread_id;
        let marked = self
            .0
            .persisted
            .lock()
            .await
            .autopilot
            .running
            .iter()
            .any(|turn| matches(turn) && turn.epoch == epoch);
        if marked == generating {
            return;
        }
        let text = |field: &str| nonempty(&thread[field]).unwrap_or("").to_owned();
        let turn = RunningTurn {
            target_id: target_id.to_owned(),
            thread_id: thread_id.to_owned(),
            epoch: epoch.to_owned(),
            since: now_seconds(),
            title: text("title"),
            host_label: text("host_label"),
            workspace_label: nonempty(&thread["workspace_label"])
                .or_else(|| nonempty(&thread["project"]))
                .unwrap_or("")
                .to_owned(),
        };
        self.mutate_persisted(|state| {
            let running = &mut state.autopilot.running;
            running.retain(|turn| !matches(turn));
            if generating {
                if running.len() >= MAX_THREADS {
                    running.remove(0);
                }
                running.push(turn);
            }
        })
        .await;
    }

    /// Monitor hook, on every pass over a Zed that answers, before its threads are observed.
    /// Turns marked in an earlier Zed run were cut short by its restart: the autopilot
    /// continues them at once, or the user is told. On a Zed run not seen before (`new_run`),
    /// jobs that were waiting out a failure run right away instead of at their next retry.
    /// A marked thread no longer listed in the same run was closed and is forgotten.
    pub(super) async fn autopilot_zed_seen(
        &self,
        target_id: &str,
        epoch: &str,
        new_run: bool,
        listed: &HashSet<&str>,
    ) {
        let now = now_seconds();
        let retrying =
            |job: &Job| job.target_id == target_id && job.failing_since.is_some() && job.at > now;
        let is_cut_short = |turn: &RunningTurn| turn.target_id == target_id && turn.epoch != epoch;
        let is_closed = |turn: &RunningTurn| {
            turn.target_id == target_id
                && turn.epoch == epoch
                && !listed.contains(turn.thread_id.as_str())
        };
        {
            let persisted = self.0.persisted.lock().await;
            let autopilot = &persisted.autopilot;
            let marks_changed = autopilot
                .running
                .iter()
                .any(|turn| is_cut_short(turn) || is_closed(turn));
            let jobs_pulled = new_run && autopilot.jobs.iter().any(retrying);
            if !marks_changed && !jobs_pulled {
                return;
            }
        }
        let cut_short = self
            .mutate_persisted(|state| {
                let autopilot = &mut state.autopilot;
                if new_run {
                    for job in autopilot.jobs.iter_mut().filter(|job| retrying(job)) {
                        job.at = now;
                    }
                    autopilot.jobs.sort_by_key(|job| job.at);
                }
                let (cut_short, kept): (Vec<_>, Vec<_>) = std::mem::take(&mut autopilot.running)
                    .into_iter()
                    .partition(is_cut_short);
                autopilot.running = kept;
                autopilot.running.retain(|turn| !is_closed(turn));
                cut_short
            })
            .await;
        for turn in cut_short {
            let heading = json!({"title": turn.title, "host_label": turn.host_label,
                "workspace_label": turn.workspace_label});
            if self.autopilot_active(target_id, &turn.thread_id).await.0 {
                if self
                    .schedule_auto_continue(target_id, &turn.thread_id, now, "zed_restarted")
                    .await
                {
                    self.autopilot_log(log_entry(
                        target_id,
                        &turn.thread_id,
                        "scheduled",
                        "zed_restarted",
                        "",
                    ))
                    .await;
                }
            } else {
                self.autopilot_push(
                    target_id,
                    &turn.thread_id,
                    &heading,
                    format!(
                        "Zed перезапустился, работа в «{}» прервана",
                        short_title(&heading)
                    ),
                )
                .await;
            }
        }
        let wake = self
            .0
            .autopilot_runtime
            .lock()
            .ok()
            .map(|runtime| runtime.wake.clone());
        if let Some(wake) = wake {
            wake.notify_one();
        }
    }

    /// Monitor hook: a Generating thread without new events for `stall_minutes`.
    pub(super) async fn autopilot_stalled(
        &self,
        target_id: &str,
        thread_id: &str,
        snapshot: &Value,
    ) {
        if !self.autopilot_active(target_id, thread_id).await.0 {
            return;
        }
        let cancelled = match snapshot["current_turn_id"].as_u64() {
            Some(turn_id) => self
                .native_call(
                    target_id,
                    "thread.cancel",
                    json!({"instance_id": snapshot["instance_id"], "epoch": snapshot["epoch"],
                        "thread_id": thread_id, "turn_id": turn_id}),
                    None,
                )
                .await
                .map(|_| ()),
            None => Err("NO_TURN".to_owned()),
        };
        match cancelled {
            Ok(()) => {
                self.autopilot_log(log_entry(
                    target_id,
                    thread_id,
                    "stall_cancelled",
                    "stalled",
                    "",
                ))
                .await;
            }
            Err(code) => {
                self.autopilot_log(log_entry(
                    target_id,
                    thread_id,
                    "failed",
                    "stalled",
                    &format!("cancel {code}"),
                ))
                .await;
                return;
            }
        }
        self.schedule_auto_continue(target_id, thread_id, now_seconds() + SOON, "stalled")
            .await;
    }

    /// The user (phone send or a message typed in Zed, `by_user`) or a compaction is about to
    /// start a turn. A compaction is never hard-stopped; a user turn only with
    /// `user_turns_bypass_limits`, checked when the stop would happen.
    pub(super) fn autopilot_exempt_turns(&self, target_id: &str, thread_id: &str, by_user: bool) {
        if let Ok(mut runtime) = self.0.autopilot_runtime.lock() {
            let now = Instant::now();
            runtime.exempt_until.retain(|_, (until, _)| *until > now);
            runtime.exempt_until.insert(
                remote_thread_key(target_id, thread_id),
                (now + USER_OVERRIDE, by_user),
            );
        }
    }

    /// Monitor hook for a Generating thread: at ≥ `stop_percent` with a distant reset the
    /// turn is cancelled and a continue job waits for the reset (wave 3 §6.2).
    pub(super) async fn autopilot_budget_stop(
        &self,
        target_id: &str,
        thread_id: &str,
        snapshot: &Value,
        context: Option<u32>,
    ) {
        let Some(turn_id) = snapshot["current_turn_id"].as_u64() else {
            return;
        };
        let key = remote_thread_key(target_id, thread_id);
        // A pending exemption belongs to the first turn seen after it, for that turn's life.
        let exempt_by_user = {
            let Ok(mut runtime) = self.0.autopilot_runtime.lock() else {
                return;
            };
            if let Some((until, by_user)) = runtime.exempt_until.remove(&key)
                && until > Instant::now()
            {
                if runtime.exempt_turns.len() > 1024 {
                    runtime.exempt_turns.clear();
                }
                runtime.exempt_turns.insert(key.clone(), (turn_id, by_user));
            }
            runtime
                .exempt_turns
                .get(&key)
                .filter(|(exempt_turn, _)| *exempt_turn == turn_id)
                .map(|(_, by_user)| *by_user)
        };
        let (active, settings) = self.autopilot_active(target_id, thread_id).await;
        if !active {
            return;
        }
        if exempt_by_user.is_some_and(|by_user| !by_user || settings.user_turns_bypass_limits) {
            return;
        }
        let windows = self.agent_windows(agent_of(snapshot)).await;
        let now = now_seconds();
        let Some(reset) = hold_until(
            &windows,
            now,
            settings.stop_percent,
            settings.hold_min_reset_minutes,
        ) else {
            return;
        };
        {
            let Ok(mut runtime) = self.0.autopilot_runtime.lock() else {
                return;
            };
            if runtime.stopped_turns.get(&key) == Some(&turn_id) {
                return;
            }
            if runtime.stopped_turns.len() > 1024 {
                runtime.stopped_turns.clear();
            }
            runtime.stopped_turns.insert(key.clone(), turn_id);
        }
        let used = windows
            .iter()
            .filter(|window| !window.reset)
            .map(|window| window.used_percent)
            .fold(0.0_f64, f64::max);
        let cancelled = self
            .native_call(
                target_id,
                "thread.cancel",
                json!({"instance_id": snapshot["instance_id"], "epoch": snapshot["epoch"],
                    "thread_id": thread_id, "turn_id": turn_id}),
                None,
            )
            .await;
        if let Err(code) = cancelled {
            self.autopilot_log(log_entry(
                target_id,
                thread_id,
                "failed",
                "budget_stop",
                &format!("cancel {code}"),
            ))
            .await;
            return;
        }
        self.autopilot_log(log_entry(
            target_id,
            thread_id,
            "stopped",
            "budget_stop",
            &format!("{used:.0}%"),
        ))
        .await;
        self.schedule_auto_continue(target_id, thread_id, reset + AFTER_RESET, "budget_stop")
            .await;
        // Cut off mid-work, too close to the limit to compact.
        self.mark_limit_stop(target_id, thread_id, context).await;
        self.save_stopped_context(
            target_id,
            thread_id,
            snapshot,
            context,
            &settings,
            "budget_stop",
        )
        .await;
        let first_push = self.0.autopilot_runtime.lock().is_ok_and(|mut runtime| {
            if runtime.stop_pushed.len() > 1024 {
                runtime.stop_pushed.clear();
            }
            runtime.stop_pushed.insert(key, reset) != Some(reset)
        });
        if first_push {
            self.autopilot_push(
                target_id,
                thread_id,
                snapshot,
                format!(
                    "Автопилот: остановил «{}» на {used:.0} %, продолжу после сброса в {}",
                    short_title(snapshot),
                    local_clock(reset + AFTER_RESET)
                ),
            )
            .await;
        }
    }

    pub(super) async fn autopilot_runner(&self) {
        let wake = self
            .0
            .autopilot_runtime
            .lock()
            .map(|runtime| runtime.wake.clone())
            .unwrap_or_default();
        let mut interval = tokio::time::interval(JOB_POLL);
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let mut clocks = (now_seconds(), Instant::now());
        let mut quiet_until = 0;
        // Cache warm-ups queued by an earlier gateway.
        self.change_persisted(|state| {
            let before = state.autopilot.jobs.len();
            state.autopilot.jobs.retain(|job| job.kind != "warm");
            (state.autopilot.jobs.len() != before, ())
        })
        .await;
        loop {
            tokio::select! {
                _ = interval.tick() => {}
                _ = wake.notified() => {}
            }
            let now = now_seconds();
            if let Some(until) = woke_up_quiet_until(clocks, (now, Instant::now())) {
                crate::report!(
                    "autopilot: the machine slept; no sends until {}",
                    local_clock(until)
                );
                quiet_until = until;
            }
            clocks = (now, Instant::now());
            if now < quiet_until {
                continue;
            }
            let due = self
                .0
                .persisted
                .lock()
                .await
                .autopilot
                .jobs
                .iter()
                .filter(|job| job.at <= now)
                .cloned()
                .collect::<Vec<_>>();
            for job in due {
                self.run_due_job(job.job_id, now).await;
            }
        }
    }

    async fn run_due_job(&self, job_id: Uuid, now: i64) {
        let (job, settings, active) = {
            let persisted = self.0.persisted.lock().await;
            let autopilot = &persisted.autopilot;
            // Read anew: cancelled meanwhile, or moved to another thread by the job before it.
            let Some(job) = autopilot
                .jobs
                .iter()
                .find(|job| job.job_id == job_id && job.at <= now)
            else {
                return;
            };
            (
                job.clone(),
                autopilot.settings.clone(),
                autopilot.active(&job.target_id, &job.thread_id),
            )
        };
        let Ok(_operation) = self
            .thread_operation(&job.target_id, &job.thread_id)
            .try_lock_owned()
        else {
            return;
        };
        if self
            .0
            .persisted
            .lock()
            .await
            .autopilot
            .handoff_paused(&job.target_id, &job.thread_id)
        {
            return;
        }
        let mut snapshot = Value::Null;
        let outcome = if job.reason != "user" && !active {
            drop_job("skipped", "autopilot_off", None)
        } else {
            self.run_job(&job, &settings, &mut snapshot).await
        };
        self.finish_job(&job, outcome, &snapshot).await;
    }

    fn wake_runner(&self) {
        // `ok()` at once: the guard must not live across an await.
        let wake = self
            .0
            .autopilot_runtime
            .lock()
            .ok()
            .map(|runtime| runtime.wake.clone());
        if let Some(wake) = wake {
            wake.notify_one();
        }
    }

    async fn finish_job(&self, job: &Job, outcome: Outcome, snapshot: &Value) {
        let title = short_title(snapshot);
        let outcome_label = match &outcome {
            Outcome::Sent => "sent".to_owned(),
            Outcome::Moved => "moved to a new thread".to_owned(),
            Outcome::Defer { action, detail, .. } | Outcome::Drop { action, detail, .. } => {
                format!("{action} {detail}")
            }
        };
        crate::report!(
            "autopilot: {} {} thread {} in {}: {outcome_label}",
            job.kind,
            job.reason,
            job.thread_id.get(..8).unwrap_or(&job.thread_id),
            job_place(snapshot),
        );
        let mut push = None;
        match outcome {
            Outcome::Sent => {
                self.complete_step(job).await;
            }
            Outcome::Moved => self.wake_runner(),
            Outcome::Drop {
                action,
                detail,
                push: message,
            } => {
                push = message;
                self.mutate_persisted(|state| {
                    state
                        .autopilot
                        .jobs
                        .retain(|item| item.job_id != job.job_id);
                })
                .await;
                self.job_log(job, action, &detail).await;
            }
            Outcome::Defer {
                at,
                action,
                detail,
                counted,
                failure,
                reason,
            } => {
                let now = now_seconds();
                let retry = retry_decision(job, counted, failure, now);
                let exhausted = retry.exhausted;
                self.mutate_persisted(|state| {
                    // Moved or rewritten while this attempt ran: the user's change stands.
                    if state.autopilot.jobs.iter().any(|item| {
                        item.job_id == job.job_id
                            && (item.at != job.at || item.request_id != job.request_id)
                    }) {
                        return;
                    }
                    if exhausted {
                        state
                            .autopilot
                            .jobs
                            .retain(|item| item.job_id != job.job_id);
                        return;
                    }
                    if let Some(item) = state
                        .autopilot
                        .jobs
                        .iter_mut()
                        .find(|item| item.job_id == job.job_id)
                    {
                        item.at = at;
                        item.failing_since = retry.failing_since;
                        if retry.counted {
                            item.attempts += 1;
                        }
                        if let Some(reason) = reason {
                            item.reason = reason.to_owned();
                        }
                    }
                    state.autopilot.jobs.sort_by_key(|item| item.at);
                })
                .await;
                if exhausted {
                    self.job_log(job, "failed", &format!("gave up: {detail}"))
                        .await;
                    push = Some(if job.reason == "user" {
                        format!("Автопилот: не удалось отправить в «{title}», задание снято")
                    } else {
                        format!("Автопилот: не удалось продолжить «{title}»")
                    });
                } else {
                    self.job_log(job, action, &detail).await;
                    if retry.first_failure && job.reason == "user" {
                        push = Some(format!(
                            "Автопилот: пока не удалось отправить в «{title}», повторяю до {}",
                            local_clock(retry.failing_since.unwrap_or(now) + RETRY_WINDOW)
                        ));
                    }
                }
            }
        }
        if let Some(body) = push {
            self.autopilot_push(&job.target_id, &job.thread_id, snapshot, body)
                .await;
        }
    }

    /// Monitor hook: whether a series silences this alert or ends with this observation.
    pub(super) async fn autopilot_series_alert(
        &self,
        target_id: &str,
        thread_id: &str,
        event: Option<NotificationEvent>,
        settled_idle: bool,
    ) -> SeriesAlert {
        {
            let persisted = self.0.persisted.lock().await;
            let autopilot = &persisted.autopilot;
            // Nothing to decide, nothing to save: this runs for every thread on every poll.
            if autopilot.finished_series.is_empty()
                && !autopilot.jobs.iter().any(|job| job.sequence.is_some())
            {
                return SeriesAlert::Usual;
            }
            let mut next = autopilot.clone();
            let alert = next.series_alert(target_id, thread_id, event, settled_idle, now_seconds());
            if next.finished_series == autopilot.finished_series {
                return alert;
            }
        }
        let now = now_seconds();
        self.change_persisted(|state| {
            let before = state.autopilot.finished_series.len();
            let alert =
                state
                    .autopilot
                    .series_alert(target_id, thread_id, event, settled_idle, now);
            (state.autopilot.finished_series.len() != before, alert)
        })
        .await
    }

    /// A delivered job goes away; a series moves to its next step under the same `job_id`.
    async fn complete_step(&self, job: &Job) {
        let now = now_seconds();
        self.mutate_persisted(|state| {
            let jobs = &mut state.autopilot.jobs;
            if let Some(index) = jobs.iter().position(|item| item.job_id == job.job_id) {
                let item = &mut jobs[index];
                if item.sequence.is_some() && item.request_id != job.request_id {
                    // The waiting message was replaced while the old one was on its way:
                    // the new one is still to be sent.
                    let pause = item
                        .sequence
                        .as_ref()
                        .map_or(0, |sequence| i64::from(sequence.pause_minutes) * 60);
                    item.at = item.at.max(now + pause.max(SEQUENCE_RECHECK));
                } else if !item.advance(now) {
                    let finished = jobs.remove(index);
                    if let Some(sequence) = finished.sequence {
                        let series = &mut state.autopilot.finished_series;
                        series.retain(|item| {
                            item.target_id != finished.target_id
                                || item.thread_id != finished.thread_id
                        });
                        series.push(FinishedSeries {
                            target_id: finished.target_id,
                            thread_id: finished.thread_id,
                            at: now,
                            messages: sequence.messages.len() as u64 * u64::from(sequence.cycles),
                        });
                    }
                }
            }
            state.autopilot.jobs.sort_by_key(|item| item.at);
        })
        .await;
    }

    /// Step 1: the bridge must be up; start or restart Zed when the settings allow it.
    /// A send the bridge accepted can still be lost: in the minutes before Zed notices a dead
    /// SSH link, the message goes to a project that will reload without it. The message is
    /// looked for in the thread a few times; if it is not there, the user is told. It is never
    /// sent again on a guess.
    async fn confirm_delivery(&self, job: Job, title: String) {
        let params = json!({"thread_id": job.thread_id, "tail_entry_count": 64});
        let mut last = Value::Null;
        for _ in 0..CONFIRM_CHECKS {
            tokio::time::sleep(CONFIRM_AFTER).await;
            match self
                .native_call(&job.target_id, "thread.snapshot", params.clone(), None)
                .await
            {
                Ok(snapshot) if has_user_message(&snapshot, &job.text) => return,
                Ok(snapshot) => last = snapshot,
                // Not loaded or Zed busy: look again later.
                Err(_) => {}
            }
        }
        crate::report!(
            "autopilot: message not seen in thread {} in {}",
            job.thread_id.get(..8).unwrap_or(&job.thread_id),
            job_place(&last),
        );
        self.job_log(&job, "unconfirmed", "message_not_in_thread")
            .await;
        self.autopilot_push(
            &job.target_id,
            &job.thread_id,
            &last,
            format!("Автопилот: сообщение в «{title}» не появилось в треде, проверьте"),
        )
        .await;
    }

    async fn ensure_bridge(
        &self,
        job: &Job,
        target: &ProbeTarget,
        settings: &Settings,
    ) -> Result<(), Outcome> {
        let check = self.check_bridge(target).await;
        match check.state {
            zed_control::BridgeState::Up => return Ok(()),
            zed_control::BridgeState::Down => {
                if !settings.allow_zed_start || target.zed_unit.is_none() {
                    return Err(defer_zed("skipped", "zed_down"));
                }
                let (_, result) = self
                    .zed_rpc("zed.start", Some(&target.id), &json!({}))
                    .await;
                if let Err(error) = result {
                    let code = error["code"].as_str().unwrap_or("START_FAILED").to_owned();
                    return Err(defer_zed("failed", code));
                }
                self.job_log(job, "zed_started", "zed_down").await;
            }
            zed_control::BridgeState::Hung => {
                if !settings.allow_zed_restart || target.zed_unit.is_none() {
                    return Err(defer_zed("skipped", "zed_hung"));
                }
                let (_, result) = self
                    .zed_rpc("zed.restart", Some(&target.id), &json!({"force": false}))
                    .await;
                if let Err(error) = result {
                    let code = error["code"]
                        .as_str()
                        .unwrap_or("RESTART_FAILED")
                        .to_owned();
                    return Err(defer_zed("failed", code));
                }
                self.job_log(job, "zed_restarted", "zed_hung").await;
            }
        }
        let deadline = Instant::now() + BRIDGE_WAIT;
        while Instant::now() < deadline {
            tokio::time::sleep(Duration::from_secs(2)).await;
            if self.check_bridge(target).await.state == zed_control::BridgeState::Up {
                return Ok(());
            }
        }
        Err(defer_zed("failed", "bridge_timeout"))
    }

    /// Step 2: the thread's snapshot, opening the thread when it is not loaded.
    async fn job_snapshot(
        &self,
        job: &Job,
        instance: &Value,
        epoch: &Value,
    ) -> Result<Value, Outcome> {
        let params = json!({"thread_id": job.thread_id, "tail_entry_count": 8});
        let first = self
            .native_call(&job.target_id, "thread.snapshot", params.clone(), None)
            .await;
        let missing = |code: &str| {
            drop_job(
                "failed",
                code.to_owned(),
                Some("Автопилот: тред не найден, задание снято".to_owned()),
            )
        };
        match first {
            Ok(snapshot) => return Ok(snapshot),
            Err(code) if code == "THREAD_NOT_LOADED" => {}
            Err(code) if code == "THREAD_NOT_EXPOSED" || code == "THREAD_NOT_FOUND" => {
                return Err(missing(&code));
            }
            Err(code) => return Err(defer(NOT_READY_DEFER, "deferred", code)),
        }
        if let Err(code) = self
            .native_call(
                &job.target_id,
                "thread.open",
                json!({"instance_id": instance, "epoch": epoch, "thread_id": job.thread_id}),
                None,
            )
            .await
        {
            if code == "THREAD_NOT_FOUND" {
                return Err(missing(&code));
            }
            return Err(defer(NOT_READY_DEFER, "deferred", format!("open {code}")));
        }
        let deadline = Instant::now() + THREAD_OPEN_WAIT;
        while Instant::now() < deadline {
            tokio::time::sleep(Duration::from_secs(2)).await;
            if let Ok(snapshot) = self
                .native_call(&job.target_id, "thread.snapshot", params.clone(), None)
                .await
            {
                return Ok(snapshot);
            }
        }
        Err(defer(NOT_READY_DEFER, "deferred", "thread_loading"))
    }

    async fn run_job(&self, job: &Job, settings: &Settings, snapshot_out: &mut Value) -> Outcome {
        let Ok(target) = self.target(Some(&job.target_id)).cloned() else {
            return drop_job("failed", "unknown_target", None);
        };
        if let Err(outcome) = self.ensure_bridge(job, &target, settings).await {
            return outcome;
        }
        let info = match self
            .native_call(&target.id, "instance.info", json!({}), None)
            .await
        {
            Ok(info) if info["instance_id"].is_string() && info["epoch"].is_string() => info,
            Ok(_) => return defer(NOT_READY_DEFER, "deferred", "instance_unavailable"),
            Err(code) => return defer(NOT_READY_DEFER, "deferred", code),
        };
        let (instance, epoch) = (&info["instance_id"], &info["epoch"]);
        let snapshot = match self.job_snapshot(job, instance, epoch).await {
            Ok(snapshot) => snapshot,
            Err(outcome) => return outcome,
        };
        if &snapshot["instance_id"] != instance || &snapshot["epoch"] != epoch {
            return defer(NOT_READY_DEFER, "deferred", "instance_changed");
        }
        *snapshot_out = snapshot.clone();
        let title = short_title(&snapshot);

        // Step 3: Idle, nothing waiting for the user.
        let inputs = self
            .native_call(
                &target.id,
                "thread.elicitations",
                json!({"thread_id": job.thread_id, "instance_id": instance, "epoch": epoch}),
                None,
            )
            .await
            .ok()
            .and_then(|result| {
                result["elicitations"]
                    .as_array()
                    .map(|rows| rows.iter().filter(|row| row["status"] == "pending").count())
            })
            .unwrap_or(0);
        if !pending_approval_keys(&snapshot).is_empty() || inputs > 0 {
            // A series never counts attempts, so it remembers that it already asked.
            let first = if job.sequence.is_some() {
                self.0
                    .autopilot_runtime
                    .lock()
                    .is_ok_and(|mut runtime| runtime.asked_user.insert(job.request_id.clone()))
            } else {
                job.attempts == 0
            };
            if first {
                self.autopilot_push(
                    &job.target_id,
                    &job.thread_id,
                    &snapshot,
                    format!("Автопилот ждёт вашего ответа в «{title}»"),
                )
                .await;
            }
            return Outcome::Defer {
                at: now_seconds() + NOT_READY_DEFER,
                action: "deferred",
                detail: "waiting_user".to_owned(),
                counted: job.sequence.is_none(),
                failure: false,
                reason: None,
            };
        }
        // A message the user scheduled goes in anyway (a busy thread queues it) and is not
        // subject to the budget hold or the daily limit: those restrain automatic actions.
        let by_user = job.reason == "user";
        // A series goes step by step: it waits for Idle and for the budget like automatic
        // jobs, but waiting never uses up its attempts.
        let in_series = job.sequence.is_some();
        let queues = by_user && (!in_series || job.forced);
        if !queues && (snapshot["status"] != "Idle" || !snapshot["current_turn_id"].is_null()) {
            if in_series {
                return Outcome::Defer {
                    at: now_seconds() + SEQUENCE_RECHECK,
                    action: "deferred",
                    detail: "busy".to_owned(),
                    counted: false,
                    failure: false,
                    reason: None,
                };
            }
            return Outcome::Defer {
                at: now_seconds() + NOT_READY_DEFER,
                action: "deferred",
                detail: "busy".to_owned(),
                counted: true,
                failure: false,
                reason: None,
            };
        }

        // Step 4: budget hold.
        let now = now_seconds();
        let windows = self.agent_windows(agent_of(&snapshot)).await;
        if !queues
            && let Some(reset) = hold_until(
                &windows,
                now,
                settings.hold_percent,
                settings.hold_min_reset_minutes,
            )
        {
            // Once per stop: a marked thread was compacted here, or was cut off mid-work.
            if job.stopped_context.is_none() {
                self.compact_before_hold(job, &snapshot, &windows, settings, reset)
                    .await;
            }
            return Outcome::Defer {
                at: reset + AFTER_RESET,
                action: "deferred",
                detail: format!("until {}", local_clock(reset)),
                counted: false,
                failure: false,
                // A series stays the user's job, so switching auto-continue off keeps it.
                reason: (!in_series).then_some("budget_hold"),
            };
        }

        // Step 5: daily limit.
        let day = today();
        let (over_limit, notify) = self
            .mutate_persisted(|state| {
                let limit = state.autopilot.settings.daily_limit;
                let flags = state
                    .autopilot
                    .flags_mut(&job.target_id, &job.thread_id, &day);
                let over = flags.actions_today >= limit;
                let notify = over && flags.limit_notified.as_deref() != Some(day.as_str());
                if notify {
                    flags.limit_notified = Some(day.clone());
                }
                (over, notify)
            })
            .await;
        if over_limit && !by_user {
            return drop_job(
                "skipped",
                "daily_limit",
                notify.then(|| format!("Автопилот: дневной лимит автодействий для «{title}»")),
            );
        }

        // Step 6: a thread a limit stopped with its context still long goes on in a new one.
        if job.text != COMPACT_COMMAND
            && snapshot["status"] == "Idle"
            && snapshot["current_turn_id"].is_null()
            && settings.compact_enabled
            && let Some(stopped) = job.stopped_context
            && settings.too_full(
                self.thread_context(&target.id, &job.thread_id)
                    .await
                    .unwrap_or(stopped),
            )
            && let Some(outcome) = self
                .continue_in_new_thread(job, instance, epoch, &snapshot)
                .await
        {
            return outcome;
        }

        // Step 7: send, as the phone would.
        if by_user {
            self.autopilot_exempt_turns(&target.id, &job.thread_id, true);
        }
        let sent = self
            .native_call(
                &target.id,
                "thread.send",
                json!({"instance_id": instance, "epoch": epoch,
                    "thread_id": job.thread_id, "text": job.text}),
                Some(&job.request_id),
            )
            .await;
        // A message held in Zed's queue enters the thread later, when the turn ends.
        let mut queued = false;
        let delivered = match sent {
            Ok(result) => {
                queued = result["outcome"] == "queued";
                if job.forced && queued {
                    let pushed = self
                        .native_call(
                            &target.id,
                            "thread.queue.send_now",
                            json!({"instance_id": instance, "epoch": epoch,
                                "thread_id": job.thread_id,
                                "queue_entry_id": result["queue_entry_id"]}),
                            None,
                        )
                        .await;
                    if let Err(code) = pushed {
                        // It stays in the Zed queue, which is still a delivery.
                        self.job_log(job, "skipped", &format!("send_now {code}"))
                            .await;
                    }
                }
                true
            }
            Err(code) if code == "TRANSPORT" => self
                .native_call(
                    &target.id,
                    "request.status",
                    json!({"instance_id": instance, "epoch": epoch,
                        "original_request_id": job.request_id}),
                    None,
                )
                .await
                .is_ok_and(|status| status["known"] == true),
            Err(code)
                if matches!(
                    code.as_str(),
                    "INSTANCE_UNAVAILABLE" | "RATE_LIMITED" | "BUSY"
                ) =>
            {
                return defer(NOT_READY_DEFER, "deferred", code);
            }
            Err(code)
                if code == "UNSUPPORTED_CAPABILITY" && in_series && job.text == COMPACT_COMMAND =>
            {
                // The agent has nothing to compact with: skip the step, keep the series.
                self.job_log(job, "skipped", "compact_unsupported").await;
                return Outcome::Sent;
            }
            Err(code) => {
                return drop_job(
                    "failed",
                    code,
                    Some(format!("Автопилот: не удалось отправить в «{title}»")),
                );
            }
        };
        if !delivered {
            // Unknown delivery stays unknown: never resend blindly.
            return drop_job(
                "failed",
                "delivery_unknown",
                Some(format!(
                    "Автопилот: неизвестно, дошло ли сообщение в «{title}»"
                )),
            );
        }
        self.set_remote_thread(&target.id, &job.thread_id, true)
            .await;
        self.mutate_persisted(|state| {
            state
                .autopilot
                .flags_mut(&job.target_id, &job.thread_id, &day)
                .actions_today += u32::from(!in_series);
        })
        .await;
        self.job_log(job, "continued", "").await;
        if !queued {
            let gateway = self.clone();
            let job = job.clone();
            let title = title.clone();
            tokio::spawn(async move { gateway.confirm_delivery(job, title).await });
        }
        // A series is announced once, when all its cycles are done.
        if !in_series {
            let body = format!("Автопилот: продолжил «{title}»");
            self.autopilot_push(&job.target_id, &job.thread_id, &snapshot, body)
                .await;
        }
        Outcome::Sent
    }

    /// `autopilot.status|schedule|cancel|thread|settings|history`.
    pub(super) async fn autopilot_rpc(
        &self,
        method: &str,
        target_id: Option<&str>,
        params: &Value,
    ) -> (StatusCode, Result<Value, Value>) {
        if !params.is_object() && !params.is_null() {
            return bad_request();
        }
        let target = || {
            self.target(params["target_id"].as_str().or(target_id))
                .map(|target| target.id.clone())
        };
        match method {
            "autopilot.status" => (
                StatusCode::OK,
                Ok(self.0.persisted.lock().await.autopilot.status()),
            ),
            "autopilot.schedule" => {
                let Ok(target_id) = target() else {
                    return unknown_target();
                };
                let Some(thread_id) = valid_thread_id(&params["thread_id"]) else {
                    return bad_request();
                };
                let now = now_seconds();
                let Some(at) = params["at"].as_i64() else {
                    return bad_request();
                };
                if at <= now || at > now + SCHEDULE_HORIZON {
                    return bad_request();
                }
                let given = |name: &str| params.get(name).filter(|value| !value.is_null());
                let text = match given("text") {
                    None => None,
                    Some(text) => match text.as_str().and_then(scheduled_text) {
                        Some(text) => Some(text),
                        None => return bad_request(),
                    },
                };
                let sequence = match given("messages") {
                    None => None,
                    Some(_) => match parse_sequence(params) {
                        Some(sequence) if text.is_none() => Some(sequence),
                        _ => return bad_request(),
                    },
                };
                self.schedule_user_job(&target_id, thread_id, at, text, sequence)
                    .await
            }
            "autopilot.cancel" => {
                let Some(job_id) = params["job_id"]
                    .as_str()
                    .and_then(|id| Uuid::parse_str(id).ok())
                else {
                    return bad_request();
                };
                let cancelled = self
                    .change_persisted(|state| {
                        let job = state
                            .autopilot
                            .jobs
                            .iter()
                            .position(|job| job.job_id == job_id)
                            .map(|index| state.autopilot.jobs.remove(index));
                        (job.is_some(), job)
                    })
                    .await;
                if let Some(job) = &cancelled {
                    self.job_log(job, "cancelled", "user").await;
                }
                (
                    StatusCode::OK,
                    Ok(json!({"cancelled": cancelled.is_some()})),
                )
            }
            "autopilot.run_now" | "autopilot.update" => {
                let Some(job_id) = params["job_id"]
                    .as_str()
                    .and_then(|id| Uuid::parse_str(id).ok())
                else {
                    return bad_request();
                };
                let given = |name: &str| params.get(name).filter(|value| !value.is_null());
                let now = now_seconds();
                let run_now = method == "autopilot.run_now";
                let text = match given("text") {
                    None => None,
                    Some(text) => match text.as_str().and_then(scheduled_text) {
                        Some(text) => Some(text),
                        None => return bad_request(),
                    },
                };
                let at = match given("at") {
                    None => None,
                    Some(at) => match at.as_i64() {
                        Some(at) if at > now && at <= now + SCHEDULE_HORIZON => Some(at),
                        _ => return bad_request(),
                    },
                };
                let series = match given("messages") {
                    None => None,
                    Some(_) => match parse_series_edit(params) {
                        Some(edit) if !run_now && text.is_none() => Some(edit),
                        _ => return bad_request(),
                    },
                };
                if !run_now && text.is_none() && at.is_none() && series.is_none() {
                    return bad_request();
                }
                let job = self
                    .change_persisted(|state| {
                        let jobs = &mut state.autopilot.jobs;
                        let job = jobs.iter_mut().find(|job| job.job_id == job_id).map(|job| {
                            if run_now {
                                job.send_now(now);
                            } else if let Some(edit) = series {
                                job.replan(edit, at)?;
                            } else {
                                job.edit(text, at);
                            }
                            Ok(job.clone())
                        });
                        jobs.sort_by_key(|job| job.at);
                        (matches!(job, Some(Ok(_))), job)
                    })
                    .await;
                let job = match job {
                    Some(Ok(job)) => job,
                    Some(Err(EditError::Changed)) => {
                        return (StatusCode::CONFLICT, Err(json!({"code": "JOB_CHANGED"})));
                    }
                    Some(Err(EditError::Invalid)) => return bad_request(),
                    None => {
                        return (StatusCode::NOT_FOUND, Err(json!({"code": "UNKNOWN_JOB"})));
                    }
                };
                if run_now {
                    self.wake_runner();
                } else {
                    self.job_log(&job, "scheduled", &format!("at {}", local_clock(job.at)))
                        .await;
                }
                (StatusCode::OK, Ok(json!({"job": job})))
            }
            "autopilot.thread" => {
                let Ok(target_id) = target() else {
                    return unknown_target();
                };
                let Some(thread_id) = valid_thread_id(&params["thread_id"]) else {
                    return bad_request();
                };
                match params.get("auto_continue").filter(|value| !value.is_null()) {
                    None => {}
                    Some(Value::Bool(enabled)) => {
                        self.set_auto_continue(&target_id, thread_id, *enabled)
                            .await;
                    }
                    Some(_) => return bad_request(),
                }
                (
                    StatusCode::OK,
                    Ok(self.thread_status(&target_id, thread_id).await),
                )
            }
            "autopilot.settings" => {
                let current = self.0.persisted.lock().await.autopilot.settings.clone();
                let Some(settings) = updated_settings(&current, params) else {
                    return bad_request();
                };
                let saved = settings.clone();
                self.mutate_persisted(|state| state.autopilot.settings = saved)
                    .await;
                (StatusCode::OK, Ok(json!({"settings": settings})))
            }
            "autopilot.history" => {
                let target_id = match params.get("target_id").filter(|value| !value.is_null()) {
                    None => None,
                    Some(_) => match target() {
                        Ok(target_id) => Some(target_id),
                        Err(_) => return unknown_target(),
                    },
                };
                let thread_id = match params.get("thread_id").filter(|value| !value.is_null()) {
                    None => None,
                    Some(value) => match valid_thread_id(value) {
                        Some(thread_id) => Some(thread_id.to_owned()),
                        None => return bad_request(),
                    },
                };
                let optional_number = |name: &str| match params.get(name).filter(|v| !v.is_null()) {
                    None => Ok(None),
                    Some(value) => value.as_i64().map(Some).ok_or(()),
                };
                let (Ok(before), Ok(before_id), Ok(limit)) = (
                    optional_number("before"),
                    optional_number("before_id"),
                    optional_number("limit"),
                ) else {
                    return bad_request();
                };
                let limit = limit.unwrap_or(50);
                if !(1..=200).contains(&limit) {
                    return bad_request();
                }
                let query = db::HistoryQuery {
                    target_id,
                    thread_id,
                    before,
                    before_id,
                    limit: limit as u32,
                };
                let rows = {
                    let query = query.clone();
                    self.0
                        .database
                        .run(move |connection| db::history(connection, &query))
                        .await
                };
                match rows {
                    Some(rows) => (StatusCode::OK, Ok(rows)),
                    // Without the database only the recent log in state.json is there.
                    None => (
                        StatusCode::OK,
                        Ok(self
                            .0
                            .persisted
                            .lock()
                            .await
                            .autopilot
                            .recent_history(&query)),
                    ),
                }
            }
            _ => (
                StatusCode::FORBIDDEN,
                Err(json!({"code": "UNSUPPORTED_CAPABILITY"})),
            ),
        }
    }

    async fn thread_status(&self, target_id: &str, thread_id: &str) -> Value {
        let persisted = self.0.persisted.lock().await;
        let autopilot = &persisted.autopilot;
        let day = today();
        let mut flags = autopilot
            .flags(target_id, thread_id)
            .cloned()
            .unwrap_or_else(|| default_flags(target_id, thread_id, &day));
        flags.auto_continue = autopilot.auto_continue(target_id, thread_id);
        if flags.day != day {
            flags.day = day;
            flags.actions_today = 0;
        }
        let jobs = autopilot
            .jobs
            .iter()
            .filter(|job| job.target_id == target_id && job.thread_id == thread_id)
            .collect::<Vec<_>>();
        json!({
            "thread": flags,
            "enabled": autopilot.settings.enabled,
            "active": autopilot.active(target_id, thread_id),
            "daily_limit": autopilot.settings.daily_limit,
            "compact_enabled": autopilot.settings.compact_enabled,
            "jobs": jobs,
        })
    }

    async fn schedule_user_job(
        &self,
        target_id: &str,
        thread_id: &str,
        at: i64,
        text: Option<String>,
        sequence: Option<Sequence>,
    ) -> (StatusCode, Result<Value, Value>) {
        let job = self
            .change_persisted(|state| {
                let autopilot = &mut state.autopilot;
                let text = sequence
                    .as_ref()
                    .and_then(Sequence::text)
                    .map(str::to_owned)
                    .or(text)
                    .unwrap_or_else(|| autopilot.settings.continue_text.clone());
                let mut job = new_job(
                    target_id,
                    thread_id,
                    "continue",
                    at,
                    &text,
                    "user",
                    now_seconds(),
                );
                job.sequence = sequence;
                let added = autopilot.add_job(job.clone());
                (added, added.then_some(job))
            })
            .await;
        match job {
            Some(job) => {
                self.job_log(&job, "scheduled", &format!("at {}", local_clock(at)))
                    .await;
                (StatusCode::OK, Ok(json!({"job": job})))
            }
            None => (
                StatusCode::TOO_MANY_REQUESTS,
                Err(json!({"code": "RATE_LIMITED"})),
            ),
        }
    }

    async fn set_auto_continue(
        &self,
        target_id: &str,
        thread_id: &str,
        enabled: bool,
    ) -> ThreadFlags {
        let day = today();
        let flags = self
            .mutate_persisted(|state| {
                let autopilot = &mut state.autopilot;
                if !enabled {
                    // Automatic jobs of this thread go; times the user set stay.
                    autopilot.jobs.retain(|job| {
                        !(job.target_id == target_id
                            && job.thread_id == thread_id
                            && job.reason != "user")
                    });
                }
                if enabled
                    && let Some(handoff) = autopilot
                        .handoffs
                        .get_mut(&remote_thread_key(target_id, thread_id))
                    && handoff.finished()
                {
                    handoff.paused = false;
                }
                let enabled = enabled && !autopilot.handoff_paused(target_id, thread_id);
                let flags = autopilot.flags_mut(target_id, thread_id, &day);
                flags.auto_continue = enabled;
                flags.clone()
            })
            .await;
        self.autopilot_log(log_entry(
            target_id,
            thread_id,
            if flags.auto_continue {
                "auto_on"
            } else {
                "auto_off"
            },
            "user",
            "",
        ))
        .await;
        flags
    }

    /// A phone `thread.send` whose text is `/auto …`: handled here, never sent to the agent.
    pub(super) async fn autopilot_command(
        &self,
        target_id: &str,
        thread_id: &str,
        command: AutoCommand,
    ) -> Result<String, &'static str> {
        match command {
            AutoCommand::On => {
                self.set_auto_continue(target_id, thread_id, true).await;
                let enabled = self.0.persisted.lock().await.autopilot.settings.enabled;
                Ok(if enabled {
                    "Автопродолжение включено для этого треда".into()
                } else {
                    "Автопродолжение включено для этого треда, но автопилот выключен в настройках"
                        .into()
                })
            }
            AutoCommand::Off => {
                self.set_auto_continue(target_id, thread_id, false).await;
                Ok("Автопродолжение выключено для этого треда".into())
            }
            AutoCommand::At(hour, minute) => {
                let at = next_occurrence(&Local::now(), hour, minute).ok_or("INVALID_REQUEST")?;
                match self
                    .schedule_user_job(target_id, thread_id, at, None, None)
                    .await
                {
                    (_, Ok(_)) => Ok(format!("Продолжу в {}", local_clock(at))),
                    (_, Err(_)) => Err("RATE_LIMITED"),
                }
            }
            AutoCommand::Status => {
                let persisted = self.0.persisted.lock().await;
                let autopilot = &persisted.autopilot;
                let flags = autopilot.flags(target_id, thread_id);
                let day = today();
                let actions = flags
                    .filter(|flags| flags.day == day)
                    .map_or(0, |flags| flags.actions_today);
                let jobs = autopilot
                    .jobs
                    .iter()
                    .filter(|job| job.target_id == target_id && job.thread_id == thread_id)
                    .collect::<Vec<_>>();
                let state = if !autopilot.settings.enabled {
                    "выключен в настройках"
                } else if autopilot.auto_continue(target_id, thread_id) {
                    "включено"
                } else {
                    "выключено"
                };
                let mut message = format!("Автопродолжение {state}. Заданий: {}", jobs.len());
                if let Some(next) = jobs.iter().map(|job| job.at).min() {
                    message.push_str(&format!(", ближайшее в {}", local_clock(next)));
                }
                message.push_str(&format!(
                    ". Автодействий сегодня: {actions} из {}. Команды: /auto on, /auto off, /auto at ЧЧ:ММ, /auto status",
                    autopilot.settings.daily_limit
                ));
                Ok(message)
            }
        }
    }
}

fn unknown_target() -> (StatusCode, Result<Value, Value>) {
    (
        StatusCode::NOT_FOUND,
        Err(json!({"code": "UNKNOWN_TARGET"})),
    )
}

/// Applies a partial `autopilot.settings` request; `None` for unknown keys or bad values.
pub(super) fn updated_settings(current: &Settings, params: &Value) -> Option<Settings> {
    let mut settings = current.clone();
    let Some(changes) = params.as_object() else {
        return params.is_null().then_some(settings);
    };
    let number = |value: &Value, range: std::ops::RangeInclusive<u64>| {
        value
            .as_u64()
            .filter(|value| range.contains(value))
            .and_then(|value| u32::try_from(value).ok())
    };
    for (key, value) in changes {
        match key.as_str() {
            "continue_text" => {
                settings.continue_text = value
                    .as_str()
                    .filter(|text| valid_job_text(text))?
                    .to_owned();
            }
            "enabled" => settings.enabled = value.as_bool()?,
            "daily_limit" => settings.daily_limit = number(value, 0..=50)?,
            "allow_zed_start" => settings.allow_zed_start = value.as_bool()?,
            "allow_zed_restart" => settings.allow_zed_restart = value.as_bool()?,
            "compact_enabled" => settings.compact_enabled = value.as_bool()?,
            "compact_percent" => settings.compact_percent = number(value, 5..=100)?,
            // Older apps still send these with every save.
            "warm_enabled" | "warm_text" | "warm_max_interval_minutes" => {}
            "hold_percent" => settings.hold_percent = number(value, 50..=100)?,
            "stop_percent" => settings.stop_percent = number(value, 50..=100)?,
            "hold_min_reset_minutes" => settings.hold_min_reset_minutes = number(value, 0..=1440)?,
            "user_turns_bypass_limits" => settings.user_turns_bypass_limits = value.as_bool()?,
            "stall_minutes" => settings.stall_minutes = number(value, 2..=240)?,
            _ => return None,
        }
    }
    (settings.hold_percent <= settings.stop_percent).then_some(settings)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::FixedOffset;

    fn at(text: &str) -> DateTime<FixedOffset> {
        DateTime::parse_from_rfc3339(text).unwrap()
    }

    fn window(kind: &str, used: f64, resets_at: i64) -> limits::WindowView {
        limits::WindowView {
            kind: kind.into(),
            used_percent: used,
            resets_at: Some(resets_at),
            status: None,
            reset: false,
        }
    }

    #[test]
    fn scheduled_text_allows_only_compact_among_commands() {
        assert_eq!(scheduled_text(" Compact ").as_deref(), Some("/compact"));
        assert_eq!(scheduled_text("/compact").as_deref(), Some("/compact"));
        assert_eq!(scheduled_text("дальше").as_deref(), Some("дальше"));
        assert!(scheduled_text("/remote-control").is_none());
        assert!(scheduled_text("  ").is_none());
    }

    #[test]
    fn sequences_are_validated() {
        let parsed = parse_sequence(&json!({"messages": ["Compact", "дальше"], "cycles": 10}))
            .expect("valid");
        assert_eq!(parsed.messages, ["/compact", "дальше"]);
        assert_eq!((parsed.cycles, parsed.pause_minutes), (10, 0));
        for bad in [
            json!({"messages": []}),
            json!({"messages": ["a", ""]}),
            json!({"messages": vec!["a"; 11]}),
            json!({"messages": ["a"], "cycles": 0}),
            json!({"messages": ["a"], "cycles": 51}),
            json!({"messages": ["a"], "pause_minutes": 1441}),
        ] {
            assert!(parse_sequence(&bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn a_series_repeats_its_messages_and_ends() {
        let mut job = new_job("d", "t", "continue", 0, "/compact", "user", 0);
        job.sequence = parse_sequence(
            &json!({"messages": ["/compact", "дальше"], "cycles": 2, "pause_minutes": 5}),
        );
        let mut sent = vec![job.text.clone()];
        let mut request_ids = vec![job.request_id.clone()];
        job.attempts = 3;
        while job.advance(1000) {
            assert_eq!((job.at, job.attempts), (1300, 0));
            assert!(!request_ids.contains(&job.request_id));
            sent.push(job.text.clone());
            request_ids.push(job.request_id.clone());
        }
        assert_eq!(sent, ["/compact", "дальше", "/compact", "дальше"]);
        assert!(!new_job("d", "t", "continue", 0, "a", "user", 0).advance(0));
    }

    #[test]
    fn a_series_can_be_replanned_while_it_waits() {
        let mut job = new_job("d", "t", "continue", 500, "a", "rate_limit", 0);
        job.sequence = parse_sequence(&json!({"messages": ["a", "b"], "cycles": 3}));
        for now in 1..=3 {
            assert!(job.advance(now));
        }
        // Second cycle, the second message is next.
        assert_eq!(job.text, "b");
        let id = job.request_id.clone();
        let edit = |value: Value| parse_series_edit(&value).expect("valid edit");

        let stale = edit(json!({"messages": ["a"], "cycles": 3, "position": 2}));
        assert_eq!(job.replan(stale, None), Err(EditError::Changed));

        let longer = edit(json!({"messages": ["x", "b", "y"], "cycles": 4,
            "pause_minutes": 7, "position": 3}));
        assert_eq!(job.replan(longer, Some(900)), Ok(()));
        let sequence = job.sequence.clone().expect("series");
        assert_eq!(
            (sequence.position, sequence.cycles, sequence.pause_minutes),
            (4, 4, 7)
        );
        assert_eq!(
            (job.at, job.text.as_str(), job.reason.as_str()),
            (900, "b", "user")
        );
        // The same message keeps its delivery id.
        assert_eq!(job.request_id, id);

        // The waiting message and everything after it removed: the next cycle starts.
        let shorter = edit(json!({"messages": ["x"], "cycles": 3, "position": 4, "next_step": 1}));
        assert_eq!(job.replan(shorter, None), Ok(()));
        assert_eq!(
            job.sequence.as_ref().map(|sequence| sequence.position),
            Some(2)
        );
        assert_eq!((job.at, job.text.as_str()), (900, "x"));
        assert_ne!(job.request_id, id);

        // Fewer cycles than are already done leave nothing to send.
        let over = edit(json!({"messages": ["x"], "cycles": 2, "position": 2}));
        assert_eq!(job.replan(over, None), Err(EditError::Invalid));
        let beyond = edit(json!({"messages": ["x"], "cycles": 5, "position": 2, "next_step": 2}));
        assert_eq!(job.replan(beyond, None), Err(EditError::Invalid));

        for bad in [
            json!({"messages": ["a"], "position": 0}),
            json!({"messages": ["a"], "cycles": 1}),
            json!({"messages": [""], "cycles": 1, "position": 0}),
        ] {
            assert!(parse_series_edit(&bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn a_series_is_announced_once_when_it_is_over() {
        let done = Some(NotificationEvent::Done);
        let mut state = AutopilotState::default();
        let mut job = new_job("d", "t", "continue", 0, "a", "user", 0);
        job.sequence = parse_sequence(&json!({"messages": ["a"], "cycles": 3}));
        assert!(job.advance(0));
        state.jobs.push(job);
        assert_eq!(
            state.series_alert("d", "t", done, false, 10),
            SeriesAlert::Silent
        );
        let failed = Some(NotificationEvent::Error);
        assert_eq!(
            state.series_alert("d", "t", failed, false, 10),
            SeriesAlert::Usual
        );
        assert_eq!(
            state.series_alert("d", "other", done, false, 10),
            SeriesAlert::Usual
        );

        state.jobs.clear();
        let finished = FinishedSeries {
            target_id: "d".to_owned(),
            thread_id: "t".to_owned(),
            at: 100,
            messages: 3,
        };
        state.finished_series.push(finished.clone());
        // Idle right after the send: the last turn may not have started yet.
        assert_eq!(
            state.series_alert("d", "t", None, true, 101),
            SeriesAlert::Usual
        );
        assert_eq!(
            state.series_alert("d", "t", done, false, 102),
            SeriesAlert::Completed(3)
        );
        assert_eq!(
            state.series_alert("d", "t", done, false, 103),
            SeriesAlert::Usual
        );

        // No turn was seen (it was too short, or `/compact` was skipped).
        state.finished_series.push(finished.clone());
        assert_eq!(
            state.series_alert("d", "t", None, false, 200),
            SeriesAlert::Usual
        );
        assert_eq!(
            state.series_alert("d", "t", None, true, 200),
            SeriesAlert::Completed(3)
        );

        state.finished_series.push(finished);
        let late = 100 + SERIES_ANNOUNCE_TTL;
        assert_eq!(
            state.series_alert("d", "t", done, true, late),
            SeriesAlert::Usual
        );
    }

    #[test]
    fn send_now_and_edit_change_the_waiting_job() {
        let mut job = new_job("d", "t", "continue", 500, "a", "rate_limit", 0);
        job.sequence = parse_sequence(&json!({"messages": ["a", "b"], "cycles": 2}));
        let first_id = job.request_id.clone();
        job.edit(Some("c".to_owned()), Some(900));
        assert_eq!(
            (job.at, job.text.as_str(), job.reason.as_str()),
            (900, "c", "user")
        );
        assert_ne!(job.request_id, first_id);
        job.send_now(100);
        assert!(job.forced && job.at == 100);
        assert!(job.advance(100) && !job.forced);
        assert!(job.advance(200));
        assert_eq!(job.text, "c");
    }

    #[test]
    fn the_users_sends_retry_failures_for_a_window_not_a_count() {
        let mut job = new_job("d", "t", "continue", 1_000, "a", "user", 0);
        job.attempts = MAX_DEFERS;
        let first = retry_decision(&job, true, true, 1_000);
        assert_eq!(
            first,
            RetryDecision {
                exhausted: false,
                counted: false,
                failing_since: Some(1_000),
                first_failure: true,
            }
        );
        job.failing_since = first.failing_since;
        job.at = 5_000;
        let later = retry_decision(&job, true, true, 1_000 + RETRY_WINDOW - 1);
        assert!(!later.exhausted && !later.first_failure);
        assert_eq!(later.failing_since, Some(1_000));
        assert!(retry_decision(&job, true, true, 1_000 + RETRY_WINDOW).exhausted);
        // Waiting for the user's answer still counts, and ends the failure streak.
        let waiting = retry_decision(&job, true, false, 2_000);
        assert!(waiting.counted && waiting.exhausted && waiting.failing_since.is_none());
    }

    #[test]
    fn automatic_jobs_count_failures_but_not_waiting_for_zed() {
        let mut job = new_job("d", "t", "continue", 1_000, "продолжай", "rate_limit", 0);
        job.attempts = MAX_DEFERS - 1;
        assert!(retry_decision(&job, true, true, 1_000).exhausted);
        let zed_down = retry_decision(&job, false, true, 1_000);
        assert!(!zed_down.exhausted && !zed_down.counted);
        job.failing_since = Some(1_000);
        assert!(retry_decision(&job, false, true, 1_000 + RETRY_WINDOW).exhausted);
    }

    #[test]
    fn a_clock_jump_means_the_machine_slept() {
        let start = Instant::now();
        let later = start + Duration::from_secs(15);
        assert_eq!(woke_up_quiet_until((1_000, start), (1_015, later)), None);
        assert_eq!(
            woke_up_quiet_until((1_000, start), (2_815, later)),
            Some(2_815 + AFTER_WAKE)
        );
    }

    #[test]
    fn finds_the_sent_message_in_the_thread_tail() {
        let snapshot = json!({"entries_markdown": [
            "## User\n\nпродолжай\n\n", "## Assistant\n\nпродолжай работу\n\n"]});
        assert!(has_user_message(&snapshot, " продолжай "));
        assert!(!has_user_message(&snapshot, "работу"));
        assert!(!has_user_message(&Value::Null, "продолжай"));
        assert_eq!(
            job_place(&json!({"workspace_label": "openpost", "host_label": "guibot2"})),
            "openpost @ guibot2"
        );
    }

    #[test]
    fn rescheduling_forgets_earlier_failures() {
        let mut job = new_job("d", "t", "continue", 1_000, "a", "user", 0);
        job.failing_since = Some(1_000);
        job.edit(None, Some(9_000));
        assert_eq!(job.failing_since, None);
        job.failing_since = Some(9_000);
        job.send_now(9_500);
        assert_eq!(job.failing_since, None);
    }

    #[test]
    fn state_without_running_turns_still_loads() {
        let state: AutopilotState =
            serde_json::from_value(json!({"jobs": [{"job_id": Uuid::nil(), "target_id": "d",
                "thread_id": "t", "kind": "continue", "at": 1, "text": "a", "reason": "user",
                "created_at": 0, "attempts": 0}]}))
            .unwrap_or_default();
        assert_eq!(state.jobs.len(), 1);
        assert_eq!(state.jobs[0].failing_since, None);
        assert!(state.running.is_empty());
    }

    #[test]
    fn parses_auto_commands() {
        assert_eq!(parse_auto("/auto continue"), Some(AutoCommand::On));
        assert_eq!(parse_auto("  /auto ON "), Some(AutoCommand::On));
        assert_eq!(parse_auto("/auto off"), Some(AutoCommand::Off));
        assert_eq!(parse_auto("/auto at 14:30"), Some(AutoCommand::At(14, 30)));
        assert_eq!(parse_auto("/auto at 7:05"), Some(AutoCommand::At(7, 5)));
        assert_eq!(parse_auto("/auto at 25:00"), Some(AutoCommand::Status));
        assert_eq!(parse_auto("/auto"), Some(AutoCommand::Status));
        assert_eq!(parse_auto("/auto status"), Some(AutoCommand::Status));
        assert_eq!(parse_auto("/auto whatever"), Some(AutoCommand::Status));
        assert_eq!(parse_auto("/autocomplete"), None);
        assert_eq!(parse_auto("please /auto on"), None);
        assert_eq!(parse_auto("продолжай"), None);
    }

    #[test]
    fn next_occurrence_is_today_or_tomorrow() {
        let now = at("2026-11-27T14:00:00+03:00");
        assert_eq!(
            next_occurrence(&now, 14, 30),
            Some(at("2026-11-27T14:30:00+03:00").timestamp())
        );
        assert_eq!(
            next_occurrence(&now, 9, 0),
            Some(at("2026-11-28T09:00:00+03:00").timestamp())
        );
        assert_eq!(
            next_occurrence(&now, 14, 0),
            Some(at("2026-11-28T14:00:00+03:00").timestamp())
        );
    }

    #[test]
    fn classifies_rate_limit_errors() {
        for text in [
            "rate_limit_exceeded Rate limit reached Anthropic's rate limit was reached.",
            "Claude AI usage limit reached|1795787661",
            "You've hit your usage limit. Try again at 3:45 PM.",
            "HTTP 429 Too Many Requests",
            "5-hour limit reached ∙ resets 3pm",
            "Достигнут лимит использования",
        ] {
            assert!(looks_like_rate_limit(text), "{text}");
        }
        for text in [
            "prompt_too_large Context too large",
            "authentication_required Authentication required",
            "The selected model refused this request.",
        ] {
            assert!(!looks_like_rate_limit(text), "{text}");
        }
    }

    #[test]
    fn parses_reset_moments_from_error_text() {
        let now = at("2026-11-27T14:00:00+03:00");
        let base = now.timestamp();
        assert_eq!(
            parse_reset_text("Claude AI usage limit reached|1795787661", &now),
            Some(1795787661)
        );
        assert_eq!(
            parse_reset_text("limit reached, resets at 2026-11-27T16:30:00Z.", &now),
            Some(at("2026-11-27T16:30:00Z").timestamp())
        );
        assert_eq!(
            parse_reset_text(
                "You've hit your usage limit, try again in 2 hours 5 minutes.",
                &now
            ),
            Some(base + 2 * 3600 + 5 * 60)
        );
        assert_eq!(
            parse_reset_text("usage limit; try again in 4h12m", &now),
            Some(base + 4 * 3600 + 12 * 60)
        );
        assert_eq!(
            parse_reset_text("Лимит исчерпан, попробуйте через 3 ч 10 мин", &now),
            Some(base + 3 * 3600 + 600)
        );
        assert_eq!(
            parse_reset_text("Try again at 3:45 PM.", &now),
            Some(at("2026-11-27T15:45:00+03:00").timestamp())
        );
        assert_eq!(
            parse_reset_text("5-hour limit reached ∙ resets 1am (Europe/Moscow)", &now),
            Some(at("2026-11-28T01:00:00+03:00").timestamp())
        );
        assert_eq!(
            parse_reset_text("лимит, сброс в 18:20", &now),
            Some(at("2026-11-27T18:20:00+03:00").timestamp())
        );
        assert_eq!(parse_reset_text("HTTP 429 Too Many Requests", &now), None);
        assert_eq!(
            parse_reset_text("rate limit reached in the API", &now),
            None
        );
    }

    #[test]
    fn rate_limit_resume_falls_back_to_limits_then_half_an_hour() {
        let now = at("2026-11-27T14:00:00+03:00");
        let base = now.timestamp();
        assert_eq!(
            rate_limit_resume_at("try again in 10 minutes", &now, &[], 95),
            base + 600 + 120
        );
        let windows = [
            window("five_hour", 97.0, base + 5000),
            window("seven_day", 40.0, base + 90_000),
        ];
        assert_eq!(
            rate_limit_resume_at("usage limit reached", &now, &windows, 95),
            base + 5000 + 120
        );
        assert_eq!(
            rate_limit_resume_at("usage limit reached", &now, &[], 95),
            base + 1800 + 120
        );
    }

    #[test]
    fn budget_hold_needs_a_full_window_with_a_distant_reset() {
        let now = 1_000_000;
        let full_far = [
            window("five_hour", 96.0, now + 7200),
            window("seven_day", 50.0, now + 90_000),
        ];
        assert_eq!(hold_until(&full_far, now, 95, 60), Some(now + 7200));
        let full_near = [window("five_hour", 96.0, now + 1800)];
        assert_eq!(hold_until(&full_near, now, 95, 60), None);
        assert_eq!(holding_until(&full_near, now, 95), Some(now + 1800));
        let below = [window("five_hour", 80.0, now + 7200)];
        assert_eq!(hold_until(&below, now, 95, 60), None);
        let mut reset = window("five_hour", 0.0, now - 10);
        reset.reset = true;
        assert_eq!(hold_until(&[reset], now, 95, 60), None);
        // Both windows full: wait for the later reset.
        let both = [
            window("five_hour", 99.0, now + 7200),
            window("seven_day", 100.0, now + 80_000),
        ];
        assert_eq!(hold_until(&both, now, 95, 60), Some(now + 80_000));
    }

    #[test]
    fn hard_stop_needs_stop_percent_and_a_distant_reset() {
        let now = 1_000_000;
        let settings = Settings::default();
        let stop = |windows: &[limits::WindowView]| {
            hold_until(
                windows,
                now,
                settings.stop_percent,
                settings.hold_min_reset_minutes,
            )
        };
        // 97 %: held (no automatic continues) but not stopped.
        let held = [window("five_hour", 97.0, now + 3 * 3600)];
        assert_eq!(stop(&held), None);
        assert_eq!(
            hold_until(
                &held,
                now,
                settings.hold_percent,
                settings.hold_min_reset_minutes
            ),
            Some(now + 3 * 3600)
        );
        assert_eq!(
            stop(&[window("five_hour", 98.0, now + 3 * 3600)]),
            Some(now + 3 * 3600)
        );
        // Reset within the hour: the turn may finish.
        assert_eq!(stop(&[window("five_hour", 99.5, now + 50 * 60)]), None);
        // The weekly window alone can stop too.
        assert_eq!(
            stop(&[
                window("five_hour", 10.0, now + 600),
                window("seven_day", 98.5, now + 86_400)
            ]),
            Some(now + 86_400)
        );
    }

    #[test]
    fn context_percent_needs_a_known_window() {
        let row = json!({"context": {"used_tokens": 260_000, "max_tokens": 1_000_000}});
        assert_eq!(context_percent(&row), Some(26));
        assert_eq!(context_percent(&json!({"context": null})), None);
        let empty = json!({"context": {"used_tokens": 5, "max_tokens": 0}});
        assert_eq!(context_percent(&empty), None);
    }

    #[test]
    fn a_new_thread_gets_the_old_ones_model_and_mode() {
        let old = json!({"configuration_owner": "external_agent", "model": null,
        "profile_id": null, "thinking_enabled": null,
        "modes": {"current": "bypassPermissions"},
        "config_options": [
            {"id": "mode", "category": "mode", "current_value": "bypassPermissions"},
            {"id": "effort", "category": "thought_level", "current_value": "high"},
            {"id": "model", "category": "model", "current_value": "opus"},
            {"id": "fast", "category": null, "current_value": "false"},
        ]});
        let new = json!({"model": null, "profile_id": null, "thinking_enabled": null,
        "modes": {"current": "default"},
        "config_options": [
            {"id": "mode", "current_value": "default"},
            {"id": "effort", "current_value": "medium"},
            {"id": "model", "current_value": "sonnet"},
            {"id": "fast", "current_value": "false"},
        ]});
        assert_eq!(
            settings_changes(&old, &new),
            [
                json!({"config_option": {"id": "model", "value": "opus"}}),
                json!({"config_option": {"id": "effort", "value": "high"}}),
                json!({"config_option": {"id": "mode", "value": "bypassPermissions"}}),
                json!({"mode_id": "bypassPermissions"}),
            ]
        );
        assert!(settings_changes(&old, &old).is_empty());
    }

    #[test]
    fn a_handoff_title_is_marked_once_and_fits_the_bridge() {
        assert_eq!(handoff_title("Фикс"), "Фикс (продолжение)");
        assert_eq!(handoff_title("Фикс (продолжение)"), "Фикс (продолжение)");
        assert!(handoff_title(&"🙂".repeat(80)).len() <= 128);
    }

    /// A Zed bridge on a Unix socket with one Claude thread, recording what it is asked.
    #[derive(Default)]
    struct FakeZed {
        calls: Vec<(String, Value)>,
        context_percent: u64,
        generating: bool,
        cannot_save_context: bool,
        long_context: bool,
    }

    impl FakeZed {
        fn answer(&mut self, method: &str, params: &Value) -> Result<Value, &'static str> {
            self.calls.push((method.to_owned(), params.clone()));
            let thread_id = params["thread_id"].as_str().unwrap_or("old-thread");
            Ok(match method {
                "instance.info" => {
                    json!({"instance_id": "i", "epoch": "e", "capabilities": ["thread.handoff"]})
                }
                "thread.list" => json!({"threads": [{"thread_id": "old-thread",
                    "context": {"used_tokens": self.context_percent, "max_tokens": 100}}]}),
                "thread.snapshot" => json!({"instance_id": "i", "epoch": "e",
                    "thread_id": thread_id, "title": "Фикс", "project_id": "p",
                    "agent": {"id": "claude-acp", "name": "Claude Agent"},
                    "status": if self.generating { "Generating" } else { "Idle" },
                    "current_turn_id": self.generating.then_some(7),
                    "pending_approvals": []}),
                "thread.elicitations" => json!({"elicitations": []}),
                "thread.create.options" => {
                    json!({"source":{"project_id":"p","agent_id":"claude-acp","title":"Фикс"}, "agents": [
                        {"id":"claude-acp", "name":"Claude Agent"},
                        {"id":"codex", "name":"Codex"},
                    ]})
                }
                "thread.context.save" if params["handoff"] == true && self.generating => {
                    return Err("BUSY");
                }
                "thread.context.save" if self.cannot_save_context => {
                    return Err("UNSUPPORTED_CAPABILITY");
                }
                "thread.context.save" => json!({"abs_path": "/p/.zlink/ctx/saved.md",
                    "relative_path": ".zlink/ctx/saved.md", "size": if self.long_context { 300_000 } else { 2000 }, "local": true}),
                "thread.create" => json!({"outcome": "ready", "thread_id": "new-thread"}),
                "thread.settings" => json!({"configuration_owner": "external_agent",
                "modes": {"current": if thread_id == "old-thread" {
                    "bypassPermissions"
                } else {
                    "default"
                }}}),
                "thread.send" | "thread.handoff.send" => json!({"outcome": "sent"}),
                _ => json!({}),
            })
        }

        fn sent(&self) -> Vec<(String, String)> {
            self.calls
                .iter()
                .filter(|(method, _)| method == "thread.send")
                .map(|(_, params)| {
                    let text = |name: &str| params[name].as_str().unwrap_or("").to_owned();
                    (text("thread_id"), text("text"))
                })
                .collect()
        }

        fn count(&self, method: &str) -> usize {
            self.calls.iter().filter(|call| call.0 == method).count()
        }
    }

    struct Harness {
        gateway: Gateway,
        zed: Arc<std::sync::Mutex<FakeZed>>,
        directory: std::path::PathBuf,
    }

    impl Drop for Harness {
        fn drop(&mut self) {
            if let Err(error) = std::fs::remove_dir_all(&self.directory) {
                eprintln!("cannot remove the test directory: {error}");
            }
        }
    }

    impl Harness {
        fn new() -> Self {
            use std::os::unix::fs::{DirBuilderExt, PermissionsExt};

            // Short: a socket path has about a hundred bytes.
            let directory = std::env::temp_dir().join(format!("zl-ap-{}", Uuid::new_v4().simple()));
            std::fs::DirBuilder::new()
                .mode(0o700)
                .create(&directory)
                .unwrap();
            let socket = directory.join("bridge.sock");
            let listener = tokio::net::UnixListener::bind(&socket).unwrap();
            std::fs::set_permissions(&socket, std::fs::Permissions::from_mode(0o600)).unwrap();
            let zed = Arc::new(std::sync::Mutex::new(FakeZed::default()));
            let served = zed.clone();
            tokio::spawn(async move {
                loop {
                    let Ok((stream, _)) = listener.accept().await else {
                        return;
                    };
                    let mut stream = tokio::io::BufReader::new(stream);
                    let mut line = String::new();
                    if tokio::io::AsyncBufReadExt::read_line(&mut stream, &mut line)
                        .await
                        .is_err()
                    {
                        continue;
                    }
                    let Ok(request) = serde_json::from_str::<Value>(&line) else {
                        continue;
                    };
                    let answer = served
                        .lock()
                        .unwrap()
                        .answer(request["method"].as_str().unwrap_or(""), &request["params"]);
                    let mut response = json!({"version": 1, "request_id": request["request_id"]});
                    match answer {
                        Ok(result) => response["result"] = result,
                        Err(code) => response["error"] = json!({"code": code}),
                    }
                    let bytes = format!("{response}\n");
                    if tokio::io::AsyncWriteExt::write_all(&mut stream, bytes.as_bytes())
                        .await
                        .is_err()
                    {
                        continue;
                    }
                }
            });
            let target =
                serde_json::from_value(json!({"id": "local", "label": "Local", "probe": socket}))
                    .unwrap();
            let gateway =
                Gateway::load(directory.join("state"), vec![target], vec![], vec![]).unwrap();
            Self {
                gateway,
                zed,
                directory,
            }
        }

        fn zed(&self) -> std::sync::MutexGuard<'_, FakeZed> {
            self.zed.lock().unwrap()
        }

        /// The five-hour window of Claude, resetting in two hours.
        async fn limit(&self, used_percent: f64) {
            let now = now_seconds();
            let stored = serde_json::from_value(json!({"source": "test", "observed_at": now,
                "windows": [{"kind": "five_hour", "used_percent": used_percent,
                    "resets_at": now + 7200, "observed_at": now}]}))
            .unwrap();
            self.gateway
                .mutate_persisted(|state| state.limits.insert("claude".to_owned(), stored))
                .await;
        }

        async fn jobs(&self) -> Vec<Job> {
            self.gateway.0.persisted.lock().await.autopilot.jobs.clone()
        }

        /// Makes every job due and runs the first one.
        async fn run(&self) {
            let now = now_seconds();
            self.gateway
                .mutate_persisted(|state| {
                    for job in &mut state.autopilot.jobs {
                        job.at = now - 1;
                    }
                })
                .await;
            let job_id = self.jobs().await[0].job_id;
            self.gateway.run_due_job(job_id, now).await;
        }

        async fn snapshot(&self) -> Value {
            self.gateway
                .native_call(
                    "local",
                    "thread.snapshot",
                    json!({"thread_id": "old-thread"}),
                    None,
                )
                .await
                .unwrap()
        }

        /// The hard stop cancels a running turn of the thread.
        async fn cut_off(&self, context: u32) {
            self.zed().generating = true;
            self.zed().context_percent = u64::from(context);
            self.limit(99.5).await;
            let snapshot = self.snapshot().await;
            self.gateway
                .autopilot_budget_stop("local", "old-thread", &snapshot, Some(context))
                .await;
            self.zed().generating = false;
        }
    }

    #[tokio::test]
    async fn manual_handoff_waits_for_stop_and_resumes_without_sending_twice() {
        let harness = Harness::new();
        let gateway = &harness.gateway;
        harness.zed().generating = true;
        let params = json!({"thread_id":"old-thread", "agent_id":"codex"});
        let options = gateway
            .handoff_rpc("thread.handoff.options", Some("local"), &params)
            .await
            .1
            .unwrap();
        assert_eq!(options["agents"], json!([{ "id":"codex", "name":"Codex" }]));
        let advance = || async {
            gateway
                .handoff_rpc("thread.handoff", Some("local"), &params)
                .await
                .1
                .unwrap()
        };
        assert_eq!(advance().await["phase"], "saving");
        assert_eq!(advance().await["phase"], "saving");
        assert_eq!(harness.zed().count("thread.create"), 0);
        assert!(
            !gateway
                .0
                .persisted
                .lock()
                .await
                .autopilot
                .auto_continue("local", "old-thread")
        );
        harness.zed().generating = false;
        assert_eq!(advance().await["phase"], "creating");
        assert_eq!(advance().await["phase"], "sending");
        let ready = advance().await;
        assert_eq!(ready["phase"], "ready");
        assert_eq!(ready["thread_id"], "new-thread");
        assert_eq!(advance().await, ready);
        let reloaded: Persisted = serde_json::from_slice(
            &std::fs::read(harness.directory.join("state/state.json")).unwrap(),
        )
        .unwrap();
        assert!(reloaded.autopilot.handoff_paused("local", "old-thread"));
        let zed = harness.zed();
        assert_eq!(zed.count("thread.create"), 1);
        assert_eq!(zed.count("thread.handoff.send"), 1);
        let (_, sent) = zed
            .calls
            .iter()
            .find(|(method, _)| method == "thread.handoff.send")
            .unwrap();
        assert_eq!(sent["thread_id"], "new-thread");
        assert_eq!(sent["handoff_path"], ".zlink/ctx/saved.md");
        assert!(
            sent["text"]
                .as_str()
                .unwrap()
                .contains("continue from where the previous agent stopped")
        );
    }

    #[tokio::test]
    async fn manual_handoff_sends_a_path_for_a_long_transcript() {
        let harness = Harness::new();
        harness.zed().long_context = true;
        let params = json!({"thread_id":"old-thread", "agent_id":"codex"});
        for phase in ["saving", "creating", "sending", "ready"] {
            let result = harness
                .gateway
                .handoff_rpc("thread.handoff", Some("local"), &params)
                .await
                .1
                .unwrap();
            assert_eq!(result["phase"], phase);
        }
        let zed = harness.zed();
        let (_, sent) = zed
            .calls
            .iter()
            .find(|(method, _)| method == "thread.handoff.send")
            .unwrap();
        assert!(sent.get("handoff_path").is_none());
        assert!(
            sent["text"]
                .as_str()
                .unwrap()
                .contains("/p/.zlink/ctx/saved.md")
        );
    }

    #[tokio::test]
    async fn a_long_thread_held_between_turns_is_compacted_once_and_goes_on_in_place() {
        let harness = Harness::new();
        harness.limit(96.0).await;
        harness.zed().context_percent = 40;
        harness
            .gateway
            .schedule_auto_continue("local", "old-thread", 0, "max_turn_requests")
            .await;

        harness.run().await;
        let compact = ("old-thread".to_owned(), "/compact".to_owned());
        assert_eq!(harness.zed().sent(), std::slice::from_ref(&compact));
        let jobs = harness.jobs().await;
        assert_eq!(jobs[0].stopped_context, Some(40));
        assert!(jobs[0].at > now_seconds() + 3600);

        harness.run().await;
        assert_eq!(harness.zed().sent(), std::slice::from_ref(&compact));

        harness.limit(5.0).await;
        harness.zed().context_percent = 6;
        harness.run().await;
        let sent = harness.zed().sent();
        assert_eq!(
            sent,
            [compact, ("old-thread".to_owned(), "продолжай".to_owned())]
        );
        assert_eq!(harness.zed().count("thread.create"), 0);
        assert!(harness.jobs().await.is_empty());
    }

    #[tokio::test]
    async fn a_short_thread_is_left_alone_by_the_hold() {
        let harness = Harness::new();
        harness.limit(96.0).await;
        harness.zed().context_percent = 25;
        harness
            .gateway
            .schedule_auto_continue("local", "old-thread", 0, "stalled")
            .await;
        harness.run().await;
        assert!(harness.zed().sent().is_empty());
        assert_eq!(harness.jobs().await.len(), 1);
    }

    #[tokio::test]
    async fn a_long_thread_cut_off_mid_work_goes_on_in_a_new_one() {
        let harness = Harness::new();
        harness.cut_off(40).await;
        assert_eq!(harness.zed().count("thread.cancel"), 1);
        assert_eq!(harness.zed().count("thread.context.save"), 1);
        assert!(harness.zed().sent().is_empty());

        harness.limit(5.0).await;
        harness.run().await;
        let jobs = harness.jobs().await;
        assert_eq!(jobs[0].thread_id, "new-thread");
        assert_eq!(jobs[0].stopped_context, None);
        assert!(jobs[0].text.contains("/p/.zlink/ctx/saved.md"));
        assert!(jobs[0].text.ends_with("\n\nпродолжай"));
        {
            let zed = harness.zed();
            let create = zed.calls.iter().find(|call| call.0 == "thread.create");
            let create = &create.unwrap().1;
            assert_eq!(create["agent_id"], "claude-acp");
            assert_eq!(create["project_id"], "p");
            assert_eq!(create["title"], "Фикс (продолжение)");
            let update = zed
                .calls
                .iter()
                .find(|call| call.0 == "thread.settings.update");
            let update = &update.unwrap().1;
            assert_eq!(update["thread_id"], "new-thread");
            assert_eq!(update["mode_id"], "bypassPermissions");
            assert!(zed.sent().is_empty());
        }

        let text = jobs[0].text.clone();
        harness.run().await;
        assert_eq!(harness.zed().sent(), [("new-thread".to_owned(), text)]);
    }

    #[tokio::test]
    async fn switched_off_from_the_desktop_a_long_thread_is_simply_continued() {
        let harness = Harness::new();
        let answer = harness
            .gateway
            .desktop_rpc(&json!({"method": "rpc", "rpc": "autopilot.settings",
                "probe_socket": harness.directory.join("bridge.sock"),
                "params": {"compact_enabled": false}}))
            .await;
        assert_eq!(answer["result"]["settings"]["compact_enabled"], false);
        let status = harness.gateway.thread_status("local", "old-thread").await;
        assert_eq!(status["compact_enabled"], false);

        // Held between turns: nothing to compact.
        harness.limit(96.0).await;
        harness.zed().context_percent = 90;
        harness
            .gateway
            .schedule_auto_continue("local", "old-thread", 0, "stalled")
            .await;
        harness.run().await;
        assert!(harness.zed().sent().is_empty());

        // Cut off mid-work: no copy, no new thread.
        harness.cut_off(90).await;
        assert_eq!(harness.zed().count("thread.context.save"), 0);
        harness.limit(5.0).await;
        harness.run().await;
        assert_eq!(
            harness.zed().sent(),
            [("old-thread".to_owned(), "продолжай".to_owned())]
        );
        assert_eq!(harness.zed().count("thread.create"), 0);
    }

    #[tokio::test]
    async fn an_older_zed_continues_the_same_thread() {
        let harness = Harness::new();
        harness.zed().cannot_save_context = true;
        harness.cut_off(40).await;
        harness.limit(5.0).await;
        harness.run().await;
        assert_eq!(
            harness.zed().sent(),
            [("old-thread".to_owned(), "продолжай".to_owned())]
        );
        assert_eq!(harness.zed().count("thread.create"), 0);
    }

    #[tokio::test]
    async fn a_thread_the_user_wrote_into_is_not_replaced() {
        let harness = Harness::new();
        harness.cut_off(40).await;
        harness
            .gateway
            .autopilot_user_took_over("local", "old-thread")
            .await;
        harness.limit(5.0).await;
        harness.run().await;
        assert_eq!(
            harness.zed().sent(),
            [("old-thread".to_owned(), "продолжай".to_owned())]
        );
    }

    #[tokio::test]
    async fn warm_ups_queued_by_an_older_gateway_are_dropped() {
        let harness = Harness::new();
        harness
            .gateway
            .mutate_persisted(|state| {
                let job = new_job("local", "old-thread", "warm", i64::MAX, "?", "warm", 0);
                state.autopilot.add_job(job);
            })
            .await;
        let gateway = harness.gateway.clone();
        let runner = tokio::spawn(async move { gateway.autopilot_runner().await });
        for _ in 0..100 {
            if harness.jobs().await.is_empty() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        runner.abort();
        assert!(harness.jobs().await.is_empty());
    }

    #[test]
    fn settings_updates_are_validated() {
        let defaults = Settings::default();
        let updated = updated_settings(
            &defaults,
            &json!({"daily_limit": 3, "allow_zed_restart": true, "continue_text": "дальше"}),
        )
        .unwrap();
        assert_eq!(updated.daily_limit, 3);
        assert!(updated.allow_zed_restart);
        assert_eq!(updated.continue_text, "дальше");
        assert_eq!(updated.hold_percent, 95);
        assert!(updated_settings(&defaults, &json!({"daily_limit": 51})).is_none());
        assert!(updated_settings(&defaults, &json!({"hold_percent": 20})).is_none());
        assert!(updated_settings(&defaults, &json!({"hold_percent": 99})).is_none());
        assert!(updated_settings(&defaults, &json!({"compact_percent": 4})).is_none());
        let compact = updated_settings(&defaults, &json!({"compact_percent": 40})).unwrap();
        assert_eq!(compact.compact_percent, 40);
        // What an app from before compaction sends with every save.
        let older = json!({"warm_enabled": true, "warm_text": "?",
            "warm_max_interval_minutes": 55});
        assert_eq!(updated_settings(&defaults, &older), Some(defaults.clone()));
        let stop =
            updated_settings(&defaults, &json!({"stop_percent": 97, "enabled": false})).unwrap();
        assert_eq!(stop.stop_percent, 97);
        assert!(!stop.enabled);
        assert!(updated_settings(&defaults, &json!({"stop_percent": 90})).is_none());
        assert!(updated_settings(&defaults, &json!({"continue_text": "/compact"})).is_none());
        assert!(updated_settings(&defaults, &json!({"continue_text": "  "})).is_none());
        assert!(updated_settings(&defaults, &json!({"stall_minutes": "15"})).is_none());
        assert!(
            !defaults.user_turns_bypass_limits,
            "user turns obey the limits by default"
        );
        let bypass =
            updated_settings(&defaults, &json!({"user_turns_bypass_limits": true})).unwrap();
        assert!(bypass.user_turns_bypass_limits);
        assert!(updated_settings(&defaults, &json!({"user_turns_bypass_limits": 1})).is_none());
        assert!(updated_settings(&defaults, &json!({"unknown": 1})).is_none());
        assert_eq!(
            updated_settings(&defaults, &json!({})),
            Some(defaults.clone())
        );
    }

    #[test]
    fn old_state_gets_default_autopilot_and_daily_counters_roll_over() {
        let state: AutopilotState = serde_json::from_value(json!({})).unwrap();
        assert_eq!(state.settings, Settings::default());
        assert!(state.settings.enabled);
        assert_eq!(state.settings.stop_percent, 98);
        // Older settings without the wave 3 §6 fields get their defaults.
        let old: AutopilotState =
            serde_json::from_value(json!({"settings": {"daily_limit": 2}})).unwrap();
        assert_eq!(old.settings.daily_limit, 2);
        assert!(old.settings.enabled);
        let mut state = state;
        // Every thread is on until switched off.
        assert!(state.auto_continue("d", "t"));
        assert!(state.active("d", "t"));
        state.flags_mut("d", "t", "2026-11-26").actions_today = 5;
        assert_eq!(state.flags_mut("d", "t", "2026-11-26").actions_today, 5);
        assert_eq!(state.flags_mut("d", "t", "2026-11-27").actions_today, 0);
        state.flags_mut("d", "t", "2026-11-27").auto_continue = false;
        assert!(!state.auto_continue("d", "t"));
        assert!(!state.active("d", "t"));
        state.settings.enabled = false;
        assert!(!state.active("d", "other"));
        let job = new_job("d", "t", "continue", 1, "x", "user", 0);
        assert!(job.request_id.starts_with("autopilot:"));
        for index in 0..60 {
            let mut entry = log_entry(
                "d",
                if index % 2 == 0 { "t" } else { "u" },
                "continued",
                "user",
                &format!("{index}"),
            );
            entry.at = index;
            state.push_log(entry);
        }
        assert_eq!(state.log.len(), MAX_LOG);
        assert_eq!(state.log[0].detail, "10");
        let recent = state.recent_history(&db::HistoryQuery {
            thread_id: Some("t".into()),
            before: Some(58),
            limit: 2,
            ..Default::default()
        });
        assert_eq!(recent["rows"][0]["detail"], "56");
        assert_eq!(recent["rows"][1]["detail"], "54");
    }

    #[test]
    fn explicit_off_records_outlive_default_ones() {
        let mut state = AutopilotState::default();
        state.flags_mut("d", "off", "2026-11-27").auto_continue = false;
        for index in 0..MAX_THREADS + 5 {
            state.flags_mut("d", &format!("t{index}"), "2026-11-27");
        }
        assert_eq!(state.threads.len(), MAX_THREADS);
        assert!(!state.auto_continue("d", "off"));
    }
}
