package app.touchai.core.openai

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

class OpenAIModel(private val httpClient: HttpClient) : ChatClient {
    override suspend fun uploadImage(
        config: OpenAIModelConfig,
        image: OpenAIImage,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): RemoteImageRef? {
        val endpointKey = config.remoteUploadEndpointKey() ?: return null
        val parsed = decodeInlineImage(image.url) ?: return null
        return uploadPayload(
            config = config,
            payload = UploadBinaryPayload("image.${parsed.extension}", parsed.mimeType, parsed.bytes),
            openAiPurpose = "vision",
            endpointKey = endpointKey,
            onProgress = onProgress,
        )
    }

    override suspend fun uploadFile(
        config: OpenAIModelConfig,
        file: OpenAIFile,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): RemoteImageRef? {
        val endpointKey = config.remoteUploadEndpointKey() ?: return null
        val bytes = decodeDataUrlBytes(file.dataUrl) ?: return null
        return uploadPayload(
            config = config,
            payload = UploadBinaryPayload(file.name.ifBlank { "file" }, file.mimeType.ifBlank { "application/octet-stream" }, bytes),
            openAiPurpose = "user_data",
            endpointKey = endpointKey,
            onProgress = onProgress,
        )
    }

    private suspend fun uploadPayload(
        config: OpenAIModelConfig,
        payload: UploadBinaryPayload,
        openAiPurpose: String,
        endpointKey: String,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): RemoteImageRef? = try {
        when (config.requestProtocol) {
            ApiProtocol.Gemini -> uploadGeminiFile(config, payload, endpointKey, onProgress)
            ApiProtocol.Responses -> uploadOpenAiFile(config, payload, openAiPurpose, endpointKey, onProgress)
            ApiProtocol.ChatCompletions -> null
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private suspend fun uploadGeminiFile(
        config: OpenAIModelConfig,
        payload: UploadBinaryPayload,
        endpointKey: String,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): RemoteImageRef? {
        val uploadUrl = buildGeminiUploadUrl(config.baseUrl) ?: return null
        onProgress(0L, payload.bytes.size.toLong())
        val contentType = try { ContentType.parse(payload.mimeType) } catch (_: Exception) { ContentType.Application.OctetStream }
        val response = coroutineScope {
            httpClient.post(uploadUrl) {
                authorize(config)
                timeout { requestTimeoutMillis = maxOf(config.timeoutMillis, 120_000L) }
                setBody(ProgressReadChannelContent(payload.bytes, contentType, this@coroutineScope, onProgress))
            }
        }
        if (!response.status.isSuccess()) return null
        var fileObj = Json.parseToJsonElement(response.bodyAsText()).jsonObject["file"] as? JsonObject ?: return null
        val fileName = fileObj.string("name")
        var state = fileObj.string("state")
        // Videos and large documents may briefly remain in PROCESSING until Gemini finishes indexing them.
        var polls = 0
        while (state == "PROCESSING" && !fileName.isNullOrBlank() && polls < GEMINI_FILE_POLL_LIMIT) {
            delay(GEMINI_FILE_POLL_INTERVAL_MS)
            polls++
            val statusUrl = "${config.baseUrl.trim().trimEnd('/')}/${fileName.trimStart('/')}"
            val statusResp = httpClient.get(statusUrl) {
                authorize(config)
                timeout { requestTimeoutMillis = 15_000L }
            }
            if (!statusResp.status.isSuccess()) break
            val parsed = Json.parseToJsonElement(statusResp.bodyAsText()).jsonObject
            fileObj = (parsed["file"] as? JsonObject) ?: parsed
            state = fileObj.string("state")
        }
        if (state == "FAILED" || state == "PROCESSING") return null
        val uri = fileObj.string("uri")?.takeIf(String::isNotBlank) ?: return null
        val resolvedMime = fileObj.string("mimeType")?.takeIf(String::isNotBlank) ?: payload.mimeType
        return RemoteImageRef(RemoteImageKind.GeminiFileUri, uri, resolvedMime, endpointKey)
    }

    private suspend fun uploadOpenAiFile(
        config: OpenAIModelConfig,
        payload: UploadBinaryPayload,
        purpose: String,
        endpointKey: String,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): RemoteImageRef? {
        val uploadUrl = "${config.baseUrl.trim().trimEnd('/')}/files"
        val boundary = "----TouchAiUpload${UUID.randomUUID().toString().replace("-", "")}"
        val multipartBytes = buildMultipartFileUpload(boundary, purpose, payload)
        onProgress(0L, multipartBytes.size.toLong())
        val response = coroutineScope {
            httpClient.post(uploadUrl) {
                authorize(config)
                timeout { requestTimeoutMillis = maxOf(config.timeoutMillis, 120_000L) }
                setBody(
                    ProgressReadChannelContent(
                        multipartBytes,
                        ContentType.MultiPart.FormData.withParameter("boundary", boundary),
                        this@coroutineScope,
                        onProgress,
                    ),
                )
            }
        }
        if (!response.status.isSuccess()) return null
        val id = Json.parseToJsonElement(response.bodyAsText()).jsonObject.string("id")?.takeIf(String::isNotBlank) ?: return null
        return RemoteImageRef(RemoteImageKind.OpenAiFileId, id, payload.mimeType, endpointKey)
    }

    override fun stream(config: OpenAIModelConfig, request: OpenAIRequest): Flow<OpenAIStreamEvent> = flow {
        var responseId = request.resumeResponseId
        if (responseId != null) {
            pollResponse(config, responseId)
        } else {
            emitAll(createStream(config, request) { responseId = it }.catch { error ->
                if (error is CancellationException) throw error
                if (error !is IOException && error !is HttpRequestTimeoutException && error !is ResponseInterruptedException) throw error
                val id = responseId
                if (id != null && config.recoverResponses) {
                    emit(OpenAIStreamEvent.RecoveryStatus("Reconnecting…"))
                    pollResponse(config, id)
                } else throw ResponseInterruptedException(
                    if (config.recoverResponses) "Connection interrupted before a response ID was received. The request cannot be recovered safely."
                    else "Connection interrupted. This request does not support server-side recovery.", error)
            })
        }
    }

    private fun createStream(config: OpenAIModelConfig, request: OpenAIRequest, onCheckpoint: (String) -> Unit): Flow<OpenAIStreamEvent> = flow {
        val originalEffort = config.reasoningEffort?.trim()?.takeIf(String::isNotEmpty)
        val originalTier = config.serviceTier?.trim()?.takeIf(String::isNotEmpty)
        var currentConfig = config.copy(reasoningEffort = originalEffort, serviceTier = originalTier)
        var currentRequest = request
        var includeSummary = true
        var includeStreamUsage = true
        val triedEfforts = linkedSetOf<String?>(originalEffort?.lowercase())
        val triedTiers = linkedSetOf<String?>(wireServiceTier(currentConfig.requestProtocol, originalTier))
        var attempts = 0
        val maxAttempts = 8
        while (attempts < maxAttempts) {
            attempts++
            val bodyWithSummary = buildRequestBody(currentConfig, currentRequest, includeReasoningSummary = includeSummary, includeStreamUsage = includeStreamUsage)
            val bodyWithoutSummary = buildRequestBody(currentConfig, currentRequest, includeReasoningSummary = false, includeStreamUsage = includeStreamUsage)
            val allowSummaryFallback = includeSummary && bodyWithSummary != bodyWithoutSummary && attempts < maxAttempts
            val allowStreamUsageFallback = includeStreamUsage && currentConfig.requestProtocol == ApiProtocol.ChatCompletions && attempts < maxAttempts
            val allowPreviousInteractionFallback = currentConfig.requestProtocol == ApiProtocol.Gemini &&
                !currentRequest.previousInteractionId.isNullOrBlank() && attempts < maxAttempts
            var rejectedSummary = false
            var rejectedStreamUsage = false
            var rejectedPreviousInteraction = false
            var rejectedRemoteImageRef = false
            var rejectedEffortBody: String? = null
            var rejectedTierBody: String? = null
            val allowRemoteImageFallback = attempts < maxAttempts &&
                currentRequest.messages.any { m ->
                    m.images.any { it.remoteRef != null } || m.files.any { it.remoteRef != null }
                }
            streamWithBody(
                config = currentConfig,
                requestBody = bodyWithSummary,
                allowSummaryFallback = allowSummaryFallback,
                allowStreamUsageFallback = allowStreamUsageFallback,
                allowPreviousInteractionFallback = allowPreviousInteractionFallback,
                allowRemoteImageFallback = allowRemoteImageFallback,
                allowEffortFallback = currentConfig.reasoningEffort != null && attempts < maxAttempts,
                allowServiceTierFallback = currentConfig.authentication != AuthenticationMethod.ChatGpt &&
                    wireServiceTier(currentConfig.requestProtocol, currentConfig.serviceTier) != null && attempts < maxAttempts,
                onConnected = {
                    if (originalEffort != null && currentConfig.reasoningEffort != originalEffort) {
                        emit(OpenAIStreamEvent.EffortAdjusted(originalEffort, currentConfig.reasoningEffort))
                    }
                    if (originalTier != null && wireServiceTier(currentConfig.requestProtocol, currentConfig.serviceTier) !=
                        wireServiceTier(currentConfig.requestProtocol, originalTier)) {
                        emit(OpenAIStreamEvent.ServiceTierAdjusted(originalTier, currentConfig.serviceTier))
                    }
                },
                onSummaryRejected = { rejectedSummary = true },
                onStreamUsageRejected = { rejectedStreamUsage = true },
                onPreviousInteractionRejected = { rejectedPreviousInteraction = true },
                onRemoteImageRejected = { rejectedRemoteImageRef = true },
                onEffortRejected = { rejectedEffortBody = it },
                onServiceTierRejected = { rejectedTierBody = it },
                onCheckpoint = onCheckpoint,
            )
            if (rejectedRemoteImageRef) {
                currentRequest = currentRequest.copy(
                    messages = currentRequest.messages.map { message ->
                        if (message.images.isEmpty() && message.files.isEmpty()) message
                        else message.copy(
                            images = message.images.map { it.copy(remoteRef = null) },
                            files = message.files.map { it.copy(remoteRef = null) },
                        )
                    },
                )
                continue
            }
            if (rejectedPreviousInteraction) {
                currentRequest = currentRequest.copy(previousInteractionId = null)
                continue
            }
            if (rejectedStreamUsage) {
                includeStreamUsage = false
                continue
            }
            if (rejectedSummary) {
                includeSummary = false
                continue
            }
            val tierError = rejectedTierBody
            if (tierError != null && originalTier != null) {
                val decision = nextFallbackServiceTier(currentConfig.requestProtocol, currentConfig.serviceTier, triedTiers)
                if (decision.shouldRetry && attempts < maxAttempts) {
                    triedTiers.add(wireServiceTier(currentConfig.requestProtocol, decision.nextTier))
                    currentConfig = currentConfig.copy(serviceTier = decision.nextTier)
                    continue
                }
                emit(OpenAIStreamEvent.ResponsePayload(JsonPrimitive(tierError)))
                val message = errorMessage(tierError)
                throw OpenAIRequestException(listOfNotNull("HTTP 400", message).joinToString(": "), 400)
            }
            val effortError = rejectedEffortBody
            if (effortError != null && originalEffort != null) {
                val decision = nextFallbackEffort(currentConfig.requestProtocol, originalEffort, triedEfforts, effortError)
                if (decision.shouldRetry && attempts < maxAttempts) {
                    triedEfforts.add(decision.nextEffort?.lowercase())
                    currentConfig = currentConfig.copy(reasoningEffort = decision.nextEffort)
                    continue
                }
                emit(OpenAIStreamEvent.ResponsePayload(JsonPrimitive(effortError)))
                val message = errorMessage(effortError)
                throw OpenAIRequestException(listOfNotNull("HTTP 400", message).joinToString(": "), 400)
            }
            return@flow
        }
    }

    private suspend fun FlowCollector<OpenAIStreamEvent>.postStreaming(
        config: OpenAIModelConfig,
        payloadBytes: ByteArray,
        handle: suspend FlowCollector<OpenAIStreamEvent>.(HttpResponse) -> Unit,
    ) {
        if (payloadBytes.size < UPLOAD_PROGRESS_MIN_BYTES) {
            httpClient.preparePost(buildRequestUrl(config)) {
                authorize(config)
                accept(ContentType.Text.EventStream)
                timeout { requestTimeoutMillis = config.timeoutMillis }
                setBody(ByteArrayContent(payloadBytes, ContentType.Application.Json))
            }.execute { response -> handle(this, response) }
            return
        }
        val totalBytes = payloadBytes.size.toLong()
        emit(OpenAIStreamEvent.UploadProgress(0L, totalBytes))
        val progressChannel = Channel<OpenAIStreamEvent.UploadProgress>(Channel.CONFLATED)
        val eventChannel = Channel<OpenAIStreamEvent>(Channel.RENDEZVOUS)
        coroutineScope {
            val worker = async {
                try {
                    httpClient.preparePost(buildRequestUrl(config)) {
                        authorize(config)
                        accept(ContentType.Text.EventStream)
                        timeout { requestTimeoutMillis = config.timeoutMillis }
                        setBody(ProgressReadChannelContent(payloadBytes, ContentType.Application.Json, this@async) { sent, total ->
                            progressChannel.trySend(OpenAIStreamEvent.UploadProgress(sent, total))
                        })
                    }.execute { response ->
                        progressChannel.close()
                        val emitter = FlowCollector<OpenAIStreamEvent> { eventChannel.send(it) }
                        handle(emitter, response)
                    }
                } finally {
                    progressChannel.close()
                    eventChannel.close()
                }
            }
            try {
                for (progress in progressChannel) emit(progress)
                for (event in eventChannel) emit(event)
                worker.await()
            } catch (error: Throwable) {
                worker.cancel()
                throw error
            }
        }
    }

    private suspend fun FlowCollector<OpenAIStreamEvent>.streamWithBody(
        config: OpenAIModelConfig,
        requestBody: JsonObject,
        allowSummaryFallback: Boolean,
        allowStreamUsageFallback: Boolean,
        allowPreviousInteractionFallback: Boolean,
        allowRemoteImageFallback: Boolean,
        allowEffortFallback: Boolean,
        allowServiceTierFallback: Boolean,
        onConnected: suspend FlowCollector<OpenAIStreamEvent>.() -> Unit,
        onSummaryRejected: () -> Unit,
        onStreamUsageRejected: () -> Unit,
        onPreviousInteractionRejected: () -> Unit,
        onRemoteImageRejected: () -> Unit,
        onEffortRejected: (String) -> Unit,
        onServiceTierRejected: (String) -> Unit,
        onCheckpoint: (String) -> Unit,
    ) {
        var responseId: String? = null
        postStreaming(config, encodeJsonUtf8(requestBody)) execute@{ response ->
            if (!response.status.isSuccess()) {
                val body = response.bodyAsText()
                if (allowPreviousInteractionFallback &&
                    (response.status == HttpStatusCode.NotFound ||
                        (response.status == HttpStatusCode.BadRequest && isPreviousInteractionRejected(body)))
                ) {
                    onPreviousInteractionRejected()
                    return@execute
                }
                if (response.status == HttpStatusCode.BadRequest) {
                    if (allowStreamUsageFallback && isStreamOptionsRejected(config, body)) {
                        onStreamUsageRejected()
                        return@execute
                    }
                    if (allowServiceTierFallback && isServiceTierRejected(config, body)) {
                        onServiceTierRejected(body)
                        return@execute
                    }
                    if (allowEffortFallback && isReasoningEffortRejected(config, body)) {
                        onEffortRejected(body)
                        return@execute
                    }
                    if (allowSummaryFallback && isReasoningSummaryRejected(config, body)) {
                        onSummaryRejected()
                        return@execute
                    }
                }
                if (allowRemoteImageFallback &&
                    (response.status == HttpStatusCode.BadRequest || response.status == HttpStatusCode.NotFound)
                ) {
                    onRemoteImageRejected()
                    return@execute
                }
                emit(OpenAIStreamEvent.ResponsePayload(JsonPrimitive(body)))
                val message = errorMessage(body) ?: response.status.description.takeIf(String::isNotBlank)
                throw OpenAIRequestException(listOfNotNull("HTTP ${response.status.value}", message).joinToString(": "), response.status.value)
            }
            val responseType = response.contentType()
            if (responseType != null && !responseType.match(ContentType.Text.EventStream)) {
                emit(OpenAIStreamEvent.ResponsePayload(JsonPrimitive(response.bodyAsText())))
                throw OpenAIStreamException("The endpoint did not return an event stream. Check the API protocol.")
            }

            val parser = SseByteParser()
            val channel = response.bodyAsChannel()
            val bytes = ByteArray(8192)
            var completed = false
            var pendingChatCompletion: JsonObject? = null
            var chatUsagePayload: JsonObject? = null
            var streamAccepted = false
            var pendingCheckpoint: String? = null
            var thinkingEmitted = false
            val receivedReasoning = StringBuilder()
            val receivedText = StringBuilder()
            val imageIds = mutableSetOf<String>()

            suspend fun acceptStream() {
                if (streamAccepted) return
                streamAccepted = true
                onConnected()
                pendingCheckpoint?.let {
                    onCheckpoint(it)
                    emit(OpenAIStreamEvent.ResponseCheckpoint(it))
                    pendingCheckpoint = null
                }
            }

            streamLoop@ while (!completed) {
                currentCoroutineContext().ensureActive()
                val count = channel.readAvailable(bytes, 0, bytes.size)
                if (count == -1) break
                for (event in parser.accept(bytes, count)) {
                    if (event.data == "[DONE]") break@streamLoop
                    if (event.data.isBlank()) continue
                    val payload = try { parseStreamPayload(event.data) }
                    catch (error: OpenAIStreamException) {
                        emit(OpenAIStreamEvent.ResponsePayload(JsonPrimitive(event.data)))
                        throw error
                    }
                    val decoded = decodeStreamPayload(config.requestProtocol, payload, event.name)
                    if (decoded.failure != null && !streamAccepted) {
                        if (allowPreviousInteractionFallback && isPreviousInteractionRejected(event.data)) {
                            onPreviousInteractionRejected()
                            return@execute
                        }
                        if (allowStreamUsageFallback && isStreamOptionsRejected(config, event.data)) {
                            onStreamUsageRejected()
                            return@execute
                        }
                        if (allowServiceTierFallback && isServiceTierRejected(config, event.data)) {
                            onServiceTierRejected(event.data)
                            return@execute
                        }
                        if (allowEffortFallback && isReasoningEffortRejected(config, event.data)) {
                            onEffortRejected(event.data)
                            return@execute
                        }
                        if (allowSummaryFallback && isReasoningSummaryRejected(config, event.data)) {
                            onSummaryRejected()
                            return@execute
                        }
                    }
                    emit(OpenAIStreamEvent.ResponsePayload(payload))
                    if (config.requestProtocol == ApiProtocol.ChatCompletions && payload["usage"] is JsonObject) {
                        chatUsagePayload = payload
                    }
                    if ((config.recoverResponses || config.requestProtocol == ApiProtocol.Gemini) && responseId == null) {
                        checkpointId(config.requestProtocol, payload)?.let {
                            responseId = it
                            if (streamAccepted) {
                                onCheckpoint(it)
                                emit(OpenAIStreamEvent.ResponseCheckpoint(it))
                            } else {
                                pendingCheckpoint = it
                            }
                        }
                    }
                    val hasVisibleProgress = decoded.thinkingStarted || decoded.reasoningDeltas.isNotEmpty() ||
                        decoded.finalReasoning != null || decoded.deltas.isNotEmpty() || decoded.finalText != null ||
                        decoded.images.isNotEmpty() || decoded.imageStatusChanged || decoded.searchStatus != null ||
                        decoded.citations.isNotEmpty() || decoded.completed != null
                    if (hasVisibleProgress) acceptStream()
                    if (decoded.thinkingStarted && !thinkingEmitted) {
                        thinkingEmitted = true
                        emit(OpenAIStreamEvent.ThinkingStarted)
                    }
                    if (decoded.newReasoningSection && receivedReasoning.isNotEmpty() && !receivedReasoning.endsWith("\n")) {
                        receivedReasoning.append("\n\n")
                        emit(OpenAIStreamEvent.ReasoningDelta("\n\n"))
                    }
                    decoded.reasoningDeltas.forEach { receivedReasoning.append(it); emit(OpenAIStreamEvent.ReasoningDelta(it)) }
                    decoded.finalReasoning?.let { finalReasoning ->
                        if (finalReasoning.startsWith(receivedReasoning.toString()) && finalReasoning.length > receivedReasoning.length) {
                            val remaining = finalReasoning.substring(receivedReasoning.length)
                            receivedReasoning.append(remaining)
                            emit(OpenAIStreamEvent.ReasoningDelta(remaining))
                        }
                    }
                    decoded.deltas.forEach { receivedText.append(it); emit(OpenAIStreamEvent.TextDelta(it)) }
                    decoded.finalText?.let { finalText ->
                        if (finalText.startsWith(receivedText.toString()) && finalText.length > receivedText.length) {
                            val remaining = finalText.substring(receivedText.length)
                            receivedText.append(remaining)
                            emit(OpenAIStreamEvent.TextDelta(remaining))
                        }
                    }
                    decoded.images.forEach { if (imageIds.add(it.id)) emit(OpenAIStreamEvent.ImageGenerated(it)) }
                    if (decoded.imageStatusChanged) emit(OpenAIStreamEvent.ImageGenerationStatus(decoded.imageStatus))
                    decoded.searchStatus?.let { emit(OpenAIStreamEvent.SearchStatus(it)) }
                    decoded.citations.forEach { emit(OpenAIStreamEvent.Citation(it)) }
                    decoded.failure?.let { throw it }
                    decoded.completed?.let {
                        if (config.requestProtocol == ApiProtocol.ChatCompletions) {
                            // Keep reading until [DONE]/EOF so trailing stream_options usage chunk is captured.
                            pendingChatCompletion = it
                        } else {
                            emit(OpenAIStreamEvent.Completed(it))
                            completed = true
                        }
                    }
                    if (completed) break@streamLoop
                }
            }
            if (!completed && pendingChatCompletion != null) {
                val base = pendingChatCompletion
                val merged = chatUsagePayload?.let { usageChunk ->
                    JsonObject(buildMap {
                        putAll(base)
                        usageChunk["usage"]?.let { put("usage", it) }
                        if (!base.containsKey("model")) usageChunk["model"]?.let { put("model", it) }
                        if (!base.containsKey("service_tier")) usageChunk["service_tier"]?.let { put("service_tier", it) }
                    })
                } ?: base
                emit(OpenAIStreamEvent.Completed(merged))
                completed = true
            }
            if (!completed) {
                throw ResponseInterruptedException("The connection ended before completion was confirmed.")
            }
        }
    }

    suspend fun cancelResponse(config: OpenAIModelConfig, id: String): JsonObject {
        val response = httpClient.post("${buildRequestUrl(config)}/${id.encodeURLPathPart()}/cancel") {
            authorize(config)
            contentType(ContentType.Application.Json); accept(ContentType.Application.Json)
            timeout { requestTimeoutMillis = config.timeoutMillis.coerceAtMost(15_000L) }
            setBody("{}")
        }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) throw OpenAIRequestException("Could not cancel response: HTTP ${response.status.value}.", response.status.value)
        return Json.parseToJsonElement(body).jsonObject
    }

    private suspend fun FlowCollector<OpenAIStreamEvent>.pollResponse(config: OpenAIModelConfig, id: String) {
        emit(OpenAIStreamEvent.ResponseCheckpoint(id))
        var retryMillis = 1_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            val response = try {
                val result = httpClient.get("${buildRequestUrl(config)}/${id.encodeURLPathPart()}") {
                    authorize(config)
                    accept(ContentType.Application.Json)
                    timeout { requestTimeoutMillis = config.timeoutMillis }
                }
                val body = result.bodyAsText()
                if (!result.status.isSuccess()) throw OpenAIRequestException("Could not recover response: HTTP ${result.status.value}.", result.status.value)
                Json.parseToJsonElement(body).jsonObject
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (!isTransientResponseError(error)) throw ResponseInterruptedException("Could not retrieve the saved response: ${error.message}", error)
                emit(OpenAIStreamEvent.RecoveryStatus("Waiting for connection…"))
                delay(retryMillis)
                retryMillis = (retryMillis * 2).coerceAtMost(30_000)
                continue
            }
            retryMillis = 1_000L
            emit(OpenAIStreamEvent.ResponsePayload(response))
            when (response.string("status")) {
                "queued", "in_progress" -> {
                    emit(OpenAIStreamEvent.RecoveryStatus("Waiting for response…"))
                    delay(2_000)
                }
                "completed", "cancelled", "failed", "incomplete", "requires_action" -> {
                    val output = readResponseOutput(config.requestProtocol, response)
                    if (output.reasoning.isNotEmpty()) emit(OpenAIStreamEvent.ReasoningSnapshot(output.reasoning))
                    emit(OpenAIStreamEvent.TextSnapshot(output.text))
                    output.images.forEach { emit(OpenAIStreamEvent.ImageGenerated(it)) }
                    output.citations.forEach { emit(OpenAIStreamEvent.Citation(it)) }
                    emit(OpenAIStreamEvent.RecoveryStatus(null))
                    when (response.string("status")) {
                        "completed" -> { emit(OpenAIStreamEvent.Completed(response)); return }
                        "cancelled" -> throw ResponseCancelledException(response)
                        "incomplete" -> throw incomplete((response["incomplete_details"] as? JsonObject)?.string("reason") ?: "generation stopped early")
                        "requires_action" -> throw incomplete("tool_calls")
                        else -> throw OpenAIRequestException(responseFailureMessage(config.requestProtocol, response))
                    }
                }
                else -> throw OpenAIStreamException("The saved response has an unsupported status.")
            }
        }
    }

