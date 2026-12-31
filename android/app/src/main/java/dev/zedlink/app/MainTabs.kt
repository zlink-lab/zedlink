package dev.zedlink.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The four tabs, in iOS order: Сводка first and selected at launch. */
enum class MainTab(val label: String) {
    SUMMARY("Сводка"), SESSIONS("Sessions"), AUTOPILOT("Автопилот"), SETTINGS("Settings");

    val icon: ImageVector
        get() = when (this) {
            SUMMARY -> Icons.AutoMirrored.Filled.ListAlt
            SESSIONS -> Icons.Default.Forum
            AUTOPILOT -> Icons.Default.History
            SETTINGS -> Icons.Default.Settings
        }
}

/** Which autopilot history a screen shows; all nulls: every saved gateway. */
data class AutopilotHistoryScope(val gatewayId: String? = null, val targetId: String? = null, val threadId: String? = null)

/** Screens pushed on a tab's own stack. */
sealed interface Route {
    /** The conversation; it is the one `ZedLinkViewModel.state.selectedThreadId` shows. */
    data class Thread(val id: String) : Route
    data object Limits : Route
    data object Statistics : Route
    data class ModelUsage(val gatewayId: String) : Route
    data class Machine(val id: String) : Route
    data class AutopilotHistory(val scope: AutopilotHistoryScope = AutopilotHistoryScope()) : Route
    data object AutopilotSettings : Route
    data class ThreadTokens(val gatewayId: String, val targetId: String, val threadId: String, val title: String) : Route
    data object Workspaces : Route
    /** Zed's thread import and history; a null project means the whole server. */
    data class ImportThreads(val projectId: String? = null, val projectName: String? = null) : Route
    data class ThreadHistory(val projectId: String? = null, val projectName: String? = null) : Route
    data object Connections : Route
}

/**
 * Tabs with one back stack each (plan §2.8): a thread opened from Сводка or from a notification
 * pops back to Сводка, one opened in Sessions to Sessions. Lives on the ViewModel, so the stacks
 * survive configuration changes.
 */
class AppNavigator {
    var tab by mutableStateOf(MainTab.SUMMARY)
    /** Все / Непрочитанные / колокольчик of the Сводка tab. */
    var summaryScope by mutableStateOf(SummaryScope.ALL)
    private val stacks: Map<MainTab, SnapshotStateList<Route>> = MainTab.entries.associateWith { mutableStateListOf() }

    fun stack(tab: MainTab = this.tab): List<Route> = stacks.getValue(tab)
    val top: Route? get() = stacks.getValue(tab).lastOrNull()

    fun push(route: Route) {
        val stack = stacks.getValue(tab)
        if (stack.lastOrNull() != route) stack.add(route)
    }

    fun pop(): Boolean = stacks.getValue(tab).removeLastOrNull() != null

    fun popToRoot(tab: MainTab = this.tab) = stacks.getValue(tab).clear()

    /**
     * Opens a thread on the stack in use: Сводка or Sessions; other tabs hand it to Сводка. The other
     * list tab drops a conversation it still shows, which would be stale now.
     */
    fun showThread(id: String, on: MainTab? = null) {
        val destination = on ?: if (tab == MainTab.SESSIONS) MainTab.SESSIONS else MainTab.SUMMARY
        tab = destination
        val other = stacks.getValue(if (destination == MainTab.SUMMARY) MainTab.SESSIONS else MainTab.SUMMARY)
        val stale = other.indexOfFirst { it is Route.Thread && it.id != id }
        if (stale >= 0) while (other.size > stale) other.removeAt(other.size - 1)
        push(Route.Thread(id))
    }

    /** Settings › Connections, from anywhere ("Manage connections", a pairing link). */
    fun showConnections() {
        tab = MainTab.SETTINGS
        popToRoot(MainTab.SETTINGS)
        push(Route.Connections)
    }

    /** A tapped notification opens its thread on the Сводка stack. */
    fun prepareForNotification() {
        tab = MainTab.SUMMARY
        popToRoot(MainTab.SUMMARY)
    }

    /** "Перейти в воркспейс": the Sessions list at its root. */
    fun showSessions() {
        tab = MainTab.SESSIONS
        popToRoot(MainTab.SESSIONS)
    }
}

/**
 * The app below the theme: tabs with their stacks, the conversation as a full screen, and the
 * server activity banner above everything. `conversation` is the thread screen of the other streams.
 */
@Composable internal fun MainTabsHost(model: ZedLinkViewModel, conversation: @Composable () -> Unit) {
    val state = model.state
    val nav = model.navigator
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun select(tab: MainTab) {
        focus.clearFocus(); keyboard?.hide()
        if (tab == nav.tab) {
            if (nav.stack().isNotEmpty()) nav.popToRoot()
            else if (tab == MainTab.SUMMARY) nav.summaryScope = nav.summaryScope.afterRetap(
                model.extras.unread.count { it.value > 0 }, model.extras.unreadFeedCount)
        }
        nav.tab = tab
    }

    ThreadRouteSync(model)
    LaunchedEffect(model.pairingImportRevision) { if (model.pairingImportRevision > 0) nav.showConnections() }
    LaunchedEffect(state.threads, state.profile?.gatewayId, state.targetId) {
        model.summary.absorb(state.threads, state.profile, state.targetId, model.workspaces.hosts)
    }

    val top = nav.top
    BackHandler(top is Route.Thread) { model.closeThread() }
    BackHandler(top != null && top !is Route.Thread) { nav.pop() }
    BackHandler(top == null && nav.tab != MainTab.SUMMARY) { select(MainTab.SUMMARY) }

    Box(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding()) {
            val wide = maxWidth >= 600.dp
            val content: @Composable () -> Unit = { TabDestination(model, nav.tab, top, conversation) }
            when {
                top is Route.Thread -> content()
                wide -> Row(Modifier.fillMaxSize()) {
                    TabRail(nav.tab, model, ::select)
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 900.dp).fillMaxSize()) { content() }
                    }
                }
                else -> Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) { content() }
                    TabBar(nav.tab, model, ::select)
                }
            }
        }
        ServerActivityBanner(Modifier.align(Alignment.TopCenter).statusBarsPadding())
        if (top !is Route.Thread) Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp)) { SharedInboxBar(model) }
    }
    ZedRestartDialog(model.zed, model.state.epoch)
    ErrorLogDialog()
}

