package com.channelsync.reservation.application.demo

/**
 * Turns the scenario console of task 08 on. Off by default; `mise run dev` turns it on.
 *
 * Every bean of the console is conditional on it, so an application that does not ask for the console
 * has no page that sends write requests and no switch that makes a channel fail.
 */
const val DEMO_ENABLED_PROPERTY = "reservation.demo.enabled"

/** Room type the scenarios book: 2 rooms per night, so a handful of requests oversells a date. */
const val DEMO_ROOM_TYPE = "GN-DLX-DBL"

/** Days the seed opens from today of the property: the days the ops screen's grid shows. */
const val DEMO_DAYS = 14

const val DIRECT = "DIRECT"
const val PARTNER = "PARTNER"
const val OTA_A = "OTA_A"
const val OTA_B = "OTA_B"

/** Channels of the seed, pre-reserve first. */
val DEMO_CHANNELS: List<String> = listOf(DIRECT, PARTNER, OTA_A, OTA_B)
