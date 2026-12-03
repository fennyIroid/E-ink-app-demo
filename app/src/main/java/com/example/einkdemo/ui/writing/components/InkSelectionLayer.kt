package com.example.einkdemo.ui.writing.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.einkdemo.domain.engine.Affine
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.PageSpec
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Frame around lasso-selected ink: drag inside it to move, corner handles scale evenly, side
 * handles stretch one way, the circle on the top edge rotates. An action bar sits above it.
 *
 * Only the frame and its handles take input, so the pen still writes (or lassos) elsewhere.
 * The ink itself is drawn by the canvas: [onPreview] shows it moved while a handle is dragged,
 * [onCommit] applies the change when the drag ends.
 */
@Composable
fun InkSelectionLayer(
    /** Bounds of the selected strokes, page units. */
    bounds: Bounds,
    viewport: ViewportInfo,
    onPreview: (Affine) -> Unit,
    onCommit: (Affine) -> Unit,
    onCancel: () -> Unit,
    onConvert: () -> Unit,
    onCut: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var layerSize by remember { mutableStateOf(IntSize.Zero) }
    // The drag in progress (or just committed, until the new bounds arrive).
    var live by remember(bounds) { mutableStateOf(Affine.IDENTITY) }
    var dragging by remember { mutableStateOf(false) }

    val vp = viewport
    val frame = bounds.inflate(with(density) { FRAME_PAD.toPx() } / vp.scale)
    val currentFrame by rememberUpdatedState(frame)
    val currentBounds by rememberUpdatedState(bounds)
    val currentVp by rememberUpdatedState(vp)
    val currentOnPreview by rememberUpdatedState(onPreview)
    val currentOnCommit by rememberUpdatedState(onCommit)
    val currentOnCancel by rememberUpdatedState(onCancel)

    /** Drag to transform: [build] turns the drag so far (page units) into a transform of the frame. */
    fun Modifier.transformDrag(key: Any, build: (frame: Bounds, dx: Float, dy: Float) -> Affine): Modifier =
        // Keyed on the bounds too: a commit replaces `live`'s state holder (remember(bounds)).
        pointerInput(key, bounds) {
            var total = Offset.Zero
            detectDragGestures(
                onDragStart = {
                    total = Offset.Zero
                    dragging = true
                },
                onDragEnd = {
                    dragging = false
                    val t = live
                    if (t.isIdentity) {
                        live = Affine.IDENTITY
                        currentOnCancel()
                    } else {
                        currentOnCommit(t)
                    }
                },
                onDragCancel = {
                    dragging = false
                    live = Affine.IDENTITY
                    currentOnCancel()
                },
            ) { change, drag ->
                change.consume()
                total += drag
                val s = currentVp.scale
                val t = keepOnPage(build(currentFrame, total.x / s, total.y / s), currentBounds)
                live = t
                currentOnPreview(t)
            }
        }

    Box(modifier.fillMaxSize().onSizeChanged { layerSize = it }) {
        val t = live
        fun view(px: Float, py: Float) = Offset(vp.toViewX(t.mapX(px, py)), vp.toViewY(t.mapY(px, py)))
        val cx = (frame.left + frame.right) / 2f
        val cy = (frame.top + frame.bottom) / 2f
        val handles = listOf(
            Handle.Corner(-1, -1) to view(frame.left, frame.top),
            Handle.Corner(1, -1) to view(frame.right, frame.top),
            Handle.Corner(-1, 1) to view(frame.left, frame.bottom),
            Handle.Corner(1, 1) to view(frame.right, frame.bottom),
            Handle.Side(-1, 0) to view(frame.left, cy),
            Handle.Side(1, 0) to view(frame.right, cy),
            Handle.Side(0, 1) to view(cx, frame.bottom),
        )
        val knob = view(cx, frame.top)

        // --- visuals (no input)
        Canvas(Modifier.fillMaxSize()) {
            val shade = polygon(listOf(
                view(bounds.left, bounds.top), view(bounds.right, bounds.top),
                view(bounds.right, bounds.bottom), view(bounds.left, bounds.bottom),
            ))
            drawPath(shade, SelectionShade)
            val outline = polygon(handles.take(4).map { it.second }.let { listOf(it[0], it[1], it[3], it[2]) })
            drawPath(
                outline, Color.Black,
                style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))),
            )
            val half = HANDLE_SIZE.toPx() / 2f
            for ((_, p) in handles) {
                drawRect(Color.White, Offset(p.x - half, p.y - half), Size(half * 2, half * 2))
                drawRect(Color.Black, Offset(p.x - half, p.y - half), Size(half * 2, half * 2), style = Stroke(1.5.dp.toPx()))
            }
            drawCircle(Color.White, KNOB_RADIUS.toPx(), knob)
            drawCircle(Color.Black, KNOB_RADIUS.toPx(), knob, style = Stroke(1.5.dp.toPx()))
        }

        // --- input: move (whole frame), then handles on top
        val box = t.mapBounds(frame)
        with(density) {
            val l = vp.toViewX(box.left)
            val tp = vp.toViewY(box.top)
            Box(
                Modifier
                    .offset { IntOffset(l.roundToInt(), tp.roundToInt()) }
                    .size((box.width * vp.scale).toDp(), (box.height * vp.scale).toDp())
                    .transformDrag("move") { _, dx, dy -> Affine.translate(dx, dy) }
            )
            val touch = HANDLE_TOUCH.toPx()
            for ((handle, p) in handles) {
                Box(
                    Modifier
                        .offset { IntOffset((p.x - touch / 2).roundToInt(), (p.y - touch / 2).roundToInt()) }
                        .size(HANDLE_TOUCH)
                        .transformDrag(handle) { f, dx, dy -> handle.transform(f, dx, dy) }
                )
            }
            Box(
                Modifier
                    .offset { IntOffset((knob.x - touch / 2).roundToInt(), (knob.y - touch / 2).roundToInt()) }
                    .size(HANDLE_TOUCH)
                    .transformDrag("rotate") { f, dx, dy -> rotation(f, dx, dy) }
            )

            // --- action bar above the frame (below it when there is no room); hidden while dragging
            if (!dragging) {
                var barSize by remember { mutableStateOf(IntSize.Zero) }
                val gap = BAR_GAP.toPx()
                val left = vp.toViewX(box.left)
                val right = vp.toViewX(box.right)
                val top = vp.toViewY(box.top)
                val bottom = vp.toViewY(box.bottom)
                val barX = ((left + right) / 2f - barSize.width / 2f)
                    .coerceIn(0f, (layerSize.width - barSize.width).toFloat().coerceAtLeast(0f))
                val above = top - gap - barSize.height
                val below = bottom + gap
                val barY = when {
                    above >= 0f -> above
                    below + barSize.height <= layerSize.height -> below
                    else -> top + gap
                }
                Row(
                    Modifier
                        .offset { IntOffset(barX.roundToInt(), barY.roundToInt()) }
                        .onSizeChanged { barSize = it }
                        .background(Color.White, FrameShape)
                        .border(1.5.dp, Color.Black, FrameShape)
                        .height(44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BarAction("To text", onConvert)
                    BarDivider()
                    BarAction("Cut", onCut)
                    BarDivider()
                    BarAction("Copy", onCopy)
                    BarDivider()
                    BarAction("Delete", onDelete)
                }
            }
        }
    }
}

