package com.hermes.agent.domain.llm

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The cloud providers a turn tried and gave up on, so the chat can say who answered instead and why.
 *
 * Carried in the coroutine context like [GenerationOverrides]: the orchestrator adds one for a turn,
 * the router's provider chain records into it when it moves past a failed cloud provider, and the
 * orchestrator reads it once the turn is done. Without one in the context nothing is recorded.
 * The failure itself is kept (the fallback is unchanged); this only remembers it long enough to tell the user.
 */
class ProviderFallbackNotes : AbstractCoroutineContextElement(Key) {

    /** One provider that did not answer, with the reason in plain words ("its key was rejected (HTTP 403)"). */
    data class Skipped(val providerName: String, val reason: String)

    private val skipped = CopyOnWriteArrayList<Skipped>()

    fun record(providerName: String, reason: String) {
        // A provider tried again in a later model round of the same turn is still one line.
        if (skipped.none { it.providerName == providerName }) skipped += Skipped(providerName, reason)
    }

    fun isEmpty(): Boolean = skipped.isEmpty()

    /**
     * One short line for the end of the reply, or null when nothing was skipped or the provider that
     * skipped also answered after all. [answeredBy] is the provider that produced the reply.
     */
    fun sentence(answeredBy: String, answeredOnDevice: Boolean): String? {
        val gone = skipped.filter { it.providerName != answeredBy }
        if (gone.isEmpty()) return null
        val who = if (answeredOnDevice) "The on-device model" else answeredBy
        val tried = gone.joinToString("; ") { "${it.providerName} did not answer: ${it.reason}" }
        return "Note: $tried. $who replied instead."
    }

    companion object Key : CoroutineContext.Key<ProviderFallbackNotes> {
        private val ATTACHED = Regex("""\n\n_Note: [^\n]* replied instead\._\s*$""")

        /** The reply with the note from [sentence] on its own paragraph at the end, in italics. */
        fun attach(reply: String, sentence: String): String = "$reply\n\n_${sentence}_"

        /**
         * [text] without a note added by [attach]. The note is for the person reading the chat; what
         * goes back to the model as history, or to what learns from the turn, should not carry it.
         */
        fun strip(text: String): String = ATTACHED.replace(text, "")
    }
}
