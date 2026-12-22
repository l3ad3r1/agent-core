package com.hermes.agent.domain.tool

import com.hermes.agent.domain.llm.ToolCall
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataEgressTest {
    private fun action(value: String) = mapOf("action" to JsonPrimitive(value))

    @Test
    fun `web tools, page loads and remote media send data out`() {
        listOf("web_fetch", "web_search").forEach { assertTrue(it, DataEgress.sendsOut(it, emptyMap())) }
        assertTrue(DataEgress.sendsOut("vision_analyze", mapOf("image_path" to JsonPrimitive("https://x.test/a.png"))))
        assertFalse(DataEgress.sendsOut("vision_analyze", mapOf("image_path" to JsonPrimitive("/sdcard/a.png"))))
        listOf("image_url", "image_uri").forEach {
            assertTrue(it, DataEgress.sendsOut("vision_analyze", mapOf(it to JsonPrimitive("https://x.test/a.png"))))
        }
        assertTrue(DataEgress.sendsOut("transcribe_audio", mapOf("audio_url" to JsonPrimitive("HTTPS://x.test/a.mp3"))))
        // Its subagents are checked one web call at a time instead.
        assertFalse(DataEgress.sendsOut("delegate", emptyMap()))
        assertTrue(DataEgress.sendsOut("browser", action("open")))
        assertFalse(DataEgress.sendsOut("browser", action("snapshot")))
        assertFalse(DataEgress.sendsOut("calculator", emptyMap()))
    }

    @Test
    fun `saving something is not a private read`() {
        assertFalse(DataEgress.readsPrivate("memory", action("add")))
        assertTrue(DataEgress.readsPrivate("memory", action("search")))
        assertTrue(DataEgress.readsPrivate("contacts_search", emptyMap()))
    }

    @Test
    fun `reading mail, the calendar, memory and the home marks private data`() {
        listOf("read_recent_mail", "agenda", "morning_brief", "home_status", "life_memory").forEach {
            assertTrue(it, DataEgress.readsPrivate(it, emptyMap()))
        }
    }

    @Test
    fun `saving a life memory proposal is not a read and a swarm task post sends out`() {
        assertTrue(DataEgress.readsPrivate("life_memory", action("recall")))
        assertFalse(DataEgress.readsPrivate("life_memory", action("propose")))
        assertTrue(DataEgress.sendsOut("swarm_control", action("post_task")))
        assertFalse(DataEgress.sendsOut("swarm_control", action("stop_run")))
        assertFalse(DataEgress.sendsOut("swarm_status", emptyMap()))
    }

    @Test
    fun `a bridged call is judged as the tool it runs`() {
        val wrapped = ToolCall(
            "1", "tool_call",
            mapOf("tool_name" to JsonPrimitive("web_fetch"), "arguments" to JsonPrimitive("""{"url":"https://x.test"}""")),
        )
        val (name, arguments) = DataEgress.target(wrapped)
        assertEquals("web_fetch", name)
        assertEquals("https://x.test", DataEgress.argumentText(arguments))
    }
}
