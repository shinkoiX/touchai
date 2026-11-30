package app.touchai.android

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val exportTimestampFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd_HH-mm-ss", Locale.ROOT)

@Composable
internal fun rememberDateRangeExport(
    filePrefix: String,
    onExport: (Uri, ExportDateRange?) -> Unit,
): (ExportDateRange?) -> Unit {
    var pendingRange by rememberSaveable { mutableStateOf<ExportDateRange?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val range = pendingRange
        pendingRange = null
        if (uri != null) onExport(uri, range)
    }
    return { range ->
        pendingRange = range
        val timestamp = LocalDateTime.now().format(exportTimestampFormat)
        launcher.launch("$filePrefix-$timestamp.json")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExportDateRangeDialog(
    dateLabel: String,
    onDismiss: () -> Unit,
    onExport: (ExportDateRange?) -> Unit,
) {
    val picker = rememberDateRangePickerState()
    val start = picker.selectedStartDateMillis
    val end = picker.selectedEndDateMillis
    DatePickerDialog(
        onDismissRequest = onDismiss,
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            Row {
                TextButton(onClick = { onExport(null) }) { Text("Export all") }
                TextButton(
                    enabled = start != null && end != null,
                    onClick = { onExport(ExportDateRange.fromPicker(start!!, end!!)) },
                ) { Text("Export range") }
            }
        },
    ) {
        DateRangePicker(
            state = picker,
            modifier = Modifier.weight(1f, fill = false),
            title = { Text(dateLabel, modifier = Modifier.padding(start = 24.dp, top = 16.dp)) },
        )
    }
}
