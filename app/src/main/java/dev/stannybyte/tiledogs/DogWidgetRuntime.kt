package dev.stannybyte.tiledogs

import kotlinx.coroutines.flow.StateFlow

/**
 * The application implements this adapter around its *one* process-wide command
 * coordinator. Widgets never instantiate BluetoothTransport, read the vault,
 * retain an owner key, sign in, start a service or schedule a command.
 */
internal interface DogWidgetRuntimeProvider {
    val dogWidgetRuntime: DogWidgetRuntime
}

internal interface DogWidgetRuntime {
    suspend fun profiles(): List<DogProfile>
    val states: StateFlow<Map<String, WidgetCommandState>>
    /** Resolve the currently enrolled grant and verify its assignment revision atomically. */
    suspend fun request(
        dogId: String,
        action: RingAction,
        expectedAssignmentRevision: Long,
    ): WidgetSubmitResult

    /** Integrator owns the current Android permission policy. */
    fun requiredPermissions(): Array<String>
}

internal data class WidgetCommandState(
    val phase: ConnectionPhase,
    val mayBeRinging: Boolean,
    val activeAction: RingAction? = null,
    val detail: String = "",
)

internal enum class WidgetSubmitResult { ACCEPTED, BUSY, STALE_ASSIGNMENT, NOT_FOUND, PERMISSION_REQUIRED, INSTALLER_ACTIVE }
