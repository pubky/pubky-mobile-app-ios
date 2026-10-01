import SwiftUI

/// Figma "Hot - 375px" (Tags / Users / Posts): featured hot-tag cards and the tag cloud, active
/// users, trending posts. The filters button opens a drawer with Reach and Timeframe.
struct HotView: View {
    @Bindable var model: HotModel
    let endpoints: NexusEndpoints

    @State private var showsFilters = false
    @State private var draft: HotFilter = .default
    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        VStack(spacing: 0) {
            LabelTabsBar(tabs: HotModel.Section.allCases, selected: $model.section, title: \.title, icon: icon) { AccessibilityID.hotTab($0) }
                .padding(.horizontal, Spacing.s4)
            content
                .id(model.section)
        }
        .background(Color.baseBackground)
        .navigationTitle("Hot")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    draft = model.filter
                    showsFilters = true
                } label: {
                    Image(.iconSlidersHorizontal).resizable().frame(width: 24, height: 24)
                }
                .accessibilityLabel("Filters")
                .accessibilityIdentifier(AccessibilityID.hotFilters)
            }
        }
        .overlay {
            SideDrawer(isPresented: $showsFilters, edge: .leading, width: 224) {
                HotFilterDrawerView(filter: $draft)
            }
        }
        .onChange(of: draft) { _, newValue in Task { await model.apply(filter: newValue) } }
        .task { await model.onAppear() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.hotScreen)
    }

    private func icon(_ section: HotModel.Section) -> ImageResource {
        switch section {
        case .tags: return .iconTag
        case .users: return .iconUsersRound
        case .posts: return .iconStickyNote
        }
    }

    @ViewBuilder
    private var content: some View {
        switch model.section {
        case .tags:
            tags
        case .users:
            users
        case .posts:
            VStack(alignment: .leading, spacing: Spacing.s2) {
                SectionTitle(text: "Trending posts")
                    .padding(.horizontal, Spacing.s4)
                    .padding(.top, Spacing.s6)
                PostListView(model: model.posts, endpoints: endpoints, emptyTitle: "Nothing trending", emptyDetail: "Popular posts will show up here.")
            }
        }
    }

    private var tags: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                switch model.tagsPhase {
                case .idle, .loading:
                    HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 120)
                case .failed(let error):
                    FeedErrorView(message: PostListView.message(for: error)) { Task { await model.refresh() } }.frame(minHeight: 240)
                case .loaded:
                    if model.tags.isEmpty {
                        Text("No hot tags for this reach and timeframe.")
                            .font(PubkyFont.body)
                            .foregroundStyle(Color.baseMutedForeground)
                            .padding(.top, Spacing.s6)
                    }
                    VStack(spacing: Spacing.s3) {
                        ForEach(Array(model.featured.enumerated()), id: \.element.label) { index, tag in
                            HotTagCard(rank: index + 1, tag: tag, timeframe: model.filter.timeframe, taggers: model.taggers, endpoints: endpoints) {
                                linkHandler.open(.tag(label: tag.label))
                            } openTagger: { linkHandler.open(.profile(pubky: $0)) }
                        }
                    }
                    FlowLayout(spacing: Spacing.s2) {
                        ForEach(model.overview, id: \.label) { tag in
                            TagChipView(label: tag.label, count: tag.taggedCount) { linkHandler.open(.tag(label: tag.label)) }
                        }
                    }
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .refreshable { await model.refresh() }
    }

    private var users: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                SectionTitle(text: "Active users")
                switch model.usersPhase {
                case .idle, .loading:
                    HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 120)
                case .failed(let error):
                    FeedErrorView(message: PostListView.message(for: error)) { Task { await model.refresh() } }.frame(minHeight: 240)
                case .loaded:
                    if model.users.isEmpty {
                        Text("No active users for this reach and timeframe.")
                            .font(PubkyFont.body)
                            .foregroundStyle(Color.baseMutedForeground)
                    }
                    ForEach(model.users, id: \.details.id) { user in
                        UserCardView(user: user, endpoints: endpoints) {
                            linkHandler.open(.profile(pubky: user.details.id))
                        } openTag: { linkHandler.open(.tag(label: $0)) }
                    }
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .refreshable { await model.refresh() }
    }
}

/// Figma "Pubky / Hot / Card": tag colour wash, rank circle, `text-xl/bold` label, tagger avatar
/// stack with a "+n" bubble, and the timeframe post count.
struct HotTagCard: View {
    let rank: Int
    let tag: NexusHotTag
    let timeframe: HotTimeframe
    let taggers: [String: NexusUserDetails]
    let endpoints: NexusEndpoints
    let open: () -> Void
    let openTagger: (String) -> Void

