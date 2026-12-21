package app.pubky

import org.junit.Assert.assertEquals
import org.junit.Test

class AppContainerTest {
    @Test
    fun homeShowsTheAppNameResource() {
        assertEquals(R.string.app_name, AppContainer().homeUiState().titleRes)
    }
}
