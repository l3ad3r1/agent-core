package com.hermes.agent.data.llm
import timber.log.Timber
import com.hermes.agent.domain.llm.*
import com.hermes.agent.domain.settings.*

import com.hermes.agent.data.agent.ToolCallPrompt
import com.hermes.agent.domain.tool.ToolDescriptor
import com.hermes.agent.domain.tool.ToolParameterType
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json

internal data class LocalPrompt(
    val system: String,
    val conversation: String,
)

/** How many tool descriptors the on-device model is shown at once. */
private const val MAX_LOCAL_TOOLS = 8

/** Arguments and allowed values shown per tool, so one large tool cannot crowd out the rest. */
private const val MAX_LOCAL_ARGS = 10
private const val MAX_LOCAL_ENUM_VALUES = 12

/** The newest user message or tool result is the turn being answered; see [buildLocalPrompt]. */
internal fun isLiveTurn(m: LlmMessage): Boolean = m.role == "user" || m.role == "tool"

/**
 * Splits the conversation into a system block and the single live user turn.
 *
 * The native side applies the model's own chat template (see
 * `chat_add_and_format` in `ai_chat.cpp`), so whatever goes in as the user turn
 * is wrapped in that model's real user/assistant markers. Handing it a
 * "User:/Assistant:" transcript therefore formatted the conversation twice: the
 * model was shown a labelled script inside a user turn and asked to continue it,
 * so it obligingly wrote "Assistant:" of its own. That reply was stored with the
 * prefix, replayed as history next turn, and the prefixes stacked up.
 *
 * Prior turns are now context inside the system block, and only the newest user
 * message is the user turn — which is what the template expects.
 */
