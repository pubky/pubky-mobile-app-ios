package app.pubky.posttext

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** What depends on Android's own regex engine (ICU), which the JVM tests of the parser cannot show. */
@RunWith(AndroidJUnit4::class)
class PostTextOnDeviceTest {
    /** Ignoring case, ICU takes `ſ` (U+017F) for an `s`; the JVM's engine does not. */
    @Test
    fun aSchemeThatOnlyLooksLikeHttpsIsNoLink() {
        val address = "http\u017F://example.com"
        assertNull(WebUrl.parse(address))
        assertEquals(RichText.plain("see $address"), PostContentParser.parse("see $address"))
    }
}
