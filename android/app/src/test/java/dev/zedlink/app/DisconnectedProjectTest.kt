package dev.zedlink.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class DisconnectedProjectTest {
    @Test fun collectsOnlyDisconnectedProjectsOfWorkspaceList() {
        val hosts = WorkspaceHost.list(JSONObject("""
            {"hosts": [{"host_id": "ssh-2", "kind": "ssh", "label": "win10", "projects": [
              {"project_id": "dead", "paths": ["/c/prj"], "name": "prj", "open": false, "disconnected": true,
               "reconnect_at": 1796000000, "opening": false, "error": "ssh: timeout"},
              {"project_id": "live", "paths": ["/c/other"], "name": "other", "open": true}
            ]}]}
        """.trimIndent()))
        val items = DisconnectedProject.of("GW", "laptop", "default", hosts)
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("win10", item.hostLabel)
        assertEquals("prj", item.projectName)
        assertEquals(listOf("/c/prj"), item.paths)
        assertEquals(Instant.ofEpochSecond(1_796_000_000), item.reconnectAt)
        assertFalse(item.reconnecting)
        assertEquals("ssh: timeout", item.error)
    }
}
