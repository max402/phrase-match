package dev.phrasematch.android.contract

import java.io.FileNotFoundException

/** Loads the repository's shared contract fixtures (contract/fixtures and
 *  everything below it) from the JVM test resources, where the Android build
 *  wires the fixture directory in as a resource root. Every wire test goes
 *  through this loader so all clients decode the very same bytes. */
object FixtureLoader {

    fun bytes(path: String): ByteArray {
        val normalized = path.trimStart('/')
        val stream = javaClass.classLoader.getResourceAsStream(normalized)
            ?: throw FileNotFoundException("fixture not found on the test resources: $normalized")
        return stream.use { it.readBytes() }
    }

    fun text(path: String): String = bytes(path).toString(Charsets.UTF_8)
}