    suspend fun complete(config: OpenAIModelConfig, request: OpenAIRequest): OpenAICompletion {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        var response: JsonObject? = null
        val images = mutableListOf<GeneratedImage>()
        stream(config, request).collect { event ->
            when (event) {
                is OpenAIStreamEvent.ReasoningDelta -> reasoning.append(event.text)
                is OpenAIStreamEvent.ReasoningSnapshot -> { reasoning.clear(); reasoning.append(event.text) }
                is OpenAIStreamEvent.TextDelta -> text.append(event.text)
                is OpenAIStreamEvent.TextSnapshot -> { text.clear(); text.append(event.text) }
                is OpenAIStreamEvent.Completed -> response = event.response
                is OpenAIStreamEvent.ImageGenerated -> images += event.value
                is OpenAIStreamEvent.UploadProgress,
                is OpenAIStreamEvent.ThinkingStarted,
                is OpenAIStreamEvent.SearchStatus, is OpenAIStreamEvent.Citation,
                is OpenAIStreamEvent.ImageGenerationStatus, is OpenAIStreamEvent.ResponsePayload,
                is OpenAIStreamEvent.EffortAdjusted, is OpenAIStreamEvent.ServiceTierAdjusted -> Unit
                is OpenAIStreamEvent.ResponseCheckpoint, is OpenAIStreamEvent.RecoveryStatus -> Unit
            }
        }
        return OpenAICompletion(text.toString(), response!!, images.distinctBy { it.id }, reasoning.toString())
    }
}

