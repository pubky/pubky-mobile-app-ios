package app.pubky.signup

import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `PhoneNumberRulesTests`. Numbers of other countries are the library's own examples. */
class PhoneNumberRulesTest {
    private fun example(region: String, type: PhoneNumberType): String {
        val numbers = PhoneNumberUtil.getInstance()
        return numbers.format(checkNotNull(numbers.getExampleNumberForType(region, type)), PhoneNumberFormat.E164)
    }

    @Test
    fun aValidMobileNumberComesBackInE164() {
        for (input in listOf(NUMBER, TYPED_NUMBER, "  $TYPED_NUMBER\n")) assertEquals(NUMBER, PhoneNumberRules.e164(input))
        val british = example("GB", PhoneNumberType.MOBILE)
        assertEquals(british, PhoneNumberRules.e164(british))
    }

    @Test
    fun onlySpacesAreDropped() {
        val refused = listOf(
            "+1 (201) 555-0123", "+1-201-555-0123", "+1.201.555.0123", "12015550123", "++12015550123", "+1 201 555 012a",
            "+１２０１５５５０１２３", "+١٢٠١٥٥٥٠١٢٣", "", "+",
        )
        for (input in refused) assertNull(input, PhoneNumberRules.e164(input))
    }

    @Test
    fun anIncompleteNumberOrALandlineIsRefused() {
        assertNull(PhoneNumberRules.e164("+1 201 555 012"))
        assertNull(PhoneNumberRules.e164(example("GB", PhoneNumberType.FIXED_LINE)))
    }

    @Test
    fun anArgentineMobileWithoutItsNineGetsIt() {
        val mobile = example("AR", PhoneNumberType.MOBILE)
        assertTrue(mobile, mobile.startsWith("+549"))
        assertEquals(mobile, PhoneNumberRules.e164("+54" + mobile.drop(4)))
    }
}
