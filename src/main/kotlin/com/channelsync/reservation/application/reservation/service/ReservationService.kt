package com.channelsync.reservation.application.reservation.service

import com.channelsync.reservation.application.reservation.command.CancelReservationCommand
import com.channelsync.reservation.application.reservation.command.CreateReservationCommand
import com.channelsync.reservation.application.reservation.result.CreateReservationResult
import com.channelsync.reservation.application.reservation.result.ReservationView
import com.channelsync.reservation.domain.reservation.exception.InventoryRejectedException
import org.springframework.stereotype.Service

/**
 * Entry point of the reservation API, outside the transaction boundary.
 *
 * Each call runs one [ReservationTransactions] transaction, again when it was a deadlock victim
 * (rule 3). An inventory refusal reaches this class only after its transaction rolled back, and only
 * here is it turned into an answer (rule 7).
 */
@Service
class ReservationService(
    private val transactions: ReservationTransactions,
    private val deadlockRetry: DeadlockRetry,
) {
    fun create(command: CreateReservationCommand): CreateReservationResult =
        try {
            deadlockRetry.run { transactions.create(command) }
        } catch (refusal: InventoryRejectedException) {
            CreateReservationResult.Rejected(refusal.key, refusal.reason, refusal.stayDate)
        }

    fun cancel(command: CancelReservationCommand): ReservationView = deadlockRetry.run { transactions.cancel(command) }
}
