package app.lookout.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * The part of the scene that an agent call looks at: the [zoom] ratio it asked for and the [roi] in the
 * frame at that zoom. The phone preview zooms into it while the call runs and until [untilMs] after it.
 */
data class AgentView(val id: Long, val zoom: Double?, val roi: NRect?, val untilMs: Long? = null) {
    /**
     * The region of a preview frame taken at [frameZoom] that shows this view, with the aspect of the frame,
     * or null when the view is the whole frame. A frame at a lower zoom than [zoom] gets its center part.
     */
    fun regionIn(frameZoom: Double): NRect? {
        val ratio = zoom?.let { it / frameZoom.coerceAtLeast(1e-3) }?.coerceAtLeast(1.0) ?: 1.0
        val side = 1.0 / ratio
        val center = NRect((1.0 - side) / 2, (1.0 - side) / 2, side, side)
        val target = roi?.within(center) ?: center
        // The same fraction on both axes keeps the aspect of the frame. The roi stays inside it.
        val size = max(target.w, target.h).coerceIn(1.0 / MAX_SCALE, 1.0)
        if (size >= 1.0 - NRect.EPS) return null
        val x = (target.x + target.w / 2 - size / 2).coerceIn(0.0, 1.0 - size)
        val y = (target.y + target.h / 2 - size / 2).coerceIn(0.0, 1.0 - size)
        return NRect(x, y, size, size)
    }

    companion object {
        /** The phone preview zooms in at most this much, so a tiny roi still shows some context. */
        const val MAX_SCALE = 8.0
    }
}

/** The view of the agent call that runs now, or of the last one until its hold ends. */
class AgentViews(private val clock: Clock = Clock.SYSTEM) {
    private val ids = AtomicLong(1)
    private val _current = MutableStateFlow<AgentView?>(null)

    /** The view for the phone preview. The preview clears it at [AgentView.untilMs]. */
    val current: StateFlow<AgentView?> = _current.asStateFlow()

    /** Shows the view of a call with [zoom] and [roi], or returns null when the call sees the whole frame. */
    fun start(zoom: Double?, roi: NRect?): AgentView? {
        if (zoom == null && (roi == null || roi.isFull)) return null
        return AgentView(ids.getAndIncrement(), zoom, roi?.takeUnless { it.isFull }).also { _current.value = it }
    }

    /** Keeps [view] for [HOLD_MS] after its call ends, unless a later view replaced it. */
    fun end(view: AgentView) {
        _current.compareAndSet(view, view.copy(untilMs = clock.now() + HOLD_MS))
    }

    /** Clears the view. With [id], it clears it only if that view still shows. */
    fun clear(id: Long? = null) {
        val v = _current.value ?: return
        if (id == null || v.id == id) _current.compareAndSet(v, null)
    }

    /** Shows the view of a call with [zoom] and [roi] while [block] runs. */
    suspend fun <T> during(zoom: Double?, roi: NRect?, block: suspend () -> T): T {
        val view = start(zoom, roi)
        try {
            return block()
        } finally {
            view?.let { end(it) }
        }
    }

    companion object {
        const val HOLD_MS = 4_000L
    }
}
