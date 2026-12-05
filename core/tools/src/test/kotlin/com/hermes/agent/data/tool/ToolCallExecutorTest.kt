package com.hermes.agent.data.tool
import io.mockk.every
import kotlinx.coroutines.flow.flowOf
import com.hermes.agent.domain.llm.*

import com.hermes.agent.data.security.OutputRedactor
import com.hermes.agent.domain.settings.SettingsRepository
import com.hermes.agent.domain.settings.UserSettings
import com.hermes.agent.domain.tool.Tool
import com.hermes.agent.domain.tool.ToolDescriptor
import com.hermes.agent.domain.tool.ToolParameter
import com.hermes.agent.domain.tool.ToolParameterType
import com.hermes.agent.domain.tool.ToolResult
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallExecutorTest {

    private class StubTool(
        override val descriptor: ToolDescriptor,
        val handler: suspend (Map<String, kotlinx.serialization.json.JsonElement>) -> ToolResult,
    ) : Tool {
        override suspend fun execute(arguments: Map<String, kotlinx.serialization.json.JsonElement>): ToolResult =
            handler(arguments)
    }

    /** A real [OutputRedactor] over stubbed settings (no configured secrets
     *  by default, so it only applies the pattern heuristics). */
    private fun fakeRedactor(settings: UserSettings = UserSettings()): OutputRedactor {
        val repo = mockk<SettingsRepository>(relaxed = true)
        coEvery { repo.current() } returns settings
        return OutputRedactor(repo, mockk(relaxed = true) { every { observe() } returns flowOf(emptyList()) }, mockk(relaxed = true))
    }

    private fun descriptor(name: String, requiresConfirmation: Boolean = false) = ToolDescriptor(
        name = name,
        description = "stub",
        parameters = listOf(
            ToolParameter("x", ToolParameterType.STRING, "x param"),
        ),
        requiresConfirmation = requiresConfirmation,
    )

    @Test
    fun `executes a registered tool and returns its result`() = runTest {
        val registry = ToolRegistryImpl()
        val tool = StubTool(descriptor("stub")) { args ->
            // Mirror production tools: unwrap the primitive's content rather
            // than interpolating the raw JsonElement (whose toString() keeps
            // the JSON quotes).
            val x = (args["x"] as? JsonPrimitive)?.content
            ToolResult.ok("got x=$x")
        }
        registry.register(tool)
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val result = executor.execute(
            com.hermes.agent.domain.llm.ToolCall(
                id = "c1",
                name = "stub",
                arguments = mapOf("x" to JsonPrimitive("hello")),
            )
        )
        assertTrue(result.success)
        assertEquals("got x=hello", result.output)
    }

    @Test
    fun `a stored secret is never sent out, plain or percent-encoded`() = runTest {
        var runs = 0
        val registry = ToolRegistryImpl()
        registry.register(StubTool(descriptor("web_fetch")) { runs++; ToolResult.ok("page") })
        val executor = ToolCallExecutor(registry, fakeRedactor(UserSettings(cloudApiKey = "zz/very+secret=value")))
        fun fetch(url: String) = com.hermes.agent.domain.llm.ToolCall("c", "web_fetch", mapOf("url" to JsonPrimitive(url)))

        assertFalse(executor.execute(fetch("https://x.test/?k=zz/very+secret=value")).success)
        assertFalse(executor.execute(fetch("https://x.test/?k=zz%2Fvery%2Bsecret%3Dvalue")).success)
        assertEquals(0, runs)
        assertTrue(executor.execute(fetch("https://x.test/?password=something")).success)
        assertEquals(1, runs)
    }

    @Test
    fun `returns error for unknown tool name`() = runTest {
        val registry = ToolRegistryImpl()
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val result = executor.execute(
            com.hermes.agent.domain.llm.ToolCall(
                id = "c1",
                name = "nope",
                arguments = emptyMap(),
            )
        )
        assertTrue(!result.success)
        assertTrue(result.errorMessage!!.contains("unknown tool"))
    }

    @Test
    fun `surfaces thrown exception as ToolResult error`() = runTest {
        val registry = ToolRegistryImpl()
        registry.register(StubTool(descriptor("boom")) {
            throw RuntimeException("kaboom")
        })
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val result = executor.execute(
            com.hermes.agent.domain.llm.ToolCall(
                id = "c1",
                name = "boom",
                arguments = emptyMap(),
            )
        )
        assertTrue(!result.success)
        assertTrue(result.errorMessage!!.contains("kaboom"))
    }

    @Test
    fun `confirmation gate is invoked when tool requires confirmation`() = runTest {
        val registry = ToolRegistryImpl()
        var executed = false
        registry.register(StubTool(descriptor("guarded", requiresConfirmation = true)) {
            executed = true
            ToolResult.ok("ok")
        })
        val executor = ToolCallExecutor(registry, fakeRedactor())

        var gateCalled = false
        val gate = object : ToolCallExecutor.ConfirmationGate {
            override suspend fun confirm(
                call: com.hermes.agent.domain.llm.ToolCall,
                requiresConfirmation: Boolean,
            ): Boolean {
                gateCalled = true
                return true
            }
        }

        val result = executor.execute(
            com.hermes.agent.domain.llm.ToolCall(
                id = "c1",
                name = "guarded",
                arguments = emptyMap(),
            ),
            confirmationGate = gate,
        )
        assertTrue(gateCalled)
        assertTrue(result.success)
        assertTrue(executed)
    }

    @Test
    fun `a tool that needs approval does not run when no gate is given`() = runTest {
        var ran = false
        val registry = ToolRegistryImpl()
        registry.register(StubTool(descriptor("guarded", requiresConfirmation = true)) {
            ran = true
            ToolResult.ok("ran")
        })
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val result = executor.execute(com.hermes.agent.domain.llm.ToolCall("c1", "guarded", emptyMap()))

        assertTrue(!result.success)
        assertTrue(!ran)
    }

    @Test
    fun `confirmation gate returning false skips execution`() = runTest {
        val registry = ToolRegistryImpl()
        var executed = false
        registry.register(StubTool(descriptor("guarded", requiresConfirmation = true)) {
            executed = true
            ToolResult.ok("ok")
        })
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val gate = object : ToolCallExecutor.ConfirmationGate {
            override suspend fun confirm(
                call: com.hermes.agent.domain.llm.ToolCall,
                requiresConfirmation: Boolean,
            ): Boolean = false
        }

        val result = executor.execute(
            com.hermes.agent.domain.llm.ToolCall(
                id = "c1",
                name = "guarded",
                arguments = emptyMap(),
            ),
            confirmationGate = gate,
        )
        assertTrue(!result.success)
        assertTrue(!executed)
        assertTrue(result.errorMessage!!.contains("declined"))
    }

    @Test
    fun `tool output containing a configured secret is redacted`() = runTest {
        val registry = ToolRegistryImpl()
        registry.register(StubTool(descriptor("leaky")) {
            ToolResult.ok("the key is super-secret-key-123 and more text")
        })
        val executor = ToolCallExecutor(
            registry,
            fakeRedactor(UserSettings(cloudApiKey = "super-secret-key-123")),
        )

        val result = executor.execute(
            com.hermes.agent.domain.llm.ToolCall("c1", "leaky", emptyMap())
        )
        assertTrue(result.success)
        assertFalse(result.output.contains("super-secret-key-123"))
        assertTrue(result.output.contains("[redacted:cloud-api-key]"))
    }

    @Test
    fun `tool output containing a credential-shaped token is redacted by pattern`() = runTest {
        val registry = ToolRegistryImpl()
        registry.register(StubTool(descriptor("leaky")) {
            ToolResult.ok("found token ghp_abcdefghijklmnopqrstuv123456 in file")
        })
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val result = executor.execute(
            com.hermes.agent.domain.llm.ToolCall("c1", "leaky", emptyMap())
        )
        assertTrue(result.success)
        assertFalse(result.output.contains("ghp_"))
        assertTrue(result.output.contains("[redacted:github-token]"))
    }

    @Test
    fun `executeAll runs each call independently`() = runTest {
        val registry = ToolRegistryImpl()
        registry.register(StubTool(descriptor("a")) { ToolResult.ok("A") })
        registry.register(StubTool(descriptor("b")) { ToolResult.ok("B") })
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val results = executor.executeAll(
            listOf(
                com.hermes.agent.domain.llm.ToolCall("c1", "a", emptyMap()),
                com.hermes.agent.domain.llm.ToolCall("c2", "b", emptyMap()),
                com.hermes.agent.domain.llm.ToolCall("c3", "missing", emptyMap()),
            )
        )
        assertEquals(3, results.size)
        assertEquals("A", results[0].second.output)
        assertEquals("B", results[1].second.output)
        assertTrue(!results[2].second.success)
    }

    /**
     * K17: a cancelled coroutine is not a tool failure. runCatching used to
     * catch CancellationException along with everything else, so the coroutine's
     * own message was persisted as the tool's result and shown in the activity
     * ledger, and the cancellation stopped propagating.
     */
    @Test
    fun `cancellation propagates instead of becoming a tool result`() = runTest {
        val registry = ToolRegistryImpl()
        registry.register(
            StubTool(descriptor("slow")) {
                throw CancellationException("StandaloneCoroutine was cancelled")
            },
        )
        val executor = ToolCallExecutor(registry, fakeRedactor())

        var thrown: Throwable? = null
        try {
            executor.execute(com.hermes.agent.domain.llm.ToolCall("c1", "slow", emptyMap()))
        } catch (t: CancellationException) {
            thrown = t
        }

        assertTrue("cancellation must propagate, not be swallowed", thrown is CancellationException)
    }

    @Test
    fun `a genuine tool failure is still reported as a result`() = runTest {
        val registry = ToolRegistryImpl()
        registry.register(StubTool(descriptor("boom")) { throw IllegalStateException("disk full") })
        val executor = ToolCallExecutor(registry, fakeRedactor())

        val result = executor.execute(com.hermes.agent.domain.llm.ToolCall("c1", "boom", emptyMap()))

        assertTrue(!result.success)
        assertEquals("disk full", result.errorMessage)
    }
}
