package com.example.einkdemo.ui.writing.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.einkdemo.ui.writing.NotebooksDialogState
import com.example.einkdemo.ui.writing.RecognitionUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DialogShape = RoundedCornerShape(8.dp)
private val DialogModifier = Modifier.border(2.dp, Color.Black, DialogShape)

@Composable
fun ClearPageDialog(strokeCount: Int, textCount: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = DialogModifier,
        shape = DialogShape,
        tonalElevation = 0.dp,
        containerColor = Color.White,
        title = { Text("Clear page?") },
        text = {
            val what = buildList {
                if (strokeCount > 0) add("$strokeCount strokes")
                if (textCount > 0) add("$textCount text boxes")
            }.joinToString(" and ")
            Text("This removes all $what on this page. You can undo it afterwards.")
        },
        confirmButton = { EinkButton("Clear page", onConfirm, selected = true) },
        dismissButton = { EinkButton("Cancel", onDismiss) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecognitionDialog(
    state: RecognitionUiState,
    onDownloadModel: () -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // Editable result: the student reviews and corrects the recognised text; ink is untouched.
    val initial = (state as? RecognitionUiState.Result)?.candidates?.firstOrNull()?.text.orEmpty()
    var text by remember(state) { mutableStateOf(initial) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = DialogModifier,
        shape = DialogShape,
        tonalElevation = 0.dp,
        containerColor = Color.White,
        title = { Text("Convert to text") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (state) {
                    is RecognitionUiState.NeedsModel -> {
                        Text(
                            "The English handwriting model is not on this device yet. " +
                                "It is downloaded once (internet required); recognition then runs fully offline."
                        )
                        if (state.downloading) Text("Downloading model…", fontWeight = FontWeight.Bold)
                        state.error?.let { Text("Download failed: $it") }
                    }
                    is RecognitionUiState.Running ->
                        Text("Recognising ${state.strokeCount} strokes" + if (state.fromSelection) " (selection)…" else " (whole page)…")
                    is RecognitionUiState.Result -> {
                        Text(
                            "${state.strokeCount} strokes${if (state.fromSelection) " (selection)" else " (whole page)"} · " +
                                "${state.durationMs} ms · ${state.engine}",
                            fontSize = 13.sp,
                        )
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = { Text("Recognised text (editable)") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2,
                        )
                        if (state.candidates.size > 1) {
                            Text("Alternatives:", fontSize = 13.sp)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                state.candidates.drop(1).take(5).forEach { c ->
                                    EinkButton(c.text, { text = c.text })
                                }
                            }
                        }
                        Text("Your original handwriting is kept on the page.", fontSize = 13.sp)
                    }
                    is RecognitionUiState.Error -> Text("Recognition failed: ${state.message}")
                    RecognitionUiState.Hidden -> Unit
                }
            }
        },
        confirmButton = {
            when (state) {
                is RecognitionUiState.NeedsModel ->
                    EinkButton("Download model", onDownloadModel, selected = true, enabled = !state.downloading)
                is RecognitionUiState.Result ->
                    EinkButton("Copy text", { onCopy(text) }, selected = true, enabled = text.isNotBlank())
                else -> Unit
            }
        },
        dismissButton = { EinkButton("Close", onDismiss) },
    )
}

@Composable
fun NotebooksDialog(
    state: NotebooksDialogState,
    currentTitle: String,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onRename: (String) -> Unit,
    onReopen: () -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember(currentTitle) { mutableStateOf(currentTitle) }
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = DialogModifier,
        shape = DialogShape,
        tonalElevation = 0.dp,
        containerColor = Color.White,
        title = { Text("Notes") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Current note title") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    EinkButton("Rename", { onRename(title) }, enabled = title.isNotBlank() && title != currentTitle)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EinkButton("New note", onNew)
                    EinkButton("Reopen from storage", onReopen)
                }
                HorizontalDivider(color = Color.Black)
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(state.notebooks, key = { it.id }) { nb ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    nb.title + if (nb.id == state.currentId) "  (open)" else "",
                                    fontWeight = if (nb.id == state.currentId) FontWeight.Bold else FontWeight.Normal,
                                )
                                Text("${nb.strokeCount} strokes · edited ${fmt.format(Date(nb.modifiedAt))}", fontSize = 13.sp)
                            }
                            EinkButton("Open", { onOpen(nb.id) }, enabled = nb.id != state.currentId)
                        }
                    }
                }
            }
        },
        confirmButton = { EinkButton("Close", onDismiss) },
    )
}
