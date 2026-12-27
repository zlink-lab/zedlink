package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageTextTest {
    private val old = setOf("thread.send", "thread.attachments")
    private val current = old + MessageText.LONG_CAPABILITY + MessageText.ATTACHMENTS_ONLY_CAPABILITY

    @Test fun limitCountsBytesNotCharacters() {
        val cyrillic = "ж".repeat(1600)
        assertFalse(MessageText.fits(cyrillic, old))
        assertTrue(MessageText.fits(cyrillic, current))
        assertFalse(MessageText.fits("ж".repeat(17_000), current))
    }

    @Test fun attachmentsAloneGetTheirNamesOnlyForOlderZed() {
        assertEquals("Вложения: a.jpg, b.pdf", MessageText.text("", listOf("a.jpg", "b.pdf"), old))
        assertEquals("", MessageText.text("", listOf("a.jpg"), current))
        assertEquals("hi", MessageText.text("hi", listOf("a.jpg"), old))
    }

    @Test fun definitiveRefusals() {
        assertNotNull(MessageText.refusal("INVALID_REQUEST"))
        assertNotNull(MessageText.refusal("TURN_EXPIRED"))
        assertNull(MessageText.refusal("BUSY"))
        assertNull(MessageText.refusal(null))
    }
}
