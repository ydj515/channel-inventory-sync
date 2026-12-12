package com.channelsync.reservation.architecture

import com.lemonappdev.konsist.api.Konsist
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

private const val ROOT_PACKAGE = "com.channelsync.reservation"

/**
 * Production source rules checked against `src/main/kotlin`.
 *
 * Layer direction rules (presentation -> application -> domain <- infrastructure) are added
 * together with the first feature packages so that no rule runs against an empty layer.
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
}
