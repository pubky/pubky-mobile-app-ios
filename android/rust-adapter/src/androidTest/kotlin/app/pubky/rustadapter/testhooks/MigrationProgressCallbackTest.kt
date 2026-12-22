package app.pubky.rustadapter.testhooks

import android.annotation.TargetApi
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.rustadapter.ffi.testhooks.ConcurrentHandleMap
import app.pubky.rustadapter.ffi.testhooks.FfiConverterCallbackInterface
import app.pubky.rustadapter.ffi.testhooks.FfiConverterTypeV1MigrationProgressCallback
import app.pubky.rustadapter.ffi.testhooks.V1MigrationProgress
import app.pubky.rustadapter.ffi.testhooks.V1MigrationProgressCallback
import app.pubky.rustadapter.ffi.testhooks.testHooksDriveMigrationProgress
import app.pubky.rustadapter.ffi.testhooks.uniffiContinuationHandleMap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/**
 * Rust calling back into Kotlin through the generated bindings: the crate's `V1MigrationProgressCallback`, called from
 * a worker thread of the crate's runtime as `AppSession.runSocialV1Migration` calls it, driven by the test library's
 * `test_hooks_drive_migration_progress`. CI runs it against the debug test APK and with R8 over the whole test APK, so
 * the callback machinery (JNA's callback, UniFFI's handle map and foreign callback) is the one consumer-rules.pro keeps.
 * No TLS and no network: the test library's gate is never needed here.
 */
@RunWith(AndroidJUnit4::class)
class MigrationProgressCallbackTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun rustCallsBackFromItsOwnThreadWithEveryFieldThenReleasesTheCallback() = runBlocking {
        TestHooksPlatform.load()
        val recorder = Recorder()
        val caller = Thread.currentThread()

        val delivered = testHooksDriveMigrationProgress(COUNT.toUInt(), recorder)

