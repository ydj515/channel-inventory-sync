package com.channelsync.reservation

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

const val POSTGRES_IMAGE = "postgres:17.9-alpine"

/**
 * PostgreSQL defaults to 100 connections, fewer than the test pool that serves 100 requests at once.
 * The limit leaves room for that pool and for ad-hoc connections opened next to it.
 */
const val POSTGRES_MAX_CONNECTIONS = 200

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {
    @Bean
    @ServiceConnection
    fun postgresContainer(): PostgreSQLContainer =
        PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE))
            // Replaces the image default "postgres -c fsync=off", so fsync=off is repeated here.
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=$POSTGRES_MAX_CONNECTIONS")
}
