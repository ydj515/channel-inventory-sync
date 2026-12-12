package com.channelsync.reservation

import org.springframework.boot.fromApplication
import org.springframework.boot.with

fun main(args: Array<String>) {
    fromApplication<ReservationApplication>()
        .with(TestcontainersConfiguration::class)
        .run(*args)
}
