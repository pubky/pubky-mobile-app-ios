package app.pubky

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppContainerTest {
    @Test
    fun homeShowsTheAppNameResource() {
        assertEquals(R.string.app_name, AppContainer().homeUiState().titleRes)
    }

    @Test
    fun aBuildWithoutAFeedHasNoReaderAndNoCache() {
        val container = AppContainer()
        assertNull(container.homeReader)
        assertNull(container.nexusCache)
    }

    @Suppress("DEPRECATION") // The pre-API 35 levels are still sent to the older releases the app supports.
    @Test
    fun theCacheMemoryIsTrimmedWhenTheSystemNeedsMemoryNotWhenTheScreenGoesAway() {
        assertFalse(AppContainer.trimsNexusMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertFalse(AppContainer.trimsNexusMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertTrue(AppContainer.trimsNexusMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(AppContainer.trimsNexusMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(AppContainer.trimsNexusMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertTrue(AppContainer.trimsNexusMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }
}
