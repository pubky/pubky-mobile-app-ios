package app.pubky.rustadapter.testhooks

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What [MigrationProgressCallbackTest] needs of the crash dump Android writes for a process a signal killed (its
 * "tombstone"), which `ApplicationExitInfo.getTraceInputStream` answers for a native crash since Android 12, as the
 * protobuf in AOSP's `system/core/debuggerd/proto/tombstone.proto`. Four fields of it, so they are read here from the
 * wire format rather than with a protobuf dependency. Every other field is skipped, and so is one of these with another
 * wire type than its own.
 */
internal data class NativeTombstone(val pid: Int, val signal: Int, val signalName: String, val abortMessage: String) {
    companion object {
        // Tombstone's fields, then its Signal message's.
        private const val PID = 5
        private const val SIGNAL_INFO = 10
        private const val ABORT_MESSAGE = 14
        private const val SIGNAL_NUMBER = 1
        private const val SIGNAL_NAME = 2

        // The wire types: how a field's value is written.
        private const val VARINT = 0
        private const val FIXED64 = 1
        private const val LENGTH_DELIMITED = 2
        private const val FIXED32 = 5

        fun read(input: InputStream): NativeTombstone {
            var pid = 0
            var signal = 0
            var signalName = ""
            var abortMessage = ""
            forEachField(ByteBuffer.wrap(input.readBytes())) { field, wireType, number, bytes ->
                when {
                    field == PID && wireType == VARINT -> pid = number.toInt()
                    field == ABORT_MESSAGE && wireType == LENGTH_DELIMITED -> abortMessage = bytes.text()
                    field == SIGNAL_INFO && wireType == LENGTH_DELIMITED ->
                        forEachField(bytes) { signalField, signalWireType, signalValue, signalBytes ->
                            when {
                                signalField == SIGNAL_NUMBER && signalWireType == VARINT -> signal = signalValue.toInt()
                                signalField == SIGNAL_NAME && signalWireType == LENGTH_DELIMITED ->
                                    signalName = signalBytes.text()
                            }
                        }
                }
            }
            return NativeTombstone(pid, signal, signalName, abortMessage)
        }

        /**
         * Calls [visit] with each field's number, its wire type and its value: a number, or the bytes of a
         * length-delimited one.
         */
        private fun forEachField(
            message: ByteBuffer,
            visit: (field: Int, wireType: Int, number: Long, bytes: ByteBuffer) -> Unit,
        ) {
            val none = ByteBuffer.allocate(0)
            message.order(ByteOrder.LITTLE_ENDIAN)
            while (message.hasRemaining()) {
                val tag = message.varint()
                val field = (tag ushr 3).toInt()
                when (val wireType = (tag and 7).toInt()) {
                    VARINT -> visit(field, wireType, message.varint(), none)
                    FIXED64 -> visit(field, wireType, message.long, none)
                    LENGTH_DELIMITED -> {
                        val length = message.varint()
                        check(length in 0..message.remaining()) { "field $field claims $length bytes" }
                        val end = message.position() + length.toInt()
                        visit(field, wireType, 0, message.duplicate().apply { limit(end) })
                        message.position(end)
                    }
                    FIXED32 -> visit(field, wireType, message.int.toLong(), none)
                    else -> error("field $field has wire type $wireType")
                }
            }
        }

        private fun ByteBuffer.varint(): Long {
            var value = 0L
            for (shift in 0 until 70 step 7) {
                val byte = get().toLong()
                value = value or ((byte and 0x7f) shl shift)
                if (byte and 0x80 == 0L) return value
            }
            error("a varint longer than 10 bytes")
        }

        private fun ByteBuffer.text() = ByteArray(remaining()).also { get(it) }.toString(Charsets.UTF_8)
    }
}
