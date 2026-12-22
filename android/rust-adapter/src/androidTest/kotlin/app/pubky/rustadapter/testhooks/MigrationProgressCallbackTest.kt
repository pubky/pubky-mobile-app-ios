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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
     * before it throws, so an abort while loading the library or setting the call up fails here; and only an exit record
     * made after this test started counts, so a process ID used again cannot bring in an older record.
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

            assertTrue("the process survived a throwing callback", died.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val exit = exitInfo(context, pid, started)
            report("callback crash process $pid ended: reason ${exit.reason}, status ${exit.status}, ${exit.description}")
            // The callback was reached, and was about to throw, before the process went: the abort is its throw's.
            assertEquals("the callback never ran before the process ended", 0L, throwing.count)
            assertEquals("reason (${exit.description})", ApplicationExitInfo.REASON_CRASH_NATIVE, exit.reason)
            assertEquals("signal", OsConstants.SIGABRT, exit.status)
        } finally {
            context.unbindService(connection)
        }
    }

    /**
     * How [pid] ended, once the system has recorded all of it. Android has no notification for that record, so this
     * checks again every 50 ms, for [WAIT_SECONDS] at most: a bounded poll, not a delay.
     *
     * The record is written in two steps: the native crash report makes it with reason `REASON_CRASH_NATIVE` and
     * status 0, and zygote's wait status for the process sets the signal later (`AppExitInfoTracker`'s
     * `updateExistingExitInfoRecordLocked`). So a crash record counts as complete only once its status is set too; at
     * the deadline the latest record is returned as it is, for the assertions to report. A record older than [since]
     * (wall-clock milliseconds, as the record's timestamp) is an earlier process's with the same ID, and never counts.
     */
    @TargetApi(Build.VERSION_CODES.R)
    private fun exitInfo(context: Context, pid: Int, since: Long): ApplicationExitInfo {
        val activities = context.getSystemService(ActivityManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(WAIT_SECONDS)
        while (true) {
            val exit = activities.getHistoricalProcessExitReasons(context.packageName, pid, 1).firstOrNull()
                ?.takeIf { it.timestamp >= since }
            if (exit != null && exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && exit.status != 0) return exit
            if (SystemClock.elapsedRealtime() > deadline) {
                return exit ?: throw AssertionError("no exit record for process $pid since this test started")
            }
            SystemClock.sleep(50)
        }
    }

    private fun report(line: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "$line\n") })
    }

    companion object {
        private const val COUNT = 25
        private const val REPEATS = 200
        private const val WAIT_SECONDS = 30L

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
        throw IllegalStateException("thrown by the callback")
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
