package dev.phrasematch.android

import dev.phrasematch.android.app.MainViewModel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapTest {

    @Test
    fun applicationIdMatchesBuildType() {
        // The shared JVM test source set runs against both build types: only
        // Debug carries the applicationIdSuffix.
        val expected =
            if (BuildConfig.DEBUG) "dev.phrasematch.android.debug" else "dev.phrasematch.android"
        assertEquals(expected, BuildConfig.APPLICATION_ID)
    }

    @Test
    fun contractFixturesAreReadableAsJvmTestResources() {
        val fixtures = listOf(
            "wire/lookup-request.json",
            "wire/history-page.json",
            "wire/error.json",
            "seed/dirty-laundry.json",
            "seed/tighten-screws.json",
            "fake/make-mountain.json",
        )
        for (path in fixtures) {
            val stream = javaClass.classLoader.getResourceAsStream(path)
            assertNotNull("fixture $path missing from JVM test resources", stream)
            val bytes = stream.use { it.readBytes() }
            assertTrue("fixture $path is empty", bytes.isNotEmpty())
        }
    }

    @Test
    fun mainViewModelExposesLookupInputAsStateFlow() = runTest {
        val viewModel = MainViewModel()
        assertEquals("", viewModel.lookupInput.value)
        viewModel.updateLookupInput("tighten the screws")
        assertEquals("tighten the screws", viewModel.lookupInput.value)
    }
}
