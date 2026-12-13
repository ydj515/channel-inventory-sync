package com.channelsync.reservation.presentation.ops

import com.channelsync.reservation.application.ops.result.AlertView
import com.channelsync.reservation.application.ops.result.SyncState
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The alerts of one stay of one room type: the reservations an operator moves together, and the rooms
 * they can go to. Reservations of the same stay and room type get the same candidates, so the screen
 * decides once per group instead of once per alert.
 */
data class AlertGroup(
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val open: List<AlertView>,
    val cancelled: List<AlertView>,
    val candidates: List<ReassignmentCandidate>,
    /** Channels that still sell an oversold date of the group, as no snapshot with no room left reached them. */
    val pendingChannels: List<String>,
    /** Whether a date of the group was not opened, so there is no ledger row to stop selling. */
    val notOpen: Boolean,
    val latestDetectedAt: Instant,
) {
    val nights: Long get() = ChronoUnit.DAYS.between(checkIn, checkOut)

    /** Reservations still to move. */
    val needed: Int get() = open.size

    /** Rooms the candidates have on every night of the stay. Different room types do not share rooms. */
    val capacity: Int get() = candidates.sumOf { it.minAvailable }

    val covered: Boolean get() = capacity >= needed
}

/** What the top of the ops screen tells: how many reservations to move, and what still needs a look. */
data class AlertSummary(
    val openReservations: Int,
    val stays: Int,
    val staysShortOfCandidates: Int,
    val pendingChannels: List<String>,
)

/** Groups [alerts] by room type and stay: the groups with reservations to move first, newest detection first. */
fun alertGroups(alerts: List<AlertView>): List<AlertGroup> =
    alerts
        .groupBy { Triple(it.roomTypeCode, it.checkIn, it.checkOut) }
        .map { (key, members) ->
            val (cancelled, open) = members.partition { it.status == ReservationStatus.CANCELLED }
            val dates = open.flatMap { it.dates }
            AlertGroup(
                roomTypeCode = key.first,
                checkIn = key.second,
                checkOut = key.third,
                open = open,
                cancelled = cancelled,
                candidates = open.firstOrNull()?.candidates.orEmpty(),
                pendingChannels =
                    dates
                        .flatMap { it.channels }
                        .filter { it.state == SyncState.PENDING }
                        .map { it.channelCode }
                        .distinct()
                        .sorted(),
                notOpen = dates.any { it.kind == DetectionKind.INVENTORY_NOT_OPEN },
                latestDetectedAt = members.maxOf { it.detectedAt },
            )
        }.sortedWith(compareByDescending<AlertGroup> { it.needed > 0 }.thenByDescending { it.latestDetectedAt })

fun alertSummary(groups: List<AlertGroup>): AlertSummary {
    val active = groups.filter { it.needed > 0 }
    return AlertSummary(
        openReservations = active.sumOf { it.needed },
        stays = active.size,
        staysShortOfCandidates = active.count { !it.covered },
        pendingChannels = active.flatMap { it.pendingChannels }.distinct().sorted(),
    )
}
