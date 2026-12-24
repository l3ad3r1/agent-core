package com.hermes.agent.data.llm

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import retrofit2.HttpException

/** Why a cloud provider did not answer, in words a person reads. */
data class ProviderFailure(
    val kind: Kind,
    /** HTTP status when the failure was one, else null. */
    val httpCode: Int?,
    /** What the server said, shortened and with anything key-shaped removed. */
    val serverDetail: String?,
) {
    enum class Kind { KEY_REJECTED, OUT_OF_CREDIT, MODEL_NOT_FOUND, RATE_LIMITED, SERVER_ERROR, TIMED_OUT, UNREACHABLE, OTHER }

    /** A 401 or 403: the key (or its access to this model) needs checking. */
    val keyNeedsChecking: Boolean get() = kind == Kind.KEY_REJECTED

    /** For the chat line, for example "its key was rejected (HTTP 403)". */
    fun plain(): String = when (kind) {
        Kind.KEY_REJECTED -> "its key was rejected" + code()
        Kind.OUT_OF_CREDIT -> "the account has no credit left" + code()
        Kind.MODEL_NOT_FOUND -> "the model was not found" + code()
        Kind.RATE_LIMITED -> "it was rate-limited" + code()
        Kind.SERVER_ERROR -> "its server had an error" + code()
        Kind.TIMED_OUT -> "it took too long to answer"
        Kind.UNREACHABLE -> "it could not be reached"
        Kind.OTHER -> "it failed" + code()
    }

    /** For Providers in settings: what to do, plus what the server said. */
    fun settingsHint(): String = when (kind) {
        Kind.KEY_REJECTED ->
            "Key needs checking: this provider rejected it" + code() +
                (serverDetail?.let { " (\"$it\")" } ?: "") +
                ". The key may be wrong or expired, or the account may lack access to this model."
        else -> plain().replaceFirstChar { it.uppercase() } + "."
    }

    private fun code() = httpCode?.let { " (HTTP $it)" }.orEmpty()

    companion object {
        private val HTTP_IN_MESSAGE = Regex("""HTTP (\d{3})""")
        private val KEY_SHAPED = Regex("""(nvapi-|sk-|gsk_|xai-)[A-Za-z0-9_\-]{6,}""")

        fun of(failure: Throwable): ProviderFailure {
            val chain = generateSequence(failure) { it.cause }.toList()
            val http = chain.filterIsInstance<HttpException>().firstOrNull()
            val message = chain.mapNotNull { it.message }.joinToString(" ")
            val code = http?.code() ?: HTTP_IN_MESSAGE.find(message)?.groupValues?.get(1)?.toIntOrNull()
            val kind = when {
                code == 401 || code == 403 -> Kind.KEY_REJECTED
                code == 402 -> Kind.OUT_OF_CREDIT
                code == 404 -> Kind.MODEL_NOT_FOUND
                code == 429 -> Kind.RATE_LIMITED
                code != null && code in 500..599 -> Kind.SERVER_ERROR
                chain.any { it is TimeoutCancellationException } || message.contains("timed out", ignoreCase = true) -> Kind.TIMED_OUT
                chain.any { it is IOException } -> Kind.UNREACHABLE
                else -> Kind.OTHER
            }
            return ProviderFailure(kind, code, detailOf(message))
        }

        /** The server's own explanation from a JSON error body, if the message carries one. */
        internal fun detailOf(message: String): String? {
            val body = message.substringAfter("HTTP", "").substringAfter(':', "").trim().ifEmpty { return null }
            val text = Regex(""""(?:detail|message)"\s*:\s*"([^"]{1,200})"""").find(body)?.groupValues?.get(1) ?: return null
            return text.replace(KEY_SHAPED, "<key>").trim().take(120).ifEmpty { null }
        }
    }
}

/**
 * The last failure of each cloud provider that has not answered since, for the Providers screen.
 * Kept in memory: it says what happened this session and clears itself when the provider answers.
 */
object ProviderHealth {
    private val failures = ConcurrentHashMap<String, ProviderFailure>()
    private val _keyProblems = MutableStateFlow<Map<String, ProviderFailure>>(emptyMap())

    /** Providers whose last failure was a rejected key, by provider name. */
    val keyProblems: StateFlow<Map<String, ProviderFailure>> = _keyProblems.asStateFlow()

    fun failed(providerName: String, failure: ProviderFailure) {
        failures[providerName] = failure
        publish()
    }

    fun answered(providerName: String) {
        if (failures.remove(providerName) != null) publish()
    }

    fun lastFailure(providerName: String): ProviderFailure? = failures[providerName]

    fun clearAll() {
        failures.clear()
        publish()
    }

    private fun publish() {
        _keyProblems.value = failures.filterValues { it.keyNeedsChecking }.toMap()
    }
}
