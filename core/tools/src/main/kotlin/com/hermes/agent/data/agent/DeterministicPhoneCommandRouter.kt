package com.hermes.agent.data.agent

import com.hermes.agent.data.tools.ToolTime
import com.hermes.agent.domain.llm.ToolCall
import com.hermes.agent.domain.model.AgentRole
import com.hermes.agent.domain.repository.TodoAlert
import com.hermes.agent.util.IdGenerator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.time.ZoneId
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

data class DeterministicPhoneCommand(
    val call: ToolCall,
    val role: AgentRole,
    /** Words the reply from what the tool returned; null shows the tool's own output. */
    val reply: ((success: Boolean, output: String) -> String)? = null,
    /** When set, nothing is run: this is the whole reply (a request that cannot be carried out as asked). */
    val refusal: String? = null,
)

/** High-confidence phone commands that do not require an LLM. */
@Singleton
class DeterministicPhoneCommandRouter @Inject constructor() {

    /** Replaced in tests. */
    internal var clock: () -> Long = System::currentTimeMillis
    internal var zone: ZoneId = ZoneId.systemDefault()

    fun match(input: String): DeterministicPhoneCommand? {
        val text = withoutPoliteness(input)
        val lower = text.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

        if (!input.trimEnd().endsWith("?")) reminder(text)?.let { return it }

        TIMER.matchEntire(lower)?.let { match ->
            val amount = match.groupValues[1].toIntOrNull() ?: return null
            val seconds = when (match.groupValues[2]) {
                "hour", "hours" -> amount * 3600
                "minute", "minutes" -> amount * 60
                else -> amount
            }
            return command("alarm", AgentRole.DEVICE_CONTROL,
                "action" to "set_timer", "duration_seconds" to seconds)
        }

        ALARM.matchEntire(lower)?.let { match ->
            val hourRaw = match.groupValues[1].toIntOrNull() ?: return null
            val minute = match.groupValues[2].toIntOrNull().takeIf { match.groupValues[2].isNotEmpty() } ?: 0
            val suffix = match.groupValues[3]
            val hour = when {
                suffix == "pm" && hourRaw < 12 -> hourRaw + 12
                suffix == "am" && hourRaw == 12 -> 0
                else -> hourRaw
            }
            if (hour !in 0..23 || minute !in 0..59) return null
            return command("alarm", AgentRole.DEVICE_CONTROL,
                "action" to "set_alarm", "hour" to hour, "minute" to minute)
        }

        FLASHLIGHT.matchEntire(lower)?.let { match ->
            return command("device_control", AgentRole.DEVICE_CONTROL,
                "action" to "flashlight", "enabled" to (match.groupValues[1] == "on"))
        }
        DND.matchEntire(lower)?.let { match ->
            return command("device_control", AgentRole.DEVICE_CONTROL,
                "action" to "set_dnd", "enabled" to (match.groupValues[1] == "on"))
        }
        VOLUME.matchEntire(lower)?.let { match ->
            return command("device_control", AgentRole.DEVICE_CONTROL,
                "action" to "set_volume", "stream" to match.groupValues[1].ifBlank { "music" },
                "level" to (match.groupValues[2].toIntOrNull() ?: return null))
        }
        RINGER.matchEntire(lower)?.let { match ->
            return command("device_control", AgentRole.DEVICE_CONTROL,
                "action" to "set_ringer_mode", "mode" to match.groupValues[1])
        }

        NAVIGATE.matchEntire(text)?.let { match ->
            val destination = match.groupValues[1].trim().takeIf { it.isNotEmpty() } ?: return null
            return command("navigation", AgentRole.DEVICE_CONTROL,
                "action" to "navigate", "query" to destination)
        }

        when (lower) {
            "play music", "pause music", "play or pause music" ->
                return command("media_control", AgentRole.DEVICE_CONTROL, "action" to "play_pause")
            "next song", "next track", "skip song", "play next", "play next song", "play next track",
            "play the next song", "play the next track" ->
                return command("media_control", AgentRole.DEVICE_CONTROL, "action" to "next")
            "previous song", "previous track", "play previous song", "play previous track",
            "play the previous song", "play the previous track", "play the last song again",
            "play the song before this" ->
                return command("media_control", AgentRole.DEVICE_CONTROL, "action" to "previous")
        }
        // "play it again", "play music where I left off": about what was playing, not a title to
        // search for. Searching for those words is worse than letting a model read them.
        if (NOT_A_TITLE.containsMatchIn(lower)) return null
        PLAY_SEARCH.matchEntire(text)?.let { match ->
            return command("media_control", AgentRole.DEVICE_CONTROL,
                "action" to "play_search", "query" to match.groupValues[1].trim())
        }

        DIAL.matchEntire(lower)?.let { match ->
            return command("communication", AgentRole.PRODUCTIVITY,
                "action" to "dial", "recipient" to match.groupValues[1])
        }
        CONTACT.matchEntire(text)?.let { match ->
            return command("contact_lookup", AgentRole.PRODUCTIVITY,
                "query" to match.groupValues[1].trim())
        }
        return null
    }

