package com.hermes.agent.data.llm

import com.hermes.agent.domain.tool.ToolDescriptor
import com.hermes.agent.domain.tool.ToolParameter
import com.hermes.agent.domain.tool.ToolParameterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalArgumentNoteTest {

    private val alarm = ToolDescriptor(
        name = "alarm",
        description = "Set alarms and timers.",
        parameters = listOf(
            ToolParameter("action", ToolParameterType.STRING, "Alarm action.", required = true,
                enumValues = listOf("set_alarm", "set_timer", "dismiss_alarm", "show_alarms")),
            ToolParameter("hour", ToolParameterType.INTEGER, "Hour 0-23."),
            ToolParameter("minute", ToolParameterType.INTEGER, "Minute 0-59."),
        ),
        requiredByAction = mapOf("set_alarm" to listOf("hour"), "set_timer" to listOf("duration_seconds|minutes")),
    )

    @Test fun `every argument is named with its allowed values`() {
        val note = localArgumentNote(alarm)
        assertTrue(note, note.contains("action (required; one of set_alarm|set_timer|dismiss_alarm|show_alarms)"))
        assertTrue(note, note.contains("hour, minute"))
    }

    @Test fun `per-action needs are spelled out`() {
        val note = localArgumentNote(alarm)
        assertTrue(note, note.contains("action=set_alarm needs hour"))
        assertTrue(note, note.contains("action=set_timer needs duration_seconds or minutes"))
    }

    @Test fun `a tool without arguments adds nothing`() {
        assertEquals("", localArgumentNote(ToolDescriptor("time", "What time is it.", emptyList())))
    }

    @Test fun `a long persona no longer pushes the tool list out of the local prompt`() {
        val persona = "You are the Jeeves Device Control Agent. " + "Guideline text. ".repeat(140) +
            com.hermes.agent.data.agent.ToolCallPrompt.INSTRUCTION
        val tools = (1..8).map { i ->
            ToolDescriptor("tool_$i", "Does thing number $i.", listOf(
                ToolParameter("action", ToolParameterType.STRING, "a", required = true, enumValues = listOf("one", "two", "three")),
                ToolParameter("value", ToolParameterType.INTEGER, "v"),
            ))
        }
        val messages = listOf(
            com.hermes.agent.domain.llm.LlmMessage("system", persona),
            com.hermes.agent.domain.llm.LlmMessage("user", "do thing 3"),
        ).withLocalToolInstructions(tools)
        val system = messages.first().content
        assertTrue("fits the cut: ${system.length}", system.length <= LOCAL_SYSTEM_MAX_CHARS)
        assertTrue("cloud section dropped", !system.contains("# Tool calling"))
        assertTrue("how-to kept", system.contains("To call a tool, reply with exactly"))
        (1..8).forEach { assertTrue("tool_$it listed", system.contains("- tool_$it:")) }
        assertTrue("persona head kept", system.startsWith("You are the Jeeves Device Control Agent."))
        // buildLocalPrompt keeps the block whole now.
        val prompt = buildLocalPrompt(messages)
        assertTrue(prompt.system.contains("- tool_8:") && prompt.system.contains("To call a tool"))
    }

    @Test fun `long value lists are capped`() {
        val big = ToolDescriptor("x", "d", listOf(
            ToolParameter("mode", ToolParameterType.STRING, "m", enumValues = (1..30).map { "v$it" }),
        ))
        val note = localArgumentNote(big)
        assertTrue(note.contains("v12") && !note.contains("v13"))
    }
}
