package dev.zedlink.app

import android.graphics.Bitmap
import androidx.compose.foundation.Image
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

/**
 * Shown on a paired phone: a QR code another phone scans in "Add connection". The new phone pairs
 * with a one-time code and gets its own device credential; this phone stays paired.
 */
@Composable internal fun InvitePhonePage(profile: ConnectionProfile, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pairingId by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var link by remember { mutableStateOf("") }
    var expiresAt by remember { mutableStateOf(0L) }
    var status by remember { mutableStateOf("") }
    var pairedName by remember { mutableStateOf("") }
    var issue by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }

    fun client(): GatewayClient {
        val token = TokenVault.read(context, profile.gatewayId)
            ?: throw GatewayException("Этот телефон не спарен с gateway, приглашать нечем.", "UNAUTHENTICATED")
        return GatewayClient(profile, token)
    }
    fun start() {
        if (busy) return
        busy = true; issue = ""; status = ""; link = ""
        scope.launch {
            try {
                val (id, value, seconds) = client().invitePhone()
                link = ConnectionLinks.invite(profile, value)
                pairingId = id; code = value
                expiresAt = System.currentTimeMillis() + seconds * 1000L
                status = "waiting"
            } catch (error: Exception) { issue = connectionFailure(error) }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { start() }
    LaunchedEffect(pairingId, status) {
        val id = pairingId
        while (id.isNotEmpty() && status == "waiting" && pairingId == id) {
            delay(2_000)
            try {
                val (next, name, seconds) = client().inviteStatus(id)
                if (pairingId != id) break
                issue = ""
                if (next == "paired") pairedName = name ?: "новый телефон"
                seconds?.let { expiresAt = System.currentTimeMillis() + it * 1000L }
                status = next
            } catch (error: Exception) { issue = "Не удалось проверить статус: " + connectionFailure(error) }
        }
    }
    LaunchedEffect(status) { while (status == "waiting") { now = System.currentTimeMillis(); delay(1_000) } }
    val qr = remember(link) { link.takeIf { it.isNotEmpty() }?.let { runCatching { InviteQR.bitmap(it).asImageBitmap() }.getOrNull() } }

    ConnectionPage("Пригласить телефон", close) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (pairedName.isNotEmpty()) {
                Text("Телефон «$pairedName» подключён", fontWeight = FontWeight.SemiBold, color = Green)
                Text("У него своя сессия. Этот телефон остаётся подключённым.", color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                Button(onClick = close) { Text("Готово") }
            } else if (qr != null && status == "waiting") {
                Image(qr, "QR-код приглашения", filterQuality = FilterQuality.None,
                    modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp))
                        .background(Color.White).testTag("invite-qr"))
                Text("На новом телефоне: ZLink → Добавить подключение → Сканировать QR.", textAlign = TextAlign.Center, fontSize = 13.sp)
                Text("Код вручную", color = Muted, fontSize = 12.sp)
                Text(InviteQR.grouped(code), fontFamily = FontFamily.Monospace, fontSize = 22.sp, modifier = Modifier.testTag("invite-code"))
                val left = ((expiresAt - now) / 1000).coerceAtLeast(0)
                Text(if (left > 0) "Код действует ещё ${left / 60}:${"%02d".format(left % 60)}" else "Код истёк",
                    color = if (left > 0) Muted else Warning, fontSize = 12.sp)
                Text("Код одноразовый. Пока он открыт, новый код с рабочей станции его заменит.", color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
            } else if (busy) {
                CircularProgressIndicator()
                Text("Получаю код у gateway…", color = Muted)
            }
            if (status == "closed" && pairedName.isEmpty())
                Text("Код больше не действует: истёк, исчерпаны попытки или его заменил другой код.", color = Warning, fontSize = 13.sp, textAlign = TextAlign.Center)
            if (issue.isNotEmpty()) Text(issue, color = Warning, fontSize = 13.sp, textAlign = TextAlign.Center)
            if (pairedName.isEmpty() && !busy && (status != "waiting" || issue.isNotEmpty()))
                Button(onClick = { start() }, modifier = Modifier.testTag("invite-new-code")) { Text("Новый код") }
        }
    }
}
