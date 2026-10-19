import Foundation
import Testing
@testable import PubkyApp

private func details(links: [NexusUserDetails.Link]?) -> NexusUserDetails {
    NexusUserDetails(id: SDKFixtures.pubky, name: "Satoshi", bio: "", image: nil, links: links, status: nil, indexedAt: 0)
}

/// SplitMix64: the same words on every run, for a draw that must be reproducible.
private struct SeededGenerator: RandomNumberGenerator {
    var state: UInt64

    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

/// A generator stuck on the largest word, which draws the last item of every range: the nouns collide unless the
/// second draw leaves the first noun out. (Stuck on a small word, the standard library's own rejection loop never ends.)
private struct MaxGenerator: RandomNumberGenerator {
    mutating func next() -> UInt64 { .max }
}

/// The Edit profile form's rules, as the web's (`useProfileForm.tsx`, `user.validator.ts`, `profileLinks.ts`,
/// `safeExternalUrl.ts`, `DialogAddLink.tsx`).
struct ProfileFormRulesTests {
    // MARK: Random name

    @Test func aRandomUsernameIsAnAdjectiveAndTwoDifferentNouns() {
        for seed in 0..<500 {
            var generator = SeededGenerator(state: UInt64(seed))
            let parts = ProfileFormRules.randomUsername(using: &generator).split(separator: "-").map(String.init)
            #expect(parts.count == 3, "Adjective-Noun-Noun")
            guard parts.count == 3 else { continue }
            #expect(ProfileFormRules.usernameAdjectives.contains(parts[0]))
            #expect(ProfileFormRules.usernameNouns.contains(parts[1]))
            #expect(ProfileFormRules.usernameNouns.contains(parts[2]))
            #expect(parts[1] != parts[2], "seed \(seed)")
        }
    }

    @Test func theNounsDifferEvenWhenTheGeneratorRepeatsItself() {
        var generator = MaxGenerator()
        let parts = ProfileFormRules.randomUsername(using: &generator).split(separator: "-")
        #expect(parts.count == 3)
        #expect(parts.count == 3 && parts[1] != parts[2], "the first noun is the last one: the second is another")
    }

    @Test func aRandomUsernameIsAValidName() {
        for _ in 0..<50 {
            #expect(ProfileFormRules.nameError(ProfileFormRules.randomUsername()) == nil)
        }
    }

    @Test func theUsernameListsAreTheWebs() {
        #expect(ProfileFormRules.usernameAdjectives.count == 30)
        #expect(ProfileFormRules.usernameAdjectives.first == "Blue")
        #expect(ProfileFormRules.usernameAdjectives.last == "Mystic")
        #expect(ProfileFormRules.usernameNouns.count == 40)
        #expect(ProfileFormRules.usernameNouns.first == "Rabbit")
        #expect(ProfileFormRules.usernameNouns.last == "Garden")
        #expect(Set(ProfileFormRules.usernameNouns).count == 40, "no repeated noun")
    }

    // MARK: Name and bio

    @Test func aNameIsThreeToFiftyCodePointsAfterTrimming() {
        #expect(ProfileFormRules.nameError("ab") == "Name must be at least 3 characters")
        #expect(ProfileFormRules.nameError("abc") == nil)
        #expect(ProfileFormRules.nameError(String(repeating: "a", count: 50)) == nil)
        #expect(ProfileFormRules.nameError(String(repeating: "a", count: 51)) == "Name must be no more than 50 characters")
        #expect(ProfileFormRules.nameError("  ab  ") == "Name must be at least 3 characters", "surrounding spaces do not count")
        #expect(ProfileFormRules.nameError("  abc  ") == nil)
    }

