import SwiftUI

/// Circular avatar with an initial-letter placeholder, matching the web app's fallback.
///
/// With `pubky`, the viewer's avatar shows what they saved this session (`LocalProfileModel`) everywhere at once, as the
/// web's `AvatarWithFallback` override: the uploaded file, or the initial after a removal, whatever `url` says. Passing
/// `pubky` also covers a first avatar, which has no `url` yet (the web keys its override on the URL, so it does not).
///
/// A picture of a profile the moderation account flagged is blurred behind an eye-off icon while the Privacy setting
/// is on, until a tap shows it (web `AvatarWithFallback`). The tap is taken only then; every other avatar leaves its
/// taps to the button around it.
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
    @Environment(ModerationModel.self) private var moderation: ModerationModel?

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

    /// Whose avatar this is: `pubky` when the call site knows, else the user in a CDN avatar URL (`{cdn}/avatar/{pubky}?v=`,
    /// as `NexusEndpoints.avatarURL` builds it; web `extractUserIdFromAvatarUrl`). Nil for any other URL.
    nonisolated static func owner(url: URL?, pubky: String?) -> String? {
        if let pubky { return pubky }
        guard let url, !url.isFileURL else { return nil }
        let parts = url.pathComponents
        guard parts.count >= 2, parts[parts.count - 2] == "avatar" else { return nil }
        return parts[parts.count - 1]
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
        // Read here, not in the picture's closure: this body is what redraws when a flag arrives or the setting changes.
        let moderation = self.moderation
        let blurredOwner = Self.owner(url: url, pubky: pubky).flatMap { moderation?.isAvatarBlurred($0) == true ? $0 : nil }
        Group {
            switch source {
            case .remote(let url), .local(let url):
                CachedAsyncImage(url: url, points: size) { phase in
                    switch phase {
                    case .success(let image):
                        image.resizable().scaledToFill()
                            .modifier(AvatarAccessibility(identifier: accessibilityID.map { $0 + (source == .local(url) ? ".local" : ".image") }, label: accessibilityName))
                            .modifier(AvatarModeration(owner: blurredOwner, size: size) { moderation?.unblur($0) })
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

/// The blur of a flagged profile's picture (web `blur-xs` and the eye-off overlay). Only a blurred picture takes the tap
/// that shows it: an unconditional gesture would swallow every avatar tap inside the author buttons.
private struct AvatarModeration: ViewModifier {
    /// The user whose picture this is, when it is blurred; nil when it is shown.
    let owner: String?
    let size: CGFloat
    let unblur: (String) -> Void

    @ViewBuilder
    func body(content: Content) -> some View {
        if let owner {
            content
                .blur(radius: 4)
                .overlay {
                    Image(.iconEyeOff)
                        .resizable()
                        .frame(width: min(size / 2, 40), height: min(size / 2, 40))
                        .foregroundStyle(Color.baseForeground)
                }
                .contentShape(Circle())
                .onTapGesture { unblur(owner) }
        } else {
            content
        }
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

/// What tapping a profile's avatar opens (the web's `AvatarZoomModal`): the picture as a circle over the dimmed profile.
/// A tap outside the circle closes it and a tap on the picture does not, though a blurred one still takes its tap.
struct AvatarZoomView: View {
    let url: URL?
    let name: String?
    let pubky: String?
    /// The person's name, as VoiceOver says it.
    let accessibilityName: String

    @Environment(\.dismiss) private var dismiss

    /// Web `--avatar-zoom-size`: `min(362px, 90vw)`.
    nonisolated static func size(forWidth width: CGFloat) -> CGFloat {
        min(362, width * 0.9)
    }

    var body: some View {
        GeometryReader { proxy in
            ZStack {
                Color.black.opacity(0.6)
                    .ignoresSafeArea()
                    .onTapGesture { dismiss() }
                AvatarView(url: url, name: name, size: Self.size(forWidth: proxy.size.width), pubky: pubky)
                    // The corners of its square are outside the circle, so they close it too (web `rounded-full`).
                    .contentShape(Circle())
            }
        }
        .presentationBackground(.clear)
        .accessibilityElement(children: .ignore)
        .accessibilityAddTraits(.isImage)
        .accessibilityLabel("\(accessibilityName)'s avatar enlarged")
        .accessibilityIdentifier(AccessibilityID.profileAvatarZoom)
        .accessibilityAction(.escape) { dismiss() }
    }
}
