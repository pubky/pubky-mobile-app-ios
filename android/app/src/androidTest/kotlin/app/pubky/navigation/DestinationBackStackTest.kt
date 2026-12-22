package app.pubky.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.navigation.NavGraph
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.AppContainer
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Each destination keeps its own back stack: a screen opened inside Search is still there after a visit to Hot, and
 * selecting Search again while on it returns to Search's first screen. Only Home opens a second screen (a post, where the
 * build has a feed), so the test adds one to Search's graph itself; the app has no hook or route for it.
 */
@RunWith(AndroidJUnit4::class)
class DestinationBackStackTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun aDestinationKeepsItsStackAndReselectingReturnsToItsFirstScreen() {
        lateinit var navController: NavHostController
        compose.setContent {
            navController = rememberNavController()
            PubkyTheme { PubkyApp(container = AppContainer(), navController = navController) }
        }
        compose.runOnIdle { navController.addChildToSearch() }

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.runOnIdle { navController.navigate(CHILD_ROUTE) }
        compose.onNodeWithTag(CHILD_TAG).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsSelected()

        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_HOT).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_HOT).assertIsSelected()

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.onNodeWithTag(CHILD_TAG).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsSelected()

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        compose.onNodeWithTag(CHILD_TAG).assertDoesNotExist()

        compose.onNodeWithTag(TestTags.TAB_HOME).performClick()
        compose.onNodeWithTag(TestTags.HOME_APP_NAME).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_HOME).assertIsSelected()
    }

    private fun NavHostController.addChildToSearch() {
        val navigator = navigatorProvider.getNavigator(ComposeNavigator::class.java)
        val child = ComposeNavigator.Destination(navigator) {
            Box(Modifier.fillMaxSize().testTag(CHILD_TAG))
        }
        child.route = CHILD_ROUTE
        (graph.findNode(TopLevelDestination.Search.graphRoute) as NavGraph).addDestination(child)
    }

    private companion object {
        // Test-only: the screen exists only in this test, so its tag is not in app.pubky.ui.TestTags.
        const val CHILD_ROUTE = "search/testChild"
        const val CHILD_TAG = "test.searchChild"
    }
}
