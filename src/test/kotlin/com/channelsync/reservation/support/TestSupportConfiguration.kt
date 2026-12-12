package com.channelsync.reservation.support

import com.zaxxer.hikari.HikariDataSource
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import javax.sql.DataSource

@TestConfiguration(proxyBeanMethods = false)
class TestSupportConfiguration {
    @Bean
    fun databaseFixture(jdbcClient: JdbcClient): DatabaseFixture = DatabaseFixture(jdbcClient)

    @Bean
    fun lockWaitProbe(jdbcClient: JdbcClient): LockWaitProbe = LockWaitProbe(jdbcClient)

    @Bean
    fun concurrentRequestRunner(dataSource: DataSource): ConcurrentRequestRunner =
        ConcurrentRequestRunner(dataSource.unwrap(HikariDataSource::class.java))
}
