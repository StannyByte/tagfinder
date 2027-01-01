package dev.stannybyte.tiledogs

/** Ordinary find song only; no arbitrary flash/programming or unknown songs. */
internal enum class RingVolume(val wire: Int) { LOW(1), MEDIUM(2), HIGH(3) }

internal data class RingSettings(
    val volume: RingVolume = RingVolume.HIGH,
    val durationSeconds: Int = 15,
) {
    init { require(durationSeconds in 3..30) }
}

internal data class RetainedRingStart(
    val session: ActiveRingSession?,
    val acknowledged: Boolean,
    val requestedHardwareSeconds: Int?, // null: TSD not advertised, no hardware timer claim
    val observation: AuthenticatedObservation,
    val playStartedElapsed: Long,
    val issue: OperationFailure? = null,
)

internal data class SessionStopOutcome(
    val acknowledged: Boolean,
    val possiblySent: Boolean,
    val issue: OperationFailure? = null,
)

/** An ephemeral owner-authenticated GATT channel retained only during an
 * explicitly requested short find song. No raw owner key or address is exposed. */
internal interface ActiveRingSession : AutoCloseable {
    val connected: Boolean
    suspend fun awaitUnexpectedLoss(): OperationFailure
    suspend fun stop(): SessionStopOutcome
}


/** One foreground lease owns an already authenticated connection. Preparation
 * cannot play sound. Only an explicitly claimed handle receives a Ring/Stop.
 * A null warm Ring result proves no safety journal or PLAY write was started.
 */
internal interface PreparedTrackerLink : PreparedLinkResource {
    val observation: AuthenticatedObservation
    /** Fresh controller RSSI only; never the stored handshake advertisement. */
    suspend fun nearbySignal(): NearbySample?
    /** Read the existing owner-proved READY hint; this sends no radio command. */
    val programmableSoundCapability: ProgrammableSoundCapability
    /** Synchronous handoff marker prevents a new idle response after claim. */
    fun requestHandoff()
    suspend fun awaitInvalidation(): ReadyInvalidation
    suspend fun ring(
        settings: RingSettings,
        beforePlay: suspend () -> Unit,
        progress: (ConnectionPhase) -> Unit,
    ): RetainedRingStart?
    suspend fun stop(): SessionStopOutcome
}
