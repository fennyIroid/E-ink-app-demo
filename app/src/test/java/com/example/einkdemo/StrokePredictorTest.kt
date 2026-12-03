package com.example.einkdemo

import com.example.einkdemo.input.StrokePredictor
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertTrue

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
        assertEquals(120f + 30f, outX[2], 0.05f)
        assertEquals(60f + 15f, outY[2], 0.05f)
        assertEquals(120f + 10f, outX[0], 0.05f)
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
        assertEquals(1010f + 10f, outX[0], 0.05f)
    }

    @Test
    fun resetForgetsHistory() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        for (i in 0..10) p.add(i * 2f, 0f, i * 2L)
        p.reset()
        assertEquals(0, p.predict(30, outX, outY))
    }

    @Test
    fun reversalPredictsNothing() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        // Right for 10 ms, then straight back left: a sharp reversal.
        for (i in 0..5) p.add(i * 2f, 0f, i * 2L)
        for (i in 1..5) p.add(10f - i * 2f, 0f, 10L + i * 2)
        assertEquals(0, p.predict(30, outX, outY))
    }

    @Test
    fun deceleratingPenReachesLessFar() {
        val steady = StrokePredictor(maxDistancePx = 1000f)
        for (i in 0..10) steady.add(i * 2f, 0f, i * 2L) // 1 px/ms throughout
        steady.predict(30, outX, outY, points = 1)
        val steadyReach = outX[0] - 20f

        val slowing = StrokePredictor(maxDistancePx = 1000f)
        var x = 0f
        for (i in 0..10) {
            slowing.add(x, 0f, i * 2L)
            x += if (i < 5) 2f else 0.6f // 1 px/ms, then 0.3 px/ms
        }
        assertEquals(1, slowing.predict(30, outX, outY, points = 1))
        val slowingReach = outX[0] - (x - 0.6f)
        assertTrue("slowing $slowingReach vs steady $steadyReach", slowingReach < steadyReach * 0.5f)
    }

    @Test
    fun liftingPenPredictsNothing() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        for (i in 0..10) p.add(i * 2f, 0f, i * 2L, pressure = if (i < 9) 0.8f else 0.3f)
        assertEquals(0, p.predict(30, outX, outY))
    }

    @Test
    fun strokeStartPredictsNothing() {
        val p = StrokePredictor(maxDistancePx = 1000f)
        for (i in 0..3) p.add(i * 2f, 0f, i * 2L) // only 6 ms of samples
        assertEquals(0, p.predict(30, outX, outY))
    }

    @Test
    fun curveIsFollowedAlongTheArc() {
        // Pen moving round a circle of radius 100 at 1 px/ms, sampled every 2 ms.
        val r = 100f
        val p = StrokePredictor(maxDistancePx = 1000f)
        var lastAngle = 0.0
        for (i in 0..10) {
            lastAngle = i * 2 / r.toDouble()
            p.add((r * cos(lastAngle)).toFloat(), (r * sin(lastAngle)).toFloat(), i * 2L)
        }
        val n = p.predict(30, outX, outY, points = 3)
        assertEquals(3, n)
        val endRadius = hypot(outX[2], outY[2])
        // A straight-line guess would end ~4.4 px outside the circle; the arc stays on it.
        assertEquals(r, endRadius, 1.5f)
    }

    @Test
    fun slowWritingBelowMinimumReachPredictsNothing() {
        // 0.2 px/ms over 24 ms = 4.8 px reach, under the 10 px minimum.
        val p = StrokePredictor(maxDistancePx = 1000f, minDistancePx = 10f)
        for (i in 0..15) p.add(i * 0.4f, 0f, i * 2L)
        assertEquals(0, p.predict(24, outX, outY))
    }

    @Test
    fun minimumReachHasHysteresis() {
        val p = StrokePredictor(maxDistancePx = 1000f, minDistancePx = 10f)
        // 0.5 px/ms -> 12 px reach: starts predicting.
        for (i in 0..15) p.add(i * 1f, 0f, i * 2L)
        assertTrue(p.predict(24, outX, outY) > 0)
        // Easing to 0.35 px/ms (8.4 px, below 10 but above 6): keeps predicting, no on/off flicker.
        p.reset()
        for (i in 0..15) p.add(i * 1f, 0f, i * 2L)
        p.predict(24, outX, outY)
        for (i in 1..15) p.add(15f + i * 0.7f, 0f, 30L + i * 2L)
        assertTrue(p.predict(24, outX, outY) > 0)
        // A fresh stroke at that speed does not start predicting.
        val fresh = StrokePredictor(maxDistancePx = 1000f, minDistancePx = 10f)
        for (i in 0..15) fresh.add(i * 0.7f, 0f, i * 2L)
        assertEquals(0, fresh.predict(24, outX, outY))
    }
}
