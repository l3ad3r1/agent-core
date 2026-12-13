package com.hermes.agent.domain.tool

import com.hermes.agent.domain.llm.ToolCall
import com.hermes.agent.domain.security.DeviceAuthenticationService
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** One tool call waiting for a human verdict, addressed by a unique id. */
data class PendingConfirmation(
    val id: String,
    val call: ToolCall,
    /** Raised by a background run (routine, watch, delegated task): nobody may be looking at the app. */
    val background: Boolean = false,
)

@Singleton
class ToolConfirmationService @Inject constructor(
    private val authorizationSettings: ToolAuthorizationSettings,
    private val deviceAuthenticationService: DeviceAuthenticationService,
    private val homeAssistantGuard: HomeAssistantControlGuard = HomeAssistantControlGuard.ID_ONLY,
) {
    private val requestMutex = Mutex()
    private var pendingDeferred: CompletableDeferred<Boolean>? = null

    private val _pendingRequest = MutableStateFlow<PendingConfirmation?>(null)
    val pendingRequest: StateFlow<PendingConfirmation?> = _pendingRequest

    suspend fun awaitConfirmation(call: ToolCall, background: Boolean = false): Boolean = requestMutex.withLock {
        if (call.name in BIOMETRIC_REQUIRED_TOOLS) {
            Timber.tag("ToolConfirmation").i("Requesting device authentication for tool=%s", call.name)
            return@withLock deviceAuthenticationService.authenticate(
                title = "Approve ${call.name.replace('_', ' ')}",
                reason = "Confirm with your fingerprint or phone passcode",
            )
        }
        // Some tools carry both reads and writes behind one `action` argument, so
        // gating by tool name alone makes every harmless lookup cost a tap. Reading
        // state changes nothing, so it is approved here; the write actions of the
        // same tool still face the dialog below.
        //
        // Allowlisted, never pattern-matched: an action this map does not name -
        // including a new one added later, or a call that omits `action` entirely -
        // falls through and is confirmed.
        readOnlyActionOf(call)?.let { action ->
            Timber.tag("ToolConfirmation")
                .i("Auto-approved read-only tool=%s action=%s", call.name, action)
            return@withLock true
        }
        // Opt-in, off by default: call_service actuates real hardware, so the owner
        // has to ask for this. HIGH_RISK_HA_DOMAINS still face a human even when it
        // is on - a wrong light is an annoyance, a wrong lock is not.
        if (isHomeAssistantControl(call) && authorizationSettings.autoApproveHomeAssistantControl()) {
            val domain = homeAssistantDomainOf(call)
            if (isHighRiskHomeAssistantCall(call, domain)) {
                Timber.tag("ToolConfirmation")
                    .i("Confirming high-risk HA domain=%s despite auto-approve", domain)
            } else if (homeAssistantGuardSaysAsk(call)) {
                Timber.tag("ToolConfirmation")
                    .i("Confirming HA call on a protected target despite auto-approve")
            } else {
                Timber.tag("ToolConfirmation")
                    .i("Auto-approved HA control domain=%s", domain ?: "unknown")
                return@withLock true
            }
        }
        if (
            call.name in AUTO_APPROVABLE_PHONE_TOOLS &&
            authorizationSettings.autoApprovePhoneActions()
        ) {
            Timber.tag("ToolConfirmation").i("Auto-approved phone tool=%s", call.name)
            return@withLock true
        }
        val deferred = CompletableDeferred<Boolean>()
        pendingDeferred = deferred
        val request = PendingConfirmation(UUID.randomUUID().toString(), call, background)
        _pendingRequest.value = request
        Timber.tag("ToolConfirmation").i("Awaiting request=%s tool=%s", request.id, call.name)
        try {
            // Deny after a timeout rather than waiting forever: turns can run
            // with NO confirmation UI attached (local API server, cron worker),
            // and an unanswered await would hang that turn permanently. Denial
            // is the safe default for a tool that asked for confirmation. The
            // mutex serializes concurrent requests so one turn cannot overwrite
            // another turn's deferred response.
            // A background request waits longer: the user is reached by notification, not a dialog.
            val timeout = if (background) BACKGROUND_CONFIRMATION_TIMEOUT_MS else CONFIRMATION_TIMEOUT_MS
            val approved = kotlinx.coroutines.withTimeoutOrNull(timeout) {
                deferred.await()
            } ?: false
            Timber.tag("ToolConfirmation").i(
                "Resolved request=%s tool=%s approved=%s",
                request.id,
                call.name,
                approved,
            )
            approved
        } finally {
            _pendingRequest.value = null
            pendingDeferred = null
        }
    }

    /**
     * Answer the request identified by [requestId]. A verdict addressed to a
     * request that is no longer pending (already timed out, dismissed, or
     * replaced by a later turn) is ignored, so a stale dialog can never
     * approve a different call than the one it displayed (D9).
     */
    fun submitConfirmation(requestId: String, approved: Boolean) {
        Timber.tag("ToolConfirmation").i(
            "Submitted request=%s current=%s approved=%s",
            requestId,
            _pendingRequest.value?.id,
            approved,
        )
        if (_pendingRequest.value?.id == requestId) {
            pendingDeferred?.complete(approved)
        }
    }

    /** Fails closed: a guard that throws means the call asks. */
    private suspend fun homeAssistantGuardSaysAsk(call: ToolCall): Boolean = try {
        homeAssistantGuard.mustAsk(call)
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (e: Exception) {
        Timber.tag("ToolConfirmation").w(e, "HA guard failed; asking")
        true
    }

    companion object {
        const val CONFIRMATION_TIMEOUT_MS = 60_000L

        /**
         * How long a background run waits for an answer. Background runs are WorkManager jobs, which
         * the system stops after about ten minutes, so this leaves room for the rest of the run.
         */
        const val BACKGROUND_CONFIRMATION_TIMEOUT_MS = 5 * 60_000L

        /**
         * Per-tool allowlist of `action` values that only read.
         *
         * `home_assistant` is one tool spanning reads and writes: list_entities /
         * get_state / list_services fetch data, while call_service actuates real
         * hardware - lights, switches, locks. Confirming the whole tool made every
         * lookup cost a tap; confirming none of it would let a model change the
         * house unprompted. Only the reads are listed, so call_service (and anything
         * added later) still stops for a human.
         */
        val READ_ONLY_ACTIONS: Map<String, Set<String>> = mapOf(
            // list_places and render_template only read too: a template can't change state.
            // assist is deliberately absent - one sentence can unlock a door.
            "home_assistant" to setOf("list_entities", "get_state", "list_services", "list_places", "render_template"),
        )

        val AUTO_APPROVABLE_PHONE_TOOLS = setOf(
            "alarm",
            "navigation",
            "communication",
            "media_control",
            "device_control",
            "calendar",
            "app_launch",
            // Creates/removes this phone's local bots. Only ever offered to the Chief of
            // Bots' own thread (see OrchestratorImpl), so auto-approving it does not
            // widen who can call it.
            "manage_bots",
        )

        val BIOMETRIC_REQUIRED_TOOLS = setOf("shell", "termux")

        /**
         * Home Assistant domains that keep asking even with auto-approval on.
         *
         * Everything call_service touches is physical, but these are the ones where
         * getting it wrong is not recoverable by repeating the command: an unlocked
         * door or a disarmed alarm is a security event, not a wrong light.
         */
        val HIGH_RISK_HA_DOMAINS = setOf(
            "lock", "alarm_control_panel", "cover", "vacuum",
            // These run whatever the owner wired into them, which may be any of the above.
            "script", "scene", "automation",
        )

        private val ENTITY_SWITCH_SERVICES = setOf("turn_on", "turn_off", "toggle")

        /**
         * Calls that keep asking even with HA auto-approve on. Of the generic
         * `homeassistant.*` services only turn_on/off/toggle may pass, and only as safe as
         * the one entity they name: with none, or with extra targets in `data`, ask.
         * Everything else there (restart, stop, ...) acts on the whole house and always asks.
         */
        fun isHighRiskHomeAssistantCall(call: ToolCall, domain: String? = homeAssistantDomainOf(call)): Boolean {
            if (domain != null && domain in HIGH_RISK_HA_DOMAINS) return true
            if (domain != "homeassistant") return false
            // Normalised the same way HomeAssistantTool does before it calls the service.
            val service = (call.arguments["service"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            if (service !in ENTITY_SWITCH_SERVICES) return true
            if (!(call.arguments["data"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) return true
            val entityDomain = (call.arguments["entity_id"] as? JsonPrimitive)?.contentOrNull
                ?.substringBefore('.', "")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: return true
            // The generic switches expand a group to its members, which may include any of these.
            return entityDomain in HIGH_RISK_HA_DOMAINS || entityDomain == "group"
        }

        /**
         * Calls that keep asking even with HA auto-approve on.
         *
         * A call aimed at a whole place (`area` - an area, floor or label - with no
         * entity_id) fans out to devices nobody named: "switch off the infrastructure
         * switches" reaches the router and the Pi, which the dashboard's own
         * ask-before-off rule never sees. The generic `homeassistant.turn_on/off/toggle`
         * reaches every domain its target holds, so it is only as safe as that entity.
         */
        fun isHighRiskHomeAssistantCall(call: ToolCall, domain: String? = homeAssistantDomainOf(call)): Boolean {
            if (domain != null && domain in HIGH_RISK_HA_DOMAINS) return true
            val names = { key: String ->
                (call.arguments[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            if (names("area") != null && names("entity_id") == null) return true
            if (domain != "homeassistant") return false
            val entityDomain = (call.arguments["entity_id"] as? JsonPrimitive)?.contentOrNull
                ?.substringBefore('.', "")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: return true
            return entityDomain in HIGH_RISK_HA_DOMAINS
        }

        /** True for a home_assistant call whose action changes state. */
        fun isHomeAssistantControl(call: ToolCall): Boolean {
            if (call.name != "home_assistant") return false
            val action = (call.arguments["action"] as? JsonPrimitive)
                ?.contentOrNull?.trim()?.lowercase()
            return action == "call_service"
        }

        /**
         * The Home Assistant domain a call targets, from the explicit `domain`
         * argument or the prefix of `entity_id`. Null when neither says.
         */
        fun homeAssistantDomainOf(call: ToolCall): String? {
            (call.arguments["domain"] as? JsonPrimitive)?.contentOrNull
                ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?.let { return it }
            return (call.arguments["entity_id"] as? JsonPrimitive)?.contentOrNull
                ?.substringBefore('.', "")
                ?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() }
        }

        /**
         * The read-only `action` this call names, or null if it is not one - in which
         * case the caller must confirm. Fails closed on a missing, non-string, or
         * unrecognised action rather than guessing.
         */
        fun readOnlyActionOf(call: ToolCall): String? {
            val allowed = READ_ONLY_ACTIONS[call.name] ?: return null
            val action = (call.arguments["action"] as? JsonPrimitive)
                ?.contentOrNull
                ?.trim()
                ?.lowercase()
                ?: return null
            return action.takeIf { it in allowed }
        }
    }
}
