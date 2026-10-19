import SwiftUI

/// What a card shows in place of a deleted post's body (web `PostUnavailable`): one muted line. The card
/// keeps its author row and stays tappable, so replies under the post remain reachable in its thread.
struct PostTombstoneView: View {
    /// What it says: the post's, or for a deleted collection `PostTombstone.collectionMessage`.
    var message = PostTombstone.message

    var body: some View {
        Text(message)
            .font(PubkyFont.caption)
            .foregroundStyle(Color.baseMutedForeground)
            .frame(maxWidth: .infinity, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityIdentifier(AccessibilityID.postTombstone)
    }
}
