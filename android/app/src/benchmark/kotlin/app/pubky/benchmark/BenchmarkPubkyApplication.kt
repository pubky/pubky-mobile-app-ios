package app.pubky.benchmark

import android.content.Intent
import androidx.compose.runtime.Composable
import app.pubky.AppContainer
import app.pubky.PubkyApplication
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.debug.syntheticOrigin
import app.pubky.navigation.PubkyApp

/**
 * The benchmark build's application (named by `src/benchmark/AndroidManifest.xml`): the release app's shell over the synthetic
 * feed, without the real account, which would ask Pubky's services (`checkBenchmarkSyntheticFeed` finds none of it). Every run finds the same: nothing fails, nothing new arrives, and answers and pictures come at once and from the app itself.
 */
class BenchmarkPubkyApplication : PubkyApplication() {
    override fun createContainer(): AppContainer {
        val script = SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0, failReplyPages = emptySet(), failListPages = emptySet())
        val nexus = SyntheticNexus(origin = syntheticOrigin(cacheDir), latencyMillis = 0, script = script, withLongArticles = true)
        return AppContainer(syntheticHomeFeed(cacheDir, nexus))
    }

    /** Starts no account. */
    override fun onLaunch() = Unit

    @Composable
    override fun Content(intent: Intent) = PubkyApp(container)
}
