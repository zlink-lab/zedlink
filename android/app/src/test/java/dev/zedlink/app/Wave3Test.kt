package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

/** Port of iOS Wave3Tests: mesh address, old gateways, `/auto`, autopilot state, statistics. */
class Wave3Test {
    @Test fun detectsYggdrasilAddressesAsMesh() {
        assertEquals(RouteKind.MESH, RouteKind.detect("https://[201:abcd::1]:8443"))
        assertEquals(RouteKind.MESH, RouteKind.detect("https://[200::1]"))
        assertEquals(RouteKind.MESH, RouteKind.detect("https://[3ff:ffff:1::2]:8443"))
        assertEquals(RouteKind.MESH, RouteKind.detect("https://[0300:1::1]:8443"))
        assertNull(RouteKind.detect("https://[400::1]:8443"))
        assertNull(RouteKind.detect("https://[2001:db8::1]:8443"))
        assertNull(RouteKind.detect("https://[1ff::1]:8443"))
        assertEquals(RouteKind.TAILSCALE, RouteKind.detect("https://[fd7a:115c:a1e0::5]:8443"))
        assertEquals(RouteKind.LOCAL, RouteKind.detect("https://[fd00::5]:8443"))
        assertEquals(RouteKind.LOCAL, RouteKind.detect("https://192.168.1.4:8443"))
        assertEquals(RouteKind.TAILSCALE, RouteKind.detect("https://100.100.1.2:8443"))
        assertFalse(RouteKind.isYggdrasil("::1"))
        assertFalse(RouteKind.isYggdrasil("200.1.2.3"))
    }

    @Test fun profileWithoutMeshUsesMainAddress() {
        val profile = ConnectionProfile("Desktop", "https://ws.local:8443", "gw-1", route = RouteKind.LOCAL)
        assertNull(profile.meshEndpoint)
        assertEquals(listOf("https://ws.local:8443"), profile.endpoints)
        assertEquals("https://ws.local:8443", profile.preferredEndpoint)
        assertEquals("через локалку", profile.routeLabel(profile.endpoint))
    }

    @Test fun meshProfilePrefersLastWorkingAddress() {
        var profile = ConnectionProfile("Desktop", "https://ws.local:8443", "gw-1", route = RouteKind.LOCAL, meshEndpoint = "https://[201:abcd::1]:8443")
        assertEquals(listOf("https://ws.local:8443", "https://[201:abcd::1]:8443"), profile.endpoints)
        assertEquals("https://ws.local:8443", profile.preferredEndpoint)
        profile = profile.copy(lastWorkingEndpoint = "https://[201:abcd::1]:8443")
        assertEquals("https://[201:abcd::1]:8443", profile.preferredEndpoint)
        assertEquals("через mesh", profile.routeLabel(profile.preferredEndpoint))
        // An address the profile no longer has is never used.
        profile = profile.copy(lastWorkingEndpoint = "https://old.example:8443")
        assertEquals("https://ws.local:8443", profile.preferredEndpoint)
        assertEquals(listOf("https://ws.local:8443"), profile.copy(meshEndpoint = "  ").endpoints)
    }

    @Test fun endpointSelectionFollowsRecordedAddress() {
        EndpointSelection.reset()
        val profile = ConnectionProfile("Desktop", "https://ws.local:8443/", "gw-1", meshEndpoint = "https://[201::1]:8443")
        assertEquals("https://ws.local:8443", EndpointSelection.active(profile))
        var changes = 0
        EndpointSelection.onChange = { _, _ -> changes++ }
        EndpointSelection.record("https://[201::1]:8443", profile)
        EndpointSelection.record("https://[201::1]:8443", profile)
        assertEquals("https://[201::1]:8443", EndpointSelection.active(profile))
        assertEquals(1, changes)
        // A removed mesh address falls back to the main one.
        assertEquals("https://ws.local:8443", EndpointSelection.active(profile.copy(meshEndpoint = null)))
        EndpointSelection.onChange = null
        EndpointSelection.reset()
    }

    @Test fun onlyTransportFailuresSwitchAddresses() {
        assertTrue(GatewayErrors.isTransport(java.net.ConnectException()))
        assertTrue(GatewayErrors.isTransport(java.net.SocketTimeoutException()))
        assertTrue(GatewayErrors.isTransport(javax.net.ssl.SSLHandshakeException("x")))
        assertTrue(GatewayErrors.isTransport(java.net.UnknownHostException()))
        assertFalse(GatewayErrors.isTransport(kotlinx.coroutines.CancellationException()))
        assertFalse(GatewayErrors.isTransport(ChangedIdentityException()))
        assertFalse(GatewayErrors.isTransport(GatewayException("x", "UNAUTHENTICATED")))
    }

