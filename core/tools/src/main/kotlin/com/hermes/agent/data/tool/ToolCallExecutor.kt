package com.hermes.agent.data.tool

import com.hermes.agent.domain.llm.ToolCall
import com.hermes.agent.domain.tool.DataEgress
import kotlinx.serialization.json.JsonElement
import java.net.URLDecoder
import com.hermes.agent.data.security.OutputRedactor
import com.hermes.agent.domain.tool.ToolResult
import com.hermes.agent.domain.tool.ToolRegistry
import timber.log.Timber
import kotlin.coroutines.cancellation.CancellationException
import javax.inject.Inject
import javax.inject.Singleton
import com.hermes.agent.util.runCatchingCancellable

/**
 * Executes [ToolCall]s emitted by an LLM through the [ToolRegistry].
 *
 * Kept as a separate collaborator (rather than inlined into the
 * orchestrator) so the execution path can be unit-tested in isolation
 * and so the orchestrator's main loop stays readable.
 *
 * A call that needs confirmation runs only if the gate passed to [execute] says yes; with no
 * gate it is refused.
 */
@Singleton
class ToolCallExecutor @Inject constructor(
    private val registry: ToolRegistry,
    private val redactor: OutputRedactor,
    private val resultStore: ToolResultStore = ToolResultStore(),
) {

    /**
     * Functional type of the confirmation gate. Receives the tool call
     * and the descriptor; returns true to proceed, false to skip.
     */
    fun interface ConfirmationGate {
        suspend fun confirm(call: ToolCall, requiresConfirmation: Boolean): Boolean

        companion object {
            /** Nobody to ask: a tool that needs approval does not run. */
            val DENY = ConfirmationGate { _, _ -> false }

            /** Only for a caller that has already applied the execution policy to this call. */
            val ALREADY_APPROVED = ConfirmationGate { _, _ -> true }
        }
    }

    /** Fails closed: if the stored secrets cannot be read, nothing goes out. */
    private suspend fun secretIn(arguments: Map<String, JsonElement>): String? {
        val text = DataEgress.argumentText(arguments)
        // ponytail: verbatim and percent-encoded only; base64 or split secrets pass.
        val decoded = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)
        return runCatchingCancellable { redactor.knownSecretIn(text) ?: redactor.knownSecretIn(decoded) }
            .getOrElse { "could not check" }
    }

    /**
     * Run a single tool call to completion.
     *
     * Returns a [ToolResult] — always. Errors are caught and surfaced
     * as `ToolResult.error` rather than thrown, so the orchestrator's
     * main loop can keep going.
     */
    suspend fun execute(
        call: ToolCall,
        confirmationGate: ConfirmationGate = ConfirmationGate.DENY,
    ): ToolResult {
        val tool = registry.byName(call.name)
            ?: return ToolResult.error("unknown tool: ${call.name}")

        if (tool.requiresConfirmation(call.arguments)) {
            val approved = confirmationGate.confirm(call, requiresConfirmation = true)
            if (!approved) {
                return ToolResult.error("user declined to run tool '${call.name}'")
            }
        }

        val (target, targetArguments) = DataEgress.target(call)
        if (DataEgress.sendsOut(target, targetArguments)) {
            secretIn(targetArguments)?.let { label ->
                Timber.tag("ToolExec").w("blocked '%s': arguments carry the stored %s", target, label)
                return ToolResult.error(
                    "BLOCKED: '$target' was not run because its arguments contain a stored secret " +
                        "($label). Nothing was sent. Tell the user this was blocked and why.",
                )
            }
        }

        val start = System.currentTimeMillis()
        val result = runCatchingCancellable { tool.execute(call.arguments) }
            .mapCatching { result ->
                result.copy(executionMs = result.executionMs + (System.currentTimeMillis() - start))
            }
            .getOrElse { t ->
                // Cancellation is not a tool failure. runCatching catches
                // CancellationException like anything else, which both broke
                // structured concurrency (the cancel stopped propagating) and
                // persisted the coroutine's own message — the user saw
                // "StandaloneCoroutine was cancelled" in the activity ledger as
                // if the tool had returned it.
                if (t is CancellationException) throw t
                Timber.tag("ToolExec").w(t, "tool '%s' threw", call.name)
                ToolResult.error(
                    message = t.message ?: "tool '${call.name}' threw ${t::class.simpleName}",
                    executionMs = System.currentTimeMillis() - start,
                )
            }
        // Redact secrets from anything the tool returns before it re-enters
        // the conversation (and from there the UI, history, or `notify`).
        val redacted = runCatching {
            result.copy(
                output = redactor.redact(result.output),
                errorMessage = result.errorMessage?.let { redactor.redact(it) },
            )
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            // Fail closed: unredacted output must not reach the model or the result store.
            return ToolResult.error("Tool output could not be redacted safely.")
        }
        // Too long to hand over whole: the model gets a preview and pages through the
        // rest with read_tool_result, instead of the context overflowing or the rest being lost.
        val limit = (tool as? ToolResultPreview)?.resultPreviewLimit(call.arguments)
            ?: tool.descriptor.maxResultSizeChars
        return if (limit > 0 && redacted.output.length > limit) {
            redacted.copy(output = resultStore.overflow(call.name, redacted.output, limit))
        } else {
            redacted
        }
    }

    /**
     * Run a list of tool calls in order. Failures don't abort the batch —
     * each call's [ToolResult] is reported independently.
     */
    suspend fun executeAll(
        calls: List<ToolCall>,
        confirmationGate: ConfirmationGate = ConfirmationGate.DENY,
    ): List<Pair<ToolCall, ToolResult>> = calls.map { call ->
        call to execute(call, confirmationGate)
    }
}
