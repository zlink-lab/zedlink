package dev.zedlink.app

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal object InviteQR {
    fun bitmap(value: String, size: Int = 640): Bitmap {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2)
        val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix.get(index % matrix.width, index / matrix.width)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    }

    fun grouped(code: String): String =
        if (code.length == 10) "${code.take(3)} ${code.substring(3, 6)} ${code.takeLast(4)}" else code
}

private data class GatewayInvite(
    val gatewayId: String, val title: String, val client: ConnectionProfile, val connections: List<ConnectionProfile>,
    val pairingId: String = "", val code: String = "", val status: String = "", val pairedName: String = "", val issue: String = "",
)

/**
 * Shown on a paired phone: choose gateways and addresses, then show one QR code another phone scans
 * in "Add connection". The new phone pairs with one-time codes and gets its own device credential
 * on every chosen gateway; this phone stays paired. `preselected` is a profile id, null selects all.
 */
@Composable internal fun InvitePhonePage(profiles: List<ConnectionProfile>, preselected: String?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val paired = remember(profiles) { profiles.filter { TokenVault.read(context, it.gatewayId) != null } }
    val groups = remember(paired) { paired.groupBy { it.gatewayId.lowercase() }.toList() }
    var selected by remember(paired) {
        mutableStateOf(if (preselected != null && paired.any { it.id == preselected }) setOf(preselected) else paired.map { it.id }.toSet())
    }
    var invites by remember { mutableStateOf<List<GatewayInvite>>(emptyList()) }
    var link by remember { mutableStateOf("") }
    var showingQR by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var expiresAt by remember { mutableStateOf(0L) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var round by remember { mutableStateOf(0) }

    fun client(profile: ConnectionProfile): GatewayClient {
        val token = TokenVault.read(context, profile.gatewayId)
            ?: throw GatewayException("Этот телефон не спарен с gateway.", "UNAUTHENTICATED")
        return GatewayClient(profile, token)
    }
    fun start() {
        if (busy) return
        busy = true
        scope.launch {
            // «Новые коды» keeps gateways the new phone already paired with.
            val kept = invites.filter { it.pairedName.isNotEmpty() }
            val requested = groups.filter { (id, _) -> kept.none { it.gatewayId == id } }.mapNotNull { (id, rows) ->
                val chosen = rows.filter { it.id in selected }
                chosen.firstOrNull()?.let { GatewayInvite(id, chosen.joinToString(", ") { it.name }, it, chosen) }
            }
            val opened = requested.map { invite ->
                async {
                    try {
                        val (pairingId, code, _) = client(invite.client).invitePhone()
                        invite.copy(pairingId = pairingId, code = code, status = "waiting")
                    } catch (error: Exception) { invite.copy(issue = connectionFailure(error)) }
                }
            }.awaitAll()
            invites = kept + opened
            expiresAt = System.currentTimeMillis() + 300_000
            val ready = opened.filter { it.status == "waiting" }
            link = when {
                ready.size == 1 && ready[0].connections.size == 1 -> ConnectionLinks.invite(ready[0].connections[0], ready[0].code)
                ready.isNotEmpty() -> InviteBundles.link(ready.map { invite ->
                    InviteBundles.Gateway(invite.gatewayId, invite.code, invite.connections.map {
                        InviteBundles.Connection(it.name, it.endpoint, it.meshEndpoint.orEmpty())
                    })
                })
                else -> ""
            }
            showingQR = true
            busy = false
            round++
        }
    }
    LaunchedEffect(round) {
        val current = round
        while (round == current && invites.any { it.status == "waiting" }) {
            delay(2_000)
            invites.forEachIndexed { index, invite ->
                if (invite.status != "waiting" || round != current) return@forEachIndexed
                val next = try {
                    val (status, name, seconds) = client(invite.client).inviteStatus(invite.pairingId)
                    seconds?.let { expiresAt = minOf(expiresAt, System.currentTimeMillis() + it * 1000L) }
                    invite.copy(status = status, issue = "", pairedName = if (status == "paired") name ?: "новый телефон" else "")
                } catch (error: Exception) { invite.copy(issue = "Не удалось проверить статус: " + connectionFailure(error)) }
                if (round == current) invites = invites.toMutableList().also { it[index] = next }
            }
        }
    }
    LaunchedEffect(showingQR, round) { while (showingQR) { now = System.currentTimeMillis(); delay(1_000) } }
    val qr = remember(link) { link.takeIf { it.isNotEmpty() }?.let { runCatching { InviteQR.bitmap(it).asImageBitmap() }.getOrNull() } }

    ConnectionPage("Пригласить телефон", close) {
        if (!showingQR) {
            Text("Отметьте подключения для нового телефона. Он получит свой доступ к каждому выбранному gateway, этот телефон останется подключённым.",
                color = Muted, fontSize = 12.sp)
            if (groups.isEmpty()) Text("Нет спаренных подключений: приглашать нечем.", color = Warning)
            groups.forEach { (gatewayId, rows) ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("GATEWAY " + gatewayId.take(8), color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                    val all = rows.all { it.id in selected }
                    TextButton(onClick = { selected = if (all) selected - rows.map { it.id }.toSet() else selected + rows.map { it.id } }) {
                        Text(if (all) "Снять все" else "Выбрать все", fontSize = 12.sp)
                    }
                }
                rows.forEach { profile ->
                    Row(Modifier.fillMaxWidth().clickable { selected = if (profile.id in selected) selected - profile.id else selected + profile.id }
                        .padding(vertical = 4.dp).testTag("invite-select-${profile.id}"), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = profile.id in selected, onCheckedChange = null)
                        Column(Modifier.padding(start = 8.dp)) {
                            Text(profile.name)
                            Text(profile.endpoint, color = Muted, fontSize = 12.sp, maxLines = 1)
                            profile.meshEndpoint?.let { Text("Mesh · $it", color = Muted, fontSize = 11.sp, maxLines = 1) }
                        }
                    }
                }
            }
            Button(onClick = { start() }, enabled = selected.isNotEmpty() && !busy, modifier = Modifier.padding(top = 8.dp).testTag("invite-show-qr")) {
                Text("Показать QR")
            }
            if (busy) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp)); Text("  Получаю коды у gateway…", color = Muted)
            }
        } else Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val waiting = invites.any { it.status == "waiting" }
            if (waiting && qr != null) {
                Image(qr, "QR-код приглашения", filterQuality = FilterQuality.None,
                    modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp))
                        .background(Color.White).testTag("invite-qr"))
                Text("На новом телефоне: ZLink → Добавить подключение → Сканировать QR.", textAlign = TextAlign.Center, fontSize = 13.sp)
                val left = ((expiresAt - now) / 1000).coerceAtLeast(0)
                Text(if (left > 0) "Коды действуют ещё ${left / 60}:${"%02d".format(left % 60)}" else "Коды истекли",
                    color = if (left > 0) Muted else Warning, fontSize = 12.sp)
            }
            invites.forEach { invite ->
                Column(Modifier.fillMaxWidth()) {
                    Text(invite.title, fontWeight = FontWeight.SemiBold)
                    when {
                        invite.pairedName.isNotEmpty() -> Text("Подключён «${invite.pairedName}»", color = Green, fontSize = 12.sp)
                        invite.status == "waiting" -> Text("Ждёт новый телефон · код ${InviteQR.grouped(invite.code)}", color = Muted,
                            fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("invite-code"))
                        invite.status == "closed" -> Text("Код больше не действует", color = Warning, fontSize = 12.sp)
                    }
                    if (invite.issue.isNotEmpty()) Text(invite.issue, color = Warning, fontSize = 12.sp)
                }
            }
            Text("Коды одноразовые. Пока они открыты, новый код с рабочей станции заменит код этого gateway.",
                color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
            if (invites.none { it.status == "waiting" }) {
                if (invites.any { it.pairedName.isNotEmpty() }) Button(onClick = close) { Text("Готово") }
                if (invites.any { it.pairedName.isEmpty() })
                    TextButton(onClick = { start() }, enabled = !busy, modifier = Modifier.testTag("invite-new-code")) { Text("Новые коды") }
            }
            TextButton(onClick = { showingQR = false; invites = emptyList(); link = ""; round++ }, enabled = !busy) { Text("Изменить выбор") }
        }
    }
}

