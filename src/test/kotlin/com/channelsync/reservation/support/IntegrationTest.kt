package com.channelsync.reservation.support

import com.channelsync.reservation.TestcontainersConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

/** Largest number of requests a scenario sends at once: 100 pre-reserve requests on 10 rooms. */
const val MAX_CONCURRENT_REQUESTS = 100

/**
 * Connections left for the test itself while requests run, e.g. a transaction that holds a row lock
 * so that the requests under test have to wait.
 */
const val RESERVED_CONNECTIONS = 10

/**
 * Every concurrent request must get its own connection. With a smaller pool the requests queue at the
 * pool instead of contending on row locks, and a concurrency test passes without any contention.
 */
const val TEST_POOL_SIZE = MAX_CONCURRENT_REQUESTS + RESERVED_CONNECTIONS

/**
 * Upper bound for one statement on a test connection, lock waits included.
 *
 * A request that waits for a lock nobody releases ends here instead of outliving its test. A run that is
 * closed waits slightly longer than this for its workers, so a stuck worker is gone before the next test.
 */
const val TEST_STATEMENT_TIMEOUT_SECONDS = 20

/**
 * Integration test against the PostgreSQL container.
 *
 * All integration tests share this one annotation so that Spring caches a single context, and with it
 * a single container and a single connection pool.
 *
 * The polling scheduler of the outbox publisher is off: a test that publishes calls the publisher
 * itself, so that it decides when a poll happens and no poll runs in the middle of another test.
 *
 * The application listens on a random port so that scenario tests call the API over real HTTP: a
 * request that fails inside the application reaches the test as a 5xx response, which is what the
 * scenarios count, instead of as an exception thrown into the test thread.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.datasource.hikari.maximum-pool-size=$TEST_POOL_SIZE",
        "spring.datasource.hikari.connection-init-sql=SET statement_timeout = '${TEST_STATEMENT_TIMEOUT_SECONDS}s'",
        "reservation.outbox.publisher.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class, TestSupportConfiguration::class)
annotation class IntegrationTest
