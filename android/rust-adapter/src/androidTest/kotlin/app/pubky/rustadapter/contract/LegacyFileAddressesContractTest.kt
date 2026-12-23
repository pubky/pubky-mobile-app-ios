package app.pubky.rustadapter.contract

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.RustLegacyFileAddresses
import app.pubky.rustadapter.contract.ContractFixtures.AUTHOR
import app.pubky.rustadapter.contract.ContractFixtures.MEDIA
import app.pubky.rustadapter.contract.ContractFixtures.OTHER
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** [RustLegacyFileAddresses], which decides what may be deleted after a post: iOS `specsNamesFileAndBlobURIs`. */
@RunWith(AndroidJUnit4::class)
class LegacyFileAddressesContractTest {
    @Test
    fun onlyTheOwners0xFilesAndBlobsAreTheirsAndNeverAV1File() {
        val addresses = RustLegacyFileAddresses
        val file = "pubky://$AUTHOR/pub/pubky.app/files/0035Q4D3H1SA0"
        val blob = "pubky://$AUTHOR/pub/pubky.app/blobs/8DRN1DN5GFVPVKDPFR2GA0744A"
        assertTrue(addresses.isRecord(file, AUTHOR))
        assertTrue(addresses.isBlob(blob, AUTHOR))
        assertFalse("a record is no blob", addresses.isBlob(file, AUTHOR))
        assertFalse("nor a blob a record", addresses.isRecord(blob, AUTHOR))
        val others = mapOf(
            "a v1 file" to MEDIA, "a slash after a record" to "$file/", "a path below a record" to "$file/extra", "a query" to "$file?x=1",
            "a fragment" to "$file#f", "a path below a blob" to "$blob/extra", "a doubled slash" to file.replace("files/", "/files/"),
            "a record without an ID" to "pubky://$AUTHOR/pub/pubky.app/files/", "a profile" to "pubky://$AUTHOR/pub/pubky.app/profile.json",
            "a web address" to "https://example.com/pub/pubky.app/files/0035Q4D3H1SA0", "no address" to "not an address", "nothing" to "",
            "half a character" to "\ud800", "another account's record" to file.replace(AUTHOR, OTHER), "another account's blob" to blob.replace(AUTHOR, OTHER),
        )
        for ((what, url) in others) assertFalse(what, addresses.isRecord(url, AUTHOR) || addresses.isBlob(url, AUTHOR))
    }
}
