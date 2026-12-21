import SwiftUI
import UIKit

/// The composer's multi-line text input: a `UITextView` behind a SwiftUI face, because iOS 17's
/// `TextEditor` can neither read nor set the selection, and mention autocomplete needs the caret
/// (read it on every move, put it back after inserting a mention).
///
/// Driving it from a model: keep `text` and `selection` as plain state and change them like any
/// binding. A programmatic change is applied to the view without echoing back; a user edit or caret
/// move writes the bindings. `selection` is a UTF-16 `NSRange`, what `MentionRules` works in, so
/// after `MentionSearchModel.select` assign the returned text *and* a zero-length range at the
/// returned caret.
///
/// With a `maxLength` (UTF-16 units, web's textarea `maxLength`), an insertion lands only as far as it fits
/// (`ComposeRules.fittingReplacement`): typing stops at the limit, a paste lands the part that fits, and a deletion
/// always lands. Text set from the model may be longer; it is shown whole. An edit the model refuses (text committed
/// by an input method, which is not checked while it is being composed) is taken back from the view.
///
/// Text an input method is still composing (marked text: Pinyin, Romaji, Hangul) stays in the view only. The bindings
/// get it once it is committed, so the model's limit never cuts a composition short, and a SwiftUI update meanwhile
/// leaves the view alone. Post commits it first (`ComposerUITextView.commitComposition`).
///
/// It sizes itself to its content (scrolling is off), so put it in a `ScrollView`; it keeps the
/// caret in view there while typing.
struct ComposerTextView: UIViewRepresentable {
    @Binding var text: String
    @Binding var selection: NSRange
    /// True while the text view is first responder. Setting it true focuses the view (also on first
    /// appearance, once it is in a window); the user dismissing the keyboard sets it false.
    @Binding var isFocused: Bool
    var placeholder: String
    /// False makes the text read-only, for the moment a post is being published.
    var isEditable: Bool
    /// The most an edit may grow the text to, in UTF-16 units; nil for no limit.
    var maxLength: Int?
    var accessibilityIdentifier: String

    init(
        text: Binding<String>,
        selection: Binding<NSRange>,
        isFocused: Binding<Bool>,
        placeholder: String,
        isEditable: Bool = true,
        maxLength: Int? = nil,
        accessibilityIdentifier: String
    ) {
        _text = text
        _selection = selection
        _isFocused = isFocused
        self.placeholder = placeholder
        self.isEditable = isEditable
        self.maxLength = maxLength
        self.accessibilityIdentifier = accessibilityIdentifier
    }

    /// `PostTextView.compactFont` (Inter Tight medium 16, `.body`) so what is typed looks like what
    /// gets published, scaled with Dynamic Type through `UIFontMetrics`.
    static func bodyFont() -> UIFont {
        let base = UIFont(name: PubkyFont.Family.medium, size: 16) ?? .systemFont(ofSize: 16, weight: .medium)
        return UIFontMetrics(forTextStyle: .body).scaledFont(for: base)
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(self)
    }

    func makeUIView(context: Context) -> ComposerUITextView {
        let textView = ComposerUITextView()
        context.coordinator.attach(to: textView)
        return textView
    }

    func updateUIView(_ uiView: ComposerUITextView, context: Context) {
        context.coordinator.parent = self
        context.coordinator.apply(to: uiView)
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: ComposerUITextView, context: Context) -> CGSize? {
        Self.fittingSize(for: proposal, of: uiView)
    }

    /// The proposed width and the height the text needs at that width, at least one line.
    static func fittingSize(for proposal: ProposedViewSize, of textView: UITextView) -> CGSize {
        let proposed = proposal.width ?? 320
        let width = proposed.isFinite ? proposed : 320
        let fitted = textView.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude))
        let oneLine = textView.font?.lineHeight ?? 0
        return CGSize(width: width, height: ceil(max(fitted.height, oneLine)))
    }
}

// MARK: - Coordinator

extension ComposerTextView {
    /// Moves state between SwiftUI and the text view. `isApplying` marks changes SwiftUI asked for,
    /// so the delegate callbacks UIKit fires for them do not write the bindings back.
    @MainActor
    final class Coordinator: NSObject, UITextViewDelegate {
        var parent: ComposerTextView
        private var isApplying = false

        init(_ parent: ComposerTextView) {
            self.parent = parent
        }

        func attach(to textView: ComposerUITextView) {
            textView.delegate = self
        }

        /// Pushes the bindings and inputs into the view, touching only what differs: assigning the
        /// same text or range again would reset the caret, break IME composition and echo back.
        func apply(to textView: ComposerUITextView) {
            isApplying = true
            defer { isApplying = false }

            // Mid-composition the bindings hold the text from before it: assigning them would end the composition.
            if textView.markedTextRange == nil {
                if !Self.sameText(textView.text ?? "", parent.text) {
                    textView.text = parent.text
                }
                let length = (textView.text ?? "").utf16.count
                let target = Self.clamp(parent.selection, toLength: length)
                if textView.selectedRange != target {
                    textView.selectedRange = target
                }
            }

            textView.placeholder = parent.placeholder
            if textView.isEditable != parent.isEditable {
                textView.isEditable = parent.isEditable
            }
            if textView.accessibilityIdentifier != parent.accessibilityIdentifier {
                textView.accessibilityIdentifier = parent.accessibilityIdentifier
            }
            if parent.isFocused {
                textView.requestFocus()
            } else {
                textView.relinquishFocus()
            }
        }

