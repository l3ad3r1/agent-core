package com.hermes.agent.data.llm

import com.hermes.agent.domain.llm.ToolCall
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SearchGroundingTest {

    private fun call(tool: String, vararg args: Pair<String, String>) =
        listOf(ToolCall("1", tool, args.associate { (k, v) -> k to JsonPrimitive(v) }))

    @Test fun `an invented search is refused`() {
        // S24U, 2026-12-01: "skip this song" -> play_search "song by artist".
        assertNotNull(ungroundedSearchArgument(call("media_control", "action" to "play_search", "query" to "song by artist"), "skip this song"))
    }

    @Test fun `a search made of the user's words passes`() {
        assertNull(ungroundedSearchArgument(call("media_control", "action" to "play_search", "query" to "jazz"), "play some jazz"))
        assertNull(ungroundedSearchArgument(call("navigation", "action" to "navigate", "query" to "airport"), "navigate to the airport"))
        assertNull(ungroundedSearchArgument(call("web_search", "query" to "weather Hyderabad"), "what's the weather in Hyderabad"))
    }

    @Test fun `padding words do not count against it`() {
        assertNull(ungroundedSearchArgument(call("media_control", "action" to "play_search", "query" to "jazz music playlist"), "play jazz"))
    }

    @Test fun `only search-style arguments are checked`() {
        assertNull(ungroundedSearchArgument(call("notes", "action" to "create", "content" to "remember the dentist"), "make a note"))
    }

    @Test fun `an id or link the request does not contain is refused`() {
        // S24U, 2026-12-01: "thanks, that was helpful" -> bookmarks(update, id="https://www.example.com/user/data").
        assertNotNull(ungroundedSearchArgument(call("bookmarks", "action" to "update", "id" to "https://www.example.com/user/data"), "thanks, that was helpful"))
        assertNull(ungroundedSearchArgument(call("todo", "action" to "complete", "id" to "12"), "mark task 12 as done"))
    }

    @Test fun `thank-you messages are acknowledgements`() {
        listOf("thanks, that was helpful", "thank you so much for the help", "that was really useful").forEach {
            org.junit.Assert.assertTrue(it, isAcknowledgement(it))
        }
        org.junit.Assert.assertFalse(isAcknowledgement("thanks, now set an alarm for 7"))
    }
}
