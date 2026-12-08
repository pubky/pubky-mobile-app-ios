import SwiftUI

/// What a notification says and where it goes (web `NotificationItem.utils`).
struct NotificationPresentation {
    let text: String
    let icon: ImageResource
    let destination: PostLink?

    init(_ notification: NexusNotification, actorName: String?, viewer: String) {
        let body = notification.body
        let name = actorName?.isEmpty == false ? actorName! : (notification.actor?.shortPubky.uppercased() ?? "Someone")
        let kind = PostKind(wireValue: body.postKind ?? "note")
        func subject(_ plain: String, collection: String, article: String) -> String {
            switch kind {
            case .collection: return collection
            case .article: return article
            default: return plain
            }
        }
        func post(_ uri: String?) -> PostLink? {
            guard let uri, let id = NexusRepository.compositeIDs(fromPostURIs: [uri]).first else { return nil }
            let parts = id.split(separator: ":", maxSplits: 1).map(String.init)
            guard parts.count == 2 else { return nil }
            return .post(author: parts[0], id: parts[1])
        }
        switch body.type {
        case "follow":
            text = "\(name) followed you"; icon = .iconUserRoundPlus; destination = notification.actor.map { .profile(pubky: $0) }
        case "unfollow", "lost_friend":
            text = "\(name) unfollowed you"; icon = .iconUserRoundMinus; destination = notification.actor.map { .profile(pubky: $0) }
        case "new_friend":
            text = "\(name) is now your friend"; icon = .iconHeartHandshake; destination = notification.actor.map { .profile(pubky: $0) }
        case "tag_post":
            text = "\(name) \(subject("tagged your post", collection: "tagged your collection", article: "tagged your article"))"
            icon = .iconTag; destination = post(body.postURI)
        case "tag_profile":
            text = "\(name) tagged your profile"; icon = .iconTag; destination = .profile(pubky: viewer)
        case "untag_profile":
            text = "\(name) removed a tag from your profile"; icon = .iconTag; destination = .profile(pubky: viewer)
        case "untag_post":
            text = "\(name) removed a tag from your post"; icon = .iconTag; destination = post(body.postURI)
        case "reply":
            text = "\(name) \(subject("replied to your post", collection: "replied to your collection", article: "replied to your article"))"
            icon = .iconMessageCircle; destination = post(body.parentPostURI) ?? post(body.replyURI)
        case "repost":
            text = "\(name) \(subject("reposted your post", collection: "reposted your collection", article: "reposted your article"))"
            icon = .iconRepeat; destination = post(body.repostURI) ?? post(body.embedURI)
        case "mention":
            text = "\(name) \(subject("mentioned you in post", collection: "mentioned you in a collection", article: "mentioned you in an article"))"
            icon = .iconAtSign; destination = post(body.postURI)
        case "post_deleted":
            text = "\(name) \(subject("deleted a post", collection: "deleted a collection", article: "deleted an article"))"
            icon = .iconTrash2; destination = nil
        case "post_edited":
            text = "\(name) edited a post you have interacted with"; icon = .iconPencil; destination = post(body.editedURI)
        default:
            text = "\(name): \(body.type.replacingOccurrences(of: "_", with: " "))"; icon = .iconBell; destination = nil
        }
    }
}

/// Figma "Pubky / Profile / Notifications": "Notifications (n)", a type filter, and a card of rows
/// (24pt actor avatar, `text-sm/medium` text, time, type glyph with an unread dot).
struct NotificationsView: View {
    @Bindable var model: NotificationsModel

    let endpoints: NexusEndpoints
    @Environment(\.postLinkHandler) private var linkHandler

    private static let filters: [(title: String, type: String?)] = [
        ("Show All", nil), ("Follows", "follow"), ("Friends", "new_friend"), ("Tags", "tag_post"), ("Profile tags", "tag_profile"),
        ("Mentions", "mention"), ("Replies", "reply"), ("Reposts", "repost"), ("Deleted", "post_deleted"), ("Edited", "post_edited"),
        ("Removed tags", "untag_profile"),
    ]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                SectionTitle(text: "Notifications (\(model.items.count))")
                Menu {
                    ForEach(Self.filters, id: \.title) { entry in
                        Button {
                            model.typeFilter = entry.type
                        } label: {
                            if model.typeFilter == entry.type { Label(entry.title, systemImage: "checkmark") } else { Text(entry.title) }
                        }
                    }
                } label: {
                    HStack(spacing: Spacing.s1) {
                        Text(Self.filters.first { $0.type == model.typeFilter }?.title ?? "Show All")
                            .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                        Image(.iconChevronDown).resizable().frame(width: 24, height: 24)
                    }
                    .foregroundStyle(Color.baseForeground)
                    .frame(minHeight: 32)
                }
                .accessibilityIdentifier(AccessibilityID.notificationsFilter)

