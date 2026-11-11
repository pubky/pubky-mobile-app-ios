import SwiftUI

/// The Home screen's floating "+" (web `Fab`, Plus icon; Figma "Pubky / Bottombar"'s
/// "Drawer / Example Content / Button"): an 80pt translucent circle (`input` at 12% over a background blur) with a
/// white 40pt Plus and the `shadow/xl` drop shadow, at the bottom trailing corner. It opens the composer for a new
/// post. Home places it on top of the floating bottom bar.
struct ComposeButton: View {
    static let size: CGFloat = 80

    @Environment(\.compose) private var compose

    var body: some View {
        Button {
            compose(.post)
        } label: {
            Image(.iconPlus)
                .resizable()
                .frame(width: 40, height: 40)
                .foregroundStyle(Color.baseForeground)
                .frame(width: Self.size, height: Self.size)
                .background {
                    ZStack {
                        Circle().fill(.ultraThinMaterial)
                        Circle().fill(Color.white.opacity(0.12))
                    }
                }
                .compositingGroup()
                .shadow(color: Color.baseBackground.opacity(0.25), radius: 5, x: 0, y: 8)
                .shadow(color: Color.baseBackground.opacity(0.5), radius: 12.5, x: 0, y: 20)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .environment(\.colorScheme, .dark)
        .accessibilityLabel("New post")
        .accessibilityIdentifier(AccessibilityID.composeButton)
    }
}
