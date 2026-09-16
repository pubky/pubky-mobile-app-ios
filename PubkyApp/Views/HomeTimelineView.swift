import SwiftUI

struct HomeTimelineView: View {
    @Bindable var model: HomeTimelineModel
    let endpoints: NexusEndpoints
    let profile: ProfileState
    let openProfile: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            header
                .padding(.horizontal, Spacing.s4)
                .padding(.top, Spacing.s3)

            reachPicker
                .padding(.horizontal, Spacing.s4)
                .padding(.vertical, Spacing.s3)

            content
        }
        .background(Color.baseBackground)
        .toolbar(.hidden, for: .navigationBar)
        .task { await model.onAppear() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.homeScreen)
    }

    /// Figma "Pubky / Navbar / Home": logo left, account on the right.
    private var header: some View {
        HStack {
            Image(.pubkyLogo)
                .resizable()
                .scaledToFit()
                .frame(width: 109, height: 36)
                .accessibilityLabel("Pubky")
            Spacer()
            Button(action: openProfile) {
                AvatarView(url: profileAvatarURL, name: profileName, size: 36)
            }
            .accessibilityLabel("Your profile")
            .accessibilityIdentifier(AccessibilityID.homeProfileButton)
        }
        .frame(height: 36)
    }

    private var reachPicker: some View {
        Picker("Feed", selection: Binding(
            get: { model.reach },
            set: { newValue in Task { await model.select(reach: newValue) } }
        )) {
            ForEach(HomeReach.allCases) { reach in
                Text(reach.title).tag(reach)
            }
        }
        .pickerStyle(.segmented)
        .accessibilityIdentifier(AccessibilityID.homeReachPicker)
    }

    @ViewBuilder
    private var content: some View {
        switch model.phase {
        case .idle, .loading:
            VStack(spacing: Spacing.s3) {
                Spacer()
                ProgressView().tint(Color.baseBrand)
                Text("Loading your feed…")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                Spacer()
            }
            .frame(maxWidth: .infinity)

        case .failed(let error):
            FeedErrorView(message: Self.message(for: error)) {
                Task { await model.retry() }
            }

        case .loaded:
            if model.posts.isEmpty {
                VStack(spacing: Spacing.s3) {
                    Spacer()
                    Text("Nothing here yet")
                        .font(PubkyFont.heading)
                        .foregroundStyle(Color.baseForeground)
                    Text(emptyDetail)
                        .font(PubkyFont.body)
                        .foregroundStyle(Color.baseMutedForeground)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, Spacing.s8)
                    Spacer()
                }
                .frame(maxWidth: .infinity)
            } else {
                List {
                    if let error = model.lastError {
                        Text(Self.message(for: error))
                            .font(PubkyFont.caption)
                            .foregroundStyle(Color.baseMutedForeground)
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    }
                    ForEach(model.posts) { post in
                        PostCardView(post: post, endpoints: endpoints)
                            .background(
                                NavigationLink(value: AppRoute.post(author: post.details.author, id: post.details.id)) { EmptyView() }
                                    .opacity(0)
                            )
                        .listRowBackground(Color.clear)
                        .listRowSeparator(.hidden)
                        .listRowInsets(EdgeInsets(top: Spacing.s1, leading: Spacing.s4, bottom: Spacing.s1, trailing: Spacing.s4))
                        .task { await model.loadMoreIfNeeded(currentItem: post) }
                    }
                    if model.isLoadingMore {
                        HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    }
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
                .refreshable { await model.refresh() }
                .accessibilityIdentifier(AccessibilityID.homeList)
            }
        }
    }

    private var emptyDetail: String {
        switch model.reach {
        case .following: return "Posts from people you follow will show up here."
        case .friends: return "Posts from people who follow you back will show up here."
        case .all: return "No posts have been indexed yet."
        }
    }

    private var profileName: String? {
        if case .loaded(let userProfile) = profile { return userProfile.name }
        return nil
    }

    private var profileAvatarURL: URL? {
        if case .loaded(let userProfile) = profile { return userProfile.avatarURL }
        return nil
    }

    static func message(for error: NexusError) -> String {
        switch error {
        case .network: return "Couldn't reach Pubky. Check your connection and try again."
        case .notFound: return "This content isn't available."
        case .badStatus, .decoding, .encoding: return "Something went wrong loading this. Try again."
        }
    }
}

struct FeedErrorView: View {
    let message: String
    let retry: () -> Void

    var body: some View {
        VStack(spacing: Spacing.s4) {
            Spacer()
            Image(systemName: "wifi.exclamationmark")
                .font(.system(size: 36))
                .foregroundStyle(Color.baseMutedForeground)
            Text(message)
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseMutedForeground)
                .multilineTextAlignment(.center)
                .padding(.horizontal, Spacing.s8)
            Button("Retry", action: retry)
                .buttonStyle(.pubky(.secondary, fullWidth: false))
                .accessibilityIdentifier(AccessibilityID.homeRetryButton)
            Spacer()
        }
        .frame(maxWidth: .infinity)
    }
}
