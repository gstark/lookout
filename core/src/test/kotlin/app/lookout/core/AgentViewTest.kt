package app.lookout.core

import app.lookout.awt.AwtImageOps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AgentViewTest {
    private fun assertRect(expected: NRect, actual: NRect?) {
        assertNotNull(actual)
        assertEquals(expected.x, actual.x, 1e-9, "x")
        assertEquals(expected.y, actual.y, 1e-9, "y")
        assertEquals(expected.w, actual.w, 1e-9, "w")
        assertEquals(expected.h, actual.h, 1e-9, "h")
    }

    @Test fun aZoomShowsTheCenterOfAFrameAtALowerZoom() {
        val v = AgentView(1, zoom = 2.0, roi = null)
        assertRect(NRect(0.25, 0.25, 0.5, 0.5), v.regionIn(1.0))
        assertNull(v.regionIn(2.0), "a frame at the asked zoom already shows the view")
        assertNull(v.regionIn(3.0), "a frame at a higher zoom shows it whole")
    }

    @Test fun anRoiIsInTheFrameAtTheAskedZoomAndKeepsTheFrameAspect() {
        val roi = NRect(0.5, 0.5, 0.5, 0.25)
        assertRect(NRect(0.5, 0.375, 0.5, 0.5), AgentView(1, zoom = null, roi = roi).regionIn(1.0))
        // At 2x the roi is a part of the center half of a 1x frame.
        assertRect(NRect(0.5, 0.4375, 0.25, 0.25), AgentView(1, zoom = 2.0, roi = roi).regionIn(1.0))
    }

    @Test fun aTinyRoiZoomsInAtMostTheLimit() {
        val r = AgentView(1, zoom = null, roi = NRect(0.0, 0.0, 0.01, 0.01)).regionIn(1.0)
        assertRect(NRect(0.0, 0.0, 1.0 / AgentView.MAX_SCALE, 1.0 / AgentView.MAX_SCALE), r)
    }

    @Test fun theViewHoldsAfterTheCallAndALaterViewReplacesIt() = runBlocking {
        var now = 1_000L
        val views = AgentViews { now }
        assertNull(views.during(null, NRect.FULL) { views.current.value }, "a full-frame call shows no view")
        val inside = views.during(2.0, null) { views.current.value }
        assertNotNull(inside)
        assertNull(inside.untilMs, "the view shows while the call runs")
        assertEquals(1_000L + AgentViews.HOLD_MS, views.current.value?.untilMs)
        val later = views.start(3.0, null)!!
        views.end(inside)
        assertEquals(later, views.current.value, "an old call does not end a later view")
        views.clear(inside.id)
        assertEquals(later, views.current.value, "a stale id clears nothing")
        views.clear(later.id)
        assertNull(views.current.value)
    }
}

class AgentViewToolTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = Files.createTempDirectory("lookout-view").toFile()
    private val source = ReplayFrameSource(List(2) { Fixtures.scene(noiseSeed = it + 1) }, fps = 10.0, ops = AwtImageOps)
    private val core = Fixtures.core(source, recordingsDir = dir).also { it.start(scope) }

    @AfterTest fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test fun aLookWithAnRoiShowsItOnThePhone() = runBlocking<Unit> {
        core.capability("look").call(Args(buildJsonObject { put("roi", "0.5,0.5,0.25,0.25"); put("width", 64) }), CallContext("test"))
        val v = assertNotNull(core.agentView.current.value)
        assertEquals(NRect(0.5, 0.5, 0.25, 0.25), v.roi)
        assertNotNull(v.untilMs, "the view holds after the call")
    }
}
