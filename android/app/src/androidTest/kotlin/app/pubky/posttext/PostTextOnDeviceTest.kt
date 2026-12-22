package app.pubky.posttext

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** What depends on the regex engine, on Android's own (ICU): the JVM tests of the parser run on another. */
@RunWith(AndroidJUnit4::class)
class PostTextOnDeviceTest {
    /** A pattern that ignores case takes `ſ` (U+017F) for an `s`, here as on the JVM. */
    @Test
    fun aSchemeThatOnlyLooksLikeHttpsIsNoLink() {
        val address = "http\u017F://example.com"
        assertNull(WebUrl.parse(address))
        assertEquals(RichText.plain("see $address"), PostContentParser.parse("see $address"))
    }
}
