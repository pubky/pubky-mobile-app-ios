import Foundation
import PhoneNumberKit

/// Web `parsePhoneNumber` (`libs/phone/phone.ts`, libphonenumber-js `/mobile`) over PhoneNumberKit (Google's libphonenumber
/// metadata). Main actor: `PhoneNumberUtility` is not `Sendable`, and it loads its metadata file once, on first use.
@MainActor
enum PhoneNumberRules {
    private static let utility = PhoneNumberUtility()

    /// The number in E.164 when it is a valid mobile number, else nil. Whitespace is trimmed and spaces dropped; anything but
    /// one leading `+` and ASCII digits is invalid (web `E164_DIGITS_ONLY`). An Argentine number without the mobile `9`
    /// after `+54` gets it and is checked again (web `tryNormalizeArgentinaMobile`).
    static func e164(from input: String) -> String? {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: " ", with: "")
        // `[0-9]`, not `\d`: a Swift `\d` also matches digits of other scripts.
        guard text.wholeMatch(of: #/\+[0-9]*/#.matchingSemantics(.unicodeScalar)) != nil else { return nil }
        if let mobile = mobileE164(text) { return mobile }

        // The region is only a default for numbers without a `+`; this one has it. Argentina's calling code is 54.
        guard let parsed = try? utility.parse(text, withRegion: "AR", ignoreType: true), parsed.countryCode == 54 else { return nil }
        let national = String(parsed.nationalNumber)
        guard !national.hasPrefix("9") else { return nil }
        return mobileE164("+549" + national)
    }

    /// `text` (a `+` and digits) as E.164 when it parses as a mobile number (or one that may be a mobile or a fixed line).
    /// The region is always given: the default one reads the Contacts framework.
    private static func mobileE164(_ text: String) -> String? {
        guard let number = try? utility.parse(text, withRegion: "US") else { return nil }
        guard number.type == .mobile || number.type == .fixedOrMobile else { return nil }
        return utility.format(number, toType: .e164)
    }

    #if DEBUG
    /// The library's own example number for a region, mobile or fixed line, in E.164: for tests that must not spell out a
    /// number someone may own.
    static func exampleE164(region: String, mobile: Bool) -> String? {
        guard let number = utility.getExampleNumber(forCountry: region, ofType: mobile ? .mobile : .fixedLine) else { return nil }
        return utility.format(number, toType: .e164)
    }
    #endif
}
