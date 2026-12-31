package dev.zedlink.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThreadImportTest {
    @Test fun onlyAgentsWithNewThreadsAreCheckedUnlessUnchecked() {
        val scan = ImportScan.decode(JSONObject("""
            {"state": "loading", "scan_id": "scan-2", "closed_hosts": [{"host_id": "ssh:a@b", "label": "b"}],
             "other_channels": ["Zed Preview"], "hosts": [{"host_id": "local", "label": "This computer", "agents": [
               {"agent_id": "claude-acp", "name": "Claude", "status": "ready", "importable": 3, "total": 5},
               {"agent_id": "codex", "name": "Codex", "status": "ready", "importable": 0, "total": 2},
               {"agent_id": "gemini", "name": "Gemini", "status": "loading", "importable": 0, "total": 0},
               {"agent_id": "pi", "name": "Pi", "status": "error", "importable": 0, "total": 0, "error": "not signed in"}
             ]}]}
        """.trimIndent()))!!
        assertTrue(scan.loading)
        assertEquals(listOf("b"), scan.closedHosts)
        assertEquals(listOf("Zed Preview"), scan.otherChannels)
        val agents = scan.hosts.single().agents
        assertEquals(listOf("claude-acp"), scan.selected(emptySet()).map { it.agentId })
        assertEquals(emptyList<String>(), scan.selected(setOf(agents[0].key)).map { it.agentId })
        assertEquals("новых: 3 из 5", agents[0].caption)
        assertEquals("всё уже импортировано · 2", agents[1].caption)
        assertEquals("not signed in", agents[3].caption)
    }

    @Test fun historyRowWithoutTitleGetsAPlaceholder() {
        val thread = HistoryThread.decode(JSONObject("""
            {"thread_id": "s-1", "title": null, "agent_name": "Claude", "host_id": "local", "host_label": "This computer",
             "paths": ["/prj/app"], "updated_at": "2026-12-30T10:00:00+00:00", "archived": true, "folder_missing": true}
        """.trimIndent()))!!
        assertEquals("Без названия", thread.title)
        assertEquals(listOf("/prj/app"), thread.paths)
        assertTrue(thread.archived)
        assertTrue(thread.folderMissing)
        assertNull(HistoryThread.decode(JSONObject("{}")))
    }
}
