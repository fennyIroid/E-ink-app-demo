package com.example.einkdemo.ui.writing.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.example.einkdemo.data.preferences.EditorSettings
import com.example.einkdemo.diagnostics.PerformanceMonitor
import com.example.einkdemo.domain.engine.Affine
import com.example.einkdemo.domain.engine.LassoSelector
import com.example.einkdemo.domain.engine.StrokeBuilder
import com.example.einkdemo.domain.engine.StrokeEraser
import com.example.einkdemo.domain.engine.StrokeTransform
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.EditorTool
import com.example.einkdemo.domain.model.PageBackground
import com.example.einkdemo.domain.model.PageSpec
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.StrokeStyle
import com.example.einkdemo.eink.EinkDisplayAdapter
import com.example.einkdemo.eink.EinkSurface
import com.example.einkdemo.input.StylusInputAdapter
import com.example.einkdemo.rendering.PageBackgroundRenderer
import com.example.einkdemo.rendering.PageRasterCache
import com.example.einkdemo.rendering.PageViewport
import com.example.einkdemo.rendering.StrokeRenderer
import java.util.UUID

/**
 * The critical pen path: input -> stroke engine -> region-based rendering.
 *
 * Runs entirely on the UI thread with no I/O, recognition, database or network work.
 * Committed ink lives in a [PageRasterCache]; the live stroke is drawn on top of it each frame
 * (or by the front-buffered overlay). Only finished gestures are reported to the ViewModel.
 *
 * Erasing is applied locally first for immediate feedback and reported to the ViewModel; the
 * ViewModel's resulting stroke list is reconciled via [bind] (an id-based diff), so the canvas
 * and the persisted model can never drift apart.
 */
