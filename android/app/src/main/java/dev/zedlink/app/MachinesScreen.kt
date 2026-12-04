package dev.zedlink.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.time.Instant
import java.util.Locale

/** A value from 0 to 100 as a bar; amber and red as the resource runs out (iOS `UsageBar`). */
@Composable private fun UsageBar(percent: Double?, warning: Double = 80.0, danger: Double = 92.0, height: Dp = 5.dp) {
    val tint = when {
        percent == null -> Line
        percent >= danger -> Danger
        percent >= warning -> Warning
        else -> Green
    }
    BoxWithConstraints(Modifier.fillMaxWidth().height(height).clip(CircleShape).background(Line)) {
        if (percent != null) {
            val width = (maxWidth * (percent.coerceIn(0.0, 100.0) / 100).toFloat()).coerceAtLeast(if (percent > 0) height else 0.dp)
            Box(Modifier.width(width).fillMaxHeight().clip(CircleShape).background(tint))
        }
    }
}

/** One machine on the Сводка dashboard: CPU, memory, swap and disk side by side (iOS `MachineCard`). */
@Composable internal fun MachineCard(machine: Machine, showsConnection: Boolean, modifier: Modifier = Modifier) {
    val note = machine.errorLabel ?: machine.sampledAt?.takeIf { machine.isStale() }?.let { "данные от " + ExtrasFormat.time(it) }
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Surface).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(if (machine.isLocal) Icons.Default.Computer else Icons.Default.Dns, null, tint = Muted, modifier = Modifier.size(14.dp))
            Text(if (showsConnection) "${machine.label} · ${machine.connectionName}" else machine.label, fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (note != null) Text(note, fontSize = 11.sp, color = Warning, maxLines = 1)
            Icon(Icons.Default.ChevronRight, null, tint = Muted, modifier = Modifier.size(14.dp))
        }
        if (machine.sampledAt == null) Text("Замеров пока нет", fontSize = 11.sp, color = Muted)
        else Row(Modifier.alpha(if (machine.isStale()) 0.55f else 1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val disk = machine.mainDisk
            val diskTitle = disk?.mount?.takeIf { it != "/" } ?: "Свободно"
            Metric("CPU", machine.cpuPercent, machine.cpuPercent?.let(ExtrasFormat::percent))
            Metric("Память", machine.memPercent, machine.memPercent?.let(ExtrasFormat::percent))
            Metric("Swap", machine.swapPercent, machine.swapPercent?.let(ExtrasFormat::percent) ?: "нет", 50.0, 80.0)
            Metric(diskTitle, disk?.usedPercent, disk?.let { MachineFormat.bytes(it.available) }, 85.0, 95.0)
        }
    }
}

@Composable private fun RowScope.Metric(title: String, percent: Double?, text: String?, warning: Double = 80.0, danger: Double = 92.0) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(text ?: "—", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink, maxLines = 1)
        UsageBar(percent, warning, danger)
        Text(title, fontSize = 11.sp, color = Muted, maxLines = 1)
    }
}

/** One machine over time (`metrics.history`, up to 30 days; iOS `MachineDetailView`). */
@Composable internal fun MachineDetailScreen(model: ZedLinkViewModel, machineId: String) {
    val extras = model.extras
    val machine = extras.machines.firstOrNull { it.id == machineId }
    var hours by remember { mutableIntStateOf(24) }
    var history by remember { mutableStateOf<MachineHistory?>(null) }
    var loadedHours by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }

    suspend fun reload() {
        val current = extras.machines.firstOrNull { it.id == machineId } ?: return
        val profile = GatewayExtrasStore.route(current.gatewayId, model.state.profiles, model.state.profile) ?: return
        val wanted = hours
        loading = loadedHours != wanted
        try {
            extras.refreshMachines(profile)
            val result = extras.machineHistory(profile, current.hostId, wanted)
            if (wanted != hours) return
            history = result; loadedHours = wanted; issue = ""
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            issue = "История не загрузилась: " + (error.message ?: "")
        } finally { loading = false }
    }
    LaunchedEffect(hours) {
        while (true) { reload(); delay(60_000) }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenBar(machine?.label ?: "Машина", onBack = { model.navigator.pop() })
        Refreshable({ reload() }) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (machine == null) { item { MutedNote("Данных об этой машине больше нет.") }; return@LazyColumn }
                item { MachineCard(machine, false, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
                item {
                    SegmentedChoice(listOf(1 to "1 ч", 24 to "24 ч", 168 to "7 дней", 720 to "30 дней"), hours) { hours = it }
                    if (loading) LoadingRow("Загружаю историю…")
                    if (issue.isNotEmpty()) MutedNote(issue, Warning)
                }
                val loaded = history
                if (loaded != null && loadedHours == hours) {
                    if (loaded.points.isEmpty()) item { MutedNote("За этот период замеров нет.") }
                    else {
                        item { PercentChart("Процессор", loaded, hours, { it.cpu }, { it.cpuMax }) }
                        item { PercentChart("Память", loaded, hours, { it.mem }, { it.memMax }) }
                        if (machine.swapTotal > 0) item { PercentChart("Swap", loaded, hours, { it.swap }, { it.swapMax }) }
                        val total = loaded.points.mapNotNull { it.diskTotal }.maxOrNull() ?: 0.0
                        if (total > 0) item {
                            val gigabyte = 1_073_741_824.0
                            SectionCaption("Свободно на системном диске")
                            MachineChart(MachineChartValue.series(loaded.points, loaded.bucket) { p -> p.diskAvailable?.let { it / gigabyte } },
                                0.0..(total / gigabyte), hours) { MachineFormat.bytes(it * gigabyte) }
                        }
                    }
                }
                item { Details(machine) }
            }
        }
    }
}

