package com.example.einkdemo.ui.writing.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.einkdemo.domain.model.PageSpec
import com.example.einkdemo.domain.model.TextBox
import kotlin.math.roundToInt

/** Page-to-view mapping of the canvas (see PageViewport), for placing text over the ink. */
data class ViewportInfo(val scale: Float, val offsetX: Float, val offsetY: Float) {
    fun toViewX(pageX: Float) = pageX * scale + offsetX
    fun toViewY(pageY: Float) = pageY * scale + offsetY
}

/**
 * Typed text over the handwriting canvas, plus the long-press "Paste" popup.
 *
 * Unselected boxes take no input, so the pen keeps writing over them; a box is picked with a
 * long press (handled by the canvas). While one is selected, a tap anywhere else deselects it.
 * Moves, resizes and edits are previewed locally and reported once, when the gesture ends.
 */
@Composable
fun TextBoxLayer(
    boxes: List<TextBox>,
    selectedId: String?,
    editingId: String?,
    viewport: ViewportInfo,
    pasteAt: Offset?,
    /** Text tool: taps on the page go to [onBackgroundTap] instead of the pen canvas. */
    textToolActive: Boolean,
    /** Pastes clipboard text; null when the clipboard has none. */
    onPaste: (() -> Unit)?,
    /** Pastes copied ink; null when there is none. */
    onPasteInk: (() -> Unit)?,
    onDismissPaste: () -> Unit,
    /** Tap outside the selected box (or anywhere with the Text tool), in page units. */
    onBackgroundTap: (pageX: Float, pageY: Float) -> Unit,
    onStartEdit: (String) -> Unit,
    onEndEdit: () -> Unit,
    onUpdate: (TextBox) -> Unit,
    onCut: (String) -> Unit,
    onCopy: (String) -> Unit,
    onDelete: (String) -> Unit,
    onMeasured: (id: String, pageHeight: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var layerSize by remember { mutableStateOf(IntSize.Zero) }
    // Commits the open editor's text; called before anything that closes it, so the text is
    // saved while the box (or draft) still exists in the ViewModel.
    val pendingCommit = remember { CommitHolder() }
    Box(modifier.fillMaxSize().onSizeChanged { layerSize = it }) {
        for (box in boxes) {
            if (box.id == selectedId) continue
            StaticTextBox(box, viewport, density, onMeasured)
        }

        val selected = boxes.firstOrNull { it.id == selectedId }
        if (selected != null || pasteAt != null || textToolActive) {
            // Tap outside: finish editing / close the popup / (Text tool) place or open a box.
            // Also keeps the pen from writing under the open popup or selection.
            val currentPasteAt by rememberUpdatedState(pasteAt)
            val currentVp by rememberUpdatedState(viewport)
            val currentOnBackgroundTap by rememberUpdatedState(onBackgroundTap)
            val currentOnDismissPaste by rememberUpdatedState(onDismissPaste)
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures { p ->
                            if (currentPasteAt != null) {
                                currentOnDismissPaste()
                            } else {
                                pendingCommit.commit()
                                val vp = currentVp
                                currentOnBackgroundTap((p.x - vp.offsetX) / vp.scale, (p.y - vp.offsetY) / vp.scale)
                            }
                        }
                    }
            )
        }
        if (selected != null) {
            SelectedTextBox(
                box = selected,
                editing = editingId == selected.id,
                viewport = viewport,
                density = density,
                layerSize = layerSize,
                tapToEdit = textToolActive,
                pendingCommit = pendingCommit,
                onStartEdit = { onStartEdit(selected.id) },
                onEndEdit = {
                    pendingCommit.commit()
                    onEndEdit()
                },
                onUpdate = onUpdate,
                onCut = { pendingCommit.commit(); onCut(selected.id) },
                onCopy = { pendingCommit.commit(); onCopy(selected.id) },
                onDelete = { onDelete(selected.id) },
                onMeasured = onMeasured,
            )
        }
        if (pasteAt != null) PastePopup(pasteAt, viewport, density, layerSize, onPaste, onPasteInk)
    }
}

/** Lets the layer commit the open editor's text before it closes it. */
private class CommitHolder {
    var action: (() -> Unit)? = null
    fun commit() { action?.invoke() }
}

private val TextColor = Color.Black
internal val FrameShape = RoundedCornerShape(6.dp)

private fun Density.textStyle(box: TextBox, scale: Float) =
    TextStyle(color = TextColor, fontSize = (box.fontSize * scale).toSp())

private fun Density.pxToDp(px: Float): Dp = px.toDp()