internal data class SseEvent(val name: String?, val data: String)
internal data class DecodedEvent(
    val deltas: List<String> = emptyList(),
    val reasoningDeltas: List<String> = emptyList(),
    val thinkingStarted: Boolean = false,
    val newReasoningSection: Boolean = false,
    val completed: JsonObject? = null,
    val failure: Exception? = null,
    val searchStatus: String? = null,
    val citations: List<WebCitation> = emptyList(),
    val images: List<GeneratedImage> = emptyList(),
    val finalText: String? = null,
    val finalReasoning: String? = null,
    val imageStatus: String? = null,
    val imageStatusChanged: Boolean = false,
)

/** Decode UTF-8 only after collecting a whole line, including across HTTP chunk boundaries. */
internal class SseByteParser {
    private val line = ByteArrayOutputStream()
    private val parser = SseParser()
    private var skipLf = false

    fun accept(bytes: ByteArray, count: Int): List<SseEvent> = buildList {
        for (index in 0 until count) {
            val value = bytes[index].toInt() and 0xff
            if (skipLf && value == 10) { skipLf = false; continue }
            skipLf = false
            if (value == 10 || value == 13) {
                parser.accept(line.toByteArray().toString(Charsets.UTF_8))?.let { add(it) }
                line.reset()
                skipLf = value == 13
            } else line.write(value)
        }
    }
}

