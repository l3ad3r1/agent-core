package com.hermes.agent.service

import com.hermes.agent.data.tools.WebhookTool
import com.hermes.agent.domain.model.AgentRole
import com.hermes.agent.domain.agent.ExecutionOrigin
import com.hermes.agent.domain.agent.Orchestrator
import com.hermes.agent.domain.agent.OrchestratorEvent
import com.hermes.agent.domain.llm.LlmMessage
import com.hermes.agent.domain.model.KanbanStatus
import com.hermes.agent.domain.model.KanbanTicket
import com.hermes.agent.domain.model.TicketPriority
import com.hermes.agent.domain.repository.KanbanRepository
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class KanbanTaskProcessorTest {

    private class Board : KanbanRepository {
        val tickets = MutableStateFlow<List<KanbanTicket>>(emptyList())
        override fun observe(): Flow<List<KanbanTicket>> = tickets
        override suspend fun get(id: String) = tickets.value.firstOrNull { it.id == id }
        override suspend fun nextTodo() = tickets.value.firstOrNull { it.status == KanbanStatus.TODO }
        override fun observeTodoCount(): Flow<Int> = MutableStateFlow(0)
        override suspend fun create(title: String, body: String, priority: TicketPriority, assignee: String?, tags: List<String>) =
            KanbanTicket(id = "t${tickets.value.size}", title = title, body = body, priority = priority, assignee = assignee, tags = tags, status = KanbanStatus.TODO)
                .also { tickets.value = tickets.value + it }
        override suspend fun moveTo(id: String, status: KanbanStatus) {
            tickets.value = tickets.value.map { if (it.id == id) it.copy(status = status) else it }
        }
        override suspend fun complete(id: String, result: String?) {
            tickets.value = tickets.value.map { if (it.id == id) it.copy(status = KanbanStatus.DONE, result = result) else it }
        }
        override suspend fun delete(id: String) { tickets.value = tickets.value.filterNot { it.id == id } }
        override suspend fun seedIfEmpty() = Unit
    }

    private fun orchestrator(vararg events: OrchestratorEvent) = object : Orchestrator {
        override fun run(
            conversationId: String,
            userMessage: String,
            recentMessages: List<LlmMessage>,
            origin: ExecutionOrigin,
        ): Flow<OrchestratorEvent> = flow { events.forEach { emit(it) } }
    }

    private fun status(board: Board) = board.tickets.value.single().status

    @Test
    fun `a ticket whose run failed is blocked, not done, and nobody is told it completed`() = runTest {
        val board = Board().also { it.create("send report", "", TicketPriority.MEDIUM, null, emptyList()) }
        val webhook = mockk<WebhookTool>(relaxed = true)
        val processor = KanbanTaskProcessor(board, orchestrator(OrchestratorEvent.Failed("service down")), webhook)

        assertEquals(true, processor.processNext())

        assertEquals(KanbanStatus.BLOCKED, status(board))
        coVerify(exactly = 0) { webhook.execute(any()) }
    }

    @Test
    fun `a ticket with a reply is done and announced`() = runTest {
        val board = Board().also { it.create("send report", "", TicketPriority.MEDIUM, null, emptyList()) }
        val webhook = mockk<WebhookTool>(relaxed = true)
        val processor = KanbanTaskProcessor(
            board,
            orchestrator(OrchestratorEvent.ReplyComplete("sent", AgentRole.CONVERSATIONAL, isOnDevice = true)),
            webhook,
        )

        processor.processNext()

        assertEquals(KanbanStatus.DONE, status(board))
        coVerify(exactly = 1) { webhook.execute(any()) }
    }

    @Test
    fun `tickets left in progress by a stopped app are blocked at start`() = runTest {
        val board = Board().also {
            it.create("a", "", TicketPriority.MEDIUM, null, emptyList())
            it.create("b", "", TicketPriority.MEDIUM, null, emptyList())
            it.moveTo(it.tickets.value[0].id, KanbanStatus.IN_PROGRESS)
        }
        val processor = KanbanTaskProcessor(board, orchestrator(), mockk(relaxed = true))

        assertEquals(1, processor.blockInterrupted())

        assertEquals(listOf(KanbanStatus.BLOCKED, KanbanStatus.TODO), board.tickets.value.map { it.status })
    }
}
