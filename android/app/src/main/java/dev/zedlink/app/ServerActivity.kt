package dev.zedlink.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * What the app is waiting on the server for. Every user-visible request announces itself here, and a
 * small banner above all screens says so, so a pause never looks like a hang. Background polling
 * does not announce itself. All calls happen on the main thread.
 */
object ServerActivity {
    data class Operation(val label: String, val startedMillis: Long)
    data class Banner(val label: String, val slow: Boolean)

    /** Ends its operation; call `end()` in a `finally` block. */
    class Ticket internal constructor(private val id: String?) {
        fun end() { id?.let(::finish) }
    }

    /** Requests faster than this show nothing. */
    const val SHOW_AFTER_MILLIS = 250L
    const val SLOW_AFTER_MILLIS = 6_000L
    /** A shown banner stays at least this long, so it does not flicker. */
    const val MINIMUM_SHOWN_MILLIS = 500L

    var banner by mutableStateOf<Banner?>(null)
        private set
    private val operations = mutableMapOf<String, Operation>()
    private var shownSince: Long? = null
    private var timer: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** A null label announces nothing (the same code path used by a background refresh). */
    fun begin(label: String?): Ticket {
        if (label == null) return Ticket(null)
        val id = UUID.randomUUID().toString()
        operations[id] = Operation(label, System.currentTimeMillis())
        update()
        return Ticket(id)
    }

    /** Runs `block` with a banner label. */
    suspend fun <T> around(label: String?, block: suspend () -> T): T {
        val ticket = begin(label)
        try { return block() } finally { ticket.end() }
    }

    private fun finish(id: String) {
        operations.remove(id)
        update()
    }

    /** The newest operation old enough to be worth showing. */
    fun banner(operations: Collection<Operation>, now: Long): Banner? {
        val visible = operations.filter { now - it.startedMillis >= SHOW_AFTER_MILLIS }
        val newest = visible.maxByOrNull { it.startedMillis } ?: return null
        return Banner(newest.label, visible.any { now - it.startedMillis >= SLOW_AFTER_MILLIS })
    }

    private fun update() {
        val now = System.currentTimeMillis()
        val next = banner(operations.values, now)
        if (next == null && banner != null) {
            val shown = shownSince ?: now
            if (operations.isEmpty() && now - shown < MINIMUM_SHOWN_MILLIS) {
                scheduleTick(MINIMUM_SHOWN_MILLIS - (now - shown)); return
            }
        }
        if (next != null && banner == null) shownSince = now
        if (next == null) shownSince = null
        banner = next
        if (operations.isNotEmpty()) scheduleTick(SHOW_AFTER_MILLIS)
    }

    private fun scheduleTick(after: Long) {
        if (timer?.isActive == true) return
        timer = scope.launch {
            delay(after.coerceAtLeast(50))
            timer = null
            if (isActive) update()
        }
    }
}
