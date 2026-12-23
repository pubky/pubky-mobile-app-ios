package app.pubky.signup

import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType

/** Which numbers a code may be sent to: iOS `PhoneNumberRules` and web `libs/phone/phone.ts`, over Google's libphonenumber. */
object PhoneNumberRules {
    /** `[0-9]`, not `\d`, which on Android also matches the digits of other scripts. */
    private val INTERNATIONAL = Regex("\\+[0-9]*")
    private const val ARGENTINA = 54

    /** Reads its metadata file by file, each on first use. */
    private val numbers: PhoneNumberUtil by lazy { PhoneNumberUtil.getInstance() }

    /**
     * [input] in E.164 when it is a valid mobile number, else null. Spaces are dropped; anything but one leading `+` and
     * ASCII digits is invalid. An Argentine number without the mobile `9` after `+54` gets it and is checked again.
     */
    fun e164(input: String): String? {
        val text = input.trim().replace(" ", "")
        if (!INTERNATIONAL.matches(text)) return null
        mobile(text)?.let { return it }
        val parsed = parse(text)?.takeIf { it.countryCode == ARGENTINA } ?: return null
        val national = parsed.nationalNumber.toString()
        return if (national.startsWith("9")) null else mobile("+${ARGENTINA}9$national")
    }

    /** Null also for a number that is not valid: it has no type. */
    private fun mobile(text: String): String? {
        val number = parse(text) ?: return null
        return when (numbers.getNumberType(number)) {
            PhoneNumberType.MOBILE, PhoneNumberType.FIXED_LINE_OR_MOBILE -> numbers.format(number, PhoneNumberFormat.E164)
            else -> null
        }
    }

    /** The region is only for numbers without a `+`. The error is dropped. */
    private fun parse(text: String) = try {
        numbers.parse(text, null)
    } catch (_: NumberParseException) {
        null
    }
}
