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
        val others = listOf(
            MEDIA, "$file/", "$file/extra", "$file?x=1", "$file#f", "$blob/extra", file.replace("files/", "/files/"), "pubky://$AUTHOR/pub/pubky.app/files/",
            "pubky://$AUTHOR/pub/pubky.app/profile.json", "https://example.com/pub/pubky.app/files/0035Q4D3H1SA0", "not an address", "", "\ud800",
        )
        for (url in others + file.replace(AUTHOR, OTHER) + blob.replace(AUTHOR, OTHER)) {
            assertFalse(url, addresses.isRecord(url, AUTHOR) || addresses.isBlob(url, AUTHOR))
        }
    }
}
