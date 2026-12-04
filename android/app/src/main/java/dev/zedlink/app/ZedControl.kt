package dev.zedlink.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * `zed.status` from the gateway (`ZedControl.swift`). Zed control is gateway-level: it is not in
 * `instance.info.capabilities`, and gateways without it answer `UNSUPPORTED_CAPABILITY`.
 */
data class ZedControlStatus(
    /** The gateway has a unit for this target, so `zed.start` / `zed.restart` work. */
    val control: Boolean,
    /** `up`, `hung` or `down`. */
    val bridge: String,
    val instanceId: String?,
    val epoch: String?,
    val generating: Int,
    val restarting: Boolean,
    /** Staged Zed release (`update`); null on gateways without it. */
    val update: ZedUpdateStatus?,
) {
    companion object {
        fun parse(result: JSONObject): ZedControlStatus? {
            val bridge = result.opt("bridge") as? String ?: return null
            return ZedControlStatus(result.opt("control") as? Boolean ?: false, bridge,
                ExtrasJson.text(result.opt("instance_id")), ExtrasJson.text(result.opt("epoch")),
                ExtrasJson.int(result.opt("generating")) ?: 0, result.opt("restarting") as? Boolean ?: false,
                result.optJSONObject("update")?.let(ZedUpdateStatus::parse))
        }
    }
}

/** `zed.status.update`: a release staged on the desktop waits until every thread stops. */
data class ZedUpdateStatus(val installedTag: String?, val pendingTag: String?, val waiting: String?, val applying: Boolean, val lastResult: String?) {
    val waitingText: String
        get() {
            if (applying) return "устанавливается, Zed перезапускается…"
            return when (waiting.orEmpty()) {
                "turns_running" -> "ждёт, пока агенты закончат"
                "waiting_approval" -> "ждёт: тред ждёт подтверждения"
                "waiting_input" -> "ждёт: тред ждёт ответа"
                "autopilot_job_due" -> "ждёт: скоро задание автопилота"
                "settling" -> "все треды стоят, установка через пару минут"
                "zed_hung" -> "ждёт: Zed не отвечает"
                "bridge_busy" -> "ждёт ответа Zed"
                "no_zed_control" -> "управление Zed не настроено"
                else -> "установится, когда все треды остановятся"
            }
        }

    val lastResultText: String?
        get() {
            val parts = lastResult?.split(" ", limit = 2) ?: return null
            if (parts.size != 2) return null
            val tag = short(parts[1])
            return when (parts[0]) {
                "installed" -> "Установлено обновление $tag."
                "failed" -> "Обновление $tag не запустилось, оставлена прежняя версия."
                "postponed" -> "Обновление $tag отложено: Zed не закрылся."
                "restarted" -> "Zed перезапущен на версии с диска: $tag."
                "broken" -> "Zed с диска ($tag) не запустился после перезапуска."
                else -> null
            }
        }

    companion object {
        fun parse(value: JSONObject) = ZedUpdateStatus(value.opt("installed_tag") as? String, value.opt("pending_tag") as? String,
            value.opt("waiting") as? String, value.opt("applying") as? Boolean ?: false, value.opt("last_result") as? String)

        /** `zed-v1.29.3-zlink.7` → `1.29.3 zlink.7`. */
        fun short(tag: String) = tag.removePrefix("zed-v").replace("-zlink.", " zlink.")
    }
}

enum class ZedOperation { IDLE, STARTING, RESTARTING }

enum class ZedHealth(val label: String) {
    UNKNOWN("Неизвестно"), RUNNING("Работает"), HUNG("Не отвечает"), DOWN("Не запущен"),
    STARTING("Запуск…"), RESTARTING("Перезапуск…");

    /** The banner title. */
    val title: String get() = when (this) {
        DOWN -> "Zed не запущен"
        HUNG -> "Zed не отвечает"
        STARTING -> "Запуск Zed…"
        RESTARTING -> "Перезапуск Zed…"
        RUNNING, UNKNOWN -> "Zed"
    }

    companion object {
        fun of(operation: ZedOperation, status: ZedControlStatus?, live: Boolean): ZedHealth = when {
            operation == ZedOperation.RESTARTING || status?.restarting == true -> RESTARTING
            operation == ZedOperation.STARTING -> STARTING
            live -> RUNNING
            status?.bridge == "up" -> RUNNING
            status?.bridge == "hung" -> HUNG
            status?.bridge == "down" -> DOWN
            else -> UNKNOWN
        }
    }
}

