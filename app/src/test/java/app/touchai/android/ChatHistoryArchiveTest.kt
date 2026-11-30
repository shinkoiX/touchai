package app.touchai.android

import app.touchai.core.openai.*
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ChatHistoryArchiveTest {
    private val history = MemoryChatHistoryRepository()
    private val image = OpenAIImage("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aGDkAAAAASUVORK5CYII=")
    private val turn = ChatTurn(ChatMessage(MessageRole.User, "Image question", listOf(image)),
        AiConfiguration(OpenAIModelConfig(apiKey = "never-export-this-secret", model = "test-model"), "Be concise"),
        answer = "Saved answer", reasoning = "Saved thought process", status = TurnStatus.Completed, citations = listOf(WebCitation("https://example.com", "Source")))
    private val chat = SavedChat("existing-chat", 1234, "explain", listOf(turn))

    @Test fun dateRangeExportsWholeChatsByTheirDisplayedUpdateDate() = runTest {
        val range = ExportDateRange.fromPicker(
            Instant.parse("2026-03-07T00:00:00Z").toEpochMilli(),
            Instant.parse("2026-03-08T00:00:00Z").toEpochMilli(),
            ZoneId.of("America/New_York"),
        )
        val start = Instant.parse("2026-03-07T05:00:00Z").toEpochMilli()
        val end = Instant.parse("2026-03-09T04:00:00Z").toEpochMilli()
        assertEquals(ExportDateRange(start, end), range)
        history.save(chat.copy(id = "before", updatedAt = start - 1))
        history.save(chat.copy(id = "at-start", updatedAt = start))
        history.save(chat.copy(id = "at-end", updatedAt = end))
        history.save(chat.copy(id = "pair-a", updatedAt = start - 1, pairedChatId = "pair-b", pairSlot = 0))
        history.save(chat.copy(id = "pair-b", updatedAt = end - 1, pairedChatId = "pair-a", pairSlot = 1))
        history.save(chat.copy(id = "later-a", updatedAt = start, pairedChatId = "later-b", pairSlot = 0))
        history.save(chat.copy(id = "later-b", updatedAt = end, pairedChatId = "later-a", pairSlot = 1))

        val output = ByteArrayOutputStream()
        assertEquals(3, ChatHistoryArchive(history).exportTo(output, range))
        val chats = Json.parseToJsonElement(output.toString(Charsets.UTF_8)).jsonObject.getValue("chats").jsonArray
        assertEquals(setOf("at-start", "pair-a", "pair-b"), chats.map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet())
        val destination = MemoryChatHistoryRepository()
        ChatHistoryArchive(destination).importFrom(output.toByteArray().inputStream()) {}
        val pair = destination.chats.values.filter { it.pairedChatId != null }
        assertEquals(2, pair.size)
        assertTrue(pair.all { destination.chats.getValue(it.pairedChatId!!).pairedChatId == it.id })

        val empty = ByteArrayOutputStream()
        assertEquals(0, ChatHistoryArchive(history).exportTo(empty, ExportDateRange(0, 1)))
        assertTrue(Json.parseToJsonElement(empty.toString(Charsets.UTF_8)).jsonObject.getValue("chats").jsonArray.isEmpty())
    }

    @Test fun generatedImagesSurviveExportAndImport() = runTest {
        val generated = GeneratedImage("generated", image)
        history.save(chat.copy(turns = listOf(turn.copy(generatedImages = listOf(generated)))))
        val output = ByteArrayOutputStream()
        ChatHistoryArchive(history).exportTo(output)
        val imported = MemoryChatHistoryRepository()
        var images = 0
        ChatHistoryArchive(imported).importFrom(output.toByteArray().inputStream()) { images++ }
        assertEquals(2, images)
        assertEquals(listOf(generated), imported.chats.values.single().turns.single().generatedImages)
    }

    private suspend fun archive(): String {
        history.save(chat)
        val output = ByteArrayOutputStream()
        assertEquals(1, ChatHistoryArchive(history).exportTo(output))
        return output.toString(Charsets.UTF_8)
    }

    @Test fun exportAndImportPreserveContentWithoutCredentialsOrOverwritingExistingChats() = runTest {
        val json = archive()
        assertFalse(json.contains("never-export-this-secret"))
        assertFalse(json.contains("encryptedApiKey"))
        var validatedImages = 0
        val count = ChatHistoryArchive(history).importFrom(json.byteInputStream()) {
            assertEquals(image, it)
            assertTrue(Base64.getDecoder().decode(it.url.substringAfter(',')).isNotEmpty())
            validatedImages++
        }
        assertEquals(1, count)
        assertEquals(1, validatedImages)
        assertEquals(2, history.chats.size)
        assertEquals(chat, history.chats.getValue(chat.id))
        val imported = history.chats.values.single { it.id != chat.id }
        assertEquals(imported.id, UUID.fromString(imported.id).toString())
        assertEquals(chat.copy(id = imported.id, turns = listOf(turn.copy(ai = turn.ai.copy(api = turn.ai.api.copy(apiKey = ""))))), imported)
    }

    @Test fun malformedLaterChatDoesNotPartiallyImportEarlierChats() = runTest {
        val original = Json.parseToJsonElement(archive()).jsonObject
        val invalid = JsonObject(original + ("chats" to JsonArray(original.getValue("chats").jsonArray + buildJsonObject {
            put("id", "../../outside"); put("updatedAt", 1); put("selectedPreset", JsonNull); putJsonArray("turns") { }
        })))
        try {
            ChatHistoryArchive(history).importFrom(invalid.toString().byteInputStream()) { }
            fail("An empty conversation should be rejected")
        } catch (_: IllegalArgumentException) { }
        assertEquals(listOf(chat), history.chats.values.toList())
    }

    @Test fun invalidImagesAreRejectedBeforeAnyChatIsSaved() = runTest {
        val invalid = archive().replace(image.url, "data:image/png;base64,not base64")
        try {
            ChatHistoryArchive(history).importFrom(invalid.byteInputStream()) { fail("Invalid base64 reached the image decoder") }
            fail("Invalid image should be rejected")
        } catch (_: IllegalArgumentException) { }
        assertEquals(1, history.chats.size)
    }

    @Test fun archiveIdsAndCredentialFieldsAreNeverTrusted() = runTest {
        val json = archive().replace("existing-chat", "../../outside")
            .replace("\"model\":", "\"encryptedApiKey\":\"untrusted-secret\",\"apiKey\":\"untrusted-secret\",\"model\":")
        val destination = MemoryChatHistoryRepository()
        ChatHistoryArchive(destination).importFrom(json.byteInputStream()) { }
        val imported = destination.chats.values.single()
        assertEquals(imported.id, UUID.fromString(imported.id).toString())
        assertEquals("", imported.turns.single().ai.api.apiKey)
    }
}
