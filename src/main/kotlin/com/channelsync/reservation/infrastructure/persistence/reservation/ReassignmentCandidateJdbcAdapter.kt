package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.ReassignmentCandidatePort
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Reads the ledger without locking it: a candidate is a suggestion that the operator checks again
 * before assigning, so the lookup holds no room (rule 9).
 */
@Repository
class ReassignmentCandidateJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : ReassignmentCandidatePort {
    /**
     * A night without a ledger row has no room, so a type qualifies only with a row for every night
     * (`count(*)`) and a room left on the worst of them (`min(total - sold) > 0`).
     */
    override fun candidates(
        roomTypeCode: String,
        checkIn: LocalDate,
        checkOut: LocalDate,
    ): List<ReassignmentCandidate> =
        jdbcClient
            .sql(
                """
                SELECT rt.code, rt.grade, min(i.total - i.sold) AS min_available
                  FROM room_type booked
                  JOIN room_type rt ON rt.property_id = booked.property_id AND rt.grade > booked.grade
                  JOIN room_inventory i
                    ON i.room_type_id = rt.id AND i.stay_date >= :checkIn AND i.stay_date < :checkOut
                 WHERE booked.code = :roomTypeCode
                 GROUP BY rt.id, rt.code, rt.grade
                HAVING count(*) = :nights AND min(i.total - i.sold) > 0
                 ORDER BY rt.grade, rt.code
                """.trimIndent(),
            ).param("roomTypeCode", roomTypeCode)
            .param("checkIn", checkIn)
            .param("checkOut", checkOut)
            .param("nights", ChronoUnit.DAYS.between(checkIn, checkOut))
            .query { rs, _ ->
                ReassignmentCandidate(
                    roomTypeCode = rs.getString("code"),
                    grade = rs.getInt("grade"),
                    minAvailable = rs.getInt("min_available"),
                )
            }.list()
}