@Composable
private fun StaticTextBox(box: TextBox, vp: ViewportInfo, density: Density, onMeasured: (String, Float) -> Unit) {
    with(density) {
        Box(
            Modifier
                .offset { IntOffset(vp.toViewX(box.x).roundToInt(), vp.toViewY(box.y).roundToInt()) }
                .width(pxToDp(box.width * vp.scale))
                .heightIn(min = pxToDp(box.height * vp.scale))
                .onSizeChanged { onMeasured(box.id, it.height / vp.scale) }
                .padding(pxToDp(TextBox.PADDING * vp.scale))
        ) {
            Text(box.text, style = textStyle(box, vp.scale))
        }
    }
}

@Composable
private fun SelectedTextBox(
    box: TextBox,
    editing: Boolean,
    viewport: ViewportInfo,
    density: Density,
    layerSize: IntSize,
    tapToEdit: Boolean,
    pendingCommit: CommitHolder,
    onStartEdit: () -> Unit,
    onEndEdit: () -> Unit,
    onUpdate: (TextBox) -> Unit,
    onCut: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onMeasured: (String, Float) -> Unit,
) {
    val vp = viewport
    // Geometry and text being changed; reported with onUpdate when the gesture or edit ends.
    var live by remember(box) { mutableStateOf(box) }
    var measuredHeight by remember(box.id) { mutableStateOf(box.height) }
    // Cursor at the end, so tapping a box continues its text.
    var field by remember(box.id, editing) {
        mutableStateOf(TextFieldValue(box.text, TextRange(box.text.length)))
    }
    val currentLive by rememberUpdatedState(live)
    val currentText by rememberUpdatedState(field.text)
    val currentOnUpdate by rememberUpdatedState(onUpdate)

    // Leaving edit mode commits the typed text: explicitly via pendingCommit before the layer
    // closes the editor, and again on dispose as a fallback (a no-op if nothing changed since).
    if (editing) {
        DisposableEffect(box.id) {
            var committed = box.text
            val commit = {
                val t = currentText
                if (t != committed) {
                    committed = t
                    currentOnUpdate(currentLive.copy(text = t))
                }
            }
            pendingCommit.action = commit
            onDispose {
                commit()
                if (pendingCommit.action === commit) pendingCommit.action = null
            }
        }
    }

    val shownHeight = maxOf(live.height, measuredHeight)
    val left = vp.toViewX(live.x)
    val top = vp.toViewY(live.y)
    val widthPx = live.width * vp.scale
    val heightPx = shownHeight * vp.scale

    with(density) {
        // --- the box: text (or editor) inside a dashed frame
        Box(
            Modifier
                .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
                .width(pxToDp(widthPx))
                .heightIn(min = pxToDp(live.height * vp.scale))
                .onSizeChanged {
                    measuredHeight = it.height / vp.scale
                    onMeasured(box.id, measuredHeight)
                }
                .drawBehind {
                    drawRect(
                        Color.Black,
                        style = Stroke(
                            width = 1.5.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                        ),
                    )
                }
                .then(
                    if (editing) Modifier
                    else Modifier.pointerInput(box, vp, tapToEdit) {
                        if (tapToEdit) detectTapGestures(onTap = { onStartEdit() })
                        else detectTapGestures(onDoubleTap = { onStartEdit() })
                    }.moveGesture(vp, { live }, { live = it }, { currentOnUpdate(currentLive) })
                )
                .padding(pxToDp(TextBox.PADDING * vp.scale))
        ) {
            if (editing) {
                val focus = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                val style = textStyle(box, vp.scale)
                BasicTextField(
                    value = field,
                    onValueChange = { field = it },
                    textStyle = style,
                    cursorBrush = SolidColor(Color.Black),
                    modifier = Modifier.focusRequester(focus),
                    decorationBox = { inner ->
                        Box {
                            if (field.text.isEmpty()) Text("Type here", style = style.copy(color = Color.Gray))
                            inner()
                        }
                    },
                )
                LaunchedEffect(Unit) {
                    focus.requestFocus()
                    keyboard?.show()
                }
            } else if (live.text.isEmpty()) {
                Text("Type here", style = textStyle(box, vp.scale).copy(color = Color.Gray))
            } else {
                Text(live.text, style = textStyle(box, vp.scale))
            }
        }

        // --- corner handles (resize)
        val handleTouch = 36.dp.toPx()
        for ((sx, sy) in listOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1)) {
            val cx = if (sx < 0) left else left + widthPx
            val cy = if (sy < 0) top else top + heightPx
            Box(
                Modifier
                    .offset { IntOffset((cx - handleTouch / 2).roundToInt(), (cy - handleTouch / 2).roundToInt()) }
                    .size(36.dp)
                    .pointerInput(box, vp, sx, sy) {
                        detectDragGestures(
                            onDragStart = { live = live.copy(height = maxOf(live.height, measuredHeight)) },
                            onDragEnd = { currentOnUpdate(currentLive) },
                            onDragCancel = { live = box },
                        ) { change, drag ->
                            change.consume()
                            live = resize(live, sx, sy, drag.x / vp.scale, drag.y / vp.scale)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(9.dp).background(Color.White).border(1.dp, Color.Black))
            }
        }

        // --- top grip (move, also while editing)
        val gripW = 40.dp.toPx()
        val gripTouchH = 32.dp.toPx()
        Box(
            Modifier
                .offset { IntOffset((left + widthPx / 2 - gripW / 2).roundToInt(), (top - gripTouchH / 2).roundToInt()) }
                .size(40.dp, 32.dp)
                .moveGesture(vp, { live }, { live = it }, { currentOnUpdate(currentLive) }),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(36.dp, 12.dp)
                    .background(Color.White, RoundedCornerShape(6.dp))
                    .border(1.5.dp, Color.Black, RoundedCornerShape(6.dp))
            )
        }

        // --- action bar above the box (below it when there is no room)
        var barSize by remember { mutableStateOf(IntSize.Zero) }
        val gap = 14.dp.toPx()
        val barX = (left + widthPx / 2 - barSize.width / 2)
            .coerceIn(0f, (layerSize.width - barSize.width).toFloat().coerceAtLeast(0f))
        val above = top - gap - barSize.height
        val barY = if (above >= 0f) above else top + heightPx + gap
        Row(
            Modifier
                .offset { IntOffset(barX.roundToInt(), barY.roundToInt()) }
                .onSizeChanged { barSize = it }
                .background(Color.White, FrameShape)
                .border(1.5.dp, Color.Black, FrameShape)
                .height(44.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BarAction("Cut", onCut)
            BarDivider()
            BarAction("Copy", onCopy)
            BarDivider()
            // Ending edit mode commits the text (see the DisposableEffect above).
            BarAction(if (editing) "Done" else "Edit", if (editing) onEndEdit else onStartEdit)
            BarDivider()
            BarAction("Delete", onDelete)
        }
    }
}

