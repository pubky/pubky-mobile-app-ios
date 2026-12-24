package app.pubky.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** The JSON inside the encrypted files: iOS's `SessionRecordCodingTests`, and the pending sign-in's fields. */
class RecordCodingTest {
    private fun decodeSession(json: String) = SessionRecordCoding.decode(json.encodeToByteArray())
    private fun decodePending(json: String) = PendingFlowCoding.decode(json.encodeToByteArray())

    @Test
    fun aSessionIsEncodedAsOnIosAndReadBack() {
        val json = """{"pubky":"synthetic-pubky","schema":1,"sessionSecret":"synthetic-secret","strategy":"grant"}"""
        assertEquals(json, SessionRecordCoding.encode(testSession).decodeToString())
        assertEquals(SessionRead.Supported(testSession), decodeSession(json))
    }

    @Test
    fun aSessionThisBuildCannotInterpretIsUnsupportedNotLost() {
        fun record(schema: String, strategy: String) =
            """{"pubky":"p","schema":$schema,"sessionSecret":"s","strategy":"$strategy"}"""
        assertEquals(SessionRead.Unsupported(2, "grant"), decodeSession(record("2", "grant")))
        assertEquals(SessionRead.Unsupported(1, "magic"), decodeSession(record("1", "magic")))
        assertEquals("no Android build wrote a cookie", SessionRead.Unsupported(1, "cookie"), decodeSession(record("1", "cookie")))
        assertEquals("a quoted number", SessionRead.Unsupported(null, "grant"), decodeSession(record("\"1\"", "grant")))
        assertEquals("no pubky or secret", SessionRead.Unsupported(1, "grant"), decodeSession("""{"schema":1,"strategy":"grant"}"""))
        for (garbage in listOf("", "nope", "[]", "{\"schema\":")) {
            assertEquals(garbage, SessionRead.Unsupported(null, null), decodeSession(garbage))
        }
    }

    @Test
    fun aFieldAddedByALaterBuildIsIgnored() {
        val json = """{"later":true,"pubky":"synthetic-pubky","schema":1,"sessionSecret":"synthetic-secret","strategy":"grant"}"""
        assertEquals(SessionRead.Supported(testSession), decodeSession(json))
    }

    @Test
    fun aPendingSignInIsEncodedAsRecordedAndReadBack() {
        assertEquals(PENDING_JSON, PendingFlowCoding.encode(testPendingFlow).decodeToString())
        assertEquals(testPendingFlow, decodePending(PENDING_JSON))

        val signIn = testPendingFlow.copy(isSignUp = false, inviteCodeHash = null)
        assertEquals(signIn, PendingFlowCoding.decode(PendingFlowCoding.encode(signIn)))
    }

    @Test
    fun aFieldALaterBuildAddedToAPendingSignInIsIgnored() {
        assertEquals(testPendingFlow, decodePending(PENDING_JSON.replaceFirst("{", "{\"later\":[1],")))
    }

    @Test
    fun aPendingSignInThisBuildCannotReadIsNull() {
        val broken = listOf(
            "nope",
            PENDING_JSON.replace("\"schema\":1", "\"schema\":2"),
            PENDING_JSON.replace("00000000-0000-4000-8000-000000000001", "not-a-uuid"),
            PENDING_JSON.replace("\"flowState\"", "\"other\""),
            PENDING_JSON.replace("\"synthetic-invite-hash\"", "7"),
        )
        for (json in broken) assertNull(json, decodePending(json))
    }

    @Test
    fun textThatUtf8WouldChangeIsRefusedWithoutBeingQuoted() {
        val error = assertThrows(SessionStoreException::class.java) {
            SessionRecordCoding.encode(StoredSession("synthetic-pubky", "synthetic-secret\uD800"))
        }
        assertEquals(StoreFailure.Source.ENCODING, error.failure.source)
        assertFalse(error.stackTraceToString().contains("synthetic-"))
    }

    @Test
    fun recordsAndWhatHoldsThemPrintAsRedacted() {
        val printed = listOf(
            testSession,
            SessionRead.Supported(testSession),
            testPendingFlow,
            PendingFlowRead.Found(testPendingFlow),
            RecordRead.Found("synthetic-secret".encodeToByteArray()),
        ).joinToString()
        assertFalse(printed, printed.contains("synthetic"))
        assertEquals("StoredSession(<redacted>)", testSession.toString())
        assertEquals("PendingFlowRecord(<redacted>)", testPendingFlow.toString())
    }

    private companion object {
        const val PENDING_JSON =
            """{"schema":1,"attemptID":"00000000-0000-4000-8000-000000000001","isSignUp":true,""" +
                """"createdAt":1790000000000,"authorizationURL":"pubkyauth://synthetic?secret=synthetic",""" +
                """"flowState":"synthetic-flow-state","clientID":"synthetic.client","homeserver":"synthetic-homeserver",""" +
                """"relay":"https://relay.invalid/inbox","inviteCodeHash":"synthetic-invite-hash"}"""
    }
}
