import Foundation
import Testing
@testable import PubkyApp

/// The "Add link" dialog's fields, as the web's `DialogAddLink`: cut to the inputs' `maxLength` as typed, checked on
/// change, and "Save link" only when both pass.
struct AddLinkDraftTests {
    @Test func nothingIsSaidBeforeAFieldChanges() {
        let draft = AddLinkDraft()
        #expect(draft.labelError == nil)
        #expect(draft.urlError == nil)
        #expect(!draft.canSave, "Save link is disabled until both fields are valid")
    }

    @Test func eachFieldIsCheckedWhenItChanges() {
        var draft = AddLinkDraft()
        draft.label = "my site"
        draft.labelChanged()
        #expect(draft.labelError == "Alphanumeric only")
        draft.label = ""
        draft.labelChanged()
        #expect(draft.labelError == "Label is required")
        draft.label = "Twitter"
        draft.labelChanged()
        #expect(draft.labelError == nil)
        #expect(!draft.canSave, "the URL is still empty")

        draft.url = "x.com/satoshi"
        draft.urlChanged()
        #expect(draft.urlError == "Invalid URL")
        draft.url = "https://x.com/satoshi"
        draft.urlChanged()
        #expect(draft.urlError == nil)
        #expect(draft.canSave)

        draft.label = "my site"
        draft.labelChanged()
        #expect(!draft.canSave)
    }

    @Test func typingIsCutAtTheInputCapsWithoutTrimming() {
        var draft = AddLinkDraft()
        draft.label = " " + String(repeating: "a", count: 120)
        draft.labelChanged()
        #expect(draft.label == " " + String(repeating: "a", count: 99), "100 UTF-16 units, the space kept")
        #expect(draft.labelError == nil, "checked trimmed: 99 letters")

        let base = "https://example.com/"
        draft.url = base + String(repeating: "a", count: 400)
        draft.urlChanged()
        #expect(draft.url == base + String(repeating: "a", count: 280), "300 UTF-16 units")
        #expect(draft.urlError == nil)
        #expect(draft.canSave)
    }

    @Test func aValueUnderTheCapIsLeftAsTyped() {
        var draft = AddLinkDraft()
        draft.url = "  https://x.com/satoshi  "
        draft.urlChanged()
        #expect(draft.url == "  https://x.com/satoshi  ", "trimmed only when it is checked and saved")
        #expect(draft.urlError == nil)
    }
}
