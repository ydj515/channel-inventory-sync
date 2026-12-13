package com.channelsync.reservation.config

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.service.DemoConsoleService
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Seeds the demo data once the application started, when the scenario console is on. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class DemoConfiguration {
    @Bean
    fun demoSeedOnStartup(console: DemoConsoleService): ApplicationRunner =
        ApplicationRunner {
            val range = console.seed()
            log.info("Scenario console on: demo data seeded for {} to {}, open /demo", range.from, range.to)
        }

    private companion object {
        private val log = LoggerFactory.getLogger(DemoConfiguration::class.java)
    }
}
