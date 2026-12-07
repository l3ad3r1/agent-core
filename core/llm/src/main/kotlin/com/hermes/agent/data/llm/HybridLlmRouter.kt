package com.hermes.agent.data.llm
import com.hermes.agent.domain.llm.*
import com.hermes.agent.domain.settings.*

import com.hermes.agent.domain.settings.SettingsRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import com.hermes.agent.util.runCatchingCancellable

sealed class RoutingDecision {
    abstract val provider: LlmProvider

    data class Ready(override val provider: LlmProvider, val reason: String) : RoutingDecision()
    data class Unavailable(override val provider: LlmProvider, val reason: String) : RoutingDecision()
}

/** Which provider and model a turn would run on, resolved without a request. */
data class ActiveTarget(
    val providerName: String,
    val model: String,
    val isOnDevice: Boolean,
)

interface LlmRouter {
    suspend fun route(
        messages: List<LlmMessage>,
        context: RoutingContext = RoutingContext(),
    ): RoutingDecision

    /**
     * The provider a turn would run on right now. Null when nothing is
     * available.
     *
     * For display only. It ranks with no prompt and a default context, so a
     * real turn carrying tools or a long prompt can still rank differently —
     * this answers "what would run", not "what will run".
     */
    suspend fun activeTarget(context: RoutingContext = RoutingContext()): ActiveTarget?

    /**
     * Cheap check for whether [route] with [context] would pick an on-device provider
     * (skips tool-caller availability, candidate ranking, and router logging).
     */
    suspend fun isOnDevicePrimary(context: RoutingContext = RoutingContext()): Boolean =
        (route(emptyList(), context) as? RoutingDecision.Ready)?.provider?.isOnDevice == true
}

