import SwiftUI

/// Mention suggestions for the strip above the keyboard (web `MentionPopover`): one row per user
/// with the 32pt avatar, name and short pubky of the Figma suggestion row, the tap calling `select`.
/// Shows up to four rows and scrolls past that; renders nothing when there are no suggestions.
struct MentionSuggestionsView: View {
    let suggestions: [NexusUserDetails]
    let endpoints: NexusEndpoints
    let select: (NexusUserDetails) -> Void

    /// Rows visible before the list scrolls.
    static let visibleRows = 4

    /// 32pt avatar plus 8pt above and below; scales with the name's text style. Rows are one line
    /// each, so the list height is rows times this, without measuring.
    @ScaledMetric(relativeTo: .subheadline) private var rowHeight: CGFloat = 48
    @Environment(\.displayScale) private var displayScale

    var body: some View {
        if !suggestions.isEmpty {
            ScrollView {
                VStack(spacing: 0) {
                    ForEach(Array(suggestions.enumerated()), id: \.element.id) { index, user in
                        row(user, index: index)
                    }
                }
            }
            .frame(height: CGFloat(min(suggestions.count, Self.visibleRows)) * rowHeight)
            .background(Color.baseBackground)
            .overlay(alignment: .top) {
                Rectangle().fill(Color.baseBorder).frame(height: 1 / displayScale)
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(AccessibilityID.mentionSuggestions)
        }
    }

    private func row(_ user: NexusUserDetails, index: Int) -> some View {
        Button {
            select(user)
        } label: {
            HStack(spacing: Spacing.s2) {
                AvatarView(url: user.image == nil ? nil : endpoints.avatarURL(pubky: user.id, indexedAt: user.indexedAt), name: user.name, size: 32, pubky: user.id)
                VStack(alignment: .leading, spacing: 0) {
                    Text(user.name.isEmpty ? "Unnamed" : user.name)
                        .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                        .foregroundStyle(Color.baseForeground)
                        .lineLimit(1)
                    Text(user.id.shortPubky.uppercased())
                        .font(PubkyFont.label)
                        .tracking(1.2)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, Spacing.s4)
            .frame(height: rowHeight)
            .contentShape(Rectangle())
        }
        .buttonStyle(SuggestionRowStyle())
        .accessibilityHint("Mentions this user")
        .accessibilityIdentifier(AccessibilityID.mentionSuggestion(index))
    }
}

/// Plain row that shows the secondary surface while pressed.
private struct SuggestionRowStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(configuration.isPressed ? Color.baseSecondary : Color.clear)
    }
}

// MARK: - Preview

private enum MentionSuggestionsPreviewData {
    static let users: [NexusUserDetails] = [
        ("John Carvalho", "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"),
        ("Satoshi", "8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo"),
        ("", "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy"),
        ("José Álvarez", "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"),
        ("Rocket 🚀 Rita", "9s4k5dxpy9ni3u5a8r3ruegs6iz1orw7j654dni5p4afi6z6bp3y"),
        ("Metamick", "gujx6qd8ksydh1makdphd3bxu351d9b8waqka8hfg6q7hnqkxexo"),
    ].map { NexusUserDetails(id: $0.1, name: $0.0, bio: "", image: nil, links: nil, status: nil, indexedAt: 1_757_000_000_000) }
}

#Preview("Mention suggestions") {
    VStack(spacing: 0) {
        Spacer()
        MentionSuggestionsView(suggestions: MentionSuggestionsPreviewData.users, endpoints: NexusEndpoints(configuration: .production)) { _ in }
        MentionSuggestionsView(suggestions: Array(MentionSuggestionsPreviewData.users.prefix(2)), endpoints: NexusEndpoints(configuration: .production)) { _ in }
    }
    .background(Color.baseBackground)
}
