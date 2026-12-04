package dev.zedlink.app

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Which of the loaded entries the transcript lays out (`TranscriptScroll.swift`). The window keeps
 * the list small; older entries appear page by page when the reader asks for them.
 */
object TranscriptWindow {
    const val PAGE = 40

    /**
     * First entry index to lay out for the loaded range `[loadedStart, loadedEnd)`. `floor` is null
     * while the transcript shows only its tail, otherwise the oldest entry the reader has asked for.
     */
    fun start(loadedStart: Int, loadedEnd: Int, floor: Int?): Int {
        val tail = maxOf(loadedStart, loadedEnd - PAGE)
        if (floor == null) return tail
        return minOf(maxOf(floor, loadedStart), tail)
    }
}

/** Scroll geometry of the transcript, separate from Compose so it can be tested. */
data class TranscriptScrollGeometry(
    val offset: Float,
    val contentHeight: Float,
    val viewportHeight: Float,
    val topInset: Float = 0f,
    val bottomInset: Float = 0f,
) {
    /** The offset that shows the end; content shorter than the viewport stays at the top. */
    val endOffset: Float get() = maxOf(0f - topInset, contentHeight + bottomInset - viewportHeight)
    val isAtEnd: Boolean get() = endOffset - offset <= FOLLOW_DISTANCE

    companion object {
        /** How close to the end (dp) still counts as reading the latest message. */
        const val FOLLOW_DISTANCE = 40f

        /**
         * The geometry of a lazy list as seen from its visible items, in dp: the content below the
         * viewport is known only when the last item is on screen.
         */
        fun of(info: LazyListLayoutInfo, density: Float): TranscriptScrollGeometry {
            val viewport = (info.viewportEndOffset - info.viewportStartOffset).toFloat()
            val last = info.visibleItemsInfo.lastOrNull()
            if (info.totalItemsCount == 0 || last == null) return TranscriptScrollGeometry(0f, 0f, viewport / density)
            if (last.index != info.totalItemsCount - 1) {
                // The end is off screen: far enough from it.
                return TranscriptScrollGeometry(0f, (viewport + 1_000_000f) / density, viewport / density)
            }
            val below = (last.offset + last.size + info.afterContentPadding - info.viewportEndOffset).toFloat()
            return TranscriptScrollGeometry(0f, (viewport + maxOf(0f, below)) / density, viewport / density)
        }
    }
}

/**
 * Keeps the transcript at its end while the reader is there. Only the reader's own scrolling
 * changes that: new content, the keyboard or a growing composer never do.
 */
@Stable
class TranscriptScrollController internal constructor(val list: LazyListState, private val scope: CoroutineScope) {
    var follows by mutableStateOf(true)
        private set
    internal var density = 1f
    /** A drag (and the fling after it) is running. */
    internal var readerScrolling = false
    private var expansionHold: Job? = null

    fun isAtEnd(): Boolean = TranscriptScrollGeometry.of(list.layoutInfo, density).isAtEnd

    /** Before jumping to an older message. */
    fun stopFollowing() { expansionHold?.cancel(); follows = false }

    fun jumpToLatest() {
        expansionHold?.cancel()
        follows = true
        scope.launch { pinToEnd() }
    }

    /** The reader opens or closes a part of a message: it grows where it is instead of being pushed away. */
    fun holdForExpansion() {
        if (!follows) return
        follows = false
        expansionHold = scope.launch {
            delay(450)
            if (isAtEnd()) { follows = true; pinToEnd() }
        }
    }

    internal fun readerMoved() { follows = isAtEnd() }

    internal suspend fun pinToEnd() {
        val count = list.layoutInfo.totalItemsCount
        if (count == 0) return
        // The list clamps an offset past the end to the end.
        list.scrollToItem(count - 1, 1_000_000)
        if (list.canScrollForward) list.scrollBy(100_000f)
    }
}

/** The enclosing transcript; a row tells it before the reader expands or collapses it. */
val LocalTranscriptScroll = staticCompositionLocalOf<TranscriptScrollController?> { null }

@Composable
fun rememberTranscriptScroll(list: LazyListState, key: Any?): TranscriptScrollController {
    val scope = rememberCoroutineScope()
    val controller = remember(list, key) { TranscriptScrollController(list, scope) }
    controller.density = LocalDensity.current.density
    LaunchedEffect(controller) {
        launch {
            list.interactionSource.interactions.collect { interaction ->
                if (interaction is DragInteraction.Start) controller.readerScrolling = true
            }
        }
        launch {
            snapshotFlow { Triple(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, list.isScrollInProgress) }
                .collect { (_, _, scrolling) ->
                    if (!controller.readerScrolling) return@collect
                    controller.readerMoved()
                    if (!scrolling) controller.readerScrolling = false
                }
        }
        // New content, a longer last message, the keyboard or the composer: stay at the end.
        snapshotFlow {
            val info = list.layoutInfo
            listOf(info.totalItemsCount, info.viewportSize, info.visibleItemsInfo.lastOrNull()?.index, info.visibleItemsInfo.lastOrNull()?.size)
        }.collect {
            if (controller.follows && !controller.readerScrolling && !controller.isAtEnd()) controller.pinToEnd()
        }
    }
    return controller
}
