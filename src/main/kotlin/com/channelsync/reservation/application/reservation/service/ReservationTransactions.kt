package com.channelsync.reservation.application.reservation.service

import com.channelsync.reservation.application.reservation.command.CancelReservationCommand
import com.channelsync.reservation.application.reservation.command.CreateReservationCommand
import com.channelsync.reservation.application.reservation.port.out.InventoryPort
import com.channelsync.reservation.application.reservation.port.out.LockedReservation
import com.channelsync.reservation.application.reservation.port.out.OutboxPort
import com.channelsync.reservation.application.reservation.port.out.ReferenceDataPort
import com.channelsync.reservation.application.reservation.port.out.ReservationPort
import com.channelsync.reservation.application.reservation.result.CreateReservationResult
import com.channelsync.reservation.application.reservation.result.ReservationView
import com.channelsync.reservation.domain.reservation.exception.InvalidReservationRequestException
import com.channelsync.reservation.domain.reservation.exception.InventoryRejectedException
import com.channelsync.reservation.domain.reservation.exception.InventoryRejection
import com.channelsync.reservation.domain.reservation.exception.RequestViolation
import com.channelsync.reservation.domain.reservation.exception.UnknownChannelException
import com.channelsync.reservation.domain.reservation.model.ChannelReservationId
import com.channelsync.reservation.domain.reservation.model.ChannelType
import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import com.channelsync.reservation.domain.reservation.model.ReservationKey
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.domain.reservation.model.RoomStay
import com.channelsync.reservation.domain.reservation.model.StayLimits
import com.channelsync.reservation.domain.reservation.model.StayRange
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

/**
 * Create and cancel of a reservation key, one transaction per call. Both run the same entry pattern
 * (rule 1) and decide by the state of the key first (rule 2). Callers go through [ReservationService],
 * which retries a deadlocked call and turns an inventory refusal into an answer outside this boundary.
 *
 * Each call is one READ COMMITTED transaction (rule 10) that locks the key row, then inventory rows in
 * ascending date order, then writes the outbox (rule 3). The isolation level is set here rather than
 * left to the database default: a waiter on an uncommitted key must read the committed row after the
 * wait, which REPEATABLE READ would refuse with a serialization failure. Request validation happens
 * before the entry pattern, so a refused request leaves no key row.
 */
