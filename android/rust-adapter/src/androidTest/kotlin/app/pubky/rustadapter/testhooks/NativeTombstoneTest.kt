package app.pubky.rustadapter.testhooks

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** [NativeTombstone]'s reader, over dumps encoded here by hand from AOSP's `tombstone.proto`. */
@RunWith(AndroidJUnit4::class)
class NativeTombstoneTest {
    // arch (1) = 3, a field the reader skips; pid (5) = 7342; signal_info (10); abort_message (14).
    private val beforeSignal = bytes(0x08, 3, 0x28, 0xAE, 0x39)
    private val name = bytes(0x12, 7) + "SIGABRT".toByteArray()
    private val abortMessage = bytes(0x72, 5) + "threw".toByteArray()

    @Test
    fun readsTheProcessTheSignalAndTheAbortMessage() {
        val dump = beforeSignal + signalInfo(bytes(0x08, 6) + name) + abortMessage
        assertEquals(NativeTombstone(7342, 6, "SIGABRT", "threw"), NativeTombstone.read(dump.inputStream()))
    }

    @Test
    fun refusesATruncatedDump() {
        val dump = beforeSignal + signalInfo(bytes(0x08, 6) + name) + abortMessage
        assertThrows(IllegalStateException::class.java) {
            NativeTombstone.read(dump.copyOf(dump.size - 1).inputStream())
        }
    }

    @Test
    fun ignoresASignalNumberWithAnotherWireType() {
        val fixed32 = bytes(0x0D, 6, 0, 0, 0)
        val dump = beforeSignal + signalInfo(fixed32 + name) + abortMessage
        assertEquals(NativeTombstone(7342, 0, "SIGABRT", "threw"), NativeTombstone.read(dump.inputStream()))
    }

    private fun signalInfo(fields: ByteArray) = bytes(0x52, fields.size) + fields

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
