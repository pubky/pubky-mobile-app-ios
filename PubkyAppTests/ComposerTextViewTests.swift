import SwiftUI
import Testing
import UIKit
@testable import PubkyApp

/// Test-side storage behind `Binding`s (whose closures are `@Sendable`).
private final class Box<Value: Sendable>: @unchecked Sendable {
    var value: Value
    private(set) var writes = 0

    init(_ value: Value) {
        self.value = value
    }

    func binding() -> Binding<Value> {
        Binding(get: { self.value }, set: { self.value = $0; self.writes += 1 })
    }
}

/// A `ComposerTextView` on plain state, plus the coordinator and text view SwiftUI would create.
@MainActor
private struct Harness {
    let text: Box<String>
    let selection: Box<NSRange>
    let isFocused: Box<Bool>
    let coordinator: ComposerTextView.Coordinator
    let textView: ComposerUITextView
    let placeholder = "What's on your mind?"
    var isEditable = true

    init(text: String = "", selection: NSRange = NSRange(location: 0, length: 0), isFocused: Bool = false) {
        self.text = Box(text)
        self.selection = Box(selection)
        self.isFocused = Box(isFocused)
        let view = ComposerTextView(
            text: self.text.binding(),
            selection: self.selection.binding(),
            isFocused: self.isFocused.binding(),
            placeholder: "What's on your mind?",
            accessibilityIdentifier: "composer.text"
        )
        coordinator = ComposerTextView.Coordinator(view)
        textView = ComposerUITextView()
        coordinator.attach(to: textView)
    }

    /// What `updateUIView` does.
    func apply() {
        coordinator.parent = ComposerTextView(
            text: text.binding(),
            selection: selection.binding(),
            isFocused: isFocused.binding(),
            placeholder: placeholder,
            isEditable: isEditable,
            accessibilityIdentifier: "composer.text"
        )
        coordinator.apply(to: textView)
    }
}

@MainActor
struct ComposerTextViewTests {
    @Test func aProgrammaticTextAndSelectionAreAppliedToTheView() {
        let harness = Harness(text: "Hello @jo", selection: NSRange(location: 9, length: 0))
        harness.apply()
        #expect(harness.textView.text == "Hello @jo")
        #expect(harness.textView.selectedRange == NSRange(location: 9, length: 0))

        // A mention was inserted: new text and the caret after it.
        harness.text.value = "Hello pubkyabc "
        harness.selection.value = NSRange(location: 15, length: 0)
        harness.apply()
        #expect(harness.textView.text == "Hello pubkyabc ")
        #expect(harness.textView.selectedRange == NSRange(location: 15, length: 0))
    }

    @Test func applyingDoesNotEchoBackIntoTheBindings() {
        let harness = Harness(text: "Hello @jo", selection: NSRange(location: 9, length: 0), isFocused: true)
        harness.apply()
        harness.text.value = "Changed"
        harness.selection.value = NSRange(location: 2, length: 3)
        harness.apply()
        #expect(harness.textView.selectedRange == NSRange(location: 2, length: 3))
        #expect(harness.text.writes == 0)
        #expect(harness.selection.writes == 0)
        #expect(harness.isFocused.writes == 0)
    }

    @Test func aSelectionPastTheTextIsClamped() {
        let harness = Harness(text: "Hi", selection: NSRange(location: 50, length: 4))
        harness.apply()
        #expect(harness.textView.selectedRange == NSRange(location: 2, length: 0))

        harness.selection.value = NSRange(location: 1, length: 40)
        harness.apply()
        #expect(harness.textView.selectedRange == NSRange(location: 1, length: 1))

        harness.selection.value = NSRange(location: NSNotFound, length: 0)
        harness.apply()
        #expect(harness.textView.selectedRange == NSRange(location: 2, length: 0))
    }

    @Test func aUserEditWritesTheTextAndTheCaretBack() {
        let harness = Harness()
        harness.apply()
        harness.textView.text = "Hello @j"
        harness.textView.selectedRange = NSRange(location: 8, length: 0)
        harness.coordinator.textViewDidChange(harness.textView)
        #expect(harness.text.value == "Hello @j")
        #expect(harness.selection.value == NSRange(location: 8, length: 0))
    }

