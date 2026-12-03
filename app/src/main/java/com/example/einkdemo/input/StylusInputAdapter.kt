package com.example.einkdemo.input

import android.os.Build
import android.view.MotionEvent
import android.view.View
import com.example.einkdemo.diagnostics.PerformanceMonitor

/**
 * Stylus Input Adapter: turns raw [MotionEvent]s into clean stroke callbacks.
 *
 * - Tracks exactly one writing pointer; every other pointer (palm, fingers) is ignored, so a
 *   resting hand never produces ink and never interrupts the pen stroke.
 * - Delivers *all* historical (batched) samples, not just the latest position, so fast
 *   handwriting has no missing segments.
 * - Honours ACTION_CANCEL and FLAG_CANCELED (system palm rejection): the stroke is discarded
 *   and leaves no marks.
 * - Detects the hardware eraser (TOOL_TYPE_ERASER) and the stylus side button.
 * - Requests unbuffered dispatch for the pen so samples arrive without vsync batching.
 *
 * Works in view coordinates; the caller maps them to page coordinates.
 */
class StylusInputAdapter(
    private val callback: Callback,
    private val perf: PerformanceMonitor,
    density: Float,
) {
    interface Callback {
        fun onStrokeBegin(sample: InputSample, eraserRequested: Boolean, toolType: Int)
        fun onStrokeSample(sample: InputSample)
        fun onStrokeEnd()
        fun onStrokeCancel(reason: String)
        /** Called after each MotionEvent batch; the right moment to invalidate once. */
        fun onBatchProcessed(eventUptimeMs: Long)
        /**
         * Predicted future pen positions (view coords) for the active stroke; [count] == 0
         * clears the prediction. Arrays are reused: copy what you need.
         */
        fun onPrediction(xs: FloatArray, ys: FloatArray, count: Int)
        /** The raw event behind a stroke phase, for renderers that consume MotionEvents directly. */
        fun onRawEvent(event: MotionEvent, pointerId: Int, phase: RawPhase)
        /** The pen came into hover range: writing is about to start (~100+ ms ahead). */
        fun onPenNear()
    }

    enum class RawPhase { DOWN, MOVE, UP }

    /** Mutable, reused sample object: no allocation per input point. */
    class InputSample {
        var x = 0f
        var y = 0f
        var pressure = 0f
        var tilt = 0f
        var orientation = 0f
        var uptimeMs = 0L
    }

    /** When false (default) only the EMR pen writes; finger touches are ignored. */
    var fingerDrawingEnabled = false

    /** How far ahead of the pen to predict, in ms (0 = off). */
    var predictionHorizonMs = 0
        set(value) {
            field = value
            if (value <= 0) clearPrediction()
        }
    private val predictionEnabled: Boolean get() = predictionHorizonMs > 0

    private val predictor = StrokePredictor(
        maxDistancePx = MAX_PREDICTION_DP * density,
        minDistancePx = MIN_PREDICTION_DP * density,
    )
    private val predX = FloatArray(MAX_PREDICTED)
    private val predY = FloatArray(MAX_PREDICTED)
    private var hasPrediction = false

    private val sample = InputSample()
    private var activePointerId = NO_POINTER
    private var activeToolType = MotionEvent.TOOL_TYPE_UNKNOWN
    private val palmTouchMajorPx = PALM_TOUCH_MAJOR_DP * density

    val isStrokeActive: Boolean get() = activePointerId != NO_POINTER

    fun onTouchEvent(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> handleDown(view, event, event.actionIndex)
            MotionEvent.ACTION_MOVE -> handleMove(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> handleUp(event, event.actionIndex)
            MotionEvent.ACTION_CANCEL -> if (isStrokeActive) cancel("ACTION_CANCEL (system palm rejection)")
        }
        // Always consume: if a palm lands first we must still receive the pen's POINTER_DOWN.
        return true
    }

    fun onHoverEvent(event: MotionEvent) {
        if (!isStylus(event.getToolType(0))) return
        perf.onHover()
        if (event.actionMasked == MotionEvent.ACTION_HOVER_ENTER && !isStrokeActive) callback.onPenNear()
    }

    private fun handleDown(view: View, event: MotionEvent, index: Int) {
        val toolType = event.getToolType(index)
        val accepted = isAcceptable(event, index, toolType)
        perf.onPointerDown(toolType, event.getPressure(index), event.buttonState, event.getX(index), event.getY(index), accepted)
        if (!accepted) return

        if (isStrokeActive) {
            // A finger stroke in progress is superseded by the pen (it was likely a palm/finger).
            if (!isStylus(activeToolType) && isStylus(toolType)) {
                cancel("finger stroke superseded by stylus")
            } else {
                return
            }
        }

        activePointerId = event.getPointerId(index)
        activeToolType = toolType
        if (isStylus(toolType)) view.requestUnbufferedDispatch(event)

        val eraser = toolType == MotionEvent.TOOL_TYPE_ERASER ||
            (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        fill(event, index, -1)
        predictor.reset()
        predictor.add(sample.x, sample.y, sample.uptimeMs, sample.pressure)
        perf.onSample(sample.pressure, sample.tilt, historical = false)
        callback.onStrokeBegin(sample, eraser, toolType)
        callback.onRawEvent(event, activePointerId, RawPhase.DOWN)
        callback.onBatchProcessed(event.eventTime)
    }

    private fun handleMove(event: MotionEvent) {
        if (!isStrokeActive) return
        val index = event.findPointerIndex(activePointerId)
        if (index < 0) return

        if (!isStylus(activeToolType) && event.getTouchMajor(index) > palmTouchMajorPx) {
            cancel("contact grew to palm size")
            return
        }

        val history = event.historySize
        for (h in 0 until history) {
            fill(event, index, h)
            predictor.add(sample.x, sample.y, sample.uptimeMs, sample.pressure)
            perf.onSample(sample.pressure, sample.tilt, historical = true)
            callback.onStrokeSample(sample)
        }
        fill(event, index, -1)
        predictor.add(sample.x, sample.y, sample.uptimeMs, sample.pressure)
        perf.onSample(sample.pressure, sample.tilt, historical = false)
        callback.onStrokeSample(sample)
        perf.onMoveEvent(history + 1)
        callback.onRawEvent(event, activePointerId, RawPhase.MOVE)
        if (predictionEnabled) publishPrediction()
        callback.onBatchProcessed(event.eventTime)
    }

    private fun publishPrediction() {
        val n = predictor.predict(predictionHorizonMs, predX, predY)
        if (n == 0) return clearPrediction()
        hasPrediction = true
        callback.onPrediction(predX, predY, n)
    }

    private fun clearPrediction() {
        if (!hasPrediction) return
        hasPrediction = false
        callback.onPrediction(predX, predY, 0)
    }

    private fun handleUp(event: MotionEvent, index: Int) {
        if (!isStrokeActive || event.getPointerId(index) != activePointerId) return
        val canceled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (event.flags and MotionEvent.FLAG_CANCELED) != 0
        if (canceled) {
            cancel("FLAG_CANCELED (system palm rejection)")
            return
        }
        fill(event, index, -1)
        callback.onStrokeSample(sample)
        val pointerId = activePointerId
        activePointerId = NO_POINTER
        clearPrediction()
        callback.onStrokeEnd()
        callback.onRawEvent(event, pointerId, RawPhase.UP)
        callback.onBatchProcessed(event.eventTime)
    }

    /** Aborts the current stroke without committing anything. */
    fun cancel(reason: String) {
        if (!isStrokeActive) return
        activePointerId = NO_POINTER
        clearPrediction()
        callback.onStrokeCancel(reason)
    }

    private fun isAcceptable(event: MotionEvent, index: Int, toolType: Int): Boolean = when (toolType) {
        MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> true
        MotionEvent.TOOL_TYPE_MOUSE -> true // desktop/emulator testing only
        MotionEvent.TOOL_TYPE_FINGER, MotionEvent.TOOL_TYPE_UNKNOWN ->
            fingerDrawingEnabled && event.getTouchMajor(index) <= palmTouchMajorPx
        else -> false // any other tool type is never allowed to write
    }

    private fun fill(event: MotionEvent, index: Int, history: Int) {
        if (history < 0) {
            sample.x = event.getX(index)
            sample.y = event.getY(index)
            sample.pressure = event.getPressure(index)
            sample.tilt = event.getAxisValue(MotionEvent.AXIS_TILT, index)
            sample.orientation = event.getOrientation(index)
            sample.uptimeMs = event.eventTime
        } else {
            sample.x = event.getHistoricalX(index, history)
            sample.y = event.getHistoricalY(index, history)
            sample.pressure = event.getHistoricalPressure(index, history)
            sample.tilt = event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, index, history)
            sample.orientation = event.getHistoricalOrientation(index, history)
            sample.uptimeMs = event.getHistoricalEventTime(history)
        }
    }

    companion object {
        private const val NO_POINTER = -1
        private const val MAX_PREDICTED = 8
        /** Longest predicted tail (~6 mm on this panel), so a wrong guess stays small. */
        private const val MAX_PREDICTION_DP = 36f
        /**
         * Shortest tail worth drawing (~1 mm). Slow writing predicts less than this, and redrawing
         * such a tail under the nib every frame stalls the E-Ink update there (see StrokePredictor).
         */
        private const val MIN_PREDICTION_DP = 6f
        /** Finger contacts larger than this are treated as a palm. */
        private const val PALM_TOUCH_MAJOR_DP = 36f

        fun isStylus(toolType: Int) =
            toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER
    }
}
