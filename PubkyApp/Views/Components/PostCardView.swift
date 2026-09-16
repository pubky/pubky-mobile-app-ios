import SwiftUI

/// A post as rendered in timelines and at the top of the detail screen.
struct PostCardView: View {
    let post: TimelinePost
    let endpoints: NexusEndpoints
    /// Detail mode: full content, larger type, absolute timestamp.
    var isExpanded = false

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            header

            if !post.details.content.isEmpty {
                Text(post.details.content)
                    .font(isExpanded ? PubkyFont.lead : PubkyFont.body)
                    .foregroundStyle(Color.baseForeground)
                    .lineLimit(isExpanded ? nil : 12)
                    .fixedSize(horizontal: false, vertical: true)
                    .textSelection(.enabled)
            }

            let images = post.attachments.filter(\.isImage)
            if !images.isEmpty {
                AttachmentsView(files: images, endpoints: endpoints)
            } else if let attachments = post.details.attachments, !attachments.isEmpty {
                Label("\(attachments.count) attachment\(attachments.count == 1 ? "" : "s")", systemImage: "paperclip")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
            }

            if !post.post.tags.isEmpty {
                TagsRow(tags: post.post.tags)
            }

            if isExpanded {
                Text(RelativeTime.accessibleString(fromMilliseconds: post.details.indexedAt))
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
            }

            countsRow
        }
        .padding(Spacing.s4)
        .background(Color.baseForeground.opacity(0.04), in: RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Color.baseBorder, lineWidth: 1))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.postCard)
    }

    private var header: some View {
        HStack(alignment: .center, spacing: Spacing.s3) {
            AvatarView(url: avatarURL, name: post.author?.name, size: 40)
            VStack(alignment: .leading, spacing: 2) {
                Text(displayName)
                    .font(PubkyFont.buttonLabel)
                    .foregroundStyle(Color.baseForeground)
                    .lineLimit(1)
                    .accessibilityIdentifier(AccessibilityID.postAuthor)
                HStack(spacing: Spacing.s1) {
                    Text(post.details.author.shortPubky)
                    if !isExpanded {
                        Text("·")
                        Text(RelativeTime.string(fromMilliseconds: post.details.indexedAt))
                            .accessibilityLabel(RelativeTime.accessibleString(fromMilliseconds: post.details.indexedAt))
                    }
                }
                .font(PubkyFont.label)
                .foregroundStyle(Color.baseMutedForeground)
                .lineLimit(1)
            }
            Spacer(minLength: 0)
            if post.post.relationships.replied != nil {
                Image(systemName: "arrowshape.turn.up.left")
                    .font(.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .accessibilityLabel("Reply")
            } else if post.post.relationships.reposted != nil {
                Image(systemName: "arrow.2.squarepath")
                    .font(.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .accessibilityLabel("Repost")
            }
        }
    }

    private var countsRow: some View {
        HStack(spacing: Spacing.s5) {
            Label("\(post.post.counts.replies)", systemImage: "bubble.left")
                .accessibilityLabel("\(post.post.counts.replies) replies")
            Label("\(post.post.counts.reposts)", systemImage: "arrow.2.squarepath")
                .accessibilityLabel("\(post.post.counts.reposts) reposts")
            Label("\(post.post.counts.tags)", systemImage: "tag")
                .accessibilityLabel("\(post.post.counts.tags) tags")
            Spacer()
        }
        .font(PubkyFont.label)
        .foregroundStyle(Color.baseMutedForeground)
        .labelStyle(.titleAndIcon)
    }

    private var displayName: String {
        let name = post.author?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? "Unnamed" : name
    }

    private var avatarURL: URL? {
        guard let author = post.author, author.image != nil else { return nil }
        return endpoints.avatarURL(pubky: author.id, indexedAt: author.indexedAt)
    }
}

/// Image attachments in a 1–4 tile grid using the CDN `feed` variant.
struct AttachmentsView: View {
    let files: [NexusFileDetails]
    let endpoints: NexusEndpoints

    var body: some View {
        let shown = Array(files.prefix(4))
        let columns = shown.count == 1 ? 1 : 2
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: Spacing.s2), count: columns), spacing: Spacing.s2) {
            ForEach(shown, id: \.uri) { file in
                Color.baseSecondary
                    .aspectRatio(shown.count == 1 ? 16 / 10 : 1, contentMode: .fit)
                    .overlay {
                        AsyncImage(url: endpoints.fileURL(relativePath: file.urls.feed)) { phase in
                            switch phase {
                            case .success(let image):
                                image.resizable().scaledToFill()
                            case .empty:
                                ProgressView().tint(Color.baseMutedForeground)
                            case .failure:
                                Image(systemName: "photo").foregroundStyle(Color.baseMutedForeground)
                            @unknown default:
                                EmptyView()
                            }
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .accessibilityLabel(file.name)
            }
        }
    }
}

struct TagsRow: View {
    let tags: [NexusTag]

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: Spacing.s2) {
                ForEach(tags, id: \.label) { tag in
                    HStack(spacing: Spacing.s1) {
                        Text(tag.label)
                        Text("\(tag.taggersCount)")
                            .foregroundStyle(Color.baseMutedForeground)
                    }
                    .font(PubkyFont.label)
                    .foregroundStyle(tag.relationship ? Color.baseBrand : Color.baseForeground)
                    .padding(.horizontal, Spacing.s3)
                    .padding(.vertical, 6)
                    .background(Color.baseSecondary, in: Capsule())
                    .accessibilityLabel("Tag \(tag.label), \(tag.taggersCount)")
                }
            }
        }
    }
}
