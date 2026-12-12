package com.channelsync.reservation.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.architecture.KoArchitectureCreator.assertArchitecture
import com.lemonappdev.konsist.api.architecture.Layer
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

private const val ROOT_PACKAGE = "com.channelsync.reservation"

/**
 * Production source rules checked against `src/main/kotlin`.
 *
 * Layer direction follows the layered-clean profile of the dev-standards: presentation -> application
 * -> domain, infrastructure -> application and domain, config assembles all of them.
 */
class ArchitectureKonsistTest {
    // An explicit directory avoids Konsist resolving the parent repository as the project root.
    private val scope = Konsist.scopeFromExternalDirectory(System.getProperty("architecture.sources"))

    @Test
    fun `production sources exist and stay inside the root package`() {
        assertTrue(scope.files.isNotEmpty(), "No production Kotlin sources found")

        val outside =
            scope.files
                .filterNot { it.packagee?.name?.startsWith(ROOT_PACKAGE) == true }
                .map { it.path }
        assertTrue(outside.isEmpty(), "Files outside $ROOT_PACKAGE: $outside")
    }

    @Test
    fun `layers depend only on the layers inside them`() {
        scope.assertArchitecture {
            val presentation = Layer("Presentation", "$ROOT_PACKAGE.presentation..")
            val application = Layer("Application", "$ROOT_PACKAGE.application..")
            val domain = Layer("Domain", "$ROOT_PACKAGE.domain..")
            val infrastructure = Layer("Infrastructure", "$ROOT_PACKAGE.infrastructure..")
            val config = Layer("Config", "$ROOT_PACKAGE.config..")

            presentation.dependsOn(application, domain)
            application.dependsOn(domain)
            domain.dependsOnNothing()
            infrastructure.dependsOn(application, domain)
            config.dependsOn(presentation, application, domain, infrastructure)
        }
    }

    /**
     * Rule 10: write transactions run in READ COMMITTED whatever the database default is. A waiter on an
     * uncommitted key reads the committed row after the wait; REPEATABLE READ would end it with 40001.
     */
    @Test
    fun `transactions declare READ COMMITTED instead of relying on the database default`() {
        val transactional =
            scope.functions().filter { it.hasAnnotationWithName("Transactional") } +
                scope.classes().filter { it.hasAnnotationWithName("Transactional") }
        assertTrue(transactional.isNotEmpty(), "No @Transactional declarations found")

        val undeclared =
            transactional
                .filterNot { declaration ->
                    declaration.annotations
                        .single { it.name == "Transactional" }
                        .text
                        .contains("isolation = Isolation.READ_COMMITTED")
                }.map { it.name }
        assertTrue(undeclared.isEmpty(), "@Transactional without READ_COMMITTED: $undeclared")
    }
}
