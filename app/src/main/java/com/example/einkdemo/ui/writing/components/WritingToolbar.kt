package com.example.einkdemo.ui.writing.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.einkdemo.data.preferences.EditorSettings
import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.EditorTool
import com.example.einkdemo.ui.writing.SaveStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ToolbarActions(
    val onTool: (EditorTool) -> Unit,
    val onThickness: (Float) -> Unit,
    val onPressure: (Boolean) -> Unit,
    val onUndo: () -> Unit,
    val onRedo: () -> Unit,
    val onClear: () -> Unit,
    val onConvert: () -> Unit,
    val onRefresh: () -> Unit,
    val onSave: () -> Unit,
    val onNotebooks: () -> Unit,
    val onDiagnostics: () -> Unit,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WritingToolbar(
    title: String,
    settings: EditorSettings,
    canUndo: Boolean,
    canRedo: Boolean,
    hasSelection: Boolean,
    saveStatus: SaveStatus,
    actions: ToolbarActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            EditorTool.entries.forEach { tool ->
                EinkButton(tool.label, { actions.onTool(tool) }, selected = settings.tool == tool)
            }
            Spacer(Modifier.width(8.dp))
            ThicknessControl(settings, actions.onThickness)
            if (settings.tool.brush != null && settings.tool.brush != BrushType.HIGHLIGHTER) {
                EinkButton(
                    if (settings.pressureEnabled) "Pressure: On" else "Pressure: Off",
                    { actions.onPressure(!settings.pressureEnabled) },
                    selected = settings.pressureEnabled,
                )
            }
        }
        Spacer(Modifier.padding(top = 8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            EinkButton("Undo", actions.onUndo, enabled = canUndo)
            EinkButton("Redo", actions.onRedo, enabled = canRedo)
            EinkButton("Clear", actions.onClear)
            EinkButton(if (hasSelection) "Convert selection" else "Convert to text", actions.onConvert)
            EinkButton("Refresh", actions.onRefresh)
            EinkButton("Save", actions.onSave)
            EinkButton("Notes", actions.onNotebooks)
            EinkButton("Diag", actions.onDiagnostics, selected = settings.diagnosticsVisible)
            Column(Modifier.padding(start = 8.dp)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(saveLabel(saveStatus), fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun ThicknessControl(settings: EditorSettings, onChange: (Float) -> Unit) {
    val tool = settings.tool
    val brush = tool.brush
    val (label, range, value) = when {
        tool == EditorTool.ERASER -> Triple("Eraser", 4f..60f, settings.eraserRadius)
        brush == BrushType.HIGHLIGHTER -> Triple("Width", 6f..40f, settings.highlighterWidth)
        brush != null -> Triple("Width", 1f..16f, settings.widthFor(brush))
        else -> return
    }
    // Track the drag locally and persist on release, so dragging doesn't write prefs per frame.
    var dragValue by remember(tool, value) { mutableFloatStateOf(value) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$label %.1f".format(Locale.US, dragValue), fontSize = 15.sp, modifier = Modifier.width(96.dp))
        Slider(
            value = dragValue,
            onValueChange = { dragValue = it },
            onValueChangeFinished = { onChange(dragValue) },
            valueRange = range,
            modifier = Modifier.width(220.dp),
            colors = SliderDefaults.colors(
                thumbColor = Color.Black,
                activeTrackColor = Color.Black,
                inactiveTrackColor = Color(0xFFBDBDBD),
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
            ),
        )
    }
}

private fun saveLabel(status: SaveStatus): String = when (status) {
    SaveStatus.Idle -> "Saved locally"
    SaveStatus.Unsaved -> "Unsaved changes…"
    SaveStatus.Saving -> "Saving…"
    is SaveStatus.Saved -> "Saved " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(status.atMillis))
    is SaveStatus.Failed -> "Save failed: ${status.message}"
}