    private fun reminder(text: String): DeterministicPhoneCommand? {
        val now = clock()
        return when (val request = ReminderRequest.parse(text, now, zone) ?: return null) {
            is ReminderRequest.Result.TooLate -> DeterministicPhoneCommand(
                call = ToolCall(IdGenerator.newId(), "todo", emptyMap()),
                role = AgentRole.PRODUCTIVITY,
                refusal = "That time has already passed (${ToolTime.words(request.epochMs, zone)}), so I haven't set " +
                    "\u201c${request.title}\u201d. Tell me a time that is still ahead and I'll set it.",
            )
            is ReminderRequest.Result.Create -> {
                val arguments = buildList {
                    add("action" to "create")
                    add("title" to request.title)
                    request.due?.let { add("due_date_ms" to it.epochMs) }
                }
                command("todo", AgentRole.PRODUCTIVITY, *arguments.toTypedArray()).copy(
                    reply = { success, output -> reminderReply(request, success, output) },
                )
            }
        }
    }

    private fun reminderReply(request: ReminderRequest.Result.Create, success: Boolean, output: String): String {
        val title = "\u201c${request.title}\u201d"
        return when {
            !success -> "I couldn't save $title: $output"
            TodoAlert.NO_ALERT in output ->
                "Saved $title for ${request.due?.let { ToolTime.words(it.epochMs, zone) }}, but no alert will come: " +
                    output.substringAfter(TodoAlert.NO_ALERT + ": ").substringBefore(". Tell the user").trim() + "."
            "A notification will appear" in output && request.due != null ->
                "Done. I'll notify you on ${ToolTime.words(request.due.epochMs, zone)}: $title."
            request.wantsAlert ->
                "Saved $title as a to-do, but you didn't give a time, so nothing will alert you. Tell me when it's due and I'll set it."
            else -> "Added $title to your to-dos."
        }
    }

    /** The command itself: "Hey Jeeves, can you turn on the torch, please?" is "turn on the torch". */
    private fun withoutPoliteness(input: String): String {
        var text = input.trim().trimEnd('.', '!', '?', ',', ' ')
        while (true) {
            val next = text.replaceFirst(LEADING_FILLER, "").replaceFirst(TRAILING_FILLER, "")
            if (next == text) return text
            text = next
        }
    }

    private fun command(tool: String, role: AgentRole, vararg arguments: Pair<String, Any>): DeterministicPhoneCommand {
        val json = arguments.associate { (key, value) ->
            key to when (value) {
                is Boolean -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                else -> JsonPrimitive(value.toString())
            } as JsonElement
        }
        return DeterministicPhoneCommand(ToolCall(IdGenerator.newId(), tool, json), role)
    }

    companion object {
        private val LEADING_FILLER = Regex(
            "^(?:(?:hey|hi|ok|okay)[ ,]+jeeves[ ,]+|jeeves[ ,]+|(?:please|pls|plz|kindly|can you|could you|would you|will you)[ ,]+)",
            RegexOption.IGNORE_CASE,
        )
        // Only after "please": "now", "thanks" and "for me" can end a song or a place name.
        private val TRAILING_FILLER = Regex("[ ,]+(?:please|pls|plz)$", RegexOption.IGNORE_CASE)
        private val NOT_A_TITLE = Regex("^play (?:(?:it|that|this|them|again)(?: again)?$|music again$)|^play .*\\bwhere (?:i|we) left off$")
        private val TIMER = Regex("(?:set|start)(?: a)? timer(?: for)? (\\d+) (seconds?|minutes?|hours?)", RegexOption.IGNORE_CASE)
        private val ALARM = Regex("(?:set|create)(?: an?)? alarm(?: for| at)? (\\d{1,2})(?::(\\d{2}))? ?(am|pm)?", RegexOption.IGNORE_CASE)
        private val FLASHLIGHT = Regex("turn (on|off) (?:the )?(?:flashlight|torch)", RegexOption.IGNORE_CASE)
        private val DND = Regex("turn (on|off) (?:do not disturb|dnd)", RegexOption.IGNORE_CASE)
        private val VOLUME = Regex("set (?:the )?(?:(music|ring|notification|alarm|system) )?volume to (\\d+)", RegexOption.IGNORE_CASE)
        private val RINGER = Regex("set (?:the )?(?:phone|ringer)(?: mode)? to (normal|vibrate|silent)", RegexOption.IGNORE_CASE)
        private val NAVIGATE = Regex("(?:navigate|give me directions|take me) to (.+)", RegexOption.IGNORE_CASE)
        private val PLAY_SEARCH = Regex("play (.+)", RegexOption.IGNORE_CASE)
        private val DIAL = Regex("(?:call|dial) ([+0-9][0-9 ()-]{4,})", RegexOption.IGNORE_CASE)
        private val CONTACT = Regex("(?:find|search for|look up) contact (.+)", RegexOption.IGNORE_CASE)
    }
}
