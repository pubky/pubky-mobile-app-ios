import SwiftUI

/// The control that opens a card: a real `Button` laid behind the card's content, sized to it, so VoiceOver,
/// Switch Control and Full Keyboard Access get "button" semantics and an activation that opens the post
/// (a tap gesture is invisible to all three). Everything on the card that acts on its own (the author, links
/// and hashtags in the text, tag chips, the action pills and the menu) sits above it as a sibling, not nested
/// inside it, so those stay separate elements and take their own taps.
///
/// Use it through `opensAsCard`, which also keeps touches on selectable text working.
struct CardOpenButton: View {
    let label: String
    var hint = "Opens the post"
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Color.clear.contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
        .accessibilityHint(hint)
        .accessibilityIdentifier(AccessibilityID.postOpenButton)
    }
}

extension View {
    /// Makes a card open something when activated. Apply it before the card's own fill so the button lies
    /// between the fill and the content.
    ///
    /// Two things open the card: the `CardOpenButton` behind the content, which is what assistive technologies
    /// see and what a touch on any empty part of the card reaches, and a tap gesture on the whole card, for the
    /// touches the button never gets: `Text` with `textSelection` is a control of its own that takes the touch
    /// away from a sibling behind it, while a gesture on an ancestor still sees it. A control on top (a chip, a
    /// pill, the menu, a link) takes its own tap first and never reaches either.
    @ViewBuilder
    func opensAsCard(_ isEnabled: Bool = true, label: String, hint: String = "Opens the post", action: @escaping () -> Void) -> some View {
        if isEnabled {
            background { CardOpenButton(label: label, hint: hint, action: action) }
                .contentShape(Rectangle())
                .onTapGesture(perform: action)
        } else {
            self
        }
    }
}
