package com.example.einkdemo.domain.model

/**
 * Anything that can be rendered as handwriting: a committed [Stroke] or a stroke that is
 * still being written. Rendering both through the same interface guarantees that live ink
 * and re-rendered ink (after a full refresh) look identical.
 */
interface InkPath {
    val brush: BrushType
    val color: Int
    val pointCount: Int
    fun x(i: Int): Float
    fun y(i: Int): Float
    fun width(i: Int): Float
}

/**
 * Packed point storage (struct-of-arrays) to keep large notebooks cheap on memory and GC.
 * Coordinates are page units (see [PageSpec]); time is milliseconds since the stroke started.
 * Tilt and orientation are radians as reported by MotionEvent (0 when unsupported).
 */
class StrokePoints(
    val size: Int,
    val x: FloatArray,
    val y: FloatArray,
    val pressure: FloatArray,
    val tilt: FloatArray,
    val orientation: FloatArray,
    val timeOffsetMs: IntArray,
) {
    init {
        require(x.size >= size && y.size >= size && pressure.size >= size &&
            tilt.size >= size && orientation.size >= size && timeOffsetMs.size >= size)
    }
}

/**
 * Immutable, editable handwriting stroke. Never stored as pixels: the eraser, undo/redo,
 * renderer and recogniser all operate on this structured data.
 */
class Stroke(
    val id: String,
    override val brush: BrushType,
    override val color: Int,
    /** Nominal thickness in page units before pressure is applied. */
    val baseWidth: Float,
    /** Whether width follows pressure. Stored so re-rendering is deterministic. */
    val usesPressure: Boolean,
    val points: StrokePoints,
    /** Epoch millis. */
    val createdAt: Long,
    val modifiedAt: Long = createdAt,
) : InkPath {

    /** Bounding area in page units, including half the maximum line width. */
    val bounds: Bounds = Bounds.ofPoints(points.x, points.y, points.size, baseWidth / 2f + 1f)

    override val pointCount: Int get() = points.size
    override fun x(i: Int): Float = points.x[i]
    override fun y(i: Int): Float = points.y[i]
    override fun width(i: Int): Float = StrokeStyle.width(brush, baseWidth, usesPressure, points.pressure[i])

    override fun equals(other: Any?): Boolean = other is Stroke && other.id == id && other.modifiedAt == modifiedAt
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "Stroke(id=$id, brush=$brush, points=${points.size})"
}

/** Pure styling rules shared by every renderer. */
object StrokeStyle {
    /** Thinnest a pressure-sensitive pen line gets, as a fraction of its base width. */
    private const val PEN_MIN_FACTOR = 0.3f
    private const val PENCIL_MIN_FACTOR = 0.55f

    const val COLOR_PEN = 0xFF000000.toInt()
    const val COLOR_PENCIL = 0xFF505050.toInt()
    /** Translucent black renders as a light grey band on the E-Ink panel. */
    const val COLOR_HIGHLIGHTER = 0x4D000000

    fun width(brush: BrushType, base: Float, usesPressure: Boolean, pressure: Float): Float {
        if (!usesPressure || brush == BrushType.HIGHLIGHTER) return base
        val p = pressure.coerceIn(0f, 1f)
        val min = if (brush == BrushType.PENCIL) PENCIL_MIN_FACTOR else PEN_MIN_FACTOR
        return base * (min + (1f - min) * p)
    }

    fun defaultColor(brush: BrushType): Int = when (brush) {
        BrushType.PEN -> COLOR_PEN
        BrushType.PENCIL -> COLOR_PENCIL
        BrushType.HIGHLIGHTER -> COLOR_HIGHLIGHTER
    }
}