internal fun buildLocalPrompt(
    messages: List<LlmMessage>,
    maxConversationChars: Int = 6_000,
    // A phone-class 1B model prefills roughly 40-80 tokens/sec. The agent's full
    // system prompt (persona + memory + skills + the whole tool catalogue) runs
    // to ~25 KB / ~7k tokens, and decoding that in one uninterruptible native
    // pass takes long enough that ART's GC SuspendAll watchdog kills the app
    // mid-turn — the "freezing mid chat" that a cloud-to-local failover triggers.
    // Keep the head of the system block (the part that says who the model is and
    // how to answer) and drop the rest; this is a "cloud is down, give a basic
    // answer" path, not the agent.
    maxSystemChars: Int = 3_000,
): LocalPrompt {
    val systemMessages = messages.filter { it.role == "system" }
    // The first system message is the stable one; anything after it is per-turn
    // recall. They are kept apart so the stable half can head the prompt and the
    // volatile half can sit after the history — see the assembly below.
    // Budget is shared, stable first, which is what flattening and truncating
    // the pair used to do.
    val instructions = systemMessages.firstOrNull()?.content?.trim().orEmpty()
        .let { if (it.length > maxSystemChars) it.take(maxSystemChars).trimEnd() + "\n…" else it }
    val perTurnContext = systemMessages.drop(1)
        .joinToString("\n\n") { it.content.trim() }
        .trim()
        .let {
            val budget = (maxSystemChars - instructions.length).coerceAtLeast(0)
            if (it.length > budget) it.take(budget).trimEnd() + "\n…" else it
        }
    val rendered = messages.filterNot { it.role == "system" }.map { message ->
        val label = when (message.role) {
            "user" -> "User"
            "assistant" -> "Assistant"
            "tool" -> "Tool result${message.toolCallId?.let { " ($it)" }.orEmpty()}"
            else -> message.role.replaceFirstChar { it.uppercase() }
        }
        val toolRequests = message.toolCalls.orEmpty().joinToString("\n") { call ->
            "Requested tool ${call.name} with arguments ${call.argumentsJson()}"
        }
        buildString {
            append(label).append(":\n").append(message.content.trim())
            if (toolRequests.isNotBlank()) {
                if (message.content.isNotBlank()) append('\n')
                append(toolRequests)
            }
        }
    }

    // How many of the oldest entries the window drops is rounded up to a
    // multiple of this. Dropping exactly as many as the budget requires moves
    // the front of the history by one entry every single turn, and the front of
    // the history is the start of the reusable token prefix — so the native KV
    // cache (see processSystemPrompt in ai_chat.cpp) threw the whole history
    // away and re-decoded it on every turn once the conversation outgrew
    // [maxConversationChars]. Quantising the drop holds the front still for a
    // run of turns, at the cost of forgetting a few entries earlier than
    // strictly necessary; the prefill is then paid once per run instead of once
    // per turn.
    // 6 was measured against 12 on a synthetic growing conversation: 6 gives a
    // full re-prefill every 3rd turn and costs ~19% of the window at the trim,
    // 12 gives every 6th turn but costs ~43%. The extra turns were not worth
    // that much forgotten conversation.
    val historyDropQuantum = 6

    val selected = ArrayDeque<String>()
    var used = 0
    for (entry in rendered.asReversed()) {
        val cost = entry.length + if (selected.isEmpty()) 0 else 2
        if (selected.isNotEmpty() && used + cost > maxConversationChars) break
        val fitted = if (entry.length <= maxConversationChars) {
            entry
        } else {
            val prefix = entry.substringBefore('\n') + "\n"
            prefix + entry.takeLast((maxConversationChars - prefix.length).coerceAtLeast(0))
        }
        selected.addFirst(fitted)
        used += cost.coerceAtMost(maxConversationChars)
    }
    // Round the drop up to the quantum, so the oldest kept entry only moves
    // every [historyDropQuantum] turns instead of every turn. Never drop the
    // whole window — the live turn and its immediate context must survive.
    val dropped = rendered.size - selected.size
    if (dropped > 0) {
        val quantised = ((dropped + historyDropQuantum - 1) / historyDropQuantum) * historyDropQuantum
        repeat((quantised - dropped).coerceAtMost(selected.size - 1).coerceAtLeast(0)) {
            selected.removeFirst()
        }
    }
    // The newest user message is the live turn; everything before it is history.
    // A tool result counts as a live turn too. Selecting only the newest *user*
    // message truncated the history at that message, which in an agent loop drops
    // both the assistant's tool request and the tool result that follow it — so
    // round N+1's prompt came out byte-identical to round N's. The model, with no
    // way to know the tool had already run, re-issued the same call until the loop
    // hit its round limit.
    val liveTurnIndex = messages.indexOfLast(::isLiveTurn)
    val liveMessage = messages.getOrNull(liveTurnIndex)
    val liveTurn = when {
        liveMessage == null -> ""
        // The native side wraps this in the model's own user markers, so an
        // unlabelled tool result would read as something the user typed.
        liveMessage.role == "tool" -> buildString {
            append("Tool result:\n").append(liveMessage.content.trim())
            append("\n\nThe tool has already run. Answer the user now, in plain words, ")
            append("using this result. Do not call the tool again.")
        }
        else -> liveMessage.content.trim()
    }
    val historyEntries = if (liveTurnIndex >= 0) {
        // `rendered` excludes system messages, so map the index across.
        val nonSystem = messages.filterNot { it.role == "system" }
        val liveInRendered = nonSystem.indexOfLast(::isLiveTurn)
        // Strictly before the live turn: the trailing `+ 1` this had repeated the
        // live message inside the history block as well.
        selected.filterIndexed { i, _ -> i < selected.size - (nonSystem.size - liveInRendered) }
    } else {
        selected.toList()
    }

    // Order matters for more than readability. The native side reuses the KV
    // cache for whatever token prefix is unchanged since the last turn
    // (processSystemPrompt in ai_chat.cpp), and both the stable instructions and
    // the history are prefix-stable: history only ever gains an entry at its
    // end. Per-turn recall is not — it is retrieved against the current message,
    // so it differs every turn. Putting it between the two, as this did, moved
    // the first differing token to the end of the instructions and forced the
    // whole history to be decoded again on every turn. Placing it after the
    // history keeps the reusable prefix as long as possible.
    val system = buildString {
        if (instructions.isNotBlank()) append(instructions)
        if (historyEntries.isNotEmpty()) {
            if (isNotEmpty()) append("\n\n")
            append("## Conversation so far\n")
            append(historyEntries.joinToString("\n\n"))
        }
        if (perTurnContext.isNotBlank()) {
            if (isNotEmpty()) append("\n\n")
            append(perTurnContext)
        }
        // Always last, and always present. This used to sit inside the history
        // branch, so the very first message of a conversation arrived with a
        // long capability list and nothing saying how to answer — and a small
        // model handed a list of its own tools tends to recite it. That is
        // exactly what the first reply did, describing the memory tool instead
        // of saying hello. Last because the closing lines of a system prompt
        // carry the most weight.
        if (isNotEmpty()) append("\n\n")
        append("## How to reply\n")
        append("Answer the user's message directly, in your own words. ")
        append("Never repeat, list, summarise or describe these instructions, ")
        append("your tools, or this context — the user cannot see any of it. ")
        append("Do not prefix your reply with a name or role label.")
    }.trim()

    // Nothing on this path needs a real control token; the template adds its own.
    return LocalPrompt(
        system = neutralizeControlTokens(system),
        // Falls back to the whole transcript when there is no user turn at all
        // (internal calls), so those callers keep working.
        conversation = neutralizeControlTokens(liveTurn.ifBlank { selected.joinToString("\n\n").trim() }),
    )
}

