package dev.zedlink.app

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable internal fun SettingsScreen(state: AppState, model: ZedLinkViewModel, connections: () -> Unit) {
    val activity = LocalActivity.current as? MainActivity
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    var notificationRevision by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<ConnectionProfile?>(null) }
    var diagnostics by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) notificationRevision++ }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    // Refresh after system Settings, and after the activity's permission result.
    val permission = remember(notificationRevision, state.notificationsEnabled, model.notificationRevision) { model.approvalNotifications.generalDeliveryStatus() }
    removing?.let { profile -> ForgetAccessDialog(profile, { removing = null }) { model.forget(profile); removing = null } }
    if (diagnostics) SettingsDetailDialog("Diagnostics", { diagnostics = false }) {
        SettingsValue("Connection", state.status)
        state.profile?.let { SettingsValue("Gateway identity", it.gatewayId) }
        SettingsValue("Workspace", state.targets.firstOrNull { it.id == state.targetId }?.label ?: "Not selected")
        val prefix = if (state.live) "" else "Last known · "
        listOf("Files" to "project.files", "Terminal viewing" to "terminal.list", "Terminal input" to "terminal.input",
            "Debugger" to "debugger.snapshot", "Clipboard read" to "clipboard.read", "Clipboard write" to "clipboard.write").forEach { (label, id) ->
            SettingsValue(label, if (state.capabilities.isEmpty()) "Unknown" else prefix + if (id in state.capabilities) "Available" else "Unavailable")
        }
        Text("Change remote access permissions in desktop Zed.", color = Muted, fontSize = 12.sp)
        if (state.issue.isNotBlank()) Text(state.issue, color = MaterialTheme.colorScheme.error)
        if (state.profile != null) TextButton(onClick = model::connect) { Text("Reconnect") }
    }
    if (help) SettingsDetailDialog("Help & about", { help = false }) {
        SettingsValue("Version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        SettingsValue("Interface revision", BuildConfig.UI_REVISION)
        TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/tjnull/zedlink/blob/main/wiki/Running-and-Pairing.md"))) }) { Text("Setup & pairing") }
        TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/tjnull/zedlink/blob/main/wiki/Security.md"))) }) { Text("Security & access") }
        TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/tjnull/zedlink/blob/main/LICENSE"))) }) { Text("License") }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Text("Settings", fontSize = 28.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 18.dp))
        SettingsSection("This device")
        SettingsValue("Appearance", state.appearance.replaceFirstChar { it.uppercase() })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("system", "dark", "light").forEach { value ->
                FilterChip(selected = state.appearance == value, onClick = { model.setAppearance(value) },
                    label = { Text(value.replaceFirstChar { it.uppercase() }) }, modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp))
            }
        }
        SettingsSection("Notifications")
        SettingsValue("Local Agent alerts", if (!permission.allowed) permission.message else if (state.notificationsEnabled) "Enabled" else "Disabled")
        Text("Approvals, input requests, completed or cancelled turns, request failures, and context compaction while the app receives Zed updates.", color = Muted, fontSize = 12.sp)
        if (permission.allowed && state.notificationsEnabled) {
            TextButton(onClick = { feedback = runCatching { model.approvalNotifications.sendTest(); "Test sent. Check Notification Center if no banner appears." }.getOrElse { it.message ?: "Test failed." } }) { Text("Send test notification") }
            TextButton(onClick = { feedback = runCatching { model.approvalNotifications.sendActivityTest(); "Activity test sent. Check Notification Center if no banner appears." }.getOrElse { it.message ?: "Test failed." } }) { Text("Test activity alert") }
            TextButton(onClick = { model.disableNotifications(); feedback = "" }) { Text("Disable alerts") }
        } else {
            if (permission.allowed || permission.requestable) TextButton(onClick = { activity?.enableApprovalNotifications(); feedback = "" }, enabled = activity != null) { Text("Enable alerts") }
            if (state.notificationsEnabled) TextButton(onClick = { model.disableNotifications() }) { Text("Disable alerts") }
        }
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("System notification settings") }
        if (feedback.isNotBlank()) Text(feedback, fontSize = 12.sp)
        if (model.notificationMessage.isNotBlank()) Text(model.notificationMessage, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        if (state.notificationsEnabled) {
            SettingsValue("Agent approvals channel", model.approvalNotifications.deliveryStatus().message)
            SettingsValue("Agent activity channel", model.approvalNotifications.activityDeliveryStatus().message)
        }
        SettingsValue("Native push", "Not configured")
        SettingsValue("Watch alerts", "Phone mirroring only")
        Text("Local alerts need incoming app updates. They cannot guarantee delivery while suspended or force-stopped. FCM is not configured; browser push is the available background option.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
        state.profile?.let { profile ->
            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(profile.endpoint))) }) { Text("Set up browser push") }
        }
        SettingsSection("Connection & access")
        SettingsValue(state.profile?.name ?: "No connection", state.status)
        model.activeRouteLabel?.let { Text(it, color = Muted, fontSize = 12.sp) }
        TextButton(onClick = connections) { Text("Manage connections") }
        if (state.profile != null) ZedSettingsRow(model.zed)
        TextButton(onClick = { diagnostics = true }) { Text("Diagnostics") }
        SettingsSection("Usage")
        TextButton(onClick = { model.navigator.push(Route.Limits) }) { Text("Лимиты") }
        TextButton(onClick = { model.navigator.push(Route.Statistics) }) { Text("Статистика") }
        TextButton(onClick = { model.navigator.push(Route.AutopilotSettings) }) { Text("Настройки автопилота") }
        state.profile?.let { profile -> TextButton(onClick = { removing = profile }) { Text("Remove local access", color = MaterialTheme.colorScheme.error) } }
        UpdateSettings(model.updates)
        SettingsSection("Support")
        val errors = remember(ErrorLog.revision) { ErrorLog.count }
        TextButton(onClick = { ErrorLog.showing = true }) { Text(if (errors > 0) "Ошибки ($errors)" else "Ошибки") }
        DiagnosticsSwitch()
        TextButton(onClick = { help = true }) { Text("Help & about") }
        Spacer(Modifier.height(16.dp))
    }
}

/** Settings › «Диагностика»: crash and request telemetry to our GlitchTip (Telemetry.kt), on by default. */
@Composable private fun DiagnosticsSwitch() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(Telemetry.enabled) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Surface)
        .padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("Диагностика", fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = { value -> Telemetry.setEnabled(context, value); enabled = value })
    }
    Text("Отправляет сбои, ошибки и журнал запросов к gateway (без токенов и паролей) на наш сервер GlitchTip, чтобы находить и чинить проблемы.",
        color = Muted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
}

@Composable internal fun SettingsSection(title: String) {
    Text(title.uppercase(), color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 22.dp, bottom = 8.dp))
}
@Composable internal fun SettingsValue(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Surface)
        .padding(horizontal = 14.dp, vertical = 12.dp)) {
        Text(label, fontWeight = FontWeight.Medium)
        Text(value, color = Muted, fontSize = 13.sp)
    }
}
@Composable private fun SettingsDetailDialog(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()), content = content)
    }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}
@Composable internal fun ForgetAccessDialog(profile: ConnectionProfile, close: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Remove local access?") }, text = {
        Text("This removes the saved credential and every local address for ${profile.name}'s gateway. You will need to pair again. It does not revoke the device on the gateway or stop Zed.")
    }, confirmButton = { TextButton(onClick = confirm) { Text("Remove", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
