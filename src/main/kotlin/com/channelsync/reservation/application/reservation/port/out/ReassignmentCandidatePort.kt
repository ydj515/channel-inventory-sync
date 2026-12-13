package com.channelsync.reservation.application.reservation.port.out

import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import java.time.LocalDate

/** Room types an ops alert suggests for an overbooked reservation (docs/api-contract.md, "오버부킹 알림"). */
interface ReassignmentCandidatePort {
    /**
     * Higher grades of the property of [roomTypeCode] that have a room left on every night from
     * [checkIn] up to, but not including, [checkOut], lowest grade first. Empty when there is none.
     *
     * Only reads the ledger: no room is held for a candidate.
     */
    fun candidates(
        roomTypeCode: String,
        checkIn: LocalDate,
        checkOut: LocalDate,
    ): List<ReassignmentCandidate>
}
