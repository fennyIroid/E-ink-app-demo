package com.example.einkdemo

import com.example.einkdemo.input.StrokePredictor
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.hypot

class StrokePredictorTest {

    private val outX = FloatArray(8)
    private val outY = FloatArray(8)

    @Test
    fun straightLineIsExtrapolatedByHorizon() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        // 1 px/ms along x, 0.5 px/ms along y, samples every 2 ms.
        for (i in 0..10) p.add(100f + i * 2f, 50f + i * 1f, 1000L + i * 2)
        val n = p.predict(horizonMs = 30, outX, outY, points = 3)
        assertEquals(3, n)
        assertEquals(120f + 30f, outX[2], 0.01f)
        assertEquals(60f + 15f, outY[2], 0.01f)
        assertEquals(120f + 10f, outX[0], 0.01f)
    }

    @Test
    fun restingPenPredictsNothing() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        for (i in 0..10) p.add(100f, 100f, 1000L + i * 2)
        assertEquals(0, p.predict(30, outX, outY))
    }

    @Test
    fun tooFewSamplesPredictsNothing() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        p.add(0f, 0f, 0)
        p.add(10f, 0f, 2)
        assertEquals(0, p.predict(30, outX, outY))
    }

    @Test
    fun fastFlickIsCappedAtMaxDistance() {
        val p = StrokePredictor(maxDistancePx = 40f)
        for (i in 0..10) p.add(i * 20f, 0f, i * 2L) // 10 px/ms
        val n = p.predict(30, outX, outY, points = 2)
        assertEquals(2, n)
        assertEquals(40f, hypot(outX[1] - 200f, outY[1]), 0.01f)
    }

    @Test
    fun oldSamplesOutsideWindowAreIgnored() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        // Moving fast long ago, then slow (0.5 px/ms) in the recent window.
        for (i in 0..5) p.add(i * 50f, 0f, i * 2L)
        for (i in 0..10) p.add(1000f + i * 1f, 0f, 1000L + i * 2)
        val n = p.predict(20, outX, outY, points = 1)
        assertEquals(1, n)
        assertEquals(1010f + 10f, outX[0], 0.01f)
    }

    @Test
    fun resetForgetsHistory() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        for (i in 0..10) p.add(i * 2f, 0f, i * 2L)
        p.reset()
        assertEquals(0, p.predict(30, outX, outY))
    }
}
