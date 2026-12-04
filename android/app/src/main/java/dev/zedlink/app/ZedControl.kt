package dev.zedlink.app

import android.app.Application
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * `zed.status` from the gateway. Zed control is gateway-level: it is not advertised in
 * `instance.info.capabilities`, and gateways without it answer `UNSUPPORTED_CAPABILITY`.
 */
data class ZedControlStatus(
    /** The gateway runs this Zed as a unit, so `zed.start` / `zed.restart` work. */
    val control: Boolean,
    /** `up`, `hung` or `down`. */
    val bridge: String,
    val instanceId: String?,
    val epoch: String?,
    val generating: Int,
    val restarting: Boolean,
    /** Staged Zed release (gateway `zed_update`); null on gateways without it. */
    val update: ZedUpdateStatus?,
) {
    companion object {
        fun parse(result: JSONObject): ZedControlStatus? {
            val bridge = result.opt("bridge") as? String ?: return null
            fun text(value: Any?) = when (value) { is String -> value; is Number -> value.toString(); else -> null }
            return ZedControlStatus(result.opt("control") as? Boolean ?: false, bridge, text(result.opt("instance_id")),
                text(result.opt("epoch")), ExtrasJson.int(result.opt("generating")) ?: 0, result.opt("restarting") as? Boolean ?: false,
                result.optJSONObject("update")?.let(ZedUpdateStatus::parse))
        }
    }
}

/** `zed.status.update`: a release staged by `zed-zlink-update` waits until every thread stops. */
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
    UNKNOWN("Неизвестно"), RUNNING("Работает"), HUNG("Не отвечает"), DOWN("Не запущен"), STARTING("Запуск…"), RESTARTING("Перезапуск…")
}

/** The restart confirmation. `generating` is set once the gateway answered `TURNS_RUNNING`. */
data class ZedRestartPrompt(val generating: Int?) {
    val title: String get() = if (generating == null) "Перезапустить Zed?" else "Агенты ещё работают"
    val message: String
        get() = if (generating == null) "Zed закроется и запустится снова. Открытая сессия переподключится сама."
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
        else -> error.message ?: "Ошибка"
    }
}

/** Zed control of the active gateway + target (iOS `SessionManager` Zed extension). Main thread only. */
class ZedControl(private val application: Application, private val model: ZedLinkViewModel, private val scope: CoroutineScope) {
    private data class Snapshot(val scope: String, val status: ZedControlStatus? = null, val unsupported: Boolean = false,
                                val operation: ZedOperation = ZedOperation.IDLE, val issue: String = "")

    private var stored by mutableStateOf(Snapshot(""))
    var restartPrompt by mutableStateOf<ZedRestartPrompt?>(null)
    private var recovery: Job? = null

    private fun currentScope() = listOf(model.state.profile?.gatewayId?.lowercase().orEmpty(), model.state.targetId.orEmpty()).joinToString("\n")
    /** Another scope's state reads as empty. */
    private val zed: Snapshot get() = currentScope().let { if (stored.scope == it) stored else Snapshot(it) }
    private fun update(change: (Snapshot) -> Snapshot) { stored = change(zed) }

    val status: ZedControlStatus? get() = zed.status
    val issue: String get() = zed.issue
    val canControl: Boolean get() = zed.status?.control == true
    /** Known Zed state; a gateway without `zed.*` hides the whole control. */
    val shows: Boolean get() = !zed.unsupported && (zed.status != null || zed.operation != ZedOperation.IDLE)
    val health: ZedHealth
        get() {
            val current = zed
            if (current.operation == ZedOperation.RESTARTING || current.status?.restarting == true) return ZedHealth.RESTARTING
            if (current.operation == ZedOperation.STARTING) return ZedHealth.STARTING
            if (model.state.live) return ZedHealth.RUNNING
            return when (current.status?.bridge) {
                "up" -> ZedHealth.RUNNING
                "hung" -> ZedHealth.HUNG
                "down" -> ZedHealth.DOWN
                else -> ZedHealth.UNKNOWN
            }
        }

