package com.channelsync.reservation.support

import com.zaxxer.hikari.HikariDataSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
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

    @Bean
    fun deadlockInjector(jdbcClient: JdbcClient): DeadlockInjector = DeadlockInjector(jdbcClient)

    /** Takes the place of the logging adapter, so that tests see what the publisher sent. */
    @Bean
    @Primary
    fun fakeChannelReceiver(): FakeChannelReceiver = FakeChannelReceiver()

    @Bean
    @Primary
    fun fakeOpsAlertReceiver(): FakeOpsAlertReceiver = FakeOpsAlertReceiver()

    companion object {
        /** Static, so that the post-processor exists before the beans it wraps are created. */
        @Bean
        @JvmStatic
        fun deadlockInjectingPostProcessor(injector: ObjectProvider<DeadlockInjector>): BeanPostProcessor =
            DeadlockInjectingPostProcessor(injector)
    }
}