@Service
class ReservationTransactions(
    private val referenceData: ReferenceDataPort,
    private val reservations: ReservationPort,
    private val inventory: InventoryPort,
    private val outbox: OutboxPort,
    private val stayLimits: StayLimits,
) {
    /**
     * @throws InvalidReservationRequestException when the request is invalid in itself
     * @throws UnknownChannelException when the channel is not registered
     * @throws InventoryRejectedException when a date is sold out or not open; the whole transaction rolls back
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun create(command: CreateReservationCommand): CreateReservationResult {
        val key = ReservationKey(command.channelCode, ChannelReservationId.of(command.channelReservationId))
        val stayRange = StayRange.of(command.checkIn, command.checkOut, stayLimits)
        val roomStay = RoomStay.of(command.roomTypeCode, stayRange)
        val channelType = requireChannel(command.channelCode)
        val roomTypeId =
            referenceData.roomTypeId(command.roomTypeCode)
                ?: throw InvalidReservationRequestException(
                    RequestViolation.UNKNOWN_ROOM_TYPE,
                    "Room type ${command.roomTypeCode} is not registered",
                )

        val reservationId = reservations.insertConfirmed(key, roomStay, roomTypeId, command.receivedAt)
        if (reservationId != null) {
            deduct(key, channelType, reservationId, roomTypeId, stayRange)
            return CreateReservationResult.Confirmed(ReservationView(key, ReservationStatus.CONFIRMED, roomStay))
        }

        val existing = reservations.lock(key)
        val view = existing.toView(key)
        return when (existing.status) {
            ReservationStatus.CANCELLED, ReservationStatus.CANCELLED_BEFORE_CREATE -> {
                CreateReservationResult.AlreadyCancelled(view)
            }

            ReservationStatus.CONFIRMED -> {
                if (existing.payloadHash == roomStay.payloadHash()) {
                    CreateReservationResult.Confirmed(view)
                } else {
                    CreateReservationResult.PayloadMismatch(view)
                }
            }
        }
    }

    /**
     * Cancels the key. Cancelling a key that has no reservation yet records it as cancelled-before-create,
     * so that a create arriving later is refused.
     *
     * @return the cancelled reservation; the same for every repeated cancel of the key
     * @throws InvalidReservationRequestException when the reservation number is invalid
     * @throws UnknownChannelException when the channel is not registered
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun cancel(command: CancelReservationCommand): ReservationView {
        val key = ReservationKey(command.channelCode, ChannelReservationId.of(command.channelReservationId))
        requireChannel(command.channelCode)

        if (reservations.insertCancelledBeforeCreate(key, command.receivedAt) != null) {
            return ReservationView(key, ReservationStatus.CANCELLED_BEFORE_CREATE, roomStay = null)
        }

        val existing = reservations.lock(key)
        val status =
            if (existing.status == ReservationStatus.CONFIRMED) {
                reservations.markCancelled(existing.id)
                restore(existing)
                ReservationStatus.CANCELLED
            } else {
                existing.status
            }
        return ReservationView(key, status, existing.roomStay)
    }

    private fun requireChannel(channelCode: String): ChannelType =
        referenceData.channelType(channelCode) ?: throw UnknownChannelException(channelCode)

    /** The channel type is read here and nowhere else: only the deduction differs between the two. */
    private fun deduct(
        key: ReservationKey,
        channelType: ChannelType,
        reservationId: Long,
        roomTypeId: Long,
        stayRange: StayRange,
    ) {
        when (channelType) {
            ChannelType.PRE_RESERVE -> deductOrRefuse(key, reservationId, roomTypeId, stayRange)
            ChannelType.NOTIFY -> deductAndDetect(reservationId, roomTypeId, stayRange)
        }
    }

    /**
     * Deducts one room per night in ascending date order (rule 3) and stops at the first night that has
     * none. Only then is the ledger asked whether that night exists, so a confirmation costs no extra
     * query (rule 4).
     */
    private fun deductOrRefuse(
        key: ReservationKey,
        reservationId: Long,
        roomTypeId: Long,
        stayRange: StayRange,
    ) {
        val changes =
            stayRange.dates().map { stayDate ->
                inventory.deductIfAvailable(roomTypeId, stayDate)
                    ?: throw InventoryRejectedException(key, rejection(roomTypeId, stayDate), stayDate)
            }
        reservations.recordDeductions(reservationId, changes)
        outbox.recordSnapshots(roomTypeId, changes)
    }

    /**
     * A notify channel has already sold the room, so every night is taken in ascending date order
     * (rule 3) without a condition. A night whose update returned a negative remainder is oversold; a
     * night without a ledger row is skipped and recorded as not deducted. Either one is detected, and
     * the reservation gets one alert that lists every detected night (rule 4). Snapshots carry the
     * remainder clamped at zero.
     */
    private fun deductAndDetect(
        reservationId: Long,
        roomTypeId: Long,
        stayRange: StayRange,
    ) {
        val changes = mutableListOf<InventoryChange>()
        val detected = mutableListOf<DetectedDate>()
        stayRange.dates().forEach { stayDate ->
            val change = inventory.deduct(roomTypeId, stayDate)
            if (change == null) {
                detected += DetectedDate.notOpen(stayDate)
            } else {
                changes += change
                DetectedDate.oversold(change)?.let { detected += it }
            }
        }
        reservations.recordDeductions(reservationId, changes)
        reservations.recordNotDeducted(
            reservationId,
            detected.filter { it.kind == DetectionKind.INVENTORY_NOT_OPEN }.map { it.stayDate },
        )
        outbox.recordSnapshots(roomTypeId, changes)
        if (detected.isNotEmpty()) {
            reservations.markOverbooked(reservationId)
            outbox.recordOverbookingAlert(reservationId, detected)
        }
    }

    private fun rejection(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryRejection =
        if (inventory.isOpen(roomTypeId, stayDate)) {
            InventoryRejection.SOLD_OUT
        } else {
            InventoryRejection.INVENTORY_NOT_OPEN
        }

    private fun restore(reservation: LockedReservation) {
        val roomTypeId =
            checkNotNull(reservation.roomTypeId) { "Confirmed reservation ${reservation.id} has no room type" }
        val changes = reservations.deductedDates(reservation.id).map { inventory.restore(roomTypeId, it) }
        outbox.recordSnapshots(roomTypeId, changes)
    }

    private fun LockedReservation.toView(key: ReservationKey): ReservationView = ReservationView(key, status, roomStay)
}