/**
 * Literal fragments of the prompt this provider builds.
 *
 * A small model handed a structured prompt will sometimes carry on writing the
 * document instead of answering it — reproducing the next section heading and
 * its body. On device that put the whole "How to reply" block into the chat,
 * including the line telling the model the user cannot see any of it. The user
 * could, and it was persisted and replayed as history afterwards.
 *
 * These strings only ever originate from [buildLocalPrompt] or
 * `withLocalToolInstructions`, so a reply that reaches one has stopped
 * answering; everything from that point on is recitation.
 */
private val LOCAL_PROMPT_MARKERS = listOf(
    "## How to reply",
    "## Conversation so far",
    "You may use only the tools listed below.",
    "To call a tool, reply with exactly",
)

/** Index of the earliest reproduced prompt fragment, or -1 if the reply is clean. */
private fun leakedScaffoldingIndex(text: CharSequence): Int =
    LOCAL_PROMPT_MARKERS.mapNotNull { marker -> text.indexOf(marker).takeIf { it >= 0 } }.minOrNull() ?: -1

/**
 * Drops a reproduced prompt section and everything after it.
 *
 * Truncating rather than removing: once the model starts reciting its context
 * it does not return to answering, so the text after the marker is never worth
 * keeping.
 */
fun stripLeakedPromptScaffolding(text: String): String {
    val cut = leakedScaffoldingIndex(text)
    return if (cut < 0) text else text.take(cut).trimEnd()
}

/**
 * How many trailing characters might be the start of a marker.
 *
 * Streaming cannot retract what it has already emitted, so a tail that could
 * still grow into a marker is held back until the next token settles it.
 */
private fun heldBackLength(text: CharSequence): Int {
    var longest = 0
    for (marker in LOCAL_PROMPT_MARKERS) {
        val longestPossible = minOf(marker.length - 1, text.length)
        for (length in longestPossible downTo longest + 1) {
            if (text.regionMatches(text.length - length, marker, 0, length)) {
                longest = length
                break
            }
        }
    }
    return longest
}

private const val THOUGHT_OPEN = "<|channel>"
private const val THOUGHT_CLOSE = "<channel|>"

/**
 * Where the answer starts in a reply that may open with Gemma 4's reasoning block
 * (`<|channel>thought ... <channel|>answer`): 0 when there is no block, -1 while it is still
 * unfinished, or might be starting. Left in, the model's private notes show up as its reply.
 */
internal fun answerStart(reply: CharSequence): Int {
    var start = 0
    while (true) {
        var open = start
        while (open < reply.length && reply[open].isWhitespace()) open++
        val tail = reply.substring(open)
        if (!tail.startsWith(THOUGHT_OPEN)) {
            return if (tail.isNotEmpty() && THOUGHT_OPEN.startsWith(tail)) -1 else start
        }
        val close = reply.indexOf(THOUGHT_CLOSE, open)
        if (close < 0) return -1
        start = close + THOUGHT_CLOSE.length
    }
}

/** Signals that the reply reached prompt scaffolding and generation can stop. */
private class ScaffoldingReached : Exception(null, null, false, false)

/**
 * Strips role labels the model writes at the start of its own reply.
 *
 * Belt and braces alongside the prompt fix: a small model will still sometimes
 * open with "Assistant:". Left in, that text is persisted and replayed as
 * history, and the labels compound turn after turn — which is exactly how a
 * single stray prefix became two.
 */
fun stripLeadingRoleLabel(text: String): String {
    var out = text.trimStart()
    val label = Regex("^(assistant|ai|hermes|bot)\\s*:\\s*", RegexOption.IGNORE_CASE)
    // Repeats, because a contaminated history can produce more than one.
    while (true) {
        val stripped = out.replaceFirst(label, "")
        if (stripped == out) break
        out = stripped.trimStart()
    }
    return out
}

