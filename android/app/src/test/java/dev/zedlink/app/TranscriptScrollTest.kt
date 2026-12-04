package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of `TranscriptScrollTests.swift` (the autopilot strip case belongs to the input stream). */
class TranscriptScrollTest {
    @Test fun windowShowsTheTail() {
        assertEquals(0, TranscriptWindow.start(0, 10, null))
        assertEquals(300 - TranscriptWindow.PAGE, TranscriptWindow.start(100, 300, null))
        assertEquals(5, TranscriptWindow.start(5, 5, null))
    }

    @Test fun readerWindowStaysWhileMessagesArrive() {
        assertEquals(150, TranscriptWindow.start(100, 300, 150))
        assertEquals(150, TranscriptWindow.start(100, 400, 150))
        // Asked for more than is loaded: show what there is until the page arrives.
        assertEquals(100, TranscriptWindow.start(100, 300, 60))
        assertEquals(60, TranscriptWindow.start(60, 300, 60))
        // A shorter transcript (after a rewind) still shows its tail.
        assertEquals(50 - TranscriptWindow.PAGE, TranscriptWindow.start(0, 50, 45))
    }

    @Test fun endOfTranscript() {
        var geometry = TranscriptScrollGeometry(offset = 0f, contentHeight = 200f, viewportHeight = 600f)
        assertEquals(0f, geometry.endOffset)
        assertTrue(geometry.isAtEnd)
        geometry = geometry.copy(contentHeight = 2_000f)
        assertEquals(1_400f, geometry.endOffset)
        assertFalse(geometry.isAtEnd)
        geometry = geometry.copy(offset = 1_400f - TranscriptScrollGeometry.FOLLOW_DISTANCE)
        assertTrue(geometry.isAtEnd)
        geometry = geometry.copy(offset = geometry.offset - 1)
        assertFalse(geometry.isAtEnd)
        geometry = geometry.copy(bottomInset = 300f)
        assertEquals(1_700f, geometry.endOffset)
    }
}