/** An SSE event is dispatched only at a blank line. */
internal class SseParser {
    private var eventName: String? = null
    private val data = mutableListOf<String>()

    fun accept(line: String): SseEvent? {
        if (line.isEmpty()) {
            val event = if (data.isEmpty()) null else SseEvent(eventName, data.joinToString("\n"))
            eventName = null
            data.clear()
            return event
        }
        if (line.startsWith(':')) return null
        val field = line.substringBefore(':')
        val value = if (':' in line) line.substringAfter(':').removePrefix(" ") else ""
        when (field) {
            "event" -> eventName = value
            "data" -> data += value
        }
        return null
    }
}

internal fun decodeStreamEvent(protocol: ApiProtocol, event: SseEvent): DecodedEvent {
    if (event.data.isBlank()) return DecodedEvent()
    return decodeStreamPayload(protocol, parseStreamPayload(event.data), event.name)
}

private fun parseStreamPayload(data: String): JsonObject = try {
        Json.parseToJsonElement(data).jsonObject
    } catch (_: SerializationException) {
        throw OpenAIStreamException("The endpoint returned invalid stream JSON.")
    } catch (_: IllegalArgumentException) {
        throw OpenAIStreamException("The endpoint returned an invalid stream event.")
    }

private fun decodeStreamPayload(protocol: ApiProtocol, payload: JsonObject, name: String?): DecodedEvent {
    payload["error"]?.takeUnless { it == JsonNull }?.let { error ->
        val message = (error as? JsonObject)?.string("message") ?: "The API reported an error."
        return DecodedEvent(failure = OpenAIRequestException(message))
    }
    if (payload.string("type") == "error" || name == "error") {
        return DecodedEvent(failure = OpenAIRequestException(payload.string("message") ?: "The API reported a stream error."))
    }
    return when (protocol) {
        ApiProtocol.ChatCompletions -> decodeChatEvent(payload)
        ApiProtocol.Responses -> decodeResponseEvent(payload, name)
        ApiProtocol.Gemini -> decodeGeminiEvent(payload, name)
    }
}

