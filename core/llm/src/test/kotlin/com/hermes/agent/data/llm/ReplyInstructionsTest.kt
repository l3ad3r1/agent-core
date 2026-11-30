package com.hermes.agent.data.llm

import com.hermes.agent.domain.llm.LlmMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyInstructionsTest {

    private val watch = "[From the watch: reply in 1 to 3 short sentences, in the user's language, no tables, lists or code]\n"

    @Test fun `the watch's instruction line is not part of the request`() {
        assertEquals("torch off now", withoutReplyInstructions(watch + "torch off now"))
    }

    @Test fun `text without a leading bracket line is unchanged`() {
        assertEquals("turn on the flashlight", withoutReplyInstructions("turn on the flashlight"))
        assertEquals("[note] inline brackets stay", withoutReplyInstructions("[note] inline brackets stay"))
    }

    @Test fun `a bracket line with nothing after it is kept`() {
        assertEquals("[just this]\n", withoutReplyInstructions("[just this]\n"))
    }

    @Test fun `the talk-mode voice context tag on the same line is dropped`() {
        val spoken = "[VOICE CONTEXT: { interrupted_at: \"2026-11-30T17:27:49Z\", mode: \"talk\" }] turn off torch now"
        assertEquals("turn off torch now", withoutReplyInstructions(spoken))
    }

    @Test fun `acknowledgements are not requests`() {
        listOf("done", "Done.", "ok thanks", "got it", "cool", "thank you so much", "yes").forEach {
            org.junit.Assert.assertTrue(it, isAcknowledgement(it))
        }
        listOf("done with the report, remind me at 5", "turn on the flashlight", "good morning jeeves", "").forEach {
            org.junit.Assert.assertFalse(it, isAcknowledgement(it))
        }
    }

    @Test fun `the tool caller prompt carries only the user's words`() {
        val prompt = buildToolCallerPrompt(listOf(LlmMessage("user", watch + "wake me up at 6:45")), emptyList())
        assertEquals("wake me up at 6:45", prompt.conversation)
    }
}
