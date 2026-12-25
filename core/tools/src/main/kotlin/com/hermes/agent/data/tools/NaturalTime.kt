package com.hermes.agent.data.tools

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Times as people say them: "today at 9:19", "tomorrow morning", "in 20 minutes", "friday 5pm".
 *
 * The on-device model is poor at turning those into a stored date-time. It put the time in the
 * title and left the due date empty, and still replied "due today at 09:19". This reads the words
 * itself so the date no longer depends on the model.
 *
 * English only. It finds the pieces of a time in a sentence and says where they were, so the rest
 * of the sentence (the task) can be kept apart from them.
 */
object NaturalTime {

    /**
     * A time read from a sentence. [passed] is true only when the person named today (or today's date)
     * with a time of day that has already gone by; every other wording is moved to the next one that
     * comes. [ranges] are the words that gave the time, for [without].
     */
    data class Found(val epochMs: Long, val ranges: List<IntRange>, val passed: Boolean, val hasClock: Boolean)

    private val IC = RegexOption.IGNORE_CASE
    private const val MONTH = "(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)"

    private val RELATIVE = Regex("""\bin\s+(half an?|an?|\d+(?:\.\d+)?)\s*(minutes?|mins?|hours?|hrs?|days?|weeks?)\b""", IC)
    private val DAY_AFTER = Regex("""\bday after tomorrow\b""", IC)
    private val TOMORROW = Regex("""\btomorrow\b""", IC)
    private val TODAY = Regex("""\b(today|tonight)\b""", IC)
    private val NEXT_WEEK = Regex("""\bnext week\b""", IC)
    private val WEEKDAY_FULL = Regex("""\b(?:(next|this|coming|on)\s+)?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b""", IC)
    private val WEEKDAY_SHORT = Regex("""\b(next|this|on)\s+(mon|tues?|wed|thu(?:rs?)?|fri|sat|sun)\b""", IC)
    private val DATE_DM = Regex("""\b(?:on\s+)?(\d{1,2})(?:st|nd|rd|th)?(?:\s+of)?\s+$MONTH\b""", IC)
    private val DATE_MD = Regex("""\b(?:on\s+)?$MONTH\s+(\d{1,2})(?:st|nd|rd|th)?\b(?!:)""", IC)
    private val DAYPART = Regex("""\b(morning|afternoon|evening|night|noon|midday|midnight)\b""", IC)
    private val CLOCK = Regex("""(?<![\d:.\-/])(?:\b(at|@)\s*)?(\d{1,2})(?::(\d{2}))?(?:\s*(a\.?m\.?|p\.?m\.?)(?![a-z]))?(?!\d|[/\-]\d|:\d)""", IC)
    /** "9 at night", "7 in the morning": a bare hour that the part of the day makes a clock time. */
    private val HOUR_IN_PART = Regex("""(?<![\d:.\-/])\b(\d{1,2})\s+(?:at|in the)\s+(?=(?:morning|afternoon|evening|night)\b)""", IC)
    private val OCLOCK = Regex("""\b(\d{1,2})\s*o'?\s?clock\b""", IC)

    fun find(text: String, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): Found? {
        val nowZ = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(now), zone)

        RELATIVE.find(text)?.let { m ->
            val amount = when (val a = m.groupValues[1].lowercase(Locale.ROOT)) {
                "a", "an" -> 1.0
                "half a", "half an" -> 0.5
                else -> a.toDouble()
            }
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            val at = when {
                unit.startsWith("min") -> nowZ.plusSeconds((amount * 60).toLong())
                unit.startsWith("h") -> nowZ.plusSeconds((amount * 3600).toLong())
                unit.startsWith("d") -> nowZ.plusSeconds((amount * 86_400).toLong())
                else -> nowZ.plusSeconds((amount * 7 * 86_400).toLong())
            }
            return Found(at.withSecond(0).withNano(0).toInstant().toEpochMilli(), listOf(m.range), passed = false, hasClock = true)
        }

        val ranges = mutableListOf<IntRange>()
        var date: LocalDate? = null
        var explicitToday = false
        var sameWeekday = false
        var defaultHour: Pair<Int, Int>? = null // "tonight" implies a time of day
        var tonight = false

        fun day(range: IntRange, value: LocalDate) { ranges += range; date = value }

