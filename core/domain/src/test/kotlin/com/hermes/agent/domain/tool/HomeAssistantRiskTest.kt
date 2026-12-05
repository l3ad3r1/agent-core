package com.hermes.agent.domain.tool

import com.hermes.agent.domain.llm.ToolCall
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeAssistantRiskTest {

    private fun risky(
        domain: String,
        entityId: String? = null,
        data: String? = null,
        service: String = "turn_on",
    ): Boolean {
        val args = buildMap {
            put("action", JsonPrimitive("call_service"))
            put("domain", JsonPrimitive(domain))
            put("service", JsonPrimitive(service))
            entityId?.let { put("entity_id", JsonPrimitive(it)) }
            data?.let { put("data", JsonPrimitive(it)) }
        }
        return ToolConfirmationService.isHighRiskHomeAssistantCall(ToolCall("c", "home_assistant", args))
    }

    @Test
    fun `scripts scenes and automations keep asking`() {
        assertTrue(risky("script", "script.leaving_home"))
        assertTrue(risky("scene", "scene.night"))
        assertTrue(risky("automation", "automation.unlock"))
    }

    @Test
    fun `generic homeassistant calls are only as safe as their one entity`() {
        assertTrue(risky("homeassistant"))
        assertTrue(risky("homeassistant", "lock.front_door"))
        assertTrue(risky("homeassistant", "script.leaving_home"))
        assertTrue(risky("homeassistant", "group.doors"))
        assertTrue(risky("homeassistant", "light.desk", data = """{"area_id":"hall"}"""))
        assertFalse(risky("homeassistant", "light.desk"))
    }

    @Test
    fun `restart and stop ask even when an entity is named`() {
        assertTrue(risky("homeassistant", "light.desk", service = "restart"))
        assertTrue(risky("homeassistant", "light.desk", service = " STOP "))
        assertFalse(risky("homeassistant", "light.desk", service = " Toggle "))
    }

    @Test
    fun `ordinary lights stay auto-approvable`() {
        assertFalse(risky("light", "light.desk", data = """{"brightness":200}"""))
        assertFalse(risky("switch", "switch.fan"))
    }
}
