package dev.zedlink.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

// Scheduling sheets of the autopilot (AutopilotViews.swift: ContinueAtSheet, SeriesEditSheet,
// AutopilotJobEditor; SchedulePresets.swift: SchedulePresetRows).

internal object ScheduleRange {
    /** Now + 1 h, rounded up to the next five minutes. */
    fun defaultDate(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): Instant {
        val next = now.plusSeconds(3600).atZone(zone).truncatedTo(ChronoUnit.MINUTES)
        return next.plusMinutes(((5 - next.minute % 5) % 5).toLong()).toInstant()
    }

    fun earliest(now: Instant = Instant.now()): Instant = now.plusSeconds(60)
    fun latest(now: Instant = Instant.now()): Instant = now.plusSeconds(7L * 24 * 3600 - 60)
    fun contains(date: Instant, now: Instant = Instant.now()) = !date.isBefore(earliest(now)) && !date.isAfter(latest(now))
}

/** A full-screen sheet with "Отмена", a title and the confirming action, like an iOS form sheet. */
@Composable
internal fun FormSheet(title: String, confirm: String, confirmEnabled: Boolean, busy: Boolean, dismiss: () -> Unit, onConfirm: () -> Unit,
                       confirmTag: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = { if (!busy) dismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize(), color = Black) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = dismiss, enabled = !busy) { Text("Отмена") }
                    Text(title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                    TextButton(onClick = onConfirm, enabled = confirmEnabled && !busy,
                        modifier = if (confirmTag != null) Modifier.testTag(confirmTag) else Modifier) { Text(confirm, fontWeight = FontWeight.SemiBold) }
                }
                HorizontalDivider(color = Line)
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
            }
        }
    }
}

@Composable internal fun FormSection(header: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        header?.let { Text(it.uppercase(), color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp)) }
        Column(Modifier.fillMaxWidth().background(Surface, MaterialTheme.shapes.medium).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        footer?.let { Text(it, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp, top = 4.dp)) }
    }
}

@Composable internal fun StepperRow(label: String, value: Int, range: IntRange, step: Int = 1, onChange: (Int) -> Unit, tag: String? = null) {
    Row(Modifier.fillMaxWidth().then(if (tag != null) Modifier.testTag(tag) else Modifier), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        IconButton(onClick = { onChange((value - step).coerceIn(range)) }, enabled = value - step >= range.first) { Icon(Icons.Default.Remove, "Меньше") }
        IconButton(onClick = { onChange((value + step).coerceIn(range)) }, enabled = value + step <= range.last) { Icon(Icons.Default.Add, "Больше") }
    }
}

private val pickerLabel = DateTimeFormatter.ofPattern("EEE, d MMM, HH:mm", Locale.forLanguageTag("ru-RU"))

