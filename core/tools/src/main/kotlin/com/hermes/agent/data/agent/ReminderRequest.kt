package com.hermes.agent.data.agent

import com.hermes.agent.data.tools.NaturalTime
import java.time.ZoneId
import java.util.Locale

/**
 * "Remind me to call the plumber tomorrow at 9", "add a to-do: pay rent on friday".
 *
 * The on-device model took these to the wrong tool (desktop_bots, then a failed job id), or made the to-do
 * and left the time out while saying it had set one. Both are settled here, without the model: the task and
 * the time are read from the sentence and the to-do is made directly.
 *
 * Only a plain, single request counts. A question, a repeating reminder ("every Monday"), an alarm, or
 * several sentences go to the model as before.
 */
internal object ReminderRequest {

    sealed interface Result {
        /** [due] is null when the sentence had no time. [wantsAlert]: they asked to be reminded, not just to note it. */
        data class Create(val title: String, val due: NaturalTime.Found?, val wantsAlert: Boolean) : Result

        /** A time of day today that has already gone by. */
        data class TooLate(val title: String, val epochMs: Long) : Result
    }

    private val IC = RegexOption.IGNORE_CASE
    private val REMIND = Regex(
        """^(?:remind me|(?:set|create|make|add)(?: me)?(?: an?)? reminder|reminder|(?:don't|do not) let me forget)\b[ :,\-]*(.*)$""", IC,
    )
    private val TODO = Regex(
        """^(?:(?:add|create|make|put|new)(?: me)?(?: an?| another)? (?:to-?do|task)(?: item)?|(?:add|put) (?:this |that )?(?:to|on|in) my (?:to-?do|task)s?(?: list)?)\b[ :,\-]*(.*)$""", IC,
    )
    private val QUESTION_WORD = Regex("""^(?:what|when|where|who|whom|how|why|if|whether)\b""", IC)
    private val LEADING = Regex("""^(?:to|about|that|of|for|called|named|titled|saying|[:\-,])\s+""", IC)
    private val NOT_PLAIN = Regex("""\b(?:every|daily|weekly|monthly|yearly|each|recurring|repeat\w*|alarm|timer)\b|\?|\n|[.!;]\s+\S""", IC)

    fun parse(text: String, now: Long, zone: ZoneId): Result? {
        if (text.length > 240 || NOT_PLAIN.containsMatchIn(text)) return null
        val remind = REMIND.matchEntire(text)
        val rest = (remind ?: TODO.matchEntire(text))?.groupValues?.get(1) ?: return null
        // "Remind me what the plumber said" asks a question; there is no task in it.
        if (QUESTION_WORD.containsMatchIn(rest)) return null
        val found = NaturalTime.find(rest, now, zone)
        var title = if (found != null) NaturalTime.without(rest, found.ranges) else rest.trim()
        while (true) {
            val next = title.replaceFirst(LEADING, "").trim()
            if (next == title) break
            title = next
        }
        title = title.trim().trimEnd('.', ',', ';', ':')
        if (title.none(Char::isLetterOrDigit)) return null
        title = title.replaceFirstChar { it.titlecase(Locale.ROOT) }
        return when {
            found == null -> Result.Create(title, null, wantsAlert = remind != null)
            found.passed -> Result.TooLate(title, found.epochMs)
            else -> Result.Create(title, found, wantsAlert = true)
        }
    }
}