/** Keeps the visible thread route and the ViewModel's selected thread in step. */
@Composable private fun ThreadRouteSync(model: ZedLinkViewModel) {
    val nav = model.navigator
    val topThread = (nav.top as? Route.Thread)?.id
    val selected = model.state.selectedThreadId
    val seen = remember { arrayOfNulls<String>(2) }
    LaunchedEffect(topThread, selected) {
        val topChanged = topThread != seen[0]
        val selectedChanged = selected != seen[1]
        val previous = seen[1]
        seen[0] = topThread; seen[1] = selected
        when {
            // The ViewModel opened a thread itself (a new session, a notification).
            selectedChanged && selected != null && topThread != selected -> nav.showThread(selected)
            // It closed the thread (back arrow, exposure stopped).
            selectedChanged && selected == null && topThread != null && topThread == previous -> nav.pop()
            topChanged && topThread != null && selected != topThread -> {
                model.selectThread(topThread).join()
                if (model.state.selectedThreadId == null && (nav.top as? Route.Thread)?.id == topThread) nav.pop()
            }
            topChanged && topThread == null && selected != null -> model.closeThread()
        }
    }
}

@Composable private fun TabDestination(model: ZedLinkViewModel, tab: MainTab, top: Route?, conversation: @Composable () -> Unit) {
    val nav = model.navigator
    when (top) {
        null -> when (tab) {
            MainTab.SUMMARY -> SummaryScreen(model)
            MainTab.SESSIONS -> SessionsScreen(model)
            MainTab.AUTOPILOT -> AutopilotTab(model)
            MainTab.SETTINGS -> SettingsScreen(model.state, model) { nav.push(Route.Connections) }
        }
        is Route.Thread -> conversation()
        Route.Limits -> LimitsScreen(model)
        Route.Statistics -> StatisticsScreen(model)
        is Route.ModelUsage -> ModelUsageScreen(model, top.gatewayId)
        is Route.Machine -> MachineDetailScreen(model, top.id)
        is Route.AutopilotHistory -> AutopilotHistoryScreen(model, top.scope)
        Route.AutopilotSettings -> AutopilotSettingsScreen(model)
        is Route.ThreadTokens -> ThreadTokensScreen(model, top.gatewayId, top.targetId, top.threadId, top.title)
        Route.Workspaces -> WorkspacesScreen(model)
        is Route.ImportThreads -> ImportThreadsScreen(model, top.projectId, top.projectName)
        is Route.ThreadHistory -> ThreadHistoryScreen(model, top.projectId, top.projectName)
        Route.Connections -> Column(Modifier.fillMaxSize()) {
            ScreenBar("Connections", onBack = { nav.pop() })
            Box(Modifier.weight(1f)) { ConnectionsScreen(model.state, model) }
        }
    }
}

@Composable private fun TabIcon(tab: MainTab, model: ZedLinkViewModel) {
    val count = if (tab == MainTab.SUMMARY) model.extras.unreadTotal else 0
    if (count > 0) BadgedBox(badge = { Badge { Text(if (count > 99) "99+" else count.toString()) } }) { Icon(tab.icon, null) }
    else Icon(tab.icon, null)
}

@Composable private fun TabBar(selected: MainTab, model: ZedLinkViewModel, onSelect: (MainTab) -> Unit) {
    HorizontalDivider(color = Line)
    NavigationBar(containerColor = Surface, tonalElevation = 0.dp) {
        MainTab.entries.forEach { tab ->
            NavigationBarItem(selected = selected == tab, onClick = { onSelect(tab) },
                icon = { TabIcon(tab, model) }, label = { Text(tab.label, maxLines = 1) })
        }
    }
}

@Composable private fun TabRail(selected: MainTab, model: ZedLinkViewModel, onSelect: (MainTab) -> Unit) {
    NavigationRail(Modifier.navigationBarsPadding(), containerColor = Surface, windowInsets = WindowInsets(0, 0, 0, 0)) {
        Spacer(Modifier.height(16.dp))
        MainTab.entries.forEach { tab ->
            NavigationRailItem(selected = selected == tab, onClick = { onSelect(tab) },
                icon = { TabIcon(tab, model) }, label = { Text(tab.label, maxLines = 1) })
        }
    }
}

/** What the app waits on the server for; only its ✕ (on an operation that can be dropped) takes touches. */
@Composable private fun ServerActivityBanner(modifier: Modifier) {
    val banner = ServerActivity.banner ?: return
    Row(modifier.padding(horizontal = 24.dp, vertical = 4.dp).shadow(8.dp, CircleShape).clip(CircleShape).background(Raised)
        .border(1.dp, Line, CircleShape).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = Ink)
        Text(if (banner.slow) banner.label + " Сервер отвечает дольше обычного" else banner.label,
            color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 2, modifier = Modifier.weight(1f, fill = false))
        if (banner.cancellable) {
            Icon(Icons.Default.Close, "Прервать", tint = Muted,
                modifier = Modifier.size(28.dp).clip(CircleShape).clickable(onClick = ServerActivity::cancel).padding(5.dp))
        }
    }
}