    private fun client(): GatewayClient? {
        val profile = model.state.profile ?: return null
        val token = TokenVault.read(application, profile.gatewayId) ?: return null
        return GatewayClient(profile, token, model.state.targetId)
    }

    /** `zed.status`; a gateway without Zed control is remembered for this gateway + target. */
    suspend fun refresh(): ZedControlStatus? {
        if (zed.unsupported) return null
        val client = client() ?: return null
        val scope = currentScope()
        try {
            val result = client.rpc("zed.status")
            if (scope != currentScope()) return null
            val status = ZedControlStatus.parse(result) ?: throw GatewayException("Gateway response was incomplete.")
            update { it.copy(status = status) }
            return status
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope == currentScope()) {
                if ((error as? GatewayException)?.code == "UNSUPPORTED_CAPABILITY") update { it.copy(unsupported = true, status = null) }
                else update { it.copy(status = null) }
            }
        }
        return null
    }

    suspend fun start() = ServerActivity.around("Запускаю Zed…") {
        if (!canControl || zed.operation != ZedOperation.IDLE) return@around
        val scope = currentScope()
        update { it.copy(issue = "", operation = ZedOperation.STARTING) }
        val client = client() ?: run { update { it.copy(operation = ZedOperation.IDLE, issue = "Нет соединения с gateway.") }; return@around }
        try {
            val result = client.rpc("zed.start")
            if (scope != currentScope()) return@around
            if (result.opt("started") != true && result.opt("already_running") != true) throw GatewayException("Gateway response was incomplete.")
            awaitReady(null, ZedOperation.STARTING, scope)
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope != currentScope()) return@around
            update { it.copy(operation = ZedOperation.IDLE, issue = ZedControlText.failure(error)) }
            refresh()
        }
    }

    /** `zed.update {"now": true}`: install the staged release once every thread stopped, without the settle time. */
    suspend fun updateNow() = ServerActivity.around("Обновляю Zed…") {
        if (!canControl) return@around
        val client = client() ?: return@around
        val scope = currentScope()
        try { client.rpc("zed.update", jsonParams("now" to true)) } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope == currentScope()) update { it.copy(issue = ZedControlText.failure(error)) }
        }
        refresh()
    }

    fun requestRestart() {
        if (!canControl || zed.operation != ZedOperation.IDLE) return
        restartPrompt = ZedRestartPrompt(null)
    }

    /** `zed.restart`; `TURNS_RUNNING` reopens the confirmation with the running-agent count. */
    suspend fun restart(force: Boolean) = ServerActivity.around("Перезапускаю Zed…") {
        if (zed.operation != ZedOperation.IDLE) return@around
        val scope = currentScope()
        val previousEpoch = zed.status?.epoch ?: model.state.epoch
        update { it.copy(issue = "", operation = ZedOperation.RESTARTING) }
        val client = client() ?: run { update { it.copy(operation = ZedOperation.IDLE, issue = "Нет соединения с gateway.") }; return@around }
        try {
            val result = client.rpc("zed.restart", if (force) jsonParams("force" to true) else JSONObject())
            if (scope != currentScope()) return@around
            if (result.opt("accepted") != true) throw GatewayException("Gateway response was incomplete.")
            awaitReady(previousEpoch, ZedOperation.RESTARTING, scope)
        } catch (error: TurnsRunningException) {
            if (scope != currentScope()) return@around
            update { it.copy(operation = ZedOperation.IDLE) }
            restartPrompt = ZedRestartPrompt(maxOf(error.generating, 1))
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope != currentScope()) return@around
            // A lost reply (or BUSY) can still mean a restart is running; the gateway reports it.
            val status = refresh()
            if (status?.restarting == true && scope == currentScope()) { awaitReady(previousEpoch, ZedOperation.RESTARTING, scope); return@around }
            update { it.copy(operation = ZedOperation.IDLE, issue = ZedControlText.failure(error)) }
        }
    }

    /** Polls `zed.status` until the bridge is up with a new epoch (any epoch after a start), for up to 90 s. */
    private fun awaitReady(previousEpoch: String?, operation: ZedOperation, scope: String) {
        update { it.copy(operation = operation) }
        recovery?.cancel()
        recovery = this.scope.launch {
            val deadline = System.currentTimeMillis() + 90_000
            var sawRestarting = false
            while (true) {
                delay(2000)
                if (scope != currentScope()) { recovery = null; return@launch }
                val status = refresh()
                if (status != null && scope == currentScope()) {
                    if (status.restarting) sawRestarting = true
                    else if (status.bridge == "up" && (operation == ZedOperation.STARTING || previousEpoch == null || status.epoch != previousEpoch)) {
                        finish(scope, null); return@launch
                    } else if (operation == ZedOperation.RESTARTING && sawRestarting) {
                        finish(scope, "Zed не перезапустился. Проверьте Zed на компьютере."); return@launch
                    }
                }
                if (System.currentTimeMillis() >= deadline) {
                    finish(scope, if (operation == ZedOperation.STARTING) "Zed не запустился за 90 секунд." else "Zed не перезапустился за 90 секунд.")
                    return@launch
                }
            }
        }
    }

    private fun finish(scope: String, failure: String?) {
        recovery = null
        if (scope != currentScope()) return
        update { it.copy(operation = ZedOperation.IDLE, issue = failure.orEmpty()) }
        if (failure == null) model.refresh()
    }
}