    @Test fun oldGatewayAnswersAreUnsupported() {
        assertTrue(GatewayErrors.isUnsupported(GatewayException("x", "UNSUPPORTED_CAPABILITY")))
        assertTrue(GatewayErrors.isUnsupported(GatewayException("x", "HTTP 403")))
        assertFalse(GatewayErrors.isUnsupported(GatewayException("x", "INVALID_REQUEST")))
        assertTrue(GatewayErrors.isProjectNotOpen(GatewayException("x", "PROJECT_NOT_OPEN")))
        assertFalse(GatewayErrors.isProjectNotOpen(GatewayException("x", "THREAD_NOT_LOADED")))
        assertTrue(GatewayErrors.isThreadNotLoaded(GatewayException("x", "THREAD_NOT_LOADED")))
    }

    @Test fun interceptedAutoCommandIsANoteNotASend() {
        assertEquals("Автопродолжение включено для этого треда",
            AutopilotInterception.message(JSONObject().put("intercepted", "autopilot").put("message", "Автопродолжение включено для этого треда")))
        assertEquals("Команда автопилота выполнена.", AutopilotInterception.message(JSONObject().put("intercepted", "autopilot")))
        assertNull(AutopilotInterception.message(JSONObject().put("outcome", "received")))
        assertNull(AutopilotInterception.message(JSONObject().put("intercepted", "other").put("message", "x")))
    }

    @Test fun threadsWithoutRecordAreOnAndStripStatus() {
        val now = Instant.now().epochSecond
        val status = AutopilotStatus.parse(JSONObject("""{
            "settings": {"enabled": true, "stop_percent": 98, "hold_percent": 95},
            "threads": [{"target_id": "t", "thread_id": "off", "auto_continue": false, "actions_today": 2}],
            "jobs": [{"job_id": "j1", "target_id": "t", "thread_id": "held", "kind": "continue", "at": ${now + 3600}, "reason": "budget_hold", "attempts": 0}],
            "log": [{"at": ${now - 60}, "target_id": "t", "thread_id": "held", "action": "continued", "detail": "ok"}]
        }"""))
        assertTrue(status.settings.hasEnabled)
        assertTrue(status.settings.hasStopPercent)
        assertFalse(status.settings.hasUserTurnsBypassLimits)
        val bypass = AutopilotSettings.parse(JSONObject().put("stop_percent", 98).put("user_turns_bypass_limits", true))
        assertTrue(bypass.hasUserTurnsBypassLimits && bypass.userTurnsBypassLimits)
        assertEquals(false, bypass.copy(userTurnsBypassLimits = false).changes(bypass)["user_turns_bypass_limits"])
        assertEquals("Автопилот: вкл", status.summary("t", "new").statusText)
        assertTrue(status.summary("t", "new").active)
        assertEquals("Автопилот: выкл", status.summary("t", "off").statusText)
        assertTrue(status.summary("t", "held").statusText.startsWith("Автопилот: ждёт сброса до "))
        assertEquals(1, status.log.size)
        assertFalse(status.copy(settings = status.settings.copy(enabled = false)).summary("t", "new").active)
    }

    @Test fun settingsSendOnlyChangedAndKnownFields() {
        val old = AutopilotSettings.parse(JSONObject().put("continue_text", "продолжай").put("daily_limit", 5).put("hold_percent", 95))
        assertFalse(old.hasEnabled)
        val changes = old.copy(dailyLimit = 7, enabled = false).changes(old)
        assertEquals(mapOf("daily_limit" to 7), changes)
        assertTrue(old.changes(old).isEmpty())
    }

    @Test fun autopilotNotes() {
        val stop = AutopilotLogEntry.parse(JSONObject().put("at", 1_800_000_000).put("action", "stopped").put("detail", "used 98.4"), 0)!!
        assertEquals("Автопилот: остановил на 98 %", stop.note(98))
        val resumed = AutopilotLogEntry.parse(JSONObject().put("at", 1_800_000_100).put("action", "continued").put("reason", "rate_limit"), 1)!!
        assertEquals("Автопилот: продолжил после сброса лимита", resumed.note(98))
        assertNull(AutopilotLogEntry.parse(JSONObject().put("action", "continued"), 2))
    }

