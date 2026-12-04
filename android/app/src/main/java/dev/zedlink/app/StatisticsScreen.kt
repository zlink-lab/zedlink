package dev.zedlink.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

/** iOS `StatisticsView`. STUB: filled by the stats fork. */
@Composable internal fun StatisticsScreen(model: ZedLinkViewModel) {
    Column(Modifier.fillMaxSize()) { ScreenBar("Статистика", onBack = { model.navigator.pop() }) }
}

/** iOS `ModelUsageView`. STUB. */
@Composable internal fun ModelUsageScreen(model: ZedLinkViewModel, gatewayId: String) {
    Column(Modifier.fillMaxSize()) { ScreenBar("Модели и проекты", onBack = { model.navigator.pop() }) }
}

/** iOS `ThreadStatsView` ("Статистика треда"), opened from «Параметры треда». STUB. */
@Composable internal fun ThreadTokensScreen(model: ZedLinkViewModel, gatewayId: String, targetId: String, threadId: String, title: String) {
    Column(Modifier.fillMaxSize()) { ScreenBar("Статистика треда", onBack = { model.navigator.pop() }) }
}