/** The restart confirmation. `generating` is set once the gateway answered `TURNS_RUNNING`. */
data class ZedRestartPrompt(val generating: Int?) {
    val title: String get() = if (generating == null) "Перезапустить Zed?" else "Агенты ещё работают"
    val message: String get() = if (generating == null) "Zed закроется и запустится снова. Открытая сессия переподключится сама."
        else ZedControlText.runningAgents(generating) + if (generating == 1) " Перезапуск прервёт его." else " Перезапуск прервёт их."
    val confirmTitle: String get() = if (generating == null) "Перезапустить Zed" else "Всё равно перезапустить"
    val force: Boolean get() = generating != null
}

object ZedControlText {
    fun runningAgents(count: Int): String {
        val lastDigit = count % 10
        val lastTwo = count % 100
        if (lastDigit == 1 && lastTwo != 11) return "Сейчас работает $count агент."
        if (lastDigit in 2..4 && lastTwo !in 12..14) return "Сейчас работают $count агента."
        return "Сейчас работают $count агентов."
    }

    fun failure(error: Throwable): String = when ((error as? GatewayException)?.code) {
        "BUSY" -> "Zed уже запускается или перезапускается."
        "START_FAILED" -> "Не удалось запустить Zed."
        "UNSUPPORTED_CAPABILITY" -> "Управление Zed не настроено на этом gateway."
        "NO_PENDING_UPDATE" -> "Нет готового обновления Zed."
        else -> error.message ?: "Gateway request failed."
    }
}

/**
 * Zed-control state for the current gateway + target (`SessionManager` Zed control). Another scope
 * reads as a fresh state. The owner supplies the client, the scope and the reconnect.
 */
