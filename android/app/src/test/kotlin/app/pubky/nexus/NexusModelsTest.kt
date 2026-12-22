package app.pubky.nexus

import app.pubky.nexus.Fixtures.AUTHOR_A
import app.pubky.nexus.Fixtures.AUTHOR_B
import app.pubky.nexus.Fixtures.HASH_1
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Decoding and encoding the wire models as iOS does (`NexusModelsTests`, `SocialV1MediaTests`). */
class NexusModelsTest {
    private val json = NexusClient.json

    private fun posts() = json.decodeFromString(LossyListSerializer(NexusPost.serializer()), Fixtures.text("mixed-feed.json"))

    @Test
    fun decodesAPostFromNexusShape() {
        val post = posts().first()
        assertEquals("$AUTHOR_A:${Fixtures.id(1)}", post.details.compositeId)
        assertEquals(1790000009000, post.details.indexedAt)
        assertEquals(listOf(Fixtures.legacyFileUri(AUTHOR_A, "0FX00000000F1")), post.details.attachments)
        assertEquals(1L, post.counts.replies)
        assertEquals(2L, post.counts.collections)
        assertEquals(1L, post.tags.single().taggersCount)
        assertFalse("relationship defaults to false", post.tags.single().relationship)
        assertTrue(post.tags.single().isTaggedBy(AUTHOR_B))
        assertNull(post.relationships.replied)
        assertNull(post.bookmark)
        assertNull(post.details.deleted)
    }

    @Test
    fun lossyDecodingDropsOnlyTheBrokenElements() {
        // Eleven elements: two malformed, nine posts (one repeated, which the repository drops later).
        assertEquals(9, posts().size)
        assertThrows(SerializationException::class.java) {
            json.decodeFromString(LossyListSerializer(NexusPost.serializer()), """{"not":"an array"}""")
        }
    }

    @Test
    fun fileUrlsDecodeFromAStringOrAnObject() {
        val files = json.decodeFromString(LossyListSerializer(NexusFileDetails.serializer()), Fixtures.text("files-by-ids.json"))
        val (asString, asObject) = files
        assertEquals("$AUTHOR_A/0FX00000000F1/feed", asString.urls.feed)
        assertTrue(asString.isImage)
        assertEquals(1789399999000000, asString.createdAt)
        // Non-image files carry null feed and small variants.
        assertNull(asObject.urls.feed)
        assertEquals("$AUTHOR_B/0FX00000000F2/main", asObject.urls.feedOrMain)
        assertEquals("$AUTHOR_B/0FX00000000F2/main", asObject.urls.smallOrMain)
        assertEquals(2, files.size)
    }

    @Test
    fun aNexusStubsNullBioReadsAsEmptyAndTheRestStaysRequired() {
        val stub = Fixtures.decode(NexusUserDetails.serializer(), "user-details-stub.json")
        assertEquals("", stub.bio)
        assertEquals(stub.id, stub.name)
        assertNull(stub.image)
        assertNull(stub.links)
        assertNull(stub.status)

        val full = json.decodeFromString(
            NexusUserDetails.serializer(),
            """{"id":"u","name":"N","bio":"B","image":"pubky://i","links":[{"title":"Site","url":"https://example.com"}],"status":"S","indexed_at":7}""",
        )
        assertEquals(NexusUserDetails("u", "N", "B", "pubky://i", listOf(NexusUserLink("Site", "https://example.com")), "S", 7), full)

        for (incomplete in listOf("""{"name":"N","indexed_at":7}""", """{"id":"u","indexed_at":7}""", """{"id":"u","name":"N"}""")) {
            assertThrows(incomplete, SerializationException::class.java) { json.decodeFromString(NexusUserDetails.serializer(), incomplete) }
        }
    }

    @Test
    fun aUserViewDecodesWithV1Defaults() {
        val user = Fixtures.decode(NexusUser.serializer(), "user-view.json")
        assertEquals(AUTHOR_A, user.details.id)
        assertEquals(0L, user.counts.bookmarks)
        assertEquals("networked", user.socialGraphStatus)
        assertTrue(user.relationship.following)
        assertFalse(user.relationship.followedBy)
    }

    @Test
    fun tombstonesAreTheFlagOrTheLegacyContent() {
        val byId = posts().associateBy { it.details.id }
        assertTrue(byId.getValue(Fixtures.id(7)).details.isTombstone)
        assertTrue(byId.getValue(Fixtures.id(8)).details.isTombstone)
        assertFalse(byId.getValue(Fixtures.id(1)).details.isTombstone)
    }

    @Test
    fun requestBodiesUseTheWireKeysAndLeaveOutANullViewer() {
        assertEquals(
            """{"post_ids":["a:1"],"viewer_id":"v","include_attachment_metadata":false}""",
            json.encodeToString(NexusPostsByIdsBody.serializer(), NexusPostsByIdsBody(listOf("a:1"), "v", false)),
        )
        assertEquals(
            """{"post_ids":["a:1"],"include_attachment_metadata":false}""",
            json.encodeToString(NexusPostsByIdsBody.serializer(), NexusPostsByIdsBody(listOf("a:1"), null, false)),
        )
        assertEquals("""{"uris":["u"]}""", json.encodeToString(NexusFilesByIdsBody.serializer(), NexusFilesByIdsBody(listOf("u"))))
    }