        assertEquals(COUNT.toUInt(), delivered)
        assertEquals((0 until COUNT).map(::expectedEvent), recorder.events)
        assertTrue("called back on the caller's thread", recorder.threads.none { it === caller })
        // Rust dropped its `Box<dyn V1MigrationProgressCallback>` before answering: the bindings let go of the callback.
        assertEquals(0, registeredCallbacks())
        assertEquals(0, uniffiContinuationHandleMap.size)
    }

    @Test
    fun manyCallsLeaveNoCallbackBehind() = runBlocking {
        TestHooksPlatform.load()
        repeat(REPEATS) {
            val recorder = Recorder()
            assertEquals(3u, testHooksDriveMigrationProgress(3u, recorder))
            assertEquals((0 until 3).map(::expectedEvent), recorder.events)
        }
        assertEquals(0, registeredCallbacks())
        assertEquals(0, uniffiContinuationHandleMap.size)
    }

    /**
     * Records what a Kotlin callback that throws does: the bindings catch the exception and report it to Rust as an
     * unexpected callback error, and UniFFI 0.25.3 turns that into a Rust panic (`on_progress` returns nothing it could
     * carry an error in), which the crate's `panic = "abort"` makes an abort of the whole process. So it runs in a
     * process of its own, [CallbackCrashService]'s, and this test checks how that process ended.
     *
     * The abort is pinned on the callback: [Thrower] tells this process, through a binder this test hands it, just
     * before it throws, so an abort while loading the library or setting the call up fails here; only an exit record made
     * after this test started counts, so a process ID used again cannot bring in an older record; and from Android 12 the
     * crash dump must name SIGABRT and carry the callback's own exception as the abort message ([nativeCrash]). Android
     * 11 gives apps no dump: there the record only says SIGABRT, so an unrelated abort after the callback told this
     * process it was about to throw cannot be told apart from the throw's.
     */
    @Test
    @TargetApi(Build.VERSION_CODES.R)
    fun aKotlinCallbackThatThrowsAbortsItsWholeProcess() {
        assumeTrue("ApplicationExitInfo needs Android 11", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val started = System.currentTimeMillis()
        val throwing = CountDownLatch(1)
        val notifier = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
                if (code == CallbackCrashService.THROWING) {
                    throwing.countDown()
                    true
                } else {
                    super.onTransact(code, data, reply, flags)
                }
        }
        val connected = CountDownLatch(1)
        var service: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = binder
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(context, CallbackCrashService::class.java)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue("the crash process did not start", connected.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val binder = checkNotNull(service)
            val pid = Parcel.obtain().let { reply ->
                try {
                    binder.transact(CallbackCrashService.PID, Parcel.obtain(), reply, 0)
                    reply.readInt()
                } finally {
                    reply.recycle()
                }
            }
            assertTrue("the service runs in this process", pid != Process.myPid())
            val died = CountDownLatch(1)
            binder.linkToDeath({ died.countDown() }, 0)

            val run = Parcel.obtain().apply { writeStrongBinder(notifier) }
            try {
                binder.transact(CallbackCrashService.RUN, run, null, IBinder.FLAG_ONEWAY)
            } finally {
                run.recycle()
            }

            if (!died.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw AssertionError("the process survived a throwing callback\n${diagnostics(context, pid, started)}")
            }
            val (exit, tombstone) = nativeCrash(context, pid, started)
            report("callback crash process $pid ended: status ${exit.status}, ${tombstone ?: "no crash dump"}, $exit")
            // The callback was reached, and was about to throw, before the process went: the abort is its throw's.
            assertEquals("the callback never ran before the process ended", 0L, throwing.count)
        } finally {
            context.unbindService(connection)
        }
    }

    /**
     * The record of [pid]'s native crash, and its crash dump, once they prove that SIGABRT ended it. Android has no
     * notification for either, so this checks again every 50 ms, for [WAIT_SECONDS] at most: a bounded poll.
     *
     * The record's status alone cannot be waited for: it can stay 0 for good. In Android 17's `AppExitInfoTracker` the
     * signal comes from zygote's wait status and the reason from the native crash report, which a thread of its own
     * sends. When the report comes last, after both zygote's status and the process's death were handled,
     * `handleNoteAppKillLocked` overwrites the finished record (`REASON_SIGNALED`, 6) with `REASON_CRASH_NATIVE` and
     * status 0, and nothing sets the signal again. So from Android 12 the signal is read from the crash dump instead,
     * which the crashing process's own dumper wrote and that order does not touch; the record may then say SIGABRT or
     * nothing, never another signal, exit code or reason. Android 11 gives apps no dump, so there the status must say it.
     *
     * A record older than [since] (wall-clock milliseconds, as the record's timestamp) is an earlier process's with the
     * same ID, and never counts.
     */
    @TargetApi(Build.VERSION_CODES.R)
    private fun nativeCrash(context: Context, pid: Int, since: Long): Pair<ApplicationExitInfo, NativeTombstone?> {
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(WAIT_SECONDS)
        try {
            while (true) {
                val records = exitRecords(context, pid, since)
                for (record in records) {
                    assertTrue("not an abort: $record", record.reason in ABORT_REASONS)
                    assertTrue("another status than SIGABRT's: $record", record.status in setOf(0, OsConstants.SIGABRT))
                }
                for (record in records.filter { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE }) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                        if (record.status == OsConstants.SIGABRT) return record to null
                        continue
                    }
                    val tombstone = record.traceInputStream?.use(NativeTombstone::read) ?: continue
                    assertEquals("the crash dump's process: $tombstone", pid, tombstone.pid)
                    assertEquals("the crash dump's signal: $tombstone", OsConstants.SIGABRT, tombstone.signal)
                    assertTrue("aborted by something else: $tombstone", THROWN in tombstone.abortMessage)
                    return record to tombstone
                }
                if (SystemClock.elapsedRealtime() > deadline) {
                    throw AssertionError("no proof of an abort within $WAIT_SECONDS s")
                }
                SystemClock.sleep(50)
            }
        } catch (failure: Throwable) {
            throw AssertionError("process $pid: ${failure.message}\n${diagnostics(context, pid, since)}", failure)
        }
    }

    /** Every record of [pid] since [since], newest first: the system adds a crash dump it could not match as its own. */
    @TargetApi(Build.VERSION_CODES.R)
    private fun exitRecords(context: Context, pid: Int, since: Long): List<ApplicationExitInfo> =
        context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, pid, MAX_RECORDS)
            .filter { it.timestamp >= since }

    /**
     * For a failure's message: every exit record of [pid], and the system's log lines about it since [since]. A part
     * that cannot be read says so and never hides the failure.
     */
    private fun diagnostics(context: Context, pid: Int, since: Long): String {
        val records = runCatching { exitRecords(context, pid, since).joinToString("\n").ifEmpty { "none" } }
            .getOrElse { "unreadable: $it" }
        return "exit records of process $pid:\n$records\nlog about it:\n${logAbout(pid, since)}"
    }

    /**
     * The log lines about [pid] since [since], read as the shell user, since an app sees only its own. The shell command
     * has no timeout of its own, so a thread reads it, for [LOG_SECONDS] at most: past that, its pipe is closed (as soon
     * as there is one) and the answer says why there is no log.
     */
    private fun logAbout(pid: Int, since: Long): String {
        val pipe = CompletableFuture<ParcelFileDescriptor>()
        val log = CompletableFuture<String>()
        thread(isDaemon = true, name = "logcat of $pid") {
            try {
                val from = "%d.%03d".format(Locale.ROOT, since / 1000, since % 1000)
                val about =
                    Regex("\\b$pid\\b|DEBUG +: (signal |Abort message)|tombstoned|NativeCrashListener|_native_crash")
                val output = InstrumentationRegistry.getInstrumentation().uiAutomation
                    .executeShellCommand("logcat -d -b main,system,crash,events -v threadtime -T $from")
                pipe.complete(output)
                ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().useLines { lines ->
                    val found = lines.filter(about::containsMatchIn).take(MAX_LOG_LINES)
                    log.complete(found.joinToString("\n") { it.take(300) }.ifEmpty { "nothing" })
                }
            } catch (failure: Throwable) {
                log.completeExceptionally(failure)
            }
        }
        return try {
            log.get(LOG_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            pipe.thenAccept { it.close() }
            "unreadable: logcat did not finish within $LOG_SECONDS s"
        } catch (failure: Exception) {
            "unreadable: $failure"
        }
    }

    private fun report(line: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "$line\n") })
    }

    companion object {
        private const val COUNT = 25
        private const val REPEATS = 200
        private const val WAIT_SECONDS = 30L
        private const val LOG_SECONDS = 10L
        private const val MAX_RECORDS = 16
        private const val MAX_LOG_LINES = 150

        /** What [Thrower]'s exception says: Rust's panic, and so the abort message, quotes it. */
        internal const val THROWN = "thrown by the callback"

        /** The reasons an aborted process's record goes through: nothing known yet, a signal, a native crash. */
        @TargetApi(Build.VERSION_CODES.R)
        private val ABORT_REASONS = setOf(
            ApplicationExitInfo.REASON_UNKNOWN,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
        )

        /** What `test_hooks_progress_event(index)` in src/test_hooks.rs makes, computed independently here. */
        internal fun expectedEvent(index: Int) = V1MigrationProgress(
            phase = listOf("probe", "listing", "migrating", "flag")[index % 4],
            pass = "pass $index – ü 🔑",
            done = (1uL shl 40) + index.toULong(),
            total = ULong.MAX_VALUE - index.toULong(),
        )

        /**
         * Callbacks the bindings still hold for Rust. UniFFI 0.25.3 keeps them in a private handle map and removes one
         * when Rust drops it; read here by reflection (consumer-rules.pro keeps the bindings' names, R8 or not).
         */
        fun registeredCallbacks(): Int {
            val handleMap = FfiConverterCallbackInterface::class.java.getDeclaredField("handleMap")
                .apply { isAccessible = true }.get(FfiConverterTypeV1MigrationProgressCallback)
            val leftMap = ConcurrentHandleMap::class.java.getDeclaredField("leftMap").apply { isAccessible = true }
            return (leftMap.get(handleMap) as Map<*, *>).size
        }
    }
}

