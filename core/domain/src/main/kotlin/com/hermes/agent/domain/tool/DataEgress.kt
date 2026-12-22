package com.hermes.agent.domain.tool

import com.hermes.agent.domain.llm.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Which tools read the owner's data and which can carry model-written text off the phone.
 * A turn that has done the first needs a yes before the second: that is the shape of an
 * injected page asking for private data in the next URL.
 *
 * ponytail: name lists, not taint tracking. Not covered: data already in the prompt
 * (memories, earlier turns), Home Assistant reads, MCP and script-plugin tools, and the
 * configured model/image/speech providers. Upgrade: an egress/private flag on ToolDescriptor
 * and provenance on history messages. `notify` is left out because it only reaches the
 * connectors the owner set up, and the weather lookup because its host is fixed.
 */
object DataEgress {
    val PRIVATE_READS = setOf(
        "agenda", "app_analyze_screen", "bookmarks", "calendar", "contact_lookup", "contacts_get",
        "contacts_search", "desktop_bots", "file_list", "file_read", "kanban",
        "life_memory", "memory", "mood", "morning_brief", "home_status", "notes", "presence", "read_file", "read_notifications", "read_recent_mail",
        "search_conversations", "search_files", "search_notes", "session_search", "shell",
        "standing_orders", "termux", "todo", "transcribe_audio", "vision_analyze",
    )

    // Not `delegate`: its subagents check the mark themselves before each web call.
    private val SENDS_OUT = setOf("web_fetch", "web_search")

    /** These take a local file or a URL; a URL is fetched, so it carries text out. */
    // Every name the tools' execute() accepts, not only the one in the descriptor.
    private val URL_ARGUMENTS = mapOf(
        "vision_analyze" to listOf("image_path", "image_url", "image_uri"),
        "transcribe_audio" to listOf("audio_path", "audio_url"),
    )

    /** A call that only writes returns a receipt, not the owner's data, so it marks nothing. */
    fun readsPrivate(toolName: String, arguments: Map<String, JsonElement>): Boolean =
        toolName in PRIVATE_READS && arguments.text("action") !in WRITE_ACTIONS

    private val WRITE_ACTIONS = setOf("add", "create", "delete", "propose")

    fun sendsOut(toolName: String, arguments: Map<String, JsonElement>): Boolean =
        toolName in SENDS_OUT ||
            // A task posted to the swarm is handed to other machines and their cloud models.
            (toolName == "swarm_control" && arguments.text("action") == "post_task") ||
            (toolName == "browser" && arguments.text("action") in setOf("open", "type")) ||
            URL_ARGUMENTS[toolName].orEmpty()
                .any { arguments.text(it)?.trim()?.startsWith("http", ignoreCase = true) == true }

    private fun Map<String, JsonElement>.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /** The tool a call really runs: `tool_call` is only a wrapper around another one. */
    fun target(call: ToolCall): Pair<String, Map<String, JsonElement>> {
        if (call.name != "tool_call") return call.name to call.arguments
        val name = (call.arguments["tool_name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val nested = call.arguments["arguments"]
        val arguments = nested as? JsonObject
            ?: (nested as? JsonPrimitive)?.contentOrNull
                ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
        return name to arguments.orEmpty()
    }

    /** Every string the model put in the arguments, however deeply nested. */
    fun argumentText(arguments: Map<String, JsonElement>): String {
        fun walk(element: JsonElement): List<String> = when (element) {
            is JsonPrimitive -> listOfNotNull(element.contentOrNull)
            is JsonArray -> element.flatMap(::walk)
            is JsonObject -> element.values.flatMap(::walk)
        }
        return arguments.values.flatMap(::walk).joinToString("\n")
    }
}

/**
 * "This turn has read private data", carried in the coroutine context so every step of a turn
 * and the subagents it starts share one answer.
 */
class PrivateDataMark : AbstractCoroutineContextElement(Key) {
    val read = AtomicBoolean(false)

    companion object Key : CoroutineContext.Key<PrivateDataMark>
}