        val today = nowZ.toLocalDate()
        val dayAfter = DAY_AFTER.find(text)
        if (dayAfter != null) day(dayAfter.range, today.plusDays(2))
        TOMORROW.find(text)?.takeIf { dayAfter == null || it.range.first !in dayAfter.range }?.let { day(it.range, today.plusDays(1)) }
        if (date == null) TODAY.find(text)?.let { m ->
            day(m.range, today)
            explicitToday = true
            if (m.groupValues[1].equals("tonight", ignoreCase = true)) { defaultHour = 20 to 0; tonight = true }
        }
        if (date == null) NEXT_WEEK.find(text)?.let { day(it.range, today.plusDays(7)) }
        if (date == null) {
            val m = WEEKDAY_FULL.find(text) ?: WEEKDAY_SHORT.find(text)
            if (m != null) {
                val wanted = weekday(m.groupValues[2])
                var ahead = (wanted.value - today.dayOfWeek.value + 7) % 7
                val prefix = m.groupValues[1].lowercase(Locale.ROOT)
                if (ahead == 0 && prefix != "next") sameWeekday = true else if (ahead == 0) ahead = 7
                day(m.range, today.plusDays(ahead.toLong()))
            }
        }
        if (date == null) {
            val dm = DATE_DM.find(text)
            val md = if (dm == null) DATE_MD.find(text) else null
            val (dayText, monthText, range) = when {
                dm != null -> Triple(dm.groupValues[1], dm.groupValues[2], dm.range)
                md != null -> Triple(md.groupValues[2], md.groupValues[1], md.range)
                else -> Triple("", "", IntRange.EMPTY)
            }
            val dayOfMonth = dayText.toIntOrNull()
            val month = month(monthText)
            if (dayOfMonth != null && month != null) {
                val d = runCatching { LocalDate.of(today.year, month, dayOfMonth) }.getOrNull()
                if (d != null) {
                    day(range, if (d.isBefore(today)) d.plusYears(1) else d)
                    explicitToday = d == today
                }
            }
        }

        // The clock: "at 9", "9:19", "5pm", "9 o'clock". A bare number is not a time.
        var hour: Int? = null
        var minute = 0
        var meridiem: String? = null
        val clockRange: IntRange?
        val oc = OCLOCK.find(text)
        val clock = CLOCK.findAll(text).firstOrNull { m ->
            val at = m.groupValues[1].isNotEmpty()
            val hasMinutes = m.groupValues[3].isNotEmpty()
            val hasMeridiem = m.groupValues[4].isNotEmpty()
            val h = m.groupValues[2].toInt()
            val min = m.groupValues[3].toIntOrNull() ?: 0
            (at || hasMinutes || hasMeridiem) && min in 0..59 && (if (hasMeridiem) h in 1..12 else h in 0..23)
        }
        when {
            clock != null -> {
                hour = clock.groupValues[2].toInt()
                minute = clock.groupValues[3].toIntOrNull() ?: 0
                meridiem = clock.groupValues[4].lowercase(Locale.ROOT).firstOrNull()?.let { if (it == 'a') "am" else "pm" }
                clockRange = clock.range
            }
            oc != null && oc.groupValues[1].toInt() in 0..23 -> {
                hour = oc.groupValues[1].toInt()
                clockRange = oc.range
            }
            else -> {
                val inPart = HOUR_IN_PART.find(text)?.takeIf { it.groupValues[1].toInt() in 1..12 }
                if (inPart != null) {
                    hour = inPart.groupValues[1].toInt()
                    clockRange = inPart.groups[1]!!.range
                } else {
                    clockRange = null
                }
            }
        }
        if (clockRange != null) ranges += clockRange

        val part = DAYPART.find(text)?.takeIf { p -> clockRange == null || p.range.first !in clockRange }
        if (part != null) ranges += part.range
        val partName = part?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: if (tonight) "night" else null

        if (hour == null) {
            val fixed = when (partName) {
                "morning" -> 9 to 0
                "afternoon" -> 15 to 0
                "evening" -> 18 to 0
                "night" -> 20 to 0
                "noon", "midday" -> 12 to 0
                "midnight" -> 0 to 0
                else -> defaultHour
            }
            if (fixed != null) { hour = fixed.first; minute = fixed.second; meridiem = "24" }
            else if (date != null && !explicitToday) { hour = 9; meridiem = "24" }
            else return null // "today" alone, or nothing
        }
        if (date == null && clockRange == null && part == null) return null

