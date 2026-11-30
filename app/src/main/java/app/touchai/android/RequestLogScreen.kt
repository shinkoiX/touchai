package app.touchai.android

import android.content.ClipData
import android.content.ClipboardManager
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.touchai.core.openai.ApiCost
import app.touchai.core.openai.ApiUsage
import app.touchai.core.openai.RequestLogRecord
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
fun RequestLogScreen(store: RequestLogStore, onClose: () -> Unit) {
    BackHandler { onClose() }
    val revision by store.revision.collectAsStateWithLifecycle()
    val storageError by store.error.collectAsStateWithLifecycle()
    var entries by remember { mutableStateOf<List<RequestLogRecord>>(emptyList()) }
    var limit by rememberSaveable { mutableIntStateOf(100) }
    var loading by remember { mutableStateOf(true) }
    var readError by remember { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var detailText by remember { mutableStateOf<String?>(null) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    var choosingExportDates by rememberSaveable { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val json = remember { Json { prettyPrint = true } }
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM) }
    fun exportWriter(uri: Uri) = context.contentResolver.openOutputStream(uri, "wt")?.bufferedWriter()
        ?: throw IOException("The export file cannot be opened.")
    fun saveExport(write: suspend () -> Int) {
        scope.launch {
            exporting = true
            try {
                val count = withContext(Dispatchers.IO) { write() }
                readError = null
                Toast.makeText(context, "Exported $count ${if (count == 1) "log" else "logs"}", Toast.LENGTH_SHORT).show()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { readError = "Could not export request logs: ${error.message}" }
            finally { exporting = false }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val id = exportId
        exportId = null
        if (uri != null && id != null) saveExport {
            val record = store.readDetail(id)
            exportWriter(uri).use { it.write(json.encodeToString(JsonObject.serializer(), record.json())) }
            1
        }
    }
    val exportLogs = rememberDateRangeExport("touchai-requests") { uri, range ->
        saveExport { exportWriter(uri).use { writer -> store.writeExport(writer, range) } }
    }
    if (choosingExportDates) ExportDateRangeDialog(
        dateLabel = "Requests started",
        onDismiss = { choosingExportDates = false },
        onExport = { range -> choosingExportDates = false; exportLogs(range) },
    )
    LaunchedEffect(expanded, revision) {
        detailText = null
        expanded?.let { id ->
            try {
                val detail = store.readDetail(id)
                detailText = withContext(Dispatchers.Default) { requestLogPreviewText(detail.json()) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { readError = "Could not read request output: ${error.message}" }
        }
    }
    LaunchedEffect(revision, limit, refresh) {
        loading = true
        try { entries = store.read(limit + 1); readError = null }
        catch (_: SQLiteException) { readError = "Could not read request logs. Device storage may be unavailable." }
        finally { loading = false }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        AppTopBar("Request logs", navigation = { AppIconButton(R.drawable.ic_back, "Back", onClose) }) {
            AppIconButton(R.drawable.ic_download, "Export logs", { choosingExportDates = true }, enabled = entries.isNotEmpty() && !exporting)
            AppIconButton(R.drawable.ic_refresh, "Refresh", { refresh++ })
            AppIconButton(R.drawable.ic_delete, "Clear logs", { confirmClear = true }, enabled = entries.isNotEmpty())
        }
        AppDivider()
        if (loading || exporting) LinearProgressIndicator(Modifier.fillMaxWidth())
        (readError ?: storageError)?.let { MessageBanner(it, error = true, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        if (!loading && entries.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text("No requests yet", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val visibleEntries = entries.take(limit)
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 20.dp),
            ) {
                itemsIndexed(visibleEntries, key = { _, item -> item.id }) { index, entry ->
                    Column(Modifier.fillMaxWidth()) {
                        if (index > 0) AppDivider(Modifier.padding(horizontal = 20.dp))
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable { expanded = if (expanded == entry.id) null else entry.id }
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatusPill(entry.status)
                                Text(
                                    entry.data.getValue("purpose").jsonPrimitive.content,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    dateFormat.format(Date(entry.startedAt)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(entry.data.getValue("model").jsonPrimitive.content, style = MaterialTheme.typography.bodyMedium)
                            val duration = entry.data["durationMillis"]?.jsonPrimitive?.content?.let { " · ${it} ms" }.orEmpty()
                            val entryUsage = (entry.data["usage"] as? JsonObject)?.let(ApiUsage::fromJson)
                            val entryCost = (entry.data["cost"] as? JsonObject)?.let(ApiCost::fromJson)
                            val usageSummary = buildList {
                                entryCost?.let { add(formatUsd(it.totalCostUsd)) }
                                entryUsage?.takeIf { it.hasData }?.let { u ->
                                    add("↑${formatTokenCount(u.inputTokens)} ↓${formatTokenCount(u.outputTokens)}")
                                    u.cacheHitRate?.let { rate -> add("cache ${formatCacheHitPercent(rate)}") }
                                }
                            }.takeIf { it.isNotEmpty() }?.joinToString(" · ").orEmpty()
                            Text(
                                "${entry.data.getValue("messageCount")} messages · ${entry.data.getValue("imageCount")} images$duration",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (usageSummary.isNotEmpty()) {
                                Text(
                                    usageSummary,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            if (expanded == entry.id) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    TextButton(enabled = !exporting, onClick = {
                                        exportId = entry.id
                                        export.launch("touchai-request-${entry.id}.json")
                                    }) {
                                        Text("Export log")
                                    }
                                }
                                val text = detailText
                                if (text == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                                else {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        shape = RoundedCornerShape(14.dp),
                                    ) {
                                        Box {
                                            SelectionContainer {
                                                Text(
                                                    text,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 48.dp),
                                                )
                                            }
                                            Box(Modifier.align(Alignment.TopEnd)) {
                                                AppIconButton(R.drawable.ic_copy, "Copy log summary", {
                                                    context.getSystemService(ClipboardManager::class.java)
                                                        .setPrimaryClip(ClipData.newPlainText("Request log", text))
                                                })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (entries.size > limit) item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                        TextButton(onClick = { limit += 100 }) { Text("Load older") }
                    }
                }
            }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(24.dp),
        title = { Text("Clear request logs?", fontWeight = FontWeight.SemiBold) },
        confirmButton = {
            TextButton(onClick = {
                confirmClear = false
                scope.launch {
                    try { store.clear(); expanded = null; readError = null }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { readError = "Could not clear request logs." }
                }
            }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
    )
}

@Composable
private fun StatusPill(status: String) {
    val colors = MaterialTheme.colorScheme
    val (background, content) = when (status) {
        "Completed" -> colors.primaryContainer to colors.primary
        "Failed" -> colors.errorContainer to colors.onErrorContainer
        else -> colors.surfaceContainerLow to colors.onSurfaceVariant
    }
    Surface(color = background, contentColor = content, shape = CircleShape) {
        Text(
            status,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
        )
    }
}
