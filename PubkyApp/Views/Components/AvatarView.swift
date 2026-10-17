import SwiftUI

/// Circular avatar with an initial-letter placeholder, matching the web app's fallback.
///
/// With `pubky`, the viewer's avatar shows what they saved this session (`LocalProfileModel`) everywhere at once, as the
/// web's `AvatarWithFallback` override: the uploaded file, or the initial after a removal, whatever `url` says. Passing
/// `pubky` also covers a first avatar, which has no `url` yet (the web keys its override on the URL, so it does not).
struct AvatarView: View {
    /// What an avatar draws.
    enum Source: Equatable {
        case remote(URL)
        case local(URL)
        case initial
    }

    let url: URL?
    let name: String?
    var size: CGFloat = 40
    /// Whose avatar this is, when the call site knows.
    var pubky: String?
    /// UI tests only: the avatar becomes an element named `accessibilityName` with this identifier plus `.local`,
    /// `.image` or `.initial`, by what it draws. Without it the avatar stays hidden from accessibility, as before.
    var accessibilityID: String?
    /// What VoiceOver calls the avatar when `accessibilityID` makes it an element.
    var accessibilityName = "Avatar"

    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?

    /// `url`, unless `pubky` is the viewer and they saved a new picture (the local file) or removed it (the initial).
    nonisolated static func source(url: URL?, pubky: String?, viewer: String?, entry: LocalProfileModel.Entry?) -> Source {
        if let pubky, pubky == viewer, let entry {
            switch entry.avatar {
            case .replaced(let file): return .local(file)
            case .deleted: return .initial
            case .unchanged: break
            }
        }
        return url.map(Source.remote) ?? .initial
    }

    /// The name the initial is drawn from: the viewer's saved one after a save (Nexus may still have the old one),
    /// else `name`.
    nonisolated static func initialName(name: String?, pubky: String?, viewer: String?, entry: LocalProfileModel.Entry?) -> String? {
        guard let pubky, pubky == viewer, let entry else { return name }
        return entry.name
    }

    /// The viewer's saved entry when this is their avatar. Read only then, so other avatars do not observe it.
    private var entry: LocalProfileModel.Entry? {
        guard let localProfile, let pubky, pubky == localProfile.viewer else { return nil }
        return localProfile.entry
    }

    var body: some View {
        let saved = entry
        let source = Self.source(url: url, pubky: pubky, viewer: localProfile?.viewer, entry: saved)
        let initialName = Self.initialName(name: name, pubky: pubky, viewer: localProfile?.viewer, entry: saved)
        Group {
            switch source {
            case .remote(let url), .local(let url):
                CachedAsyncImage(url: url, points: size) { phase in
                    switch phase {
                    case .success(let image):
                        image.resizable().scaledToFill()
                            .modifier(AvatarAccessibility(identifier: accessibilityID.map { $0 + (source == .local(url) ? ".local" : ".image") }, label: accessibilityName))
                    default:
                        placeholder(initialName)
                    }
                }
            case .initial:
                placeholder(initialName)
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .overlay(Circle().strokeBorder(Color.baseBorder, lineWidth: 1))
        .accessibilityHidden(accessibilityID == nil)
    }

    private func placeholder(_ name: String?) -> some View {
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
        .modifier(AvatarAccessibility(identifier: accessibilityID.map { $0 + ".initial" }, label: accessibilityName))
    }
}

/// The UI-test hook: an image element named `label` with `identifier`; nothing without one.
private struct AvatarAccessibility: ViewModifier {
    let identifier: String?
    let label: String

    @ViewBuilder
    func body(content: Content) -> some View {
        if let identifier {
            content
                .accessibilityElement(children: .ignore)
                .accessibilityAddTraits(.isImage)
                .accessibilityLabel(label)
                .accessibilityIdentifier(identifier)
        } else {
            content
        }
    }
}