/**
 * On the new phone after scanning a multi-connection invite: pairs with every gateway in it and
 * saves all its addresses. A gateway this phone is already paired with keeps its credential.
 */
@Composable internal fun ImportInvitePage(state: AppState, model: ZedLinkViewModel, gateways: List<InviteBundles.Gateway>, close: () -> Unit) {
    var deviceName by remember { mutableStateOf("Android phone") }
    var results by remember { mutableStateOf<Map<String, Pair<Boolean, String>>>(emptyMap()) }
    var running by remember { mutableStateOf(false) }
    val done = gateways.all { results[it.id]?.first == true }
    ConnectionPage("Подключения из приглашения", { if (!running) close() }) {
        Text("Телефон получит свой доступ к каждому gateway из приглашения. Сначала проверяются HTTPS и gateway ID.", color = Muted, fontSize = 12.sp)
        OutlinedTextField(deviceName, { deviceName = it }, label = { Text("Имя этого телефона") }, enabled = !running && !done,
            singleLine = true, modifier = Modifier.fillMaxWidth())
        gateways.forEach { gateway ->
            Text("GATEWAY " + gateway.id.take(8), color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(top = 8.dp))
            gateway.connections.forEach { connection ->
                Column {
                    Text(connection.name)
                    Text(connection.endpoint, color = Muted, fontSize = 12.sp, maxLines = 1)
                    if (connection.mesh.isNotEmpty()) Text("Mesh · ${connection.mesh}", color = Muted, fontSize = 11.sp, maxLines = 1)
                }
            }
            results[gateway.id]?.let { (ok, message) -> Text(message, color = if (ok) Green else Warning, fontSize = 12.sp) }
        }
        if (done) Button(onClick = close) { Text("Готово") }
        else Button(onClick = {
            running = true
            model.importInvite(gateways.filter { results[it.id]?.first != true }, deviceName,
                { id, ok, message -> results = results + (id to (ok to message)) }) { running = false }
        }, enabled = !running && !state.connectionBusy && !state.connecting && deviceName.isNotBlank(),
            modifier = Modifier.padding(top = 8.dp).testTag("import-invite")) { Text("Подключить") }
        if (running) Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp)); Text("  Спариваю…", color = Muted)
        }
    }
}
