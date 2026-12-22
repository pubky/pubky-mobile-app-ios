package app.pubky.benchmark

import app.pubky.AppContainer
import app.pubky.PubkyApplication
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.debug.syntheticOrigin

/**
 * The benchmark build's application (named by `src/benchmark/AndroidManifest.xml`): the release app, with Home reading the synthetic
 * feed. Every run finds the same: nothing fails, nothing new arrives, and answers and pictures come at once and from the app itself.
 */
class BenchmarkPubkyApplication : PubkyApplication() {
    override fun createContainer(): AppContainer {
        val script = SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0, failReplyPages = emptySet(), failListPages = emptySet())
        val nexus = SyntheticNexus(origin = syntheticOrigin(cacheDir), latencyMillis = 0, script = script, withLongArticles = true)
        return AppContainer(syntheticHomeFeed(cacheDir, nexus))
    }
}
