package app.pubky.compose

import app.pubky.compose.ComposeRules.Edited
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `MentionQueryTests`, themselves ported from the web's. */
class MentionRulesTest {
    private val wholePubky = "o1gg96ewuojmopcjbz8895478wenhuj8okomrf4w6f97puo18t7o"

    private fun query(text: String, caret: Int = text.length) = MentionRules.query(text, caret)

    private fun assertQuery(name: String?, id: String?, range: IntRange, text: String, caret: Int = text.length) =
        assertEquals("“$text” at $caret", MentionQuery(name, id, range), query(text, caret))

    private fun assertCompletes(expected: String, after: String, text: String, caret: Int = text.length) =
        assertEquals("“$text” at $caret", Edited(expected + after, expected.length), MentionRules.complete("abc", text, caret))

    @Test
    fun aNameIsWhatFollowsTheLastAtUpToTheCaret() {
        for ((text, name) in listOf(
            "Hello @ab" to "ab",
            "Hello @alice and @bob" to "bob",
            "@john" to "john",
            "Hello @john_doe-123" to "john_doe-123",
            "contact email@example.com" to "example.com",
            "Hello @John Carvalho" to "John Carvalho",
            "Hello @John  Carvalho  " to "John  Carvalho",
            "Hello @María José" to "María José",
            "Hello @O’Brien" to "O’Brien",
            "@ab ".repeat(500) + "@jo" to "jo",
        )) {
            assertQuery(name, null, text.lastIndexOf('@') until text.length, text)
        }
    }

    @Test
    fun anythingElseIsNoMention() {
        val none = listOf(
            "", "   \n\t  ", "Hello world", "Hello @", "Hello @a", "Hello @ J", "Hello @John\nCarvalho", "Hello @John\n",
            "Thanks @John Carvalho, see you", "Hello pk:", "Hello pk:ab", "Hello pubky", "Hello pubkyab", "pk:user123 is here",
            "pubkyuser123 is here", "Hello pubky:abc123", "Hello pubkyabc\n", "pubkyabc\u00A0", "Hello pk:$wholePubky", "Hello pubky${wholePubky}extra",
        )
        for (text in none) assertNull("“$text”", query(text))
    }

    @Test
    fun anIdIsWhatFollowsPkOrPubky() {
        assertQuery(null, "abc", 6..11, "Hello pk:abc")
        assertQuery(null, "user2", 20..29, "Hello pubkyuser1 or pubkyuser2")
        // Upper case is no key, so its length says nothing.
        assertQuery(null, "O" + wholePubky.drop(1), 0..54, "pk:O" + wholePubky.drop(1))
    }

    @Test
    fun aTailCanBeBothANameAndAnIdWhichIsThenWhatIsReplaced() {
        assertQuery("john pubkyuser123", "user123", 12..23, "Hello @john pubkyuser123")
        assertQuery("pubkyabc", "abc", 7..14, "Hello @pubkyabc")
        assertQuery(null, "user1", 13..20, "@alice hello pk:user1")
        assertQuery("bob", null, 15..18, "pk:user1 hello @bob")
    }

    @Test
    fun itEndsAtTheCaretWhateverFollows() {
        assertQuery("jo", null, 6..8, "Hello @jo world", caret = 9)
        assertQuery("jo", null, 6..9, "Hello @jo world", caret = 10)
        assertQuery(null, "abc", 6..11, "Hello pk:abc world", caret = 12)
        assertQuery("jo", null, 6..8, "Hello @jo", caret = 999)
        assertNull(query("Hello @john", caret = 6))
        assertNull(query("Hello @jo", caret = -5))
        assertNull("the caret inside the rocket", query("Hello @🚀x", caret = 8))
    }

    @Test
    fun anEmojiInANameSurvives() {
        for (name in listOf("🚀Alice", "Rocket🚀", "👩🏽‍💻 Alice", "🇷🇸 Alice", "✌️ Alice", "#️⃣Alice", "*️⃣Alice", "🏴󠁧󠁢󠁥󠁮󠁧󠁿 Alice")) {
            val typed = "Hello @$name"
            assertQuery(name, null, 6 until typed.length, "$typed remaining", typed.length)
            assertCompletes("Hello pubkyabc ", " remaining", "$typed remaining", typed.length)
        }
    }

    @Test
    fun aChoiceIsWrittenOverTheMentionWithTheCaretAfterIt() {
        for (typed in listOf("@john", "@", "@John ", "@John Carvalho", "pk:abc", "pk:", "pubkyabc")) assertCompletes("Hello pubkyabc ", "", "Hello $typed")
        assertCompletes("@john pubkyabc ", "", "@john pk:ab")
        assertCompletes("Hello pubkyabc ", " world", "Hello @jo world", caret = 9)
        assertCompletes("Hello pubkyabc ", "hn", "Hello @john", caret = 9)
        assertCompletes("🚀 pubkyabc ", " 🚀", "🚀 @jo 🚀", caret = 6)
    }

    @Test
    fun withoutAMentionItGoesInAtTheCaretApartFromTheWordBefore() {
        assertCompletes("Hello world pubkyabc ", "", "Hello world")
        assertCompletes("pubkyabc ", "", "")
        assertCompletes("Hello\npubkyabc ", "", "Hello\n")
        assertCompletes("Hello pubkyabc ", " @john", "Hello @john", caret = 5)
        assertCompletes("a pubkyabc ", "🚀b", "a🚀b", caret = 2)
    }

    @Test
    fun aNameNobodyHasIsKnownToHaveNobodyFurtherOn() {
        for (query in listOf("rocket", "Rocket", "rockets", "rocket ", "rocket-x")) assertTrue(query, MentionRules.isWithinEmptyPrefix(query, "rocket"))
        for (query in listOf("rocket🚀", "rocketé", "rocke", "other", "rocket~", "rocket\u0301")) {
            assertFalse(query, MentionRules.isWithinEmptyPrefix(query, "rocket"))
        }
    }

    @Test
    fun onlyTypingOnAtTheCaretContinuesAMention() {
        fun continues(before: String, caret: Int, after: String, newCaret: Int) =
            MentionRules.continuesAttempt(Edited(before, caret), Edited(after, newCaret))
        assertTrue(continues("@zz", 3, "@zzz", 4))
        assertTrue(continues("Hi @zz tail", 6, "Hi @zzz tail", 7))
        assertFalse("backspace", continues("@zzz", 4, "@zz", 3))
        assertFalse("nothing typed", continues("@zzz", 4, "@zzz", 4))
        assertFalse("another start", continues("@zz", 3, "@yzz", 4))
        assertFalse("another end", continues("@zz tail", 3, "@zzz tails", 4))
        assertFalse("another mention", continues("@zz", 3, "@zz @zz", 7))
    }

    @Test
    fun whatIsTypedIsNotPrinted() = assertFalse("john" in query("@john").toString() || "john" in Edited("@john", 0).toString())
}
