package app.touchai.core.openai

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

interface RequestLogSink {
    suspend fun started(record: RequestLogRecord)
    suspend fun finished(record: RequestLogRecord)
}

data class RequestLogRecord(val id: String, val startedAt: Long, val data: JsonObject) {
    val status: String get() = data.getValue("status").jsonPrimitive.content
    fun json(): JsonObject = JsonObject(data + mapOf("id" to JsonPrimitive(id), "startedAt" to JsonPrimitive(startedAt)))
}

/** Records request metadata and full response output, with credentials redacted. */
class LoggingChatClient(private val client: ChatClient, private val logs: RequestLogSink) : ChatClient {
    override suspend fun uploadImage(
        config: OpenAIModelConfig,
        image: OpenAIImage,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): RemoteImageRef? = client.uploadImage(config, image, onProgress)

    override suspend fun uploadFile(
        config: OpenAIModelConfig,
        file: OpenAIFile,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): RemoteImageRef? = client.uploadFile(config, file, onProgress)

    override fun stream(config: OpenAIModelConfig, request: OpenAIRequest) = flow {
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000
        val record = RequestLogRecord(UUID.randomUUID().toString(), System.currentTimeMillis(), buildJsonObject {
            put("status", "Running")
            put("purpose", request.purpose.name)
            request.presetName?.let { put("preset", it) }
            request.connectionId?.let { put("connectionId", it) }
            put("endpoint", buildRequestUrl(config))
            put("protocol", config.protocol.label)
            put("authentication", config.authentication.label)
            put("model", config.model)
            config.reasoningEffort?.let { put("reasoningEffort", it) }
            if (config.authentication != AuthenticationMethod.ChatGpt) {
                wireServiceTier(config.requestProtocol, config.serviceTier)?.let { put("serviceTier", it) }
            }
            put("webSearch", config.webSearch)
            put("timeoutMillis", config.timeoutMillis)
            put("backgroundResponses", config.recoverResponses)
            request.resumeResponseId?.let { put("responseId", it) }
            put("instructions", request.instructions)
            request.responsesDeveloperMessage?.let { put("developerMessage", it) }
            if (request.openingMessages.isNotEmpty()) {
                putJsonArray("openingMessages") {
                    request.openingMessages.forEach { message -> add(buildJsonObject {
                        put("role", message.role.value)
                        put("text", message.text)
                    }) }
                }
            }
            put("messageCount", request.messages.size)
            put("imageCount", request.messages.sumOf { it.images.size })
            val fileCount = request.messages.sumOf { it.files.size }
            if (fileCount > 0) put("fileCount", fileCount)
            put("inputCharacters", request.instructions.length + request.responsesDeveloperMessage.orEmpty().length +
                request.openingMessages.sumOf { it.text.length } + request.messages.sumOf { it.text.length })
            putJsonArray("messages") {
                request.messages.forEach { message -> add(buildJsonObject {
                    put("role", message.role.value)
                    put("text", message.text)
                    put("imageCount", message.images.size)
                    putJsonArray("imageDetail") { message.images.forEach { add(it.detail) } }
                    if (message.files.isNotEmpty()) {
                        putJsonArray("files") {
                            message.files.forEach { file ->
                                add(buildJsonObject {
                                    put("name", file.name)
                                    put("mimeType", file.mimeType)
                                    put("sizeBytes", file.sizeBytes)
                                })
                            }
                        }
                    }
                }) }
            }
        })
        var status = "Completed"
        var failure: Exception? = null
        var firstReasoningMillis: Long? = null
        var firstTextMillis: Long? = null
        var reasoningCharacters = 0
        var outputCharacters = 0
        var textChunks = 0
        val reasoningText = StringBuilder()
        val outputText = StringBuilder()
        val images = linkedMapOf<String, GeneratedImage>()
        var responsePayload: JsonElement? = null
        val responseEvents = mutableListOf<JsonElement>()
        var responseId = request.resumeResponseId
        var adjustedEffort: String? = null
        var effortWasAdjusted = false
        var adjustedServiceTier: String? = null
        var serviceTierWasAdjusted = false
        // Finish is non-cancellable so Stop records the partial result as well.
        try {
            logs.started(record.copy(data = redactLogCredentials(record.data, config.apiKey).jsonObject))
            client.stream(config, request).collect { event ->
                if (event is OpenAIStreamEvent.TextDelta) {
                    if (firstTextMillis == null && event.text.isNotEmpty()) firstTextMillis = elapsed()
                    outputCharacters += event.text.length
                    textChunks++
                    outputText.append(event.text)
                }
                when (event) {
                    is OpenAIStreamEvent.ThinkingStarted -> {
                        if (firstReasoningMillis == null) firstReasoningMillis = elapsed()
                    }
                    is OpenAIStreamEvent.ReasoningDelta -> {
                        if (firstReasoningMillis == null && event.text.isNotEmpty()) firstReasoningMillis = elapsed()
                        reasoningCharacters += event.text.length
                        reasoningText.append(event.text)
                    }
                    is OpenAIStreamEvent.ReasoningSnapshot -> {
                        reasoningText.clear(); reasoningText.append(event.text); reasoningCharacters = event.text.length
                        if (firstReasoningMillis == null && event.text.isNotEmpty()) firstReasoningMillis = elapsed()
                    }
                    is OpenAIStreamEvent.TextSnapshot -> {
                        outputText.clear(); outputText.append(event.text); outputCharacters = event.text.length
                        if (firstTextMillis == null && event.text.isNotEmpty()) firstTextMillis = elapsed()
                    }
                    is OpenAIStreamEvent.ResponseCheckpoint -> responseId = event.id
                    is OpenAIStreamEvent.ImageGenerated -> images[event.value.id] = event.value
                    is OpenAIStreamEvent.Completed -> responsePayload = event.response
                    is OpenAIStreamEvent.ResponsePayload -> responseEvents += event.value
                    is OpenAIStreamEvent.EffortAdjusted -> {
                        effortWasAdjusted = true
                        adjustedEffort = event.applied
                    }
                    is OpenAIStreamEvent.ServiceTierAdjusted -> {
                        serviceTierWasAdjusted = true
                        adjustedServiceTier = event.applied
                    }
                    else -> Unit
                }
                emit(event)
            }
        } catch (error: CancellationException) {
            status = if (error is UserRequestedCancellation) "Cancelled" else "Interrupted"
            if (error is UserRequestedCancellation) error.response?.let { response ->
                responsePayload = response
                val output = readResponseOutput(config.requestProtocol, response)
                if (output.reasoning.isNotEmpty()) {
                    reasoningText.clear(); reasoningText.append(output.reasoning); reasoningCharacters = output.reasoning.length
                }
                if (output.text.isNotEmpty() || response["status"]?.jsonPrimitive?.content == "completed") {
                    outputText.clear(); outputText.append(output.text); outputCharacters = output.text.length
                }
                output.images.forEach { images[it.id] = it }
                if (response["status"]?.jsonPrimitive?.content == "completed") status = "Completed"
            }
            throw error
        } catch (error: Exception) {
            status = when (error) {
                is IncompleteResponseException -> "Incomplete"
                is ResponseInterruptedException -> "Interrupted"
                is ResponseCancelledException -> "Cancelled"
                else -> "Failed"
            }
            failure = error
            throw error
        } finally {
            val effectiveConfig = config.copy(
                serviceTier = if (serviceTierWasAdjusted) adjustedServiceTier else config.serviceTier,
            )
            val parsedUsage = (responsePayload as? JsonObject)?.let { payload ->
                extractApiUsage(
                    protocol = effectiveConfig.requestProtocol,
                    response = payload,
                    fallbackModel = effectiveConfig.model,
                    fallbackServiceTier = wireServiceTier(effectiveConfig.requestProtocol, effectiveConfig.serviceTier),
                )
            }
            val estimatedCost = parsedUsage?.let { estimateApiCost(effectiveConfig, it, record.startedAt) }
            val result = buildJsonObject {
                put("status", status)
                responseId?.let { put("responseId", it) }
                if (effortWasAdjusted) put("appliedReasoningEffort", adjustedEffort ?: "default")
                if (serviceTierWasAdjusted) put("appliedServiceTier", adjustedServiceTier ?: "default")
                put("durationMillis", elapsed())
                firstReasoningMillis?.let { put("firstReasoningMillis", it) }
                firstTextMillis?.let { put("firstTextMillis", it) }
                if (reasoningCharacters > 0) put("reasoningCharacters", reasoningCharacters)
                put("outputCharacters", outputCharacters)
                put("textChunks", textChunks)
                put("outputImageCount", images.size)
                parsedUsage?.let { put("usage", it.toJson()) }
                estimatedCost?.let { put("cost", it.toJson()) }
                putJsonObject("output") {
                    if (reasoningText.isNotEmpty()) put("reasoning", reasoningText.toString())
                    put("text", outputText.toString())
                    putJsonArray("images") { images.values.forEach { generated -> add(buildJsonObject {
                        put("id", generated.id); put("url", generated.image.url)
                    }) } }
                    responsePayload?.let { put("response", it) }
                    put("events", JsonArray(responseEvents))
                    failure?.message?.let { put("error", it) }
                }
                failure?.let { error ->
                    put("errorType", throwableTypeName(error))
                    val causes = collectCauseChain(error)
                    if (causes.isNotEmpty()) {
                        put("errorCauseType", throwableTypeName(causes.last()))
                        put("errorCause", causes.joinToString(" <- ", transform = ::formatThrowableSummary))
                    }
                    val suppressed = collectSuppressed(error, causes)
                    if (suppressed.isNotEmpty()) {
                        putJsonArray("errorSuppressed") {
                            suppressed.forEach { suppressedError ->
                                val chain = listOf(suppressedError) + collectCauseChain(suppressedError)
                                add(chain.joinToString(" <- ", transform = ::formatThrowableSummary))
                            }
                        }
                    }
                }
                (failure as? OpenAIRequestException)?.httpStatus?.let { put("httpStatus", it) }
            }
            withContext(NonCancellable) {
                logs.finished(record.copy(data = redactLogCredentials(JsonObject(record.data + result), config.apiKey).jsonObject))
            }
        }
    }
}

