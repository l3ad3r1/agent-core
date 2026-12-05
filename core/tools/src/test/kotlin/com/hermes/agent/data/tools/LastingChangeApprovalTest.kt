package com.hermes.agent.data.tools

import com.hermes.agent.domain.tool.Tool
import io.mockk.mockk
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Writes that outlive the chat ask first; reads never do. */
class LastingChangeApprovalTest {

    private fun Tool.asks(action: String?): Boolean =
        requiresConfirmation(action?.let { mapOf("action" to JsonPrimitive(it)) } ?: emptyMap())

    private fun check(tool: Tool, reads: List<String>, writes: List<String>) {
        reads.forEach { assertFalse("${tool.descriptor.name} $it", tool.asks(it)) }
        writes.forEach { assertTrue("${tool.descriptor.name} $it", tool.asks(it)) }
        assertTrue("${tool.descriptor.name} without an action", tool.asks(null))
    }

    @Test
    fun memory() = check(MemoryTool(mockk()), listOf("search", "list"), listOf("add", "delete"))

    @Test
    fun skills() = check(
        SkillManagerTool(mockk(), dagger.Lazy { mockk() }, mockk(), mockk(relaxed = true)),
        listOf("list", "view"),
        listOf("create"),
    )

    @Test
    fun schedules() = check(
        SchedulerTool(mockk(), mockk(relaxed = true)),
        listOf("list"),
        listOf("create", "toggle", "delete"),
    )
}
