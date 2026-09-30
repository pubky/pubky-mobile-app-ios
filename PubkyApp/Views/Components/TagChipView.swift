import SwiftUI

/// Figma "Pubky / Post / Tag": at least 32pt tall (it grows with Dynamic Type), radius 8, the tag colour under a 70% `base/background`
/// wash, bold label and a 50% count. Selected/related tags get the colour as a border.
struct TagChipView: View {
    let label: String
    let count: Int
    var isHighlighted = false
    var onTap: (() -> Void)?

    var body: some View {
        Button {
            onTap?()
        } label: {
            HStack(spacing: 6) {
                Text(label)
                    .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                if count > 0 {
                    Text("\(count)")
                        .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                        .opacity(0.5)
                }
            }
            .foregroundStyle(Color.baseForeground)
            .lineLimit(1)
            .padding(.horizontal, Spacing.s3)
            .padding(.vertical, 6)
            .frame(minHeight: 32)
            .background {
                ZStack {
                    TagColor.color(for: label)
                    Color.baseBackground.opacity(0.7)
                }
            }
            .overlay {
                if isHighlighted {
                    RoundedRectangle(cornerRadius: 8).strokeBorder(TagColor.color(for: label), lineWidth: 1)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8))
        }
        .buttonStyle(.plain)
        .disabled(onTap == nil)
        .accessibilityLabel("Tag \(label), \(count)")
    }
}

/// Figma "Button/Tag", "Button/Reply" …: secondary pill, at least 32pt tall, 16pt icon, `text-xs/bold` muted count.
struct PostActionPill: View {
    let icon: ImageResource
    var count: Int?
    let accessibilityLabel: String
    var hint: String?
    var identifier: String?
    var action: (() -> Void)?

    var body: some View {
        Button {
            action?()
        } label: {
            HStack(spacing: 6) {
                Image(icon).resizable().frame(width: 16, height: 16)
                if let count {
                    Text("\(count)")
                        .font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                        .lineLimit(1)
                        // Never squeezed into "1…": the row around it wraps instead (`PostCardView.interactRow`).
                        .fixedSize()
                }
            }
            .foregroundStyle(Color.baseMutedForeground)
            .padding(.horizontal, 14)
            .padding(.vertical, 6)
            .frame(minHeight: 32)
            .background(Color.baseSecondary, in: Capsule())
        }
        .buttonStyle(.plain)
        .disabled(action == nil)
        .accessibilityLabel(accessibilityLabel)
        .accessibilityHint(hint ?? "")
        .accessibilityIdentifier(identifier ?? "")
    }
}
