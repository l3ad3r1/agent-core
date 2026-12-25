package com.hermes.agent.data.llm
import com.hermes.agent.domain.llm.*
import com.hermes.agent.domain.settings.*

import com.hermes.agent.data.remote.OpenAiApi
import com.hermes.agent.data.remote.dto.ChatCompletionChunk
import com.hermes.agent.data.remote.dto.ChatCompletionRequest
import com.hermes.agent.data.remote.dto.ChatMessage
import com.hermes.agent.data.remote.dto.ToolCallDto
import com.hermes.agent.data.remote.dto.FunctionCallDto
import com.hermes.agent.domain.settings.CloudProviderProfile
import com.hermes.agent.domain.settings.SettingsRepository
import com.hermes.agent.domain.settings.UserSettings
import com.hermes.agent.domain.product.ProductIdentity
import com.hermes.agent.domain.tool.ToolDescriptor
import com.hermes.agent.util.DispatcherProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import timber.log.Timber
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cloud LLM provider — OpenAI-compatible HTTP via Retrofit.
 *
 * Phase 3 additions:
 *   - Real SSE streaming via [OpenAiApi.streamCompletionRaw]. The
 *     provider reads the response body line-by-line as an SSE event
 *     source, parses each `data:` line as a
 *     [com.hermes.agent.data.remote.dto.ChatCompletionChunk], and
 *     emits [LlmStreamChunk.Delta] events. The terminal
 *     `data: [DONE]` sentinel is filtered.
 *   - [streamWithTools] now attaches the `tools` array via a raw JSON
 *     body so function calling works in streaming mode too.
 *
 * Phase 2's "fake streaming" (fetch the full reply, then re-emit word
 * by word) is retained as a fallback for providers that don't support
 * SSE — used automatically when the SSE stream throws.
 *
 * See Section 5.1 ("Cloud LLM Fallback") and Section 4.2 of the plan.
 *
 * Two instances are wired (see [com.hermes.agent.di.LlmModule]): a default
 * PRIMARY one (reads [UserSettings.cloudModel]) used everywhere a bare
 * [CloudLlmProvider] is injected, and an AUX one (reads
 * [UserSettings.auxModel]) qualified `@Named("cloudAux")`. The
 * [HybridLlmRouter] picks between them per request so two cloud models can be
 * used for specialised tasks. Both share the same API key and base URL.
 */
/**
 * Discriminates between the primary cloud model and the specialised cloud model.
 * PRIMARY → [UserSettings.cloudModel]; AUX → [UserSettings.auxModel].
 */
enum class CloudModelSource { PRIMARY, AUX }

