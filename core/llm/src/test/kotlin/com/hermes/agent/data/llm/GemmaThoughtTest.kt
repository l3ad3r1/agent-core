package com.hermes.agent.data.llm

import com.hermes.agent.domain.llm.LlmMessage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GemmaThoughtTest {
    private fun answer(reply: String) = answerStart(reply).let { if (it < 0) null else reply.substring(it) }

    @Test
    fun `the reasoning block is skipped and a plain reply is untouched`() {
        assertEquals("That fact was proposed.", answer("<|channel>thought\nThe tool result is...<channel|>That fact was proposed."))
        assertEquals("ok", answer("\n<|channel>thought\n<channel|>ok"))
        assertEquals("c", answer("<|channel>thought\na<channel|><|channel>thought\nb<channel|>c"))
        assertEquals("The answer is <|channel> in the middle.", answer("The answer is <|channel> in the middle."))
        assertEquals("<tool_call>{}</tool_call>", answer("<tool_call>{}</tool_call>"))
    }

    @Test
    fun `nothing is shown while the reasoning is unfinished or may be starting`() {
        val reply = "<|channel>thought\nsecret<channel|>Hi"
        (1 until reply.indexOf("Hi")).forEach { n ->
            val start = answerStart(reply.take(n))
            assertFalse("leaked at $n", start >= 0 && reply.take(n).substring(start).isNotEmpty())
        }
    }

    @Test
    fun `the streamed reply carries only the answer, even when the reasoning quotes the instructions`() = runTest {
        val manager = mockk<LocalLlmManager>(relaxed = true)
        every { manager.generateResponse(any<String>(), any<String>()) } returns
            flowOf("<|chan", "nel>thought\n", "I see ## How to reply", " here.<chan", "nel|>Proposed ", "as #4.")
        val reply = LocalLlmProvider(manager, Json).complete(listOf(LlmMessage("user", "save it")))
        assertEquals("Proposed as #4.", reply.content)
    }

    @Test
    fun `channel markers in untrusted text are defused`() {
        val out = neutralizeControlTokens("<|channel>thought x<channel|>")
        assertFalse(out.contains("<|channel>") || out.contains("<channel|>"))
    }
}
