import SwiftUI

/// What a card shows in place of a deleted post's body (web `PostUnavailable`): one muted line. The card
/// keeps its author row and stays tappable, so replies under the post remain reachable in its thread.
struct PostTombstoneView: View {
    var body: some View {
        Text(PostTombstone.message)
            .font(PubkyFont.caption)
            .foregroundStyle(Color.baseMutedForeground)
            .frame(maxWidth: .infinity, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityIdentifier(AccessibilityID.postTombstone)
    }
}
