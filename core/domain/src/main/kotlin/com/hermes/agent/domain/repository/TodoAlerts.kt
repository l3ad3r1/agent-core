package com.hermes.agent.domain.repository

/**
 * Notifies the user when a to-do is due. Optional: an app that binds none has to-dos that never
 * alert, and the `todo` tool then says so instead of letting the model promise a reminder.
 */
interface TodoAlerts {
    /** Schedules the alert for the stored to-dos and tells what will happen for one due at [dueMs]. */
    suspend fun arm(dueMs: Long): TodoAlert
}

sealed interface TodoAlert {
    data class At(val epochMs: Long) : TodoAlert
    data class Blocked(val reason: String) : TodoAlert

    companion object {
        /** How the tool result starts the line saying no alert will come. The app looks for it too. */
        const val NO_ALERT = "No notification will appear for it"

        /** How the tool result starts the line saying the to-do was saved without a due time. The app looks for it too. */
        const val NO_DUE = "No due time was saved"
    }
}
