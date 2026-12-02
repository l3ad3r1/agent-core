package com.hermes.agent.data.llm

import com.hermes.agent.data.memory.EmbeddingService
import com.hermes.agent.domain.tool.ToolDescriptor
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import com.hermes.agent.util.runCatchingCancellable

/**
 * Ranks tools by meaning, so "turn on the torch" finds the flashlight tool even though
 * no word of the request appears in its description. [scoreToolsForTurn] only matches
 * shared words, which sent paraphrased requests to the cloud.
 *
 * Tool vectors are computed in the background (about 60 tools, several seconds), ideally by
 * the app at start with a [warmUp] cache file so later processes only read them back. A tool is
 * known by its name: turns offer shortened descriptions of the tools they judge irrelevant, and
 * keying on the description re-indexed those during the turn. Until they exist, or when EmbeddingGemma is not the active embedder, [rank]
 * returns null and the caller carries on with word matching alone — this never delays a turn.
 */
@Singleton
class ToolEmbeddingIndex @Inject constructor(
    private val embeddings: EmbeddingService,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private class Entry(val text: String, val vector: FloatArray)
    private val vectors = ConcurrentHashMap<String, Entry>()
    private val warmLock = Any()
    private var warming = false

    /** [tools] with their similarity to [turn], best first; null when not usable yet. */
    suspend fun rank(turn: String, tools: List<ToolDescriptor>): List<Pair<ToolDescriptor, Double>>? {
        if (!embeddings.isGemmaBacked || turn.isBlank() || tools.isEmpty()) return null
        if (tools.any { !vectors.containsKey(it.name) }) {
            warmUp(tools)
            return null
        }
        val query = runCatchingCancellable { embeddings.embedQuery(turn) }.getOrNull()
            ?.takeIf { v -> v.any { it != 0f } } ?: return null
        return tools
            .map { it to dot(query, vectors.getValue(it.name).vector) }
            .sortedByDescending { it.second }
    }

    /**
     * Embeds any of [tools] not yet indexed, off the calling thread. A fuller description than
     * the one indexed replaces it; a shortened one is ignored. With [cache], vectors saved by an
     * earlier process are read back and new ones are saved.
     */
    fun warmUp(tools: List<ToolDescriptor>, cache: File? = null) {
        if (!embeddings.isGemmaBacked) return
        synchronized(warmLock) {
            if (warming) return
            warming = true
        }
        scope.launch {
            try {
                val started = System.currentTimeMillis()
                val saved = cache?.let(::read).orEmpty()
                var added = 0
                var reused = 0
                for (tool in tools) {
                    val text = text(tool)
                    val known = vectors[tool.name]
                    if (known != null && known.text.length >= text.length) continue
                    val stored = saved[tool.name]?.takeIf { it.text == text }
                    if (stored != null) {
                        vectors[tool.name] = stored
                        reused++
                        continue
                    }
                    val v = runCatching { embeddings.embed(text) }.getOrNull()
                    // An all-zero vector is the embedder's "failed" marker; indexing it would
                    // pin a useless score for the whole process.
                    if (v != null && v.any { it != 0f }) { vectors[tool.name] = Entry(text, v); added++ }
                }
                if (cache != null && added > 0) write(cache, saved + vectors)
                Timber.tag("ToolIndex").i(
                    "indexed %d tool(s), %d from cache, in %d ms", added, reused, System.currentTimeMillis() - started,
                )
            } finally {
                synchronized(warmLock) { warming = false }
            }
        }
    }

    private fun text(tool: ToolDescriptor) =
        (tool.name.replace('_', ' ') + ": " + tool.description).replace(Regex("\\s+"), " ")

    /** One tool per line: name, indexed text, vector. An unreadable file just means indexing again. */
    private fun read(file: File): Map<String, Entry> = runCatching {
        file.readLines().mapNotNull { line ->
            val f = line.split('\t')
            if (f.size != 3) return@mapNotNull null
            f[0] to Entry(f[1], f[2].split(' ').map { it.toFloat() }.toFloatArray())
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun write(file: File, entries: Map<String, Entry>) {
        runCatching {
            file.writeText(entries.entries.joinToString("\n") { (name, e) -> "$name\t${e.text}\t${e.vector.joinToString(" ")}" })
        }.onFailure { Timber.tag("ToolIndex").w(it, "could not save the tool index") }
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var s = 0.0
        for (i in 0 until minOf(a.size, b.size)) s += a[i] * b[i]
        return s
    }
}
