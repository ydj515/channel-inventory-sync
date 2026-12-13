package com.channelsync.reservation.application.reservation.port.out

import com.channelsync.reservation.domain.reservation.model.ChannelType
import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import com.channelsync.reservation.domain.reservation.model.ReservationKey
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.domain.reservation.model.RoomStay
import java.time.Instant
import java.time.LocalDate

/** Registered channels and room types, read to validate a request before the entry pattern. */
interface ReferenceDataPort {
    /** Type of the channel, or `null` when the code is not registered. */
    fun channelType(channelCode: String): ChannelType?

    /** Id of the room type, or `null` when the code is not registered. */
    fun roomTypeId(roomTypeCode: String): Long?
}

/** A reservation row locked with FOR UPDATE by the current transaction. */
data class LockedReservation(
    val id: Long,
    val status: ReservationStatus,
    val payloadHash: String?,
    val roomTypeId: Long?,
    val roomStay: RoomStay?,
)

/** Reservation key rows and their stay dates. All writes go through JdbcClient (rule 8). */
interface ReservationPort {
    /**
     * Inserts the key as a confirmed reservation unless the key exists (rule 1).
     *
     * Waits while another transaction holds an uncommitted insert of the same key.
     *
     * @return the new reservation id, or `null` when the key already exists
     */
    fun insertConfirmed(
        key: ReservationKey,
        roomStay: RoomStay,
        roomTypeId: Long,
        receivedAt: Instant,
    ): Long?

    /** Inserts the key as cancelled-before-create unless it exists. Same contract as [insertConfirmed]. */
    fun insertCancelledBeforeCreate(
        key: ReservationKey,
        receivedAt: Instant,
    ): Long?

    /**
     * Locks the existing row of [key] with FOR UPDATE.
     *
     * Only called after an insert of the key returned no row, so the row exists: reservation rows are
     * never deleted (rule 6).
     */
    fun lock(key: ReservationKey): LockedReservation

    fun markCancelled(reservationId: Long)

    /** Records each date with the inventory version its deduction returned. */
    fun recordDeductions(
        reservationId: Long,
        deductions: List<InventoryChange>,
    )

    /** Records dates that were not deducted because they are not open; a cancel leaves them alone (rule 4). */
    fun recordNotDeducted(
        reservationId: Long,
        stayDates: List<LocalDate>,
    )

    /**
     * Marks the reservation as overbooked with the detection time, read from `clock_timestamp()` so that
     * it comes after the lock waits of the transaction. Internal only (rule 11).
     */
    fun markOverbooked(reservationId: Long)

    /** Dates whose inventory was deducted for the reservation, ascending. A cancel restores exactly these. */
    fun deductedDates(reservationId: Long): List<LocalDate>
}

/** The per-date inventory ledger. Callers lock rows in ascending date order (rule 3). */
interface InventoryPort {
    /** Takes one room if one is left; `null` when the date is sold out or not open (rule 4). */
    fun deductIfAvailable(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange?

    /** Whether the date has a ledger row. Asked only after a deduction failed, to tell the reason apart. */
    fun isOpen(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): Boolean

    /**
     * Takes one room whether or not one is left, for a notify channel whose sale is already final; the
     * remainder may go below zero (rule 4). `null` when the date is not open.
     */
    fun deduct(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange?

    /** Gives back one room of a date that was deducted before. */
    fun restore(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange
}

/** Outbox rows written in the transaction that changed the inventory. */
interface OutboxPort {
    /** Writes one snapshot delivery row per registered channel for each change (rule 9). */
    fun recordSnapshots(
        roomTypeId: Long,
        changes: List<InventoryChange>,
    )

    /**
     * Writes the one `OVERBOOKING_DETECTED` alert of a reservation that [ReservationPort.markOverbooked]
     * marked, listing every detected date. The fields fixed at detection are written now; reassignment
     * candidates are looked up when the alert is published (rule 9).
     */
    fun recordOverbookingAlert(
        reservationId: Long,
        dates: List<DetectedDate>,
    )
}
