package com.hermes.agent.data.llm
import com.hermes.agent.domain.llm.*
import com.hermes.agent.domain.settings.*

/**
 * The on-device tool-calling model, kept out of [ModelCatalog] on purpose.
 *
 * [ModelCatalog] lists models the user picks between for *chat*; exactly one of
 * them is selected and downloaded at a time. This model is not an alternative
 * to those — it runs alongside one, on a different path, and is never a chat
 * model. Listing it in the same dropdown would let a user select a 270M model
 * as their assistant and conclude the local model is broken.
 *
 * Q8_0 rather than the Q4_K_M the chat catalogue uses. At 270M parameters the
 * weights are mostly embedding tables, which do not shrink the way transformer
 * blocks do: Q4_K_M is 253 MB against Q8_0's 291 MB. 38 MB is not worth the
 * quantisation damage on the one job this model has, where a single wrong
 * token in a tool name or an enum value is a failed call.
 *
 * URL, revision, size and SHA-256 verified live against HuggingFace
 * (verified 2026-09-03) via the `paths-info` API.
 */
object ToolCallerCatalog {

    /**
     * Google's 270M tool-calling model. Needle's own README names FunctionGemma
     * 270M as one of the models it trades benchmark wins with, so this is the
     * accessible equivalent of the model that motivated this path — and it runs
     * on the llama.cpp runtime the app already builds, with no new native
     * dependency.
     */
    val FUNCTION_GEMMA_270M: DownloadableModel = DownloadableModel(
        id = "functiongemma-270m-it-q8",
        displayName = "FunctionGemma 270M (Q8_0)",
        fileName = "functiongemma-270m-it-Q8_0.gguf",
        url = "https://huggingface.co/unsloth/functiongemma-270m-it-GGUF/resolve/" +
            "1de0f7fc7cae0062012c2e91ef02e642c161aa57/functiongemma-270m-it-Q8_0.gguf",
        sizeBytes = 291_558_624L,
        revision = "1de0f7fc7cae0062012c2e91ef02e642c161aa57",
        sha256 = "8a17a4eda2b28eaf685a487129fd5295eeff3f722b9c6451dd3d98c18c23a98d",
    )

    /**
     * FunctionGemma 270M fully fine-tuned on this app's own tools: requests for each of the 59 tools, the
     * exact prompt [buildToolCallerPrompt] builds, and "no call" examples for requests a declared tool cannot
     * serve. On a 358-request held-out set run on an S24U, correct calls went from 41% (the stock model) to
     * 73%, and calls on requests the tool cannot serve went from 17% to 8%. The documented failures above
     * (an invented hour for "wake me up at 6:30", a missing `enabled` for the flashlight, playback for "install
     * a skill") are among the fixes. A different file name, so the stock model stays on disk for rollback.
     *
     * Hosted as a release asset on github.com/l3ad3r1/jeeves-models (Gemma Terms of Use apply); size and
     * SHA-256 verified against the published download (2026-11-30).
     */
    val FUNCTION_GEMMA_270M_JEEVES: DownloadableModel = DownloadableModel(
        id = "functiongemma-270m-jeeves-ft2-q8",
        displayName = "FunctionGemma 270M, Jeeves fine-tune (Q8_0)",
        fileName = "functiongemma-270m-jeeves-ft2-Q8_0.gguf",
        url = "https://github.com/l3ad3r1/jeeves-models/releases/download/toolcaller-ft2/" +
            "functiongemma-270m-jeeves-ft2-Q8_0.gguf",
        sizeBytes = 291_557_792L,
        revision = "toolcaller-ft2",
        sha256 = "f872af51758217cf3aa07fa50cc3b218b7188f9730f005d78f4f5221778bd22c",
    )

    /** The model the tool-caller path uses. */
    val DEFAULT: DownloadableModel = FUNCTION_GEMMA_270M_JEEVES

    /**
     * Every model this catalogue can hand to the downloader.
     *
     * Kept separate from [ModelCatalog.MODELS] -- these are not chat models and
     * must not appear in the chat dropdown -- but the download worker resolves
     * an id against both, so anything listed here is downloadable.
     */
    val MODELS: List<DownloadableModel> = listOf(FUNCTION_GEMMA_270M_JEEVES, FUNCTION_GEMMA_270M)
}
