package app.touchai.core.openai

import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*

enum class ApiProtocol(val label: String, val path: String) {
    ChatCompletions("Chat Completions", "chat/completions"),
    Responses("Responses", "responses"),
    /** Google's Interactions API, which supports Google Search grounding. */
    Gemini("Gemini", "interactions"),
}

/** Base URL for Google's native Gemini API, used with [ApiProtocol.Gemini]. */
const val GeminiBaseUrl = "https://generativelanguage.googleapis.com/v1beta"

enum class AuthenticationMethod(val label: String) { ApiKey("API key"), ChatGpt("ChatGPT") }

data class OpenAIModelConfig(
    val apiKey: String = "",
    val model: String = "",
    val baseUrl: String = "https://api.openai.com/v1",
    val protocol: ApiProtocol = ApiProtocol.ChatCompletions,
    val reasoningEffort: String? = null,
    val serviceTier: String? = null,
    val webSearch: Boolean = true,
    val timeoutMillis: Long = 120_000L,
    val backgroundResponses: Boolean = false,
    val authentication: AuthenticationMethod = AuthenticationMethod.ApiKey,
    val chatGptAccountId: String? = null,
) {
    val requestProtocol: ApiProtocol get() = if (authentication == AuthenticationMethod.ChatGpt) ApiProtocol.Responses else protocol
    val recoverResponses: Boolean get() = authentication == AuthenticationMethod.ApiKey &&
        protocol in listOf(ApiProtocol.Responses, ApiProtocol.Gemini) && backgroundResponses
}

enum class RemoteImageKind { GeminiFileUri, OpenAiFileId }

data class RemoteImageRef(
    val kind: RemoteImageKind,
    val value: String,
    val mimeType: String,
    val endpointKey: String,
)

fun OpenAIModelConfig.remoteUploadEndpointKey(): String? {
    if (authentication != AuthenticationMethod.ApiKey || apiKey.isBlank()) return null
    if (requestProtocol != ApiProtocol.Gemini && requestProtocol != ApiProtocol.Responses) return null
    val normalizedUrl = baseUrl.trim().trimEnd('/')
    if (normalizedUrl.isEmpty()) return null
    val keyDigest = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray(Charsets.UTF_8))
    val keyHash = keyDigest.take(8).joinToString("") { "%02x".format(it) }
    return "${requestProtocol.name}|$normalizedUrl|$keyHash"
}

data class OpenAIImage(
    val url: String,
    val detail: String = "auto",
    val remoteRef: RemoteImageRef? = null,
)
data class OpenAIFile(
    val name: String,
    val mimeType: String,
    val dataUrl: String,
    val sizeBytes: Long = 0L,
    val remoteRef: RemoteImageRef? = null,
)
data class GeneratedImage(val id: String, val image: OpenAIImage)
enum class MessageRole(val value: String) { User("user"), Assistant("assistant") }

data class ChatMessage(
    val role: MessageRole,
    val text: String,
    val images: List<OpenAIImage> = emptyList(),
    val files: List<OpenAIFile> = emptyList(),
)

enum class RequestPurpose { Chat, Retry, Resume, ConnectionTest }

data class OpenAIRequest(
    val messages: List<ChatMessage>,
    val instructions: String = "",
    val purpose: RequestPurpose = RequestPurpose.Chat,
    val presetName: String? = null,
    val resumeResponseId: String? = null,
    val connectionId: String? = null,
    val previousInteractionId: String? = null,
    val responsesDeveloperMessage: String? = null,
    /**
     * Synthetic opening turns inserted after the static system/developer prompt and before the user's
     * chat history (omitted when chaining Gemini via [previousInteractionId]).
     */
    val openingMessages: List<ChatMessage> = emptyList(),
)

