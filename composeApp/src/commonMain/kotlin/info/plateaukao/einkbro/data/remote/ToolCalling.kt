package info.plateaukao.einkbro.data.remote

import info.plateaukao.einkbro.AppServices
import info.plateaukao.einkbro.preference.ChatGPTActionInfo
import info.plateaukao.einkbro.preference.GptActionType
import info.plateaukao.einkbro.task.ToolDefinition
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// OpenAI function-calling messages: nullable `content`, a `tool_calls` array on
// assistant turns, and a `tool` role for results. Kept separate from ChatMessage
// so the streaming/Gemini paths stay untouched. (Android OpenAiRepository parity.)

@Serializable
data class ToolChatRequest(
    val model: String,
    val messages: List<ToolChatMessage>,
    val tools: List<ToolDefinition>? = null,
    @SerialName("tool_choice") val toolChoice: String? = null,
    val stream: Boolean = false,
    // Reasoning controls; null values are omitted from the JSON (explicitNulls
    // is off for this file's encoder). Android OpenAiRepository.chatWithTools parity.
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    @SerialName("enable_thinking") val enableThinking: Boolean? = null,
    @SerialName("chat_template_kwargs") val chatTemplateKwargs: ChatTemplateKwargs? = null,
)

@Serializable
data class ToolChatMessage(
    val role: String,
    val content: String? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    @SerialName("tool_calls") val toolCalls: List<ToolCall>? = null,
    /** Raw output items returned by /v1/responses, replayed verbatim on the next turn. */
    @Transient val rawItems: JsonArray? = null,
)

@Serializable
data class ToolCall(
    val id: String,
    val type: String = "function",
    val function: FunctionCall,
)

@Serializable
data class FunctionCall(
    val name: String,
    val arguments: String,
)

@Serializable
data class ToolChatCompletion(
    val choices: List<ToolChatChoice>,
)

@Serializable
data class ToolChatChoice(
    val index: Int = 0,
    val message: ToolChatMessage,
    @SerialName("finish_reason") val finishReason: String? = null,
)

sealed class ToolChatOutcome {
    data class Success(val completion: ToolChatCompletion) : ToolChatOutcome()
    data class Failure(val reason: String) : ToolChatOutcome()
}

private sealed class ToolHttpResult {
    data class Ok(val completion: ToolChatCompletion) : ToolHttpResult()
    data class Error(val code: Int, val body: String) : ToolHttpResult()
}

@OptIn(ExperimentalSerializationApi::class)
private val toolJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

// Per-session memory of pre-reasoning OpenAI models that reject reasoning_effort.
private val modelsRejectingEffort = mutableSetOf<String>()

private const val TOOL_REQUEST_TIMEOUT_MS = 180_000L

/**
 * Tool-calling entry point for the free-form task agent (Android OpenAiRepository
 * parity). Any OpenAI model after gpt-5 (or learned in [responsesApiModels]) routes
 * straight to /v1/responses; older OpenAI models and self-hosted servers use
 * /v1/chat/completions, with automatic fallback + caching if the server instructs
 * to use /v1/responses or rejects reasoning_effort.
 */
suspend fun OpenAiRepository.chatWithTools(
    messages: List<ToolChatMessage>,
    tools: List<ToolDefinition>,
    gptActionInfo: ChatGPTActionInfo,
): ToolChatOutcome {
    val isOpenAi = isOpenAiAction(gptActionInfo.actionType)
    val model = gptActionInfo.model
    if (isOpenAi && modelNeedsResponsesApi(model)) {
        return responsesWithTools(messages, tools, gptActionInfo)
    }
    val dropEffort = isOpenAi && model in modelsRejectingEffort
    val result = chatCompletionsWithTools(messages, tools, gptActionInfo, dropEffort)
    if (result is ToolHttpResult.Ok) return ToolChatOutcome.Success(result.completion)
    val error = result as ToolHttpResult.Error
    if (isOpenAi && error.body.contains(OpenAiRepository.RESPONSES_PATH)) {
        rememberResponsesApiModel(model)
        return responsesWithTools(messages, tools, gptActionInfo)
    }
    if (!dropEffort && isOpenAi && error.code == 400 && error.body.contains("reasoning_effort")) {
        modelsRejectingEffort.add(model)
        val retry = chatCompletionsWithTools(messages, tools, gptActionInfo, dropReasoningEffort = true)
        if (retry is ToolHttpResult.Ok) return ToolChatOutcome.Success(retry.completion)
        val retryError = retry as ToolHttpResult.Error
        return ToolChatOutcome.Failure(formatToolError(retryError))
    }
    return ToolChatOutcome.Failure(formatToolError(error))
}

