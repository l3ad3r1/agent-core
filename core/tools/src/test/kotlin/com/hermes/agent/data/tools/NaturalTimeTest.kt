package com.hermes.agent.data.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** "Now" is Thursday 24 Dec 2026, 09:30, in Kolkata. */
class NaturalTimeTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()
    private val now = ms(2026, 12, 24, 9, 30)

    private fun find(text: String, at: Long = now) = NaturalTime.find(text, at, zone)
    private fun assertTime(text: String, expected: Long, at: Long = now) {
        val found = find(text, at) ?: error("no time found in: $text")
        assertEquals("$text -> ${ToolTime.words(found.epochMs, zone)}", expected, found.epochMs)
        assertFalse(text, found.passed)
    }

    @Test fun `relative times`() {
        assertTime("call mom in 20 minutes", ms(2026, 12, 24, 9, 50))
        assertTime("in an hour", ms(2026, 12, 24, 10, 30))
        assertTime("in half an hour", ms(2026, 12, 24, 10, 0))
        assertTime("in 2 hours", ms(2026, 12, 24, 11, 30))
        assertTime("in 3 days", ms(2026, 12, 27, 9, 30))
        assertTime("in a week", ms(2026, 12, 31, 9, 30))
    }

    @Test fun `today with a clock`() {
        assertTime("today at 9:19pm", ms(2026, 12, 24, 21, 19))
        assertTime("today at 11:45", ms(2026, 12, 24, 11, 45))
        assertTime("today at 5pm", ms(2026, 12, 24, 17, 0))
        assertTime("today at 14:30", ms(2026, 12, 24, 14, 30))
    }

    @Test fun `today at an ambiguous hour takes the next one that comes`() {
        assertTime("today at 9:45", ms(2026, 12, 24, 9, 45))
        assertTime("today at 9:15", ms(2026, 12, 24, 21, 15)) // 09:15 has gone by, 21:15 has not
        assertTime("today at 6", ms(2026, 12, 24, 18, 0))
    }

    @Test fun `a time of day today that has gone by is reported as passed`() {
        val found = find("today at 9:19am")!!
        assertTrue(found.passed)
        assertEquals(ms(2026, 12, 24, 9, 19), found.epochMs)
        assertTrue(find("today at 8am")!!.passed)
        assertTrue(find("today at 23:15", ms(2026, 12, 24, 23, 30))!!.passed)
    }

    @Test fun `a bare clock moves to tomorrow when it has gone by`() {
        assertTime("at 8am", ms(2026, 12, 25, 8, 0))
        assertTime("at 9:19", ms(2026, 12, 24, 21, 19))
        assertTime("at 11pm", ms(2026, 12, 24, 23, 0))
        assertTime("at 7", ms(2026, 12, 24, 19, 0))
    }

    @Test fun `tomorrow and later days`() {
        assertTime("tomorrow", ms(2026, 12, 25, 9, 0))
        assertTime("tomorrow morning", ms(2026, 12, 25, 9, 0))
        assertTime("tomorrow afternoon", ms(2026, 12, 25, 15, 0))
        assertTime("tomorrow evening", ms(2026, 12, 25, 18, 0))
        assertTime("tomorrow night", ms(2026, 12, 25, 20, 0))
        assertTime("tomorrow at 9", ms(2026, 12, 25, 9, 0))
        assertTime("tomorrow at 3", ms(2026, 12, 25, 15, 0))
        assertTime("tomorrow morning at 8", ms(2026, 12, 25, 8, 0))
        assertTime("tomorrow night at 9", ms(2026, 12, 25, 21, 0))
        assertTime("at 5:30pm tomorrow", ms(2026, 12, 25, 17, 30))
        assertTime("the day after tomorrow at noon", ms(2026, 12, 26, 12, 0))
    }

    @Test fun `twelve at night is midnight and a bare hour at night is the evening`() {
        // Now is 09:30, so the next midnight is 00:00 on the 25th.
        assertTime("take the pill at 12 at night", ms(2026, 12, 25, 0, 0))
        assertTime("call mom 9 at night", ms(2026, 12, 24, 21, 0))
        assertTime("call mom at 9 at night", ms(2026, 12, 24, 21, 0))
        assertTime("wake me 7 in the morning", ms(2026, 12, 25, 7, 0))
        assertTime("tonight at 1", ms(2026, 12, 25, 1, 0))
        assertEquals("call mom", NaturalTime.without("call mom 9 at night", find("call mom 9 at night")!!.ranges))
    }

    @Test fun `tonight and parts of the day`() {
        assertTime("tonight", ms(2026, 12, 24, 20, 0))
        assertTime("tonight at 9", ms(2026, 12, 24, 21, 0))
        assertTime("this evening", ms(2026, 12, 24, 18, 0))
        assertTime("in the morning", ms(2026, 12, 25, 9, 0))
        assertTime("at noon", ms(2026, 12, 24, 12, 0))
    }

    @Test fun `weekdays and dates`() {
        assertTime("on friday", ms(2026, 12, 25, 9, 0))
        assertTime("friday at 5pm", ms(2026, 12, 25, 17, 0))
        assertTime("next monday", ms(2026, 12, 28, 9, 0))
        assertTime("on thursday at 6pm", ms(2026, 12, 24, 18, 0)) // today is Thursday and 6pm is ahead
        assertTime("on thursday at 8am", ms(2026, 12, 31, 8, 0)) // 8am has gone by, so next week
        assertTime("next week", ms(2026, 12, 31, 9, 0))
        assertTime("on 5 january at 10am", ms(2027, 1, 5, 10, 0))
        assertTime("january 5th", ms(2027, 1, 5, 9, 0))
        assertTime("on 28 dec 6pm", ms(2026, 12, 28, 18, 0))
    }

    @Test fun `numbers that are not times are left alone`() {
        assertNull(find("buy 2 apples"))
        assertNull(find("take 3 tablets"))
        assertNull(find("call the plumber"))
        assertNull(find("do it today"))
        assertNull(find("room 12 on level 3"))
        assertNull(find("that 5 minutes ago was fun"))
    }

    @Test fun `the words of the time come out of the sentence`() {
        fun task(text: String) = NaturalTime.without(text, find(text)!!.ranges)
        assertEquals("call the plumber", task("call the plumber tomorrow at 9"))
        assertEquals("call the plumber", task("call the plumber in 20 minutes"))
        assertEquals("take medicine", task("at 9pm take medicine"))
        assertEquals("pay rent", task("pay rent on friday"))
        assertEquals("call mom", task("call mom in the morning"))
        assertEquals("buy milk", task("buy milk tomorrow morning at 8"))
    }
}