/** Drag to move [get]'s box; [set] previews, [end] commits. Kept inside the page. */
private fun Modifier.moveGesture(
    vp: ViewportInfo,
    get: () -> TextBox,
    set: (TextBox) -> Unit,
    end: () -> Unit,
): Modifier = pointerInput(vp) {
    detectDragGestures(onDragEnd = end) { change, drag ->
        change.consume()
        val b = get()
        set(
            b.copy(
                x = (b.x + drag.x / vp.scale).coerceIn(0f, (PageSpec.WIDTH - b.width).coerceAtLeast(0f)),
                y = (b.y + drag.y / vp.scale).coerceIn(0f, (PageSpec.HEIGHT - b.height).coerceAtLeast(0f)),
            )
        )
    }
}

/** Moves the corner at ([sx], [sy]) (each -1 or 1) by (dx, dy) page units. */
private fun resize(b: TextBox, sx: Int, sy: Int, dx: Float, dy: Float): TextBox {
    var x = b.x
    var y = b.y
    var w = b.width
    var h = b.height
    if (sx < 0) {
        val nx = (x + dx).coerceIn(0f, x + w - TextBox.MIN_WIDTH)
        w += x - nx
        x = nx
    } else {
        w = (w + dx).coerceIn(TextBox.MIN_WIDTH, PageSpec.WIDTH - x)
    }
    if (sy < 0) {
        val ny = (y + dy).coerceIn(0f, y + h - TextBox.MIN_HEIGHT)
        h += y - ny
        y = ny
    } else {
        h = (h + dy).coerceIn(TextBox.MIN_HEIGHT, PageSpec.HEIGHT - y)
    }
    return b.copy(x = x, y = y, width = w, height = h)
}

@Composable
internal fun BarAction(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .clickable(
                role = Role.Button,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp)
            .height(44.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 16.sp, color = Color.Black)
    }
}

@Composable
internal fun BarDivider() {
    Box(Modifier.width(1.dp).height(44.dp).background(Color.Black))
}

@Composable
private fun PastePopup(
    at: Offset,
    vp: ViewportInfo,
    density: Density,
    layerSize: IntSize,
    onPaste: (() -> Unit)?,
    onPasteInk: (() -> Unit)?,
) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    with(density) {
        val gap = 12.dp.toPx()
        val px = vp.toViewX(at.x)
        val py = vp.toViewY(at.y)
        val x = (px - size.width / 2).coerceIn(0f, (layerSize.width - size.width).toFloat().coerceAtLeast(0f))
        val y = (py - gap - size.height).let { if (it < 0f) py + gap else it }
        Row(
            Modifier
                .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
                .onSizeChanged { size = it }
                .background(Color.White, FrameShape)
                .border(1.5.dp, Color.Black, FrameShape),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val both = onPaste != null && onPasteInk != null
            onPasteInk?.let { BarAction(if (both) "Paste ink" else "Paste", it) }
            if (both) BarDivider()
            onPaste?.let { BarAction(if (both) "Paste text" else "Paste", it) }
        }
    }
}
