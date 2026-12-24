package app.pubky

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.Composable
import app.pubky.account.AccountGraph
import app.pubky.account.AccountShell
import app.pubky.account.RealAccount
import app.pubky.attachments.AttachmentScratch
import app.pubky.rustadapter.PubkyCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Owns the app's single [AppContainer] and its real account for the life of the process. The minified and release builds use this one as it
 * is. It is open for the debug build's application (`src/debug/`) and the benchmark build's (`src/benchmark/`), which hand the container the
 * synthetic feed and show that: the debug build unless a launch asks for the real account, the benchmark build always.
 */
open class PubkyApplication : Application() {
    val container: AppContainer by lazy { createContainer() }

    /** The container this build runs with. Called once, on first use of [container]. */
    protected open fun createContainer(): AppContainer = AppContainer()

    /** Null until an account is started, and then kept: its cache is the one over its files. Main thread only, as is [account]. */
    private var real: RealAccount? = null

    /** The process's one, kept while activities come and go. */
    private var account: AccountGraph? = null

    /** Builds and starts a graph of the real account, over the one [RealAccount] of the process. The caller keeps it. */
    protected open fun startRealAccount(scope: CoroutineScope): AccountGraph {
        val real = real ?: RealAccount(this).also { real = it }
        return real.start(container, scope)
    }

    /**
     * An activity is being created, and reads its intent and shows [Content] after this. The first one of the process starts the account,
     * whose engine then restores what is saved. The scope is never cancelled.
     */
    open fun onLaunch() {
        if (account == null) account = startRealAccount(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    }

    /** What the activity opened with [intent] shows: the account's screens, and the shell once signed in. */
    @Composable
    open fun Content(intent: Intent) {
        val graph = checkNotNull(account)
        AccountShell(graph, checkNotNull(graph.feed))
    }

    override fun onCreate() {
        super.onCreate()
        // Before anything can reach the network: the Rust crate's TLS verifier needs the application context.
        PubkyCore.initialize(this)
        // Before anything can be picked: a draft's attachments do not outlive the process. Few files, so on this thread.
        AttachmentScratch.of(this).purge()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        container.onTrimMemory(level)
        real?.let { container.trimMemory(it.cache, level) }
    }
}
