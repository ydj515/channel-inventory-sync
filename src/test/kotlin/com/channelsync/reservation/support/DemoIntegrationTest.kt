package com.channelsync.reservation.support

import com.channelsync.reservation.TestcontainersConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

/**
 * Integration test of the scenario console (task 08): the application with `reservation.demo.enabled`
 * on, as `mise run dev` runs it.
 *
 * A context of its own, with a container of its own: the demo beans replace the logging channel adapter,
 * which the shared [IntegrationTest] context must keep replaced by its fakes. [TestSupportConfiguration]
 * is not imported for that reason, so the fakes do not hide the adapter under test either.
 *
 * The console sends its requests over HTTP to the port the application listens on, so the application
 * runs on a random port. The polling scheduler is off and tests poll by hand, as in [IntegrationTest].
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "reservation.demo.enabled=true",
        "reservation.outbox.publisher.enabled=false",
        "spring.datasource.hikari.connection-init-sql=SET statement_timeout = '${TEST_STATEMENT_TIMEOUT_SECONDS}s'",
    ],
)
@Import(TestcontainersConfiguration::class)
annotation class DemoIntegrationTest