class LocalLlmProvider @Inject constructor(
    private val localLlmManager: LocalLlmManager,
    private val json: Json,
    private val toolIndex: ToolEmbeddingIndex? = null,
) : LlmProvider {
    override val name: String = "On-device model"
    override val isOnDevice: Boolean = true
    override val model: String = "local-gguf"

    override suspend fun complete(messages: List<LlmMessage>): LlmResponse {
        val response = StringBuilder()
        stream(messages).collect { chunk ->
            when (chunk) {
                is LlmStreamChunk.Delta -> response.append(chunk.text)
                is LlmStreamChunk.Error -> error(chunk.message)
                is LlmStreamChunk.ToolCallDelta,
                LlmStreamChunk.Done,
                -> Unit
            }
        }
        return LlmResponse(
            // Stripped here rather than in stream(): the label arrives split
            // across tokens, so only the assembled text can be matched.
            // stream() already truncates at a reproduced prompt section; this
            // repeats it for the assembled text, where a marker split across
            // token boundaries at the very end can still surface.
            content = stripLeakedPromptScaffolding(stripLeadingRoleLabel(response.toString())),
            tokensUsed = 0,
            model = model,
            finishReason = "stop",
        )
    }

    override fun stream(messages: List<LlmMessage>): Flow<LlmStreamChunk> = flow {
        val prompt = buildLocalPrompt(messages)
        if (prompt.conversation.isBlank()) {
            emit(LlmStreamChunk.Error("The local model needs a user or tool message."))
            return@flow
        }
        // Debuggable builds only: the exact prompt the on-device model gets, for matching training data to it.
        // FileLogTree keeps the whole text (logcat cuts a line at ~4 KB); it carries what the user typed, so
        // release builds never write it.
        if (runCatching { localLlmManager.isDebuggable }.getOrDefault(false)) {
            timber.log.Timber.tag("LocalPrompt").i(
                "system (%d chars):\n%s\n---- user turn:\n%s\n---- end",
                prompt.system.length, prompt.system, prompt.conversation,
            )
        }
        val received = StringBuilder()
        var emitted = 0
        try {
            localLlmManager.generateResponse(prompt.system, prompt.conversation).collect { token ->
                received.append(token)
                val start = answerStart(received)
                if (start < 0) return@collect
                if (start > emitted) emitted = start
                // Only the answer is searched: reasoning may well quote the instructions.
                val found = leakedScaffoldingIndex(received.substring(start))
                if (found >= 0) {
                    val cut = start + found
                    if (cut > emitted) emit(LlmStreamChunk.Delta(received.substring(emitted, cut)))
                    emitted = received.length
                    // Stops the model rather than only hiding its output: the
                    // rest of the reply is recitation, and generating it costs
                    // seconds on device.
                    throw ScaffoldingReached()
                }
                val safe = received.length - heldBackLength(received)
                if (safe > emitted) {
                    emit(LlmStreamChunk.Delta(received.substring(emitted, safe)))
                    emitted = safe
                }
            }
            // Nothing held back turned out to be a marker. A reply that ended inside its reasoning
            // has no answer to flush.
            val inThought = received.trimStart().startsWith(THOUGHT_OPEN) && answerStart(received) < 0
            if (!inThought && received.length > emitted) emit(LlmStreamChunk.Delta(received.substring(emitted)))
        } catch (_: ScaffoldingReached) {
            // Expected end of a contaminated reply, not a failure.
        }
        emit(LlmStreamChunk.Done)
    }

    /**
     * True for a general question no tool has anything to do with. Deliberately narrow: only a
     * fresh question, matched by no tool's words, that meaning ranking exists for and is not sure
     * about, and that is not about the user or about anything current.
     */
    private suspend fun needsNoTools(messages: List<LlmMessage>, tools: List<ToolDescriptor>): Boolean {
        val last = messages.lastOrNull()?.takeIf { it.role == "user" } ?: return false
        val turn = withoutReplyInstructions(last.content)
        if (tools.isEmpty() || !isGeneralQuestion(turn)) return false
        val byWords = tools.firstOrNull { toolCoverage(it, turn) >= MIN_TOOL_COVERAGE }
        val best = toolIndex?.rank(turn, tools)?.firstOrNull()
        // Meaning ranking exists only once EmbeddingGemma is the embedder. Without it this used to mean
        // "keep every tool", so a plain question paid for the whole tool list ("what is 17 times 3" took
        // 29 s of prompt reading on the tablet). Unranked, a short question no tool's words match goes
        // without tools too.
        // One shared word is a coincidence ("times" in "17 times 3" matched the date and time tool), so
        // unranked it takes two.
        val none = if (best != null) {
            byWords == null && best.second < SEMANTIC_ACCEPT_SCORE
        } else {
            dropsToolsUnranked(turn, tools)
        }
        Timber.tag("LocalTools").i(
            "general question: offering %s (words: %s, meaning: %s %.2f)",
            if (none) "no tools" else "the tools", byWords?.name, best?.first?.name, best?.second ?: -1.0,
        )
        return none
    }

    override suspend fun completeWithTools(
        messages: List<LlmMessage>,
        tools: List<ToolDescriptor>,
    ): LlmToolResponse {
        // The phone reads the tool list at about 90 tokens a second: 11 s before "New Delhi".
        val offered = if (needsNoTools(messages, tools)) emptyList() else tools
        val augmentedMessages = when {
            offered.isNotEmpty() -> messages.withLocalToolInstructions(offered)
            else -> messages.map {
                if (it.role == "system") it.copy(content = it.content.replace(ToolCallPrompt.INSTRUCTION, "").trim()) else it
            }
        }
        val response = complete(augmentedMessages)
        // The advertised names gate the loose-format recovery: a small model
        // that writes its call as a heading and a bare object still lands.
        val split = ReasoningSplitter.split(response.content)
        val (content, toolCalls) = extractTextToolCalls(split.answer, json, offered.map { it.name }.toSet())
        return LlmToolResponse(
            content = content,
            toolCalls = toolCalls,
            tokensUsed = response.tokensUsed,
            model = response.model,
            finishReason = if (toolCalls.isEmpty()) response.finishReason else "tool_calls",
            reasoning = split.reasoning,
        )
    }

    override suspend fun isAvailable(): Boolean = localLlmManager.isModelDownloaded()
}

