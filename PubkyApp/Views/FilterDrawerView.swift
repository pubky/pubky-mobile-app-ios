import SwiftUI

/// Figma "Pubky / Menu Slide": Reach, Sort and Content sections of "Pubky / Filterbar".
struct FilterDrawerView: View {
    @Binding var filter: FeedFilter

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            section("Reach") {
                ForEach(FeedReach.allCases) { reach in
                    FilterItem(icon: icon(for: reach), title: reach.title, isSelected: filter.reach == reach) {
                        filter.reach = reach
                    }
                }
            }
            section("Sort") {
                ForEach(FeedSort.allCases) { sort in
                    FilterItem(icon: sort == .recent ? .iconSquareAsterisk : .iconFlame, title: sort.title, isSelected: filter.sort == sort) {
                        filter.sort = sort
                    }
                }
            }
            section("Content") {
                ForEach(FeedKind.allCases) { kind in
                    FilterItem(icon: icon(for: kind), title: kind.title, isSelected: filter.kind == kind) {
                        filter.kind = kind
                    }
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.filterDrawer)
    }

    private func section<Items: View>(_ title: String, @ViewBuilder items: () -> Items) -> some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            DrawerSectionTitle(title: title)
            VStack(alignment: .leading, spacing: 0) { items() }
        }
    }

    private func icon(for reach: FeedReach) -> ImageResource {
        switch reach {
        case .network: return .iconWaypoints
        case .following: return .iconUsersRound
        case .friends: return .iconHeartHandshake
        case .me: return .iconUserRound
        case .all: return .iconRadio
        }
    }

    private func icon(for kind: FeedKind) -> ImageResource {
        switch kind {
        case .all: return .iconLayers
        case .posts: return .iconStickyNote
        case .collections: return .iconLibrary
        case .articles: return .iconNewspaper
        case .images: return .iconPicture
        case .videos: return .iconSquarePlay
        case .links: return .iconLink
        case .files: return .iconDownload
        }
    }
}

/// Figma "Pubky / Filterbar / Items": 20pt icon, `text-lg/medium`, check mark when selected.
struct FilterItem: View {
    let icon: ImageResource
    let title: String
    let isSelected: Bool
    let select: () -> Void

    var body: some View {
        Button(action: select) {
            HStack(spacing: Spacing.s2) {
                Image(icon).resizable().frame(width: 20, height: 20)
                Text(title)
                    .font(.custom(PubkyFont.Family.medium, size: 18, relativeTo: .body))
                Spacer()
                if isSelected {
                    Image(.iconCheck).resizable().frame(width: 20, height: 20)
                }
            }
            .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
            .padding(.vertical, Spacing.s2)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .accessibilityIdentifier("filter.\(title)")
    }
}