        // MARK: UITextViewDelegate

        /// Lets an edit land as far as `maxLength` allows. When only part of an insertion fits, that part is put in
        /// here (through `replace`, so it can be undone) and UIKit's own edit is refused. Text being composed by an
        /// input method is left alone: the model checks it once it is committed.
        func textView(_ textView: UITextView, shouldChangeTextIn range: NSRange, replacementText text: String) -> Bool {
            guard let maxLength = parent.maxLength, textView.markedTextRange == nil else { return true }
            guard let fitted = ComposeRules.fittingReplacement(text, for: range, in: textView.text ?? "", limit: maxLength) else { return false }
            if Self.sameText(fitted, text) { return true }
            guard let start = textView.position(from: textView.beginningOfDocument, offset: range.location),
                  let end = textView.position(from: start, offset: range.length),
                  let target = textView.textRange(from: start, to: end)
            else { return false }
            textView.replace(target, withText: fitted)
            // `replace` may report the change itself; writing the same text twice is a no-op.
            textViewDidChange(textView)
            // A paste UIKit was refused puts its old selection back once this returns: the caret goes after what landed,
            // as a browser leaves it, on the next turn.
            let caret = NSRange(location: range.location + fitted.utf16.count, length: 0)
            let landed = textView.text ?? ""
            Task { @MainActor [weak textView] in
                guard let textView, Self.sameText(textView.text ?? "", landed), textView.selectedRange != caret else { return }
                textView.selectedRange = caret
                self.textViewDidChangeSelection(textView)
            }
            return false
        }

        func textViewDidChange(_ textView: UITextView) {
            (textView as? ComposerUITextView)?.refreshPlaceholder()
            pushToBindings(from: textView)
            (textView as? ComposerUITextView)?.revealCaretSoon()
        }

        func textViewDidChangeSelection(_ textView: UITextView) {
            pushToBindings(from: textView)
        }

        func textViewDidBeginEditing(_ textView: UITextView) {
            guard !isApplying, !parent.isFocused else { return }
            parent.isFocused = true
        }

        func textViewDidEndEditing(_ textView: UITextView) {
            guard !isApplying, parent.isFocused else { return }
            parent.isFocused = false
        }

        // MARK: Helpers

        /// Writes text and selection together: UIKit reports the selection move of a keystroke
        /// before or after the change, and the composer must see the pair it will search on. Nothing is written while
        /// an input method is composing: the model would refuse letters past its limit and the view would take back
        /// the composition with them, leaving the phonetic letters typed so far.
        private func pushToBindings(from textView: UITextView) {
            guard !isApplying, textView.markedTextRange == nil else { return }
            let current = textView.text ?? ""
            if !Self.sameText(parent.text, current) {
                parent.text = current
                // The model refused the edit: show what it kept, with the caret where it was.
                if !Self.sameText(parent.text, current) {
                    isApplying = true
                    defer { isApplying = false }
                    textView.text = parent.text
                    textView.selectedRange = Self.clamp(parent.selection, toLength: parent.text.utf16.count)
                    return
                }
            }
            if parent.selection != textView.selectedRange {
                parent.selection = textView.selectedRange
            }
        }

        /// Byte-exact: `String ==` treats canonically equivalent strings as equal, but their
        /// UTF-16 offsets differ and the selection is in UTF-16.
        private static func sameText(_ lhs: String, _ rhs: String) -> Bool {
            lhs.utf16.elementsEqual(rhs.utf16)
        }

        static func clamp(_ range: NSRange, toLength length: Int) -> NSRange {
            guard range.location != NSNotFound else { return NSRange(location: length, length: 0) }
            let location = max(0, min(range.location, length))
            let end = max(location, min(NSMaxRange(range), length))
            return NSRange(location: location, length: end - location)
        }
    }
}

// MARK: - UITextView

/// The composer's `UITextView`: styling, the placeholder, deferred focus and caret reveal.
@MainActor
final class ComposerUITextView: UITextView {
    private let placeholderLabel = UILabel()
    /// Focus the view should have; applied as soon as it is in a window and editable.
    private(set) var wantsFocus = false
    private var needsCaretReveal = false

    init() {
        super.init(frame: .zero, textContainer: nil)
        configure()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        nil
    }

    var placeholder: String {
        get { placeholderLabel.text ?? "" }
        set {
            guard placeholderLabel.text != newValue else { return }
            placeholderLabel.text = newValue
            accessibilityLabel = newValue
            setNeedsLayout()
        }
    }

