package com.example.einkdemo

import com.example.einkdemo.domain.engine.PageEditor
import com.example.einkdemo.domain.engine.StrokeEraser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrokeEraserTest {
    private var n = 0
    private fun id() = "p${n++}"

    @Test
    fun missReturnsNull() {
        assertNull(StrokeEraser.erase(hLine("a", 100f), 200f, 50f, 200f, 50f, 6f, ::id, 0L))
    }

    @Test
    fun tapInTheMiddleCutsTheLineInTwo() {
        // Line from x=100 to 300 sampled every 20 units: the cut must not wait for a sample.
        val r = StrokeEraser.erase(hLine("a", 100f), 210f, 100f, 210f, 100f, 6f, ::id, 0L)!!
        assertEquals(2, r.pieces.size)
        val left = r.pieces[0]
        val right = r.pieces[1]
        assertEquals(100f, left.x(0), 0.01f)
        assertEquals(300f, right.x(right.pointCount - 1), 0.01f)
        // Gap is only about eraser diameter + line width wide, not a whole stroke.
        val gapStart = left.x(left.pointCount - 1)
        val gapEnd = right.x(0)
        assertTrue("gap $gapStart..$gapEnd", gapStart > 195f && gapEnd < 225f && gapEnd > 210f && gapStart < 210f)
        // Dirty area is local to the cut.
        assertTrue("dirty ${r.dirty}", r.dirty.left > 140f && r.dirty.right < 280f)
        // Style is kept.
        assertEquals(4f, left.baseWidth, 0f)
    }

    @Test
    fun swipeAcrossTheEndShortensIt() {
        val r = StrokeEraser.erase(hLine("a", 100f), 300f, 80f, 300f, 120f, 6f, ::id, 0L)!!
        assertEquals(1, r.pieces.size)
        assertEquals(100f, r.pieces[0].x(0), 0.01f)
        assertTrue(r.pieces[0].x(r.pieces[0].pointCount - 1) < 295f)
    }

    @Test
    fun sweepingAlongTheLineRemovesItCompletely() {
        val r = StrokeEraser.erase(hLine("a", 100f), 90f, 100f, 310f, 100f, 6f, ::id, 0L)!!
        assertTrue(r.pieces.isEmpty())
    }

    @Test
    fun partialEraseGestureIsOneUndoStep() {
        val e = PageEditor()
        e.addStroke(hLine("a", 100f))
        e.addStroke(hLine("b", 200f))
        e.beginErase()
        val cut = StrokeEraser.erase(e.strokes[0], 210f, 100f, 210f, 100f, 6f, ::id, 0L)!!
        e.applyErase(mapOf("a" to cut.pieces))
        e.endErase()
        assertEquals(listOf("p0", "p1", "b"), e.strokes.map { it.id })
        e.undo()
        assertEquals(listOf("a", "b"), e.strokes.map { it.id })
        e.redo()
        assertEquals(listOf("p0", "p1", "b"), e.strokes.map { it.id })
    }

    @Test
    fun cutPiecesFollowTheDrawnCurveWithoutKinks() {
        // A quarter circle with only 6 samples: straight-line densifying made corners at samples.
        val xs = List(6) { 200f + 100f * kotlin.math.cos(it * Math.PI / 10).toFloat() }
        val ys = List(6) { 200f + 100f * kotlin.math.sin(it * Math.PI / 10).toFloat() }
        val r = StrokeEraser.erase(testStroke("arc", xs, ys), xs[3], ys[3], xs[3], ys[3], 6f, ::id, 0L)!!
        assertEquals(2, r.pieces.size)
        for (piece in r.pieces) {
            var maxTurn = 0.0
            for (i in 2 until piece.pointCount) {
                val a1 = kotlin.math.atan2((piece.y(i - 1) - piece.y(i - 2)).toDouble(), (piece.x(i - 1) - piece.x(i - 2)).toDouble())
                val a2 = kotlin.math.atan2((piece.y(i) - piece.y(i - 1)).toDouble(), (piece.x(i) - piece.x(i - 1)).toDouble())
                var d = Math.abs(a2 - a1)
                if (d > Math.PI) d = 2 * Math.PI - d
                maxTurn = maxOf(maxTurn, Math.toDegrees(d))
            }
            assertTrue("kink of $maxTurn deg", maxTurn < 10.0)
        }
    }

    @Test
    fun crumbsAreNotLeftBehind() {
        // Eraser just short of the end: the few units left are less than the line width.
        val r = StrokeEraser.erase(hLine("a", 100f, steps = 40), 100f, 100f, 262f, 100f, 20f, ::id, 0L)!!
        assertTrue(r.pieces.isEmpty())
        // The dropped crumb's pixels must be redrawn too, or they stay on screen with no stroke.
        assertTrue("dirty ${r.dirty}", r.dirty.right >= 300f)
    }
}
