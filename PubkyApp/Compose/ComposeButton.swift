import SwiftUI

/// The Home screen's floating "+" (web `Fab`, Plus icon): a 56pt brand circle at the bottom trailing corner
/// that opens the composer for a new post. Home places it above the floating bottom bar.
struct ComposeButton: View {
    static let size: CGFloat = 56

    @Environment(\.compose) private var compose

    var body: some View {
        Button {
            compose(.post)
        } label: {
            Image(.iconPlus)
                .resizable()
                .frame(width: 24, height: 24)
                .foregroundStyle(Color.basePrimaryForeground)
                .frame(width: Self.size, height: Self.size)
                .background(Color.baseBrand, in: Circle())
                .shadow(color: Color.baseBackground.opacity(0.6), radius: 8, x: 0, y: 4)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("New post")
        .accessibilityIdentifier(AccessibilityID.composeButton)
    }
}