class InkController(
    private val host: Host,
    private val perf: PerformanceMonitor,
    private val eink: EinkDisplayAdapter,
    density: Float,
) : StylusInputAdapter.Callback {

    interface Host : EinkSurface {
        fun invalidateCanvas()
        /** Non-null when a front-buffered overlay draws the live stroke from LiveSegments. */
        val frontBuffer: FrontBufferSink?
        /** Non-null when a MotionEvent-driven renderer (Jetpack Ink) draws the live stroke. */
        val motionEventInk: MotionEventInkSink?
    }

    /** Live renderer fed with raw MotionEvents (Jetpack Ink). */
    interface MotionEventInkSink {
        val isReady: Boolean
        fun begin(event: MotionEvent, pointerId: Int, color: Int, widthPx: Float, pressure: Boolean, highlighter: Boolean)
        fun move(event: MotionEvent, pointerId: Int)
        fun end(event: MotionEvent, pointerId: Int)
        fun cancel()
    }

    /** True when something other than this controller's onDraw renders the live stroke. */
    private val liveInkExternal: Boolean get() = host.frontBuffer != null || host.motionEventInk != null
    private var motionInkActive = false

    interface FrontBufferSink {
        /** False until the low-latency renderer is attached and valid (or if it failed). */
        val isReady: Boolean
        /** Queues a segment; nothing is drawn until [flush]. */
        fun renderSegment(segment: LiveSegment)
        /** End of an input batch: draw everything queued as one front-buffer frame. */
        fun flush()
        /** Predicted tail ahead of the pen (null = remove it); drawn with the next [flush]. */
        fun setPrediction(prediction: LivePrediction?)
        /** Committed ink is now in the main view: clear the overlay once it has been drawn. */
        fun clearAfterCommit()
        fun cancelLive()
        /** Pen approaching: wake the render pipeline before the first ink. */
        fun warmUp()
        /** Where eraser patches come from; pulled when a frame is submitted. */
        fun setPatchSource(source: () -> LiveSegment?)
        /** Eraser output is waiting in the patch source. */
        fun requestPatch()
    }

    var listener: InkCanvasListener? = null
    val input = StylusInputAdapter(this, perf, density)
    val viewport = PageViewport()

    /** Called after layout so overlays (text boxes) can map page units to view pixels. */
    var onViewportChanged: ((PageViewport) -> Unit)? = null

    /** Long press on the page (finger held still, or pen held still), in page units. */
    var onLongPress: ((pageX: Float, pageY: Float) -> Unit)? = null
    /**
     * Whether holding the pen still at (pageX, pageY) should become a long press instead of ink.
     * Asked only when the hold time has passed, so ordinary pauses while writing are unaffected
     * unless there is something to paste or a text box under the pen.
     */
    var penHoldAllowed: ((pageX: Float, pageY: Float) -> Boolean)? = null

    // Long-press tracking (view coordinates). Off the pen path: one Runnable per pen-down.
    private val holdSlopPx = HOLD_SLOP_DP * density
    private var holdX = 0f
    private var holdY = 0f
    private var holdFromPen = false
    private var holdFingerId = -1
    private var lastPenSeenMs = 0L
    private val holdRunnable = Runnable { onHoldTimeout() }

    init {
        CpuBoost.init(host.view.context)
        perf.log("CPU boost hints: ${if (CpuBoost.isAvailable) "on" else "unavailable"}")
    }

    private val renderer = StrokeRenderer()
    private val cache = PageRasterCache(renderer, PageBackgroundRenderer())
    private val marginPx = 12f * density

    // Document state as last reconciled with the ViewModel.
    private var strokes: List<Stroke> = emptyList()
    /** Document version of the last edit this canvas reported (see [InkCanvasListener.documentVersion]). */
    private var localVersion = 0L
    private var pageKey: String? = null
    private var background = PageBackground.BLANK
    private var settings = EditorSettings()
    private var selectedIds: Set<String> = emptySet()
    /**
     * Selection being moved/resized/rotated: the selected strokes are taken out of the raster and
     * drawn through [transformMatrix] on top of it until the gesture is committed or cancelled.
     */
    private var transformActive = false
    private val transformMatrix = Matrix()

    // Active gesture.
    private enum class Mode { NONE, DRAW, ERASE, LASSO }
    private var mode = Mode.NONE
    private var builder: StrokeBuilder? = null
    private var eraserX = 0f
    private var eraserY = 0f
    private var strokesErasedThisGesture = 0
    // Eraser changes since the last input batch: what the ViewModel must apply (keyed by ids it
    // knows, i.e. as of the last batch), which original stroke each new piece came from, and the
    // page area to redraw.
    private val eraseReplacements = LinkedHashMap<String, List<Stroke>>()
    private val pieceOrigin = HashMap<String, String>()
    private var eraseRegion = Bounds.EMPTY
    /**
     * Eraser output not yet on the live layer: per batch, only the canvas pixels that changed
     * (unchanged pixels transparent), cropped to their bounding box. Re-sending unchanged ink
     * through the fast front-buffer path made nearby ink (grey pencil, anti-aliased edges) look
     * darker and smeared until the canvas sync restored it.
     */
    private class PixelDiff(val bitmap: Bitmap, val x: Int, val y: Int)
    private val pendingDiffs = ArrayList<PixelDiff>()
    private var patchEventMs = 0L
    private var pixBefore = IntArray(0)
    private var pixAfter = IntArray(0)
    private val patchSource: () -> LiveSegment? = patch@{
        if (pendingDiffs.isEmpty()) return@patch null
        val first = pendingDiffs[0]
        val bounds = Rect(first.x, first.y, first.x + first.bitmap.width, first.y + first.bitmap.height)
        for (d in pendingDiffs) bounds.union(d.x, d.y, d.x + d.bitmap.width, d.y + d.bitmap.height)
        val bitmap = if (pendingDiffs.size == 1) first.bitmap else {
            // Several batches while a frame rendered: merge, newest on top.
            Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888).also { merged ->
                val c = Canvas(merged)
                for (d in pendingDiffs) c.drawBitmap(d.bitmap, (d.x - bounds.left).toFloat(), (d.y - bounds.top).toFloat(), null)
            }
        }
        pendingDiffs.clear()
        val l = bounds.left.toFloat(); val t = bounds.top.toFloat()
        LiveSegment(l, t, l, t, bounds.right.toFloat(), bounds.bottom.toFloat(), 0f, 0, false, patchEventMs, false, bitmap)
    }

    /** Redraws [region] in the cache and queues the pixels that changed. @return the redrawn rect. */
    private fun redrawAndDiff(region: Bounds, eventUptimeMs: Long): Rect {
        val bmp = cache.bitmap ?: return cache.redrawRegion(viewport, background, strokes, region)
        val r = viewport.toViewRect(region)
        if (r.isEmpty || !r.intersect(0, 0, bmp.width, bmp.height)) return cache.redrawRegion(viewport, background, strokes, region)
        val w = r.width()
        val h = r.height()
        if (pixBefore.size < w * h) {
            pixBefore = IntArray(w * h)
            pixAfter = IntArray(w * h)
        }
        bmp.getPixels(pixBefore, 0, w, r.left, r.top, w, h)
        val dirty = cache.redrawRegion(viewport, background, strokes, region)
        bmp.getPixels(pixAfter, 0, w, r.left, r.top, w, h)
        var minX = w; var minY = h; var maxX = -1; var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (pixBefore[row + x] != pixAfter[row + x]) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return dirty
        val dw = maxX - minX + 1
        val dh = maxY - minY + 1
        val out = IntArray(dw * dh)
        for (y in 0 until dh) {
            val row = (y + minY) * w + minX
            for (x in 0 until dw) {
                val a = pixAfter[row + x]
                out[y * dw + x] = if (a != pixBefore[row + x]) a else 0
            }
        }
        if (pendingDiffs.isEmpty()) patchEventMs = eventUptimeMs
        pendingDiffs += PixelDiff(Bitmap.createBitmap(out, dw, dh, Bitmap.Config.ARGB_8888), r.left + minX, r.top + minY)
        return dirty
    }

    private var lassoX = FloatArray(256)
    private var lassoY = FloatArray(256)
    private var lassoCount = 0

    // Predicted pen positions (page coords) drawn ahead of the live stroke; never committed.
    private val predX = FloatArray(8)
    private val predY = FloatArray(8)
    private var predCount = 0
    // View coords of the newest pen sample and of where the drawn live stroke currently ends.
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var lastRawT = 0L
    private var lastLiveEndX = 0f
    private var lastLiveEndY = 0f
    private val predictionPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /**
     * Writing session (front-buffered modes): finished strokes stay on the live-ink layer while the
     * student keeps writing; the canvas view is redrawn and the layer cleared only after a pause.
     * Redrawing per stroke (as before) made two extra E-Ink updates between strokes that competed
     * with the next stroke's ink. Non-null = committed ink not yet shown by the canvas view.
     */
    private var sessionDirty: Rect? = null
    private val sessionSyncRunnable = Runnable { endWritingSession("pen idle") }

    private val segBuf = FloatArray(StrokeRenderer.SEGMENT_FIELDS)
    private val lassoPath = Path()
    private val overlayPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
    }

    // ---------------------------------------------------------------- binding

    fun onSizeChanged(width: Int, height: Int) {
        viewport.layout(width, height, marginPx)
        cache.resize(width, height)
        val s = viewport.scale
        overlayPaint.strokeWidth = 1.5f / s
        overlayPaint.pathEffect = DashPathEffect(floatArrayOf(8f / s, 6f / s), 0f)
        onViewportChanged?.invoke(viewport)
        if (pageKey != null) {
            rebuildAll("layout ${width}x$height")
            eink.requestFullRefresh(host, "layout changed")
        }
    }

    /** Reconciles the canvas with ViewModel state. Cheap when nothing changed. */
    fun bind(
        pageKey: String,
        background: PageBackground,
        strokes: List<Stroke>,
        strokesVersion: Long,
        selectedIds: Set<String>,
        settings: EditorSettings,
    ) {
        this.settings = settings
        input.fingerDrawingEnabled = settings.fingerDrawingEnabled
        input.predictionHorizonMs = if (settings.motionPrediction) settings.predictionMs else 0
        eink.autoFullRefreshEvery = settings.autoFullRefreshEvery
        FrontBufferDamage.enabled = settings.smallDamage
        val antiAlias = !settings.fastInk
        if (renderer.antiAlias != antiAlias) {
            renderer.antiAlias = antiAlias
            predictionPaint.isAntiAlias = antiAlias
            if (pageKey == this.pageKey && this.pageKey != null) {
                rebuildAll("ink style changed")
                eink.requestFullRefresh(host, "ink style changed")
            }
        }

        if (pageKey != this.pageKey || background != this.background) {
            if (input.isStrokeActive) input.cancel("page changed")
            this.pageKey = pageKey
            this.background = background
            this.strokes = strokes
            localVersion = strokesVersion
            rebuildAll("page opened")
            eink.requestFullRefresh(host, "page opened")
        } else if (strokes !== this.strokes && strokesVersion >= localVersion) {
            // Older lists are the ViewModel's echo of an edit this canvas has since built on
            // (it arrives a frame late during a fast erase). Diffing against one would roll the
            // page back, redraw whole strokes and, for long ones, flash the full screen.
            applyDiff(strokes, "model update")
        }
        if (selectedIds != this.selectedIds) setSelection(selectedIds)
    }

    // The selection frame, handles and action bar are drawn by the Compose layer above the canvas.
    private fun setSelection(ids: Set<String>) {
        if (transformActive && ids != selectedIds) cancelSelectionTransform()
        selectedIds = ids
    }

    private fun selectionBounds(): Bounds =
        Bounds.unionOf(strokes.filter { it.id in selectedIds }.map { it.bounds })

    // ---------------------------------------------------------------- selection transform

    /** Shows the selection moved by [t] (page units) without changing any stroke yet. */
    fun previewSelectionTransform(t: Affine) {
        if (selectedIds.isEmpty() || viewport.viewWidth == 0) return
        if (!transformActive) {
            endWritingSession("selection transform")
            transformActive = true
            val region = selectionBounds()
            if (!region.isEmpty) {
                val dirty = cache.redrawRegion(viewport, background, strokes.filter { it.id !in selectedIds }, region)
                eink.onRegionUpdated(host, dirty, "selection lifted")
            }
        }
        transformMatrix.setValues(t.toArray9())
        host.invalidateCanvas()
    }

    /** Applies [t] to the selected strokes and reports them to the ViewModel (one undo step). */
    fun commitSelectionTransform(t: Affine) {
        if (selectedIds.isEmpty() || t.isIdentity) {
            cancelSelectionTransform()
            return
        }
        val now = System.currentTimeMillis()
        val updated = ArrayList<Stroke>(selectedIds.size)
        var region = Bounds.EMPTY
        strokes = strokes.map { s ->
            if (s.id !in selectedIds) s
            else StrokeTransform.apply(s, t, now).also {
                updated += it
                region = region.union(s.bounds).union(it.bounds)
            }
        }
        transformActive = false
        redrawChanged(region, "selection transformed")
        listener?.let { it.onStrokesTransformed(updated); localVersion = it.documentVersion }
    }

    /** Puts the selection back where it was. */
    fun cancelSelectionTransform() {
        if (!transformActive) return
        transformActive = false
        redrawChanged(selectionBounds(), "selection transform cancelled")
    }

    private fun redrawChanged(region: Bounds, reason: String) {
        if (region.area > LARGE_CHANGE_FRACTION * PageSpec.WIDTH * PageSpec.HEIGHT) {
            rebuildAll(reason)
            eink.requestFullRefresh(host, reason)
        } else if (!region.isEmpty) {
            val dirty = cache.redrawRegion(viewport, background, strokes, region)
            eink.onRegionUpdated(host, dirty, reason)
        }
        host.invalidateCanvas()
    }

    private fun rebuildAll(reason: String) {
        endWritingSession(reason)
        if (viewport.viewWidth == 0) return
        val ms = cache.redrawAll(viewport, background, strokes)
        perf.onCacheRebuilt(ms, reason)
        host.invalidateCanvas()
    }

    /** Id-based diff between what is rasterised and [newList]; redraws only what changed. */
    private fun applyDiff(newList: List<Stroke>, reason: String) {
        val old = strokes
        val common = minOf(old.size, newList.size)
        var prefix = 0
        while (prefix < common && old[prefix] == newList[prefix]) prefix++

        if (prefix == old.size && newList.size == old.size) {
            // Nothing changed (e.g. the ViewModel echoing a stroke the canvas already drew).
            // No redraw: it would be an extra E-Ink update in the middle of writing.
            strokes = newList
            return
        }
        // A real document change must be visible in the canvas, not hidden under the live layer.
        endWritingSession(reason)
        cancelSelectionTransform()
        strokes = newList
        if (prefix == old.size) {
            // Pure append (e.g. redo of a stroke): draw just the new strokes.
            var dirty: Rect? = null
            for (i in prefix until newList.size) {
                val r = cache.appendStroke(viewport, newList[i])
                dirty = dirty?.apply { union(r) } ?: Rect(r)
            }
            dirty?.let { eink.onRegionUpdated(host, it, "$reason: +${newList.size - prefix}") }
        } else {
            // Strokes compare by id + modifiedAt, so a moved stroke (same id) counts as changed
            // and both where it was and where it is now get redrawn.
            val oldSet = HashSet(old)
            val newSet = HashSet(newList)
            var region = Bounds.EMPTY
            var changed = 0
            for (s in old) if (s !in newSet) { region = region.union(s.bounds); changed++ }
            for (s in newList) if (s !in oldSet) { region = region.union(s.bounds); changed++ }
            if (changed == 0) {
                // Same strokes, different order: re-render everything they cover.
                for (i in prefix until newList.size) region = region.union(newList[i].bounds)
            }
            val pageArea = PageSpec.WIDTH * PageSpec.HEIGHT
            if (region.area > LARGE_CHANGE_FRACTION * pageArea) {
                rebuildAll("$reason: large change")
                eink.requestFullRefresh(host, "$reason: $changed strokes changed")
            } else if (!region.isEmpty) {
                val dirty = cache.redrawRegion(viewport, background, strokes, region)
                eink.onRegionUpdated(host, dirty, "$reason: $changed changed")
            }
        }
        if (selectedIds.isNotEmpty()) {
            val alive = newList.mapTo(HashSet(newList.size)) { it.id }
            setSelection(selectedIds.filterTo(HashSet()) { it in alive })
        }
        host.invalidateCanvas()
    }

    // ---------------------------------------------------------------- input callbacks

    override fun onStrokeBegin(sample: StylusInputAdapter.InputSample, eraserRequested: Boolean, toolType: Int) {
        if (pageKey == null || viewport.viewWidth == 0) return
        // Text tool: taps are handled by the text layer above the canvas; never ink.
        if (settings.tool == EditorTool.TEXT && !eraserRequested) return
        lastRawX = sample.x
        lastRawY = sample.y
        lastRawT = sample.uptimeMs
        val px = viewport.toPageX(sample.x)
        val py = viewport.toPageY(sample.y)
        mode = when {
            eraserRequested || settings.tool == EditorTool.ERASER -> Mode.ERASE
            settings.tool == EditorTool.LASSO -> Mode.LASSO
            else -> Mode.DRAW
        }
        if (mode == Mode.DRAW) {
            // Keep writing on the live layer: postpone the session sync.
            host.view.removeCallbacks(sessionSyncRunnable)
        } else {
            // Eraser too: its patches are copies of the canvas, so the live-layer ink (drawn by the
            // overlay's own renderer, never pixel-identical to the canvas) must go first, or every
            // patch visibly changes all the ink in its rectangle (blinking, leftover residue).
            endWritingSession("tool ${mode.name.lowercase()}")
        }
        // Writing, erasing or a new lasso outside the selection frame drops the selection.
        if (selectedIds.isNotEmpty()) {
            cancelSelectionTransform()
            setSelection(emptySet())
            listener?.onSelectionChanged(emptySet())
        }
        if (StylusInputAdapter.isStylus(toolType)) lastPenSeenMs = SystemClock.uptimeMillis()
        if (mode == Mode.DRAW || mode == Mode.LASSO) startHold(sample.x, sample.y, fromPen = true)
        CpuBoost.boost()
        eink.onPenDown(host)
        perf.onStrokeStarted(
            tool = if (mode == Mode.ERASE) "eraser" else settings.tool.name.lowercase(),
            mode = PerformanceMonitor.toolName(toolType),
        )
        when (mode) {
            Mode.DRAW -> {
                val brush = settings.tool.brush ?: BrushType.PEN
                val b = StrokeBuilder(
                    brush = brush,
                    color = StrokeStyle.defaultColor(brush),
                    baseWidth = settings.widthFor(brush),
                    usesPressure = settings.pressureEnabled && StylusInputAdapter.isStylus(toolType),
                    startUptimeMs = sample.uptimeMs,
                    createdAtEpochMs = System.currentTimeMillis(),
                )
                b.add(px, py, sample.pressure, sample.tilt, sample.orientation, sample.uptimeMs)
                builder = b
                emitLiveSegment(b, 0, sample.uptimeMs)
            }
            Mode.ERASE -> {
                strokesErasedThisGesture = 0
                eraserX = px
                eraserY = py
                listener?.onEraseStarted()
                eraseTo(px, py)
            }
            Mode.LASSO -> {
                lassoCount = 0
                addLassoPoint(px, py)
            }
            Mode.NONE -> Unit
        }
    }

    override fun onStrokeSample(sample: StylusInputAdapter.InputSample) {
        if (holdFromPen && movedBeyondSlop(sample.x, sample.y)) stopHold()
        lastRawX = sample.x
        lastRawY = sample.y
        lastRawT = sample.uptimeMs
        val px = viewport.toPageX(sample.x)
        val py = viewport.toPageY(sample.y)
        when (mode) {
            Mode.DRAW -> {
                val b = builder ?: return
                if (b.add(px, py, sample.pressure, sample.tilt, sample.orientation, sample.uptimeMs)) {
                    emitLiveSegment(b, b.size - 1, sample.uptimeMs)
                }
            }
            Mode.ERASE -> eraseTo(px, py)
            Mode.LASSO -> addLassoPoint(px, py)
            Mode.NONE -> Unit
        }
    }

    override fun onPrediction(xs: FloatArray, ys: FloatArray, count: Int) {
        host.frontBuffer?.let { fb ->
            fb.setPrediction(livePrediction(xs, ys, count))
            return
        }
        if (mode != Mode.DRAW || host.motionEventInk != null) {
            predCount = 0
            return
        }
        for (i in 0 until count) {
            predX[i] = viewport.toPageX(xs[i])
            predY[i] = viewport.toPageY(ys[i])
        }
        predCount = count
    }

    /**
     * The front-buffer tail: from where the drawn stroke ends (the smoothed curve stops halfway to
     * the newest sample), through the newest sample, to the predicted points. Same colour and the
     * current width, so it reads as the stroke itself.
     */
    private fun livePrediction(xs: FloatArray, ys: FloatArray, count: Int): LivePrediction? {
        val b = builder
        if (count == 0 || mode != Mode.DRAW || b == null || b.size == 0 || b.brush == BrushType.HIGHLIGHTER) return null
        val px = FloatArray(count + 2)
        val py = FloatArray(count + 2)
        px[0] = lastLiveEndX; py[0] = lastLiveEndY
        px[1] = lastRawX; py[1] = lastRawY
        for (i in 0 until count) {
            px[i + 2] = xs[i]
            py[i + 2] = ys[i]
        }
        return LivePrediction(px, py, b.width(b.size - 1) * viewport.scale, b.color, renderer.antiAlias)
    }

    override fun onPenNear() {
        lastPenSeenMs = SystemClock.uptimeMillis()
        if (pageKey == null) return
        CpuBoost.boost()
        host.frontBuffer?.warmUp()
    }

    override fun onRawEvent(event: MotionEvent, pointerId: Int, phase: StylusInputAdapter.RawPhase) {
        val sink = host.motionEventInk ?: return
        when (phase) {
            StylusInputAdapter.RawPhase.DOWN -> {
                val b = builder
                if (mode != Mode.DRAW || b == null) return
                sink.begin(
                    event, pointerId,
                    color = b.color,
                    widthPx = b.baseWidth * viewport.scale,
                    pressure = b.usesPressure,
                    highlighter = b.brush == BrushType.HIGHLIGHTER,
                )
                motionInkActive = true
            }
            StylusInputAdapter.RawPhase.MOVE -> if (motionInkActive) sink.move(event, pointerId)
            StylusInputAdapter.RawPhase.UP -> if (motionInkActive) {
                motionInkActive = false
                sink.end(event, pointerId)
            }
        }
    }

    override fun onBatchProcessed(eventUptimeMs: Long) {
        if (mode == Mode.ERASE) flushErase(eventUptimeMs)
        // Runs after pen-up too (mode is NONE by then) so the stroke's last segment is drawn.
        host.frontBuffer?.flush()
        if (mode == Mode.NONE) return
        // Front-buffered strokes are measured on the render thread instead.
        if (mode == Mode.DRAW && liveInkExternal) return
        // The eraser invalidates the canvas itself, only when something was erased.
        if (mode == Mode.ERASE) return
        perf.markInputPending(eventUptimeMs)
        host.invalidateCanvas()
    }

    override fun onStrokeEnd() {
        if (holdFromPen) stopHold()
        when (mode) {
            Mode.DRAW -> commitStroke()
            Mode.ERASE -> {
                flushErase(lastRawT)
                perf.onStrokeFinished(strokesErasedThisGesture)
                listener?.onEraseFinished()
            }
            Mode.LASSO -> {
                val ids = LassoSelector.select(strokes, lassoX, lassoY, lassoCount)
                lassoCount = 0
                perf.onStrokeFinished(0)
                setSelection(ids)
                listener?.onSelectionChanged(ids)
            }
            Mode.NONE -> Unit
        }
        mode = Mode.NONE
        predCount = 0
        eink.onPenUp(host)
        // During a writing session the live layer already shows the ink; redraw at session end.
        if (sessionDirty == null) host.invalidateCanvas()
    }

    override fun onStrokeCancel(reason: String) {
        if (holdFromPen) stopHold()
        when (mode) {
            // The live stroke was never rasterised, so dropping it leaves no marks.
            Mode.DRAW -> {
                builder = null
                // Cancelling wipes the whole live layer, so earlier session strokes go to the canvas first.
                endWritingSession("stroke cancelled")
                host.frontBuffer?.cancelLive()
                if (motionInkActive) host.motionEventInk?.cancel()
                motionInkActive = false
            }
            Mode.ERASE -> {
                flushErase(lastRawT)
                listener?.onEraseFinished()
            }
            Mode.LASSO -> lassoCount = 0
            Mode.NONE -> Unit
        }
        mode = Mode.NONE
        predCount = 0
        perf.onStrokeCancelled(reason)
        eink.onPenUp(host)
        host.invalidateCanvas()
    }

    private fun commitStroke() {
        val b = builder ?: return
        builder = null
        if (b.finish()) emitLiveSegment(b, b.size - 1, lastRawT)
        if (b.size == 0) return
        emitLiveTail(b)
        val stroke = b.build(UUID.randomUUID().toString())
        strokes = strokes + stroke
        val dirty = cache.appendStroke(viewport, stroke)
        val fb = host.frontBuffer
        if (fb != null && stroke.brush != BrushType.HIGHLIGHTER) {
            // Live layer keeps showing it; the canvas catches up when the pen pauses.
            sessionDirty = sessionDirty?.apply { union(dirty) } ?: Rect(dirty)
            host.view.removeCallbacks(sessionSyncRunnable)
            host.view.postDelayed(sessionSyncRunnable, SESSION_IDLE_MS)
        } else {
            // The live highlighter is an opaque stand-in colour: show the real one right away.
            endWritingSession("highlighter")
            fb?.clearAfterCommit()
            eink.onRegionUpdated(host, dirty, "stroke")
        }
        perf.onStrokeFinished(stroke.pointCount)
        listener?.let { it.onStrokeCompleted(stroke); localVersion = it.documentVersion }
    }

    /**
     * Shows all session strokes through the canvas view and clears the live layer once that has
     * been drawn. Called after a pen pause and before anything that changes or flashes the canvas.
     */
    fun endWritingSession(reason: String) {
        host.view.removeCallbacks(sessionSyncRunnable)
        val dirty = sessionDirty ?: return
        sessionDirty = null
        host.frontBuffer?.clearAfterCommit()
        eink.onRegionUpdated(host, dirty, "strokes ($reason)")
        host.invalidateCanvas()
    }

    /**
     * Cuts away only the ink under the eraser; touched strokes are replaced by their remains.
     * Updates the stroke list per sample; redrawing and reporting happen once per input batch
     * ([flushErase]).
     */
    private fun eraseTo(px: Float, py: Float) {
        val x0 = eraserX
        val y0 = eraserY
        eraserX = px
        eraserY = py
        var rep: HashMap<String, List<Stroke>>? = null
        val now = System.currentTimeMillis()
        for (s in strokes) {
            val r = StrokeEraser.erase(s, x0, y0, px, py, settings.eraserRadius, { UUID.randomUUID().toString() }, now)
                ?: continue
            (rep ?: HashMap<String, List<Stroke>>().also { rep = it })[s.id] = r.pieces
            eraseRegion = eraseRegion.union(r.dirty)
            // Compose with earlier cuts of this batch, keyed by the stroke the ViewModel knows.
            val origin = pieceOrigin[s.id]
            if (origin == null) {
                eraseReplacements[s.id] = r.pieces
                strokesErasedThisGesture++
            } else {
                eraseReplacements[origin] = eraseReplacements.getValue(origin).flatMap { if (it.id == s.id) r.pieces else listOf(it) }
            }
            for (piece in r.pieces) pieceOrigin[piece.id] = origin ?: s.id
        }
        val changes = rep ?: return
        val newList = ArrayList<Stroke>(strokes.size + changes.size)
        for (s in strokes) {
            val pieces = changes[s.id]
            if (pieces == null) newList.add(s) else newList.addAll(pieces)
        }
        strokes = newList
    }

    /** Shows this batch's erasing and reports it to the ViewModel. */
    private fun flushErase(eventUptimeMs: Long) {
        if (eraseReplacements.isEmpty()) return
        val region = eraseRegion
        eraseRegion = Bounds.EMPTY
        if (region.area > LARGE_CHANGE_FRACTION * PageSpec.WIDTH * PageSpec.HEIGHT) {
            endWritingSession("large erase")
            rebuildAll("erase: large change")
            eink.requestFullRefresh(host, "erase: large change")
        } else if (!region.isEmpty) {
            val fb = host.frontBuffer
            val dirty = if (fb != null) redrawAndDiff(region, eventUptimeMs)
                else cache.redrawRegion(viewport, background, strokes, region)
            if (fb != null && !dirty.isEmpty) {
                // Front-buffer latency: put the changed pixels on the live layer; the canvas view
                // catches up when the session syncs.
                fb.setPatchSource(patchSource)
                fb.requestPatch()
                sessionDirty = sessionDirty?.apply { union(dirty) } ?: Rect(dirty)
                host.view.removeCallbacks(sessionSyncRunnable)
                host.view.postDelayed(sessionSyncRunnable, SESSION_IDLE_MS)
            } else {
                endWritingSession("erase")
                eink.onRegionUpdated(host, dirty, "erase")
                perf.markInputPending(eventUptimeMs)
                host.invalidateCanvas()
            }
        }
        if (selectedIds.isNotEmpty()) {
            val alive = strokes.mapTo(HashSet()) { it.id }
            val kept = selectedIds.filterTo(HashSet()) { it in alive }
            if (kept != selectedIds) setSelection(kept)
        }
        val rep = LinkedHashMap(eraseReplacements)
        eraseReplacements.clear()
        pieceOrigin.clear()
        listener?.let { it.onErased(rep); localVersion = it.documentVersion }
    }

    private fun addLassoPoint(px: Float, py: Float) {
        if (lassoCount == lassoX.size) {
            lassoX = lassoX.copyOf(lassoCount * 2)
            lassoY = lassoY.copyOf(lassoCount * 2)
        }
        lassoX[lassoCount] = px
        lassoY[lassoCount] = py
        lassoCount++
    }

    private fun emitLiveSegment(b: StrokeBuilder, index: Int, uptimeMs: Long) {
        val sink = host.frontBuffer ?: return
        val color = if (b.brush == BrushType.HIGHLIGHTER) LIVE_HIGHLIGHTER_COLOR else b.color
        val s = viewport.scale
        if (index == 0) {
            val x = viewport.toViewX(b.x(0))
            val y = viewport.toViewY(b.y(0))
            sink.renderSegment(LiveSegment(x, y, x, y, x, y, b.width(0) * s, color, true, uptimeMs, renderer.antiAlias))
            lastLiveEndX = x
            lastLiveEndY = y
            return
        }
        StrokeRenderer.segmentGeometry(b, index, segBuf)
        sink.renderSegment(
            LiveSegment(
                viewport.toViewX(segBuf[0]), viewport.toViewY(segBuf[1]),
                viewport.toViewX(segBuf[2]), viewport.toViewY(segBuf[3]),
                viewport.toViewX(segBuf[4]), viewport.toViewY(segBuf[5]),
                segBuf[6] * s, color, false, uptimeMs, renderer.antiAlias,
            )
        )
        lastLiveEndX = viewport.toViewX(segBuf[4])
        lastLiveEndY = viewport.toViewY(segBuf[5])
    }

    /**
     * Live segments end halfway to the newest point; at pen-up draw the last half on the live
     * layer too, since the canvas only takes over when the writing session ends.
     */
    private fun emitLiveTail(b: StrokeBuilder) {
        val sink = host.frontBuffer ?: return
        if (b.size < 2) return
        StrokeRenderer.tailGeometry(b, segBuf)
        val color = if (b.brush == BrushType.HIGHLIGHTER) LIVE_HIGHLIGHTER_COLOR else b.color
        sink.renderSegment(
            LiveSegment(
                viewport.toViewX(segBuf[0]), viewport.toViewY(segBuf[1]),
                viewport.toViewX(segBuf[2]), viewport.toViewY(segBuf[3]),
                viewport.toViewX(segBuf[4]), viewport.toViewY(segBuf[5]),
                segBuf[6] * viewport.scale, color, false, lastRawT, renderer.antiAlias,
            )
        )
    }

    // ---------------------------------------------------------------- long press

    /** Pen hovering: a finger touching now is most likely the writing hand resting on the screen. */
    fun notePenHover() {
        lastPenSeenMs = SystemClock.uptimeMillis()
    }

    /**
     * Finger touches that do not write (finger drawing off). Watches for a finger held still;
     * the event still goes to [input] afterwards, which ignores it.
     */
    fun onFingerTouch(event: MotionEvent) {
        if (input.fingerDrawingEnabled) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val i = event.actionIndex
                if (event.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) return
                holdFingerId = event.getPointerId(i)
                startHold(event.getX(i), event.getY(i), fromPen = false)
            }
            // A second finger (pinch, palm) is not a long press.
            MotionEvent.ACTION_POINTER_DOWN -> if (!holdFromPen) stopHold()
            MotionEvent.ACTION_MOVE -> if (!holdFromPen && holdFingerId >= 0) {
                val i = event.findPointerIndex(holdFingerId)
                if (i < 0 || movedBeyondSlop(event.getX(i), event.getY(i))) stopHold()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!holdFromPen) stopHold()
        }
    }

    private fun startHold(x: Float, y: Float, fromPen: Boolean) {
        if (onLongPress == null || pageKey == null) return
        host.view.removeCallbacks(holdRunnable)
        holdX = x
        holdY = y
        holdFromPen = fromPen
        val delay = if (fromPen) PEN_HOLD_MS else ViewConfiguration.getLongPressTimeout().toLong()
        host.view.postDelayed(holdRunnable, delay)
    }

    private fun stopHold() {
        host.view.removeCallbacks(holdRunnable)
        holdFromPen = false
        holdFingerId = -1
    }

    private fun movedBeyondSlop(x: Float, y: Float): Boolean {
        val dx = x - holdX
        val dy = y - holdY
        return dx * dx + dy * dy > holdSlopPx * holdSlopPx
    }

    private fun onHoldTimeout() {
        val fromPen = holdFromPen
        holdFromPen = false
        holdFingerId = -1
        val callback = onLongPress ?: return
        val px = viewport.toPageX(holdX)
        val py = viewport.toPageY(holdY)
        if (px < 0f || py < 0f || px > PageSpec.WIDTH || py > PageSpec.HEIGHT) return
        if (fromPen) {
            if (mode != Mode.DRAW && mode != Mode.LASSO) return
            if (penHoldAllowed?.invoke(px, py) != true) return
            // Drop the dot the pen made: a cancelled stroke leaves no marks.
            input.cancel("long press")
        } else {
            // Writing hand resting on the glass, or the pen is busy: not a long press.
            if (input.isStrokeActive || SystemClock.uptimeMillis() - lastPenSeenMs < PEN_RECENT_MS) return
        }
        callback(px, py)
    }

    // ---------------------------------------------------------------- drawing

    private fun drawPrediction(canvas: Canvas, b: StrokeBuilder) {
        if (predCount == 0 || b.size == 0 || b.brush == BrushType.HIGHLIGHTER) return
        val last = b.size - 1
        predictionPaint.color = b.color
        predictionPaint.strokeWidth = b.width(last)
        var px = b.x(last)
        var py = b.y(last)
        for (i in 0 until predCount) {
            canvas.drawLine(px, py, predX[i], predY[i], predictionPaint)
            px = predX[i]
            py = predY[i]
        }
    }

    fun draw(canvas: Canvas) {
        cache.bitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        canvas.save()
        canvas.concat(viewport.pageToView)
        if (!liveInkExternal) builder?.let { b ->
            renderer.drawStroke(canvas, b)
            drawPrediction(canvas, b)
        }

        if (transformActive) {
            canvas.save()
            canvas.concat(transformMatrix)
            for (s in strokes) if (s.id in selectedIds) renderer.drawStroke(canvas, s)
            canvas.restore()
        }
        if (lassoCount > 1) {
            lassoPath.reset()
            lassoPath.moveTo(lassoX[0], lassoY[0])
            for (i in 1 until lassoCount) lassoPath.lineTo(lassoX[i], lassoY[i])
            canvas.drawPath(lassoPath, overlayPaint)
        }
        // No eraser circle: a cursor that follows the pen forces a canvas redraw and a panel update
        // per pen move, which is what made erasing feel slow.
        canvas.restore()
    }

    private companion object {
        /** Above this share of the page, a region update becomes a full refresh. */
        const val LARGE_CHANGE_FRACTION = 0.5f
        /** Opaque stand-in for the translucent highlighter in the incremental front buffer. */
        const val LIVE_HIGHLIGHTER_COLOR = 0xFFC8C8C8.toInt()
        /**
         * Pen-up pause after which the canvas view takes over the session's strokes. Longer than
         * the pauses of slow writing, so the sync (a canvas redraw plus an erase frame on the live
         * layer) rarely lands on the start of the next stroke.
         */
        const val SESSION_IDLE_MS = 1500L
        /** Pen held still this long at the start of a stroke = long press. */
        const val PEN_HOLD_MS = 650L
        const val HOLD_SLOP_DP = 8f
        /** Finger holds within this long after pen activity are ignored (palm rejection). */
        const val PEN_RECENT_MS = 1000L
    }
}
