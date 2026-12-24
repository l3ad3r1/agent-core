package com.hermes.agent.data.llm
import com.hermes.agent.domain.llm.*
import com.hermes.agent.domain.settings.*

import com.hermes.agent.domain.tool.ToolDescriptor
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import retrofit2.HttpException
import timber.log.Timber
import com.hermes.agent.util.runCatchingCancellable

/** Ordered model-router result with automatic failover before output begins. */
internal class RoutedProviderChain(
    providers: List<LlmProvider>,
) : LlmProvider {
    private val providers = providers.distinctBy { "${it.name}|${it.model}" }
    /** Where the next turn starts (an abstaining tool caller keeps its place). */
    private val activeIndex = AtomicInteger(0)

    /** Who produced the last answer: what [name], [model] and [isOnDevice] report. */
    private val answeredIndex = AtomicInteger(0)

    init {
        require(this.providers.isNotEmpty()) { "Provider chain cannot be empty." }
    }

    // Reporting the resume position here labelled every relay answer after an abstaining
    // tool caller as on-device, which skewed usage and cost.
    private val answered: LlmProvider get() = providers[answeredIndex.get().coerceIn(providers.indices)]
    override val name: String get() = answered.name
    override val isOnDevice: Boolean get() = answered.isOnDevice
    override val model: String get() = answered.model

    override suspend fun complete(messages: List<LlmMessage>): LlmResponse =
        execute("completion") { it.complete(messages) }

    override suspend fun completeWithTools(
        messages: List<LlmMessage>,
        tools: List<ToolDescriptor>,
    ): LlmToolResponse = execute("tool completion") { provider ->
        provider.completeWithTools(messages, tools).also {
            // A completion with no text and no tool calls is a dead turn —
            // portal-proxied refusals and flaky decodes look like this. Treat
            // it as a failure so the chain tries a provider that actually
            // answers, instead of surfacing a blank reply. (empty_response_guard)
            if (it.content.isBlank() && it.toolCalls.isEmpty()) {
                throw IOException("${provider.name} returned an empty response")
            }
        }
    }

    override fun stream(messages: List<LlmMessage>): Flow<LlmStreamChunk> =
        streamExecute { it.stream(messages) }

    override fun streamWithTools(
        messages: List<LlmMessage>,
        tools: List<ToolDescriptor>,
    ): Flow<LlmStreamChunk> = streamExecute { it.streamWithTools(messages, tools) }

    override suspend fun isAvailable(): Boolean = providers.any { provider ->
        runCatchingCancellable { provider.isAvailable() }.getOrDefault(false)
    }

    private suspend fun <T> execute(
        operation: String,
        call: suspend (LlmProvider) -> T,
    ): T {
        var lastFailure: Throwable? = null
        var index = activeIndex.get()
        // Where the next request starts. A provider that failed is skipped next time, but one
        // that abstained is not: the tool caller declines turn by turn, and after one decline the
        // chain had stopped offering it anything for the rest of the conversation.
        var resumeFrom = index
        var retriedSame = false
        var overloadWaits = 0
        // The soonest moment a rate-limited provider said it will answer again, if any did.
        var soonestReset: Pair<String, Long>? = null
        fun noteReset(provider: LlmProvider, failure: Throwable) {
            val at = RateLimitReset.retryAtMillis(failure) ?: return
            if (soonestReset == null || at < soonestReset!!.second) soonestReset = provider.name to at
        }
        // When every provider has failed, a known reset time turns the last error into one that
        // says when to try again, so the chat can offer to retry then.
        fun giveUp(last: Throwable): Throwable = soonestReset?.let { (name, at) ->
            RateLimitedException(RateLimitReset.describe(name, at), at, last)
        } ?: last
        while (index < providers.size) {
            val provider = providers[index]
            // Reasoning models think for minutes before the first token; the
            // default 30 s cap would fail them over to a weaker model mid-think.
            val attemptTimeout = attemptTimeoutFor(provider)
            try {
                val result = withTimeout(attemptTimeout) { call(provider) }
                activeIndex.set(minOf(resumeFrom, index)); answeredIndex.set(index)
                if (!provider.isOnDevice) ProviderHealth.answered(provider.name)
                return result
            } catch (cancelled: CancellationException) {
                if (cancelled !is TimeoutCancellationException) throw cancelled
                lastFailure = IOException(
                    "${provider.name} timed out after ${attemptTimeout / 1_000}s", cancelled,
                )
                // One retry on the same provider, but not after a raised limit: a second 90 s
                // (or 10 min) wait on a provider that is down only delays the fallback.
                if (!retriedSame && attemptTimeout <= PROVIDER_ATTEMPT_TIMEOUT_MS) { retriedSame = true; continue }
                noteSkipped(provider, checkNotNull(lastFailure))
                if (index == providers.lastIndex) throw giveUp(checkNotNull(lastFailure))
                Timber.tag("LlmRouter").w(lastFailure, "%s timed out on %s; trying %s",
                    operation, provider.name, providers[index + 1].name)
            } catch (failure: Throwable) {
                lastFailure = failure
                noteReset(provider, failure)
                when (ApiErrorClassifier.classify(failure)) {
                    FailoverAction.SURFACE -> throw failure
                    FailoverAction.RETRY_SAME -> if (!retriedSame) {
                        retriedSame = true
                        Timber.tag("LlmRouter").w(failure, "%s hit a transient error on %s; retrying once",
                            operation, provider.name)
                        continue
                    } else {
                        val wait = overloadWaitMillis(failure, index, overloadWaits)
                        if (wait != null) {
                            overloadWaits++
                            Timber.tag("LlmRouter").w("%s: %s is overloaded; waiting %ds (%d/%d)",
                                operation, provider.name, wait / 1_000, overloadWaits, OVERLOAD_BACKOFF_MS.size)
                            delay(wait)
                            continue
                        }
                    }
                    FailoverAction.FALLBACK -> Unit
                }
                noteSkipped(provider, failure)
                if (index == providers.lastIndex) throw giveUp(failure)
                Timber.tag("LlmRouter").w(failure, "%s failed on %s; trying %s",
                    operation, provider.name, providers[index + 1].name)
            }
            if (resumeFrom == index && lastFailure?.isAbstain() != true) resumeFrom = index + 1
            retriedSame = false
            overloadWaits = 0
            index++
        }
        throw giveUp(checkNotNull(lastFailure))
    }

    /**
     * How long to wait before asking an overloaded provider again, or null to move on now.
     * Waiting only pays when the alternative is the phone's own small model (or nothing): with
     * another cloud provider next in line, falling over is faster and nearly as good.
     */
    private fun overloadWaitMillis(failure: Throwable, index: Int, waitsSoFar: Int): Long? {
        if (waitsSoFar >= OVERLOAD_BACKOFF_MS.size) return null
        if (!ApiErrorClassifier.isOverloaded(failure)) return null
        if (providers[index].isOnDevice) return null
        if (providers.drop(index + 1).any { !it.isOnDevice }) return null
        return OVERLOAD_BACKOFF_MS[waitsSoFar]
    }

    /**
     * Remembers that a cloud provider was passed over, so the chat can say who answered instead and
     * Providers in settings can flag a rejected key. The on-device models and a tool caller that
     * simply declined are not failures worth telling anyone about.
     */
    private suspend fun noteSkipped(provider: LlmProvider, failure: Throwable) {
        if (provider.isOnDevice || failure.isAbstain()) return
        val why = ProviderFailure.of(failure)
        ProviderHealth.failed(provider.name, why)
        currentCoroutineContext()[ProviderFallbackNotes]?.record(provider.name, why.plain())
    }

    private fun Throwable.isAbstain(): Boolean =
        generateSequence(this) { it.cause }.any { it is ToolCallerAbstained }

    private fun attemptTimeoutFor(provider: LlmProvider): Long = if (provider.isOnDevice) {
        // A phone CPU needs 30-40 s just to read an agent prompt before the first
        // token (a 1,536-token system prompt took 38 s on a TCL tablet), so the cloud
        // cap timed every local turn out before it could answer.
        ON_DEVICE_ATTEMPT_TIMEOUT_MS
    } else {
        ReasoningStaleTimeout.floorMillis(provider.model)
            ?.coerceAtLeast(PROVIDER_ATTEMPT_TIMEOUT_MS)
            ?: PROVIDER_ATTEMPT_TIMEOUT_MS
    }

    private fun streamExecute(
        source: (LlmProvider) -> Flow<LlmStreamChunk>,
    ): Flow<LlmStreamChunk> = flow {
        var resumeFrom = activeIndex.get() // see execute: an abstain does not move this on
        var index = activeIndex.get()
        var overloadWaits = 0
        while (index < providers.size) {
            val provider = providers[index]
            var emittedOutput = false
            var retryFailure: Throwable? = null
            try {
                source(provider)
                    .stallGuard(firstMillis = attemptTimeoutFor(provider), betweenMillis = STREAM_STALL_MS)
                    .cutRepetitionLoops(provider.name)
                    .collect { chunk ->
                    when (chunk) {
                        is LlmStreamChunk.Delta, is LlmStreamChunk.ToolCallDelta -> {
                            emittedOutput = true
                            activeIndex.set(minOf(resumeFrom, index)); answeredIndex.set(index)
                            if (!provider.isOnDevice) ProviderHealth.answered(provider.name)
                            emit(chunk)
                        }
                        is LlmStreamChunk.Error -> {
                            val isFailover = chunk.cause?.isProviderFailoverFailure() == true ||
                                (chunk.cause == null && chunk.message.isNotBlank())
                            if (!emittedOutput && isFailover) {
                                retryFailure = chunk.cause ?: java.io.IOException(chunk.message)
                            } else {
                                emit(chunk)
                            }
                        }
                        LlmStreamChunk.Done -> if (retryFailure == null) emit(chunk)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (failure is StreamStalledException && emittedOutput) {
                    // The reply started and then stopped. Say so instead of leaving it looking
                    // finished; the partial text has already been delivered and is kept.
                    Timber.tag("LlmRouter").w("%s stalled mid-reply after %ds", provider.name, failure.idleMillis / 1_000)
                    emit(LlmStreamChunk.Error("${provider.name} ${failure.message}; the reply above is incomplete.", failure))
                    return@flow
                }
                if (!emittedOutput && failure.isProviderFailoverFailure()) retryFailure = failure else throw failure
            }

            val failure = retryFailure
            if (failure == null) return@flow
            // Nothing has reached the user yet, so an overloaded provider can be asked again.
            val wait = overloadWaitMillis(failure, index, overloadWaits)
            if (wait != null) {
                overloadWaits++
                Timber.tag("LlmRouter").w("Stream: %s is overloaded; waiting %ds (%d/%d)",
                    provider.name, wait / 1_000, overloadWaits, OVERLOAD_BACKOFF_MS.size)
                delay(wait)
                continue
            }
            if (resumeFrom == index && !failure.isAbstain()) resumeFrom = index + 1
            noteSkipped(provider, failure)
            if (index == providers.lastIndex) {
                emit(LlmStreamChunk.Error(failure.message ?: "All routed providers failed.", failure))
                return@flow
            }
            Timber.tag("LlmRouter").w(
                failure,
                "Stream failed on %s; trying %s",
                provider.name,
                providers[index + 1].name,
            )
            overloadWaits = 0
            index++
        }
    }

    private fun Throwable.isProviderFailoverFailure(): Boolean {
        var cursor: Throwable? = this
        while (cursor != null) {
            if (cursor is IOException) return true
            if (cursor is HttpException && cursor.code() in FAILOVER_HTTP_CODES) return true
            if (cursor.message.isRecoverableProviderBadRequest()) return true
            cursor = cursor.cause
        }
        return false
    }

    private fun String?.isRecoverableProviderBadRequest(): Boolean {
        val message = this?.lowercase().orEmpty()
        if (!message.contains("http 400")) return false
        return RECOVERABLE_MODEL_ERRORS.any(message::contains)
    }

    private companion object {
        const val PROVIDER_ATTEMPT_TIMEOUT_MS = 30_000L
        const val ON_DEVICE_ATTEMPT_TIMEOUT_MS = 120_000L
        /** Silence after a reply has started that means the stream is dead, not slow. */
        const val STREAM_STALL_MS = 120_000L
        /** Waits before re-asking an overloaded provider (about 30 s in all), then fall over. */
        val OVERLOAD_BACKOFF_MS = longArrayOf(2_000L, 5_000L, 10_000L, 15_000L)
        // A provider-specific billing failure must not terminate a routed
        // request: another configured cloud provider (or the final local
        // fallback) may still be available.  CloudLlmProvider wraps HTTP
        // failures, but isProviderFailoverFailure walks the cause chain.
        val FAILOVER_HTTP_CODES = setOf(401, 402, 403, 404, 408, 409, 425, 429) + (500..599)
        val RECOVERABLE_MODEL_ERRORS = setOf(
            "model_unavailable",
            "currently unavailable",
            "model not found",
            "does not exist",
            "unsupported model",
            "no endpoints found",
            // Some OpenAI-compatible gateways expose thinking models that
            // require a proprietary field when assistant history is replayed.
            // Another routed provider can still process the same tool loop.
            "reasoning_content",
            "thinking mode must be passed back",
        )
    }
}