@Singleton
class CloudLlmProvider @Inject constructor(
    private val api: OpenAiApi,
    private val settings: SettingsRepository,
    private val dispatchers: DispatcherProvider,
    private val json: Json,
    private val modelSource: CloudModelSource,
    private val productIdentity: ProductIdentity,
    private val credentialPool: CredentialPoolManager? = null,
) : LlmProvider {

    private var fixedProfile: CloudProviderProfile? = null

    @Volatile
    private var lastObservedModel: String = fixedProfile?.model?.cleaned().orEmpty()

    internal constructor(
        api: OpenAiApi,
        settings: SettingsRepository,
        dispatchers: DispatcherProvider,
        json: Json,
        profile: CloudProviderProfile,
        productIdentity: ProductIdentity,
        credentialPool: CredentialPoolManager? = null,
    ) : this(api, settings, dispatchers, json, CloudModelSource.PRIMARY, productIdentity, credentialPool) {
        fixedProfile = profile
        lastObservedModel = profile.model.cleaned()
    }

    private companion object {
        const val NETWORK_ATTEMPTS = 2
        const val NETWORK_RETRY_DELAY_MS = 350L
    }

    override val name: String
        get() = fixedProfile?.name
            ?: if (modelSource == CloudModelSource.AUX) {
                "${productIdentity.displayName}-Cloud-Specialised"
            } else {
                "${productIdentity.displayName}-Cloud"
            }
    override val isOnDevice: Boolean = false
    override val model: String
        get() = fixedProfile?.model?.cleaned()
            ?: lastObservedModel.ifBlank {
                if (modelSource == CloudModelSource.AUX) "specialist-cloud" else "primary-cloud"
            }

    /**
     * Model id this instance targets: the primary [UserSettings.cloudModel]
     * or the specialised [UserSettings.auxModel], depending on [modelSource].
     */
    private fun UserSettings.selectedModel(): String =
        fixedProfile?.model ?: if (modelSource == CloudModelSource.AUX) auxModel else cloudModel

    /**
     * Base URL this instance targets. The specialist (AUX) provider may use its
     * own endpoint ([UserSettings.auxBaseUrl]); when that's blank it falls back
     * to the primary provider's endpoint, so the two can share an endpoint or
     * be fully separate.
     */
    private fun UserSettings.activeBaseUrl(): String =
        fixedProfile?.baseUrl
            ?: if (modelSource == CloudModelSource.AUX && auxBaseUrl.isNotBlank()) auxBaseUrl else cloudBaseUrl

    /** API key this instance targets — AUX uses [UserSettings.auxApiKey] when set, else the primary key. */
    private fun UserSettings.activeApiKey(): String =
        fixedProfile?.apiKey
            ?: if (modelSource == CloudModelSource.AUX && auxApiKey.isNotBlank()) auxApiKey else cloudApiKey

    /**
     * Reasoning effort to send: the active provider profile's value, else the
     * global [UserSettings.reasoningEffort]. Null when it is blank or `medium`
     * (the API default) so the parameter is omitted entirely.
     */
    private fun UserSettings.effectiveReasoningEffort(): String? {
        val v = fixedProfile?.reasoningEffort?.ifBlank { null } ?: reasoningEffort
        return v.takeIf { it.isNotBlank() && it != "medium" }
    }

    private fun resolveProviderName(s: UserSettings): String =
        fixedProfile?.name ?: if (modelSource == CloudModelSource.AUX) "cloud-aux" else "cloud-primary"

    private fun resolveApiKey(s: UserSettings): String =
        credentialPool?.getActiveKey(resolveProviderName(s), s.activeApiKey()) ?: s.activeApiKey()

    private fun handleOutcome(s: UserSettings, key: String, error: Throwable?) {
        if (credentialPool == null) return
        val provider = resolveProviderName(s)
        if (error == null) {
            credentialPool.reportKeySuccess(provider, key)
            return
        }
        if (error is retrofit2.HttpException) {
            when (error.code()) {
                429 -> credentialPool.reportKeyExhausted(provider, key, cooldownSeconds = 60L)
                401, 403 -> credentialPool.reportKeyExhausted(provider, key, isPermanentFailure = true)
            }
        }
    }

    override suspend fun isAvailable(): Boolean {
        val s = settings.current()
        lastObservedModel = s.selectedModel().cleaned()
        return s.cloudEnabled && (fixedProfile?.enabled != false) && (resolveApiKey(s).isNotBlank() || keyOptional())
    }

    /**
     * HTTP header values used for provider credentials must be printable ASCII.
     * Backup files and copied provider tables can carry footnote markers or
     * zero-width Unicode characters that OkHttp correctly rejects.
     */
    private fun String.cleaned(): String = filter { it.code in 0x21..0x7E }.trim()

    /** A custom endpoint may need no key; see [CloudProviderProfile.keyOptional]. */
    private fun keyOptional(): Boolean = fixedProfile?.keyOptional == true

    /** The Authorization value, or null to send none: an empty "Bearer " is refused by some servers. */
    private fun bearer(key: String): String? = key.cleaned().takeIf { it.isNotEmpty() }?.let { "Bearer $it" }

    /** Absolute chat-completions URL built from the user's configured base URL. */
    private fun chatUrl(baseUrl: String): String =
        baseUrl.cleaned().trimEnd('/') + "/chat/completions"

    override suspend fun complete(messages: List<LlmMessage>): LlmResponse {
        val s = settings.current()
        val overrides = currentCoroutineContext()[GenerationOverrides]
        lastObservedModel = s.selectedModel().cleaned()
        val apiKey = resolveApiKey(s)
        require(apiKey.isNotBlank() || keyOptional()) {
            "Cloud LLM is enabled but no API key is set."
        }
        val request = ChatCompletionRequest(
            model = s.selectedModel().cleaned(),
            messages = messages.map { it.toDto() },
            stream = false,
            reasoningEffort = s.effectiveReasoningEffort(),
            temperature = overrides?.temperature ?: ChatCompletionRequest.DEFAULT_TEMPERATURE,
            maxTokens = overrides?.maxTokens,
        )
        val auth = bearer(apiKey)
        val resp = try {
            val response = retryTransientNetwork {
                api.completion(chatUrl(s.activeBaseUrl()), auth, request)
            }
            handleOutcome(s, apiKey, null)
            response
        } catch (t: Throwable) {
            handleOutcome(s, apiKey, t)
            Timber.tag("CloudLlm").w(t, "Cloud completion failed")
            throw t
        }
        return LlmResponse(
            content = resp.firstContent,
            tokensUsed = resp.usage?.totalTokens ?: (resp.firstContent.length / 4),
            model = resp.model,
            finishReason = resp.choices.firstOrNull()?.finishReason ?: "stop",
        )
    }

    override suspend fun completeWithTools(
        messages: List<LlmMessage>,
        tools: List<ToolDescriptor>,
    ): LlmToolResponse {
        val s = settings.current()
        val overrides = currentCoroutineContext()[GenerationOverrides]
        val apiKey = resolveApiKey(s)
        require(apiKey.isNotBlank() || keyOptional()) {
            "Cloud LLM is enabled but no API key is set."
        }

        val requestJson = buildString {
            append('{')
            append("\"model\":\"").append(s.selectedModel().cleaned()).append("\",")
            append("\"stream\":false,")
            s.effectiveReasoningEffort()?.let { append("\"reasoning_effort\":\"").append(it).append("\",") }
            overrides?.let { append(it.jsonFields()) }
            append("\"messages\":")
            append(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ChatMessage.serializer()), messages.map { it.toDto() }))
            if (tools.isNotEmpty()) {
                append(",\"tools\":[")
                tools.joinTo(this, separator = ",") { it.toJsonOpenAiString() }
                append(']')
            }
            append('}')
        }

        val auth = bearer(apiKey)
        val rawJson: String = try {
            val result = retryTransientNetwork {
                api.completionRaw(
                    chatUrl(s.activeBaseUrl()),
                    auth,
                    requestJson.toRequestBody("application/json; charset=utf-8".toMediaType()),
                ).string()
            }
            handleOutcome(s, apiKey, null)
            result
        } catch (e: retrofit2.HttpException) {
            handleOutcome(s, apiKey, e)
            val errBody = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
            Timber.tag("CloudLlm").w(e, "completion-with-tools HTTP %d: %s", e.code(), errBody)
            throw RuntimeException("HTTP ${e.code()}: ${errBody ?: e.message()}", e)
        } catch (t: Throwable) {
            handleOutcome(s, apiKey, t)
            Timber.tag("CloudLlm").w(t, "Cloud completion-with-tools failed")
            throw t
        }

        return parseCompletionResponse(rawJson)
    }

    override fun stream(messages: List<LlmMessage>): Flow<LlmStreamChunk> = flow {
        val s = settings.current()
        val overrides = currentCoroutineContext()[GenerationOverrides]
        if (s.activeApiKey().isBlank() && !keyOptional()) {
            emit(LlmStreamChunk.Error("cloud API key not set"))
            return@flow
        }

        val request = ChatCompletionRequest(
            model = s.selectedModel().cleaned(),
            messages = messages.map { it.toDto() },
            stream = true,
            reasoningEffort = s.effectiveReasoningEffort(),
            temperature = overrides?.temperature ?: ChatCompletionRequest.DEFAULT_TEMPERATURE,
            maxTokens = overrides?.maxTokens,
        )
        val auth = bearer(s.activeApiKey())

        // Text already on screen cannot be taken back: after it, a broken connection is an error,
        // not a reason to ask again and show the whole answer a second time after the half.
        var shown = false
        try {
            val body = api.streamCompletion(chatUrl(s.activeBaseUrl()), auth, request)
            body.use {
                consumeSseBody(it) { chunk ->
                    if (chunk.deltaContent.isNotEmpty()) shown = true
                    emit(LlmStreamChunk.Delta(chunk.deltaContent))
                }
            }
            emit(LlmStreamChunk.Done)
        } catch (t: Throwable) {
            if (shown && t !is kotlinx.coroutines.CancellationException) {
                Timber.tag("CloudLlm").w(t, "SSE stream broke after text was shown")
                emit(LlmStreamChunk.Error("The connection broke part-way through the answer.", t))
                return@flow
            }
            Timber.tag("CloudLlm").w(t, "SSE stream failed; falling back to fake stream")
            // Fallback: fake-stream a non-streaming completion.
            fakeStream(messages).collect { emit(it) }
        }
    }.flowOn(dispatchers.io)

    fun streamWithModelOverride(messages: List<LlmMessage>, modelOverride: String): Flow<LlmStreamChunk> = flow {
        val s = settings.current()
        val overrides = currentCoroutineContext()[GenerationOverrides]
        if (s.activeApiKey().isBlank() && !keyOptional()) {
            emit(LlmStreamChunk.Error("cloud API key not set"))
            return@flow
        }

        val request = ChatCompletionRequest(
            model = modelOverride.cleaned(),
            messages = messages.map { it.toDto() },
            stream = true,
            reasoningEffort = s.effectiveReasoningEffort(),
            temperature = overrides?.temperature ?: ChatCompletionRequest.DEFAULT_TEMPERATURE,
            maxTokens = overrides?.maxTokens,
        )
        val auth = bearer(s.activeApiKey())

        // Text already on screen cannot be taken back: after it, a broken connection is an error,
        // not a reason to ask again and show the whole answer a second time after the half.
        var shown = false
        try {
            val body = api.streamCompletion(chatUrl(s.activeBaseUrl()), auth, request)
            body.use {
                consumeSseBody(it) { chunk ->
                    if (chunk.deltaContent.isNotEmpty()) shown = true
                    emit(LlmStreamChunk.Delta(chunk.deltaContent))
                }
            }
            emit(LlmStreamChunk.Done)
        } catch (t: Throwable) {
            if (shown && t !is kotlinx.coroutines.CancellationException) {
                Timber.tag("CloudLlm").w(t, "SSE stream broke after text was shown")
                emit(LlmStreamChunk.Error("The connection broke part-way through the answer.", t))
                return@flow
            }
            Timber.tag("CloudLlm").w(t, "SSE stream failed; falling back to fake stream")
            val resp = try {
                val req = ChatCompletionRequest(
                    model = modelOverride.cleaned(),
                    messages = messages.map { it.toDto() },
                    stream = false,
                    reasoningEffort = s.effectiveReasoningEffort(),
                    temperature = overrides?.temperature ?: ChatCompletionRequest.DEFAULT_TEMPERATURE,
                    maxTokens = overrides?.maxTokens,
                )
                api.completion(chatUrl(s.activeBaseUrl()), auth, req)
            } catch (err: Throwable) {
                emit(LlmStreamChunk.Error(err.message ?: "Cloud completion failed", err))
                return@flow
            }
            val tokens = resp.firstContent.split(" ").map { if (it.endsWith('\n')) it else "$it " }
            for (tok in tokens) {
                delay(15L)
                emit(LlmStreamChunk.Delta(tok))
            }
            emit(LlmStreamChunk.Done)
        }
    }.flowOn(dispatchers.io)

    override fun streamWithTools(
        messages: List<LlmMessage>,
        tools: List<ToolDescriptor>,
    ): Flow<LlmStreamChunk> = flow {
        val s = settings.current()
        val overrides = currentCoroutineContext()[GenerationOverrides]
        if (s.activeApiKey().isBlank() && !keyOptional()) {
            emit(LlmStreamChunk.Error("cloud API key not set"))
            return@flow
        }

        val requestJson = buildString {
            append('{')
            append("\"model\":\"").append(s.selectedModel().cleaned()).append("\",")
            append("\"stream\":true,")
            overrides?.let { append(it.jsonFields()) }
            append("\"messages\":")
            append(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ChatMessage.serializer()), messages.map { it.toDto() }))
            if (tools.isNotEmpty()) {
                append(",\"tools\":[")
                tools.joinTo(this, separator = ",") { it.toJsonOpenAiString() }
                append(']')
            }
            append('}')
        }
        val auth = bearer(s.activeApiKey())

        try {
            val body = api.streamCompletionRaw(
                chatUrl(s.activeBaseUrl()),
                auth,
                requestJson.toRequestBody("application/json; charset=utf-8".toMediaType()),
            )
            body.use { consumeSseBody(it) { chunk -> emit(LlmStreamChunk.Delta(chunk.deltaContent)) } }
            emit(LlmStreamChunk.Done)
        } catch (t: Throwable) {
            Timber.tag("CloudLlm").w(t, "SSE-with-tools stream failed")
            emit(LlmStreamChunk.Error(t.message ?: "SSE stream failed", t))
        }
    }.flowOn(dispatchers.io)

    /**
     * Read an SSE [ResponseBody] line-by-line, parse each `data:` line
     * as a [ChatCompletionChunk], and invoke [onChunk] for each parsed
     * chunk. The `data: [DONE]` sentinel terminates the loop.
     */
    private inline fun consumeSseBody(body: ResponseBody, onChunk: (ChatCompletionChunk) -> Unit) {
        BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") break
                runCatching {
                    json.decodeFromString(ChatCompletionChunk.serializer(), payload)
                }.onSuccess { chunk ->
                    if (chunk.deltaContent.isNotEmpty()) onChunk(chunk)
                }.onFailure { t ->
                    Timber.tag("CloudLlm").w(t, "failed to parse SSE chunk: %s", payload)
                }
            }
        }
    }

    /**
     * Phase 2 fake-streaming fallback. Fetches a non-streaming completion
     * and re-emits it word-by-word. Used when SSE streaming fails or the
     * provider doesn't support SSE.
     */
    private fun fakeStream(messages: List<LlmMessage>): Flow<LlmStreamChunk> = flow {
        val response = try {
            complete(messages)
        } catch (t: Throwable) {
            emit(LlmStreamChunk.Error(t.message ?: "Cloud completion failed", t))
            return@flow
        }
        val tokens = response.content.split(" ").map { if (it.endsWith('\n')) it else "$it " }
        for (tok in tokens) {
            delay(15L)
            emit(LlmStreamChunk.Delta(tok))
        }
        emit(LlmStreamChunk.Done)
    }.flowOn(dispatchers.io)

    /**
     * Retry one transient transport failure. HTTP responses are deliberately
     * excluded: authentication, rate-limit, and server errors must retain
     * their existing handling instead of replaying a request blindly.
     */
    private suspend fun <T> retryTransientNetwork(block: suspend () -> T): T {
        var lastFailure: IOException? = null
        repeat(NETWORK_ATTEMPTS) { attempt ->
            try {
                return block()
            } catch (failure: IOException) {
                lastFailure = failure
                Timber.tag("CloudLlm").w(
                    failure,
                    "Cloud transport failed (attempt %d/%d)",
                    attempt + 1,
                    NETWORK_ATTEMPTS,
                )
                if (attempt + 1 < NETWORK_ATTEMPTS) {
                    delay(NETWORK_RETRY_DELAY_MS)
                }
            }
        }
        val failure = requireNotNull(lastFailure)
        throw IOException(failure.toCloudFailureMessage(), failure)
    }

    // --- helpers ---

    private fun LlmMessage.toDto(): ChatMessage {
        val contentElement: kotlinx.serialization.json.JsonElement? = when {
            attachmentUri != null && content.isNotBlank() -> kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.buildJsonObject {
                    put("type", "text")
                    put("text", content)
                })
                add(kotlinx.serialization.json.buildJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") {
                        put("url", attachmentUri)
                    }
                })
            }
            attachmentUri != null -> kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.buildJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") {
                        put("url", attachmentUri)
                    }
                })
            }
            content.isNotEmpty() || (toolCalls == null && toolCallId == null) -> JsonPrimitive(content)
            else -> null
        }
        return ChatMessage(
            role = role,
            content = contentElement,
            toolCallId = toolCallId,
            toolCalls = toolCalls?.map { tc ->
                ToolCallDto(
                    id = tc.id,
                    function = FunctionCallDto(name = tc.name, arguments = tc.argumentsJson()),
                )
            },
        )
    }

    private fun parseCompletionResponse(raw: String): LlmToolResponse {
        val element = json.parseToJsonElement(raw).jsonObject
        val model = element["model"]?.jsonPrimitive?.contentOrNull ?: "unknown"
        val choice = element["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: return LlmToolResponse(
                content = "",
                toolCalls = emptyList(),
                tokensUsed = 0,
                model = model,
                finishReason = "stop",
            )
        val message = choice["message"]?.jsonObject
        val rawContent = message?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
        // Reasoning arrives as a separate field (DeepSeek and NVIDIA send reasoning_content, OpenRouter
        // sends reasoning) or inline in <think> tags. Either way it is taken out of the answer.
        val reasoningField = listOf("reasoning_content", "reasoning").firstNotNullOfOrNull { key ->
            (message?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        }.orEmpty()
        val split = ReasoningSplitter.split(rawContent, reasoningField)
        val content = split.answer
        val finishReason = choice["finish_reason"]?.jsonPrimitive?.contentOrNull ?: "stop"
        val tokensUsed = element["usage"]?.jsonObject?.get("total_tokens")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: (content.length / 4)

        val structuredToolCalls = message?.get("tool_calls")?.jsonArray?.mapNotNull { tc ->
            val obj = tc.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val fn = obj["function"]?.jsonObject ?: return@mapNotNull null
            val name = fn["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val argsRaw = fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}"
            val args = runCatching {
                json.parseToJsonElement(argsRaw).jsonObject.mapValues { it.value }
            }.getOrDefault(emptyMap())
            ToolCall(id = id, name = name, arguments = args)
        } ?: emptyList()

        // Fallback: Hermes/Nous-style models emit tool calls as text tags in
        // `content` (e.g. <tool_call>{...}</tool_call>) rather than the OpenAI
        // structured `tool_calls` field. When the structured field is empty,
        // try to recover them from the text so the tool loop still fires.
        val (finalContent, finalToolCalls) = if (structuredToolCalls.isEmpty()) {
            com.hermes.agent.data.llm.extractTextToolCalls(content, json)
        } else {
            content to structuredToolCalls
        }

        return LlmToolResponse(
            content = finalContent,
            toolCalls = finalToolCalls,
            tokensUsed = tokensUsed,
            model = model,
            finishReason = finishReason,
            reasoning = split.reasoning,
        )
    }
}

/**
 * Extension: serialize a [ToolDescriptor] to the OpenAI `tools` array entry
 * format. Kept here as a private top-level function so the descriptor class
 * stays pure-Kotlin in the domain layer.
 */
internal fun ToolDescriptor.toJsonOpenAiString(): String =
    toolSchemaJson.encodeToString(JsonObject.serializer(), toOpenAiJsonObject())

/**
 * Builds the OpenAI tool schema through kotlinx.serialization rather than by
 * concatenating JSON text.
 *
 * The hand-rolled version escaped only `"`, so a description carrying a
 * newline, tab, or backslash emitted a raw control character inside a string
 * literal and the whole request body became unparseable — providers rejected it
 * with HTTP 400 before any model ran. Descriptions are prose written by tool
 * authors (and, for script modules, by third parties), so they must be treated
 * as arbitrary text, never as pre-escaped JSON.
 */
internal fun ToolDescriptor.toOpenAiJsonObject(): JsonObject = buildJsonObject {
    put("type", "function")
    putJsonObject("function") {
        put("name", name)
        put("description", description)
        putJsonObject("parameters") {
            put("type", "object")
            putJsonObject("properties") {
                parameters.forEach { p ->
                    putJsonObject(p.name) {
                        put("type", p.type.jsonSchemaType)
                        put("description", p.description)
                        p.enumValues?.let { values ->
                            putJsonArray("enum") { values.forEach { add(it) } }
                        }
                        if (p.type.jsonSchemaType == "array") {
                            putJsonObject("items") {
                                put("type", p.itemType.jsonSchemaType)
                            }
                        }
                    }
                }
            }
            putJsonArray("required") {
                parameters.filter { it.required }.forEach { add(it.name) }
            }
        }
    }
}

private val toolSchemaJson = Json { encodeDefaults = true }