    @Test fun tokenCountsAcceptBridgeAndColumnNames() {
        val bridge = TokenCounts.parse(JSONObject("""{"input_tokens":10,"output_tokens":5,"cache_read_tokens":100,"cache_write_tokens":20,"thought_tokens":3}"""))
        assertEquals(135, bridge.total)
        assertEquals(3, bridge.thought)
        assertEquals(10, TokenCounts.parse(JSONObject("""{"tokens":{"input":1,"output":2,"cache_read":3,"cache_write":4}}""")).total)
        assertEquals(99, TokenCounts.parse(JSONObject("""{"input":1,"total":99}""")).total)
        val stats = ThreadTokenStats.parse(JSONObject("""{"totals":{"input_tokens":1,"output_tokens":2,"turns":4},"compactions":1}"""))
        assertEquals(4, stats.turns)
        assertEquals(1, stats.compactions)
    }

    @Test fun usageStatsParseFlatAndNestedDays() {
        val flat = UsageStats.parse(JSONObject("""{
            "days": [
                {"day":"2026-11-27","agent":"claude","input":10,"output":1,"turns":2},
                {"day":"2026-11-27","agent":"codex","input":5,"turns":1},
                {"day":"2026-11-28","agent":"claude","input":7,"turns":1}],
            "threads": [{"target_id":"t","thread_id":"a","input":3},{"target_id":"t","thread_id":"b","input":9}]
        }"""))
        assertEquals(3, flat.days.size)
        assertEquals(listOf("claude", "codex"), flat.agents)
        assertEquals(18, flat.totals("claude").first.total)
        assertEquals(3, flat.totals("claude").second)
        assertEquals("b", flat.threads.first().threadId)
        val nested = UsageStats.parse(JSONObject("""{"days":[{"day":"2026-11-27","agents":[{"agent":"claude","input":4},{"agent":"codex","output":2}]}]}"""))
        assertEquals(2, nested.days.size)
        val samples = LimitSample.list(JSONObject().put("samples", JSONArray("""[{"kind":"five_hour","at":20,"used_percent":50},{"kind":"five_hour","at":10,"used_percent":140}]""")))
        assertEquals(listOf(100.0, 50.0), samples.map { it.usedPercent })
    }

    @Test fun seriesEditKeepsPositionAfterRemovingSteps() {
        val base = AutopilotSequence(listOf("a", "b", "c"), 2, 0, position = 4) // cycle 2, next "b"
        var edit = AutopilotSeriesEdit(base)
        assertEquals(1, edit.nextStep)
        edit = edit.copy(steps = edit.steps.filter { it.text != "a" })
        assertEquals(0, edit.nextStep)
        assertEquals(2, edit.result.position)
        assertTrue(edit.changed)
        assertFalse(AutopilotSeriesEdit(base).changed)
    }

    @Test fun threadListRowDecodesWorkspaceFields() {
        val thread = NativeThread.decode(JSONObject("""{
            "thread_id":"t1","title":"Fix","status":"Idle","agent":{"id":"claude-acp","name":"Claude Agent"},
            "project_id":"p1","host_id":"local","workspace_paths":["/w/app",""],"host_label":"guibot2","workspace_label":"app",
            "last_message_at":1800000000.5,"activity":{"phase":"compacting","label":"Compacting","detail":" "}
        }"""))!!
        assertEquals("Claude Agent", thread.agentName)
        assertEquals("claude-acp", thread.agentId)
        assertEquals(listOf("/w/app"), thread.workspacePaths)
        assertEquals(1_800_000_000L, thread.lastMessageAt!!.epochSecond)
        assertTrue(thread.activity.isCompacting)
        assertNull(thread.activity.detail)
        val old = NativeThread.decode(JSONObject("""{"thread_id":"t2","status":"Generating","current_turn_id":3}"""))!!
        assertEquals("Zed Agent", old.agentName)
        assertNull(old.lastMessageAt)
        assertEquals("responding", old.activity.phase)
        assertNull(NativeThread.decode(JSONObject("""{"title":"x"}""")))
    }

    @Test fun formatsAgeLikeIos() {
        val now = Instant.ofEpochSecond(1_800_000_000)
        assertEquals("только что", ExtrasFormat.ago(now.minusSeconds(30), now))
        assertEquals("12 мин назад", ExtrasFormat.ago(now.minusSeconds(12 * 60), now))
        assertEquals("5 ч 12 мин назад", ExtrasFormat.ago(now.minusSeconds(5 * 3600 + 12 * 60), now))
        assertEquals("3 дн 5 ч назад", ExtrasFormat.ago(now.minusSeconds(3 * 86400 + 5 * 3600), now))
        assertEquals("2 дн назад", ExtrasFormat.ago(now.minusSeconds(2 * 86400), now))
    }

