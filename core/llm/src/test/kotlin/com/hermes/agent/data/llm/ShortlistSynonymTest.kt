package com.hermes.agent.data.llm

import com.hermes.agent.domain.tool.ToolDescriptor
import com.hermes.agent.domain.tool.ToolParameter
import com.hermes.agent.domain.tool.ToolParameterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The word shortlist with the app's own descriptions for the tools that were confused on the S24U. */
class ShortlistSynonymTest {

    private val deviceControl = ToolDescriptor(
        name = "device_control",
        description = "Control flashlight, audio volume, ringer mode, Do Not Disturb, and screen brightness.",
        parameters = listOf(
            ToolParameter("action", ToolParameterType.STRING, "Which device action to perform.", required = true,
                enumValues = listOf("flashlight", "set_volume", "set_ringer_mode", "set_dnd", "set_brightness")),
            ToolParameter("enabled", ToolParameterType.BOOLEAN, "On or off for flashlight and Do Not Disturb."),
        ),
    )
    private val homeAssistant = ToolDescriptor(
        name = "home_assistant",
        description = "Control smart home devices, inspect entity states, and list available services via Home " +
            "Assistant. Actions: 'list_entities' (filter by domain or area), 'get_state' (read state by entity_id), " +
            "'list_services' (discover available actions per domain), 'call_service' (turn on/off, adjust climate, etc.).",
        parameters = listOf(ToolParameter("action", ToolParameterType.STRING, "Home Assistant action.", required = true)),
    )
    private val tools = listOf(homeAssistant, deviceControl)

    @Test fun `torch reads as the flashlight`() {
        val scored = scoreToolsForTurn(tools, "torch on please")
        assertEquals("device_control", scored.first().first.name)
        assertTrue(toolCoverage(deviceControl, "torch on please") >= MIN_TOOL_COVERAGE)
    }

    @Test fun `turning off the torch is not a Home Assistant request`() {
        assertEquals("device_control", scoreToolsForTurn(tools, "turn off the torch").first().first.name)
    }

    @Test fun `dimming the screen points at brightness`() {
        assertEquals("device_control", scoreToolsForTurn(tools, "make the screen dimmer").first().first.name)
    }

    @Test fun `a Home Assistant light is still Home Assistant`() {
        assertEquals("home_assistant", scoreToolsForTurn(tools, "turn off the living room entity in home assistant").first().first.name)
    }
}