class ZedController(
    private val scope: CoroutineScope,
    private val client: () -> GatewayClient?,
    private val currentScope: () -> String,
    private val isLive: () -> Boolean,
    private val isConnecting: () -> Boolean,
    private val reconnect: () -> Unit,
) {
    private data class State(val scope: String, val status: ZedControlStatus? = null, val unsupported: Boolean = false,
                             val operation: ZedOperation = ZedOperation.IDLE, val issue: String = "")

    private var stored by mutableStateOf(State(""))
    var restartPrompt by mutableStateOf<ZedRestartPrompt?>(null)
    private var recovery: Job? = null
    private var monitor: Job? = null
    private var refreshing = false

    private val current: State get() = currentScope().let { key -> if (stored.scope == key) stored else State(key) }
    private fun update(change: (State) -> State) { stored = change(current) }

    val status: ZedControlStatus? get() = current.status
    val issue: String get() = current.issue
    val operation: ZedOperation get() = current.operation
    /** The gateway runs this Zed as a unit and can start or restart it. */
    val canControl: Boolean get() = current.status?.control == true
    /** Known Zed state; a gateway without `zed.*` hides the whole control. */
    val showsControl: Boolean get() = !current.unsupported && (current.status != null || current.operation != ZedOperation.IDLE)
    val health: ZedHealth get() = ZedHealth.of(current.operation, current.status, isLive())

    fun clearIssue() = update { it.copy(issue = "") }

    /** `zed.status`; a gateway without Zed control is remembered for this gateway + target. */
    suspend fun refreshStatus(): ZedControlStatus? {
        if (current.unsupported) return null
        val transport = client() ?: return null
        val key = currentScope()
        return try {
            val parsed = ZedControlStatus.parse(transport.rpc("zed.status")) ?: throw GatewayException("Gateway returned an invalid response.")
            if (key != currentScope()) return null
            update { it.copy(status = parsed) }
            parsed
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            if (key == currentScope()) {
                if ((error as? GatewayException)?.code == "UNSUPPORTED_CAPABILITY" || GatewayErrors.isUnsupported(error)) update { it.copy(unsupported = true, status = null) }
                else update { it.copy(status = null) }
            }
            null
        }
    }

    /** Polls `zed.status` every 5 s while the connection is not live; reconnects when Zed comes back. */
    fun ensureMonitor() {
        if (monitor?.isActive == true) return
        monitor = scope.launch {
            while (isActive) {
                delay(5_000)
                if (current.unsupported || recovery?.isActive == true || refreshing || isLive() || isConnecting() || client() == null) continue
                val before = current.status?.bridge
                refreshing = true
                val next = try { refreshStatus() } finally { refreshing = false }
                if (next != null && next.bridge == "up" && before != null && before != "up" && !isLive() && !isConnecting()) reconnect()
            }
        }
    }

    fun start() = scope.launch {
        ServerActivity.around("Запускаю Zed…") {
            if (!canControl || current.operation != ZedOperation.IDLE) return@around
            val key = currentScope()
            update { it.copy(issue = "", operation = ZedOperation.STARTING) }
            val transport = client()
            if (transport == null) { update { it.copy(operation = ZedOperation.IDLE, issue = "Нет соединения с gateway.") }; return@around }
            try {
                val result = transport.rpc("zed.start")
                if (key != currentScope()) return@around
                if (result.opt("started") != true && result.opt("already_running") != true) throw GatewayException("Gateway returned an invalid response.")
                awaitReady(null, ZedOperation.STARTING, key)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (key != currentScope()) return@around
                update { it.copy(operation = ZedOperation.IDLE, issue = ZedControlText.failure(error)) }
                refreshStatus()
            }
        }
    }

    /** Opens the restart confirmation; its button calls `restart(force)`. */
    /** `zed.update {"now": true}`: install the staged release once every thread stopped, without the settle time. */
    fun updateNow() = scope.launch {
        ServerActivity.around("Обновляю Zed…") {
            if (!canControl) return@around
            val transport = client() ?: return@around
            val key = currentScope()
            try { transport.rpc("zed.update", JSONObject().put("now", true)) } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (key == currentScope()) update { it.copy(issue = ZedControlText.failure(error)) }
            }
            refreshStatus()
        }
    }

    fun requestRestart() {
        if (!canControl || current.operation != ZedOperation.IDLE) return
        restartPrompt = ZedRestartPrompt(null)
    }

    /** `zed.restart`; `TURNS_RUNNING` asks again with the running-agent count. */
    fun restart(force: Boolean, previousEpoch: String?) = scope.launch {
        ServerActivity.around("Перезапускаю Zed…") {
            if (current.operation != ZedOperation.IDLE) return@around
            val key = currentScope()
            val epoch = current.status?.epoch ?: previousEpoch
            update { it.copy(issue = "", operation = ZedOperation.RESTARTING) }
            val transport = client()
            if (transport == null) { update { it.copy(operation = ZedOperation.IDLE, issue = "Нет соединения с gateway.") }; return@around }
            try {
                val result = transport.rpc("zed.restart", if (force) JSONObject().put("force", true) else JSONObject())
                if (key != currentScope()) return@around
                if (result.opt("accepted") != true) throw GatewayException("Gateway returned an invalid response.")
                awaitReady(epoch, ZedOperation.RESTARTING, key)
            } catch (running: TurnsRunningException) {
                if (key != currentScope()) return@around
                update { it.copy(operation = ZedOperation.IDLE) }
                restartPrompt = ZedRestartPrompt(maxOf(running.generating, 1))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (key != currentScope()) return@around
                // A lost reply (or BUSY) can still mean a restart is running; the gateway reports it.
                val status = refreshStatus()
                if (status?.restarting == true && key == currentScope()) { awaitReady(epoch, ZedOperation.RESTARTING, key); return@around }
                update { it.copy(operation = ZedOperation.IDLE, issue = ZedControlText.failure(error)) }
            }
        }
    }

    /** Polls until the bridge is up again (a new epoch after a restart), for up to 90 seconds. */
    private fun awaitReady(previousEpoch: String?, operation: ZedOperation, key: String) {
        update { it.copy(operation = operation) }
        recovery?.cancel()
        recovery = scope.launch {
            val deadline = System.currentTimeMillis() + 90_000
            var sawRestarting = false
            while (isActive) {
                delay(2_000)
                if (key != currentScope()) return@launch
                val status = refreshStatus()
                if (status != null && key == currentScope()) {
                    if (status.restarting) sawRestarting = true
                    else if (status.bridge == "up" && (operation == ZedOperation.STARTING || previousEpoch == null || status.epoch != previousEpoch)) {
                        finish(key, null); return@launch
                    } else if (operation == ZedOperation.RESTARTING && sawRestarting) {
                        finish(key, "Zed не перезапустился. Проверьте Zed на компьютере."); return@launch
                    }
                }
                if (System.currentTimeMillis() >= deadline) {
                    finish(key, if (operation == ZedOperation.STARTING) "Zed не запустился за 90 секунд." else "Zed не перезапустился за 90 секунд.")
                    return@launch
                }
            }
        }
    }

    private fun finish(key: String, failure: String?) {
        if (key != currentScope()) return
        update { it.copy(operation = ZedOperation.IDLE, issue = failure.orEmpty()) }
        // The normal resume: reconnect with the new epoch; THREAD_NOT_LOADED → thread.open reopens the thread.
        if (failure == null) reconnect()
    }
}

