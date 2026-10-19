import Foundation

/// The rules of the Edit profile form, ported from the web (`useProfileForm.tsx`, `user.validator.ts`,
/// `profileLinks.ts`, `safeExternalUrl.ts`, `DialogAddLink.tsx`). Pure: no IO, no state.
///
/// The name, bio and link label limits count Unicode code points, after trimming whitespace and newlines: zod 4 measures
/// `min`/`max` with `codePointLength`, and specs counts `chars()`. Two things count UTF-16 units, as on the web: the
/// fields' input caps (`capped`, like HTML `maxLength`) and the "Add link" URL limit (a refine on `url.length`). The
/// limits come from the specs (`validationLimitsJson`), as the web's `config/user.ts` reads them. The patterns match
/// Unicode scalars, as the web's regexes match code units: a letter with a combining mark is not ASCII.
enum ProfileFormRules {
    /// One row of the Links section: the label shown above the field and its URL as typed.
    struct Link: Equatable, Identifiable, Sendable {
        /// The row's identity while the form is open, so deleting a row takes its field with it. Not part of `==`: two
        /// links with the same label and URL are equal.
        let id = UUID()
        var label: String
        var url: String

        static func == (lhs: Link, rhs: Link) -> Bool {
            lhs.label == rhs.label && lhs.url == rhs.url
        }
    }

    /// `userNameMinLength`.
    static let nameMinLength: Int = ComposeRules.specsLimit("userNameMinLength") ?? 3
    /// `userNameMaxLength`.
    static let nameMaxLength: Int = ComposeRules.specsLimit("userNameMaxLength") ?? 50
    /// `userBioMaxLength`.
    static let bioMaxLength: Int = ComposeRules.specsLimit("userBioMaxLength") ?? 160
    /// `userLinksMaxCount`: the "Add link" button is hidden at this many rows.
    static let maxLinks: Int = ComposeRules.specsLimit("userLinksMaxCount") ?? 5
    /// `userLinkTitleMaxLength`: the "Add link" dialog's label limit.
    static let linkLabelMaxLength: Int = ComposeRules.specsLimit("userLinkTitleMaxLength") ?? 100
    /// `userLinkUrlMaxLength`: the "Add link" dialog's URL limit (rows have none, as on the web).
    static let linkURLMaxLength: Int = ComposeRules.specsLimit("userLinkUrlMaxLength") ?? 300

    /// The name a tombstoned user shows (web `DELETED_USER_NAME`), so a live profile cannot take it.
    static let reservedName = "[DELETED]"
    /// The rows a profile with no saved links starts with (web `DEFAULT_LINKS`).
    static let defaultLinks = [Link(label: "WEBSITE", url: ""), Link(label: "X (TWITTER)", url: "")]

    // MARK: Random name

    /// Web `USERNAME_ADJECTIVES` (`utils.ts`), verbatim, in order.
    static let usernameAdjectives: [String] = [
        "Blue", "Red", "Green", "Golden", "Silver", "Purple", "Orange", "Pink", "Cosmic", "Bright",
        "Swift", "Noble", "Brave", "Calm", "Bold", "Wild", "Wise", "Lucky", "Happy", "Sunny",
        "Misty", "Rusty", "Dusty", "Frosty", "Mighty", "Gentle", "Clever", "Silent", "Ancient", "Mystic",
    ]
    /// Web `USERNAME_NOUNS` (`utils.ts`), verbatim, in order.
    static let usernameNouns: [String] = [
        "Rabbit", "Fox", "Wolf", "Bear", "Eagle", "Hawk", "Owl", "Tiger", "Lion", "Panda",
        "Koala", "Dolphin", "Falcon", "Phoenix", "Dragon", "Raven", "Sparrow", "Otter", "Badger", "Lynx",
        "Hat", "Star", "Moon", "Sun", "Cloud", "Storm", "Wave", "Stone", "Crystal", "Flame",
        "Frost", "Wind", "Thunder", "Shadow", "Light", "Blade", "Shield", "Crown", "Tower", "Garden",
    ]

    /// Web `generateRandomUsername`: "Adjective-Noun-Noun", the two nouns different. The second noun is drawn from the
    /// other nouns directly rather than redrawn until it differs, so the draw ends whatever the generator returns.
    static func randomUsername<G: RandomNumberGenerator>(using generator: inout G) -> String {
        let adjective = usernameAdjectives[Int.random(in: 0..<usernameAdjectives.count, using: &generator)]
        let first = Int.random(in: 0..<usernameNouns.count, using: &generator)
        var second = Int.random(in: 0..<(usernameNouns.count - 1), using: &generator)
        if second >= first { second += 1 }
        return "\(adjective)-\(usernameNouns[first])-\(usernameNouns[second])"
    }

    static func randomUsername() -> String {
        var generator = SystemRandomNumberGenerator()
        return randomUsername(using: &generator)
    }

    // MARK: Fields

