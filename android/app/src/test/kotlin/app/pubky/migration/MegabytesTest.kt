package app.pubky.migration

import org.junit.Assert.assertEquals
import org.junit.Test

class MegabytesTest {
    /** iOS's `blockedBody(.quota)`. */
    @Test
    fun sizesAreRoundedUpToATenthAndAreAtLeastOne() {
        val cases = mapOf(
            null to "1", 0L to "1", 999_999L to "1", 1_000_000L to "1", 1_000_001L to "1.1", 1_410_000L to "1.5",
            2_000_000L to "2", 123_456_789L to "123.5",
        )
        for ((bytes, text) in cases) assertEquals(text, megabytes(bytes))
    }
}
