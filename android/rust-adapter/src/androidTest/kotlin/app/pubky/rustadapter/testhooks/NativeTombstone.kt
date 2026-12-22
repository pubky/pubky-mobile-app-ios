package app.pubky.rustadapter.testhooks

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What [MigrationProgressCallbackTest] needs of the crash dump Android writes for a process a signal killed (its
 * "tombstone"), which `ApplicationExitInfo.getTraceInputStream` answers for a native crash since Android 12, as the
 * protobuf in AOSP's `system/core/debuggerd/proto/tombstone.proto`. Four fields of it, so they are read here from the
 * wire format rather than with a protobuf dependency. Every other field is skipped.
 */
internal data class NativeTombstone(val pid: Int, val signal: Int, val signalName: String, val abortMessage: String) {
    companion object {
        // Tombstone's fields, then its Signal message's.
        private const val PID = 5
        private const val SIGNAL_INFO = 10
        private const val ABORT_MESSAGE = 14
        private const val SIGNAL_NUMBER = 1
        private const val SIGNAL_NAME = 2

        fun read(input: InputStream): NativeTombstone {
            var pid = 0
            var signal = 0
            var signalName = ""
            var abortMessage = ""
            forEachField(ByteBuffer.wrap(input.readBytes())) { field, number, bytes ->
                when (field) {
                    PID -> pid = number.toInt()
                    ABORT_MESSAGE -> abortMessage = bytes.text()
                    SIGNAL_INFO -> forEachField(bytes) { signalField, signalValue, signalBytes ->
                        when (signalField) {
                            SIGNAL_NUMBER -> signal = signalValue.toInt()
                            SIGNAL_NAME -> signalName = signalBytes.text()
                        }
                    }
                }
            }
            return NativeTombstone(pid, signal, signalName, abortMessage)
        }

        /** Calls [visit] with each field's number and its value: a number, or the bytes of a length-delimited one. */
        private fun forEachField(message: ByteBuffer, visit: (field: Int, number: Long, bytes: ByteBuffer) -> Unit) {
            val none = ByteBuffer.allocate(0)
            message.order(ByteOrder.LITTLE_ENDIAN)
            while (message.hasRemaining()) {
                val tag = message.varint()
                val field = (tag ushr 3).toInt()
                when (val wireType = (tag and 7).toInt()) {
                    0 -> visit(field, message.varint(), none)
                    1 -> visit(field, message.long, none)
                    2 -> {
                        val length = message.varint()
                        check(length in 0..message.remaining()) { "field $field claims $length bytes" }
                        val end = message.position() + length.toInt()
                        visit(field, 0, message.duplicate().apply { limit(end) })
                        message.position(end)
                    }
                    5 -> visit(field, message.int.toLong(), none)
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
