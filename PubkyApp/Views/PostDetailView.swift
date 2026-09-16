import SwiftUI

struct PostDetailView: View {
    @Bindable var model: PostDetailModel
    let endpoints: NexusEndpoints

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: Spacing.s3) {
                postSection
                repliesSection
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s3)
        }
        .background(Color.baseBackground)
        .refreshable { await model.refresh() }
        .navigationTitle("Post")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        .task { await model.onAppear() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.postDetailScreen)
    }

    @ViewBuilder
    private var postSection: some View {
        if let post = model.post {
            PostCardView(post: post, endpoints: endpoints, isExpanded: true)
        } else {
            switch model.postPhase {
            case .failed(let error):
                Text(HomeTimelineView.message(for: error))
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, Spacing.s8)
            default:
                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                    .padding(.vertical, Spacing.s8)
            }
        }
    }

    @ViewBuilder
    private var repliesSection: some View {
        Text(repliesTitle)
            .font(PubkyFont.label)
            .tracking(1.2)
            .textCase(.uppercase)
            .foregroundStyle(Color.baseMutedForeground)
            .padding(.top, Spacing.s3)
            .accessibilityIdentifier(AccessibilityID.postDetailReplies)

        switch model.repliesPhase {
        case .idle, .loading:
            HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                .padding(.vertical, Spacing.s4)
        case .failed(let error):
            Text(HomeTimelineView.message(for: error))
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
        case .loaded:
            if model.replies.isEmpty {
                Text("No replies yet.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .padding(.vertical, Spacing.s2)
            } else {
                ForEach(model.replies) { reply in
                    NavigationLink(value: AppRoute.post(author: reply.details.author, id: reply.details.id)) {
                        PostCardView(post: reply, endpoints: endpoints)
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private var repliesTitle: String {
        if case .loaded = model.repliesPhase, !model.replies.isEmpty {
            return "Replies · \(model.replies.count)"
        }
        return "Replies"
    }
}
