package com.channelsync.reservation.domain.reservation.model

import java.security.MessageDigest
import java.time.LocalDate

/** Room type and dates of a reservation, as stored with it and returned in responses. */
data class RoomStay(
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
) {
    /**
     * SHA-256 of the normalized payload, as 64 lowercase hex digits. Only used to tell a replay from
     * a different request under the same key (rule 2).
     *
     * Normalized form: the three fields in a fixed order, separated by `|`, dates in ISO-8601. The
     * order of fields in the request body therefore does not change the hash.
     */
    fun payloadHash(): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest("$roomTypeCode|$checkIn|$checkOut".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        fun of(
            roomTypeCode: String,
            range: StayRange,
        ): RoomStay = RoomStay(roomTypeCode, range.checkIn, range.checkOut)
    }
}