@Composable private fun PercentChart(title: String, history: MachineHistory, hours: Int, value: (MachinePoint) -> Double?, peak: (MachinePoint) -> Double?) {
    val highest = history.points.mapNotNull(peak).maxOrNull()
    SectionCaption(highest?.let { "$title · пик ${ExtrasFormat.percent(it)}" } ?: title)
    MachineChart(MachineChartValue.series(history.points, history.bucket, value), 0.0..100.0, hours) { ExtrasFormat.percent(it) }
}

@Composable private fun Details(machine: Machine) {
    SectionCaption("Сейчас")
    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Surface).padding(vertical = 4.dp)) {
        if (machine.memTotal > 0) ValueRow("Память", "${MachineFormat.bytes(machine.memUsed)} из ${MachineFormat.bytes(machine.memTotal)}")
        ValueRow("Swap", if (machine.swapTotal > 0) "${MachineFormat.bytes(machine.swapUsed)} из ${MachineFormat.bytes(machine.swapTotal)}" else "нет")
        machine.load1?.let { ValueRow("Load average", String.format(Locale.ROOT, "%.2f · ядер %d", it, machine.cpus)) }
        machine.disks.forEach { disk ->
            ValueRow(disk.mount, "свободно ${MachineFormat.bytes(disk.available)} из ${MachineFormat.bytes(disk.total)}")
            Box(Modifier.padding(horizontal = 16.dp)) { UsageBar(disk.usedPercent, 85.0, 95.0) }
        }
        machine.sampledAt?.let { ValueRow("Замер", ExtrasFormat.time(it)) }
    }
    Text("Замеры делает gateway раз в минуту и хранит 30 дней.", fontSize = 12.sp, color = Muted,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
}

/** A single measure over time; touch and drag to read a value (iOS `MachineChart`). */
@Composable private fun MachineChart(values: List<MachineChartValue>, domain: ClosedFloatingPointRange<Double>, hours: Int, format: (Double) -> String) {
    var selected by remember(values) { mutableStateOf<Instant?>(null) }
    val end = remember(values, hours) { Instant.now() }
    val start = end.minusSeconds(hours * 3600L)
    val picked = selected?.let { at -> values.minByOrNull { kotlin.math.abs(it.at.epochSecond - at.epochSecond) } } ?: values.lastOrNull()
    val focus = Blue
    val grid = Line
    val muted = Muted
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        picked?.let {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(format(it.value), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                Text(ExtrasFormat.time(it.at), fontSize = 12.sp, color = Muted)
            }
        }
        Row(Modifier.fillMaxWidth().height(120.dp)) {
            fun xOf(at: Instant, width: Float) = ((at.epochSecond - start.epochSecond).toFloat() / (hours * 3600f)) * width
            fun yOf(value: Double, height: Float): Float {
                val span = (domain.endInclusive - domain.start).takeIf { it > 0 } ?: 1.0
                return height - (((value - domain.start) / span).coerceIn(0.0, 1.0) * height).toFloat()
            }
            Canvas(Modifier.weight(1f).fillMaxHeight()
                .pointerInput(values, hours) {
                    fun pick(x: Float) { selected = start.plusSeconds((x / size.width * hours * 3600).toLong().coerceIn(0, hours * 3600L)) }
                    detectTapGestures(onPress = { pick(it.x); tryAwaitRelease(); selected = null })
                }
                .pointerInput(values, hours) {
                    fun pick(x: Float) { selected = start.plusSeconds((x / size.width * hours * 3600).toLong().coerceIn(0, hours * 3600L)) }
                    detectDragGestures(onDragStart = { pick(it.x) }, onDragEnd = { selected = null }, onDragCancel = { selected = null }) { change, _ -> pick(change.position.x) }
                }) {
                listOf(0f, 0.5f, 1f).forEach { fraction ->
                    val y = size.height * fraction
                    drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
                }
                values.groupBy { it.segment }.values.forEach { segment ->
                    if (segment.size == 1) {
                        drawCircle(focus, 3f, Offset(xOf(segment[0].at, size.width), yOf(segment[0].value, size.height)))
                    } else {
                        val path = Path()
                        segment.forEachIndexed { index, item ->
                            val x = xOf(item.at, size.width); val y = yOf(item.value, size.height)
                            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(path, focus, style = Stroke(width = 2.dp.toPx()))
                    }
                }
                if (selected != null && picked != null) {
                    val x = xOf(picked.at, size.width)
                    drawLine(muted, Offset(x, 0f), Offset(x, size.height), 1f)
                    drawCircle(focus, 4.dp.toPx(), Offset(x, yOf(picked.value, size.height)))
                }
            }
            Column(Modifier.fillMaxHeight().padding(start = 6.dp), verticalArrangement = Arrangement.SpaceBetween) {
                listOf(domain.endInclusive, (domain.start + domain.endInclusive) / 2, domain.start).forEach {
                    Text(format(it), fontSize = 10.sp, color = Muted, maxLines = 1)
                }
            }
        }
    }
}

