import SwiftUI
import Testing
import UIKit
@testable import PubkyApp

/// Test-side storage behind `Binding`s (whose closures are `@Sendable`).
private final class Box<Value: Sendable>: @unchecked Sendable {
    var value: Value
    private(set) var writes = 0
    /// A write this refuses keeps the old value, as `ComposerModel.text` refuses growth past its limit.
    var accepts: (Value) -> Bool = { _ in true }

    init(_ value: Value) {
        self.value = value
    }

    func binding() -> Binding<Value> {
        Binding(get: { self.value }, set: { if self.accepts($0) { self.value = $0 }; self.writes += 1 })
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
    let maxLength: Int?

    init(text: String = "", selection: NSRange = NSRange(location: 0, length: 0), isFocused: Bool = false, maxLength: Int? = nil) {
        self.text = Box(text)
        self.selection = Box(selection)
        self.isFocused = Box(isFocused)
        self.maxLength = maxLength
        let view = ComposerTextView(
            text: self.text.binding(),
            selection: self.selection.binding(),
            isFocused: self.isFocused.binding(),
            placeholder: "What's on your mind?",
            maxLength: maxLength,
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
            maxLength: maxLength,
            accessibilityIdentifier: "composer.text"
        )
        coordinator.apply(to: textView)
    }

    /// What UIKit asks before a keystroke, a paste or a deletion lands: true lets it land as it is.
    func shouldChange(_ range: NSRange, to replacement: String) -> Bool {
        coordinator.textView(textView, shouldChangeTextIn: range, replacementText: replacement)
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

    // MARK: Limit

    @Test func typingStopsAtTheLimit() {
        let harness = Harness(text: String(repeating: "a", count: 9), selection: NSRange(location: 9, length: 0), maxLength: 10)
        harness.apply()
        #expect(harness.shouldChange(NSRange(location: 9, length: 0), to: "b"), "the tenth unit lands")
        harness.textView.text = String(repeating: "a", count: 10)
        #expect(!harness.shouldChange(NSRange(location: 10, length: 0), to: "b"), "the eleventh does not")
        #expect(!harness.shouldChange(NSRange(location: 3, length: 0), to: "b"), "nor in the middle")
    }

    @Test func aPasteThatWouldRunOverLandsThePartThatFits() {
        let harness = Harness(text: String(repeating: "a", count: 7), selection: NSRange(location: 7, length: 0), maxLength: 10)
        harness.apply()
        #expect(!harness.shouldChange(NSRange(location: 7, length: 0), to: "bcdefg"), "UIKit does not land it whole")
        #expect(harness.textView.text == "aaaaaaabcd", "the view lands what fits")
        #expect(harness.textView.selectedRange == NSRange(location: 10, length: 0), "with the caret after it")
        #expect(harness.text.value == "aaaaaaabcd", "and writes it back")
        #expect(harness.selection.value == NSRange(location: 10, length: 0))
    }

    @Test func theCaretEndsAfterWhatLandedOnceUIKitIsDone() async {
        let harness = Harness(text: String(repeating: "a", count: 7), selection: NSRange(location: 7, length: 0), maxLength: 10)
        harness.apply()
        _ = harness.shouldChange(NSRange(location: 7, length: 0), to: "bcdefg")
        // UIKit puts back the selection of the paste it was refused.
        harness.textView.selectedRange = NSRange(location: 7, length: 0)
        harness.coordinator.textViewDidChangeSelection(harness.textView)
        for _ in 0..<20 where harness.textView.selectedRange.location != 10 { await Task.yield() }
        #expect(harness.textView.selectedRange == NSRange(location: 10, length: 0))
        #expect(harness.selection.value == NSRange(location: 10, length: 0), "and the model follows")
    }

    @Test func anEmojiNeedsRoomForAllOfIt() {
        let harness = Harness(text: String(repeating: "a", count: 9), selection: NSRange(location: 9, length: 0), maxLength: 10)
        harness.apply()
        #expect(!harness.shouldChange(NSRange(location: 9, length: 0), to: "😀"))
        #expect(harness.textView.text == String(repeating: "a", count: 9), "half of it never lands")
        #expect(harness.text.writes == 0)
    }

    @Test func deletingWorksOverTheLimit() {
        let over = String(repeating: "a", count: 12)
        let harness = Harness(text: over, selection: NSRange(location: 12, length: 0), maxLength: 10)
        harness.apply()
        #expect(harness.textView.text == over, "text already over the limit is shown whole")
        #expect(harness.shouldChange(NSRange(location: 11, length: 1), to: ""))
        #expect(!harness.shouldChange(NSRange(location: 12, length: 0), to: "b"))
    }

    @Test func withoutALimitEverythingLands() {
        let harness = Harness(text: String(repeating: "a", count: 10), selection: NSRange(location: 10, length: 0))
        harness.apply()
        #expect(harness.shouldChange(NSRange(location: 10, length: 0), to: "bcdefg"))
    }

    @Test func anEditTheModelRefusesIsTakenBackFromTheView() {
        let harness = Harness(text: "abc", selection: NSRange(location: 3, length: 0), maxLength: 3)
        harness.text.accepts = { $0.utf16.count <= 3 }
        harness.apply()
        // Text that arrived past the delegate (committed IME text): the model keeps what it had.
        harness.textView.text = "abcd"
        harness.textView.selectedRange = NSRange(location: 4, length: 0)
        harness.coordinator.textViewDidChange(harness.textView)
        #expect(harness.text.value == "abc")
        #expect(harness.textView.text == "abc", "the view shows what the model holds")
        #expect(harness.selection.value == NSRange(location: 3, length: 0))
        #expect(harness.textView.selectedRange == NSRange(location: 3, length: 0))
    }

    // MARK: Input methods

    /// A composer at `count` letters of a 2000 limit whose binding refuses growth past it, as `ComposerModel.text` does.
    private func composing(at count: Int) -> Harness {
        let text = String(repeating: "a", count: count)
        let harness = Harness(text: text, selection: NSRange(location: count, length: 0), maxLength: 2000)
        harness.text.accepts = { [value = harness.text] new in new.utf16.count <= 2000 || new.utf16.count < value.value.utf16.count }
        harness.apply()
        return harness
    }

    /// What an input method does on each key: replaces the marked text, and UIKit reports the change.
    private func mark(_ harness: Harness, _ marked: String) {
        harness.textView.setMarkedText(marked, selectedRange: NSRange(location: marked.utf16.count, length: 0))
        harness.coordinator.textViewDidChange(harness.textView)
        harness.coordinator.textViewDidChangeSelection(harness.textView)
    }

    @Test func textBeingComposedIsNotWrittenBackEvenPastTheLimit() {
        let harness = composing(at: 1998)
        for keys in ["z", "zh", "zho", "zhon", "zhong"] { mark(harness, keys) }
        #expect(harness.textView.markedTextRange != nil, "the composition goes on")
        #expect(harness.textView.text == String(repeating: "a", count: 1998) + "zhong")
        #expect(harness.text.value == String(repeating: "a", count: 1998), "the model waits for the committed text")
        #expect(harness.text.writes == 0)
    }

    @Test func aCommittedCandidateThatFitsLands() {
        let harness = composing(at: 1998)
        for keys in ["z", "zh", "zho", "zhon", "zhong"] { mark(harness, keys) }
        harness.textView.insertText("中")
        harness.coordinator.textViewDidChange(harness.textView)
        #expect(harness.textView.markedTextRange == nil)
        #expect(harness.textView.text == String(repeating: "a", count: 1998) + "中")
        #expect(harness.text.value == String(repeating: "a", count: 1998) + "中")
        #expect(harness.selection.value == NSRange(location: 1999, length: 0))
    }

    @Test func aCommittedCandidateThatRunsOverIsTakenBackWhole() {
        let harness = composing(at: 1999)
        for keys in ["z", "zh", "zho", "zhon", "zhong", "zhongg", "zhonggu", "zhongguo"] { mark(harness, keys) }
        harness.textView.insertText("中国")
        harness.coordinator.textViewDidChange(harness.textView)
        #expect(harness.text.value == String(repeating: "a", count: 1999))
        #expect(harness.textView.text == String(repeating: "a", count: 1999), "no phonetic letters are left behind")
        #expect(harness.textView.selectedRange == NSRange(location: 1999, length: 0))
    }

    @Test func acceptingTheMarkedTextAsItIsLandsIt() {
        let harness = composing(at: 1998)
        mark(harness, "か")
        // Return on the Japanese keyboard keeps the marked text as it is; UIKit reports that to the delegate itself.
        harness.textView.unmarkText()
        #expect(harness.textView.markedTextRange == nil)
        #expect(harness.text.value == String(repeating: "a", count: 1998) + "か")
        #expect(harness.selection.value == NSRange(location: 1999, length: 0))
    }

    @Test func anUpdateFromSwiftUIDoesNotBreakTheComposition() {
        let harness = composing(at: 5)
        mark(harness, "か")
        // An unrelated model change (the author loads) re-applies the bindings mid-composition.
        harness.apply()
        #expect(harness.textView.markedTextRange != nil)
        #expect(harness.textView.text == "aaaaaか")
    }

    @Test func postCommitsTheTextBeingComposedFirst() {
        let harness = composing(at: 5)
        mark(harness, "か")
        harness.textView.commitComposition(nil)
        #expect(harness.textView.markedTextRange == nil)
        #expect(harness.text.value == "aaaaaか", "what Post publishes includes it")
    }
}
