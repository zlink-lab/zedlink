package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Port of `EntryTimeTests.swift`. */
class EntryTimeTest {
    @Test fun parsesGatewayTimes() {
        val rows = JSONArray().put(JSONObject().put("index", 7).put("at", 1_800_000_000).put("updated_at", 1_800_000_060))
            .put(JSONObject().put("index", 8))
        val times = NativeEntryTime.page(rows)
        assertEquals(listOf(7), times.keys.sorted())
        assertEquals(Instant.ofEpochSecond(1_800_000_060), times[7]?.updatedAt)
        assertTrue(NativeEntryTime.page(null).isEmpty())
    }

    @Test fun userMessagesShowWhenWrittenAnswersWhenLastExtended() {
        val time = NativeEntryTime(Instant.ofEpochSecond(1_800_000_000), Instant.ofEpochSecond(1_800_000_600))
        assertEquals(time.at, MessageTime.shown(time, EntryKind.USER))
        assertEquals(time.updatedAt, MessageTime.shown(time, EntryKind.ASSISTANT))
    }
}