private sealed interface Handle {
    fun transform(f: Bounds, dx: Float, dy: Float): Affine

    /** Scales evenly about the opposite corner. */
    data class Corner(val sx: Int, val sy: Int) : Handle {
        override fun transform(f: Bounds, dx: Float, dy: Float): Affine {
            val ax = if (sx < 0) f.right else f.left
            val ay = if (sy < 0) f.bottom else f.top
            val vx = (if (sx < 0) f.left else f.right) - ax
            val vy = (if (sy < 0) f.top else f.bottom) - ay
            // Project the dragged corner onto the diagonal so the aspect ratio is kept.
            val s = ((vx + dx) * vx + (vy + dy) * vy) / (vx * vx + vy * vy)
            val lo = minScale(f)
            val k = s.coerceIn(lo, max(lo, maxScale(f)))
            return Affine.scale(k, k, ax, ay)
        }
    }

    /** Stretches in one direction about the opposite side. */
    data class Side(val sx: Int, val sy: Int) : Handle {
        override fun transform(f: Bounds, dx: Float, dy: Float): Affine {
            if (sx != 0) {
                val ax = if (sx < 0) f.right else f.left
                val k = ((f.width + sx * dx) / f.width).coerceIn(MIN_SIDE / f.width, PageSpec.WIDTH / f.width)
                return Affine.scale(k, 1f, ax, f.top)
            }
            val ay = if (sy < 0) f.bottom else f.top
            val k = ((f.height + sy * dy) / f.height).coerceIn(MIN_SIDE / f.height, PageSpec.HEIGHT / f.height)
            return Affine.scale(1f, k, f.left, ay)
        }
    }
}

/** Rotation about the frame centre by the knob's (top-centre) drag; snaps to upright. */
private fun rotation(f: Bounds, dx: Float, dy: Float): Affine {
    val cx = (f.left + f.right) / 2f
    val cy = (f.top + f.bottom) / 2f
    val start = atan2(f.top - cy, 0f)
    var angle = atan2(f.top + dy - cy, dx) - start
    // Normalise to (-pi, pi] and snap near zero so the ink can be put back straight.
    while (angle > Math.PI) angle -= (2 * Math.PI).toFloat()
    while (angle <= -Math.PI) angle += (2 * Math.PI).toFloat()
    if (abs(angle) < ROTATE_SNAP) angle = 0f
    return Affine.rotate(angle, cx, cy)
}

private fun minScale(f: Bounds) = max(MIN_SIDE / min(f.width, f.height), 0.05f)
private fun maxScale(f: Bounds) = min(PageSpec.WIDTH / f.width, PageSpec.HEIGHT / f.height)

/** Shifts [t] so the transformed [ink] stays on the page (when it fits). */
private fun keepOnPage(t: Affine, ink: Bounds): Affine {
    val m = t.mapBounds(ink)
    val dx = when {
        m.width > PageSpec.WIDTH -> 0f
        m.left < 0f -> -m.left
        m.right > PageSpec.WIDTH -> PageSpec.WIDTH - m.right
        else -> 0f
    }
    val dy = when {
        m.height > PageSpec.HEIGHT -> 0f
        m.top < 0f -> -m.top
        m.bottom > PageSpec.HEIGHT -> PageSpec.HEIGHT - m.bottom
        else -> 0f
    }
    return if (dx == 0f && dy == 0f) t else t.then(Affine.translate(dx, dy))
}

private fun DrawScope.polygon(points: List<Offset>) = Path().apply {
    moveTo(points[0].x, points[0].y)
    for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
    close()
}

/** Light grey on the E-Ink panel; the ink stays readable through it. */
private val SelectionShade = Color(0x26000000)
private val FRAME_PAD: Dp = 16.dp
private val HANDLE_SIZE: Dp = 10.dp
private val HANDLE_TOUCH: Dp = 40.dp
private val KNOB_RADIUS: Dp = 7.dp
private val BAR_GAP: Dp = 28.dp
/** Smallest frame side, page units. */
private const val MIN_SIDE = 24f
private const val ROTATE_SNAP = 0.05f