    /// Whether the placeholder is showing: drawn only while there is no text, marked text included.
    var isShowingPlaceholder: Bool { !placeholderLabel.isHidden }

    func refreshPlaceholder() {
        placeholderLabel.isHidden = hasText
    }

    override var text: String! {
        didSet { refreshPlaceholder() }
    }

    /// Commits the text an input method is composing, as a browser does when its textarea loses focus to a button.
    /// Post sends it down the responder chain before publishing, so what is on screen is what is posted.
    @objc func commitComposition(_ sender: Any?) {
        guard markedTextRange != nil else { return }
        unmarkText()
    }

    private func configure() {
        let font = ComposerTextView.bodyFont()
        self.font = font
        adjustsFontForContentSizeCategory = true
        textColor = UIColor(resource: .baseForeground)
        tintColor = UIColor(resource: .baseBrand)
        backgroundColor = .clear
        isOpaque = false

        // No insets: the sheet lines the text up with the avatar beside it. Scrolling is off so the
        // view grows with its text inside the composer's own `ScrollView`.
        isScrollEnabled = false
        contentInsetAdjustmentBehavior = .never
        textContainerInset = .zero
        textContainer.lineFragmentPadding = 0
        showsVerticalScrollIndicator = false

        // Social text: keep autocorrect and capitalization, but curly quotes and en dashes would
        // mangle `pubky` ids, code and URLs.
        autocorrectionType = .default
        spellCheckingType = .default
        autocapitalizationType = .sentences
        smartQuotesType = .no
        smartDashesType = .no
        dataDetectorTypes = []

        placeholderLabel.font = font
        placeholderLabel.adjustsFontForContentSizeCategory = true
        placeholderLabel.textColor = UIColor(resource: .baseMutedForeground)
        placeholderLabel.numberOfLines = 0
        placeholderLabel.isAccessibilityElement = false
        addSubview(placeholderLabel)
        refreshPlaceholder()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let leading = textContainerInset.left + textContainer.lineFragmentPadding
        let width = max(0, bounds.width - leading - textContainerInset.right - textContainer.lineFragmentPadding)
        let height = placeholderLabel.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude)).height
        placeholderLabel.frame = CGRect(x: leading, y: textContainerInset.top, width: width, height: height)
        if needsCaretReveal {
            needsCaretReveal = false
            revealCaret()
        }
    }

    // MARK: Focus

    /// Focuses now, or as soon as the view is in a window. Deferred by a turn so it never happens
    /// in the middle of a SwiftUI update, where the delegate callbacks would write state.
    func requestFocus() {
        wantsFocus = true
        if !isFirstResponder { scheduleFocus() }
    }

    func relinquishFocus() {
        wantsFocus = false
        if isFirstResponder { resignFirstResponder() }
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil, wantsFocus { scheduleFocus() }
    }

    private func scheduleFocus() {
        Task { @MainActor [weak self] in self?.focusIfPossible() }
    }

    private func focusIfPossible() {
        guard wantsFocus, window != nil, isEditable, !isFirstResponder else { return }
        becomeFirstResponder()
    }

    // MARK: Caret

    /// Scrolls the enclosing scroll view so the caret stays visible above the keyboard. A text view
    /// that does not scroll itself leaves that to its container, and the container's content only
    /// grows on the next layout, so the reveal runs again then.
    func revealCaretSoon() {
        revealCaret()
        needsCaretReveal = true
        setNeedsLayout()
    }

    private func revealCaret() {
        guard let end = selectedTextRange?.end, let scrollView = enclosingScrollView else { return }
        let caret = convert(caretRect(for: end), to: scrollView)
        scrollView.scrollRectToVisible(caret.insetBy(dx: 0, dy: -Spacing.s4), animated: false)
    }

    private var enclosingScrollView: UIScrollView? {
        var view = superview
        while let current = view {
            if let scrollView = current as? UIScrollView { return scrollView }
            view = current.superview
        }
        return nil
    }
}

// MARK: - Preview

private struct ComposerTextViewPreview: View {
    @State private var text = "Hello @jo"
    @State private var selection = NSRange(location: 9, length: 0)
    @State private var isFocused = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s4) {
                HStack(alignment: .top, spacing: Spacing.s3) {
                    AvatarView(url: nil, name: "Satoshi", size: 40)
                    ComposerTextView(
                        text: $text,
                        selection: $selection,
                        isFocused: $isFocused,
                        placeholder: "What's on your mind?",
                        accessibilityIdentifier: "composer.preview"
                    )
                }
                Text("caret \(selection.location), length \(selection.length), focused \(isFocused ? "yes" : "no")")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                Button("Clear") { text = ""; selection = NSRange(location: 0, length: 0) }
                    .font(PubkyFont.buttonLabel)
            }
            .padding(Spacing.s4)
        }
        .background(Color.baseBackground)
    }
}

#Preview("Composer text view") {
    ComposerTextViewPreview()
}
