package app.pubky.rustadapter.contract

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.contract.ContractFixtures.AUTHOR
import app.pubky.rustadapter.contract.ContractFixtures.EMBED
import app.pubky.rustadapter.contract.ContractFixtures.LOCK
import app.pubky.rustadapter.contract.ContractFixtures.MEDIA
import app.pubky.rustadapter.contract.ContractFixtures.OTHER_MEDIA
import app.pubky.rustadapter.contract.ContractFixtures.PARENT
import app.pubky.rustadapter.contract.ContractFixtures.assertSpecsValidation
import app.pubky.rustadapter.contract.ContractFixtures.mintedAbove
import app.pubky.rustadapter.contract.ContractFixtures.mintedNow
import app.pubky.rustadapter.ffi.V1Attachment
import app.pubky.rustadapter.ffi.V1PostObject
import app.pubky.rustadapter.ffi.v1CreateArticle
import app.pubky.rustadapter.ffi.v1CreatePost
import app.pubky.rustadapter.ffi.v1EditArticle
import app.pubky.rustadapter.ffi.v1EditPost
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.charset.CharacterCodingException

/**
 * The social v1 post and article writes (`v1_create_post`, `v1_edit_post`, `v1_create_article`, `v1_edit_article` in
 * `rust/pubky-app-specs-ffi/src/social_v1.rs`) across the generated Kotlin bindings, in this module's test APK: debug,
 * and with R8 over the whole APK in CI's minified run. The JSON the homeserver will store is compared with a literal,
 * written by hand from the specs' serialization (field order, `null` for an absent parent or embed, an absent lock and
 * an absent alt or name left out, serde_json's escapes, UTF-8 left as is), with non-ASCII text, emoji, line breaks and
 * attachments. The JSON holds no time; the IDs and paths that do are checked against the clock around the call.
 */
@RunWith(AndroidJUnit4::class)
class PostBytesContractTest {
    @Test
    fun aNoteIsWrittenAsExactlyTheseBytes() {
        val post = mintedNote(
            "  Olá, wörld $WAVE $CODER\nLine two\r\n\tTab «q» \"dq\" back\\slash $LINE_SEPARATOR end\u0001  ",
        )
        assertEquals(
            """{"content":"Olá, wörld $WAVE $CODER\nLine two\r\n\tTab «q» \"dq\" back\\slash $LINE_SEPARATOR end\u0001","kind":"note","parent":null,"embed":null,"attachments":[]}""",
            post.json,
        )
        assertFirstVersion(post)
    }

