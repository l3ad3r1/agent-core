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

    @Test fun `long value lists are capped`() {
        val big = ToolDescriptor("x", "d", listOf(
            ToolParameter("mode", ToolParameterType.STRING, "m", enumValues = (1..30).map { "v$it" }),
        ))
        val note = localArgumentNote(big)
        assertTrue(note.contains("v12") && !note.contains("v13"))
    }
}