sealed interface OpenAIStreamEvent {
    data class UploadProgress(val sentBytes: Long, val totalBytes: Long) : OpenAIStreamEvent
    data object ThinkingStarted : OpenAIStreamEvent
    data class ReasoningDelta(val text: String) : OpenAIStreamEvent
    data class ReasoningSnapshot(val text: String) : OpenAIStreamEvent
    data class TextDelta(val text: String) : OpenAIStreamEvent
    data class Completed(val response: JsonObject) : OpenAIStreamEvent
    data class SearchStatus(val status: String) : OpenAIStreamEvent
    data class Citation(val source: WebCitation) : OpenAIStreamEvent
    data class ImageGenerated(val value: GeneratedImage) : OpenAIStreamEvent
    data class ImageGenerationStatus(val status: String?) : OpenAIStreamEvent
    data class ResponsePayload(val value: JsonElement) : OpenAIStreamEvent
    data class ResponseCheckpoint(val id: String) : OpenAIStreamEvent
    data class RecoveryStatus(val status: String?) : OpenAIStreamEvent
    data class TextSnapshot(val text: String) : OpenAIStreamEvent
    data class EffortAdjusted(val requested: String, val applied: String?) : OpenAIStreamEvent
    data class ServiceTierAdjusted(val requested: String, val applied: String?) : OpenAIStreamEvent
}

data class WebCitation(
    val url: String,
    val title: String,
    val startIndex: Int? = null,
    val endIndex: Int? = null,
)

interface ChatClient {
    fun stream(config: OpenAIModelConfig, request: OpenAIRequest): Flow<OpenAIStreamEvent>
    suspend fun uploadImage(
        config: OpenAIModelConfig,
        image: OpenAIImage,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): RemoteImageRef? = null
    suspend fun uploadFile(
        config: OpenAIModelConfig,
        file: OpenAIFile,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): RemoteImageRef? = null
}

data class OpenAICompletion(
    val text: String,
    val response: JsonObject,
    val images: List<GeneratedImage> = emptyList(),
    val reasoning: String = "",
)
class OpenAIRequestException(message: String, val httpStatus: Int? = null) : Exception(message)
class OpenAIStreamException(message: String) : Exception(message)
class IncompleteResponseException(val reason: String) : Exception("Answer incomplete: $reason")
class ResponseInterruptedException(message: String, cause: Throwable? = null) : Exception(message, cause)
class ResponseCancelledException(val response: JsonObject) : Exception("The provider cancelled this response.")
class UserRequestedCancellation(val response: JsonObject? = null) : kotlinx.coroutines.CancellationException("Stopped by user")

data class ResponseOutput(
    val text: String,
    val images: List<GeneratedImage>,
    val citations: List<WebCitation>,
    val reasoning: String = "",
)

fun buildRequestUrl(config: OpenAIModelConfig): String =
    if (config.authentication == AuthenticationMethod.ChatGpt) "${ChatGptOAuth.Resource}/responses"
    else "${config.baseUrl.trimEnd('/')}/${config.protocol.path}"

/** Google uses its own key header; OpenAI-compatible APIs use a bearer token. */
internal fun io.ktor.client.request.HttpRequestBuilder.authorize(config: OpenAIModelConfig) {
    if (config.requestProtocol == ApiProtocol.Gemini) headers.append("x-goog-api-key", config.apiKey)
    else headers.append(io.ktor.http.HttpHeaders.Authorization, "Bearer ${config.apiKey}")
}

/** Google lists models as `models/{id}`, but the Interactions API takes the bare id. */
fun geminiModelId(model: String): String = model.removePrefix("models/")