    @Test fun limitLabels() {
        assertEquals("5 часов", LimitWindow.label("five_hour"))
        assertEquals("2 ч", LimitWindow.label("120m"))
        assertEquals("90 мин", LimitWindow.label("90m"))
        assertEquals("1,2 млн", TokenFormat.short(1_234_567))
        assertEquals("15 тыс.", TokenFormat.short(15_000))
    }
}

class SchedulePresetTest {
    private val now = Instant.ofEpochSecond(1_000_000)

    private fun agent(id: String, resetsIn: Long) = AgentLimits.parse(JSONObject().put("agent", id)
        .put("windows", JSONArray().put(JSONObject().put("kind", "five_hour").put("used_percent", 50).put("resets_at", now.epochSecond + resetsIn))))!!

    @Test fun soonStaysSendable() {
        val soon = SchedulePreset.soon(now)
        assertEquals(now.plusSeconds(75), soon)
        assertEquals(soon, SchedulePreset.sendable(soon, now))
        val later = now.plusSeconds(600)
        assertEquals(later.plusSeconds(65), SchedulePreset.sendable(soon, later))
    }

    @Test fun hoursCountFromNow() = assertEquals(now.plusSeconds(3 * 3600), SchedulePreset.after(3, now))

    @Test fun cyclesFollowTheReset() {
        val reset = now.plusSeconds(600)
        assertEquals(reset.plusSeconds(120), SchedulePreset.cycle(1, reset, now))
        assertEquals(reset.plusSeconds(5 * 3600 + 120), SchedulePreset.cycle(2, reset, now))
        assertNull(SchedulePreset.cycle(1, now, now))
        assertNull(SchedulePreset.cycle(1, null, now))
    }

    @Test fun resetIsThatOfTheThreadsAgent() {
        val agents = listOf(agent("claude", 600), agent("codex", 900))
        assertEquals(now.plusSeconds(600), SchedulePreset.fiveHourReset(agents, "Claude Agent", now))
        assertEquals(now.plusSeconds(900), SchedulePreset.fiveHourReset(agents, "Codex", now))
        assertNull(SchedulePreset.fiveHourReset(agents, "Zed Agent", now))
        assertNull(SchedulePreset.fiveHourReset(agents, null, now))
        assertEquals(now.plusSeconds(600), SchedulePreset.fiveHourReset(listOf(agents[0]), null, now))
    }
}

class WorkspaceModelTest {
    @Test fun decodesHostsProjectsAndSkipsDrafts() {
        val host = WorkspaceHost.decode(JSONObject("""{
            "host_id":"ssh-1","kind":"ssh","label":"hotbot2","detail":"dev0@hotbot2:2222","connected":false,
            "projects":[{"project_id":"p1","host_id":"ssh-1","paths":["/home/dev0/prj"],"name":"","open":false,
              "threads":[
                {"thread_id":"t1","title":"Fix CI","agent":"Zed Agent","updated_at":"2026-11-26T10:00:00Z","loaded":true},
                {"thread_id":null,"title":"Draft","agent":"Zed Agent","updated_at":"2026-11-26T09:00:00Z","loaded":false},
                {"thread_id":"t2","title":null,"agent":"Codex","updated_at":"2026-11-20T09:00:00.123Z","loaded":false}]}]
        }"""))!!
        assertTrue(host.isSsh)
        assertEquals("dev0@hotbot2:2222", host.detail)
        val project = host.projects.first()
        assertEquals("/home/dev0/prj", project.name)
        assertEquals(listOf("t1", "t2"), project.threads.map { it.id })
        assertNull(project.threads[1].title)
        assertNotNull(project.threads[0].updatedAt)
        assertNotNull(project.threads[1].updatedAt)
        assertNull(WorkspaceHost.decode(JSONObject().put("kind", "local")))
    }

    @Test fun recentHistoryIsNewestFirstAcrossProjects() {
        fun project(id: String, thread: String, date: String) = JSONObject().put("project_id", id).put("paths", JSONArray().put("/p/$id")).put("name", id)
            .put("threads", JSONArray().put(JSONObject().put("thread_id", thread).put("agent", "Zed Agent").put("updated_at", date)))
        val host = WorkspaceHost.decode(JSONObject().put("host_id", "local").put("kind", "local")
            .put("projects", JSONArray().put(project("a", "old", "2026-11-20T09:00:00Z")).put(project("b", "new", "2026-11-26T09:00:00Z"))))!!
        val recent = RecentHistoryThread.recent(listOf(host))
        assertEquals(listOf("new", "old"), recent.map { it.id })
        assertEquals("b", recent.first().project)
    }

