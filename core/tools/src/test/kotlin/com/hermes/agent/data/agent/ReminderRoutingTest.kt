package com.hermes.agent.data.agent

import com.hermes.agent.data.tools.ToolTime
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** "Now" is Thursday 24 Dec 2026, 09:30, in Kolkata. */
class ReminderRoutingTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()
    private val router = DeterministicPhoneCommandRouter().apply {
        zone = this@ReminderRoutingTest.zone
        clock = { ms(2026, 12, 24, 9, 30) }
    }

    private fun arg(c: DeterministicPhoneCommand, k: String) = (c.call.arguments[k] as? JsonPrimitive)?.content

    private fun todo(text: String, title: String, due: Long?) {
        val c = router.match(text) ?: error("not routed: $text")
        assertEquals(text, "todo", c.call.name)
        assertEquals(text, "create", arg(c, "action"))
        assertEquals(text, title, arg(c, "title"))
        assertEquals(text, due?.toString(), arg(c, "due_date_ms"))
    }

    @Test fun `the phrasings people use all reach the to-do tool with the time`() {
        todo("Remind me to call the plumber tomorrow at 9", "Call the plumber", ms(2026, 12, 25, 9, 0))
        todo("remind me to test the alert today at 11:45", "Test the alert", ms(2026, 12, 24, 11, 45))
        todo("Remind me at 5pm to pick up the parcel", "Pick up the parcel", ms(2026, 12, 24, 17, 0))
        todo("remind me in 20 minutes to check the oven", "Check the oven", ms(2026, 12, 24, 9, 50))
        todo("Remind me to stretch in half an hour", "Stretch", ms(2026, 12, 24, 10, 0))
        todo("hey jeeves, could you remind me about the dentist on friday at 4pm please", "The dentist", ms(2026, 12, 25, 16, 0))
        todo("Set a reminder to submit the report tomorrow morning", "Submit the report", ms(2026, 12, 25, 9, 0))
        todo("Set a reminder for 6pm to water the plants", "Water the plants", ms(2026, 12, 24, 18, 0))
        todo("Add a to-do to renew the passport on 5 january", "Renew the passport", ms(2027, 1, 5, 9, 0))
        todo("add a todo called buy milk tonight", "Buy milk", ms(2026, 12, 24, 20, 0))
        todo("Don't let me forget to call mum tomorrow evening", "Call mum", ms(2026, 12, 25, 18, 0))
        todo("remind me to take my tablet at 9pm", "Take my tablet", ms(2026, 12, 24, 21, 0))
    }

    @Test fun `a request with no time still makes the to-do, and the reply says there is no alert`() {
        todo("Remind me to call the plumber", "Call the plumber", null)
        val c = router.match("Remind me to call the plumber")!!
        val reply = c.reply!!(true, "Created task #1: \"Call the plumber\" [MEDIUM]\nNo due time was saved, so nothing will alert the user.")
        assertTrue(reply, "no time" !in reply.lowercase() && "didn't give a time" in reply && "nothing will alert you" in reply)
        // A to-do that was never a reminder request is just added.
        val plain = router.match("Add a to-do buy milk")!!
        assertEquals("Added \u201cBuy milk\u201d to your to-dos.", plain.reply!!(true, "Created task #2: \"Buy milk\""))
    }

    @Test fun `a time of day today that has gone by is not set`() {
        val c = router.match("Remind me to call the bank today at 9:19am") ?: error("not routed")
        assertNotNull(c.refusal)
        assertTrue(c.refusal!!, "already passed" in c.refusal!! && "09:19" in c.refusal!! && "Call the bank" in c.refusal!!)
        assertNotNull(router.match("remind me to leave today at 8am")?.refusal)
    }

    @Test fun `the reply names the time and any reason there is no alert`() {
        val c = router.match("Remind me to call the plumber tomorrow at 9")!!
        val due = ToolTime.words(ms(2026, 12, 25, 9, 0), zone)
        assertEquals(
            "Done. I'll notify you on $due: \u201cCall the plumber\u201d.",
            c.reply!!(true, "Created task #1: \"Call the plumber\"\nA notification will appear $due."),
        )
        val blocked = c.reply!!(true, "Created task #1: \"Call the plumber\"\nNo notification will appear for it: notifications are switched off for this app in Android settings. Tell the user this; do not say a reminder is set.")
        assertTrue(blocked, "notifications are switched off" in blocked && "Saved" in blocked)
        assertTrue(c.reply!!(false, "boom").startsWith("I couldn't save"))
    }

    @Test fun `what is not a plain reminder request goes to the model`() {
        listOf(
            "Remind me every monday to take out the bins",
            "What reminders do I have tomorrow?",
            "Can you remind me what the plumber said?",
            "Remind me to call mom. Also what's the weather",
            "Remind me",
            "Set a reminder for 5pm",
            "I need a reminder app",
            "Tell me about the to-do tool",
            "Create a meeting tomorrow at 3pm",
        ).forEach { assertNull(it, router.match(it)) }
    }
}
