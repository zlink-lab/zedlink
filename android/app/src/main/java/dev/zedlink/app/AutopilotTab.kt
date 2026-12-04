package dev.zedlink.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

/** The «Автопилот» tab root (iOS `AutopilotTabView` + `AutopilotSection`). STUB: filled by the stats fork. */
@Composable internal fun AutopilotTab(model: ZedLinkViewModel) {
    Column(Modifier.fillMaxSize()) { ScreenBar("Автопилот") }
}

/** iOS `AutopilotHistoryView`. STUB. */
@Composable internal fun AutopilotHistoryScreen(model: ZedLinkViewModel, scope: AutopilotHistoryScope) {
    Column(Modifier.fillMaxSize()) { ScreenBar("История автопилота", onBack = { model.navigator.pop() }) }
}

/** iOS `AutopilotSettingsView`. STUB. */
@Composable internal fun AutopilotSettingsScreen(model: ZedLinkViewModel) {
    Column(Modifier.fillMaxSize()) { ScreenBar("Автопилот", onBack = { model.navigator.pop() }) }
}
