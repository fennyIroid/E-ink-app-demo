package com.example.einkdemo

import com.example.einkdemo.data.local.file.PageFileHeader
import com.example.einkdemo.data.local.file.StrokeCodec
import com.example.einkdemo.data.local.file.StrokeFormatException
import com.example.einkdemo.domain.model.BrushType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class StrokeCodecTest {
    private val header = PageFileHeader("nb-1", "page-1", 1500f, 2000f)

    private fun encode(strokes: List<com.example.einkdemo.domain.model.Stroke>): ByteArray =
        ByteArrayOutputStream().also { StrokeCodec.encode(it, header, strokes) }.toByteArray()

    @Test
    fun roundTripPreservesAllStrokeData() {
        val original = listOf(
            hLine("a", 100f),
            testStroke("b", listOf(5f, 6f, 9f), listOf(1f, 2f, 3f), width = 18f, brush = BrushType.HIGHLIGHTER),
            testStroke("dot", listOf(42f), listOf(43f)),
        )
        val decoded = StrokeCodec.decode(ByteArrayInputStream(encode(original)))

        assertEquals(header, decoded.header)
        assertEquals(StrokeCodec.FORMAT_VERSION, decoded.formatVersion)
        assertEquals(original.size, decoded.strokes.size)
        original.zip(decoded.strokes).forEach { (o, d) ->
            assertEquals(o.id, d.id)
            assertEquals(o.brush, d.brush)
            assertEquals(o.color, d.color)
            assertEquals(o.baseWidth, d.baseWidth, 0f)
            assertEquals(o.usesPressure, d.usesPressure)
            assertEquals(o.createdAt, d.createdAt)
            assertEquals(o.modifiedAt, d.modifiedAt)
            assertEquals(o.bounds, d.bounds)
            assertArrayEquals(o.points.x, d.points.x, 0f)
            assertArrayEquals(o.points.y, d.points.y, 0f)
            assertArrayEquals(o.points.pressure, d.points.pressure, 0f)
            assertArrayEquals(o.points.tilt, d.points.tilt, 0f)
            assertArrayEquals(o.points.orientation, d.points.orientation, 0f)
            assertArrayEquals(o.points.timeOffsetMs, d.points.timeOffsetMs)
        }
    }

    @Test
    fun emptyPageRoundTrips() {
        assertEquals(0, StrokeCodec.decode(ByteArrayInputStream(encode(emptyList()))).strokes.size)
    }

    @Test(expected = StrokeFormatException::class)
    fun truncatedFileIsRejected() {
        val bytes = encode(listOf(hLine("a", 10f), hLine("b", 20f)))
        StrokeCodec.decode(ByteArrayInputStream(bytes.copyOf(bytes.size - 30)))
    }

    @Test(expected = StrokeFormatException::class)
    fun badMagicIsRejected() {
        StrokeCodec.decode(ByteArrayInputStream(ByteArray(64) { 7 }))
    }

    @Test(expected = StrokeFormatException::class)
    fun newerFormatVersionIsRejected() {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply { writeInt(StrokeCodec.MAGIC); writeInt(StrokeCodec.FORMAT_VERSION + 1) }
        StrokeCodec.decode(ByteArrayInputStream(out.toByteArray()))
    }
}
