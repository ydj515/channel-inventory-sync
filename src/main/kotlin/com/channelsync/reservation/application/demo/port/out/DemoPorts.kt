package com.channelsync.reservation.application.demo.port.out

import com.channelsync.reservation.application.demo.result.ApiReply
import com.channelsync.reservation.application.demo.result.DemoInventory
import com.channelsync.reservation.application.demo.result.DemoReservation
import com.channelsync.reservation.application.demo.result.OutboxRows
import com.channelsync.reservation.application.demo.result.ReservationFacts
import java.time.LocalDate

/** Demo data of the console: the seed and the lookups that pick what a scenario works on. */
interface DemoDataPort {
    /**
     * Inserts the property, room types, channels and the inventory of [from] to [to] that are not there yet.
     * Rows that exist stay as they are: nothing is updated or deleted (rule 6).
     */
    fun seed(
        from: LocalDate,
        to: LocalDate,
    )

    /** The earliest date of [from] to [to] whose [roomTypeCode] row was never changed (version 0), or `null`. */
    fun unusedDate(
        roomTypeCode: String,
        from: LocalDate,
        to: LocalDate,
    ): LocalDate?

    /** The oversold date of [roomTypeCode] of the reservation detected last, while it is still oversold. */
    fun latestOversoldDate(roomTypeCode: String): LocalDate?

    /** The confirmed overbooked reservation of [roomTypeCode] detected last, or `null` when there is none. */
    fun latestOverbookedReservation(roomTypeCode: String): DemoReservation?

    /** The ledger row of [roomTypeCode] on [stayDate], or `null` when the night is not open. */
    fun inventory(
        roomTypeCode: String,
        stayDate: LocalDate,
    ): DemoInventory?

    /** Rows stored under the reservation numbers [channelReservationIds], with their deduction of [stayDate]. */
    fun reservationFacts(
        stayDate: LocalDate,
        channelReservationIds: Collection<String>,
    ): List<ReservationFacts>
}

/** The reservation API of this application, called over HTTP as a channel calls it. */
interface ReservationApiPort {
    fun create(
        channelCode: String,
        channelReservationId: String,
        roomTypeCode: String,
        checkIn: LocalDate,
        checkOut: LocalDate,
    ): ApiReply

    fun cancel(
        channelCode: String,
        channelReservationId: String,
    ): ApiReply
}

/** Per-channel failure of snapshot deliveries, to show that a failed delivery is retried until it lands. */
interface ChannelFaultPort {
    fun setFailing(
        channelCode: String,
        failing: Boolean,
    )

    fun failingChannels(): Set<String>
}

/** The outbox rows of the night the console changed last, for the outbox panel. Read only. */
interface DemoOutboxPort {
    /**
     * Every row of the night of the newest inventory snapshot of [roomTypeCode], newest first: the snapshots
     * of that night and the ops alerts of reservations that stay on it. One statement, so that the counts
     * and the rows are of the same moment.
     */
    fun rowsOfLatestNight(roomTypeCode: String): OutboxRows
}