/**
 * Every argument of [tool], with "required" and the allowed values, plus which arguments each action
 * needs. Only the required names were listed before, and on the S24U both Llama 3.2 1B and WePocketModel
 * 2B then wrote `alarm{action:"set", time:"6:30"}` for "set an alarm for 6:30 am": an action the tool
 * does not have and an argument it does not take (it wants action=set_alarm, hour, minute).
 */
internal fun localArgumentNote(tool: ToolDescriptor): String {
    if (tool.parameters.isEmpty()) return ""
    val args = tool.parameters.take(MAX_LOCAL_ARGS).joinToString(", ") { p ->
        val notes = buildList {
            if (p.required) add("required")
            p.enumValues?.takeIf { p.type == ToolParameterType.STRING && it.isNotEmpty() }?.let { values ->
                add("one of " + values.take(MAX_LOCAL_ENUM_VALUES).joinToString("|"))
            }
        }
        if (notes.isEmpty()) p.name else "${p.name} (${notes.joinToString("; ")})"
    }
    val perAction = tool.requiredByAction
        .filterKeys { it != "*" }
        .entries.joinToString("; ") { (action, needs) -> "action=$action needs ${needs.joinToString(", ") { it.replace("|", " or ") }}" }
    return buildString {
        append(" Arguments: ").append(args).append('.')
        if (perAction.isNotEmpty()) append(' ').append(perAction).append('.')
    }
}

/** The whole first system block the local model may get; [buildLocalPrompt] cuts anything longer from the end. */
internal const val LOCAL_SYSTEM_MAX_CHARS = 3_000

/** Room the tool list may take inside [LOCAL_SYSTEM_MAX_CHARS]; the persona gets the rest. */
internal const val LOCAL_TOOL_BLOCK_MAX_CHARS = 2_000

private const val LOCAL_TOOL_CALL_HOWTO =
    "To call a tool, reply with exactly " +
        "<tool_call>{\"name\":\"tool_name\",\"arguments\":{}}</tool_call>. " +
        "Put every argument the tool lists as required inside `arguments`. " +
        "For example: " +
        "<tool_call>{\"name\":\"todo\",\"arguments\":" +
        "{\"action\":\"create\",\"title\":\"Buy milk\"}}</tool_call>. " +
        "Write nothing else on that turn — no heading, no explanation. " +
        "Otherwise answer normally. Never invent a tool name."

