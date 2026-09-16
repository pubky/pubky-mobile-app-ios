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
                        SuggestionRow(user: user, endpoints: endpoints) { openUser(user.id) }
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
        .task { await model.load() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.discoveryDrawer)
    }
}

/// Figma "Pubky / User / Suggestion": 32pt avatar, bold name, uppercase short pubky, follow button.
private struct SuggestionRow: View {
    let user: NexusUserDetails
    let endpoints: NexusEndpoints
    let open: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s2) {
            Button(action: open) {
                HStack(spacing: Spacing.s2) {
                    AvatarView(url: user.image == nil ? nil : endpoints.avatarURL(pubky: user.id, indexedAt: user.indexedAt), name: user.name, size: 32)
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
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Open profile of \(user.name)")

            Image(.iconUserRoundPlus)
                .resizable()
                .frame(width: 20, height: 20)
                .foregroundStyle(Color.baseSecondaryForeground)
                .frame(width: 32, height: 32)
                .background(Color.baseSecondary, in: Circle())
                .opacity(0.5)
                .accessibilityLabel("Follow (coming soon)")
        }
    }
}