    /// Web `nameSchema`: trimmed, 3–50 code points, not `[DELETED]`.
    static func nameError(_ name: String) -> String? {
        let value = trimmed(name)
        if length(value) < nameMinLength { return "Name must be at least \(nameMinLength) characters" }
        if length(value) > nameMaxLength { return "Name must be no more than \(nameMaxLength) characters" }
        if value == reservedName { return "This name is reserved" }
        return nil
    }

    /// Web `validateBio`: nothing to say about an empty bio, else at most 160 code points.
    static func bioError(_ bio: String) -> String? {
        let value = trimmed(bio)
        guard !value.isEmpty else { return nil }
        return length(value) > bioMaxLength ? "Bio must be no more than \(bioMaxLength) characters" : nil
    }

    // MARK: Links

    /// The rows the form starts with (web `getProfileFormLinks`): the saved links with their titles upper-cased, or the
    /// two defaults when there are none.
    static func formLinks(from details: NexusUserDetails) -> [Link] {
        let saved = (details.links ?? []).map { Link(label: $0.title.uppercased(), url: $0.url) }
        return saved.isEmpty ? defaultLinks : saved
    }

    /// The row that holds an X account (web `isXProfileLinkLabel`).
    static func isXLabel(_ label: String) -> Bool {
        label.uppercased().contains("TWITTER")
    }

    /// What a row's URL is checked and saved as (web `normalizeProfileLinkUrl`): trimmed, and in the X row a bare
    /// handle (`satoshi`, `@satoshi`) becomes `https://x.com/satoshi`.
    static func normalizedURL(label: String, url: String) -> String {
        let value = trimmed(url)
        guard isXLabel(label), !value.isEmpty,
              let match = value.wholeMatch(of: #/@?([A-Za-z0-9_]{1,15})/#.matchingSemantics(.unicodeScalar))
        else { return value }
        return "https://x.com/\(match.1)"
    }

    /// Web `getSafeExternalUrl`'s rule, shared by the form and the profile's Links section: an http(s) URL with a host,
    /// or a `mailto:` or `tel:` URL. Trimmed first.
    static func isAllowedLinkURL(_ url: String) -> Bool {
        guard let components = URLComponents(string: trimmed(url)), let scheme = components.scheme?.lowercased() else { return false }
        switch scheme {
        case "http", "https": return !(components.host ?? "").isEmpty
        case "mailto", "tel": return true
        default: return false
        }
    }

    /// A row's error (web `validateLinkUrl`): none for an empty URL, else "Invalid URL" unless the normalised URL is
    /// allowed. Rows have no length check, as on the web: an over-long one fails at specs.
    static func linkURLError(label: String, url: String) -> String? {
        guard !trimmed(url).isEmpty else { return nil }
        return isAllowedLinkURL(normalizedURL(label: label, url: url)) ? nil : "Invalid URL"
    }

    /// The links a save writes (web `UserValidator.checkLinks` after `normalizeProfileLinkUrl`): each URL normalised,
    /// the empty ones dropped, the labels as they are (specs trims the titles).
    static func savedLinks(_ links: [Link]) -> [Link] {
        links.compactMap { link in
            let url = normalizedURL(label: link.label, url: link.url)
            return url.isEmpty ? nil : Link(label: link.label, url: url)
        }
    }

    // MARK: "Add link" dialog

    /// Web `DialogAddLink` `labelSchema`: trimmed, 1–100 code points, ASCII letters and digits only.
    static func newLinkLabelError(_ label: String) -> String? {
        let value = trimmed(label)
        if value.isEmpty { return "Label is required" }
        if length(value) > linkLabelMaxLength { return "Max \(linkLabelMaxLength) characters" }
        if value.wholeMatch(of: #/[a-zA-Z0-9]+/#.matchingSemantics(.unicodeScalar)) == nil { return "Alphanumeric only" }
        return nil
    }

    /// Web `DialogAddLink` `urlSchema`: the scheme check, then at most 300 UTF-16 units (a refine on `url.length`, not
    /// zod's `max`). No `@handle` rewrite here.
    static func newLinkURLError(_ url: String) -> String? {
        let value = trimmed(url)
        if !isAllowedLinkURL(value) { return "Invalid URL" }
        if value.utf16.count > linkURLMaxLength { return "Max \(linkURLMaxLength) characters" }
        return nil
    }

    /// The first `units` UTF-16 units of `text`, never splitting a surrogate pair (the web field's `maxLength`).
    /// Whitespace is kept: the dialog trims only when it saves.
    static func capped(_ text: String, to units: Int) -> String {
        guard text.utf16.count > units else { return text }
        var kept = String.UnicodeScalarView()
        var count = 0
        for scalar in text.unicodeScalars {
            let width = scalar.utf16.count
            guard count + width <= units else { break }
            kept.append(scalar)
            count += width
        }
        return String(kept)
    }

    // MARK: Counting

    /// What the web's zod `.trim()` keeps.
    static func trimmed(_ text: String) -> String {
        text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// What zod 4's `min`/`max` and specs count: Unicode code points (an emoji is one, a family emoji five).
    static func length(_ text: String) -> Int {
        text.unicodeScalars.count
    }
}
