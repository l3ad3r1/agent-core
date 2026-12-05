package com.hermes.agent.data.security

import com.hermes.agent.domain.mcp.McpRepository
import com.hermes.agent.domain.mcp.McpServerConfig
import com.hermes.agent.domain.model.Connector
import com.hermes.agent.domain.model.ConnectorType
import com.hermes.agent.domain.repository.ConnectorRepository
import com.hermes.agent.domain.settings.SettingsRepository
import com.hermes.agent.domain.settings.UserSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class OutputRedactorStoredSecretsTest {

    private val settings = mockk<SettingsRepository> { coEvery { current() } returns UserSettings() }

    private val connectors = mockk<ConnectorRepository> {
        every { observe() } returns flowOf(
            listOf(
                Connector("1", "wa", ConnectorType.WHATSAPP, mapOf("accessToken" to "EAAGwhatsapp123", "recipient" to "919999999999"), isEnabled = false),
                Connector("2", "hook", ConnectorType.WEBHOOK, mapOf("url" to "https://example.test/h/abc123", "secret" to "signing-secret-9")),
                Connector("3", "sig", ConnectorType.SIGNAL, mapOf("url" to "https://signal.example.test")),
            ),
        )
    }

    private val mcp = mockk<McpRepository> {
        coEvery { getAllServers() } returns listOf(
            McpServerConfig(
                id = "s", name = "n", url = "https://mcp.example.test",
                headers = mapOf("Authorization" to "Token mcp-secret-value", "Accept" to "application/json"),
            ),
        )
    }

    private suspend fun redact(text: String) = OutputRedactor(settings, connectors, mcp).redact(text)

    @Test
    fun `connector tokens and webhook addresses are hidden, disabled ones too`() = runTest {
        assertEquals(
            "a [redacted:connector-secret] b [redacted:connector-secret] c [redacted:connector-secret]",
            redact("a EAAGwhatsapp123 b https://example.test/h/abc123 c signing-secret-9"),
        )
    }

    @Test
    fun `MCP credentials are hidden with or without their scheme word`() = runTest {
        assertEquals("[redacted:mcp-secret]", redact("Token mcp-secret-value"))
        assertEquals("key=[redacted:mcp-secret]", redact("key=mcp-secret-value"))
    }

    @Test
    fun `ordinary values stay readable`() = runTest {
        val text = "919999999999 application/json https://signal.example.test"
        assertEquals(text, redact(text))
    }
}