/** A callback as M3's will be: a plain class implementing the generated interface, left to R8 in the minified run. */
private class Recorder : V1MigrationProgressCallback {
    val events: MutableList<V1MigrationProgress> = Collections.synchronizedList(mutableListOf())
    val threads: MutableList<Thread> = Collections.synchronizedList(mutableListOf())

    override fun onProgress(progress: V1MigrationProgress) {
        events += progress
        threads += Thread.currentThread()
    }
}

/**
 * Throws on the first event, as a broken M3 callback would; just before, it tells the test process through [notifier]
 * (a synchronous call: the test has the signal before the throw).
 */
private class Thrower(private val notifier: IBinder) : V1MigrationProgressCallback {
    override fun onProgress(progress: V1MigrationProgress) {
        val data = Parcel.obtain()
        try {
            notifier.transact(CallbackCrashService.THROWING, data, null, 0)
        } finally {
            data.recycle()
        }
        throw IllegalStateException(MigrationProgressCallbackTest.THROWN)
    }
}

/**
 * Runs the driver with [Thrower] in its own process (`:callback_crash`, in the test APK's manifest), when asked
 * through its binder: [PID] answers the process ID, [RUN] (one-way, carrying the test's binder) starts the call that
 * aborts the process. [THROWING] is the call [Thrower] makes to the test's binder just before it throws.
 */
class CallbackCrashService : Service() {
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
            PID -> {
                reply?.writeInt(Process.myPid())
                true
            }
            RUN -> {
                val notifier = checkNotNull(data.readStrongBinder()) { "RUN carries the test's binder" }
                TestHooksPlatform.load()
                runBlocking { testHooksDriveMigrationProgress(3u, Thrower(notifier)) }
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    companion object {
        const val PID = IBinder.FIRST_CALL_TRANSACTION
        const val RUN = IBinder.FIRST_CALL_TRANSACTION + 1
        const val THROWING = IBinder.FIRST_CALL_TRANSACTION + 2
    }
}
