package com.hermes.agent.data.llm

import com.hermes.agent.domain.tool.ToolDescriptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneralQuestionTest {

    @Test fun `plain knowledge questions are general`() {
        listOf("What is the capital of India?", "why is the sky blue", "how do plants grow", "explain gravity",
            "tell me about the Mughal empire", "who wrote Hamlet?").forEach { assertTrue(it, isGeneralQuestion(it)) }
    }

    @Test fun `commands, personal and current questions keep their tools`() {
        listOf("turn on the torch", "set an alarm for 6", "yes", "do it", "what's on my calendar",
            "what did I tell you about the trip", "what is the weather in Hyderabad", "who won the match yesterday",
            "what time is it", "what is the latest news", "can you call mom", "is the front door locked").forEach { assertFalse(it, isGeneralQuestion(it)) }
    }
    @Test fun `short questions may go without tools when meaning ranking is not available`() {
        assertTrue(isShortQuestion("what is 17 times 3"))
        assertTrue(isShortQuestion("what is the capital of India?"))
        assertFalse(isShortQuestion("explain in detail how the different layers of the transformer architecture work together when it generates one token"))
        // and a question that is not general in the first place never reaches this check
        assertFalse(isGeneralQuestion("what's on my calendar"))
    }
    private fun tool(name: String, description: String) = ToolDescriptor(name, description, emptyList())
    private val tools = listOf(
        tool("alarm", "Set, list and cancel alarms and timers."),
        tool("home_assistant", "Control lights, switches, locks and sensors in the home, and read their state."),
        tool("weather", "Get the weather forecast for a place."),
        tool("get_current_datetime", "Get the current date and time."),
        tool("calendar", "Read and add calendar events."),
    )

    @Test fun `questions that need a tool keep the tool list without meaning ranking`() {
        listOf("what lights are on in the home", "which alarms are set", "what is the state of the front door locks",
            "what is the weather forecast", "what calendar events are there", "how many alarms and timers are set",
        ).forEach { assertFalse(it, dropsToolsUnranked(it, tools)) }
    }

    @Test fun `plain knowledge questions drop the tool list without meaning ranking`() {
        listOf("what is 17 times 3", "what is the capital of France", "why is the sky blue", "explain gravity")
            .forEach { assertTrue(it, dropsToolsUnranked(it, tools)) }
    }
}
