package dev.zedlink.app

import android.text.format.DateUtils
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties

/** «Вышла новая версия» and the download/install progress; shown above every screen. */
@Composable internal fun UpdateDialogs(updates: AppUpdater) {
    val activity = LocalActivity.current ?: return
    val update = updates.available
    if (updates.prompt && update != null) AlertDialog(
        onDismissRequest = updates::later,
        modifier = Modifier.testTag("update-dialog"),
        title = { Text("Вышла ZLink ${update.versionName}") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text("Сейчас установлена ${updates.installedVersionName}. Обновить?")
                if (update.release.notes.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(update.release.notes, color = Muted, fontSize = 13.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = { updates.install(activity) }, modifier = Modifier.testTag("update-install")) { Text("Обновить") } },
        dismissButton = { TextButton(onClick = updates::later) { Text("Позже") } },
    )
    val busy = updates.busy
    if (busy == AppUpdater.Busy.DOWNLOADING || busy == AppUpdater.Busy.INSTALLING) AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(if (busy == AppUpdater.Busy.DOWNLOADING) "Скачиваю ${update?.versionName ?: "обновление"}" else "Устанавливаю…") },
        text = {
            Column {
                if (busy == AppUpdater.Busy.DOWNLOADING) LinearProgressIndicator(progress = { updates.progress }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text(if (busy == AppUpdater.Busy.DOWNLOADING) "${(updates.progress * 100).toInt()}%"
                    else "Android может попросить подтвердить. После установки ZLink перезапустится.", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = {},
        dismissButton = { if (busy == AppUpdater.Busy.DOWNLOADING) TextButton(onClick = updates::cancel) { Text("Отмена") } },
    )
}

@Composable internal fun UpdateSettings(updates: AppUpdater) {
    val activity = LocalActivity.current
    SettingsSection("Обновления")
    SettingsValue("Версия", "${updates.installedVersionName} (${updates.installedVersionCode})")
    val update = updates.available
    val status = when {
        updates.busy == AppUpdater.Busy.CHECKING -> "Проверяю…"
        update != null -> "Доступна ${update.versionName}"
        updates.lastChecked > 0 -> "Последняя проверка: " + DateUtils.getRelativeTimeSpanString(updates.lastChecked)
        else -> "Ещё не проверялось"
    }
    SettingsValue("GitHub Releases", status)
    if (updates.message.isNotBlank()) Text(updates.message, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp).testTag("update-message"))
    Row {
        if (update != null && activity != null) TextButton(onClick = { updates.install(activity) }, enabled = updates.busy == null) { Text("Обновить до ${update.versionName}") }
        else TextButton(onClick = { updates.check() }, enabled = updates.busy == null, modifier = Modifier.testTag("update-check")) { Text("Проверить обновления") }
        if (activity != null) TextButton(onClick = { updates.openReleasePage(activity) }) { Text("Релизы") }
    }
    Text("Приложение раз в 6 часов проверяет релизы на GitHub и предлагает обновиться.", color = Muted, fontSize = 12.sp)
}