/** Zed is closed, hung or restarting, with start/restart when the gateway controls this Zed. */
@Composable
fun ZedControlBanner(zed: ZedController) {
    val health = zed.health
    val issue = zed.issue
    if (!zed.showsControl || ((health == ZedHealth.RUNNING || health == ZedHealth.UNKNOWN) && issue.isEmpty())) return
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).background(Surface).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (health == ZedHealth.STARTING || health == ZedHealth.RESTARTING) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        else Icon(Icons.Default.Warning, null, tint = Warning)
        Column(Modifier.weight(1f)) {
            Text(health.title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            if (issue.isNotEmpty()) Text(issue, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        }
        ZedControlButton(zed)
        if (issue.isNotEmpty()) IconButton(onClick = zed::clearIssue) { Icon(Icons.Default.Close, "Dismiss Zed error") }
    }
}

/** "Запустить Zed" when Zed is closed, "Перезапустить Zed" (with confirmation) otherwise. */
@Composable
fun ZedControlButton(zed: ZedController) {
    if (!zed.canControl) return
    when (zed.health) {
        ZedHealth.DOWN -> OutlinedButton(onClick = { zed.start() }) { Text("Запустить Zed") }
        ZedHealth.HUNG, ZedHealth.RUNNING -> OutlinedButton(onClick = zed::requestRestart) { Text("Перезапустить Zed") }
        else -> {}
    }
}

/** The restart confirmation; after `TURNS_RUNNING` it asks again with the count. */
@Composable
fun ZedRestartDialog(zed: ZedController, currentEpoch: String?) {
    val prompt = zed.restartPrompt ?: return
    AlertDialog(onDismissRequest = { zed.restartPrompt = null }, title = { Text(prompt.title) }, text = { Text(prompt.message) },
        confirmButton = { TextButton(onClick = { zed.restartPrompt = null; zed.restart(prompt.force, currentEpoch) }) {
            Text(prompt.confirmTitle, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { zed.restartPrompt = null }) { Text("Отмена") } }, containerColor = Surface)
}

/** Settings › Connection & access: Zed's state on the gateway host and its start/restart control (iOS `ZedSettingsRow`). */
@Composable
internal fun ZedSettingsRow(zed: ZedController) {
    val health = zed.health
    val color = when (health) {
        ZedHealth.RUNNING -> Green
        ZedHealth.HUNG, ZedHealth.DOWN -> Danger
        else -> Warning
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Zed", modifier = Modifier.weight(1f))
            if (health == ZedHealth.STARTING || health == ZedHealth.RESTARTING) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp); Spacer(Modifier.width(8.dp))
            }
            Text(health.label, color = color, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
        }
        if (zed.issue.isNotEmpty()) Text(zed.issue, color = Danger, fontSize = 12.sp)
        if (zed.canControl) ZedControlButton(zed)
        else if (zed.status != null) Text("Запуск и перезапуск не настроены на gateway.", color = Muted, fontSize = 12.sp)
        zed.status?.update?.let { ZedUpdateRow(zed, it) }
    }
}

/** Installed and staged patched Zed release; the update itself runs on the gateway (iOS `ZedUpdateRow`). */
@Composable
internal fun ZedUpdateRow(zed: ZedController, update: ZedUpdateStatus) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        update.installedTag?.let { Text("Версия: ${ZedUpdateStatus.short(it)}", color = Muted, fontSize = 12.sp) }
        val pending = update.pendingTag
        if (pending != null) {
            Text("Обновление ${ZedUpdateStatus.short(pending)}: ${update.waitingText}", color = Warning, fontSize = 12.sp)
            if (!update.applying) TextButton(onClick = { zed.updateNow() }) { Text("Обновить без ожидания паузы", fontSize = 12.sp) }
        } else update.lastResultText?.let { Text(it, color = Muted, fontSize = 12.sp) }
    }
}
