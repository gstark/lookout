package app.lookout.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/** A pending orientation change detected from the gravity sensor, shown as a prompt on the phone. */
data class OrientationSuggestion(
    val target: FrameOrientation,
    /** Milliseconds until auto-switch, or null when auto-switch is off. */
    val autoInMs: Long?,
)

/**
 * Watches raw device-axis gravity readings (x right, y toward top earpiece, z out of screen) to tell
 * when the phone is purposely rotated into a different orientation.
 *
 * Brief tilts and nearly flat phones (looking straight down or up) are ignored. Holding steadily in a
 * different orientation for [PROMPT_HOLD_MS] surfaces [suggestion]; holding for [AUTO_HOLD_MS] triggers
 * an automatic switch when `auto` is true and nothing blocks rotation (such as a recording or prompt).
 */
class OrientationWatcher(private val clock: Clock = Clock.SYSTEM) {
    private val lock = Any()
    private val _suggestion = MutableStateFlow<OrientationSuggestion?>(null)
    val suggestion: StateFlow<OrientationSuggestion?> = _suggestion.asStateFlow()

    private var candidate: FrameOrientation? = null
    private var candidateSinceMs = 0L
    private var dismissed: FrameOrientation? = null
    private var lastGravity: Triple<Double, Double, Double>? = null

    /**
     * Feeds a raw device gravity vector. Returns a [FrameOrientation] to switch to automatically when
     * `auto` is true and the phone has rested steadily in that orientation for [AUTO_HOLD_MS].
     */
    fun update(
        gx: Double,
        gy: Double,
        gz: Double,
        current: FrameOrientation,
        auto: Boolean,
        blocked: Boolean,
    ): FrameOrientation? = synchronized(lock) {
        lastGravity = Triple(gx, gy, gz)
        val detected = detect(gx, gy, gz)
        if (detected == null || detected == current) {
            candidate = null
            if (detected == current) dismissed = null
            _suggestion.value = null
            return null
        }
        if (detected == dismissed || blocked) {
            candidate = null
            _suggestion.value = null
            return null
        }
        val now = clock.now()
        if (detected != candidate) {
            candidate = detected
            candidateSinceMs = now
        }
        val heldMs = now - candidateSinceMs
        if (auto && heldMs >= AUTO_HOLD_MS) {
            candidate = null
            _suggestion.value = null
            return detected
        }
        _suggestion.value = if (heldMs >= PROMPT_HOLD_MS) {
            OrientationSuggestion(detected, if (auto) max(0L, AUTO_HOLD_MS - heldMs) else null)
        } else null
        null
    }

    /** Dismisses the current suggestion and suppresses auto-switch until the phone returns to its current orientation. */
    fun dismiss() = synchronized(lock) {
        dismissed = candidate ?: _suggestion.value?.target
        candidate = null
        _suggestion.value = null
    }

    /**
     * Called after an explicit orientation change (from the UI or an agent). Suppresses whatever physical
     * orientation gravity currently reads if it differs from [chosen], so auto-rotate does not immediately
     * fight an explicit choice.
     */
    fun onExplicitOrientation(chosen: FrameOrientation) = synchronized(lock) {
        candidate = null
        _suggestion.value = null
        val detected = lastGravity?.let { (x, y, z) -> detect(x, y, z) }
        dismissed = if (detected != null && detected != chosen) detected else null
    }

    /** Picks [FrameOrientation.REVERSE_LANDSCAPE] when gravity leans right-side-up, else [FrameOrientation.LANDSCAPE]. */
    fun preferredLandscape(): FrameOrientation = synchronized(lock) {
        val (gx, gy, gz) = lastGravity ?: return FrameOrientation.LANDSCAPE
        val g = sqrt(gx * gx + gy * gy + gz * gz)
        if (g >= 0.1 && gx < -0.2 * g) FrameOrientation.REVERSE_LANDSCAPE else FrameOrientation.LANDSCAPE
    }

    companion object {
        /** Steady hold time before showing a rotate prompt on the phone. */
        const val PROMPT_HOLD_MS = 1_500L

        /** Steady hold time before auto-switching when auto-orientation is enabled. */
        const val AUTO_HOLD_MS = 3_500L

        /** Minimum fraction of gravity in the screen plane; below this (~27° from flat) orientation is ambiguous. */
        const val MIN_IN_PLANE = 0.45

        /** Maximum angle from an upright axis (portrait, landscape, reverse landscape) to count as aligned. */
        const val AXIS_TOL_DEG = 25.0

        /**
         * Classifies a device-axis gravity reading (up vector: x right, y toward top, z out of screen) into
         * a [FrameOrientation], or null when the phone is nearly flat, diagonal, or upside-down portrait.
         */
        fun detect(gx: Double, gy: Double, gz: Double): FrameOrientation? {
            val g = sqrt(gx * gx + gy * gy + gz * gz)
            if (!g.isFinite() || g < 0.1) return null
            val inPlane = hypot(gx, gy)
            if (inPlane / g < MIN_IN_PLANE) return null
            val deg = Math.toDegrees(atan2(gx, gy))
            return when {
                abs(deg) <= AXIS_TOL_DEG -> FrameOrientation.PORTRAIT
                deg in (90.0 - AXIS_TOL_DEG)..(90.0 + AXIS_TOL_DEG) -> FrameOrientation.LANDSCAPE
                deg in (-90.0 - AXIS_TOL_DEG)..(-90.0 + AXIS_TOL_DEG) -> FrameOrientation.REVERSE_LANDSCAPE
                else -> null
            }
        }
    }
}
