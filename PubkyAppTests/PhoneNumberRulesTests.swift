import Testing
@testable import PubkyApp

/// The web's phone rule (`libs/phone/phone.ts`) over PhoneNumberKit. The only number spelled out is `+1 201 555 0123`, in
/// the North American 555-01xx fictional range; any other country's numbers are the library's own examples.
@MainActor
struct PhoneNumberRulesTests {
    static let number = "+12015550123"

    @Test(arguments: ["+12015550123", "+1 201 555 0123", "  +1 201 555 0123\n"])
    func aValidMobileNumberComesBackInE164(input: String) {
        #expect(PhoneNumberRules.e164(from: input) == Self.number)
    }

    /// Only ASCII spaces are dropped (web `E164_DIGITS_ONLY` after `replaceAll(' ', '')`): any other punctuation, a missing
    /// or doubled `+`, a letter or a digit of another script makes the number invalid. The Arabic-Indic digits are the ones
    /// that need the rule's `[0-9]`: PhoneNumberKit itself reads them as digits and would accept the number.
    @Test(arguments: [
        "+1 (201) 555-0123",
        "+1-201-555-0123",
        "+1.201.555.0123",
        "12015550123",
        "++12015550123",
        "+1 201 555 012a",
        "+１２０１５５５０１２３",
        "+١٢٠١٥٥٥٠١٢٣",
        "",
        "+",
    ])
    func onlySpacesAreDropped(input: String) {
        #expect(PhoneNumberRules.e164(from: input) == nil)
    }

    @Test func anIncompleteNumberIsRefused() {
        #expect(PhoneNumberRules.e164(from: "+1 201 555 012") == nil)
    }

    /// The web checks libphonenumber-js's `/mobile` bundle, so a landline is refused.
    @Test func aLandlineIsRefused() throws {
        let landline = try #require(PhoneNumberRules.exampleE164(region: "GB", mobile: false))
        #expect(PhoneNumberRules.e164(from: landline) == nil)
    }

    @Test func anArgentineMobileWithoutItsNineGetsIt() throws {
        let mobile = try #require(PhoneNumberRules.exampleE164(region: "AR", mobile: true))
        #expect(mobile.hasPrefix("+549"))
        let withoutNine = "+54" + mobile.dropFirst(4)
        #expect(PhoneNumberRules.e164(from: withoutNine) == mobile)
    }
}
