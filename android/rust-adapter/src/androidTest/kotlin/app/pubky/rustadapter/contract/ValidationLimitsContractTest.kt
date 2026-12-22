package app.pubky.rustadapter.contract

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.contract.ContractFixtures.AUTHOR
import app.pubky.rustadapter.contract.ContractFixtures.MEDIA
import app.pubky.rustadapter.contract.ContractFixtures.assertSpecsValidation
import app.pubky.rustadapter.ffi.V1Attachment
import app.pubky.rustadapter.ffi.v1CreateArticle
import app.pubky.rustadapter.ffi.v1CreatePost
import app.pubky.rustadapter.ffi.v1CreateUser
import app.pubky.rustadapter.ffi.v1ValidateTagLabel
import app.pubky.rustadapter.ffi.v1ValidationLimitsJson
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The crate's validation limits (pubky-social-specs 1.0.0 `VALIDATION_LIMITS`, through `v1_validation_limits_json`) as
 * Android's own JSON parser reads them, and the main fields' limits enforced across the bindings: at the limit and one
 * past it. Lengths are code points; the long inputs here are made of characters outside the BMP (two UTF-16 units and
 * four UTF-8 bytes each), so a count of either units or bytes would fail them.
 *
 * Not checked at the limit: the 100 MiB media cap (two copies of 100 MiB on an emulator), the 512 KiB post and 64 KiB
 * object byte caps, and the collection, feed, link and bookmark limits.
 */
@RunWith(AndroidJUnit4::class)
class ValidationLimitsContractTest {
    @Test
    fun theLimitsJsonHoldsEveryLimitTheCrateDefines() {
        val limits = JSONObject(v1ValidationLimitsJson())
        val expected = mapOf<String, Any>(
            "maxFileSizeBytes" to 104_857_600,
            "tagLabelMinLength" to 1,
            "tagLabelMaxLength" to 20,
            "tagInvalidChars" to listOf(",", ":", " ", "\t", "\n", "\r"),
            "userNameMinLength" to 3,
            "userNameMaxLength" to 50,
            "userBioMaxLength" to 160,
            "imageUrlMaxLength" to 300,
            "userLinksMaxCount" to 5,
            "userLinkTitleMaxLength" to 100,
            "userLinkUrlMaxLength" to 300,
            "userStatusMaxLength" to 50,
            "postNoteContentMaxLength" to 2000,
            "articleTitleMaxLength" to 100,
            "articleBodyMaxLength" to 50_000,
            "articleContentMaxLength" to 104_000,
            "postAttachmentsMaxCount" to 10,
            "attachmentAltMaxLength" to 1000,
            "attachmentNameMaxLength" to 255,
            "referenceUriMaxLength" to 1024,
            "postAllowedAttachmentProtocols" to listOf("pubky", "http", "https"),
            "collectionContentMaxLength" to 40_000,
            "collectionNameMinLength" to 1,
            "collectionNameMaxLength" to 100,
            "collectionDescriptionMaxLength" to 500,
            "collectionItemsMaxCount" to 100,
            "collectionItemNoteMaxLength" to 1000,
            "feedTagsMaxCount" to 5,
            "feedNameMaxLength" to 100,
            "feedIconMaxLength" to 50,
            "bookmarkTargetUriMaxBytes" to 187,
            "postSlugMaxLength" to 64,
            "postMaxBytes" to 524_288,
            "objectMaxBytes" to 65_536,
        )
        assertEquals(expected.keys, limits.keys().asSequence().toSet())
        for ((key, value) in expected) {
            // The raw parsed value, not getInt or getString, which would accept "2000" and truncate 2000.5.
            val raw = limits.get(key)
            val actual: Any = when (value) {
                is List<*> -> {
                    assertTrue("$key is a JSON array: $raw", raw is JSONArray)
                    val array = raw as JSONArray
                    List(array.length()) { index ->
                        array.get(index).also { assertTrue("$key[$index] is a JSON string: $it", it is String) }
                    }
                }
                else -> raw.also { assertTrue("$key is a JSON integer: $raw (${raw.javaClass.name})", it is Int) }
            }
            assertEquals(key, value, actual)
        }
    }

    @Test
    fun noteContentCountsCodePoints() {
        note(emoji(2000))
        assertSpecsValidation("Validation Error: content must be at most 2000 code points for kind note") {
            note(emoji(2001))
        }
    }

    @Test
    fun attachmentsAreCountedAndTheirTextMeasured() {
        attachments(List(10) { V1Attachment(MEDIA, null, null) })
        assertSpecsValidation("Validation Error: Too many attachments (max: 10)") {
            attachments(List(11) { V1Attachment(MEDIA, null, null) })
        }

        attachments(listOf(V1Attachment(MEDIA, emoji(1000), null)))
        assertSpecsValidation("Validation Error: attachments[0].alt must be at most 1000 code points") {
            attachments(listOf(V1Attachment(MEDIA, emoji(1001), null)))
        }

        attachments(listOf(V1Attachment(MEDIA, null, emoji(255))))
        assertSpecsValidation("Validation Error: attachments[0].name must be 1 to 255 code points and not blank") {
            attachments(listOf(V1Attachment(MEDIA, null, emoji(256))))
        }
    }

    @Test
    fun anArticlesTitleAndBodyHaveTheirOwnLimits() {
        article(emoji(100), "body")
        assertSpecsValidation("Validation Error: Article title must be at most 100 code points") {
            article(emoji(101), "body")
        }
        article("Title", emoji(50_000))
        assertSpecsValidation("Validation Error: Article body must be at most 50000 code points") {
            article("Title", emoji(50_001))
        }
    }

    @Test
    fun aTagLabelIsOneToTwentyCodePoints() {
        // Outside the BMP, so 20 code points are 40 UTF-16 units: a count of units would refuse the twenty.
        val twenty = emoji(20)
        assertEquals(twenty, v1ValidateTagLabel(twenty))
        assertSpecsValidation("Validation Error: Tag '${emoji(21)}' exceeds maximum length of 20 characters") {
            v1ValidateTagLabel(emoji(21))
        }
        assertSpecsValidation("Validation Error: Tag '' is shorter than minimum length of 1 character") {
            v1ValidateTagLabel("")
        }
    }

    @Test
    fun aProfileNameIsThreeToFiftyCodePointsAndABioAtMost160() {
        user(emoji(3), null)
        user(emoji(50), emoji(160))
        for (name in listOf(emoji(2), emoji(51))) {
            assertSpecsValidation("Validation Error: name must be 3 to 50 code points") { user(name, null) }
        }
        assertSpecsValidation("Validation Error: bio must be at most 160 code points") { user("Alice", emoji(161)) }
    }

    private fun note(content: String) = v1CreatePost(AUTHOR, content, "note", null, null, emptyList(), null)

    private fun attachments(attachments: List<V1Attachment>) =
        v1CreatePost(AUTHOR, "", "image", null, null, attachments, null)

    private fun article(title: String, body: String) = v1CreateArticle(AUTHOR, title, body, null, emptyList(), null)

    private fun user(name: String, bio: String?) = v1CreateUser(AUTHOR, name, bio, null, null, null, null)

    /** [count] code points, each U+1F600 (two UTF-16 units, four UTF-8 bytes). */
    private fun emoji(count: Int) = "😀".repeat(count)
}