private suspend fun OpenAiRepository.chatCompletionsWithTools(
    messages: List<ToolChatMessage>,
    tools: List<ToolDefinition>,
    gptActionInfo: ChatGPTActionInfo,
    dropReasoningEffort: Boolean,
): ToolHttpResult = try {
    val config = AppServices.config
    val isSelfHosted = gptActionInfo.actionType == GptActionType.SelfHosted
    val effort = config.ai.resolveReasoningEffort(gptActionInfo)
    val enableThinking = if (isSelfHosted) effort.toEnableThinking() else null
    val payload = ToolChatRequest(
        model = gptActionInfo.model,
        messages = messages,
        tools = tools,
        toolChoice = "auto",
        reasoningEffort = effort.toOpenAiEffort()?.takeUnless { dropReasoningEffort },
        enableThinking = enableThinking,
        chatTemplateKwargs = enableThinking?.let { ChatTemplateKwargs(it) },
    )
    val response = HttpClientProvider.client.post(
        "${getServerUrl(gptActionInfo.actionType)}${OpenAiRepository.COMPLETION_PATH}"
    ) {
        contentType(ContentType.Application.Json)
        header("Authorization", "Bearer ${config.ai.gptApiKey}")
        timeout { requestTimeoutMillis = TOOL_REQUEST_TIMEOUT_MS }
        setBody(toolJson.encodeToString(ToolChatRequest.serializer(), payload))
    }
    val body = response.bodyAsText()
    if (response.status.value != 200) {
        ToolHttpResult.Error(response.status.value, body)
    } else {
        ToolHttpResult.Ok(toolJson.decodeFromString(ToolChatCompletion.serializer(), body))
    }
} catch (e: Exception) {
    ToolHttpResult.Error(-1, e.message ?: e::class.simpleName.orEmpty())
}

/**
 * Tool-calling via OpenAI's /v1/responses API. The wire schema differs from
 * chat/completions (flat tool objects, typed input items), and the result is
 * folded back into [ToolChatCompletion] so [AgentSession] stays API-agnostic.
 */
private suspend fun OpenAiRepository.responsesWithTools(
    messages: List<ToolChatMessage>,
    tools: List<ToolDefinition>,
    gptActionInfo: ChatGPTActionInfo,
): ToolChatOutcome = try {
    val config = AppServices.config
    val effort = config.ai.resolveReasoningEffort(gptActionInfo)
    val payload = buildJsonObject {
        put("model", gptActionInfo.model)
        put("input", buildResponsesInput(messages))
        put("tools", buildJsonArray {
            tools.forEach { tool ->
                add(buildJsonObject {
                    put("type", "function")
                    put("name", tool.function.name)
                    put("description", tool.function.description)
                    put("parameters", tool.function.parameters)
                })
            }
        })
        put("tool_choice", "auto")
        effort.toOpenAiEffort()?.let {
            put("reasoning", buildJsonObject { put("effort", it) })
        }
    }
    val response = HttpClientProvider.client.post(
        "${getServerUrl(gptActionInfo.actionType)}${OpenAiRepository.RESPONSES_PATH}"
    ) {
        contentType(ContentType.Application.Json)
        header("Authorization", "Bearer ${config.ai.gptApiKey}")
        timeout { requestTimeoutMillis = TOOL_REQUEST_TIMEOUT_MS }
        setBody(payload.toString())
    }
    val body = response.bodyAsText()
    if (response.status.value != 200) {
        ToolChatOutcome.Failure(extractApiError(response.status.value, body))
    } else {
        parseResponsesOutput(body)
    }
} catch (e: Exception) {
    ToolChatOutcome.Failure(e.message ?: e::class.simpleName.orEmpty())
}

internal fun buildResponsesInput(messages: List<ToolChatMessage>): JsonArray = buildJsonArray {
    messages.forEach { m ->
        when {
            // Assistant turn from a previous /v1/responses call: replay its output items verbatim.
            m.rawItems != null -> m.rawItems.forEach { add(it) }
            m.role == "tool" -> add(buildJsonObject {
                put("type", "function_call_output")
                put("call_id", m.toolCallId.orEmpty())
                put("output", m.content.orEmpty())
            })
            else -> {
                if (!m.content.isNullOrBlank() || m.toolCalls.isNullOrEmpty()) {
                    add(buildJsonObject {
                        put("role", m.role)
                        put("content", m.content.orEmpty())
                    })
                }
                // Assistant turns from chat/completions: synthesize function_call items
                // so a mid-session API switch preserves call/output pairing.
                m.toolCalls?.forEach { call ->
                    add(buildJsonObject {
                        put("type", "function_call")
                        put("call_id", call.id)
                        put("name", call.function.name)
                        put("arguments", call.function.arguments)
                    })
                }
            }
        }
    }
}

internal fun parseResponsesOutput(responseBody: String): ToolChatOutcome {
    val root = toolJson.parseToJsonElement(responseBody).jsonObject
    val output = root["output"] as? JsonArray ?: JsonArray(emptyList())
    val toolCalls = output.mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        if (obj["type"]?.jsonPrimitive?.contentOrNull != "function_call") return@mapNotNull null
        ToolCall(
            id = obj["call_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
            function = FunctionCall(
                name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                arguments = obj["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}",
            ),
        )
    }
    val text = output.filterIsInstance<JsonObject>()
        .filter { it["type"]?.jsonPrimitive?.contentOrNull == "message" }
        .flatMap { msg -> (msg["content"] as? JsonArray ?: emptyList()).filterIsInstance<JsonObject>() }
        .filter { it["type"]?.jsonPrimitive?.contentOrNull == "output_text" }
        .mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }
        .joinToString("")
    if (toolCalls.isEmpty() && text.isBlank()) {
        val status = root["status"]?.jsonPrimitive?.contentOrNull
        return ToolChatOutcome.Failure("empty response (status=$status)")
    }
    val message = ToolChatMessage(
        role = "assistant",
        content = text.ifBlank { null },
        toolCalls = toolCalls.ifEmpty { null },
        rawItems = output,
    )
    return ToolChatOutcome.Success(ToolChatCompletion(listOf(ToolChatChoice(message = message))))
}

private fun OpenAiRepository.formatToolError(error: ToolHttpResult.Error): String =
    if (error.code == -1) error.body.take(300) else extractApiError(error.code, error.body)
