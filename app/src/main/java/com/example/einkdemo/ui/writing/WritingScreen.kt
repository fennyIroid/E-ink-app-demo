package com.example.einkdemo.ui.writing

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.einkdemo.di.AppContainer
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.EditorTool
import com.example.einkdemo.ui.writing.canvas.InkCanvasContainer
import com.example.einkdemo.ui.writing.components.ClearPageDialog
import com.example.einkdemo.ui.writing.components.DiagnosticsPanel
import com.example.einkdemo.ui.writing.components.InkSelectionLayer
import com.example.einkdemo.ui.writing.components.NotebooksDialog
import com.example.einkdemo.ui.writing.components.RecognitionDialog
import com.example.einkdemo.ui.writing.components.TextBoxLayer
import com.example.einkdemo.ui.writing.components.ViewportInfo
import com.example.einkdemo.ui.writing.components.ToolbarActions
import com.example.einkdemo.ui.writing.components.WritingToolbar

@Composable
fun WritingScreen(viewModel: WritingViewModel, container: AppContainer) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var inkHost by remember { mutableStateOf<InkCanvasContainer?>(null) }
    val clipboard = remember(context) { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }

    // Text boxes: canvas geometry, rendered heights (page units, for hit tests), popup, editor.
    var viewport by remember { mutableStateOf<ViewportInfo?>(null) }
    val measuredHeights = remember { mutableStateMapOf<String, Float>() }
    var pasteAt by remember { mutableStateOf<Offset?>(null) }
    var editingTextId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.selectedTextId) { if (editingTextId != state.selectedTextId) editingTextId = null }
    val currentState by rememberUpdatedState(state)

    fun textBoxAt(x: Float, y: Float) =
        currentState.textBoxes.lastOrNull { it.contains(x, y, measuredHeights[it.id] ?: 0f) }

    val onLongPress: (Float, Float) -> Unit = { x, y ->
        val hit = textBoxAt(x, y)
        when {
            hit != null -> viewModel.selectTextBox(hit.id)
            clipboard.hasText() || currentState.hasInkClipboard -> {
                viewModel.selectTextBox(null)
                viewModel.clearInkSelection()
                pasteAt = Offset(x, y)
            }
            else -> Toast.makeText(
                context,
                "Nothing to paste. Copy a selection, or convert handwriting to text and tap Copy text first.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is WritingEvent.FullRefresh -> inkHost?.requestFullRefresh(event.reason)
                is WritingEvent.Message -> Toast.makeText(context, event.text, Toast.LENGTH_LONG).show()
                is WritingEvent.CopyText -> {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Recognised handwriting", event.text))
                    Toast.makeText(context, "Copied. Long-press on the page to paste it.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val readingUi = state.isReadingUi
    LaunchedEffect(readingUi) { viewModel.onReadingUiChanged(readingUi) }

    val actions = remember(viewModel) {
        ToolbarActions(
            onTool = { tool ->
                viewModel.selectTool(tool)
                // Text tool with a box already selected (e.g. just pasted): start typing in it.
                if (tool == EditorTool.TEXT) currentState.selectedTextId?.let { editingTextId = it }
            },
            onThickness = viewModel::setThickness,
            onPressure = viewModel::setPressureEnabled,
            onUndo = viewModel::undo,
            onRedo = viewModel::redo,
            onClear = viewModel::requestClear,
            onConvert = viewModel::convertToText,
            onRefresh = viewModel::requestManualRefresh,
            onSave = viewModel::saveNow,
            onNotebooks = viewModel::showNotebooks,
            onDiagnostics = viewModel::toggleDiagnostics,
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.White)
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
    ) {
        WritingToolbar(
            title = state.notebookTitle,
            settings = state.settings,
            canUndo = state.canUndo,
            canRedo = state.canRedo,
            hasSelection = state.selectedStrokeIds.isNotEmpty(),
            saveStatus = state.saveStatus,
            actions = actions,
        )
        HorizontalDivider(color = Color.Black, thickness = 1.5.dp)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            // Recreate the native canvas when switching render pipelines.
            key(state.settings.renderMode) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        InkCanvasContainer(ctx, container.performanceMonitor, container.einkAdapter, state.settings.renderMode)
                            .also {
                                it.controller.listener = viewModel
                                it.controller.onViewportChanged = { vp ->
                                    viewport = ViewportInfo(vp.scale, vp.offsetX, vp.offsetY)
                                }
                                it.controller.onLongPress = onLongPress
                                it.controller.penHoldAllowed = { x, y ->
                                    textBoxAt(x, y) != null || clipboard.hasText() || currentState.hasInkClipboard
                                }
                                inkHost = it
                            }
                    },
                    update = { view ->
                        if (state.pageKey.isNotEmpty()) {
                            view.controller.bind(
                                pageKey = state.pageKey,
                                background = state.background,
                                strokes = state.strokes,
                                strokesVersion = state.strokesVersion,
                                selectedIds = state.selectedStrokeIds,
                                settings = state.settings,
                            )
                        }
                    },
                    onRelease = { view ->
                        view.controller.listener = null
                        view.controller.onLongPress = null
                        view.controller.penHoldAllowed = null
                        view.controller.onViewportChanged = null
                        if (inkHost === view) inkHost = null
                    },
                )
            }
            viewport?.let { vp ->
                val textTool = state.settings.tool == EditorTool.TEXT
                TextBoxLayer(
                    boxes = state.textBoxes + listOfNotNull(state.draftTextBox),
                    selectedId = state.selectedTextId,
                    editingId = editingTextId,
                    viewport = vp,
                    pasteAt = pasteAt,
                    textToolActive = textTool,
                    onPaste = if (pasteAt != null && clipboard.hasText()) {
                        {
                            val at = pasteAt
                            pasteAt = null
                            val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(context)?.toString()
                            if (at != null && !text.isNullOrBlank()) viewModel.pasteText(text, at.x, at.y)
                            else Toast.makeText(context, "Clipboard has no text", Toast.LENGTH_SHORT).show()
                        }
                    } else null,
                    onPasteInk = if (state.hasInkClipboard) {
                        {
                            val at = pasteAt
                            pasteAt = null
                            if (at != null) viewModel.pasteInk(at.x, at.y)
                        }
                    } else null,
                    onDismissPaste = { pasteAt = null },
                    onBackgroundTap = { x, y ->
                        val hadSelection = currentState.selectedTextId != null
                        val hit = textBoxAt(x, y)
                        when {
                            // Text tool: tap a box to edit it, even while another one is open.
                            textTool && hit != null -> {
                                viewModel.selectTextBox(hit.id)
                                editingTextId = hit.id
                            }
                            hadSelection -> viewModel.selectTextBox(null)
                            textTool -> viewModel.startNewTextBox(x, y)?.let { editingTextId = it }
                        }
                    },
                    onStartEdit = { editingTextId = it },
                    onEndEdit = { editingTextId = null },
                    onUpdate = viewModel::updateTextBox,
                    onCut = viewModel::cutTextBox,
                    onCopy = viewModel::copyTextBox,
                    onDelete = viewModel::deleteTextBox,
                    onMeasured = { id, h -> if (measuredHeights[id] != h) measuredHeights[id] = h },
                )
                val selectionBounds = remember(state.strokes, state.selectedStrokeIds) {
                    val ids = state.selectedStrokeIds
                    if (ids.isEmpty()) Bounds.EMPTY else Bounds.unionOf(state.strokes.filter { it.id in ids }.map { it.bounds })
                }
                if (!selectionBounds.isEmpty && pasteAt == null) {
                    InkSelectionLayer(
                        bounds = selectionBounds,
                        viewport = vp,
                        onPreview = { inkHost?.controller?.previewSelectionTransform(it) },
                        onCommit = { inkHost?.controller?.commitSelectionTransform(it) },
                        onCancel = { inkHost?.controller?.cancelSelectionTransform() },
                        onConvert = viewModel::convertToText,
                        onCut = viewModel::cutSelection,
                        onCopy = viewModel::copySelection,
                        onDelete = viewModel::deleteSelection,
                    )
                }
            }
            if (state.isLoading) {
                Text("Opening…", modifier = Modifier.align(Alignment.Center))
            }
            if (state.settings.diagnosticsVisible) {
                DiagnosticsPanel(
                    perf = container.performanceMonitor,
                    capabilities = container.inputCapabilities,
                    eink = container.einkAdapter,
                    settings = state.settings,
                    strokeCount = state.strokes.size,
                    modelStatus = state.modelStatus,
                    onRenderMode = viewModel::setRenderMode,
                    onFingerDrawing = viewModel::setFingerDrawing,
                    onFastInk = viewModel::setFastInk,
                    onSmallDamage = viewModel::setSmallDamage,
                    onPredictionMs = viewModel::setPredictionMs,
                    onAutoRefreshEvery = viewModel::setAutoFullRefreshEvery,
                    onMessage = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() },
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
        }
    }

    if (state.showClearConfirm) {
        ClearPageDialog(state.strokes.size, state.textBoxes.size, viewModel::confirmClear, viewModel::dismissClear)
    }
    if (state.recognition != RecognitionUiState.Hidden) {
        RecognitionDialog(
            state = state.recognition,
            onDownloadModel = viewModel::downloadModel,
            onCopy = viewModel::copyRecognizedText,
            onDismiss = viewModel::dismissRecognition,
        )
    }
    state.notebooksDialog?.let { dialog ->
        NotebooksDialog(
            state = dialog,
            currentTitle = state.notebookTitle,
            onOpen = viewModel::openNotebook,
            onNew = viewModel::newNotebook,
            onRename = viewModel::renameCurrent,
            onReopen = viewModel::reopenFromStorage,
            onDismiss = viewModel::dismissNotebooks,
        )
    }
}

private fun ClipboardManager.hasText(): Boolean =
    // Only the description: reading the clip itself shows the system "pasted" notice.
    hasPrimaryClip() && primaryClipDescription?.let {
        it.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || it.hasMimeType("text/*")
    } == true
