package com.channelsync.reservation.domain.reservation.model

/**
 * A room type an overbooked reservation could be moved to: a higher grade of the same property with a
 * room left on every night of the stay. [minAvailable] is the smallest remainder over those nights.
 */
data class ReassignmentCandidate(
    val roomTypeCode: String,
    val grade: Int,
    val minAvailable: Int,
)
