package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeEntryTest {
    @Test fun gatewayIdentityIsIndependentOfRouteAddress() {
        val oldRoute = ConnectionProfile("Zed", "https://old.example", "gateway-1")
        val newRoute = ConnectionProfile("Zed", "https://new.example", "gateway-1")
        assertEquals(oldRoute.gatewayId, newRoute.gatewayId)
        assertTrue(oldRoute.endpoint != newRoute.endpoint)
    }

    @Test fun separatesReasoningFromAssistantAnswer() {
        val entry = NativeEntry.parse("## Assistant\n\n<thinking>\nInspecting\n</thinking>\n\nReady.")
        assertEquals(EntryKind.ASSISTANT, entry.kind)
        assertEquals(listOf("Inspecting"), entry.reasoning)
        assertEquals("Ready.", entry.body)
    }

    @Test fun keepsUnfinishedReasoningVisibleWithoutFakeBody() {
        val entry = NativeEntry.parse("## Assistant\n\n<thinking>\nStill working")
        assertEquals(listOf("Still working"), entry.reasoning)
        assertTrue(entry.body.isEmpty())
    }

    @Test fun readsToolMetadata() {
        val entry = NativeEntry.parse("**Tool Call: Run tests**\nStatus: InProgress\n\nTerminal:\n```\ncargo test\n```")
        assertEquals(EntryKind.TOOL, entry.kind)
        assertEquals("Run tests", entry.toolName)
        assertEquals("InProgress", entry.toolStatus)
    }

    private fun tool(name: String, status: String) = "**Tool Call: $name**\nStatus: $status\n\nOutput"

    @Test fun consecutiveToolCallsFormOneRun() {
        val entries = listOf(
            "## User\n\nHi",
            tool("powershell.exe", "Completed"), tool("Guardian Review", "Failed"), tool("powershell.exe", "Completed"),
            "## Assistant\n\n<thinking>\nplan\n</thinking>\n\nDone",
            tool("Search", "Completed"),
        )
        // The entries are the loaded page 10..15, so entry indices are offset by the page start.
        val run = NativeToolRun.containing(12, entries, 10)
        assertEquals(NativeToolRun(11, 3), run)
        assertEquals(run, NativeToolRun.containing(11, entries, 10))
        assertEquals(run, NativeToolRun.containing(13, entries, 10))
        assertNull(NativeToolRun.containing(10, entries, 10))
        assertNull(NativeToolRun.containing(14, entries, 10))
        assertEquals(NativeToolRun(15, 1), NativeToolRun.containing(15, entries, 10))
        assertNull(NativeToolRun.containing(16, entries, 10))
        assertEquals(11..13, run?.indices)
    }

    @Test fun runTitleFollowsUnfinishedCalls() {
        val done = listOf(tool("A", "Completed"), tool("B", "Failed"), tool("C", "Canceled"))
        val busy = listOf(tool("A", "Completed"), tool("B", "In Progress"))
        val waiting = listOf(tool("A", "Waiting for confirmation"))
        assertFalse(NativeToolRun(0, 3).running(done, 0))
        assertEquals("Выполнено · 3", NativeToolRun(0, 3).title(false))
        assertTrue(NativeToolRun(0, 2).running(busy, 0))
        assertEquals("Выполняется · 2", NativeToolRun(0, 2).title(true))
        assertTrue(NativeToolRun(0, 1).running(waiting, 0))
        // A status that is missing is not a reason to spin forever.
        assertFalse(NativeToolRun.isRunning("**Tool Call: A**\n\nOutput"))
    }

    @Test fun onlyToolCallsCountAsTools() {
        assertTrue(NativeToolRun.isTool("**Tool Call: Read**\nStatus: Completed"))
        assertTrue(NativeToolRun.isTool("\n**Tool Call: Read**\nStatus: Completed"))
        assertTrue(NativeToolRun.isTool("<thinking>\nhm\n</thinking>\n**Tool Call: Read**\nStatus: Completed"))
        assertFalse(NativeToolRun.isTool("## Assistant\n\n**Tool Call: quoted in an answer**"))
        assertFalse(NativeToolRun.isTool("## User\n\nHi"))
        assertFalse(NativeToolRun.isTool("## Plan\n\n- step"))
        assertFalse(NativeToolRun.isTool("Plain text"))
    }
}
