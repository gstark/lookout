package app.lookout.core

import app.lookout.awt.AwtImageOps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrientationTest {
    @Test fun detectsPortraitLandscapeReverseLandscapeAndIgnoresFlatOrDiagonal() {
        assertEquals(FrameOrientation.PORTRAIT, OrientationWatcher.detect(0.0, 9.8, 0.0))
        assertEquals(FrameOrientation.LANDSCAPE, OrientationWatcher.detect(9.8, 0.0, 0.0))
        assertEquals(FrameOrientation.REVERSE_LANDSCAPE, OrientationWatcher.detect(-9.8, 0.0, 0.0))
        // Angled 45 deg down at a desk while sideways still detects landscape clearly.
        assertEquals(FrameOrientation.LANDSCAPE, OrientationWatcher.detect(6.9, 0.0, 6.9))
        assertEquals(FrameOrientation.REVERSE_LANDSCAPE, OrientationWatcher.detect(-6.9, 0.0, 6.9))
        // Nearly flat (looking straight down) is ambiguous -> null.
        assertNull(OrientationWatcher.detect(0.0, 0.0, 9.8))
        assertNull(OrientationWatcher.detect(1.0, 0.0, 9.7))
        // Diagonal (45 deg roll) and upside-down portrait -> null.
        assertNull(OrientationWatcher.detect(7.0, 7.0, 0.0))
        assertNull(OrientationWatcher.detect(0.0, -9.8, 0.0))
    }

    @Test fun watcherPromptsThenAutoSwitchesAndRespectsDismissAndBlock() {
        var now = 1_000L
        val w = OrientationWatcher(Clock { now })

        // Brief tilt under PROMPT_HOLD_MS does nothing.
        assertNull(w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false))
        assertNull(w.suggestion.value)
        now += 1_000L
        assertNull(w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false))
        assertNull(w.suggestion.value)

        // At PROMPT_HOLD_MS a suggestion with countdown appears.
        now += 600L
        assertNull(w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false))
        val s = w.suggestion.value
        assertNotNull(s)
        assertEquals(FrameOrientation.LANDSCAPE, s.target)
        assertEquals(OrientationWatcher.AUTO_HOLD_MS - 1_600L, s.autoInMs)

        // Turning back to portrait clears the suggestion and resets the timer.
        now += 200L
        assertNull(w.update(0.0, 9.8, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false))
        assertNull(w.suggestion.value)

        // Holding steadily in reverse_landscape for AUTO_HOLD_MS triggers an auto-switch.
        now += 100L
        assertNull(w.update(-9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false))
        now += OrientationWatcher.AUTO_HOLD_MS
        assertEquals(
            FrameOrientation.REVERSE_LANDSCAPE,
            w.update(-9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false),
        )
        assertNull(w.suggestion.value)

        // Dismissing suppresses prompt and auto-switch until the phone returns to current orientation.
        now += 100L
        w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false)
        now += OrientationWatcher.PROMPT_HOLD_MS
        w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false)
        assertNotNull(w.suggestion.value)
        w.dismiss()
        assertNull(w.suggestion.value)
        now += 10_000L
        assertNull(w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false))
        assertNull(w.suggestion.value)
        // Return to portrait clears dismiss.
        w.update(0.0, 9.8, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false)
        now += 100L
        w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false)
        now += OrientationWatcher.PROMPT_HOLD_MS
        w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false)
        assertEquals(FrameOrientation.LANDSCAPE, w.suggestion.value?.target)

        // With auto=false, suggests without countdown and never auto-switches.
        now += 10_000L
        assertNull(w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = false, blocked = false))
        assertEquals(OrientationSuggestion(FrameOrientation.LANDSCAPE, null), w.suggestion.value)

        // Blocked (e.g. recording) suppresses suggestions and auto-switch.
        now += 10_000L
        assertNull(w.update(9.8, 0.0, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = true))
        assertNull(w.suggestion.value)
    }

    @Test fun explicitChoiceIsNotUndoneByCurrentGravity() {
        var now = 1_000L
        val w = OrientationWatcher(Clock { now })
        // Phone is physically upright in portrait.
        w.update(0.0, 9.8, 0.0, FrameOrientation.PORTRAIT, auto = true, blocked = false)
        // User or agent explicitly picks landscape.
        w.onExplicitOrientation(FrameOrientation.LANDSCAPE)
        // Staying physically upright in portrait must not auto-rotate back to portrait.
        now += 10_000L
        assertNull(w.update(0.0, 9.8, 0.0, FrameOrientation.LANDSCAPE, auto = true, blocked = false))
        assertNull(w.suggestion.value)
    }

    @Test fun coreGravityAutoRotateToggleAndCameraToolWork() = runBlocking<Unit> {
        var now = 5_000L
        val source = PushSource()
        val core = Fixtures.core(source, clock = Clock { now })
        val ctx = CallContext("test")
        fun args(vararg pairs: Pair<String, Any>) = Args(buildJsonObject {
            pairs.forEach { (k, v) -> put(k, v.toString()) }
        })

        // Store a scale so we can verify orientation changes clear it.
        core.scale.set(ScaleCalibration(100.0, 75.0, NPoint(0.2, 0.5), NPoint(0.6, 0.5), 40.0, "back", 1.0, setAt = now))
        assertNotNull(core.scale.get())

        // Camera tool switches to landscape and reverse_landscape, updates source and describe, and clears scale.
        val res = core.capability("camera").call(args("orientation" to "landscape"), ctx).json
        assertEquals("landscape", res["orientation"]!!.jsonPrimitive.content)
        assertEquals(FrameOrientation.LANDSCAPE, source.lastOrientation)
        assertNull(core.scale.get(), "changing orientation clears stored scale")
        assertEquals("landscape", core.capability("describe").call(Args.EMPTY, ctx).json["orientation"]!!.jsonPrimitive.content)

        val rev = core.capability("camera").call(args("orientation" to "reverse_landscape"), ctx).json
        assertEquals("reverse_landscape", rev["orientation"]!!.jsonPrimitive.content)
        assertEquals(FrameOrientation.REVERSE_LANDSCAPE, source.lastOrientation)

        val bad = assertFailsWith<LookoutError> { core.capability("camera").call(args("orientation" to "upside_down"), ctx) }
        assertEquals("invalid_param", bad.code)

        // Toggle back to portrait, then toggle to landscape while leaning right-side-up -> picks reverse_landscape.
        core.toggleLandscape()
        assertEquals(FrameOrientation.PORTRAIT, source.lastOrientation)
        core.onGravity(-9.8, 0.0, 0.0)
        core.toggleLandscape()
        assertEquals(FrameOrientation.REVERSE_LANDSCAPE, source.lastOrientation)

        // Holding phone upright in portrait for AUTO_HOLD_MS auto-switches back to portrait.
        core.onGravity(0.0, 9.8, 0.0)
        now += OrientationWatcher.AUTO_HOLD_MS
        core.onGravity(0.0, 9.8, 0.0)
        assertEquals(FrameOrientation.PORTRAIT, source.lastOrientation)
        assertTrue(core.events.since(0, setOf("orientation")).isNotEmpty())
    }

    @Test fun orientationCannotChangeDuringRecording() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dir = Files.createTempDirectory("lookout-orient-rec").toFile()
        val src = ReplayFrameSource(listOf(Fixtures.scene()), fps = 5.0, ops = AwtImageOps)
        val core = Fixtures.core(src, recordingsDir = dir).also {
            it.updateSettings { s -> s.copy(powerMode = PowerMode.WARM) }
            it.start(scope)
        }
        val ctx = CallContext("test")
        try {
            core.capability("record").call(Args(buildJsonObject { put("action", "start"); put("duration_ms", 10_000) }), ctx)
            val err = assertFailsWith<LookoutError> {
                core.capability("camera").call(Args(buildJsonObject { put("orientation", "landscape") }), ctx)
            }
            assertEquals("recording_active", err.code)
            core.capability("record").call(Args(buildJsonObject { put("action", "stop") }), ctx)
            core.capability("wait_for").call(Args(buildJsonObject { put("condition", "recording_done"); put("sheet", false); put("timeout_ms", 10_000) }), ctx)
        } finally {
            scope.cancel()
            src.close()
            dir.deleteRecursively()
        }
    }
}