fun buildRequestBody(
    config: OpenAIModelConfig,
    request: OpenAIRequest,
    includeReasoningSummary: Boolean = true,
    includeStreamUsage: Boolean = true,
): JsonObject = buildJsonObject {
    put("model", if (config.requestProtocol == ApiProtocol.Gemini) geminiModelId(config.model) else config.model)
    put("stream", true)
    when (config.requestProtocol) {
        ApiProtocol.ChatCompletions -> {
            if (includeStreamUsage) putJsonObject("stream_options") { put("include_usage", true) }
            putJsonArray("messages") {
                if (request.instructions.isNotBlank()) add(buildJsonObject {
                    put("role", "system")
                    put("content", request.instructions)
                })
                (request.openingMessages + request.messages).forEach { message -> add(buildJsonObject {
                    put("role", message.role.value)
                    if (message.images.isEmpty() && message.files.isEmpty()) {
                        put("content", message.text)
                    } else {
                        putJsonArray("content") {
                            if (message.text.isNotBlank()) add(buildJsonObject {
                                put("type", "text")
                                put("text", message.text)
                            })
                            message.images.forEach { image -> add(buildJsonObject {
                                put("type", "image_url")
                                putJsonObject("image_url") {
                                    put("url", image.url)
                                    put("detail", image.detail)
                                }
                            }) }
                            message.files.forEach { file -> add(buildJsonObject {
                                put("type", "file")
                                putJsonObject("file") {
                                    put("filename", file.name)
                                    put("file_data", file.dataUrl)
                                }
                            }) }
                        }
                    }
                }) }
            }
            config.reasoningEffort?.let { put("reasoning_effort", it) }
            if (config.authentication != AuthenticationMethod.ChatGpt) {
                wireServiceTier(ApiProtocol.ChatCompletions, config.serviceTier)?.let { put("service_tier", it) }
            }
            if (config.webSearch) putJsonObject("web_search_options") { }
        }
        ApiProtocol.Responses -> {
            val endpointKey = config.remoteUploadEndpointKey()
            put("store", config.recoverResponses)
            if (config.recoverResponses) put("background", true)
            if (request.instructions.isNotBlank()) put("instructions", request.instructions)
            putJsonArray("input") {
                request.responsesDeveloperMessage?.let { text ->
                    add(buildJsonObject {
                        put("role", "developer")
                        put("content", text)
                    })
                }
                (request.openingMessages + request.messages).forEach { message -> add(buildJsonObject {
                    put("role", message.role.value)
                    if (message.images.isEmpty() && message.files.isEmpty()) {
                        put("content", message.text)
                    } else {
                        putJsonArray("content") {
                            if (message.text.isNotBlank()) add(buildJsonObject {
                                put("type", "input_text")
                                put("text", message.text)
                            })
                            message.images.forEach { image -> add(buildJsonObject {
                                put("type", "input_image")
                                val ref = image.remoteRef?.takeIf {
                                    it.kind == RemoteImageKind.OpenAiFileId && endpointKey != null && it.endpointKey == endpointKey
                                }
                                if (ref != null) put("file_id", ref.value) else put("image_url", image.url)
                                put("detail", image.detail)
                            }) }
                            message.files.forEach { file -> add(buildJsonObject {
                                put("type", "input_file")
                                val ref = file.remoteRef?.takeIf {
                                    it.kind == RemoteImageKind.OpenAiFileId && endpointKey != null && it.endpointKey == endpointKey
                                }
                                if (ref != null) {
                                    put("file_id", ref.value)
                                } else {
                                    put("filename", file.name)
                                    put("file_data", file.dataUrl)
                                }
                            }) }
                        }
                    }
                }) }
            }
            val requestSummary = includeReasoningSummary &&
                (if (config.reasoningEffort != null) !config.reasoningEffort.equals("none", ignoreCase = true)
                 else supportsDefaultReasoningSummary(config.model))
            if (config.reasoningEffort != null || requestSummary) {
                putJsonObject("reasoning") {
                    config.reasoningEffort?.let { put("effort", it) }
                    if (requestSummary) put("summary", "auto")
                }
            }
            if (config.authentication != AuthenticationMethod.ChatGpt) {
                wireServiceTier(ApiProtocol.Responses, config.serviceTier)?.let { put("service_tier", it) }
            }
            if (config.webSearch) putJsonArray("tools") { add(buildJsonObject { put("type", "web_search") }) }
        }
        ApiProtocol.Gemini -> {
            val endpointKey = config.remoteUploadEndpointKey()
            // Store interactions server-side (Interactions API default) so multi-turn chats can chain
            // via previous_interaction_id and keep thoughts/grounding state in Google's implicit cache.
            put("store", true)
            if (config.recoverResponses) put("background", true)
            val prevId = request.previousInteractionId?.trim()?.takeIf(String::isNotEmpty)
            if (prevId != null && request.messages.isNotEmpty()) {
                put("previous_interaction_id", prevId)
            }
            if (request.instructions.isNotBlank()) put("system_instruction", request.instructions)
            val inputMessages = if (prevId != null && request.messages.isNotEmpty()) {
                listOf(request.messages.last())
            } else {
                request.openingMessages + request.messages
            }
            putJsonArray("input") {
                inputMessages.forEach { message -> add(buildJsonObject {
                    put("type", if (message.role == MessageRole.User) "user_input" else "model_output")
                    putJsonArray("content") {
                        if (message.text.isNotBlank() || (message.images.isEmpty() && message.files.isEmpty())) add(buildJsonObject {
                            put("type", "text")
                            put("text", message.text)
                        })
                        message.images.forEach { image -> add(geminiImage(image, endpointKey)) }
                        message.files.forEach { file -> add(geminiFile(file, endpointKey)) }
                    }
                }) }
            }
            val requestSummary = includeReasoningSummary && !config.reasoningEffort.equals("none", ignoreCase = true)
            if (config.reasoningEffort != null || requestSummary) {
                putJsonObject("generation_config") {
                    config.reasoningEffort?.let { put("thinking_level", it) }
                    if (requestSummary) put("thinking_summaries", "auto")
                }
            }
            wireServiceTier(ApiProtocol.Gemini, config.serviceTier)?.let { put("service_tier", it) }
            if (config.webSearch) putJsonArray("tools") { add(buildJsonObject { put("type", "google_search") }) }
        }
    }
}

