package com.hermes.agent.service

import com.hermes.agent.data.tools.WebhookTool
import com.hermes.agent.domain.agent.ExecutionOrigin
import com.hermes.agent.domain.agent.Orchestrator
import com.hermes.agent.domain.agent.OrchestratorEvent
import com.hermes.agent.domain.model.KanbanStatus
import com.hermes.agent.domain.model.KanbanTicket
import com.hermes.agent.domain.repository.KanbanRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import timber.log.Timber
import com.hermes.agent.util.runCatchingCancellable

@Singleton
class KanbanTaskProcessor @Inject constructor(
    private val kanbanRepository: KanbanRepository,
    private val orchestrator: Orchestrator,
    private val webhookTool: WebhookTool,
) {
    private val processMutex = Mutex()

    /**
     * Moves tickets left "In Progress" by a run the app did not finish to Blocked, so nothing runs
     * twice without a person deciding. Call it when the app starts, before processing begins.
     */
    suspend fun blockInterrupted(): Int = processMutex.withLock {
        val stuck = kanbanRepository.observe().first().filter { it.status == KanbanStatus.IN_PROGRESS }
        stuck.forEach { kanbanRepository.moveTo(it.id, KanbanStatus.BLOCKED) }
        stuck.size
    }

    suspend fun processNext(
        onStarted: (KanbanTicket) -> Unit = {},
        onCompleted: (KanbanTicket) -> Unit = {},
    ): Boolean = processMutex.withLock {
        val ticket = kanbanRepository.nextTodo() ?: return false
        onStarted(ticket)
        kanbanRepository.moveTo(ticket.id, KanbanStatus.IN_PROGRESS)

        val prompt = buildString {
            append(ticket.title)
            if (ticket.body.isNotBlank()) append("\n\n${ticket.body}")
        }
        val outcome = runCatchingCancellable {
            val events = orchestrator.run(
                conversationId = "kanban-${ticket.id}",
                userMessage = prompt,
                recentMessages = emptyList(),
                origin = ExecutionOrigin.BACKGROUND,
            ).toList()
            val reply = events.filterIsInstance<OrchestratorEvent.ReplyComplete>().firstOrNull()?.finalText
            val failed = events.filterIsInstance<OrchestratorEvent.Failed>().firstOrNull()
            when {
                reply != null -> Result.success(reply)
                // The service was down or refused: nothing was done, so the ticket is not done.
                failed != null -> Result.failure(IllegalStateException(failed.message))
                else -> Result.success(
                    events.filterIsInstance<OrchestratorEvent.ReplyToken>()
                        .joinToString("") { it.text }
                        .ifBlank { "Completed (no reply)." },
                )
            }
        }.getOrElse { Result.failure(it) }

        val result = outcome.getOrElse { error ->
            Timber.e(error, "Orchestrator failed for ticket ${ticket.id}")
            // Blocked, not Done: it needs a person to look at it, and no "completed" message goes out.
            kanbanRepository.moveTo(ticket.id, KanbanStatus.BLOCKED)
            return true
        }

        kanbanRepository.complete(ticket.id, result)
        onCompleted(ticket)
        runCatchingCancellable {
            val args: Map<String, JsonElement> = mapOf(
                "message" to JsonPrimitive("Completed ticket ${ticket.id}: ${ticket.title}"),
            )
            webhookTool.execute(args)
        }.onFailure { Timber.w(it, "notify after ticket completion failed") }
        true
    }
}
