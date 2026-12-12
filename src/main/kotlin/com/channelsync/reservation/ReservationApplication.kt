package com.channelsync.reservation

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ReservationApplication

// Runs once at startup, so copying args for the vararg call has no runtime cost worth avoiding.
@Suppress("SpreadOperator")
fun main(args: Array<String>) {
    runApplication<ReservationApplication>(*args)
}