internal fun supportsDefaultReasoningSummary(model: String): Boolean {
    val id = model.trim().lowercase().substringAfterLast('/')
    return id.startsWith("o1") || id.startsWith("o3") || id.startsWith("o4") ||
        id.startsWith("gpt-5") || id.startsWith("gpt-6") || id.startsWith("codex") ||
        "reasoner" in id || "r1" in id || "qwq" in id || "thinking" in id
}

private fun geminiImage(image: OpenAIImage, endpointKey: String? = null): JsonObject = buildJsonObject {
    put("type", "image")
    val ref = image.remoteRef?.takeIf {
        it.kind == RemoteImageKind.GeminiFileUri && endpointKey != null && it.endpointKey == endpointKey
    }
    if (ref != null) {
        put("uri", ref.value)
        put("mime_type", ref.mimeType)
    } else {
        val inline = Regex("^data:([^;,]+);base64,(.*)$", RegexOption.DOT_MATCHES_ALL).find(image.url)
        if (inline != null) {
            put("mime_type", inline.groupValues[1])
            put("data", inline.groupValues[2])
        } else put("uri", image.url)
    }
    if (image.detail == "low" || image.detail == "high") put("resolution", image.detail)
}

private fun geminiFile(file: OpenAIFile, endpointKey: String? = null): JsonObject = buildJsonObject {
    val mime = file.mimeType.lowercase()
    val blockType = when {
        mime.startsWith("audio/") -> "audio"
        mime.startsWith("video/") -> "video"
        mime.startsWith("image/") -> "image"
        else -> "document"
    }
    put("type", blockType)
    val ref = file.remoteRef?.takeIf {
        it.kind == RemoteImageKind.GeminiFileUri && endpointKey != null && it.endpointKey == endpointKey
    }
    if (ref != null) {
        put("uri", ref.value)
        put("mime_type", ref.mimeType)
    } else {
        val marker = file.dataUrl.indexOf(";base64,")
        if (file.dataUrl.startsWith("data:") && marker > 0) {
            put("mime_type", file.mimeType)
            put("data", file.dataUrl.substring(marker + ";base64,".length))
        } else {
            put("uri", file.dataUrl)
            put("mime_type", file.mimeType)
        }
    }
}
