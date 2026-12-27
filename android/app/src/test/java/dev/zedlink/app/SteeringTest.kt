package dev.zedlink.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SteeringTest {
    private fun snapshot(supported: Boolean = true, status: String = "Generating", turn: Int? = 42) =
        ThreadSnapshot("thread", "Test", status, turn, "instance", "epoch", 1, emptyList(), 0, 0,
            false, emptyList(), false, false, emptyList(), emptyList(), emptyList(), supportsSteering = supported)

    @Test fun steeringRequiresLiveSupportedCurrentTurnAndNonCommand() {
        val state = AppState(live = true, selectedThreadId = "thread", snapshot = snapshot(),
            capabilities = setOf("thread.send", "thread.send.steer", "thread.cancel"), draft = "New direction")
        fun canSteer(value: AppState, pending: Boolean = false) = SendAvailability.of(value, pending, false).canSteer
        assertTrue(canSteer(state))
        assertFalse(canSteer(state, pending = true))
        assertFalse(canSteer(state.copy(snapshot = snapshot(supported = false))))
        assertFalse(canSteer(state.copy(snapshot = snapshot(status = "Idle", turn = null))))
        assertFalse(canSteer(state.copy(draft = "/help")))
        assertFalse(canSteer(state.copy(capabilities = setOf("thread.send", "thread.cancel"))))
        assertFalse(canSteer(state.copy(selectedThreadId = "other")))
    }

    @Test fun pendingSteeringRetainsTurnAndNeverTreatsUnknownAsDelivered() {
        val saved = """{"id":"r","instance_id":"i","epoch":"e","thread_id":"t","steer_turn_id":42}"""
        assertEquals(42, PendingDelivery.decode(saved, "g", "target")?.steerTurnId)
        val legacy = """{"id":"r","instance_id":"i","epoch":"e","thread_id":"t"}"""
        assertNull(PendingDelivery.decode(legacy, "g", "target")?.steerTurnId)
        assertNull(PendingDelivery.decode(saved.replace("42", "\"bad\""), "g", "target"))
        val known = JSONObject().put("known", true)
        assertEquals(PendingDelivery.Companion.SteerStatus.PENDING, PendingDelivery.steerStatus(JSONObject(known.toString()).put("outcome", "pending")))
        assertEquals(PendingDelivery.Companion.SteerStatus.STEERED, PendingDelivery.steerStatus(JSONObject(known.toString()).put("outcome", "steered")))
        assertEquals(PendingDelivery.Companion.SteerStatus.NOT_SENT, PendingDelivery.steerStatus(JSONObject(known.toString()).put("outcome", "not_sent")))
        assertEquals(PendingDelivery.Companion.SteerStatus.UNKNOWN, PendingDelivery.steerStatus(JSONObject(known.toString()).put("outcome", "unknown")))
        assertEquals(PendingDelivery.Companion.SteerStatus.UNKNOWN, PendingDelivery.steerStatus(JSONObject().put("known", false)))
    }
}