                switch model.phase {
                case .idle, .loading:
                    HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 120)
                case .failed(let error):
                    FeedErrorView(message: PostListView.message(for: error)) { Task { await model.refresh() } }.frame(minHeight: 240)
                case .loaded:
                    if model.visible.isEmpty {
                        if !model.items.isEmpty && !model.reachedEnd {
                            // The filter hides everything loaded so far; `fillVisibleRows` is paging on.
                            ProgressView().tint(Color.baseBrand).frame(maxWidth: .infinity).padding(.vertical, Spacing.s4)
                        } else {
                            Text(model.items.isEmpty ? "No notifications yet." : "No notifications of this type.")
                                .font(PubkyFont.body)
                                .foregroundStyle(Color.baseMutedForeground)
                                .padding(.vertical, Spacing.s4)
                        }
                    } else {
                        // Lazy: a row's `.task` (the paging trigger) only fires for rows that are on screen.
                        LazyVStack(spacing: Spacing.s4) {
                            ForEach(model.visible) { item in
                                row(item)
                                    .task { await model.loadMoreIfNeeded(currentItem: item) }
                            }
                            if model.isLoadingMore {
                                ProgressView().tint(Color.baseBrand).frame(maxWidth: .infinity)
                            } else if model.pagingError != nil {
                                PagingRetryRow { Task { await model.loadMore() } }
                            }
                        }
                        .padding(Spacing.s6)
                        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
                    }
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .refreshable { await model.refresh() }
        .task {
            await model.onAppear()
            model.markSeen()
        }
        // Keyed by page count and filter: a filter that hides the loaded tail keeps fetching, and rows it newly shows get their actors.
        .task(id: FillKey(count: model.items.count, filter: model.typeFilter)) { await model.fillVisibleRows() }
        // Only a newer first row (a refresh) has anything new to mark; older pages appended below cannot.
        .onChange(of: model.items.first?.id) { _, _ in model.markSeen() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.notificationsList)
    }

    private struct FillKey: Hashable {
        let count: Int
        let filter: String?
    }

    private func row(_ item: NexusNotification) -> some View {
        let actor = item.actor.flatMap { model.actors[$0] }
        let presentation = NotificationPresentation(item, actorName: actor?.name, viewer: model.pubky)
        let isUnread = item.timestamp > (model.highlightSince ?? model.lastSeen)
        return Button {
            if let destination = presentation.destination { linkHandler.open(destination) }
        } label: {
            HStack(spacing: Spacing.s2) {
                AvatarView(url: actor?.image == nil ? nil : endpoints.avatarURL(pubky: actor!.id, indexedAt: actor!.indexedAt), name: actor?.name ?? item.actor, size: 24, pubky: actor?.id ?? item.actor)
                Text(presentation.text)
                    .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                    .foregroundStyle(Color.baseForeground)
                    .multilineTextAlignment(.leading)
                    .lineLimit(2)
                Spacer(minLength: Spacing.s2)
                Text(RelativeTime.string(fromMilliseconds: item.timestamp))
                    .font(PubkyFont.label)
                    .tracking(1.2)
                    .foregroundStyle(Color.baseMutedForeground)
                    .accessibilityLabel(RelativeTime.accessibleString(fromMilliseconds: item.timestamp))
                Image(presentation.icon)
                    .resizable()
                    .frame(width: 24, height: 24)
                    .foregroundStyle(Color.baseForeground)
                    .overlay(alignment: .bottomTrailing) {
                        if isUnread {
                            Circle().fill(Color.baseBrand).frame(width: 8, height: 8).offset(x: 2, y: 2)
                        }
                    }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(presentation.destination == nil)
        .accessibilityLabel(presentation.text + (isUnread ? ", new" : ""))
    }
}
