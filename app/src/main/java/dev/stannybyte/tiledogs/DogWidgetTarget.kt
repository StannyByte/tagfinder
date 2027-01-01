package dev.stannybyte.tiledogs

import java.util.Locale

/** Only immutable explicit PendingIntents generated from current, local dog metadata. */
internal data class DogWidgetTarget(
    val widgetId: Int,
    val dogId: String,
    val assignmentRevision: Long,
    val action: RingAction,
) {
    init {
        require(widgetId > 0)
        require(validDogId(dogId))
        require(assignmentRevision >= 0)
        require(action == RingAction.RING || action == RingAction.STOP)
    }

    fun uri() = "tiledogs-widget://command/$widgetId/$dogId/$assignmentRevision/${action.name.lowercase(Locale.ROOT)}"

    /** Revalidate the live binding/revision. A replaced or removed collar is
     * never operated on by a token rendered for its predecessor. */
    fun rejection(
        isOwnWidget: Boolean,
        currentlyBoundId: String?,
        currentAssignmentRevision: Long?,
    ): WidgetSubmitResult? = when {
        !isOwnWidget || currentlyBoundId == null || currentAssignmentRevision == null ->
            WidgetSubmitResult.NOT_FOUND
        currentlyBoundId != dogId || currentAssignmentRevision != assignmentRevision ->
            WidgetSubmitResult.STALE_ASSIGNMENT
        else -> null
    }

    companion object {
        private const val DOG_UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        private val dogIdPattern = Regex(DOG_UUID)
        private val uriPattern = Regex("tiledogs-widget://command/([1-9][0-9]*)/($DOG_UUID)/(0|[1-9][0-9]*)/(ring|stop)")

        fun validDogId(value: String): Boolean = dogIdPattern.matches(value)
        fun parse(uri: String?): DogWidgetTarget? {
            val match = uri?.let(uriPattern::matchEntire) ?: return null
            val (widget, dog, revision, action) = match.destructured
            return DogWidgetTarget(
                widget.toIntOrNull()?.takeIf { it > 0 } ?: return null,
                dog,
                revision.toLongOrNull()?.takeIf { it >= 0L } ?: return null,
                if (action == "ring") RingAction.RING else RingAction.STOP
            )
        }
    }
}

/** Foreground launch gates are intentionally distinct from command admission. */
internal object WidgetLaunchPolicy {
    fun autoStart(restored: Boolean, fromHistory: Boolean): Boolean = !restored && !fromHistory
    fun foreground(resumed: Boolean, closing: Boolean, unlocked: Boolean): Boolean =
        resumed && !closing && unlocked
}