    @Test
    fun theUtf8BytesAreTheOnesRustWrote() {
        // Independent of how this file is encoded: é is C3 A9, U+1F44B is F0 9F 91 8B.
        val post = mintedNote("é👋")
        val expected = """{"content":"""".toByteArray() +
            bytes(0xC3, 0xA9, 0xF0, 0x9F, 0x91, 0x8B) +
            """","kind":"note","parent":null,"embed":null,"attachments":[]}""".toByteArray()
        assertArrayEquals(expected, post.json.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun anImagePostKeepsItsAttachmentsReferencesAndLock() {
        val post = mintedNow(::ids) {
            v1CreatePost(AUTHOR, "\n Caption ✓ \t", "image", PARENT, EMBED, ATTACHMENTS, LOCK)
        }
        assertEquals(
            """{"content":"Caption ✓","kind":"image","parent":"$PARENT","embed":"$EMBED","attachments":$ATTACHMENTS_JSON,"lock":"$LOCK"}""",
            post.json,
        )
        assertFirstVersion(post)
    }

    @Test
    fun anEditReplacesTheContentOnlyAndKeepsUnknownMembers() {
        val created = v1CreatePost(AUTHOR, "Caption", "image", PARENT, EMBED, ATTACHMENTS, LOCK)
        val stored = created.json.removeSuffix("}") + ""","client_ext":{"k":["ü",1]}}"""
        val edited = mintedAbove(created.editId, { it.editId }) {
            v1EditPost(AUTHOR, created.id, created.editId, stored, "  Edited ✓\nnew line  ")
        }
        assertEquals(
            """{"content":"Edited ✓\nnew line","kind":"image","parent":"$PARENT","embed":"$EMBED","attachments":$ATTACHMENTS_JSON,"lock":"$LOCK","client_ext":{"k":["ü",1]}}""",
            edited.json,
        )
        assertNextVersion(created, edited)
    }

    @Test
    fun anArticleEnvelopeIsEscapedInsideThePost() {
        val article = mintedNow(::ids) {
            v1CreateArticle(
                AUTHOR,
                "  Ünïcode “Title” 🚀  ",
                "Line 1\nLine 2 — ok\r\n\t🧪 \"quoted\" \\ end\n",
                MEDIA,
                listOf(V1Attachment(MEDIA, "alt", null)),
                null,
            )
        }
        // The title is trimmed, the body is not; the envelope is a JSON string inside the post's JSON.
        assertEquals(
            """{"content":"{\"title\":\"Ünïcode “Title” 🚀\",\"body\":\"Line 1\\nLine 2 — ok\\r\\n\\t🧪 \\\"quoted\\\" \\\\ end\\n\",\"cover_image\":\"$MEDIA\"}","kind":"article","parent":null,"embed":null,"attachments":[{"uri":"$MEDIA","alt":"alt"}]}""",
            article.json,
        )
        assertFirstVersion(article)
    }

    @Test
    fun anArticleEditRewritesTheEnvelopeAndKeepsThePost() {
        val created = v1CreateArticle(AUTHOR, "Title", "Body", MEDIA, listOf(V1Attachment(MEDIA, "alt", null)), null)
        val stored = created.json.removeSuffix("}") + ""","post_ext":true}"""
        val edited = mintedAbove(created.editId, { it.editId }) {
            v1EditArticle(AUTHOR, created.id, created.editId, stored, " New “T” ", "B\n", null)
        }
        assertEquals(
            """{"content":"{\"title\":\"New “T”\",\"body\":\"B\\n\"}","kind":"article","parent":null,"embed":null,"attachments":[{"uri":"$MEDIA","alt":"alt"}],"post_ext":true}""",
            edited.json,
        )
        assertNextVersion(created, edited)
    }

    @Test
    fun anArticleEditOfAnotherKindIsRefused() {
        val image = v1CreatePost(AUTHOR, "Caption", "image", null, null, ATTACHMENTS, null)
        assertSpecsValidation("Validation Error: Expected article post, found image") {
            v1EditArticle(AUTHOR, image.id, image.editId, image.json, "T", "B", null)
        }
    }

    @Test
    fun aStringThatIsNotUnicodeNeverReachesRust() {
        // A lone surrogate has no UTF-8 form. The bindings refuse it before the call instead of writing a replacement
        // character into the post.
        try {
            v1CreatePost(AUTHOR, "a\uD800b", "note", null, null, emptyList(), null)
            fail("a lone surrogate was written")
        } catch (expected: CharacterCodingException) {
            // MalformedInputException, from the bindings' strict encoder.
        }
    }

    private fun mintedNote(content: String): V1PostObject =
        mintedNow(::ids) { v1CreatePost(AUTHOR, content, "note", null, null, emptyList(), null) }

    private fun ids(post: V1PostObject) = listOf(post.id, post.editId)

    private fun assertFirstVersion(post: V1PostObject) {
        assertEquals(post.id, post.editId)
        assertEquals("/pub/social/v1/posts/${post.id}/${post.id}.json", post.path)
        assertEquals("pubky://$AUTHOR/pub/social/v1/posts/${post.id}", post.url)
        assertEquals("pubky://$AUTHOR${post.path}", post.versionUrl)
    }

    private fun assertNextVersion(created: V1PostObject, edited: V1PostObject) {
        assertEquals(created.id, edited.id)
        assertTrue("${edited.editId} sorts after ${created.editId}", edited.editId > created.editId)
        assertEquals("/pub/social/v1/posts/${created.id}/${edited.editId}.json", edited.path)
        assertEquals(created.url, edited.url)
        assertEquals("pubky://$AUTHOR${edited.path}", edited.versionUrl)
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        /** U+1F44B U+1F3FD: a waving hand with a skin tone modifier. */
        const val WAVE = "👋🏽"

        /** U+1F469 U+200D U+1F4BB: a ZWJ sequence. */
        const val CODER = "👩‍💻"

        /** U+2028, which serde_json writes as is (JavaScript's JSON.stringify does too). */
        const val LINE_SEPARATOR = " "

        val ATTACHMENTS = listOf(
            V1Attachment(MEDIA, "Ünïcödé alt 🖼️\nline", "  photo é.png  "),
            V1Attachment(OTHER_MEDIA, null, null),
        )

        /** [ATTACHMENTS] as written: the name trimmed, the alt as given, an absent alt and name left out. */
        val ATTACHMENTS_JSON =
            """[{"uri":"$MEDIA","alt":"Ünïcödé alt ${"🖼️"}\nline","name":"photo é.png"},{"uri":"$OTHER_MEDIA"}]"""
    }
}