/** Settings › Connection & access: Zed's state on the gateway host and its start/restart control (iOS `ZedSettingsRow`). */
@Composable internal fun ZedSettingsRow(model: ZedLinkViewModel) {
    val zed = model.zed
    val scope = rememberCoroutineScope()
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
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = Ink); Spacer(Modifier.width(8.dp))
            }
            Text(health.label, color = color, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
        }
        if (zed.issue.isNotEmpty()) Text(zed.issue, color = Danger, fontSize = 12.sp)
        if (zed.canControl) {
            when (health) {
                ZedHealth.DOWN -> OutlinedButton(onClick = { scope.launch { zed.start() } }) { Text("Запустить Zed") }
                ZedHealth.HUNG, ZedHealth.RUNNING -> OutlinedButton(onClick = zed::requestRestart) { Text("Перезапустить Zed") }
                else -> {}
            }
        } else if (zed.status != null) Text("Запуск и перезапуск не настроены на gateway.", color = Muted, fontSize = 12.sp)
    }
}

/** Installed and staged patched Zed release; the update itself runs on the gateway (iOS `ZedUpdateRow`). */
@Composable internal fun ZedUpdateRow(model: ZedLinkViewModel, update: ZedUpdateStatus) {
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        update.installedTag?.let { Text("Версия: ${ZedUpdateStatus.short(it)}", color = Muted, fontSize = 12.sp) }
        val pending = update.pendingTag
        if (pending != null) {
            Text("Обновление ${ZedUpdateStatus.short(pending)}: ${update.waitingText}", color = Warning, fontSize = 12.sp)
            if (!update.applying) TextButton(onClick = { scope.launch { model.zed.updateNow() } }) { Text("Обновить без ожидания паузы", fontSize = 12.sp) }
        } else update.lastResultText?.let { Text(it, color = Muted, fontSize = 12.sp) }
    }
}

/** The Zed restart confirmation, shared by Settings and alerts; after `TURNS_RUNNING` it asks again with the count. */
@Composable internal fun ZedRestartDialog(model: ZedLinkViewModel) {
    val prompt = model.zed.restartPrompt ?: return
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { model.zed.restartPrompt = null }, title = { Text(prompt.title) }, text = { Text(prompt.message) },
        confirmButton = { TextButton(onClick = { model.zed.restartPrompt = null; scope.launch { model.zed.restart(prompt.force) } }) {
            Text(prompt.confirmTitle, color = Danger) } },
        dismissButton = { TextButton(onClick = { model.zed.restartPrompt = null }) { Text("Отмена") } })
}