/** "Когда": date and time within the next seven days. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateTimeRow(label: String, date: Instant, onChange: (Instant) -> Unit, tag: String? = null) {
    val zone = ZoneId.systemDefault()
    var pickingDate by remember { mutableStateOf(false) }
    var pickingTime by remember { mutableStateOf<LocalDate?>(null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { pickingDate = true }, modifier = if (tag != null) Modifier.testTag(tag) else Modifier) {
            Text(pickerLabel.format(date.atZone(zone)))
        }
    }
    if (pickingDate) {
        val first = LocalDate.now(zone)
        val last = ScheduleRange.latest().atZone(zone).toLocalDate()
        val state = rememberDatePickerState(
            initialSelectedDateMillis = date.atZone(zone).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean {
                    val day = Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate()
                    return !day.isBefore(first) && !day.isAfter(last)
                }
                override fun isSelectableYear(year: Int) = year in first.year..last.year
            })
        DatePickerDialog(onDismissRequest = { pickingDate = false }, confirmButton = {
            TextButton(onClick = {
                pickingDate = false
                pickingTime = state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
            }) { Text("Далее") }
        }, dismissButton = { TextButton(onClick = { pickingDate = false }) { Text("Отмена") } }) { DatePicker(state) }
    }
    pickingTime?.let { day ->
        val current = date.atZone(zone)
        val state = rememberTimePickerState(current.hour, current.minute, is24Hour = true)
        AlertDialog(onDismissRequest = { pickingTime = null }, text = { TimePicker(state) },
            confirmButton = { TextButton(onClick = {
                val chosen = ZonedDateTime.of(day, LocalTime.of(state.hour, state.minute), zone).toInstant()
                val now = Instant.now()
                onChange(when {
                    chosen.isBefore(ScheduleRange.earliest(now)) -> ScheduleRange.earliest(now).plusSeconds(60).truncatedTo(ChronoUnit.MINUTES)
                    chosen.isAfter(ScheduleRange.latest(now)) -> ScheduleRange.latest(now).truncatedTo(ChronoUnit.MINUTES)
                    else -> chosen
                })
                pickingTime = null
            }) { Text("Готово") } },
            dismissButton = { TextButton(onClick = { pickingTime = null }) { Text("Отмена") } })
    }
}

/** The preset buttons under a time picker: Soon, +1/2/3/5 ч, and the next 5-hour cycles when known. */
@Composable
internal fun SchedulePresetRows(onPick: (Instant) -> Unit, fiveHourReset: (suspend () -> Instant?)?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { onPick(SchedulePreset.soon(Instant.now())) }, modifier = Modifier.weight(1f).testTag("schedule-preset-soon"),
            contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Soon", maxLines = 1) }
        SchedulePreset.hours.forEach { hours ->
            OutlinedButton(onClick = { onPick(SchedulePreset.after(hours, Instant.now())) }, modifier = Modifier.weight(1f).testTag("schedule-preset-${hours}h"),
                contentPadding = PaddingValues(horizontal = 4.dp)) { Text("+$hours ч") }
        }
    }
    if (fiveHourReset != null) {
        var reset by remember { mutableStateOf<Instant?>(null) }
        var loaded by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { reset = runCatching { fiveHourReset() }.getOrNull(); loaded = true }
        when {
            !loaded -> Text("Узнаю время сброса лимита…", color = Muted, fontSize = 13.sp)
            SchedulePreset.cycle(1, reset, Instant.now()) == null -> Text("Время сброса 5-часового лимита неизвестно.", color = Muted, fontSize = 13.sp)
            else -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Следующий цикл" to 1, "Через 2 цикла" to 2).forEach { (title, cycles) ->
                    SchedulePreset.cycle(cycles, reset, Instant.now())?.let { time ->
                        OutlinedButton(onClick = { onPick(time) }, modifier = Modifier.weight(1f).testTag("schedule-preset-cycle-$cycles")) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(title, fontSize = 13.sp)
                                Text(ExtrasFormat.time(time), color = Muted, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One editable message of a series. */
private data class SeriesStep(val id: String = java.util.UUID.randomUUID().toString(), val text: String)

/** "Продолжить в…": a time within the next seven days and an optional text (`autopilot.schedule`). */
@Composable
internal fun ContinueAtSheet(
    threadTitle: String,
    defaultText: String,
    dismiss: () -> Unit,
    heading: String = "Продолжить в…",
    note: String = "Gateway отправит текст в этот тред в выбранное время; занятый тред поставит его в очередь. Не дальше 7 дней.",
    initialText: String = "",
    initialDate: Instant? = null,
    startsAsSeries: Boolean = false,
    fiveHourReset: (suspend () -> Instant?)? = null,
    /** null hides the series switch. */
    scheduleSeries: (suspend (Instant, AutopilotSequence) -> String?)? = null,
    schedule: suspend (Instant, String?) -> String?,
) {
    val jobs = rememberCoroutineScope()
    var date by remember { mutableStateOf(initialDate?.takeIf { it.isAfter(Instant.now().plusSeconds(60)) } ?: ScheduleRange.defaultDate()) }
    var text by remember { mutableStateOf(initialText) }
    var isSeries by remember { mutableStateOf(false) }
    var steps by remember { mutableStateOf(listOf<SeriesStep>()) }
    var cycles by remember { mutableStateOf(5) }
    var pauseMinutes by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    fun turnSeries(on: Boolean) {
        isSeries = on
        if (on && steps.isEmpty()) {
            val typed = text.trim()
            steps = listOf(SeriesStep(text = "/compact"), SeriesStep(text = typed.ifEmpty { "продолжай по плану" }))
        }
    }
    LaunchedEffect(Unit) { if (startsAsSeries && scheduleSeries != null) turnSeries(true) }
    val seriesMessages = steps.map { it.text.trim() }.takeIf { it.isNotEmpty() && "" !in it }
    FormSheet(heading, "Запланировать", !(isSeries && seriesMessages == null), busy, dismiss, confirmTag = "autopilot-schedule", onConfirm = {
        busy = true; issue = ""
        val chosen = SchedulePreset.sendable(date, Instant.now())
        val trimmed = text.trim()
        val series = if (isSeries) seriesMessages?.let { AutopilotSequence(it, cycles, pauseMinutes) } else null
        jobs.launch {
            val failure = if (!ScheduleRange.contains(chosen)) "Выберите время в ближайшие 7 дней."
                else if (series != null && scheduleSeries != null) scheduleSeries(chosen, series)
                else schedule(chosen, trimmed.ifEmpty { null })
            busy = false
            if (failure != null) issue = failure else dismiss()
        }
    }) {
        FormSection(footer = note) {
            Text(threadTitle, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            DateTimeRow("Когда", date, { date = it }, tag = "autopilot-continue-at")
            SchedulePresetRows({ date = it }, fiveHourReset)
        }
        if (scheduleSeries != null) FormSection {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Серия по кругу", modifier = Modifier.weight(1f))
                Switch(isSeries, ::turnSeries, modifier = Modifier.testTag("autopilot-series"))
            }
        }
        if (isSeries) {
            FormSection("Сообщения по порядку", "«/compact» сжимает контекст треда. Удалить строку можно кнопкой справа.") {
                steps.forEachIndexed { index, step ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(step.text, { value -> steps = steps.map { if (it.id == step.id) it.copy(text = value) else it } },
                            placeholder = { Text("Сообщение") }, modifier = Modifier.weight(1f), maxLines = 4)
                        if (steps.size > 1) IconButton(onClick = { steps = steps.filterIndexed { i, _ -> i != index } }) { Icon(Icons.Default.Delete, "Удалить") }
                    }
                }
                if (steps.size < AutopilotSequence.MAXIMUM_MESSAGES) TextButton(onClick = { steps = steps + SeriesStep(text = "") },
                    modifier = Modifier.testTag("autopilot-series-add")) {
                    Icon(Icons.Default.Add, null); Text("Добавить сообщение")
                }
            }
            FormSection(footer = "Всего сообщений: ${steps.size * cycles}. Первое уйдёт в выбранное время, каждое следующее — когда агент закончит предыдущее и пройдёт пауза. При лимите серия ждёт сброса. Изменить или отменить серию можно в Сводке.") {
                StepperRow("Циклов: $cycles", cycles, 1..AutopilotSequence.MAXIMUM_CYCLES, onChange = { cycles = it }, tag = "autopilot-series-cycles")
                StepperRow("Пауза: ${maxOf(1, pauseMinutes)} мин", pauseMinutes, 0..1440, 5, { pauseMinutes = it })
            }
        } else FormSection("Текст") {
            OutlinedTextField(text, { text = it }, placeholder = { Text(defaultText.ifEmpty { "продолжай" }) },
                modifier = Modifier.fillMaxWidth().testTag("autopilot-continue-text"), maxLines = 4)
        }
        if (issue.isNotEmpty()) Text(issue, color = DangerRed, fontSize = 13.sp)
    }
}

/** A running series: when the next message goes out, every message, the cycles and the pause. */
@Composable
internal fun SeriesEditSheet(threadTitle: String, date: Instant, sequence: AutopilotSequence, dismiss: () -> Unit,
                             fiveHourReset: (suspend () -> Instant?)? = null, save: suspend (Instant?, AutopilotSeriesEdit) -> String?) {
    val jobs = rememberCoroutineScope()
    var edit by remember { mutableStateOf(AutopilotSeriesEdit(sequence)) }
    var next by remember { mutableStateOf(maxOf(date, Instant.now().plusSeconds(120))) }
    // An untouched time is not sent: a series waiting for the agent keeps its moment.
    var moved by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    FormSheet("Серия", "Сохранить", edit.isValid && (moved || edit.changed), busy, dismiss, confirmTag = "series-edit-save", onConfirm = {
        busy = true; issue = ""
        val chosen = if (moved) SchedulePreset.sendable(next, Instant.now()) else null
        val changes = edit
        jobs.launch {
            val failure = save(chosen, changes)
            busy = false
            if (failure != null) issue = failure else dismiss()
        }
    }) {
        FormSection(footer = "Сейчас идёт ${edit.base.progressLabel}. Новое время относится к следующему сообщению, дальше серия идёт по паузе.") {
            Text(threadTitle, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            DateTimeRow("Следующее", next, { next = it; moved = true }, tag = "series-edit-at")
            SchedulePresetRows({ next = it; moved = true }, fiveHourReset)
        }
        FormSection("Сообщения по порядку", "Изменения действуют на все следующие отправки. Удалить строку можно кнопкой справа.") {
            edit.steps.forEachIndexed { index, step ->
                Column {
                    if (edit.nextStep < edit.steps.size && edit.steps[edit.nextStep].id == step.id) Text("Следующее", color = Blue, fontSize = 11.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(step.text, { value -> edit = edit.copy(steps = edit.steps.map { if (it.id == step.id) it.copy(text = value) else it }) },
                            placeholder = { Text("Сообщение") }, modifier = Modifier.weight(1f), maxLines = 6)
                        if (edit.steps.size > 1) IconButton(onClick = { edit = edit.copy(steps = edit.steps.filterIndexed { i, _ -> i != index }) }) {
                            Icon(Icons.Default.Delete, "Удалить")
                        }
                    }
                }
            }
            if (edit.steps.size < AutopilotSequence.MAXIMUM_MESSAGES) TextButton(onClick = { edit = edit.copy(steps = edit.steps + AutopilotSeriesEdit.Step(text = "")) }) {
                Icon(Icons.Default.Add, null); Text("Добавить сообщение")
            }
        }
        FormSection(footer = "Пройдено циклов: ${edit.base.completedCycles}. Всего сообщений: ${edit.result.total}.") {
            val shown = maxOf(edit.cycles, edit.minimumCycles)
            StepperRow("Циклов: $shown", shown, minOf(edit.minimumCycles, AutopilotSequence.MAXIMUM_CYCLES)..AutopilotSequence.MAXIMUM_CYCLES,
                onChange = { edit = edit.copy(cycles = it) })
            StepperRow("Пауза: ${maxOf(1, edit.pauseMinutes)} мин", edit.pauseMinutes, 0..1440, 5, { edit = edit.copy(pauseMinutes = it) })
        }
        if (issue.isNotEmpty()) Text(issue, color = DangerRed, fontSize = 13.sp)
    }
}

/** Editing a waiting job: the time and text of a single message, or a whole series. */
@Composable
internal fun AutopilotJobEditor(extras: GatewayExtrasStore, profile: ConnectionProfile, job: AutopilotJob, threadTitle: String, agent: String?, dismiss: () -> Unit) {
    val reset: suspend () -> Instant? = { extras.fiveHourReset(profile, agent) }
    val sequence = job.sequence
    if (sequence != null) {
        SeriesEditSheet(threadTitle, job.at, sequence, dismiss, reset) { date, edit ->
            try { extras.updateSeries(profile, job.jobId, date, edit); null }
            catch (_: AutopilotSequenceUnsupported) { "Этот gateway ещё не умеет менять серию целиком. Обновите его." }
            catch (error: Exception) { AutopilotText.failure(error) }
        }
    } else {
        ContinueAtSheet(threadTitle, job.text.orEmpty(), dismiss, heading = "Изменить", note = "Новый текст и время запланированного сообщения.",
            initialText = job.text.orEmpty(), initialDate = job.at, fiveHourReset = reset) { date, text ->
            try { extras.update(profile, job.jobId, date, text); null } catch (error: Exception) { AutopilotText.failure(error) }
        }
    }
}

internal val DangerRed = androidx.compose.ui.graphics.Color(0xFFFF5D68)
