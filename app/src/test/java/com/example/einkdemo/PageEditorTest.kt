package com.example.einkdemo

import com.example.einkdemo.domain.engine.PageEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageEditorTest {
    private fun ids(e: PageEditor) = e.strokes.map { it.id }

    @Test
    fun addUndoRedo() {
        val e = PageEditor()
        e.addStroke(hLine("a", 10f))
        e.addStroke(hLine("b", 20f))
        assertTrue(e.undo())
        assertEquals(listOf("a"), ids(e))
        assertTrue(e.redo())
        assertEquals(listOf("a", "b"), ids(e))
    }

    @Test
    fun eraseGestureIsOneUndoStepAndRestoresOrder() {
        val e = PageEditor()
        listOf("a", "b", "c", "d", "e").forEachIndexed { i, id -> e.addStroke(hLine(id, i * 10f)) }
        e.beginErase()
        e.erase(listOf("b"))
        e.erase(listOf("d", "a"))
        e.endErase()
        assertEquals(listOf("c", "e"), ids(e))

        assertTrue(e.undo())
        assertEquals(listOf("a", "b", "c", "d", "e"), ids(e))
        assertTrue(e.redo())
        assertEquals(listOf("c", "e"), ids(e))
        assertTrue(e.undo())
        assertEquals(listOf("a", "b", "c", "d", "e"), ids(e))
    }

    @Test
    fun eraseOfUnknownIdIsNoOp() {
        val e = PageEditor()
        e.addStroke(hLine("a", 10f))
        e.beginErase()
        assertFalse(e.erase(listOf("zzz")))
        e.endErase()
        assertTrue(e.undo()) // only the add is in history
        assertFalse(e.canUndo)
    }

    @Test
    fun clearIsUndoable() {
        val e = PageEditor()
        e.addStroke(hLine("a", 10f))
        e.addStroke(hLine("b", 20f))
        assertTrue(e.clear())
        assertTrue(e.strokes.isEmpty())
        e.undo()
        assertEquals(listOf("a", "b"), ids(e))
    }

    @Test
    fun newEditClearsRedo() {
        val e = PageEditor()
        e.addStroke(hLine("a", 10f))
        e.undo()
        e.addStroke(hLine("b", 20f))
        assertFalse(e.canRedo)
    }

    @Test
    fun historyIsBounded() {
        val e = PageEditor(maxHistory = 3)
        repeat(5) { e.addStroke(hLine("s$it", it * 10f)) }
        var undos = 0
        while (e.undo()) undos++
        assertEquals(3, undos)
        assertEquals(listOf("s0", "s1"), ids(e))
    }
}
