package com.example.einkdemo

import com.example.einkdemo.data.local.file.PageFileHeader
import com.example.einkdemo.data.local.file.StrokeCodec
import com.example.einkdemo.domain.engine.PageEditor
import com.example.einkdemo.domain.model.PageSpec
import com.example.einkdemo.domain.model.TextBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class TextBoxTest {
    private val header = PageFileHeader("nb-1", "page-1", 1500f, 2000f)
    private fun box(id: String, text: String = "heallo", x: Float = 100f) =
        TextBox(id, text, x, 200f, 400f, 120f, 32f, createdAt = 1L, modifiedAt = 2L)

    @Test
    fun textBoxesRoundTripWithStrokes() {
        val boxes = listOf(box("t1"), box("t2", "line one\nline two — ünïcödé ✓", x = 600f))
        val out = ByteArrayOutputStream()
        StrokeCodec.encode(out, header, listOf(hLine("a", 10f)), boxes)
        val decoded = StrokeCodec.decode(ByteArrayInputStream(out.toByteArray()))
        assertEquals(1, decoded.strokes.size)
        assertEquals(boxes, decoded.textBoxes)
    }

    @Test
    fun textLongerThanWriteUtfLimitRoundTrips() {
        val long = "x".repeat(70_000)
        val out = ByteArrayOutputStream()
        StrokeCodec.encode(out, header, emptyList(), listOf(box("t", long)))
        assertEquals(long, StrokeCodec.decode(ByteArrayInputStream(out.toByteArray())).textBoxes.single().text)
    }

    @Test
    fun version1FileLoadsWithoutTextBoxes() {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply {
            writeInt(StrokeCodec.MAGIC); writeInt(1)
            writeUTF("nb-1"); writeUTF("page-1"); writeFloat(1500f); writeFloat(2000f)
            writeInt(0)
            writeInt(0x454E4421) // END marker
        }
        val decoded = StrokeCodec.decode(ByteArrayInputStream(out.toByteArray()))
        assertEquals(1, decoded.formatVersion)
        assertTrue(decoded.textBoxes.isEmpty())
    }

    @Test
    fun textEditsShareUndoHistoryWithInk() {
        val e = PageEditor()
        e.addStroke(hLine("a", 10f))
        val strokesBefore = e.strokes
        e.addTextBox(box("t"))
        assertSame("text change must not touch the stroke list", strokesBefore, e.strokes)
        assertTrue(e.updateTextBox(box("t", "hello")))
        assertEquals("hello", e.textBoxes.single().text)

        assertTrue(e.undo())
        assertEquals("heallo", e.textBoxes.single().text)
        assertTrue(e.undo())
        assertTrue(e.textBoxes.isEmpty())
        assertEquals(1, e.strokes.size)
        assertTrue(e.redo())
        assertEquals("heallo", e.textBoxes.single().text)
    }

    @Test
    fun removeUndoRestoresPosition() {
        val e = PageEditor()
        listOf("t1", "t2", "t3").forEach { e.addTextBox(box(it)) }
        assertTrue(e.removeTextBox("t2"))
        assertFalse(e.removeTextBox("t2"))
        assertTrue(e.undo())
        assertEquals(listOf("t1", "t2", "t3"), e.textBoxes.map { it.id })
    }

    @Test
    fun clearRemovesTextAndUndoRestoresIt() {
        val e = PageEditor()
        e.addTextBox(box("t"))
        assertTrue(e.clear())
        assertTrue(e.textBoxes.isEmpty())
        assertTrue(e.undo())
        assertEquals(1, e.textBoxes.size)
    }

    @Test
    fun pastedBoxStaysOnPage() {
        val b = TextBox.forText("t", "some pasted words", PageSpec.WIDTH - 10f, PageSpec.HEIGHT - 10f, now = 0L)
        assertTrue(b.x >= 0f && b.x + b.width <= PageSpec.WIDTH)
        assertTrue(b.y >= 0f && b.y + b.height <= PageSpec.HEIGHT)
        assertTrue(b.contains(b.x + 1f, b.y + 1f))
    }
}
