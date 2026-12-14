package app.touchai.android

import app.touchai.core.openai.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRequestRunnerTest {
    @Before fun setup() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun cleanup() { Dispatchers.resetMain() }
    private val history = MemoryChatHistoryRepository()
    private val api = OpenAIModelConfig(apiKey = "test-only", model = "test", protocol = ApiProtocol.Responses, backgroundResponses = true)
    private fun chat(id: String = "chat") = SavedChat(id, 1, null,
        listOf(ChatTurn(ChatMessage(MessageRole.User, "Question"), AiConfiguration(api))))
    private fun runner(client: ChatClient, cancel: suspend (OpenAIModelConfig, String) -> JsonObject = { _, _ ->
        buildJsonObject { put("status", "cancelled"); putJsonArray("output") {} }
    }) = ChatRequestRunner(history, client, cancel, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), {}, {})

    @Test fun interruptionPersistsIdAndNewRunnerResumesWithoutCreatingAnotherGeneration() = runTest {
        var cancels = 0
        val first = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                emit(OpenAIStreamEvent.ResponseCheckpoint("resp_saved"))
                emit(OpenAIStreamEvent.TextDelta("Partial"))
                awaitCancellation()
            }
        }, { _, _ -> cancels++; JsonObject(emptyMap()) })
        first.start(chat()); advanceTimeBy(100); runCurrent()
        assertEquals("resp_saved", history.chats.getValue("chat").turns.last().responseId)
        first.pauseForSystem(); advanceUntilIdle()
        assertEquals(0, cancels)
        assertEquals(TurnStatus.Recovering, history.chats.getValue("chat").turns.last().status)
        val requests = mutableListOf<OpenAIRequest>()
        val second = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                requests += request
                emit(OpenAIStreamEvent.TextSnapshot("Whole answer"))
                emit(OpenAIStreamEvent.Completed(JsonObject(emptyMap())))
            }
        })
        second.restorePending(); advanceUntilIdle()
        assertEquals("resp_saved", requests.single().resumeResponseId)
        assertEquals(RequestPurpose.Resume, requests.single().purpose)
        assertEquals("Whole answer", history.chats.getValue("chat").turns.last().answer)
        assertEquals(TurnStatus.Completed, history.chats.getValue("chat").turns.last().status)
    }

    @Test fun stopWaitsForTheResponseIdAndCancelsRemotelyBeforeClosingTheStream() = runTest {
        val releaseId = CompletableDeferred<Unit>()
        var connectionClosed = false
        val cancelledIds = mutableListOf<String>()
        val runner = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                try { releaseId.await(); emit(OpenAIStreamEvent.ResponseCheckpoint("resp_saved")); awaitCancellation() }
                finally { connectionClosed = true }
            }
        }, { _, id ->
            assertFalse(connectionClosed)
            cancelledIds += id
            buildJsonObject { put("status", "cancelled"); putJsonArray("output") {} }
        })
        val handle = runner.start(chat()); runCurrent()
        runner.stop("chat"); runCurrent()
        assertTrue(cancelledIds.isEmpty())
        assertFalse(connectionClosed)
        assertTrue(history.chats.getValue("chat").turns.last().cancelRequested)
        releaseId.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("resp_saved"), cancelledIds)
        assertTrue(connectionClosed)
        assertEquals(TurnStatus.Stopped, handle.state.value.turns.last().status)
    }

    @Test fun offlineCancellationIsRetriedAndSavedUntilAcknowledged() = runTest {
        var cancels = 0
        val runner = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                emit(OpenAIStreamEvent.ResponseCheckpoint("resp_saved")); awaitCancellation()
            }
        }, { _, _ ->
            if (++cancels == 1) throw IOException("Offline")
            buildJsonObject { put("status", "cancelled"); putJsonArray("output") {} }
        })
        val handle = runner.start(chat()); runCurrent()
        runner.stop("chat"); runCurrent()
        assertEquals(TurnStatus.Cancelling, handle.state.value.turns.last().status)
        assertTrue(history.chats.getValue("chat").turns.last().cancelRequested)
        advanceUntilIdle()
        assertEquals(2, cancels)
        assertEquals(TurnStatus.Stopped, history.chats.getValue("chat").turns.last().status)
    }

    @Test fun aSavedStopRequestStillCancelsAfterRestart() = runTest {
        val pending = chat().let { it.copy(turns = listOf(it.turns.single().copy(responseId = "resp_saved", cancelRequested = true, status = TurnStatus.Cancelling))) }
        history.save(pending)
        var cancelled = false
        val runner = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow<OpenAIStreamEvent> {
                assertEquals("resp_saved", request.resumeResponseId)
                awaitCancellation()
            }
        }, { _, id ->
            assertEquals("resp_saved", id); cancelled = true
            buildJsonObject { put("status", "cancelled"); putJsonArray("output") {} }
        })
        runner.restorePending(); advanceUntilIdle()
        assertTrue(cancelled)
        assertEquals(TurnStatus.Stopped, history.chats.getValue("chat").turns.last().status)
    }

    @Test fun pendingRequestsWithoutAnIdAreNotAutomaticallyResubmitted() = runTest {
        history.save(chat())
        var calls = 0
        val runner = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow<OpenAIStreamEvent> { calls++ }
        })
        runner.restorePending(); advanceUntilIdle()
        assertEquals(0, calls)
        assertEquals(TurnStatus.Interrupted, history.chats.getValue("chat").turns.last().status)
    }

    @Test fun reasoningStreamsImmediatelyAndIsExcludedFromFollowUpContext() = runTest {
        val releaseAnswer = CompletableDeferred<Unit>()
        val sentRequests = mutableListOf<OpenAIRequest>()
        val runner = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                sentRequests += request
                emit(OpenAIStreamEvent.ThinkingStarted)
                emit(OpenAIStreamEvent.ReasoningDelta("Chain "))
                emit(OpenAIStreamEvent.ReasoningDelta("of thought"))
                releaseAnswer.await()
                emit(OpenAIStreamEvent.TextDelta("Final answer"))
                emit(OpenAIStreamEvent.Completed(JsonObject(emptyMap())))
            }
        })
        val handle = runner.start(chat()); runCurrent()
        assertTrue(handle.state.value.turns.last().isThinking)
        assertEquals("Chain ", handle.state.value.turns.last().reasoning)
        advanceTimeBy(100); runCurrent()
        assertEquals("Chain of thought", handle.state.value.turns.last().reasoning)
        releaseAnswer.complete(Unit); advanceUntilIdle()
        val firstTurn = handle.state.value.turns.last()
        assertFalse(firstTurn.isThinking)
        assertEquals("Chain of thought", firstTurn.reasoning)
        assertEquals("Final answer", firstTurn.answer)
        val followUp = SavedChat("chat", 2, null, listOf(firstTurn, ChatTurn(ChatMessage(MessageRole.User, "Next"), AiConfiguration(api))))
        runner.start(followUp); advanceUntilIdle()
        assertEquals(listOf(ChatMessage(MessageRole.User, "Question"), ChatMessage(MessageRole.Assistant, "Final answer"),
            ChatMessage(MessageRole.User, "Next")), sentRequests.last().messages)
    }

    @Test fun geminiBackgroundRequestsRestoreAndCancelUsingInteractionOutput() = runTest {
        val geminiApi = OpenAIModelConfig(apiKey = "test-only", model = "gemini-test", baseUrl = GeminiBaseUrl,
            protocol = ApiProtocol.Gemini, backgroundResponses = true)
        val first = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                emit(OpenAIStreamEvent.ResponseCheckpoint("int_saved"))
                awaitCancellation()
            }
        })
        first.start(SavedChat("gemini-chat", 1, null, listOf(ChatTurn(ChatMessage(MessageRole.User, "Hi"), AiConfiguration(geminiApi)))))
        runCurrent()
        first.pauseForSystem(); advanceUntilIdle()
        assertEquals(TurnStatus.Recovering, history.chats.getValue("gemini-chat").turns.last().status)

        val requests = mutableListOf<OpenAIRequest>()
        val second = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                requests += request
                emit(OpenAIStreamEvent.TextSnapshot("Recovered Gemini"))
                emit(OpenAIStreamEvent.Completed(JsonObject(emptyMap())))
            }
        })
        second.restorePending(); advanceUntilIdle()
        assertEquals("int_saved", requests.single().resumeResponseId)
        assertEquals("Recovered Gemini", history.chats.getValue("gemini-chat").turns.last().answer)
        assertEquals(TurnStatus.Completed, history.chats.getValue("gemini-chat").turns.last().status)

        val stopRunner = runner(object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                emit(OpenAIStreamEvent.ResponseCheckpoint("int_cancel"))
                awaitCancellation()
            }
        }, { _, id ->
            assertEquals("int_cancel", id)
            Json.parseToJsonElement("""{"id":"int_cancel","status":"cancelled","outputs":[{"type":"text","text":"Stopped Gemini"}]}""").jsonObject
        })
        val handle = stopRunner.start(SavedChat("gemini-stop", 1, null, listOf(ChatTurn(ChatMessage(MessageRole.User, "Hi"), AiConfiguration(geminiApi)))))
        runCurrent()
        stopRunner.stop("gemini-stop"); advanceUntilIdle()
        assertEquals(TurnStatus.Stopped, handle.state.value.turns.last().status)
        assertEquals("Stopped Gemini", handle.state.value.turns.last().answer)
    }

    @Test fun openUiPromptIsTheFirstResponsesDeveloperMessage() = runTest {
        val bodies = mutableListOf<JsonObject>()
        val runner = ChatRequestRunner(
            history = history,
            client = object : ChatClient {
                override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                    bodies += buildRequestBody(config, request)
                    emit(OpenAIStreamEvent.Completed(JsonObject(emptyMap())))
                }
            },
            cancelResponse = { _, _ -> JsonObject(emptyMap()) },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            onWorkStarted = {},
            onIdle = {},
            openUiPromptProvider = { "OPENUI_SYSTEM_PROMPT" },
        )
        suspend fun send(ai: AiConfiguration): JsonObject {
            val turns = listOf(
                ChatTurn(ChatMessage(MessageRole.User, "Hi"), ai, answer = "Hello", status = TurnStatus.Completed),
                ChatTurn(ChatMessage(MessageRole.User, "Continue"), ai),
            )
            runner.start(SavedChat("chat", 1, null, turns)).job.join()
            return bodies.last()
        }

        val ai = AiConfiguration(api, instructions = "Be brief.", openUi = true)
        val rich = send(ai)
        val input = rich.getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(listOf("developer", "user", "assistant", "user", "assistant", "user"), input.map { it.getValue("role").jsonPrimitive.content })
        val uiPrompt = input.first().getValue("content").jsonPrimitive.content
        assertTrue(uiPrompt.startsWith("OPENUI_SYSTEM_PROMPT"))
        assertTrue(uiPrompt.contains("Web Search First"))
        assertFalse(uiPrompt.contains(ai.instructions))
        assertFalse(rich.containsKey("instructions"))
        assertEquals("Additional instructions for this conversation:\nBe brief.", input[1].getValue("content").jsonPrimitive.content)
        assertEquals("root = Col([Text(\"Understood.\")])", input[2].getValue("content").jsonPrimitive.content)

        val chatGpt = api.copy(authentication = AuthenticationMethod.ChatGpt, protocol = ApiProtocol.ChatCompletions)
        val noPreset = send(ai.copy(api = chatGpt, instructions = ""))
        val noPresetInput = noPreset.getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(listOf("developer", "user", "assistant", "user"), noPresetInput.map { it.getValue("role").jsonPrimitive.content })
        assertEquals(input.first(), noPresetInput.first())
        assertEquals(input.drop(3), noPresetInput.drop(1))
        assertFalse(noPreset.containsKey("instructions"))

        val plain = send(ai.copy(openUi = false))
        assertEquals(noPresetInput.drop(1), plain.getValue("input").jsonArray.toList())
        assertEquals(ai.instructions, plain.getValue("instructions").jsonPrimitive.content)

        val gemini = send(ai.copy(api = api.copy(protocol = ApiProtocol.Gemini)))
        val geminiNoPreset = send(ai.copy(api = api.copy(protocol = ApiProtocol.Gemini), instructions = ""))
        val chat = send(ai.copy(api = api.copy(protocol = ApiProtocol.ChatCompletions)))
        assertEquals(uiPrompt, gemini.getValue("system_instruction").jsonPrimitive.content)
        assertEquals(uiPrompt, geminiNoPreset.getValue("system_instruction").jsonPrimitive.content)
        val geminiInput = gemini.getValue("input").jsonArray.map { step ->
            val obj = step.jsonObject
            obj.getValue("type").jsonPrimitive.content to
                obj.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
        }
        assertEquals(
            listOf(
                "user_input" to "Show the label \"Ready\".",
                "model_output" to "root = Col([Text(\"Ready\")])",
                "user_input" to "Additional instructions for this conversation:\nBe brief.",
                "model_output" to "root = Col([Text(\"Understood.\")])",
                "user_input" to "Hi",
                "model_output" to "Hello",
                "user_input" to "Continue",
            ),
            geminiInput,
        )
        val chatMessages = chat.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "user", "assistant", "user"), chatMessages.map { it.getValue("role").jsonPrimitive.content })
        assertEquals(uiPrompt, chatMessages.first().getValue("content").jsonPrimitive.content)
        assertEquals("Additional instructions for this conversation:\nBe brief.", chatMessages[1].getValue("content").jsonPrimitive.content)
    }

    @Test fun geminiRichUiExampleIsSentOnlyWithFullHistory() = runTest {
        val bodies = mutableListOf<JsonObject>()
        val engine = MockEngine { request ->
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            bodies += body
            if (body["previous_interaction_id"] == JsonPrimitive("turn-2")) {
                respond("""{"error":{"message":"Interaction not found"}}""", HttpStatusCode.NotFound)
            } else {
                val id = "turn-${bodies.size}"
                val completed = """{"event_type":"interaction.completed","interaction":{"id":"$id","status":"completed","outputs":[{"type":"text","text":"Reply"}]}}"""
                respond("data: $completed\n\n", headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
        HttpClient(engine).use { http ->
            val runner = ChatRequestRunner(history, OpenAIModel(http), { _, _ -> error("Unexpected cancellation") },
                backgroundScope, {}, {}, openUiPromptProvider = { "OPENUI_SYSTEM_PROMPT" })
            val ai = AiConfiguration(api.copy(baseUrl = GeminiBaseUrl, protocol = ApiProtocol.Gemini, backgroundResponses = false),
                instructions = "Reply in Chinese.", openUi = true)
            suspend fun send(text: String, previous: List<ChatTurn> = emptyList(), config: AiConfiguration = ai): List<ChatTurn> {
                val turns = previous + ChatTurn(ChatMessage(MessageRole.User, text), config)
                runner.start(SavedChat("chat", 1, null, turns)).job.join()
                return history.load("chat").turns
            }

            val first = send("First")
            val second = send("Second", first)
            val recovered = send("Third", second)
            send("Plain", config = ai.copy(openUi = false))

            fun input(index: Int) = bodies[index].getValue("input").jsonArray.map { step ->
                val value = step.jsonObject
                value.getValue("type").jsonPrimitive.content to
                    value.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
            }
            val example = listOf(
                "user_input" to "Show the label \"Ready\".",
                "model_output" to "root = Col([Text(\"Ready\")])",
                "user_input" to "Additional instructions for this conversation:\nReply in Chinese.",
                "model_output" to "root = Col([Text(\"Understood.\")])",
            )
            val firstInput = example + ("user_input" to "First")
            assertEquals(firstInput, input(0))
            assertFalse(bodies[0].getValue("system_instruction").jsonPrimitive.content.contains("Reply in Chinese."))
            assertEquals(JsonPrimitive("turn-1"), bodies[1]["previous_interaction_id"])
            assertEquals(listOf("user_input" to "Second"), input(1))
            assertEquals(JsonPrimitive("turn-2"), bodies[2]["previous_interaction_id"])
            assertEquals(listOf("user_input" to "Third"), input(2))
            assertNull(bodies[3]["previous_interaction_id"])
            assertEquals(firstInput + listOf("model_output" to "Reply", "user_input" to "Second",
                "model_output" to "Reply", "user_input" to "Third"), input(3))
            assertEquals(listOf("user_input" to "Plain"), input(4))
            assertEquals("Reply in Chinese.", bodies[4].getValue("system_instruction").jsonPrimitive.content)
            assertEquals(listOf("First", "Second", "Third"), recovered.map { it.user.text })
            assertEquals(listOf("Reply", "Reply", "Reply"), recovered.map { it.answer })
        }
    }

    @Test fun uploadProgressUpdatesTurnStateAndClearsWhenOutputStarts() = runTest {
        val releaseStream = CompletableDeferred<Unit>()
        val client = object : ChatClient {
            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                emit(OpenAIStreamEvent.UploadProgress(0L, 2_000_000L))
                emit(OpenAIStreamEvent.UploadProgress(1_000_000L, 2_000_000L))
                releaseStream.await()
                emit(OpenAIStreamEvent.TextDelta("Done"))
                emit(OpenAIStreamEvent.Completed(JsonObject(emptyMap())))
            }
        }
        val handle = runner(client).start(chat("upload-chat"))
        runCurrent()

        assertEquals(OpenAIStreamEvent.UploadProgress(1_000_000L, 2_000_000L), handle.state.value.turns.single().uploadProgress)
        releaseStream.complete(Unit)
        advanceUntilIdle()

        val finalTurn = handle.state.value.turns.single()
        assertNull(finalTurn.uploadProgress)
        assertEquals("Done", finalTurn.answer)
        assertEquals(TurnStatus.Completed, finalTurn.status)
        assertEquals("512 KB", formatUploadBytes(512L * 1024L))
        assertEquals("2.5 MB", formatUploadBytes((2.5 * 1024 * 1024).toLong()))
    }

    @Test fun handoffPendingPreUploadForwardsProgressAndAttachesRemoteRefBeforeStream() = runTest {
        val uploadStarted = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        val smallImage = OpenAIImage("data:image/webp;base64,UklGRh4AAABXRUJQVlA4TBEAAAAvAAAAAAfQ//73v/+BiOh/AAA=")
        // 1,500,000 base64 chars -> 1,125,000 decoded bytes (> 1 MB threshold)
        val largeImage = OpenAIImage("data:image/webp;base64," + "A".repeat(1_500_000))
        val geminiApi = api.copy(baseUrl = GeminiBaseUrl, protocol = ApiProtocol.Gemini, backgroundResponses = false)
        val endpointKey = geminiApi.remoteUploadEndpointKey()!!
        val expectedRef = RemoteImageRef(RemoteImageKind.GeminiFileUri, "https://example.test/files/pre", "image/webp", endpointKey)
        var streamedImages: List<OpenAIImage> = emptyList()

        val client = object : ChatClient {
            override suspend fun uploadImage(
                config: OpenAIModelConfig,
                image: OpenAIImage,
                onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
            ): RemoteImageRef {
                onProgress(560_000L, 1_125_000L)
                uploadStarted.complete(Unit)
                finishUpload.await()
                onProgress(1_125_000L, 1_125_000L)
                return expectedRef
            }

            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                streamedImages = request.messages.last().images
                emit(OpenAIStreamEvent.TextDelta("Instant"))
                emit(OpenAIStreamEvent.Completed(JsonObject(emptyMap())))
            }
        }
        val chatRunner = runner(client)
        assertNull("Images <= 1 MB should skip pre-upload", chatRunner.preUploadImage(geminiApi, smallImage))
        val pending = chatRunner.preUploadImage(geminiApi, largeImage)!!
        runCurrent()
        uploadStarted.await()

        val turn = ChatTurn(ChatMessage(MessageRole.User, "Check", listOf(largeImage)), AiConfiguration(geminiApi))
        val handle = chatRunner.start(
            SavedChat("preupload-chat", 1, null, listOf(turn)),
            pendingUploads = mapOf(largeImage.url to pending),
        )
        runCurrent()
        assertEquals(OpenAIStreamEvent.UploadProgress(560_000L, 1_125_000L), handle.state.value.turns.single().uploadProgress)

        finishUpload.complete(Unit)
        advanceUntilIdle()

        assertEquals(expectedRef, streamedImages.single().remoteRef)
        assertNull(handle.state.value.turns.single().uploadProgress)
        assertEquals("Instant", handle.state.value.turns.single().answer)
    }

    @Test fun preUploadFileRespectsThresholdHandsOffRefAndResolvesMimeTypes() = runTest {
        assertEquals("application/pdf", resolveMimeType("application/octet-stream", "notes.pdf"))
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            resolveMimeType(null, "spec.docx"),
        )
        assertEquals("text/plain", resolveMimeType(null, "Main.kt"))
        assertEquals("text/plain", refineMimeTypeWithContent("application/octet-stream", "hello = 1\n中文配置\n".toByteArray()))
        assertEquals("application/vnd.anki", refineMimeTypeWithContent("application/vnd.anki", byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x00)))
        assertEquals("PDF", fileTypeBadge(OpenAIFile("notes.pdf", "application/pdf", "data:application/pdf;base64,AA==")))

        val smallFile = OpenAIFile("a.txt", "text/plain", "data:text/plain;base64,aGk=", sizeBytes = 2L)
        val largeFile = OpenAIFile("big.pdf", "application/pdf", "data:application/pdf;base64," + "A".repeat(1_500_000), sizeBytes = 1_125_000L)
        val geminiApi = api.copy(baseUrl = GeminiBaseUrl, protocol = ApiProtocol.Gemini, backgroundResponses = false)
        val expectedRef = RemoteImageRef(RemoteImageKind.GeminiFileUri, "https://example.test/files/pdf-1", "application/pdf", geminiApi.remoteUploadEndpointKey()!!)
        var streamedFiles: List<OpenAIFile> = emptyList()

        val client = object : ChatClient {
            override suspend fun uploadFile(
                config: OpenAIModelConfig,
                file: OpenAIFile,
                onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
            ): RemoteImageRef {
                onProgress(1_125_000L, 1_125_000L)
                return expectedRef
            }

            override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
                streamedFiles = request.messages.last().files
                emit(OpenAIStreamEvent.TextDelta("Read PDF"))
                emit(OpenAIStreamEvent.Completed(JsonObject(emptyMap())))
            }
        }
        val chatRunner = runner(client)
        assertNull(chatRunner.preUploadFile(geminiApi, smallFile))
        val pending = chatRunner.preUploadFile(geminiApi, largeFile)!!
        val turn = ChatTurn(ChatMessage(MessageRole.User, "Summarize", files = listOf(largeFile)), AiConfiguration(geminiApi))
        val handle = chatRunner.start(
            SavedChat("file-preupload", 1, null, listOf(turn)),
            pendingUploads = mapOf(largeFile.dataUrl to pending),
        )
        advanceUntilIdle()
        assertEquals(expectedRef, streamedFiles.single().remoteRef)
        assertEquals("Read PDF", handle.state.value.turns.single().answer)
    }
}
