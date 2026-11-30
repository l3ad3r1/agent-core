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

    @Test fun `the tool caller prompt carries only the user's words`() {
        val prompt = buildToolCallerPrompt(listOf(LlmMessage("user", watch + "wake me up at 6:45")), emptyList())
        assertEquals("wake me up at 6:45", prompt.conversation)
    }
}
