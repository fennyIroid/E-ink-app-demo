package com.example.einkdemo.ui.writing

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.einkdemo.di.AppContainer
import com.example.einkdemo.ui.writing.canvas.InkCanvasContainer
import com.example.einkdemo.ui.writing.components.ClearPageDialog
import com.example.einkdemo.ui.writing.components.DiagnosticsPanel
import com.example.einkdemo.ui.writing.components.NotebooksDialog
import com.example.einkdemo.ui.writing.components.RecognitionDialog
import com.example.einkdemo.ui.writing.components.ToolbarActions
import com.example.einkdemo.ui.writing.components.WritingToolbar

@Composable
fun WritingScreen(viewModel: WritingViewModel, container: AppContainer) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var inkHost by remember { mutableStateOf<InkCanvasContainer?>(null) }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is WritingEvent.FullRefresh -> inkHost?.requestFullRefresh(event.reason)
                is WritingEvent.Message -> Toast.makeText(context, event.text, Toast.LENGTH_LONG).show()
                is WritingEvent.CopyText -> {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Recognised handwriting", event.text))
                    Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val readingUi = state.isReadingUi
    LaunchedEffect(readingUi) { viewModel.onReadingUiChanged(readingUi) }

    val actions = remember(viewModel) {
        ToolbarActions(
            onTool = viewModel::selectTool,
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
            .windowInsetsPadding(WindowInsets.safeDrawing)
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
                                inkHost = it
                            }
                    },
                    update = { view ->
                        if (state.pageKey.isNotEmpty()) {
                            view.controller.bind(
                                pageKey = state.pageKey,
                                background = state.background,
                                strokes = state.strokes,
                                selectedIds = state.selectedStrokeIds,
                                settings = state.settings,
                            )
                        }
                    },
                    onRelease = { view ->
                        view.controller.listener = null
                        if (inkHost === view) inkHost = null
                    },
                )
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
        ClearPageDialog(state.strokes.size, viewModel::confirmClear, viewModel::dismissClear)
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