        val hours = hoursFor(hour!!, meridiem, partName)
        val ambiguous = hours.size > 1
        // "tonight at 1" means the small hours after tonight, not the hour that has already gone.
        val afterMidnight = partName == "night" && hours.size == 1 && hours.first() in 0..4
        val target = if (afterMidnight && explicitToday) date?.plusDays(1) else date
        val nowLocal = nowZ.toLocalDateTime()
        fun at(d: LocalDate, h: Int): ZonedDateTime = LocalDateTime.of(d, java.time.LocalTime.of(h % 24, minute)).atZone(zone)
        val epoch: Long
        var passed = false
        when {
            target == null -> {
                // No day: the next time the clock reaches it, today or tomorrow.
                val options = (listOf(today, today.plusDays(1))).flatMap { d -> hours.map { at(d, it) } }
                epoch = options.first { it.toLocalDateTime().isAfter(nowLocal) }.toInstant().toEpochMilli()
            }
            explicitToday || sameWeekday -> {
                val options = hours.map { at(target, it) }
                val next = options.firstOrNull { it.toLocalDateTime().isAfter(nowLocal) }
                when {
                    next != null -> epoch = next.toInstant().toEpochMilli()
                    sameWeekday -> epoch = at(target.plusDays(7), hours.first()).toInstant().toEpochMilli()
                    else -> { epoch = options.last().toInstant().toEpochMilli(); passed = true }
                }
            }
            else -> {
                // A later day: one reading. 6 to 11 is the morning, 1 to 5 the afternoon.
                val h = if (ambiguous) (if (hour in 6..11) hour else hour + 12) else hours.first()
                epoch = at(target, h).toInstant().toEpochMilli()
            }
        }
        return Found(epoch, ranges.sortedBy { it.first }, passed, hasClock = clockRange != null || part != null || defaultHour != null)
    }

    /** [text] without the words in [ranges], and without the "at", "on" or "in the" they leave behind. */
    fun without(text: String, ranges: List<IntRange>): String {
        var out = text
        ranges.sortedByDescending { it.first }.forEach { r -> out = out.removeRange(r.first, r.last + 1) }
        out = out.replace(Regex("\\s{2,}"), " ").trim()
        var previous: String
        do {
            previous = out
            out = out.replace(EDGE_WORDS, "").replace(Regex("^[\\s,;:.\\-]+|[\\s,;:.\\-]+$"), "").trim()
        } while (out != previous)
        return out
    }

    private val EDGE_WORDS = Regex("""(?:^|\s)(?:at|on|by|for|in the|in|the|around|this|next|coming|and|@)$""", IC)

    private fun hoursFor(h: Int, meridiem: String?, part: String?): List<Int> = when {
        meridiem == "24" -> listOf(h)
        meridiem == "am" -> listOf(h % 12)
        meridiem == "pm" -> listOf(h % 12 + 12)
        h == 0 || h >= 13 -> listOf(h)
        // At night 12 is midnight and 1 to 4 are after midnight; 5 to 11 are the evening.
        part == "night" -> listOf(if (h == 12) 0 else if (h in 1..4) h else h % 12 + 12)
        part == "morning" -> listOf(h % 12)
        part == "afternoon" || part == "evening" || part == "night" -> listOf(h % 12 + 12)
        h == 12 -> listOf(12)
        else -> listOf(h, h + 12)
    }

    private fun weekday(name: String): DayOfWeek = when (name.lowercase(Locale.ROOT).take(3)) {
        "mon" -> DayOfWeek.MONDAY
        "tue" -> DayOfWeek.TUESDAY
        "wed" -> DayOfWeek.WEDNESDAY
        "thu" -> DayOfWeek.THURSDAY
        "fri" -> DayOfWeek.FRIDAY
        "sat" -> DayOfWeek.SATURDAY
        else -> DayOfWeek.SUNDAY
    }

    private fun month(name: String): Int? =
        listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
            .indexOf(name.lowercase(Locale.ROOT).take(3)).takeIf { it >= 0 }?.plus(1)
}
