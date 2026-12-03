package com.example.einkdemo.rendering

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.PageBackground
import com.example.einkdemo.domain.model.Stroke

/**
 * Off-screen raster of the background + all committed strokes, in view pixels.
 *
 * Updates are region based: appending a stroke draws only that stroke; erasing or undoing
 * re-renders only the affected rectangle from stroke data. RGB_565 halves memory and upload
 * bandwidth versus ARGB_8888 and is plenty for a 16-grey-level E-Ink panel.
 */
class PageRasterCache(
    private val strokeRenderer: StrokeRenderer,
    private val backgroundRenderer: PageBackgroundRenderer,
) {
    var bitmap: Bitmap? = null
        private set
    private var canvas: Canvas? = null

    fun resize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val old = bitmap
        if (old != null && old.width == width && old.height == height) return
        // Not recycled: HWUI may still reference it from the last display list; GC reclaims it.
        bitmap = createBitmap(width, height, Bitmap.Config.RGB_565)
        canvas = Canvas(bitmap!!)
    }

    /** @return rebuild time in ms. */
    fun redrawAll(viewport: PageViewport, background: PageBackground, strokes: List<Stroke>): Float {
        val c = canvas ?: return 0f
        val start = SystemClock.elapsedRealtimeNanos()
        c.drawColor(Color.WHITE)
        c.save()
        c.concat(viewport.pageToView)
        backgroundRenderer.draw(c, background, viewport.scale)
        strokes.forEach { strokeRenderer.drawStroke(c, it) }
        c.restore()
        return (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000f
    }

    /** Re-renders only [pageRegion]; returns the dirty rect in view pixels. */
    fun redrawRegion(
        viewport: PageViewport,
        background: PageBackground,
        strokes: List<Stroke>,
        pageRegion: Bounds,
    ): Rect {
        val c = canvas ?: return Rect()
        val dirty = viewport.toViewRect(pageRegion)
        if (dirty.isEmpty) return dirty
        // Expand the page region to the pixel-aligned clip so edge strokes are included.
        val region = pageRegion.inflate(4f / viewport.scale)
        c.save()
        c.clipRect(dirty)
        c.drawColor(Color.WHITE)
        c.concat(viewport.pageToView)
        backgroundRenderer.draw(c, background, viewport.scale)
        for (s in strokes) if (s.bounds.intersects(region)) strokeRenderer.drawStroke(c, s, region)
        c.restore()
        return dirty
    }

    /** Appends one stroke on top of the existing raster; returns the dirty rect. */
    fun appendStroke(viewport: PageViewport, stroke: Stroke): Rect {
        val c = canvas ?: return Rect()
        c.save()
        c.concat(viewport.pageToView)
        strokeRenderer.drawStroke(c, stroke)
        c.restore()
        return viewport.toViewRect(stroke.bounds)
    }

    fun release() {
        bitmap = null
        canvas = null
    }
}
