import SwiftUI

/// What stands where the moderation account's flagged content would be (web `PostContentBlurred` and
/// `ModerationBlurOverlay`): blurred filler under an eye-off icon and a label. A tap shows the content, and does not open
/// the card around it, because this is a button inside the card's content, like the author button.
struct ModeratedContentView: View {
    enum Kind {
        case post
        case collection

        /// The kind of a post's `details.kind`: only a collection is told apart.
        nonisolated init(postKind: String) {
            self = postKind == "collection" ? .collection : .post
        }

        /// The web's copy, also what VoiceOver reads for the placeholder.
        nonisolated var label: String {
            switch self {
            case .post: return "Post content moderated."
            case .collection: return "Collection content moderated."
            }
        }
    }

    /// The web's lorem-ipsum filler (`PostContentBlurred`), blurred beyond reading.
    private static let filler = "Lorem ipsum dolor sit amet, consectetur adipiscing elit. Sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris nisi ut aliquip ex ea commodo consequat."

    let kind: Kind
    let unblur: () -> Void

    var body: some View {
        Button {
            unblur()
        } label: {
            ZStack {
                Text(Self.filler)
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .padding(Spacing.s4)
                    .blur(radius: 20)
                    .accessibilityHidden(true)
                VStack(spacing: Spacing.s2) {
                    Image(.iconEyeOff).resizable().frame(width: 24, height: 24)
                    Text(kind.label)
                        .font(PubkyFont.caption)
                        .multilineTextAlignment(.center)
                }
                .foregroundStyle(Color.baseMutedForeground)
            }
            .frame(maxWidth: .infinity)
            .clipped()
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(kind.label)
        .accessibilityHint("Show blurred content")
        .accessibilityIdentifier(AccessibilityID.postModerated)
    }
}

extension AccessibilityID {
    /// The placeholder of a moderated post or collection, in a card or a repost preview.
    static let postModerated = "post.moderated"
}