private fun throwableTypeName(error: Throwable): String =
    error.javaClass.simpleName.ifBlank { error.javaClass.name }

private fun formatThrowableSummary(error: Throwable): String {
    val type = throwableTypeName(error)
    val message = error.message?.trim()?.takeIf(String::isNotEmpty)
    return if (message != null) "$type: $message" else type
}

private fun collectCauseChain(error: Throwable, maxDepth: Int = 8): List<Throwable> {
    val causes = mutableListOf<Throwable>()
    val seen = mutableSetOf<Throwable>(error)
    var current = error.cause
    while (current != null && seen.add(current) && causes.size < maxDepth) {
        causes += current
        current = current.cause
    }
    return causes
}

private fun collectSuppressed(error: Throwable, causes: List<Throwable>, maxCount: Int = 4): List<Throwable> {
    val seen = mutableSetOf<Throwable>(error).apply { addAll(causes) }
    val result = mutableListOf<Throwable>()
    for (node in listOf(error) + causes) {
        for (suppressed in node.suppressed) {
            if (seen.add(suppressed)) {
                result += suppressed
                if (result.size >= maxCount) return result
            }
        }
    }
    return result
}

internal fun redactLogCredentials(value: JsonElement, apiKey: String): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.mapValues { (key, item) ->
        if (key.lowercase().replace("_", "").replace("-", "") in setOf(
                "authorization", "apikey", "accesstoken", "refreshtoken", "idtoken", "password", "secret", "cookie", "setcookie")) JsonPrimitive("[REDACTED]")
        else redactLogCredentials(item, apiKey)
    })
    is JsonArray -> JsonArray(value.map { redactLogCredentials(it, apiKey) })
    is JsonPrimitive -> if (value.isString && apiKey.isNotEmpty()) JsonPrimitive(value.content.replace(apiKey, "[REDACTED]")) else value
}
