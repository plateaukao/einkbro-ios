package info.plateaukao.einkbro.data.remote

import info.plateaukao.einkbro.AppServices
import info.plateaukao.einkbro.preference.ChatGPTActionInfo
import info.plateaukao.einkbro.preference.ConfigManager
import info.plateaukao.einkbro.preference.GptActionType
import info.plateaukao.einkbro.preference.ReasoningEffort
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Ktor port of Android's OpenAiRepository: OpenAI-compatible chat completion
 * (blocking + SSE streaming) and Gemini generateContent. TTS-over-OpenAI and
 * tool-calling arrive with the features that use them.
 */
class OpenAiRepository(
    private val config: ConfigManager = AppServices.config,
) {
    private val client = HttpClientProvider.client
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var streamJob: Job? = null

    fun cancel() {
        streamJob?.cancel()
        streamJob = null
    }

    /**
     * OpenAI-compatible text-to-speech (parity Phase L). Returns the mp3 bytes
     * for [text], or null on any failure. Honors the self-hosted server URL so
     * an OpenAI-compatible TTS endpoint can be used; otherwise api.openai.com.
     */
    suspend fun tts(text: String): ByteArray? = try {
        val serverUrl = if (config.ai.useCustomGptUrl) config.ai.gptUrl else "https://api.openai.com"
        val response = client.post("$serverUrl$TTS_PATH") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer ${config.ai.gptApiKey}")
            setBody(
                json.encodeToString(
                    TTSRequest.serializer(),
                    TTSRequest(
                        input = text,
                        model = config.ai.gptVoiceModel,
                        voice = config.ai.gptVoiceOption.name.lowercase(),
                        speed = config.tts.ttsSpeedValue / 100.0,
                        instructions = config.ai.gptVoicePrompt.ifBlank { null },
                    ),
                )
            )
        }
        if (response.status.value != 200) null else response.body<ByteArray>()
    } catch (e: Exception) {
        null
    }

    /** Chat request with the resolved reasoning effort applied (Android
     *  createCompletionRequest). The enable_thinking pair is self-hosted-only:
     *  api.openai.com rejects requests with parameters it doesn't know. */
    private fun buildChatRequest(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
        stream: Boolean = false,
    ): ChatRequest {
        val effort = config.ai.resolveReasoningEffort(gptActionInfo)
        val isSelfHosted = gptActionInfo.actionType == GptActionType.SelfHosted
        val enableThinking = if (isSelfHosted) effort.toEnableThinking() else null
        return ChatRequest(
            model = gptActionInfo.model,
            messages = messages,
            stream = stream,
            reasoningEffort = effort.toOpenAiEffort(),
            enableThinking = enableThinking,
            chatTemplateKwargs = enableThinking?.let { ChatTemplateKwargs(it) },
        )
    }

    suspend fun chatCompletion(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
    ): ChatCompletion? = try {
        val isOpenAi = isOpenAiAction(gptActionInfo.actionType)
        if (isOpenAi && modelNeedsResponsesApi(gptActionInfo.model)) {
            responsesCompletion(messages, gptActionInfo)
        } else {
            val response = client.post("${getServerUrl(gptActionInfo.actionType)}$COMPLETION_PATH") {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer ${config.ai.gptApiKey}")
                setBody(
                    json.encodeToString(
                        ChatRequest.serializer(),
                        buildChatRequest(messages, gptActionInfo),
                    )
                )
            }
            val body = response.bodyAsText()
            if (response.status.value != 200) {
                if (isOpenAi && body.contains(RESPONSES_PATH)) {
                    rememberResponsesApiModel(gptActionInfo.model)
                    responsesCompletion(messages, gptActionInfo)
                } else {
                    null
                }
            } else {
                json.decodeFromString(ChatCompletion.serializer(), body)
            }
        }
    } catch (e: Exception) {
        null
    }

    private suspend fun responsesCompletion(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
    ): ChatCompletion? {
        val response = client.post("${getServerUrl(gptActionInfo.actionType)}$RESPONSES_PATH") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer ${config.ai.gptApiKey}")
            setBody(buildResponsesChatPayload(messages, gptActionInfo, stream = false))
        }
        if (response.status.value != 200) return null
        val text = extractResponsesOutputText(response.bodyAsText()) ?: return null
        return ChatCompletion(
            model = gptActionInfo.model,
            choices = listOf(ChatChoice(message = ChatMessage(content = text, role = ChatRole.Assistant))),
        )
    }

    private fun buildResponsesChatPayload(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
        stream: Boolean,
    ): String {
        val effort = config.ai.resolveReasoningEffort(gptActionInfo)
        return buildJsonObject {
            put("model", gptActionInfo.model)
            put("input", buildJsonArray {
                messages.forEach { m ->
                    add(buildJsonObject {
                        put(
                            "role",
                            when (m.role) {
                                ChatRole.System -> "system"
                                ChatRole.User -> "user"
                                ChatRole.Assistant -> "assistant"
                            },
                        )
                        put("content", m.content)
                    })
                }
            })
            if (stream) put("stream", true)
            effort.toOpenAiEffort()?.let {
                put("reasoning", buildJsonObject { put("effort", it) })
            }
        }.toString()
    }

    internal fun extractResponsesOutputText(responseBody: String): String? {
        val root = json.parseToJsonElement(responseBody).jsonObject
        val output = root["output"] as? JsonArray ?: return null
        return output.filterIsInstance<JsonObject>()
            .filter { it["type"]?.jsonPrimitive?.contentOrNull == "message" }
            .flatMap { msg ->
                (msg["content"] as? JsonArray ?: emptyList()).filterIsInstance<JsonObject>()
            }
            .filter { it["type"]?.jsonPrimitive?.contentOrNull == "output_text" }
            .mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }
            .joinToString("")
            .takeIf { it.isNotEmpty() }
    }

    fun chatStream(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
        appendResponseAction: (String) -> Unit,
        doneAction: () -> Unit = {},
        failureAction: (ApiResult.Failure) -> Unit,
    ) {
        if (gptActionInfo.actionType == GptActionType.Gemini) {
            // Gemini streaming (streamGenerateContent) is line-delimited JSON, not
            // SSE; the non-stream call is simpler and fast enough for e-ink use.
            streamJob?.cancel()
            streamJob = scope.launch {
                when (val result = queryGemini(messages, gptActionInfo)) {
                    is ApiResult.Success -> {
                        appendResponseAction(result.value)
                        doneAction()
                    }
                    is ApiResult.Failure -> failureAction(result)
                }
            }
            return
        }

        if (config.ai.gptApiKey.isEmpty() && gptActionInfo.actionType == GptActionType.OpenAi) {
            failureAction(ApiResult.Failure(ApiResult.Kind.MissingKey, "OpenAI API key not set"))
            return
        }

        val isOpenAi = isOpenAiAction(gptActionInfo.actionType)
        streamJob?.cancel()
        streamJob = scope.launch {
            if (isOpenAi && modelNeedsResponsesApi(gptActionInfo.model)) {
                streamViaResponses(messages, gptActionInfo, appendResponseAction, doneAction, failureAction)
            } else {
                streamViaChatCompletions(
                    messages, gptActionInfo, isOpenAi,
                    appendResponseAction, doneAction, failureAction,
                )
            }
        }
    }

    private suspend fun streamViaChatCompletions(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
        isOpenAi: Boolean,
        appendResponseAction: (String) -> Unit,
        doneAction: () -> Unit,
        failureAction: (ApiResult.Failure) -> Unit,
    ) {
        var retryWithResponses = false
        try {
            client.preparePost("${getServerUrl(gptActionInfo.actionType)}$COMPLETION_PATH") {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer ${config.ai.gptApiKey}")
                setBody(
                    json.encodeToString(
                        ChatRequest.serializer(),
                        buildChatRequest(messages, gptActionInfo, stream = true),
                    )
                )
            }.execute { response ->
                if (response.status.value != 200) {
                    val errorBody = response.bodyAsText()
                    if (isOpenAi && errorBody.contains(RESPONSES_PATH)) {
                        rememberResponsesApiModel(gptActionInfo.model)
                        retryWithResponses = true
                    } else {
                        failureAction(statusFailure(response.status.value, body = errorBody))
                    }
                    return@execute
                }
                val channel = response.bodyAsChannel()
                while (!channel.isClosedForRead) {
                    val line = channel.readUTF8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") {
                        doneAction()
                        return@execute
                    }
                    if (data.isEmpty()) continue
                    try {
                        val delta = json.decodeFromString(ChatCompletionDelta.serializer(), data)
                        val content = delta.choices.firstOrNull()?.delta?.content
                        if (!content.isNullOrEmpty()) appendResponseAction(content)
                    } catch (e: Exception) {
                        failureAction(
                            ApiResult.Failure(ApiResult.Kind.Parse, "Could not parse AI response", cause = e)
                        )
                        return@execute
                    }
                }
                doneAction()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failureAction(
                ApiResult.Failure(ApiResult.Kind.Network, e.message ?: "Network error", cause = e)
            )
            return
        }
        if (retryWithResponses) {
            streamViaResponses(messages, gptActionInfo, appendResponseAction, doneAction, failureAction)
        }
    }

    private suspend fun streamViaResponses(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
        appendResponseAction: (String) -> Unit,
        doneAction: () -> Unit,
        failureAction: (ApiResult.Failure) -> Unit,
    ) {
        try {
            client.preparePost("${getServerUrl(gptActionInfo.actionType)}$RESPONSES_PATH") {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer ${config.ai.gptApiKey}")
                setBody(buildResponsesChatPayload(messages, gptActionInfo, stream = true))
            }.execute { response ->
                if (response.status.value != 200) {
                    failureAction(statusFailure(response.status.value, body = response.bodyAsText()))
                    return@execute
                }
                val channel = response.bodyAsChannel()
                var finished = false
                while (!channel.isClosedForRead) {
                    val line = channel.readUTF8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    val event = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull()
                        ?: continue
                    when (event["type"]?.jsonPrimitive?.contentOrNull) {
                        "response.output_text.delta" -> {
                            val delta = event["delta"]?.jsonPrimitive?.contentOrNull
                            if (!delta.isNullOrEmpty()) appendResponseAction(delta)
                        }
                        "response.completed" -> {
                            finished = true
                            doneAction()
                            return@execute
                        }
                        "response.failed", "error" -> {
                            val msg = event["response"]?.jsonObject?.get("error")?.jsonObject
                                ?.get("message")?.jsonPrimitive?.contentOrNull
                                ?: event["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                                ?: event["message"]?.jsonPrimitive?.contentOrNull
                                ?: "AI response failed"
                            finished = true
                            failureAction(ApiResult.Failure(ApiResult.Kind.Unknown, msg.take(300)))
                            return@execute
                        }
                    }
                }
                if (!finished) doneAction()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failureAction(
                ApiResult.Failure(ApiResult.Kind.Network, e.message ?: "Network error", cause = e)
            )
        }
    }

    suspend fun queryGemini(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
    ): ApiResult<String> {
        if (config.ai.geminiApiKey.isEmpty()) {
            return ApiResult.Failure(ApiResult.Kind.MissingKey, "Gemini API key not set")
        }
        return try {
            val model = gptActionInfo.model
            val response = client.post("$GEMINI_API_PREFIX$model:generateContent") {
                contentType(ContentType.Application.Json)
                header("x-goog-api-key", config.ai.geminiApiKey)
                // This is a single blocking response, so the whole generation has
                // to fit inside the timeout — there is no stream keeping the
                // socket fed. Summarizing a full video transcript is far past the
                // shared client's 2-minute default.
                timeout { requestTimeoutMillis = 300_000 }
                setBody(
                    json.encodeToString(
                        GeminiRequestData.serializer(),
                        GeminiRequestData(
                            contents = listOf(
                                GeminiContent(
                                    parts = listOf(
                                        GeminiContentPart(text = messages.joinToString(" ") { it.content })
                                    )
                                )
                            ),
                            safety_settings = listOf(
                                GeminiSafetySetting("HARM_CATEGORY_SEXUALLY_EXPLICIT", "BLOCK_NONE"),
                                GeminiSafetySetting("HARM_CATEGORY_HATE_SPEECH", "BLOCK_NONE"),
                                GeminiSafetySetting("HARM_CATEGORY_HARASSMENT", "BLOCK_ONLY_HIGH"),
                                GeminiSafetySetting("HARM_CATEGORY_DANGEROUS_CONTENT", "BLOCK_NONE"),
                            ),
                            // Thought parts are filtered from the reply below, so
                            // includeThoughts only signals "still thinking" work.
                            generationConfig = config.ai.resolveReasoningEffort(gptActionInfo)
                                .toGeminiThinkingBudget()
                                ?.let {
                                    GeminiGenerationConfig(
                                        GeminiThinkingConfig(
                                            thinkingBudget = it,
                                            includeThoughts = it > 0,
                                        )
                                    )
                                },
                        ),
                    )
                )
            }
            if (response.status.value != 200) return statusFailure(response.status.value, "Gemini")
            val body = response.bodyAsText()
            val data = json.decodeFromString(GeminiResponseData.serializer(), body)
            // Every answer part, joined: Gemini splits a reply across parts, so
            // taking only the first truncated it (and returned the reasoning
            // summary outright when a thought part happened to come first).
            val text = data.candidates.firstOrNull()?.content?.parts
                ?.filterNot { it.thought }
                ?.joinToString("") { it.text }
            if (text.isNullOrEmpty()) ApiResult.Failure(ApiResult.Kind.Parse, "Gemini returned no content")
            else ApiResult.Success(text)
        } catch (e: Exception) {
            ApiResult.Failure(ApiResult.Kind.Network, e.message ?: "Network error", cause = e)
        }
    }

    /**
     * One-shot config check for the settings screens: sends a trivial prompt with the
     * given engine's key/model and reports the concrete failure (HTTP status, parse,
     * network) instead of a bare null, so the user can verify a key or model name
     * right after entering it.
     */
    suspend fun testConnection(gptActionInfo: ChatGPTActionInfo): ApiResult<String> {
        val messages = listOf(ChatMessage(TEST_PROMPT, ChatRole.User))
        if (gptActionInfo.actionType == GptActionType.Gemini) {
            return queryGemini(messages, gptActionInfo)
        }
        val isOpenAi = isOpenAiAction(gptActionInfo.actionType)
        return try {
            if (isOpenAi && modelNeedsResponsesApi(gptActionInfo.model)) {
                return testResponsesConnection(messages, gptActionInfo)
            }
            val response = client.post("${getServerUrl(gptActionInfo.actionType)}$COMPLETION_PATH") {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer ${config.ai.gptApiKey}")
                setBody(
                    json.encodeToString(
                        ChatRequest.serializer(),
                        buildChatRequest(messages, gptActionInfo),
                    )
                )
            }
            val body = response.bodyAsText()
            if (response.status.value != 200) {
                if (isOpenAi && body.contains(RESPONSES_PATH)) {
                    rememberResponsesApiModel(gptActionInfo.model)
                    return testResponsesConnection(messages, gptActionInfo)
                }
                return statusFailure(response.status.value, body = body)
            }
            val text = json.decodeFromString(ChatCompletion.serializer(), body)
                .choices.firstOrNull()?.message?.content
            if (text.isNullOrBlank()) ApiResult.Failure(ApiResult.Kind.Parse, "Empty response")
            else ApiResult.Success(text)
        } catch (e: Exception) {
            ApiResult.Failure(ApiResult.Kind.Network, e.message ?: "Network error", cause = e)
        }
    }

    private suspend fun testResponsesConnection(
        messages: List<ChatMessage>,
        gptActionInfo: ChatGPTActionInfo,
    ): ApiResult<String> {
        val response = client.post("${getServerUrl(gptActionInfo.actionType)}$RESPONSES_PATH") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer ${config.ai.gptApiKey}")
            setBody(buildResponsesChatPayload(messages, gptActionInfo, stream = false))
        }
        val body = response.bodyAsText()
        if (response.status.value != 200) return statusFailure(response.status.value, body = body)
        val text = extractResponsesOutputText(body)
        return if (text.isNullOrBlank()) ApiResult.Failure(ApiResult.Kind.Parse, "Empty response")
        else ApiResult.Success(text)
    }

    private fun statusFailure(
        code: Int,
        provider: String = "AI provider",
        body: String = "",
    ): ApiResult.Failure = when {
        code == 429 -> ApiResult.Failure(ApiResult.Kind.RateLimited, "$provider rate limit reached")
        code == 401 || code == 403 ->
            ApiResult.Failure(ApiResult.Kind.MissingKey, "$provider rejected the API key")
        code in 500..599 -> ApiResult.Failure(ApiResult.Kind.ServerError, "$provider error ($code)")
        else -> ApiResult.Failure(
            ApiResult.Kind.Unknown,
            if (body.isNotBlank()) extractApiError(code, body) else "$provider request failed ($code)",
        )
    }

    internal fun isOpenAiAction(actionType: GptActionType): Boolean =
        actionType != GptActionType.Gemini && actionType != GptActionType.SelfHosted

    internal fun modelNeedsResponsesApi(model: String): Boolean =
        isModelAfterGpt5(model) || config.ai.responsesApiModels.contains(model)

    internal fun rememberResponsesApiModel(model: String) {
        config.ai.responsesApiModels = config.ai.responsesApiModels + model
    }

    internal fun extractApiError(code: Int, body: String): String {
        val apiMessage = runCatching {
            json.parseToJsonElement(body).jsonObject["error"]
                ?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return apiMessage?.take(300)
            ?: "HTTP $code${if (body.isBlank()) "" else ": ${body.take(200)}"}"
    }

    internal fun getServerUrl(gptActionType: GptActionType): String =
        if (gptActionType == GptActionType.SelfHosted) config.ai.gptUrl
        else "https://api.openai.com"

    internal fun ReasoningEffort.toOpenAiEffort(): String? = when (this) {
        ReasoningEffort.Default -> null
        ReasoningEffort.Off -> "none"
        ReasoningEffort.Low -> "low"
        ReasoningEffort.Medium -> "medium"
        ReasoningEffort.High -> "high"
    }

    internal fun ReasoningEffort.toEnableThinking(): Boolean? = when (this) {
        ReasoningEffort.Default -> null
        ReasoningEffort.Off -> false
        else -> true
    }

    // thinkingBudget in tokens: 0 disables thinking; the tiers follow the
    // low/medium/high budgets Google uses for its own effort mapping.
    private fun ReasoningEffort.toGeminiThinkingBudget(): Int? = when (this) {
        ReasoningEffort.Default -> null
        ReasoningEffort.Off -> 0
        ReasoningEffort.Low -> 1024
        ReasoningEffort.Medium -> 8192
        ReasoningEffort.High -> 24576
    }

    companion object {
        internal const val COMPLETION_PATH = "/v1/chat/completions"
        internal const val RESPONSES_PATH = "/v1/responses"
        private const val TTS_PATH = "/v1/audio/speech"
        private const val TEST_PROMPT = "Reply with one word: ok"
        private const val GEMINI_API_PREFIX =
            "https://generativelanguage.googleapis.com/v1beta/models/"
        private val GPT_VERSION_REGEX =
            Regex("""^gpt-(\d+)(?:\.(\d+))?(?:$|[^0-9])""", RegexOption.IGNORE_CASE)

        /**
         * True for any OpenAI GPT model version strictly newer than gpt-5
         * (e.g. gpt-5.1+, gpt-5.6-luna, gpt-6*, gpt-6.2-sol).
         */
        internal fun isModelAfterGpt5(model: String): Boolean {
            val match = GPT_VERSION_REGEX.find(model.trim()) ?: return false
            val major = match.groupValues[1].toIntOrNull() ?: return false
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            return major > 5 || (major == 5 && minor > 0)
        }
    }
}