    @Test func anEmojiIsOneCodePoint() {
        #expect(ProfileFormRules.nameError("ab😀") == nil, "3 code points (4 UTF-16 units), as zod 4 and specs count")
        #expect(ProfileFormRules.nameError("a😀") == "Name must be at least 3 characters", "2 code points, though 3 UTF-16 units")
        #expect(ProfileFormRules.nameError(String(repeating: "😀", count: 50)) == nil, "50 code points, 100 UTF-16 units")
        #expect(ProfileFormRules.nameError(String(repeating: "😀", count: 51)) == "Name must be no more than 50 characters")
        #expect(ProfileFormRules.nameError("👨‍👩‍👧") == nil, "a family emoji is 5 code points")
        #expect(ProfileFormRules.bioError(String(repeating: "😀", count: 160)) == nil)
        #expect(ProfileFormRules.bioError(String(repeating: "😀", count: 161)) == "Bio must be no more than 160 characters")
        #expect(ProfileFormRules.newLinkLabelError(String(repeating: "😀", count: 60)) == "Alphanumeric only", "60 code points pass the length")
        #expect(ProfileFormRules.newLinkLabelError(String(repeating: "😀", count: 101)) == "Max 100 characters")
        #expect(ProfileFormRules.length("ab😀") == 3)
    }

    @Test func deletedIsReserved() {
        #expect(ProfileFormRules.nameError("[DELETED]") == "This name is reserved")
        #expect(ProfileFormRules.nameError(" [DELETED] ") == "This name is reserved", "trimmed first")
        #expect(ProfileFormRules.nameError("[deleted]") == nil, "exact, as the web's isReservedUserName")
    }

    @Test func aBioIsAtMost160CodePointsAndMayBeEmpty() {
        #expect(ProfileFormRules.bioError("") == nil)
        #expect(ProfileFormRules.bioError("   ") == nil)
        #expect(ProfileFormRules.bioError(String(repeating: "b", count: 160)) == nil)
        #expect(ProfileFormRules.bioError(String(repeating: "b", count: 161)) == "Bio must be no more than 160 characters")
    }

    // MARK: Links

    @Test func savedTitlesAreUpperCasedAndNoLinksMeansTheTwoDefaults() {
        let saved = ProfileFormRules.formLinks(from: details(links: [.init(title: "bitcoin.org", url: "https://bitcoin.org")]))
        #expect(saved == [ProfileFormRules.Link(label: "BITCOIN.ORG", url: "https://bitcoin.org")])
        let none = [ProfileFormRules.Link(label: "WEBSITE", url: ""), ProfileFormRules.Link(label: "X (TWITTER)", url: "")]
        #expect(ProfileFormRules.formLinks(from: details(links: nil)) == none)
        #expect(ProfileFormRules.formLinks(from: details(links: [])) == none)
    }

    @Test(arguments: [
        ("X (TWITTER)", "@satoshi", "https://x.com/satoshi"),
        ("X (TWITTER)", "satoshi", "https://x.com/satoshi"),
        ("X (TWITTER)", "  @satoshi  ", "https://x.com/satoshi"),
        ("TWITTER", "@sat_oshi1", "https://x.com/sat_oshi1"),
        ("X (TWITTER)", "@toolonghandle1234", "@toolonghandle1234"),
        ("X (TWITTER)", "https://x.com/satoshi", "https://x.com/satoshi"),
        ("WEBSITE", "@satoshi", "@satoshi"),
        ("X (TWITTER)", "", ""),
        ("X (TWITTER)", "s\u{332}atoshi", "s\u{332}atoshi"),
    ])
    func anXHandleBecomesItsProfileURL(label: String, url: String, expected: String) {
        #expect(ProfileFormRules.normalizedURL(label: label, url: url) == expected)
    }

    @Test func theHandleIsRewrittenBeforeTheSchemeCheck() {
        #expect(ProfileFormRules.linkURLError(label: "X (TWITTER)", url: "@satoshi") == nil)
        #expect(ProfileFormRules.linkURLError(label: "X (TWITTER)", url: "@toolonghandle1234") == "Invalid URL")
        #expect(ProfileFormRules.linkURLError(label: "WEBSITE", url: "@satoshi") == "Invalid URL", "only the X row")
        #expect(ProfileFormRules.linkURLError(label: "WEBSITE", url: "") == nil, "an empty row is fine")
        #expect(ProfileFormRules.linkURLError(label: "WEBSITE", url: "   ") == nil)
    }

