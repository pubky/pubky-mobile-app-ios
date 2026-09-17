import SwiftUI

/// Figma "Search - 375px" / "Search Results - 375px": a capsule search field, recent searches and
/// hot tags while empty; tags, people and posts once there is a query.
struct SearchView: View {
    @Bindable var model: SearchModel
    let endpoints: NexusEndpoints

    @FocusState private var focused: Bool
    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                field
                if let results = model.results {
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
        .onAppear { if model.results == nil { focused = true } }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.searchScreen)
    }

    /// Figma "Pubky / Search": 48pt capsule, border, blurred fill, search glyph at the trailing end.
    private var field: some View {
        HStack(spacing: Spacing.s3) {
            TextField("Search", text: $model.query)
                .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                .foregroundStyle(Color.baseForeground)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.search)
                .focused($focused)
                .onSubmit { Task { await model.submit() } }
                .onChange(of: model.query) { _, _ in model.queryChanged() }
                .accessibilityIdentifier(AccessibilityID.searchField)
            if model.isSearching {
                ProgressView().tint(Color.baseMutedForeground)
            } else if !model.query.isEmpty {
                Button {
                    model.query = ""
                    model.queryChanged()
                } label: {
                    Image(.iconX).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Clear search")
            } else {
                Image(.iconSearch).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
            }
        }
        .padding(.horizontal, Spacing.s5)
        .frame(height: 48)
        .background(Color.baseForeground.opacity(0.05), in: Capsule())
        .overlay(Capsule().strokeBorder(Color.baseBorder, lineWidth: 1))
    }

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
                            TagChipView(label: term, count: 0) {
                                model.query = term
                                Task { await model.submit() }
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
                            TagChipView(label: tag.label, count: 0) { linkHandler.open(.tag(label: tag.label)) }
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func resultsView(_ results: SearchModel.Results) -> some View {
        if let error = model.error {
            FeedErrorView(message: PostListView.message(for: error)) { Task { await model.search(results.query) } }
                .frame(height: 240)
        } else if results.tags.isEmpty, results.people.isEmpty, results.posts.isEmpty, !model.isSearching {
            VStack(spacing: Spacing.s3) {
                Text("No results").font(PubkyFont.heading).foregroundStyle(Color.baseForeground)
                Text("Nothing matches “\(results.query)” yet.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .multilineTextAlignment(.center)
            }
            .frame(maxWidth: .infinity)
            .padding(.top, Spacing.s8)
        } else {
            if !results.tags.isEmpty {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SectionTitle(text: "Tags")
                    FlowLayout(spacing: Spacing.s2) {
                        ForEach(results.tags, id: \.self) { label in
                            TagChipView(label: label, count: 0) {
                                model.remember(results.query)
                                linkHandler.open(.tag(label: label))
                            }
                        }
                    }
                }
            }
            if !results.people.isEmpty {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SectionTitle(text: "People")
                    LazyVGrid(columns: [GridItem(.flexible(), spacing: Spacing.s3), GridItem(.flexible(), spacing: Spacing.s3)], spacing: Spacing.s3) {
                        ForEach(results.people, id: \.id) { user in
                            UserRow(user: user, endpoints: endpoints, showsFollowButton: false) {
                                model.remember(results.query)
                                linkHandler.open(.profile(pubky: user.id))
                            }
                            .padding(Spacing.s4)
                            .frame(height: 84)
                            .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
                        }
                    }
                }
            }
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