@Singleton
class HybridLlmRouter @Inject constructor(
    private val cloud: CloudLlmProvider,
    @Named("cloudAux") private val specialised: CloudLlmProvider,
    private val local: LocalLlmProvider,
    private val toolCaller: ToolCallerLlmProvider,
    private val settings: SettingsRepository,
    private val profileProviderFactory: ProfileCloudProviderFactory,
    private val routingPolicy: LlmRoutingPolicy,
) : LlmRouter {

    internal constructor(
        cloud: CloudLlmProvider,
        specialised: CloudLlmProvider,
        local: LocalLlmProvider,
        settings: SettingsRepository,
        toolCaller: ToolCallerLlmProvider,
    ) : this(
        cloud,
        specialised,
        local,
        toolCaller,
        settings,
        object : ProfileCloudProviderFactory {
            override fun create(profile: com.hermes.agent.domain.settings.CloudProviderProfile): CloudLlmProvider =
                error("No profile provider factory configured in this test.")
        },
        QualityAwareLlmRoutingPolicy(),
    )

    override suspend fun route(
        messages: List<LlmMessage>,
        context: RoutingContext,
    ): RoutingDecision {
        val s = settings.current()
        // cloudOnly callers must never silently land on the on-device model.
        // The user-facing "Local model" toggle is a hard off switch: even a
        // downloaded model is never routed to while it's disabled.
        val localAvailable = s.localLlmEnabled && available(local) && !context.cloudOnly

        // The on-device tool caller leads the chain rather than competing in it:
        // it either produces a call it is confident in or throws, and the chain
        // moves on. It is only worth a turn that actually carries tools, and —
        // like the local model — never on a cloudOnly turn.
        val toolCallerDownloaded = s.onDeviceToolCallerEnabled && available(toolCaller)
        val toolCallerEligible = toolCallerDownloaded &&
            !context.cloudOnly &&
            context.toolCount > 0

        // Says why the tool caller sat out a turn it was switched on for. Three
        // separate conditions gate it and none are visible from the outside, so
        // without this a feature that silently never runs looks exactly like one
        // that runs and always abstains.
        if (s.onDeviceToolCallerEnabled && !toolCallerEligible) {
            Timber.tag("LlmRouter").d(
                "Tool caller not used: toolCount=%d, downloaded=%b, cloudOnly=%b",
                context.toolCount,
                toolCallerDownloaded,
                context.cloudOnly,
            )
        }

        // OMH Maestro alias enforcement
        if (context.requiredAlias == "quick" && localAvailable) {
            Timber.tag("LlmRouter").d("Route=ON_DEVICE, reason=OMH alias 'quick' requested")
            return RoutingDecision.Ready(local, "OMH alias 'quick' requested")
        }

        val cloudCandidates = buildList {
            val primaryRepresentedInRegistry = s.cloudProviderProfiles.any {
                it.enabled && it.hasCredentials &&
                    it.baseUrl.trimEnd('/') == s.cloudBaseUrl.trimEnd('/') &&
                    it.model == s.cloudModel
            }
            if (s.cloudEnabled && !primaryRepresentedInRegistry && available(cloud)) {
                val primaryDef = CloudProviderRegistry.providers.firstOrNull { it.defaultModel == s.cloudModel }
                add(
                    LlmRouteCandidate(
                        provider = cloud,
                        tier = LlmModelTier.PRIMARY_CLOUD,
                        quality = 0.78,
                        cost = 0.35,
                        latency = 0.80,
                        toolReliability = 0.90,
                        supportsVision = primaryDef?.supportsVision ?: false,
                    ),
                )
            }
            val specialistBaseUrl = s.auxBaseUrl.ifBlank { s.cloudBaseUrl }
            val specialistApiKey = s.auxApiKey.ifBlank { s.cloudApiKey }
            val specialistRepresentedInRegistry = s.cloudProviderProfiles.any {
                it.enabled && it.apiKey == specialistApiKey &&
                    it.baseUrl.trimEnd('/') == specialistBaseUrl.trimEnd('/') &&
                    it.model == s.auxModel
            }
            if (s.cloudEnabled && !specialistRepresentedInRegistry && available(specialised)) {
                val auxDef = CloudProviderRegistry.providers.firstOrNull { it.defaultModel == s.auxModel }
                add(
                    LlmRouteCandidate(
                        provider = specialised,
                        tier = LlmModelTier.SPECIALIST_CLOUD,
                        quality = 0.94,
                        cost = 0.85,
                        latency = 0.45,
                        toolReliability = 0.96,
                        supportsVision = auxDef?.supportsVision ?: true,
                    ),
                )
            }
            if (s.cloudEnabled) {
                s.cloudProviderProfiles
                    .asSequence()
                    .filter { it.enabled && it.hasCredentials }
                    .forEach { profile ->
                        val provider = profileProviderFactory.create(profile)
                        if (available(provider)) {
                            add(
                                LlmRouteCandidate(
                                    provider = provider,
                                    tier = if (profile.quality >= 0.85) {
                                        LlmModelTier.SPECIALIST_CLOUD
                                    } else {
                                        LlmModelTier.PRIMARY_CLOUD
                                    },
                                    quality = profile.quality.coerceIn(0.0, 1.0),
                                    cost = profile.cost.coerceIn(0.0, 1.0),
                                    latency = profile.latency.coerceIn(0.0, 1.0),
                                    toolReliability = profile.effectiveToolReliability.coerceIn(0.0, 1.0),
                                    supportsVision = profile.supportsVision,
                                ),
                            )
                        }
                    }
            }
        }

        if (cloudCandidates.isEmpty()) {
            if (localAvailable) {
                // Offline device control is the best case for the tool caller —
                // a 270M model that can fire `set_torch` beats a 1B model
                // describing how it would. Still only ahead of the local model,
                // never alone: an abstain needs somewhere to land.
                if (toolCallerEligible) {
                    Timber.tag("LlmRouter")
                        .d("No cloud provider is available; tool caller ahead of local fallback")
                    return RoutingDecision.Ready(
                        RoutedProviderChain(listOf(toolCaller, local)),
                        "all cloud providers unavailable → on-device tool caller → local fallback",
                    )
                }
                Timber.tag("LlmRouter").d("No cloud provider is available; using final local fallback")
                return RoutingDecision.Ready(local, "all cloud providers unavailable → local fallback")
            }
            val reason = when {
                context.cloudOnly ->
                    "No cloud model is reachable. This needs a working Cloud LLM — check Settings → Cloud."
                !s.localLlmEnabled && !s.cloudEnabled ->
                    "Cloud is disabled and the local model is turned off. Configure a Cloud LLM or re-enable the local model in Settings."
                !s.cloudEnabled ->
                    "Cloud is disabled and local model is not downloaded. Configure a Cloud LLM or download the local model in Settings."
                !s.localLlmEnabled ->
                    "Cloud is enabled but no API key is set, and the local model is turned off. Add a key or re-enable the local model in Settings."
                else ->
                    "Cloud is enabled but no API key is set, and local model is not downloaded. Add one in Settings."
            }
            return RoutingDecision.Unavailable(cloud, reason)
        }

        // LLMRouter ranks cloud models only. The local model is deliberately
        // excluded from quality/cost competition and appended as the final
        // offline fallback after every configured cloud provider.
        val ranked = routingPolicy.rank(messages, context, cloudCandidates)
        val selected = ranked.first()
        val candidate = selected.candidate
        val rankedProviders = ranked.map { it.candidate.provider }
        val remainingProviders = cloudCandidates
            .asSequence()
            .filter { fallback -> ranked.none { it.candidate.provider === fallback.provider } }
            .sortedByDescending { it.quality }
            .map { it.provider }
            .toList()
        val localFallback = if (localAvailable) listOf(local) else emptyList()
        val downstream = (rankedProviders + remainingProviders + localFallback)
            .distinctBy { "${it.name}|${it.model}" }
        // Prepended, never the whole chain: this provider's failure mode is a
        // deliberate abstain, and a chain that is only the tool caller turns
        // "not sure" into a hard error in front of the user.
        val chain = if (toolCallerEligible && downstream.isNotEmpty()) {
            listOf<LlmProvider>(toolCaller) + downstream
        } else {
            downstream
        }
        val target = if (chain.size == 1) chain.first() else RoutedProviderChain(chain)
        val requirement = if (selected.satisfiesRequirements) "quality gate met" else "best available"
        val reason = buildString {
            if (chain.firstOrNull() === toolCaller) append("on-device tool caller → ")
            append(
                "%s → %s (%s, required quality %.2f)".format(
                    candidate.tier.name.lowercase(),
                    candidate.provider.model,
                    requirement,
                    selected.requiredQuality,
                ),
            )
        }
        Timber.tag("LlmRouter").d("Route=%s, score=%.3f, %s", candidate.tier, selected.score, reason)
        return RoutingDecision.Ready(target, reason)
    }

    /**
      * Resolved through [route] rather than a parallel ranking path, so the card
      * and the router can never disagree: a chain reports its head, which is the
      * candidate that would actually be tried first.
      */
    override suspend fun activeTarget(context: RoutingContext): ActiveTarget? =
        when (val decision = route(emptyList(), context)) {
            is RoutingDecision.Unavailable -> null
            is RoutingDecision.Ready -> ActiveTarget(
                providerName = decision.provider.name,
                model = decision.provider.model,
                isOnDevice = decision.provider.isOnDevice,
            )
        }

    override suspend fun isOnDevicePrimary(context: RoutingContext): Boolean {
        val s = settings.current()
        val localAvailable = s.localLlmEnabled && !context.cloudOnly && available(local)
        if (!localAvailable) return false
        if (context.requiredAlias == "quick") return true
        return !hasAnyCloudCandidate(s)
    }

    private suspend fun hasAnyCloudCandidate(s: UserSettings): Boolean {
        if (!s.cloudEnabled) return false
        val primaryRepresentedInRegistry = s.cloudProviderProfiles.any {
            it.enabled && it.hasCredentials &&
                it.baseUrl.trimEnd('/') == s.cloudBaseUrl.trimEnd('/') &&
                it.model == s.cloudModel
        }
        if (!primaryRepresentedInRegistry && available(cloud)) return true
        val specialistBaseUrl = s.auxBaseUrl.ifBlank { s.cloudBaseUrl }
        val specialistApiKey = s.auxApiKey.ifBlank { s.cloudApiKey }
        val specialistRepresentedInRegistry = s.cloudProviderProfiles.any {
            it.enabled && it.apiKey == specialistApiKey &&
                it.baseUrl.trimEnd('/') == specialistBaseUrl.trimEnd('/') &&
                it.model == s.auxModel
        }
        if (!specialistRepresentedInRegistry && available(specialised)) return true
        return s.cloudProviderProfiles.any { profile ->
            profile.enabled && profile.hasCredentials && available(profileProviderFactory.create(profile))
        }
    }

    private suspend fun available(provider: LlmProvider): Boolean =
        runCatchingCancellable { provider.isAvailable() }
            .onFailure { Timber.tag("LlmRouter").w(it, "Availability check failed for %s", provider.name) }
            .getOrDefault(false)

}
