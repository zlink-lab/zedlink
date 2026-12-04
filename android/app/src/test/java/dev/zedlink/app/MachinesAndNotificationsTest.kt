package dev.zedlink.app

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MachinesAndNotificationsTest {
    @Test fun machineRowShowsTheNearlyFullDisk() {
        val row = JSONObject("""
            {"host_id": "ssh:dev@gpu", "kind": "ssh", "label": "gpu", "sampled_at": 1000,
             "cpu_percent": 12.5, "load1": 0.5, "cpus": 8,
             "mem_used": 4, "mem_total": 16, "swap_used": 0, "swap_total": 0,
             "disks": [{"mount": "/", "total": 100, "used": 20, "available": 80},
                       {"mount": "/data", "total": 100, "used": 95, "available": 5}]}
        """)
        val machine = Machine.parse(row, gatewayId = "G", connectionName = "Laptop")!!
        assertEquals(25.0, machine.memPercent!!, 1e-9)
        assertNull(machine.swapPercent)
        assertEquals("/data", machine.mainDisk?.mount)
        assertTrue(machine.isStale(now = Instant.ofEpochSecond(2000)))
        assertFalse(machine.isStale(now = Instant.ofEpochSecond(1060)))
        assertNull(machine.errorLabel)
    }

    @Test fun chartLineBreaksWhereSamplesPause() {
        val history = MachineHistory.parse(JSONObject("""
            {"bucket_seconds": 60, "points": [
                {"at": 60, "cpu": 1}, {"at": 120, "cpu": 2}, {"at": 1200, "cpu": 3}, {"at": 1260}]}
        """))
        val values = MachineChartValue.series(history.points, history.bucket) { it.cpu }
        assertEquals(listOf(0, 0, 1), values.map { it.segment })
    }

    @Test fun bytesUseBinaryUnits() {
        assertEquals("512 Б", MachineFormat.bytes(512.0))
        assertEquals("3,5 ГБ", MachineFormat.bytes(3.5 * 1_073_741_824))
        assertEquals("120 ГБ", MachineFormat.bytes(120.0 * 1_073_741_824))
    }

    @Test fun feedItemWithAndWithoutThread() {
        val threadless = FeedItem.parse(JSONObject("""
            {"id": 1, "at": 100, "event": "zed_update", "title": "Zed обновлён", "body": "Установлен.", "thread_id": null}
        """), gatewayId = "g")!!
        assertNull(threadless.threadId)
        val reply = FeedItem.parse(JSONObject("""
            {"id": 2, "at": 200, "event": "done", "title": "T", "body": "Готово", "thread_id": "t1", "entry_index": 7}
        """), gatewayId = "g")!!
        assertEquals(7, reply.entryIndex)
        val alert = FeedItem.fromAlert(mapOf("gateway" to "g", "type" to "zed_update", "created" to "100",
            "alert_title" to "Zed обновлён", "alert_body" to "Установлен."))!!
        assertEquals("Установлен.", alert.body)
        assertEquals(Instant.ofEpochSecond(100), alert.at)
        assertEquals("zed_update", alert.event)
        assertNull(FeedItem.fromAlert(mapOf("gateway" to "g")))
    }

    @Test fun approvalFocusAsksForReview() {
        assertTrue(ThreadFocus("t", entryIndex = null, event = "approval").review)
        assertFalse(ThreadFocus("t", entryIndex = 3, event = "done").review)
    }

    @Test fun notificationReadState() {
        fun item(number: Int, event: String, thread: String?): FeedItem {
            val row = JSONObject().put("id", number).put("at", 100 + number).put("event", event).put("body", "b")
            if (thread != null) row.put("thread_id", thread)
            return FeedItem.parse(row, gatewayId = "g")!!
        }
        val done = item(1, "done", thread = "t")
        val autopilot = item(2, "autopilot", thread = "t")
        val update = item(3, "zed_update", thread = null)
        var state = FeedReadState()
        assertTrue(state.isUnread(done, threadUnread = 1))
        // The thread was read elsewhere; autopilot reports are not counted per thread.
        assertFalse(state.isUnread(done, threadUnread = 0))
        assertTrue(state.isUnread(autopilot, threadUnread = 0))
        state = state.markOpened(listOf(update))
        assertFalse(state.isUnread(update, threadUnread = null))
        state = state.markAll(through = autopilot.at)
        assertFalse(state.isUnread(autopilot, threadUnread = 0))
        assertTrue(state.isUnread(update, threadUnread = null))
        assertTrue(FeedFilter.SYSTEM.matches(update, unread = false))
        assertFalse(FeedFilter.NEW.matches(update, unread = false))
    }

    @Test fun readStateSurvivesJsonAndKeepsTheNewestOpened() {
        val state = FeedReadState(through = Instant.ofEpochSecond(100, 500), opened = listOf("a", "b"))
        assertEquals(state, FeedReadState.fromJson(state.toJson()))
        assertEquals(FeedReadState(), FeedReadState.fromJson(FeedReadState().toJson()))
        assertEquals(FeedReadState(), FeedReadState.fromJson("not json"))
        assertEquals(FeedReadState(), FeedReadState.fromJson(null))

        val items = (1..502).map {
            FeedItem.parse(JSONObject().put("id", it).put("at", 1000 + it), gatewayId = "g")!!
        }
        val opened = FeedReadState().markOpened(items).opened
        assertEquals(500, opened.size)
        assertEquals(items[2].id, opened.first())
        assertEquals(items.last().id, opened.last())
    }
}
