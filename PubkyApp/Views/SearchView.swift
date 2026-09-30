import SwiftUI

/// Figma "Search - 375px" / "Search Results - 375px": a capsule search field that holds the
/// selected tags as chips, recent searches and hot tags while empty; full-text results (tags,
/// people, posts) or tag results (people, collections, posts) otherwise.
struct SearchView: View {
    @Bindable var model: SearchModel
    let endpoints: NexusEndpoints

    @FocusState private var focused: Bool
    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                field
                if model.isTagMode {
                    tagResults
                } else if let results = model.results {
                    resultsView(results)
                } else {
                    suggestions
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Color.baseBackground)
        .navigationTitle("Search")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        .task { await model.onAppear() }
        .onAppear { if model.results == nil, !model.isTagMode { focused = true } }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.searchScreen)
    }

    // MARK: Field

    /// Figma "Pubky / Search" (Type=Tags): capsule of at least 48pt; selected tags as chips with an X, the text
    /// field, "Save" (saving a feed is a homeserver write, disabled) and an X clearing everything.
    private var field: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: Spacing.s2) {
                ForEach(model.selectedTags, id: \.self) { label in
                    SearchTagChip(label: label) { Task { await model.removeTag(label) } }
                }
                TextField(model.isTagMode ? "Add tag" : "Search", text: $model.query)
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.search)
                    .focused($focused)
                    .onSubmit { Task { await model.submit() } }
                    .onChange(of: model.query) { _, _ in model.queryChanged() }
                    .frame(minWidth: model.isTagMode ? 96 : 200)
                    .accessibilityIdentifier(AccessibilityID.searchField)
                if model.isTagMode {
                    Text("Save")
                        .font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                        .foregroundStyle(Color.baseSecondaryForeground)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 6)
                        .frame(minHeight: 32)
                        .background(Color.baseSecondary, in: Capsule())
                        .opacity(0.5)
                        .accessibilityLabel("Save as feed (coming soon)")
                }
                if model.isSearching {
                    ProgressView().tint(Color.baseMutedForeground)
                } else if model.isTagMode || !model.query.isEmpty {
                    Button {
                        model.query = ""
                        model.clearTags()
                        model.queryChanged()
                    } label: {
                        Image(.iconX).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground.opacity(0.7))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Clear search")
                    .accessibilityIdentifier(AccessibilityID.searchClear)
                } else {
                    Image(.iconSearch).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
                }
            }
            .padding(.horizontal, Spacing.s5)
            // Room above and below the text once it outgrows the 48pt capsule (large Dynamic Type sizes).
            .padding(.vertical, Spacing.s2)
            .frame(minWidth: UIScreen.main.bounds.width - Spacing.s4 * 2)
        }
        .frame(minHeight: 48)
        .background(Color.baseForeground.opacity(0.05), in: Capsule())
        .overlay(Capsule().strokeBorder(Color.baseBorder, lineWidth: 1))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.searchBar)
    }

    // MARK: Empty state

    private var suggestions: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            if !model.recent.isEmpty {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    HStack {
                        SearchLabel(text: "RECENT SEARCHES")
                        Spacer()
                        Button("Clear") { model.clearRecent() }
                            .font(PubkyFont.label)
                            .foregroundStyle(Color.baseMutedForeground)
                            .accessibilityIdentifier(AccessibilityID.searchClearRecent)
                    }
                    FlowLayout(spacing: Spacing.s2) {
                        ForEach(model.recent, id: \.self) { term in
                            TagChipView(label: term.hasPrefix("#") ? String(term.dropFirst()) : term, count: 0) {
                                Task { await model.recall(term) }
                            }
                        }
                    }
                    .accessibilityIdentifier(AccessibilityID.searchRecent)
                }
            }
            if !model.hotTags.isEmpty {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SearchLabel(text: "HOT TAGS")
                    FlowLayout(spacing: Spacing.s2) {
                        ForEach(model.hotTags, id: \.label) { tag in
                            TagChipView(label: tag.label, count: 0) { Task { await model.addTag(tag.label) } }
                        }
                    }
                }
            }
        }
    }

    // MARK: Full-text results

    @ViewBuilder
    private func resultsView(_ results: SearchModel.Results) -> some View {
        if let error = model.error {
            FeedErrorView(message: PostListView.message(for: error)) { Task { await model.search(results.query) } }
                .frame(minHeight: 240)
        } else if results.tags.isEmpty, results.people.isEmpty, results.posts.isEmpty, !model.isSearching {
            emptyState("Nothing matches “\(results.query)” yet.")
        } else {
            if !results.tags.isEmpty {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SectionTitle(text: "Tags")
                    FlowLayout(spacing: Spacing.s2) {
                        ForEach(results.tags, id: \.self) { label in
                            TagChipView(label: label, count: 0) { Task { await model.addTag(label) } }
                        }
                    }
                }
            }
            if !results.people.isEmpty { peopleSection(results.people) }
            if !results.posts.isEmpty {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SectionTitle(text: "Posts")
                    LazyVStack(spacing: Spacing.s3) {
                        ForEach(results.posts) { post in
                            PostCardView(post: post, endpoints: endpoints)
                                .contentShape(Rectangle())
                                .onTapGesture {
                                    model.remember(results.query)
                                    linkHandler.open(.post(author: post.details.author, id: post.details.id))
                                }
                        }
                    }
                }
            }
        }
    }

    // MARK: Tag results (web `SearchPeople`, `SearchCollections`, tagged stream)

    @ViewBuilder
    private var tagResults: some View {
        if !model.tagSuggestions.isEmpty {
            FlowLayout(spacing: Spacing.s2) {
                ForEach(model.tagSuggestions, id: \.self) { label in
                    TagChipView(label: label, count: 0) { Task { await model.addTag(label) } }
                }
            }
        }
        switch model.tagPeoplePhase {
        case .idle, .loading:
            HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 80)
        case .failed, .loaded:
            if !model.tagPeople.isEmpty { peopleSection(model.tagPeople) }
            if !model.tagCollections.isEmpty {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SectionTitle(text: "Collections")
                    LazyVStack(spacing: Spacing.s3) {
                        ForEach(model.tagCollections) { post in
                            PostCardView(post: post, endpoints: endpoints)
                                .contentShape(Rectangle())
                                .onTapGesture { linkHandler.open(.post(author: post.details.author, id: post.details.id)) }
                        }
                    }
                }
            }
        }
        if let posts = model.tagPosts {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                SectionTitle(text: "Posts")
                switch posts.phase {
                case .idle, .loading:
                    HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 80)
                case .failed(let error):
                    FeedErrorView(message: PostListView.message(for: error)) { Task { await posts.retry() } }.frame(minHeight: 200)
                case .loaded:
                    if posts.posts.isEmpty {
                        emptyState("No posts tagged \(model.selectedTags.map { "#\($0)" }.joined(separator: " ")) yet.")
                    } else {
                        LazyVStack(spacing: Spacing.s3) {
                            ForEach(posts.posts) { post in
                                PostCardView(post: post, endpoints: endpoints)
                                    .contentShape(Rectangle())
                                    .onTapGesture { linkHandler.open(.post(author: post.details.author, id: post.details.id)) }
                                    .task { await posts.loadMoreIfNeeded(currentItem: post) }
                            }
                            if posts.isLoadingMore { ProgressView().tint(Color.baseBrand) }
                        }
                    }
                }
            }
            .accessibilityIdentifier(AccessibilityID.searchTagPosts)
        }
    }

    /// Figma "Pubky / Feed / People": two-column cards of at least 84pt; one column at accessibility text sizes,
    /// where half the width cannot hold a name.
    private func peopleSection(_ people: [NexusUserDetails]) -> some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            SectionTitle(text: "People")
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: Spacing.s3), count: dynamicTypeSize.isAccessibilitySize ? 1 : 2), spacing: Spacing.s3) {
                ForEach(people, id: \.id) { user in
                    UserRow(user: user, endpoints: endpoints, showsFollowButton: false) {
                        if let results = model.results { model.remember(results.query) }
                        linkHandler.open(.profile(pubky: user.id))
                    }
                    .padding(Spacing.s4)
                    .frame(minHeight: 84)
                    .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
                }
            }
        }
    }

    private func emptyState(_ detail: String) -> some View {
        VStack(spacing: Spacing.s3) {
            Text("No results").font(PubkyFont.heading).foregroundStyle(Color.baseForeground)
            Text(detail)
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseMutedForeground)
                .multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, Spacing.s8)
    }
}

/// Figma "Pubky / Post / Tag" with a close glyph: a selected search tag.
private struct SearchTagChip: View {
    let label: String
    let remove: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s1) {
            Text(label)
                .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                .foregroundStyle(Color.baseForeground)
                .lineLimit(1)
            Button(action: remove) {
                Image(.iconX).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseForeground.opacity(0.7))
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Remove #\(label)")
            .accessibilityIdentifier(AccessibilityID.searchRemoveTag(label))
        }
        .padding(.horizontal, Spacing.s3)
        .padding(.vertical, 6)
        .frame(minHeight: 32)
        .background {
            ZStack {
                TagColor.color(for: label)
                Color.baseBackground.opacity(0.7)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

/// `text-xs/medium` uppercase tracking 1.2 label above suggestion groups.
private struct SearchLabel: View {
    let text: String

    var body: some View {
        Text(text)
            .font(PubkyFont.label)
            .tracking(1.2)
            .foregroundStyle(Color.baseMutedForeground)
    }
}
