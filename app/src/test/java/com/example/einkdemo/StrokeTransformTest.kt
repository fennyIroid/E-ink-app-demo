package com.example.einkdemo

import com.example.einkdemo.domain.engine.Affine
import com.example.einkdemo.domain.engine.PageEditor
import com.example.einkdemo.domain.engine.StrokeTransform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class StrokeTransformTest {
    private val eps = 1e-3f

    @Test
    fun translateMovesEveryPointAndKeepsId() {
        val s = hLine("a", 50f)
        val t = StrokeTransform.apply(s, Affine.translate(10f, 20f), now = 2_000_000_000_000L)
        assertEquals("a", t.id)
        assertNotEquals(s, t) // modifiedAt changed, so the canvas sees it as a different stroke
        for (i in 0 until s.pointCount) {
            assertEquals(s.x(i) + 10f, t.x(i), eps)
            assertEquals(70f, t.y(i), eps)
        }
        assertEquals(s.baseWidth, t.baseWidth, eps)
    }

    @Test
    fun scaleAboutPointScalesWidthToo() {
        val s = hLine("a", 100f, x0 = 100f, x1 = 200f)
        val t = StrokeTransform.apply(s, Affine.scale(2f, 2f, 100f, 100f), now = 0L)
        assertEquals(100f, t.x(0), eps)
        assertEquals(300f, t.x(t.pointCount - 1), eps)
        assertEquals(100f, t.y(0), eps)
        assertEquals(s.baseWidth * 2f, t.baseWidth, eps)
    }

    @Test
    fun rotateQuarterTurnAboutPoint() {
        val r = Affine.rotate((PI / 2).toFloat(), 0f, 0f)
        assertEquals(0f, r.mapX(1f, 0f), eps)
        assertEquals(1f, r.mapY(1f, 0f), eps)
        val s = hLine("a", 0f, x0 = 0f, x1 = 10f)
        val t = StrokeTransform.apply(s, r, now = 0L)
        assertEquals(s.points.orientation[0] + (PI / 2).toFloat(), t.points.orientation[0], eps)
    }

    @Test
    fun thenAppliesInOrder() {
        val t = Affine.translate(5f, 0f).then(Affine.scale(2f, 2f, 0f, 0f))
        assertEquals(12f, t.mapX(1f, 0f), eps) // (1 + 5) * 2
        assertTrue(Affine.IDENTITY.then(Affine.IDENTITY).isIdentity)
    }

    @Test
    fun pastedCopyGetsNewId() {
        val s = hLine("a", 0f)
        val t = StrokeTransform.apply(s, Affine.translate(1f, 1f), now = 5L, newId = "b")
        assertEquals("b", t.id)
        assertEquals(5L, t.createdAt)
    }

    @Test
    fun replaceStrokesKeepsOrderAndIsOneUndoStep() {
        val e = PageEditor()
        e.addStroke(hLine("a", 10f))
        e.addStroke(hLine("b", 20f))
        e.addStroke(hLine("c", 30f))
        val moved = StrokeTransform.apply(e.strokes[1], Affine.translate(0f, 100f), now = 9_000_000_000_000L)
        assertTrue(e.replaceStrokes(listOf(moved)))
        assertEquals(listOf("a", "b", "c"), e.strokes.map { it.id })
        assertEquals(120f, e.strokes[1].y(0), eps)
        assertTrue(e.undo())
        assertEquals(20f, e.strokes[1].y(0), eps)
        assertTrue(e.redo())
        assertEquals(120f, e.strokes[1].y(0), eps)
    }

    @Test
    fun addStrokesUndoesTogether() {
        val e = PageEditor()
        e.addStroke(hLine("a", 10f))
        e.addStrokes(listOf(hLine("x", 50f), hLine("y", 60f)))
        assertEquals(listOf("a", "x", "y"), e.strokes.map { it.id })
        assertTrue(e.undo())
        assertEquals(listOf("a"), e.strokes.map { it.id })
    }
}
