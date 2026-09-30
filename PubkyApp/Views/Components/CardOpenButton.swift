import SwiftUI

/// The control that opens a card: a real `Button` laid behind the card's content, sized to it, so VoiceOver,
/// Switch Control and Full Keyboard Access get "button" semantics and an activation that opens the post
/// (a tap gesture is invisible to all three). Everything on the card that acts on its own (the author, links
/// and hashtags in the text, tag chips, the action pills and the menu) sits above it as a sibling, not nested
/// inside it, so those stay separate elements and take their own taps.
///
/// Use it through `cardOpenButton`; `tapOpens` keeps touches on selectable text working.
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
    /// Lays the `CardOpenButton` behind the view. Apply it before the card's own fill, so the button lies
    /// between the fill and the content.
    @ViewBuilder
    func cardOpenButton(_ isEnabled: Bool = true, label: String, hint: String = "Opens the post", action: @escaping () -> Void) -> some View {
        if isEnabled {
            background { CardOpenButton(label: label, hint: hint, action: action) }
        } else {
            self
        }
    }

    /// A tap anywhere on the view opens. The `CardOpenButton` behind the card cannot get the touches that land on
    /// selectable `Text`: it is a control of its own that takes the touch away from a sibling behind it, while a
    /// gesture on an ancestor still sees it. So this goes on the content (the text, media and previews), never
    /// over the tag editor, the pills or the menu.
    @ViewBuilder
    func tapOpens(_ isEnabled: Bool = true, action: @escaping () -> Void) -> some View {
        if isEnabled {
            contentShape(Rectangle())
                .onTapGesture(perform: action)
        } else {
            self
        }
    }

    /// Both, for a card with nothing but read-only content and links: a repost preview.
    func opensAsCard(_ isEnabled: Bool = true, label: String, hint: String = "Opens the post", action: @escaping () -> Void) -> some View {
        cardOpenButton(isEnabled, label: label, hint: hint, action: action)
            .tapOpens(isEnabled, action: action)
    }
}
