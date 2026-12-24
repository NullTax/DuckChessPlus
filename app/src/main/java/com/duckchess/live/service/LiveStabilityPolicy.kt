package com.duckchess.live.service

/**
 * Pure policies for keeping the live UI stable while capture and analysis reconcile.
 * The last accepted arrow snapshot remains visible through transient empty publications;
 * a real new analysis replaces it in one update.
 */
internal object LiveStabilityPolicy {
    fun <T> arrowsForPositionTransition(
        current: List<T>,
        incoming: List<T>,
        hasTrustedBoard: Boolean
    ): List<T> = if (hasTrustedBoard && current.isNotEmpty() && incoming.isEmpty()) {
        current
    } else {
        incoming
    }

    /** Automatic recovery requests coalesce; an explicit user sync may upgrade one. */
    fun shouldStartSync(pending: Boolean, manualRequest: Boolean): Boolean =
        !pending || manualRequest

    /** Expensive verification needs one wake-up at session entry, not on every frame. */
    fun shouldWakeVerification(newlyActive: Boolean): Boolean = newlyActive
}
