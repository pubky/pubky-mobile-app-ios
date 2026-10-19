import SwiftUI

/// Figma "Pubky / Menu Slide Feed": Who to follow, Hot tags, Experimental, Feedback.
/// Follow buttons are shown disabled: following is a homeserver write, out of scope until the
/// specs/FFI work lands.
struct DiscoveryDrawerView: View {
    @Bindable var model: DiscoveryModel
    let endpoints: NexusEndpoints
    let openUser: (String) -> Void
    let openTag: (String) -> Void

    private static let vibesURL = URL(string: "https://vibes.pubky.app/")!

    @Environment(\.support) private var support

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                DrawerSectionTitle(title: "Who to follow")
                switch model.phase {
                case .idle, .loading:
                    ProgressView().tint(Color.baseMutedForeground).frame(maxWidth: .infinity)
                case .failed:
                    Text("Couldn't load suggestions.").font(PubkyFont.caption).foregroundStyle(Color.baseMutedForeground)
                case .loaded:
                    ForEach(model.page?.suggestions ?? [], id: \.id) { user in
                        UserRow(user: user, endpoints: endpoints) { openUser(user.id) }
                    }
                }
            }

            VStack(alignment: .leading, spacing: Spacing.s2) {
                DrawerSectionTitle(title: "Hot tags")
                VStack(alignment: .leading, spacing: 7) {
                    ForEach(model.page?.hotTags ?? [], id: \.label) { tag in
                        TagChipView(label: tag.label, count: tag.taggedCount) { openTag(tag.label) }
                    }
                }
            }

            VStack(alignment: .leading, spacing: Spacing.s2) {
                DrawerSectionTitle(title: "Experimental")
                Text("Get a taste of the future.")
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseSecondaryForeground)
                Link(destination: Self.vibesURL) {
                    Label {
                        Text("Try vibes.pubky.app")
                    } icon: {
                        Image(.iconWandSparkles).resizable()
                    }
                }
                .buttonStyle(.pubky(.outline, size: .small))
            }

            VStack(alignment: .leading, spacing: Spacing.s2) {
                DrawerSectionTitle(title: "Feedback")
                if FeatureFlags.sendFeedback {
                    Button {
                        support(.feedback)
                    } label: {
                        feedbackCard
                    }
                    .buttonStyle(.plain)
                    .contentShape(Rectangle())
                    .accessibilityIdentifier(AccessibilityID.drawerFeedback)
                } else {
                    feedbackCard
                }
            }
        }
        .task { await model.load() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.discoveryDrawer)
    }

    /// The web's Feedback card; with `FeatureFlags.sendFeedback` it opens the feedback form.
    private var feedbackCard: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Image(.iconInbox).resizable().frame(width: 24, height: 24)
                .foregroundStyle(Color.baseMutedForeground)
                .frame(width: 48, height: 48)
            Text("What do you think about Pubky?")
                .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                .foregroundStyle(Color.baseMutedForeground)
        }
        .padding(Spacing.s6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4])))
    }
}
