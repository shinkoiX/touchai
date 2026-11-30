package app.touchai.android

import android.net.Uri
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.touchai.core.openai.RequestLogRecord
import java.io.File
import java.io.StringWriter
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RequestLogInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val database = "test-request-logs-${UUID.randomUUID()}.db"
    private var store: RequestLogStore? = null
    private fun open() = RequestLogStore(compose.activity, database).also { store = it }
    private fun record(status: String = "Running") = RequestLogRecord("test-request", 1_700_000_000_000, buildJsonObject {
        put("status", status); put("purpose", "Chat"); put("model", "test-model")
        put("messageCount", 1); put("imageCount", 0); put("instructions", "Test instructions")
    })

    @After fun cleanup() { store?.let { runBlocking { it.clear() }; it.close() }; compose.activity.deleteDatabase(database) }

    @Test fun persistenceMarksInterruptedAndClearDoesNotResurrectActiveRequests() = runBlocking {
        var logs = open()
        val running = record()
        logs.started(running)
        assertEquals("Running", logs.read(10).single().status)
        logs.close()
        logs = open()
        assertEquals("Interrupted", logs.read(10).single().status)
        logs.finished(record("Completed"))
        logs.close()
        logs = open()
        assertEquals("Completed", logs.read(10).single().status)
        logs.clear()
        logs.finished(record("Completed"))
        assertTrue(logs.read(10).isEmpty())
        logs.started(running)
        assertEquals(1, logs.read(10).size)
    }

    @Test fun logsCanBeInspectedAndClearedInUi() {
        val logs = open()
        runBlocking { logs.started(record()); logs.finished(record("Completed")) }
        compose.setContent { TouchAiTheme { RequestLogScreen(logs) {} } }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Completed").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Export logs").performClick()
        compose.onNodeWithText("Export range").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Chat").assertExists()
        compose.onNodeWithText("test-model").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Copy log summary").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Export log").assertExists()
        compose.onNodeWithText("Test instructions", substring = true).assertExists()
        compose.onNodeWithContentDescription("Clear logs").performClick()
        compose.onNodeWithText("Clear", useUnmergedTree = true).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("No requests yet").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun rangeExportReadsCompleteRecordsBeyondTheFirstPage() = runBlocking {
        val logs = open()
        val range = ExportDateRange(1_000, 2_000)
        val first = record().copy(id = "start", startedAt = range.startMillis)
        val last = record().copy(id = "last", startedAt = range.endExclusiveMillis - 1)
        logs.started(first)
        logs.finished(first.copy(data = JsonObject(first.data + mapOf("status" to JsonPrimitive("Completed"),
            "output" to buildJsonObject { put("text", "Full answer") }))))
        logs.started(last)
        logs.started(record().copy(id = "before", startedAt = range.startMillis - 1))
        repeat(101) { logs.started(record().copy(id = "later-$it", startedAt = range.endExclusiveMillis + it)) }

        val selected = StringWriter()
        assertEquals(2, logs.writeExport(selected, range))
        assertEquals(listOf(logs.readDetail(last.id).json(), logs.readDetail(first.id).json()),
            Json.parseToJsonElement(selected.toString()).jsonArray.toList())
        val empty = StringWriter()
        assertEquals(0, logs.writeExport(empty, ExportDateRange(0, 1)))
        assertEquals("[]", empty.toString())
        assertEquals(104, logs.writeExport(StringWriter(), null))
    }

    @Test fun chosenDaySurvivesRecreationAndFiltersTheExportedFile() {
        val logs = open()
        val day = LocalDate.of(2025, 2, 2)
        val zone = ZoneId.systemDefault()
        val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        runBlocking {
            listOf(start - 1, start, end - 1, end).forEach { time ->
                logs.started(record("Completed").copy(id = time.toString(), startedAt = time))
            }
        }
        var requestCode = 0
        var suggestedName: String? = null
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(code: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                requestCode = code
                suggestedName = input as String
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                TouchAiTheme { RequestLogScreen(logs) {} }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodes(hasContentDescription("Export logs") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Export logs").performClick()
        compose.onNodeWithContentDescription("Switch to text input mode").performClick()
        val dateInput = DateFormat.getDateFormatOrder(compose.activity).joinToString("") { if (it == 'y') "2025" else "02" }
        val fields = compose.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        fields[0].performTextInput(dateInput)
        fields[1].performTextInput(dateInput)
        compose.onNodeWithText("Export range").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertTrue(suggestedName.orEmpty().matches(Regex("""touchai-requests-\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}\.json""")))
        }
        restoration.emulateSavedInstanceStateRestore()

        val output = File.createTempFile("export-test-", ".json", compose.activity.cacheDir)
        try {
            compose.runOnIdle { registry.dispatchResult(requestCode, Uri.fromFile(output)) }
            compose.waitUntil(5_000) { output.length() > 0 }
            val records = Json.parseToJsonElement(output.readText()).jsonArray
            assertEquals(listOf(end - 1, start), records.map { it.jsonObject.getValue("startedAt").jsonPrimitive.long })
        } finally {
            output.delete()
        }
    }

    @Test fun multiMegabyteOutputSurvivesReopenWithoutFillingTheSummaryCursor() = runBlocking {
        var logs = open()
        logs.started(record())
        val output = buildJsonObject { put("text", "Generated"); put("result", "A".repeat(4_000_000)) }
        val finished = record("Completed").let { it.copy(data = JsonObject(it.data + ("output" to output))) }
        logs.finished(finished)
        assertFalse(logs.read(10).single().data.containsKey("output"))
        assertEquals(output, logs.readDetail(finished.id).data.getValue("output"))
        logs.close(); logs = open()
        assertEquals(output, logs.readDetail(finished.id).data.getValue("output"))
        logs.clear()
        logs.finished(finished)
        assertTrue(logs.read(10).isEmpty())
        assertFalse(java.io.File(compose.activity.filesDir, "$database.output").exists())
    }
}