    @Test func movingTheCaretWritesTheSelectionBack() {
        let harness = Harness(text: "Hello world", selection: NSRange(location: 11, length: 0))
        harness.apply()
        harness.textView.selectedRange = NSRange(location: 5, length: 0)
        harness.coordinator.textViewDidChangeSelection(harness.textView)
        #expect(harness.selection.value == NSRange(location: 5, length: 0))
        #expect(harness.text.value == "Hello world")
        #expect(harness.text.writes == 0, "unchanged text is not rewritten")
    }

    @Test func emojiSelectionsAreInUTF16Units() {
        let harness = Harness(text: "🚀 @jo", selection: NSRange(location: 6, length: 0))
        harness.apply()
        #expect(harness.textView.selectedRange == NSRange(location: 6, length: 0))
        harness.textView.selectedRange = NSRange(location: 3, length: 0)
        harness.coordinator.textViewDidChangeSelection(harness.textView)
        #expect(harness.selection.value == NSRange(location: 3, length: 0))
    }

    @Test func focusFollowsTheEditingCallbacks() {
        let harness = Harness()
        harness.apply()
        harness.coordinator.textViewDidBeginEditing(harness.textView)
        #expect(harness.isFocused.value)
        harness.coordinator.textViewDidEndEditing(harness.textView)
        #expect(!harness.isFocused.value)
    }

    @Test func aFocusRequestIsRememberedUntilTheViewHasAWindow() {
        let harness = Harness(isFocused: true)
        harness.apply()
        #expect(harness.textView.wantsFocus, "applied once the view lands in a window")
        #expect(!harness.textView.isFirstResponder)
        harness.isFocused.value = false
        harness.apply()
        #expect(!harness.textView.wantsFocus)
    }

    @Test func aReadOnlyComposerIsNotEditable() {
        var harness = Harness(text: "Sending")
        harness.isEditable = false
        harness.apply()
        #expect(!harness.textView.isEditable)
        harness.isEditable = true
        harness.apply()
        #expect(harness.textView.isEditable)
    }

    @Test func theViewIsStyledForSocialText() {
        let harness = Harness()
        harness.apply()
        let view = harness.textView
        #expect(view.font?.fontName == "InterTight-Medium", "the post body face, so the draft reads like the published post")
        #expect(view.adjustsFontForContentSizeCategory)
        #expect(view.textContainerInset == .zero)
        #expect(view.textContainer.lineFragmentPadding == 0)
        #expect(!view.isScrollEnabled)
        #expect(view.backgroundColor == .clear)
        #expect(view.autocorrectionType == .default, "autocorrect stays on")
        #expect(view.smartQuotesType == .no)
        #expect(view.smartDashesType == .no)
        #expect(view.accessibilityIdentifier == "composer.text")
        #expect(view.accessibilityLabel == "What's on your mind?")
    }

    @Test func thePlaceholderShowsOnlyWhileTheTextIsEmpty() {
        let harness = Harness()
        harness.apply()
        #expect(harness.textView.placeholder == "What's on your mind?")
        #expect(harness.textView.isShowingPlaceholder)

        harness.text.value = "Hi"
        harness.apply()
        #expect(!harness.textView.isShowingPlaceholder)

        harness.textView.text = "Hi there"
        harness.coordinator.textViewDidChange(harness.textView)
        #expect(!harness.textView.isShowingPlaceholder)

        harness.text.value = ""
        harness.apply()
        #expect(harness.textView.isShowingPlaceholder)
    }

    @Test func theViewGrowsWithItsContent() {
        let harness = Harness()
        harness.apply()
        let proposal = ProposedViewSize(width: 200, height: nil)
        let empty = ComposerTextView.fittingSize(for: proposal, of: harness.textView)
        #expect(empty.width == 200)
        #expect(empty.height >= (harness.textView.font?.lineHeight ?? 1), "one line at least")

        harness.text.value = String(repeating: "A long line of text that has to wrap. ", count: 12)
        harness.apply()
        let long = ComposerTextView.fittingSize(for: proposal, of: harness.textView)
        #expect(long.height > empty.height * 3)

        let wide = ComposerTextView.fittingSize(for: ProposedViewSize(width: 800, height: nil), of: harness.textView)
        #expect(wide.height < long.height, "a wider view needs fewer lines")

        let unspecified = ComposerTextView.fittingSize(for: .unspecified, of: harness.textView)
        #expect(unspecified.width > 0 && unspecified.width.isFinite)
        let infinite = ComposerTextView.fittingSize(for: ProposedViewSize(width: .infinity, height: nil), of: harness.textView)
        #expect(infinite.width.isFinite)
    }
}