/** Reads `{"error":{"message":…}}`, including Google's variant wrapped in an array. */
internal fun errorMessage(body: String): String? = try {
    val root = Json.parseToJsonElement(body)
    val value = (root as? JsonArray)?.firstOrNull() ?: root
    ((value as? JsonObject)?.get("error") as? JsonObject)?.string("message")?.takeIf(String::isNotBlank)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

internal fun isReasoningSummaryRejected(config: OpenAIModelConfig, body: String): Boolean {
    val lower = body.lowercase()
    if ("reasoning.summary" in lower || "reasoning summary" in lower || "reasoning summaries" in lower || "thinking_summaries" in lower) {
        return true
    }
    return config.requestProtocol == ApiProtocol.Responses && config.reasoningEffort == null && "reasoning" in lower
}

internal fun isStreamOptionsRejected(config: OpenAIModelConfig, body: String): Boolean {
    if (config.requestProtocol != ApiProtocol.ChatCompletions) return false
    val lower = body.lowercase()
    return "stream_options" in lower || "include_usage" in lower
}

internal fun isPreviousInteractionRejected(body: String): Boolean {
    val lower = body.lowercase()
    return "previous_interaction_id" in lower ||
        "previous interaction" in lower ||
        ("interaction" in lower && ("not found" in lower || "expired" in lower || "invalid" in lower || "cannot be found" in lower))
}

private fun decodeGeminiEvent(payload: JsonObject, name: String?): DecodedEvent =
    when (payload.string("event_type") ?: name) {
        "step.start" -> when ((payload["step"] as? JsonObject)?.string("type")) {
            "thought" -> DecodedEvent(thinkingStarted = true, newReasoningSection = true)
            "google_search_call" -> DecodedEvent(searchStatus = "Searching the web…")
            "google_search_result" -> DecodedEvent(searchStatus = "Web search complete")
            else -> DecodedEvent()
        }
        "step.delta" -> {
            val delta = payload["delta"] as? JsonObject
            // Google documents byte offsets for citations, so they are kept as sources without text positions.
            val citations = parseCitations(delta?.get("annotations"), textOffset = null) +
                parseCitations(delta?.takeIf { it.string("type") == "url_citation" }?.let { JsonArray(listOf(it)) }, textOffset = null)
            when (delta?.string("type")) {
                "text" -> DecodedEvent(deltas = listOfNotNull(delta.string("text")), citations = citations)
                "thought_summary", "thought" -> {
                    val thought = ((delta["content"] as? JsonObject)?.string("text") ?: delta.string("text"))?.takeIf(String::isNotEmpty)
                    DecodedEvent(reasoningDeltas = listOfNotNull(thought), thinkingStarted = true, citations = citations)
                }
                "google_search_call" -> DecodedEvent(searchStatus = "Searching the web…")
                "google_search_result" -> DecodedEvent(searchStatus = "Web search complete")
                else -> DecodedEvent(citations = citations)
            }
        }
        "interaction.created", "interaction.status_update", "interaction.completed" -> {
            val interaction = payload["interaction"] as? JsonObject
            val status = interaction?.string("status") ?: payload.string("status")
            val output = interaction?.let(::readInteractionOutput)
            when (status) {
                "completed" -> DecodedEvent(completed = interaction ?: payload, citations = output?.citations.orEmpty(),
                    finalText = output?.text?.takeIf(String::isNotEmpty), finalReasoning = output?.reasoning?.takeIf(String::isNotEmpty))
                "failed" -> DecodedEvent(failure = OpenAIRequestException(
                    ((interaction?.get("errors") as? JsonArray)?.firstOrNull() as? JsonObject)?.string("message") ?: "The Gemini request failed."))
                "incomplete" -> DecodedEvent(failure = incomplete("the model reached its output limit"))
                "cancelled" -> DecodedEvent(failure = ResponseCancelledException(interaction ?: payload),
                    citations = output?.citations.orEmpty(),
                    finalText = output?.text?.takeIf(String::isNotEmpty),
                    finalReasoning = output?.reasoning?.takeIf(String::isNotEmpty))
                "requires_action" -> DecodedEvent(failure = incomplete("tool_calls"))
                else -> DecodedEvent()
            }
        }
        null -> throw OpenAIStreamException("Expected Gemini events. Check the API protocol.")
        else -> DecodedEvent()
    }

/** Text, thoughts, and citations from a Gemini interaction's `steps` or `outputs`. */
fun readInteractionOutput(interaction: JsonObject): ResponseOutput {
    val text = StringBuilder()
    val citations = mutableListOf<WebCitation>()
    val steps = (interaction["steps"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val stepReasoning = steps.filter { it.string("type") == "thought" }.mapNotNull(::readInteractionThought).joinToString("\n\n")
    steps.filter { it.string("type") == "model_output" }.forEach { step ->
        (step["content"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it.string("type") == "text" }.forEach { part ->
            text.append(part.string("text").orEmpty())
            citations += parseCitations(part["annotations"], textOffset = null)
        }
    }
    val outputs = (interaction["outputs"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val reasoning = if (stepReasoning.isNotEmpty()) stepReasoning
    else outputs.filter { it.string("type") == "thought" }.mapNotNull(::readInteractionThought).joinToString("\n\n")
    if (text.isEmpty()) {
        outputs.filter { it.string("type") == "text" }.forEach { part ->
            text.append(part.string("text").orEmpty())
            citations += parseCitations(part["annotations"], textOffset = null)
        }
    }
    return ResponseOutput(text.toString(), emptyList(), citations, reasoning)
}

private fun readInteractionThought(item: JsonObject): String? {
    val parts = (item["summary"] as? JsonArray) ?: (item["content"] as? JsonArray)
    if (parts != null) {
        return parts.mapNotNull { element ->
            (element as? JsonObject)?.takeIf { it.string("type") == "text" || it.string("type") == null }?.string("text")?.takeIf(String::isNotEmpty)
        }.joinToString("").takeIf(String::isNotEmpty)
    }
    return ((item["summary"] as? JsonObject)?.string("text") ?: item.string("text"))?.takeIf(String::isNotEmpty)
}

fun readResponseOutput(protocol: ApiProtocol, response: JsonObject): ResponseOutput = when (protocol) {
    ApiProtocol.Gemini -> readInteractionOutput(response)
    else -> readResponseOutput(response)
}

private fun checkpointId(protocol: ApiProtocol, payload: JsonObject): String? = when (protocol) {
    ApiProtocol.Responses -> (payload["response"] as? JsonObject)?.string("id")
    ApiProtocol.Gemini -> (payload["interaction"] as? JsonObject)?.string("id")
        ?: payload.takeIf { it.string("event_type")?.startsWith("interaction.") == true }?.string("id")
    ApiProtocol.ChatCompletions -> null
}

private fun responseFailureMessage(protocol: ApiProtocol, response: JsonObject): String {
    val geminiError = ((response["errors"] as? JsonArray)?.firstOrNull() as? JsonObject)?.string("message")
    val openAiError = (response["error"] as? JsonObject)?.string("message")
    return when (protocol) {
        ApiProtocol.Gemini -> geminiError ?: openAiError ?: "The Gemini request failed."
        else -> openAiError ?: geminiError ?: "The API response failed."
    }
}

private fun decodeChatEvent(payload: JsonObject): DecodedEvent {
    val choices = payload["choices"] as? JsonArray
        ?: throw OpenAIStreamException("Expected Chat Completions events. Check the API protocol.")
    if (choices.isEmpty()) return DecodedEvent() // Usage-only event.
    val choice = choices.first().jsonObject
    val delta = choice["delta"] as? JsonObject
    val reasoning = listOfNotNull((delta?.string("reasoning_content") ?: delta?.string("reasoning"))?.takeIf(String::isNotEmpty))
    val text = listOfNotNull(delta?.string("content"), delta?.string("refusal"))
    val hasReasoningField = delta?.get("reasoning_content")?.takeUnless { it == JsonNull } != null ||
        delta?.get("reasoning")?.takeUnless { it == JsonNull } != null
    val finish = choice.string("finish_reason")
    return DecodedEvent(
        deltas = text,
        reasoningDeltas = reasoning,
        thinkingStarted = reasoning.isNotEmpty() || (hasReasoningField && text.isEmpty()),
        completed = if (finish == "stop") payload else null,
        failure = if (finish != null && finish != "stop") incomplete(finish) else null,
        citations = parseCitations(delta?.get("annotations")),
        images = (delta?.get("images") as? JsonArray).orEmpty().mapIndexed { index, element ->
            val image = element.jsonObject
            val url = (image["image_url"] as? JsonObject)?.string("url")
                ?: throw OpenAIStreamException("The generated image did not include an image URL.")
            GeneratedImage("${payload.string("id")}:image:${choice["index"] ?: 0}:${image["index"] ?: index}", OpenAIImage(url))
        },
    )
}

private fun incomplete(reason: String) = IncompleteResponseException(
    when (reason) {
        "length", "max_output_tokens" -> "the model reached its output limit"
        "content_filter" -> "the provider filtered the response"
        "tool_calls", "function_call" -> "the model requested a tool this app does not execute"
        else -> reason
    },
)

private fun decodeResponseEvent(payload: JsonObject, name: String?): DecodedEvent =
    when (payload.string("type") ?: name) {
        "response.output_item.added" ->
            if ((payload["item"] as? JsonObject)?.string("type") == "reasoning") DecodedEvent(thinkingStarted = true) else DecodedEvent()
        "response.reasoning_summary_part.added" ->
            DecodedEvent(thinkingStarted = true, newReasoningSection = true)
        "response.content_part.added" ->
            if ((payload["part"] as? JsonObject)?.string("type") == "reasoning_text") DecodedEvent(thinkingStarted = true, newReasoningSection = true)
            else DecodedEvent()
        "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
            DecodedEvent(reasoningDeltas = listOfNotNull(payload.string("delta")?.takeIf(String::isNotEmpty)), thinkingStarted = true)
        "response.output_text.delta", "response.refusal.delta" ->
            DecodedEvent(deltas = listOfNotNull(payload.string("delta")))
        "response.completed" -> {
            val response = payload["response"] as? JsonObject
                ?: throw OpenAIStreamException("The completion event did not include response data.")
            val output = readResponseOutput(response)
            DecodedEvent(completed = response, citations = output.citations, images = output.images,
                finalText = output.text, finalReasoning = output.reasoning.takeIf(String::isNotEmpty))
        }
        "response.output_item.done" -> DecodedEvent(images = listOfNotNull((payload["item"] as? JsonObject)?.let(::generatedImage)))
        "response.image_generation_call.in_progress", "response.image_generation_call.generating" ->
            DecodedEvent(imageStatus = "Generating image…", imageStatusChanged = true)
        "response.image_generation_call.completed" -> DecodedEvent(imageStatusChanged = true)
        "response.web_search_call.in_progress" -> DecodedEvent(searchStatus = "Preparing web search…")
        "response.web_search_call.searching" -> DecodedEvent(searchStatus = "Searching the web…")
        "response.web_search_call.completed" -> DecodedEvent(searchStatus = "Web search complete")
        "response.output_text.annotation.added" -> DecodedEvent(citations =
            payload["annotation"]?.let { parseCitations(JsonArray(listOf(it)), textOffset = null) }.orEmpty())
        "response.failed" -> {
            val response = payload["response"]?.jsonObject
            DecodedEvent(failure = OpenAIRequestException(
                (response?.get("error") as? JsonObject)?.string("message") ?: "The API response failed.",
            ))
        }
        "response.incomplete" -> {
            val response = payload["response"]?.jsonObject
            DecodedEvent(failure = incomplete(
                (response?.get("incomplete_details") as? JsonObject)?.string("reason") ?: "generation stopped early",
            ))
        }
        "response.cancelled" -> {
            val response = payload.getValue("response").jsonObject
            val output = readResponseOutput(response)
            DecodedEvent(failure = ResponseCancelledException(response), images = output.images, citations = output.citations,
                finalText = output.text, finalReasoning = output.reasoning.takeIf(String::isNotEmpty))
        }
        null -> throw OpenAIStreamException("Expected Responses events. Check the API protocol.")
        else -> DecodedEvent() // Other lifecycle events do not change the answer.
    }

fun readResponseOutput(response: JsonObject): ResponseOutput {
    var textOffset = 0
    val text = StringBuilder()
    val citations = mutableListOf<WebCitation>()
    val items = (response["output"] as? JsonArray).orEmpty()
    val reasoning = items.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        if (item.string("type") != "reasoning") return@mapNotNull null
        val contentParts = (item["content"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.takeIf { part -> part.string("type") == "reasoning_text" }?.string("text")?.takeIf(String::isNotEmpty) }
        val summaryParts = (item["summary"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.takeIf { part -> part.string("type") == "summary_text" }?.string("text")?.takeIf(String::isNotEmpty) }
        (contentParts.ifEmpty { summaryParts }).joinToString("\n\n").takeIf(String::isNotEmpty)
    }.joinToString("\n\n")
    items.filter { it.jsonObject.string("type") == "message" }.forEach { item ->
        (item.jsonObject["content"] as? JsonArray).orEmpty().forEach { content ->
            val part = content.jsonObject
            citations += parseCitations(part["annotations"], textOffset)
            val value = (part.string("text") ?: part.string("refusal")).orEmpty()
            text.append(value); textOffset += value.length
        }
    }
    return ResponseOutput(text.toString(), items.mapNotNull { generatedImage(it.jsonObject) }, citations, reasoning)
}

fun isTransientResponseError(error: Exception): Boolean = error is IOException || error is HttpRequestTimeoutException ||
    (error is OpenAIRequestException && (error.httpStatus in listOf(408, 429) || (error.httpStatus ?: 0) >= 500))

private fun generatedImage(item: JsonObject): GeneratedImage? {
    if (item.string("type") != "image_generation_call") return null
    val result = item.string("result")?.takeIf { it.isNotEmpty() } ?: return null
    val id = item.string("id") ?: throw OpenAIStreamException("The generated image did not include an ID.")
    val mime = when (item.string("output_format") ?: "png") {
        "png" -> "image/png"
        "jpeg", "jpg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> throw OpenAIStreamException("The generated image uses an unsupported format.")
    }
    return GeneratedImage(id, OpenAIImage("data:$mime;base64,$result"))
}

internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun parseCitations(value: JsonElement?, textOffset: Int? = 0): List<WebCitation> = (value as? JsonArray).orEmpty().mapNotNull { element ->
    val annotation = element as? JsonObject ?: return@mapNotNull null
    if (annotation.string("type") != "url_citation") return@mapNotNull null
    val citation = annotation["url_citation"] as? JsonObject ?: annotation
    val url = citation.string("url") ?: return@mapNotNull null
    val uri = try { java.net.URI(url) } catch (_: java.net.URISyntaxException) { return@mapNotNull null }
    if (uri.scheme !in listOf("https", "http") || uri.host.isNullOrBlank()) return@mapNotNull null
    WebCitation(url, citation.string("title") ?: uri.host,
        textOffset?.let { offset -> (citation["start_index"] as? JsonPrimitive)?.intOrNull?.plus(offset) },
        textOffset?.let { offset -> (citation["end_index"] as? JsonPrimitive)?.intOrNull?.plus(offset) })
}

@OptIn(ExperimentalSerializationApi::class)
private fun encodeJsonUtf8(value: JsonObject): ByteArray = ByteArrayOutputStream().apply {
    Json.encodeToStream(JsonObject.serializer(), value, this)
}.toByteArray()

private const val UPLOAD_PROGRESS_MIN_BYTES = 64 * 1024
private const val UPLOAD_CHUNK_BYTES = 16 * 1024
private const val UPLOAD_PROGRESS_INTERVAL_NANOS = 80_000_000L

private const val GEMINI_FILE_POLL_LIMIT = 30
private const val GEMINI_FILE_POLL_INTERVAL_MS = 1_000L

private data class DecodedInlineImage(val mimeType: String, val extension: String, val bytes: ByteArray)
private data class UploadBinaryPayload(val fileName: String, val mimeType: String, val bytes: ByteArray)

private fun decodeDataUrlBytes(url: String): ByteArray? {
    if (!url.startsWith("data:")) return null
    val marker = url.indexOf(";base64,")
    if (marker < 0) return null
    val payload = url.substring(marker + ";base64,".length)
    if (payload.isEmpty()) return null
    return try { Base64.getDecoder().decode(payload) } catch (_: IllegalArgumentException) { null }
}

private fun decodeInlineImage(url: String): DecodedInlineImage? {
    if (!url.startsWith("data:image/")) return null
    val marker = url.indexOf(";base64,", startIndex = "data:image/".length)
    if (marker < 0) return null
    val subtype = url.substring("data:image/".length, marker)
    val ext = when (subtype) {
        "png" -> "png"
        "jpeg" -> "jpg"
        "webp" -> "webp"
        "gif" -> "gif"
        else -> return null
    }
    val payload = url.substring(marker + ";base64,".length)
    if (payload.isEmpty()) return null
    val bytes = try { Base64.getDecoder().decode(payload) } catch (_: IllegalArgumentException) { return null }
    return DecodedInlineImage("image/$subtype", ext, bytes)
}

internal fun buildGeminiUploadUrl(baseUrl: String): String? {
    val trimmed = baseUrl.trim().trimEnd('/')
    val versionIdx = trimmed.lastIndexOf("/v1")
    if (versionIdx < 0) return null
    return "${trimmed.substring(0, versionIdx)}/upload${trimmed.substring(versionIdx)}/files?uploadType=media"
}

private fun buildMultipartFileUpload(boundary: String, purpose: String, payload: UploadBinaryPayload): ByteArray {
    val safeName = payload.fileName.replace("\"", "_").replace("\r", "").replace("\n", "")
    val out = ByteArrayOutputStream()
    fun writeAscii(text: String) = out.write(text.toByteArray(Charsets.UTF_8))
    writeAscii("--$boundary\r\n")
    writeAscii("Content-Disposition: form-data; name=\"purpose\"\r\n\r\n")
    writeAscii("$purpose\r\n")
    writeAscii("--$boundary\r\n")
    writeAscii("Content-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\n")
    writeAscii("Content-Type: ${payload.mimeType}\r\n\r\n")
    out.write(payload.bytes)
    writeAscii("\r\n--$boundary--\r\n")
    return out.toByteArray()
}

private class ProgressReadChannelContent(
    private val bytes: ByteArray,
    override val contentType: ContentType,
    private val scope: CoroutineScope,
    private val onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
) : OutgoingContent.ReadChannelContent() {
    override val contentLength: Long = bytes.size.toLong()

    override fun readFrom(): ByteReadChannel = scope.writer(Dispatchers.IO, autoFlush = true) {
        val total = bytes.size.toLong()
        var offset = 0
        var lastReport = System.nanoTime()
        while (offset < bytes.size) {
            val count = minOf(UPLOAD_CHUNK_BYTES, bytes.size - offset)
            channel.writeFully(bytes, offset, offset + count)
            channel.flush()
            offset += count
            val now = System.nanoTime()
            if (offset == bytes.size || now - lastReport >= UPLOAD_PROGRESS_INTERVAL_NANOS) {
                onProgress(offset.toLong(), total)
                lastReport = now
            }
        }
    }.channel
}