    @Test(arguments: [
        ("https://x.com", true),
        ("HTTPS://X.COM", true),
        ("http://example.com/a?b=c", true),
        ("mailto:a@b.c", true),
        ("tel:+1", true),
        ("  https://x.com  ", true),
        ("ftp://x", false),
        ("javascript:alert(1)", false),
        ("example.com", false),
        ("https://", false),
        ("", false),
    ])
    func onlyWebMailAndPhoneLinksAreAllowed(url: String, allowed: Bool) {
        #expect(ProfileFormRules.isAllowedLinkURL(url) == allowed)
        #expect((ProfileFormRules.linkURLError(label: "WEBSITE", url: url) == nil) == (allowed || url.isEmpty))
    }

    @Test func aRowsIdentityIsNotPartOfItsValue() {
        let first = ProfileFormRules.Link(label: "WEBSITE", url: "https://example.com")
        let second = ProfileFormRules.Link(label: "WEBSITE", url: "https://example.com")
        #expect(first == second, "the same link")
        #expect(first.id != second.id, "two rows")
        var edited = first
        edited.url = "https://example.org"
        #expect(edited.id == first.id, "an edit keeps the row")
    }

    @Test func aSaveWritesNormalisedLinksWithoutTheEmptyOnes() {
        let rows = [
            ProfileFormRules.Link(label: "WEBSITE", url: ""),
            ProfileFormRules.Link(label: "X (TWITTER)", url: " @satoshi "),
            ProfileFormRules.Link(label: "Blog", url: " https://blog.example "),
        ]
        #expect(ProfileFormRules.savedLinks(rows) == [
            ProfileFormRules.Link(label: "X (TWITTER)", url: "https://x.com/satoshi"),
            ProfileFormRules.Link(label: "Blog", url: "https://blog.example"),
        ])
    }

    // MARK: The profile's Links section

    @Test func theLinksSectionShowsOnlyWhatTheWebWouldOpen() throws {
        let rows = ProfileLinkRow.rows([
            NexusUserDetails.Link(title: "Site", url: " https://example.com/a "),
            NexusUserDetails.Link(title: "Files", url: "ftp://files.example"),
            NexusUserDetails.Link(title: "Script", url: "javascript:alert(1)"),
            NexusUserDetails.Link(title: "Hostless", url: "https:///path"),
            NexusUserDetails.Link(title: "Mail", url: "mailto:satoshi@example.com"),
            NexusUserDetails.Link(title: "Phone", url: "tel:+15551234567"),
            NexusUserDetails.Link(title: "Handle", url: "@satoshi"),
        ])
        #expect(rows.map(\.title) == ["Site", "Mail", "Phone"], "the scheme check, as the web's getSafeExternalUrl")
        #expect(rows[0].url.absoluteString == "https://example.com/a", "trimmed")
        #expect(rows[1].url.scheme == "mailto" && ExternalLinkPolicy.bypassesConfirmation(rows[1].url), "opened directly")
        #expect(rows[2].url.scheme == "tel" && ExternalLinkPolicy.bypassesConfirmation(rows[2].url))
        #expect(!ExternalLinkPolicy.bypassesConfirmation(rows[0].url), "a web link elsewhere asks first")
    }

    @Test func theLinksSectionKeepsEveryRowInOrder() {
        let same = NexusUserDetails.Link(title: "Site", url: "https://example.com")
        let rows = ProfileLinkRow.rows([NexusUserDetails.Link(title: "", url: "https://blog.example/post"), same, same])
        #expect(rows.map(\.title) == ["blog.example", "Site", "Site"], "untitled: its host; two rows may share a URL (keyed by position)")
    }

    @Test func noOpenableLinkIsTheEmptyState() {
        #expect(ProfileLinkRow.rows(nil).isEmpty && ProfileLinkRow.rows([]).isEmpty)
        #expect(ProfileLinkRow.rows([NexusUserDetails.Link(title: "Files", url: "ftp://files.example")]).isEmpty)
        #expect(ProfileLinkRow.emptyMessage == "No links added yet.", "the web's copy")
    }

    // MARK: "Add link" dialog

    @Test func theDialogLabelIsAsciiLettersAndDigits() {
        #expect(ProfileFormRules.newLinkLabelError("Twitter") == nil)
        #expect(ProfileFormRules.newLinkLabelError(" Twitter ") == nil, "trimmed")
        #expect(ProfileFormRules.newLinkLabelError("") == "Label is required")
        #expect(ProfileFormRules.newLinkLabelError("   ") == "Label is required")
        #expect(ProfileFormRules.newLinkLabelError("My Site") == "Alphanumeric only")
        #expect(ProfileFormRules.newLinkLabelError("Café") == "Alphanumeric only", "ASCII only")
        #expect(ProfileFormRules.newLinkLabelError("a\u{332}") == "Alphanumeric only", "a letter with a combining mark is not ASCII")
        #expect(ProfileFormRules.newLinkLabelError(String(repeating: "a", count: 100)) == nil)
        #expect(ProfileFormRules.newLinkLabelError(String(repeating: "a", count: 101)) == "Max 100 characters")
    }

    @Test func theDialogURLIsCheckedThenCapped() {
        let base = "https://example.com/"
        let ok = base + String(repeating: "a", count: 300 - base.count)
        #expect(ProfileFormRules.newLinkURLError(ok) == nil, "300 UTF-16 units")
        #expect(ProfileFormRules.newLinkURLError(ok + "a") == "Max 300 characters")
        #expect(ProfileFormRules.newLinkURLError("example.com") == "Invalid URL")
        #expect(ProfileFormRules.newLinkURLError("") == "Invalid URL")
        #expect(ProfileFormRules.newLinkURLError("@satoshi") == "Invalid URL", "no handle rewrite in the dialog")
        #expect(ProfileFormRules.newLinkURLError("ftp://" + String(repeating: "a", count: 400)) == "Invalid URL", "the scheme first")
    }

    /// The one validation limit in UTF-16 units: the web's `url.length` refine, not zod's `max`. Emoji are one code point
    /// but two units, so this would pass if the limit counted code points.
    @Test func theDialogURLLimitCountsUTF16Units() throws {
        let base = "https://example.com/"
        let fits = base + String(repeating: "😀", count: 140)
        try #require(ProfileFormRules.isAllowedLinkURL(fits), "URLComponents takes a non-ASCII path (iOS 17 and later encode it)")
        #expect(fits.utf16.count == 300 && fits.unicodeScalars.count == 160)
        #expect(ProfileFormRules.newLinkURLError(fits) == nil, "300 UTF-16 units")
        let over = fits + "😀"
        #expect(ProfileFormRules.newLinkURLError(over) == "Max 300 characters", "302 UTF-16 units, though only 161 code points")
    }

    @Test func cappingCutsUTF16UnitsWithoutSplittingAPairOrTrimming() {
        #expect(ProfileFormRules.capped(String(repeating: "a", count: 101), to: 100) == String(repeating: "a", count: 100))
        #expect(ProfileFormRules.capped("abc", to: 100) == "abc")
        let straddling = String(repeating: "a", count: 99) + "😀"
        #expect(ProfileFormRules.capped(straddling, to: 100) == String(repeating: "a", count: 99), "the emoji would need units 100 and 101")
        #expect(ProfileFormRules.capped(String(repeating: "a", count: 98) + "😀", to: 100).utf16.count == 100, "it fits")
        #expect(ProfileFormRules.capped("  spaced  ", to: 100) == "  spaced  ", "no trimming")
        #expect(ProfileFormRules.capped("  spaced  ", to: 4) == "  sp")
    }
}
