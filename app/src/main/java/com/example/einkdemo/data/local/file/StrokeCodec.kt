package com.example.einkdemo.data.local.file

import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.StrokePoints
import com.example.einkdemo.domain.model.TextBox
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

data class PageFileHeader(
    val notebookId: String,
    val pageId: String,
    val pageWidth: Float,
    val pageHeight: Float,
)

data class PageFile(
    val header: PageFileHeader,
    val strokes: List<Stroke>,
    val formatVersion: Int,
    val textBoxes: List<TextBox> = emptyList(),
)

class StrokeFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Versioned binary encoding of a page's editable handwriting.
 *
 * Format v1 (big-endian, java.io.DataOutput):
 * ```
 * int    MAGIC "EINK"
 * int    format version
 * UTF    notebookId, UTF pageId
 * float  pageWidth, pageHeight          (page coordinate system, display independent)
 * int    strokeCount
 * repeat strokeCount:
 *   UTF id, UTF brushKey, int color(ARGB), float baseWidth, boolean usesPressure,
 *   long createdAt, long modifiedAt,
 *   float left, top, right, bottom      (bounding area; informational, recomputed on load)
 *   int pointCount
 *   repeat pointCount: float x, y, pressure, tilt, orientation; int timeOffsetMs
 * int    textBoxCount                   (v2+)
 * repeat textBoxCount:
 *   UTF id, int textByteLength, bytes text (UTF-8),
 *   float x, y, width, height, fontSize, long createdAt, modifiedAt
 * int    END marker                     (detects truncated files)
 * ```
 * v1 files are identical minus the text box section and load with no text boxes.
 * Pure Kotlin/JVM so it is unit tested without a device. Readers must reject versions newer
 * than [FORMAT_VERSION]; older versions get explicit migration branches in [decode].
 */
object StrokeCodec {
    const val MAGIC = 0x45494E4B // "EINK"
    const val FORMAT_VERSION = 2
    private const val END_MARKER = 0x454E4421 // "END!"
    private const val MAX_POINTS = 1_000_000
    private const val MAX_TEXT_BYTES = 10_000_000

    /** Writes to [out] and flushes, but does not close it (AtomicFile needs to sync it). */
    fun encode(out: OutputStream, header: PageFileHeader, strokes: List<Stroke>, textBoxes: List<TextBox> = emptyList()) {
        val d = DataOutputStream(BufferedOutputStream(out, 64 * 1024))
        d.writeInt(MAGIC)
        d.writeInt(FORMAT_VERSION)
        d.writeUTF(header.notebookId)
        d.writeUTF(header.pageId)
        d.writeFloat(header.pageWidth)
        d.writeFloat(header.pageHeight)
        d.writeInt(strokes.size)
        for (s in strokes) {
            d.writeUTF(s.id)
            d.writeUTF(s.brush.storageKey)
            d.writeInt(s.color)
            d.writeFloat(s.baseWidth)
            d.writeBoolean(s.usesPressure)
            d.writeLong(s.createdAt)
            d.writeLong(s.modifiedAt)
            d.writeFloat(s.bounds.left)
            d.writeFloat(s.bounds.top)
            d.writeFloat(s.bounds.right)
            d.writeFloat(s.bounds.bottom)
            val p = s.points
            d.writeInt(p.size)
            for (i in 0 until p.size) {
                d.writeFloat(p.x[i])
                d.writeFloat(p.y[i])
                d.writeFloat(p.pressure[i])
                d.writeFloat(p.tilt[i])
                d.writeFloat(p.orientation[i])
                d.writeInt(p.timeOffsetMs[i])
            }
        }
        d.writeInt(textBoxes.size)
        for (t in textBoxes) {
            d.writeUTF(t.id)
            // Not writeUTF: that is limited to 64 KB, and pasted text can be longer.
            val bytes = t.text.toByteArray(Charsets.UTF_8)
            d.writeInt(bytes.size)
            d.write(bytes)
            d.writeFloat(t.x)
            d.writeFloat(t.y)
            d.writeFloat(t.width)
            d.writeFloat(t.height)
            d.writeFloat(t.fontSize)
            d.writeLong(t.createdAt)
            d.writeLong(t.modifiedAt)
        }
        d.writeInt(END_MARKER)
        d.flush()
    }

    fun decode(input: InputStream): PageFile {
        val d = DataInputStream(BufferedInputStream(input, 64 * 1024))
        try {
            if (d.readInt() != MAGIC) throw StrokeFormatException("Not a stroke file (bad magic)")
            val version = d.readInt()
            if (version < 1 || version > FORMAT_VERSION) {
                throw StrokeFormatException("Unsupported stroke format version $version")
            }
            val header = PageFileHeader(d.readUTF(), d.readUTF(), d.readFloat(), d.readFloat())
            val count = d.readInt()
            if (count < 0) throw StrokeFormatException("Negative stroke count")
            val strokes = ArrayList<Stroke>(count)
            repeat(count) {
                val id = d.readUTF()
                val brush = BrushType.fromKey(d.readUTF())
                val color = d.readInt()
                val baseWidth = d.readFloat()
                val usesPressure = d.readBoolean()
                val createdAt = d.readLong()
                val modifiedAt = d.readLong()
                repeat(4) { d.readFloat() } // stored bounds; recomputed from points
                val n = d.readInt()
                if (n < 0 || n > MAX_POINTS) throw StrokeFormatException("Invalid point count $n")
                val xs = FloatArray(n)
                val ys = FloatArray(n)
                val ps = FloatArray(n)
                val tilts = FloatArray(n)
                val orients = FloatArray(n)
                val ts = IntArray(n)
                for (i in 0 until n) {
                    xs[i] = d.readFloat()
                    ys[i] = d.readFloat()
                    ps[i] = d.readFloat()
                    tilts[i] = d.readFloat()
                    orients[i] = d.readFloat()
                    ts[i] = d.readInt()
                }
                strokes.add(
                    Stroke(
                        id = id, brush = brush, color = color, baseWidth = baseWidth,
                        usesPressure = usesPressure,
                        points = StrokePoints(n, xs, ys, ps, tilts, orients, ts),
                        createdAt = createdAt, modifiedAt = modifiedAt,
                    )
                )
            }
            val textBoxes = if (version >= 2) readTextBoxes(d) else emptyList()
            if (d.readInt() != END_MARKER) throw StrokeFormatException("Missing end marker")
            return PageFile(header, strokes, version, textBoxes)
        } catch (e: EOFException) {
            throw StrokeFormatException("Stroke file is truncated", e)
        }
    }

    private fun readTextBoxes(d: DataInputStream): List<TextBox> {
        val count = d.readInt()
        if (count < 0) throw StrokeFormatException("Negative text box count")
        return List(count) {
            val id = d.readUTF()
            val len = d.readInt()
            if (len < 0 || len > MAX_TEXT_BYTES) throw StrokeFormatException("Invalid text length $len")
            val bytes = ByteArray(len).also { d.readFully(it) }
            TextBox(
                id = id,
                text = String(bytes, Charsets.UTF_8),
                x = d.readFloat(), y = d.readFloat(),
                width = d.readFloat(), height = d.readFloat(),
                fontSize = d.readFloat(),
                createdAt = d.readLong(), modifiedAt = d.readLong(),
            )
        }
    }
}
