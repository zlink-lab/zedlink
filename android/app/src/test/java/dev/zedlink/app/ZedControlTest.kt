package dev.zedlink.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZedControlTest {
    @Test fun parsesStatus() {
        val status = ZedControlStatus.parse(JSONObject("""{"control":true,"bridge":"hung","epoch":42,"generating":2,"restarting":false}"""))!!
        assertTrue(status.control)
        assertEquals("hung", status.bridge)
        assertEquals("42", status.epoch)
        assertEquals(2, status.generating)
        assertNull(ZedControlStatus.parse(JSONObject("{}")))
    }

    @Test fun healthFollowsOperationThenConnectionThenBridge() {
        val down = ZedControlStatus(true, "down", null, null, 0, false, null)
        assertEquals(ZedHealth.DOWN, ZedHealth.of(ZedOperation.IDLE, down, live = false))
        assertEquals(ZedHealth.RUNNING, ZedHealth.of(ZedOperation.IDLE, down, live = true))
        assertEquals(ZedHealth.STARTING, ZedHealth.of(ZedOperation.STARTING, down, live = false))
        assertEquals(ZedHealth.RESTARTING, ZedHealth.of(ZedOperation.IDLE, down.copy(restarting = true), live = true))
        assertEquals(ZedHealth.UNKNOWN, ZedHealth.of(ZedOperation.IDLE, null, live = false))
    }

    @Test fun restartPromptCountsRunningAgents() {
        assertEquals("Перезапустить Zed?", ZedRestartPrompt(null).title)
        assertEquals("Сейчас работает 1 агент. Перезапуск прервёт его.", ZedRestartPrompt(1).message)
        assertEquals("Сейчас работают 3 агента.", ZedControlText.runningAgents(3))
        assertEquals("Сейчас работают 12 агентов.", ZedControlText.runningAgents(12))
        assertEquals("Сейчас работает 21 агент.", ZedControlText.runningAgents(21))
        assertTrue(ZedRestartPrompt(2).force)
    }
}