    var body: some View {
        Button(action: open) {
            VStack(alignment: .leading, spacing: Spacing.s1) {
                HStack(spacing: Spacing.s2) {
                    Text("\(rank)")
                        .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                        .foregroundStyle(Color.baseForeground)
                        .frame(width: 24, height: 24)
                        .overlay(Circle().strokeBorder(Color.baseForeground.opacity(0.9), lineWidth: 1))
                    Text(tag.label)
                        .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
                        .foregroundStyle(Color.baseForeground)
                        .lineLimit(1)
                    Spacer(minLength: Spacing.s2)
                    HStack(spacing: -8) {
                        ForEach(tag.taggersID.prefix(NexusPolicy.hotTaggersPerTag), id: \.self) { pubky in
                            let details = taggers[pubky]
                            Button { openTagger(pubky) } label: {
                                AvatarView(url: details?.image == nil ? nil : endpoints.avatarURL(pubky: pubky, indexedAt: details?.indexedAt ?? 0), name: details?.name ?? pubky, size: 32, pubky: pubky)
                                    .overlay(Circle().strokeBorder(Color.baseBackground, lineWidth: 1))
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("Open profile of \(details?.name ?? pubky.shortPubky)")
                        }
                        if tag.taggersCount > NexusPolicy.hotTaggersPerTag {
                            Text("+\(tag.taggersCount - NexusPolicy.hotTaggersPerTag)")
                                .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                                .foregroundStyle(Color.baseForeground)
                                .frame(width: 32, height: 32)
                                .background(Color.baseBackground, in: Circle())
                                .overlay(Circle().strokeBorder(Color.baseMutedForeground, lineWidth: 1))
                        }
                    }
                }
                Text(timeframe.postsLabel(tag.taggedCount))
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseSecondaryForeground)
            }
            .padding(Spacing.s6)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background {
                ZStack {
                    TagColor.color(for: tag.label)
                    Color.baseBackground.opacity(0.7)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(rank). \(tag.label), \(timeframe.postsLabel(tag.taggedCount))")
        .accessibilityIdentifier(AccessibilityID.hotTagCard(rank))
    }
}

/// Reach and Timeframe for the Hot page (web `useHotStore`).
struct HotFilterDrawerView: View {
    @Binding var filter: HotFilter

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                DrawerSectionTitle(title: "Reach")
                VStack(alignment: .leading, spacing: 0) {
                    ForEach([FeedReach.all, .network, .following, .friends]) { reach in
                        FilterItem(icon: icon(for: reach), title: reach.title, isSelected: filter.reach == reach) { filter.reach = reach }
                    }
                }
            }
            VStack(alignment: .leading, spacing: Spacing.s2) {
                DrawerSectionTitle(title: "Timeframe")
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(HotTimeframe.allCases) { timeframe in
                        FilterItem(icon: .iconClock, title: timeframe.title, isSelected: filter.timeframe == timeframe) { filter.timeframe = timeframe }
                    }
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.hotFilterDrawer)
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
}

/// Figma "Pro Blocks / Tab Nav Links" with labels: 20pt icon + `text-sm/medium`, equal width,
/// hairline underline. The home feed's tabs are the same shape.
struct LabelTabsBar<Tab: Hashable & Identifiable>: View {
    let tabs: [Tab]
    @Binding var selected: Tab
    let title: KeyPath<Tab, String>
    let icon: (Tab) -> ImageResource
    let accessibilityID: (Tab) -> String

    /// The tab glyph, in step with its label's text size.
    @ScaledMetric(relativeTo: .subheadline) private var iconSide: CGFloat = 20

    var body: some View {
        HStack(spacing: 0) {
            ForEach(tabs) { tab in
                let isSelected = tab == selected
                Button {
                    selected = tab
                } label: {
                    HStack(spacing: Spacing.s2) {
                        Image(icon(tab)).resizable().frame(width: iconSide, height: iconSide)
                        Text(tab[keyPath: title])
                            .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                    }
                    .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 14)
                    .frame(maxWidth: .infinity)
                    .overlay(alignment: .bottom) { Rectangle().fill(isSelected ? Color.baseForeground : Color.baseBorder).frame(height: 1) }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier(accessibilityID(tab))
                .accessibilityAddTraits(isSelected ? [.isSelected] : [])
            }
        }
        // No fixed height: 48pt at the default text size (icon plus padding, the underline drawn over the
        // bottom edge), and the tabs' labels wrap and grow the bar at larger ones.
    }
}
