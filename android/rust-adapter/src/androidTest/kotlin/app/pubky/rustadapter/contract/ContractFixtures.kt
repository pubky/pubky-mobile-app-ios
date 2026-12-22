package app.pubky.rustadapter.contract

import app.pubky.rustadapter.ffi.SpecsException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/**
 * Inputs and checks shared by the binding contract tests. Every expected value in those tests is written out by hand
 * (or, for media IDs, computed beforehand with a BLAKE3 implementation independent of the crate), never produced by the
 * call under test. The pubkys are the iPhone app's (`PubkyAppTests/PubkyAppSpecsKitContractTests.swift`).
 */
internal object ContractFixtures {
    const val AUTHOR = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"
    const val OTHER = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy"

    /** The crate's own BLAKE3 vector, bytes `[1, 2]` (`src/social_v1.rs` and the iPhone app's contract tests). */
    const val MEDIA_ID = "PZBQ010FF079VVZPQG1RNFN6DR"
    const val MEDIA = "pubky://$AUTHOR/pub/social/v1/files/$MEDIA_ID.png"
    const val OTHER_MEDIA = "pubky://$AUTHOR/pub/social/v1/files/1SVY3CGK7BZWH83QEPR6E3NXN4.bin"
    const val PARENT = "pubky://$OTHER/pub/social/v1/posts/0035Q4D3H1SF0"
    const val EMBED = "pubky://$OTHER/pub/social/v1/posts/0035Q4D3H1SF2"
    const val LOCK = "pubky://$AUTHOR/pub/locks/abc"

    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /**
     * The microseconds since the epoch a 13-character timestamp ID encodes: the 64-bit big-endian count in Crockford
     * base32, the 65th bit zero (pubky-social-specs `encode_timestamp_id`). Written here, not taken from the crate.
     */
    fun timestampMicros(id: String): Long {
        assertEquals("a timestamp ID has 13 characters: $id", 13, id.length)
        val digits = id.map { char -> CROCKFORD.indexOf(char).also { assertTrue("not Crockford: $id", it >= 0) } }
        assertEquals("the dangling bit is zero: $id", 0, digits.last() and 1)
        val first60Bits = digits.dropLast(1).fold(0L) { acc, digit -> (acc shl 5) or digit.toLong() }
        return (first60Bits shl 4) or (digits.last() shr 1).toLong()
    }

    /**
     * Runs [mint] between two readings of the wall clock and checks that each ID it returns encodes a time inside that
     * window. The crate's clock is the same system clock in microseconds; its mint can step a few microseconds past it
     * to stay strictly increasing, hence the margin above (none below).
     */
    fun <T> mintedNow(ids: (T) -> List<String>, mint: () -> T): T {
        val before = System.currentTimeMillis() * 1_000
        val result = mint()
        val after = (System.currentTimeMillis() + 1) * 1_000 + MINT_MARGIN_MICROS
        for (id in ids(result)) {
            val micros = timestampMicros(id)
            assertTrue("$id ($micros) was minted before the call ($before)", micros >= before)
            assertTrue("$id ($micros) was minted after the call ($after)", micros <= after)
        }
        return result
    }

    /**
     * Runs [mint], an edit of the version [head], and checks the ID it returns against both branches of the crate's
     * successor rule (pubky-social-specs `mint_timestamp_micros_above`): strictly above [head] always, and either an
     * ordinary mint inside the clock window, as [mintedNow] checks, or, when the clock is not past the head (a head
     * minted by a faster clock, or an edit in the instant of its create), a salted successor within one minute above
     * the head.
     */
    fun <T> mintedAbove(head: String, id: (T) -> String, mint: () -> T): T {
        val floor = timestampMicros(head)
        val before = System.currentTimeMillis() * 1_000
        val result = mint()
        val after = (System.currentTimeMillis() + 1) * 1_000 + MINT_MARGIN_MICROS
        val minted = id(result)
        val micros = timestampMicros(minted)
        assertTrue("$minted ($micros) is not above the head $head ($floor)", micros > floor)
        val fromClock = micros in before..after
        val successor = micros in (floor + 1)..(floor + SUCCESSOR_SPREAD_MICROS)
        assertTrue(
            "$minted ($micros) is neither inside the clock window [$before, $after] nor within " +
                "$SUCCESSOR_SPREAD_MICROS µs above the head ($floor)",
            fromClock || successor,
        )
        return result
    }

    private const val MINT_MARGIN_MICROS = 1_000_000L

    /** pubky-social-specs 1.0.0 `SUCCESSOR_SPREAD_MICROS`: how far above its head a salted successor may land. */
    private const val SUCCESSOR_SPREAD_MICROS = 60_000_000L

    /** [block] must fail with the crate's typed validation error carrying exactly [message]. */
    fun assertSpecsValidation(message: String, block: () -> Any?) {
        try {
            val value = block()
            fail("expected SpecsException.Validation($message), got $value")
        } catch (error: SpecsException.Validation) {
            assertEquals(message, error.message)
        }
    }
}
