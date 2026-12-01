package com.example.einkdemo

import com.example.einkdemo.domain.engine.LassoSelector
import com.example.einkdemo.domain.engine.StrokeBuilder
import com.example.einkdemo.domain.engine.StrokeHitTester
import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.StrokeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrokeGeometryTest {

    @Test
    fun eraserHitsOnlyNearbyStroke() {
        val strokes = listOf(hLine("top", 100f), hLine("bottom", 400f))
        val hits = StrokeHitTester.strokesHit(strokes, 200f, 105f, 200f, 105f, radius = 8f)
        assertEquals(listOf("top"), hits)
    }

    @Test
    fun fastEraserSwipeDoesNotSkipThinStroke() {
        // Eraser jumps from above to below a thin line in one event.
        val strokes = listOf(hLine("line", 200f))
        val hits = StrokeHitTester.strokesHit(strokes, 200f, 100f, 200f, 300f, radius = 4f)
        assertEquals(listOf("line"), hits)
    }

    @Test
    fun excludedStrokesAreSkipped() {
        val strokes = listOf(hLine("a", 100f))
        assertTrue(StrokeHitTester.strokesHit(strokes, 200f, 100f, 200f, 100f, 8f, exclude = setOf("a")).isEmpty())
    }

    @Test
    fun lassoSelectsEnclosedStrokes() {
        val strokes = listOf(hLine("inside", 150f, 120f, 180f), hLine("outside", 500f))
        val px = floatArrayOf(100f, 200f, 200f, 100f)
        val py = floatArrayOf(100f, 100f, 200f, 200f)
        assertEquals(setOf("inside"), LassoSelector.select(strokes, px, py, 4))
    }

    @Test
    fun pointInPolygon() {
        val px = floatArrayOf(0f, 10f, 10f, 0f)
        val py = floatArrayOf(0f, 0f, 10f, 10f)
        assertTrue(LassoSelector.contains(px, py, 4, 5f, 5f))
        assertFalse(LassoSelector.contains(px, py, 4, 15f, 5f))
    }

    @Test
    fun builderCoalescesTinyMovesButKeepsFinalPoint() {
        val b = StrokeBuilder(BrushType.PEN, StrokeStyle.COLOR_PEN, 3f, true, startUptimeMs = 1000, createdAtEpochMs = 0)
        assertTrue(b.add(10f, 10f, 0.5f, 0f, 0f, 1000))
        assertFalse(b.add(10.1f, 10.1f, 0.5f, 0f, 0f, 1004)) // below min distance
        assertTrue(b.finish())                               // trailing sample flushed
        val s = b.build("id")
        assertEquals(2, s.pointCount)
        assertEquals(10.1f, s.x(1), 0f)
        assertEquals(4, s.points.timeOffsetMs[1])
    }

    @Test
    fun pressureAffectsWidthOnlyWhenEnabled() {
        assertEquals(10f, StrokeStyle.width(BrushType.PEN, 10f, usesPressure = false, pressure = 0.1f), 0f)
        assertTrue(StrokeStyle.width(BrushType.PEN, 10f, usesPressure = true, pressure = 0.1f) < 10f)
        assertEquals(10f, StrokeStyle.width(BrushType.PEN, 10f, usesPressure = true, pressure = 1f), 1e-4f)
        assertEquals(10f, StrokeStyle.width(BrushType.HIGHLIGHTER, 10f, usesPressure = true, pressure = 0.1f), 0f)
    }
}