    @Test fun hostPathsAndSshCommands() {
        assertEquals("/home/dev0", HostPath.parent("/home/dev0/prj"))
        assertEquals("/", HostPath.parent("/home"))
        assertNull(HostPath.parent("/"))
        assertEquals("C:\\Users", HostPath.parent("C:\\Users\\dev"))
        assertEquals("C:\\", HostPath.parent("C:\\Users"))
        assertNull(HostPath.parent("C:\\"))
        assertEquals("/home", HostPath.child("/", "home"))
        assertEquals("/home/dev0/prj", HostPath.child("/home/dev0", "prj"))
        assertEquals("prj", HostPath.lastComponent("/home/dev0/prj"))
        assertEquals("ssh dev0@hotbot2 -p 2222", SshCommand.normalized("  ssh dev0@hotbot2 -p 2222 "))
        assertEquals("ssh dev0@hotbot2", SshCommand.normalized("dev0@hotbot2"))
        assertEquals("", SshCommand.normalized(" ssh "))
    }

    @Test fun workspaceFilterMatchesByIdThenHistoryThenName() {
        val host = WorkspaceHost.decode(JSONObject("""{
            "host_id":"local","kind":"local","label":"This computer",
            "projects":[
              {"project_id":"p1","paths":["/w/app"],"name":"app","open":true,"threads":[{"thread_id":"t-history","agent":"Zed Agent"}]},
              {"project_id":"p2","paths":["/w/docs"],"name":"docs","open":false}]
        }"""))!!
        val filter = WorkspaceFilter("local", "This computer", "p1", "app")
        fun t(id: String) = NativeThread(id, id, "Idle", null)
        assertTrue(filter.matches(t("a").copy(projectId = "p1"), listOf(host)))
        assertFalse(filter.matches(t("b").copy(projectId = "p2", project = "app"), listOf(host)))
        assertTrue(filter.matches(t("t-history"), listOf(host)))
        assertTrue(filter.matches(t("c").copy(project = "app"), listOf(host)))
        val byPaths = t("d").copy(workspacePaths = listOf("/w/docs"), project = "app")
        assertFalse(filter.matches(byPaths, listOf(host)))
        assertFalse(filter.matches(t("e").copy(hostId = "ssh-1", projectId = "p1"), listOf(host)))
        assertTrue(WorkspaceFilter("local", "This computer").matches(byPaths, listOf(host)))
        assertEquals(listOf("p1"), filter.narrow(listOf(host)).first().projects.map { it.id })
    }

    @Test fun threadSettingsDecodeModesAndConfigOptions() {
        val modes = NativeThreadSettings.decodeModes(JSONObject("""{"current":"code","available":[{"id":"ask","name":"Ask"},{"id":"code","name":"Code","description":"Edits files"}]}"""))!!
        assertEquals("code", modes.currentId)
        assertEquals(listOf("ask", "code"), modes.available.map { it.id })
        assertEquals("Edits files", modes.available.last().description)
        assertNull(NativeThreadSettings.decodeModes(null))
        val options = NativeThreadSettings.decodeConfigOptions(JSONArray("""[
            {"id":"effort","name":"Effort","current_value":"high","options":[{"value":"low","name":"Low"},{"value":"high","name":"High"}]},
            {"id":"empty","name":"Empty","options":[]}]"""))
        assertEquals(listOf("effort"), options.map { it.id })
        assertEquals("high", options.first().currentValue)
        assertEquals(listOf("low", "high"), options.first().options.map { it.value })
        assertTrue(NativeThreadSettings.decodeConfigOptions(null).isEmpty())
    }

    @Test fun promptFileNamesAreBareAndBounded() {
        assertEquals("notes.txt", promptFileName("notes.txt"))
        assertEquals("env", promptFileName(".env"))
        assertEquals("abc.md", promptFileName("a/b\\c.md"))
        assertEquals("attachment.txt", promptFileName("..."))
        assertTrue(promptFileName("x".repeat(300) + ".txt").toByteArray().size <= 120)
    }

    @Test fun entryTimesByIndex() {
        val times = NativeEntryTime.page(JSONArray("""[{"index":3,"at":10.5,"updated_at":12},{"index":"x","at":1,"updated_at":1}]"""))
        assertEquals(setOf(3), times.keys)
        assertEquals(12L, times[3]!!.updatedAt.epochSecond)
    }
}
