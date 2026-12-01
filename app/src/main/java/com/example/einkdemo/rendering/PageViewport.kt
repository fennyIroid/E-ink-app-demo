package com.example.einkdemo.rendering

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.PageSpec
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

enum class RenderMode(val label: String) {
    /** Standard View/Canvas rendering, HWUI composited (baseline). */
    STANDARD("Standard canvas"),
    /** androidx.graphics CanvasFrontBufferedRenderer for the live stroke (comparison mode). */
    FRONT_BUFFERED("Canvas front buffer (androidx.graphics)"),
    /** androidx.graphics GLFrontBufferedRenderer (OpenGL ES) for the live stroke. */
    GL_FRONT_BUFFERED("OpenGL front buffer (androidx.graphics)"),
    /** Jetpack Ink InProgressStrokesView (androidx.ink) for the live stroke. */
    JETPACK_INK("Jetpack Ink (androidx.ink)"),
}

/**
 * Maps the resolution-independent page coordinate system onto the view.
 * The page is fitted to the view (letterboxed), centred horizontally, top aligned.
 */
class PageViewport {
    var scale = 1f; private set
    var offsetX = 0f; private set
    var offsetY = 0f; private set
    var viewWidth = 0; private set
    var viewHeight = 0; private set

    val pageToView = Matrix()
    val pageRectInView = RectF()

    fun layout(width: Int, height: Int, marginPx: Float) {
        viewWidth = width
        viewHeight = height
        val availW = (width - 2 * marginPx).coerceAtLeast(1f)
        val availH = (height - 2 * marginPx).coerceAtLeast(1f)
        scale = min(availW / PageSpec.WIDTH, availH / PageSpec.HEIGHT)
        offsetX = (width - PageSpec.WIDTH * scale) / 2f
        offsetY = marginPx
        pageToView.setScale(scale, scale)
        pageToView.postTranslate(offsetX, offsetY)
        pageRectInView.set(offsetX, offsetY, offsetX + PageSpec.WIDTH * scale, offsetY + PageSpec.HEIGHT * scale)
    }

    fun toPageX(viewX: Float) = (viewX - offsetX) / scale
    fun toPageY(viewY: Float) = (viewY - offsetY) / scale
    fun toViewX(pageX: Float) = pageX * scale + offsetX
    fun toViewY(pageY: Float) = pageY * scale + offsetY

    /** View-space pixel rect covering [b], padded for anti-aliasing and clamped to the view. */
    fun toViewRect(b: Bounds, out: Rect = Rect()): Rect {
        out.set(
            floor(toViewX(b.left)).toInt() - AA_PAD,
            floor(toViewY(b.top)).toInt() - AA_PAD,
            ceil(toViewX(b.right)).toInt() + AA_PAD,
            ceil(toViewY(b.bottom)).toInt() + AA_PAD,
        )
        if (!out.intersect(0, 0, viewWidth, viewHeight)) out.setEmpty()
        return out
    }

    private companion object {
        const val AA_PAD = 2
    }
}