    @Test
    fun aV1ImageIsBuiltFromItsUri() {
        val uri = Fixtures.v1FileUri(AUTHOR_B, "$HASH_1.png")
        val file = NexusFileDetails.v1Media(uri, CrateRulesV1MediaNames)!!
        assertEquals("$AUTHOR_B:$HASH_1", file.id)
        assertEquals(uri, file.src)
        assertEquals(uri, file.uri)
        assertEquals(AUTHOR_B, file.ownerId)
        assertEquals("image/png", file.contentType)
        assertEquals("$HASH_1.png", file.name)
        assertEquals(0L, file.size)
        assertEquals(0L, file.createdAt)
        assertEquals(0L, file.indexedAt)
        assertEquals(NexusFileUrls("$AUTHOR_B/$HASH_1.png/main", "$AUTHOR_B/$HASH_1.png/feed", "$AUTHOR_B/$HASH_1.png/small"), file.urls)
    }

    @Test
    fun aV1VideoHasOnlyItsMainVariant() {
        val file = NexusFileDetails.v1Media(Fixtures.v1FileUri(AUTHOR_B, "$HASH_1.mp4"), CrateRulesV1MediaNames)!!
        assertEquals("video/mp4", file.contentType)
        assertEquals(NexusFileUrls("$AUTHOR_B/$HASH_1.mp4/main", null, null), file.urls)
    }

    @Test
    fun onlyV1PublicMediaTheDataModelAcceptsIsBuilt() {
        val refused = listOf(
            "pubky://$AUTHOR_B/priv/social/v1/files/$HASH_1.png",
            Fixtures.v1FileUri(AUTHOR_B, HASH_1),
            Fixtures.v1FileUri(AUTHOR_B, "not-a-hash.png"),
            Fixtures.legacyFileUri(AUTHOR_B, "0FX00000000F2"),
        )
        for (uri in refused) assertNull(uri, NexusFileDetails.v1Media(uri, CrateRulesV1MediaNames))
    }

    @Test
    fun theStandInGivesANameThatIsNotUnicodeNoTypeAsTheAdapterDoes() {
        assertEquals("application/octet-stream", CrateRulesV1MediaNames.mediaType("\uD800.png"))
        assertEquals("image/png", CrateRulesV1MediaNames.mediaType("😀.png"))
    }

    @Test
    fun quotedNumbersAndBooleansAreRefusedAsSwiftRefusesThem() {
        val post = Fixtures.postJson(AUTHOR_A, Fixtures.id(1), 123)
        val user = Fixtures.userJson(AUTHOR_A, "A")
        val refused = listOf(
            NexusPost.serializer() to post.replace("\"indexed_at\":123", "\"indexed_at\":\"123\""),
            NexusPost.serializer() to post.replace("\"replies\":0", "\"replies\":\"0\""),
            NexusPost.serializer() to post.replace("\"reposts\":0", "\"reposts\":0,\"collections\":\"2\""),
            NexusPost.serializer() to post.replace("\"kind\":", "\"deleted\":\"true\",\"kind\":"),
            NexusPost.serializer() to post.replace("\"tags\":[]", "\"tags\":[{\"label\":\"x\",\"taggers\":[],\"taggers_count\":0,\"relationship\":\"false\"}]"),
            NexusUser.serializer() to user.replace("\"following\":false", "\"following\":\"true\""),
            NexusUser.serializer() to user.replace("\"friends\":0", "\"friends\":0,\"bookmarks\":\"0\""),
        )
        for ((serializer, text) in refused) {
            check(text != post && text != user) { "the replacement did not apply" }
            assertThrows(text, SerializationException::class.java) { json.decodeFromString(serializer, text) }
        }
        // A bare value still decodes, and a null still takes iOS's default.
        assertEquals(123L, json.decodeFromString(NexusPost.serializer(), post).details.indexedAt)
        val nulls = user.replace("\"friends\":0", "\"friends\":0,\"bookmarks\":null")
        assertEquals(0L, json.decodeFromString(NexusUser.serializer(), nulls).counts.bookmarks)
        val tag = """{"label":"x","taggers":[],"taggers_count":1,"relationship":null}"""
        assertFalse(json.decodeFromString(NexusTag.serializer(), tag).relationship)
        val deleted = post.replace("\"kind\":", "\"deleted\":null,\"kind\":")
        assertNull(json.decodeFromString(NexusPost.serializer(), deleted).details.deleted)
        assertEquals(true, json.decodeFromString(NexusPost.serializer(), post.replace("\"kind\":", "\"deleted\":true,\"kind\":")).details.deleted)
    }

    @Test
    fun anElementWithAQuotedValueIsDroppedFromAnArray() {
        val good = Fixtures.userJson(AUTHOR_A, "A")
        val quotedBool = Fixtures.userJson(AUTHOR_B, "B").replace("\"followed_by\":false", "\"followed_by\":\"false\"")
        val quotedNumber = Fixtures.userJson(Fixtures.AUTHOR_C, "C").replace("\"indexed_at\":1789500000000", "\"indexed_at\":\"1789500000000\"")

        val users = json.decodeFromString(LossyListSerializer(NexusUser.serializer()), "[$quotedBool,$good,$quotedNumber]")

        assertEquals(listOf(AUTHOR_A), users.map { it.details.id })
    }
}
