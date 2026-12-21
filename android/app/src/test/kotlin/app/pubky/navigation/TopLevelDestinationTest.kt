package app.pubky.navigation

import app.pubky.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TopLevelDestinationTest {
    @Test
    fun destinationsFollowTheIphoneBottomBarOrderAndStartAtHome() {
        assertEquals(
            listOf(
                R.string.destination_home,
                R.string.destination_search,
                R.string.destination_hot,
                R.string.destination_collections,
                R.string.destination_settings,
                R.string.destination_profile,
            ),
            TopLevelDestination.entries.map { it.labelRes },
        )
        assertEquals(TopLevelDestination.Home, TopLevelDestination.Start)
    }

    @Test
    fun aScreenBelongsToTheDestinationWhoseGraphHoldsIt() {
        val hot = TopLevelDestination.Hot
        assertEquals(hot, TopLevelDestination.containing(sequenceOf(hot.startRoute, hot.graphRoute, null)))
        assertNull(TopLevelDestination.containing(sequenceOf("elsewhere", null)))
    }
}
