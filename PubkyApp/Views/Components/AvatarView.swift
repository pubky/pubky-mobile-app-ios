import SwiftUI

/// Circular avatar with an initial-letter placeholder, matching the web app's fallback.
struct AvatarView: View {
    let url: URL?
    let name: String?
    var size: CGFloat = 40

    var body: some View {
        Group {
            if let url {
                CachedAsyncImage(url: url, points: size) { phase in
                    switch phase {
                    case .success(let image):
                        image.resizable().scaledToFill()
                    case .empty:
                        placeholder
                    case .failure:
                        placeholder
                    @unknown default:
                        placeholder
                    }
                }
            } else {
                placeholder
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .overlay(Circle().strokeBorder(Color.baseBorder, lineWidth: 1))
        .accessibilityHidden(true)
    }

    private var placeholder: some View {
        ZStack {
            Circle().fill(Color.baseSecondary)
            if let initial = name?.trimmingCharacters(in: .whitespaces).first {
                Text(String(initial).uppercased())
                    .font(.custom(PubkyFont.Family.bold, size: size * 0.42))
                    .foregroundStyle(Color.baseSecondaryForeground)
            } else {
                Image(systemName: "person.fill")
                    .font(.system(size: size * 0.45))
                    .foregroundStyle(Color.baseMutedForeground)
            }
        }
    }
}
