package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.ReassignmentCandidatePort
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import org.springframework.stereotype.Repository
import java.time.LocalDate

private const val NOT_IMPLEMENTED = "Reassignment candidates are not implemented yet"

@Repository
class ReassignmentCandidateJdbcAdapter : ReassignmentCandidatePort {
    override fun candidates(
        roomTypeCode: String,
        checkIn: LocalDate,
        checkOut: LocalDate,
    ): List<ReassignmentCandidate> = throw UnsupportedOperationException(NOT_IMPLEMENTED)
}