/**
 * The local model's system block: the agent's persona, then the tools it may call.
 *
 * The tool list used to be appended after the whole cloud system prompt, which already carries the cloud
 * model's own tool-calling section ([ToolCallPrompt.INSTRUCTION], ~1.1 KB). [buildLocalPrompt] then cut the
 * block to 3,000 characters from the end, so the list lost all but its first few tools and the closing
 * "how to call a tool" line: the local model was told to call tools it could not see. Now the cloud section
 * is dropped here (this list says the same for the local model), the list gets up to
 * [LOCAL_TOOL_BLOCK_MAX_CHARS] filled tool by tool, and only the persona is shortened to make it all fit.
 */
internal fun List<LlmMessage>.withLocalToolInstructions(tools: List<ToolDescriptor>): List<LlmMessage> {
    // A 1B model cannot juggle a large tool catalogue, and every extra line is
    // prefill the device pays for on a path that already risks a watchdog kill.
    // Cap the count and trim each description.
    val lines = tools.take(MAX_LOCAL_TOOLS).map { tool ->
        "- ${tool.name}: ${tool.description.substringBefore('\n').take(100)}${localArgumentNote(tool)}"
    }
    val header = "You may use only the tools listed below."
    val fixed = header.length + LOCAL_TOOL_CALL_HOWTO.length + 120
    val listed = mutableListOf<String>()
    for (line in lines) {
        if (listed.isNotEmpty() && fixed + listed.sumOf { it.length + 1 } + line.length > LOCAL_TOOL_BLOCK_MAX_CHARS) break
        listed += if (listed.isEmpty()) line.take(LOCAL_TOOL_BLOCK_MAX_CHARS - fixed) else line
    }
    val instruction = buildString {
        appendLine(header)
        listed.forEach { appendLine(it) }
        if (tools.size > listed.size) {
            appendLine("(${tools.size - listed.size} more tools are available but not listed here.)")
        }
        append(LOCAL_TOOL_CALL_HOWTO)
    }
    val systemIndex = indexOfFirst { it.role == "system" }
    if (systemIndex < 0) return listOf(LlmMessage(role = "system", content = instruction)) + this
    val persona = this[systemIndex].content.replace(ToolCallPrompt.INSTRUCTION, "").trim()
    val room = LOCAL_SYSTEM_MAX_CHARS - instruction.length - 4
    val fitted = when {
        persona.length <= room -> persona
        room > 0 -> persona.take(room).trimEnd() + "\n…"
        else -> ""
    }
    return toMutableList().apply {
        this[systemIndex] = this[systemIndex].copy(content = (if (fitted.isBlank()) "" else fitted + "\n\n") + instruction)
    }
}

private val QUESTION_START = Regex(
    "^(what|who|why|how|which|where|when|can you explain|explain|define|tell me about)\\b",
)

/** Words that make a question about the user or the present, which a tool may be needed for. */
private val PERSONAL_OR_CURRENT = Regex(
    "\\b(i|my|me|mine|our|we|today|tonight|tomorrow|yesterday|now|current|currently|latest|recent|news|score|price|weather|time|date)\\b",
)

/** Without meaning ranking: a short general question goes without tools unless a tool shares two of its words. */
internal fun dropsToolsUnranked(turn: String, tools: List<ToolDescriptor>): Boolean =
    isShortQuestion(turn) && tools.none {
        namesATool(it, turn) || (toolCoverage(it, turn) >= MIN_TOOL_COVERAGE && toolRelevance(it, turn) >= 2.0)
    }

/** The question uses a word of the tool's own name ("alarms" for the alarm tool): not a coincidence. */
private fun namesATool(tool: ToolDescriptor, turn: String): Boolean {
    val parts = tool.name.lowercase().split('_', '-').filter { it.length >= 4 }
    return Regex("[a-z]+").findAll(turn.lowercase()).any { w -> w.value.length >= 4 && parts.any { w.value.startsWith(it) || it.startsWith(w.value) } }
}

/** Short enough that dropping the tool list without meaning ranking is a safe bet. */
fun isShortQuestion(turn: String): Boolean = turn.trim().split(Regex("\\s+")).size <= MAX_UNRANKED_QUESTION_WORDS

private const val MAX_UNRANKED_QUESTION_WORDS = 14

fun isGeneralQuestion(turn: String): Boolean {
    val t = turn.trim().lowercase()
    if (!QUESTION_START.containsMatchIn(t)) return false
    return !PERSONAL_OR_CURRENT.containsMatchIn(t.removePrefix("tell me about"))
}
