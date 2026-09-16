import SwiftUI

struct ProfileView: View {
    let pubky: String
    let profile: ProfileState
    let retry: () -> Void
    let signOut: () -> Void

    var body: some View {
        Group {
            ScrollView {
                VStack(spacing: 24) {
                    avatar
                        .frame(width: 120, height: 120)
                        .clipShape(Circle())
                        .overlay(Circle().strokeBorder(.quaternary, lineWidth: 1))
                        .accessibilityIdentifier(AccessibilityID.profileAvatar)
                        .accessibilityLabel(avatarLabel)
                        .padding(.top, 32)

                    Text(displayName)
                        .font(.title.weight(.semibold))
                        .multilineTextAlignment(.center)
                        .foregroundStyle(hasName ? .primary : .secondary)
                        .accessibilityIdentifier(AccessibilityID.profileName)

                    VStack(alignment: .leading, spacing: 6) {
                        Text("Pubky")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                            .textCase(.uppercase)
                        Text(pubky)
                            .font(.system(.footnote, design: .monospaced))
                            .textSelection(.enabled)
                            .accessibilityIdentifier(AccessibilityID.profilePubky)
                            .accessibilityLabel("Pubky \(pubky)")
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
                    .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))

                    statusView

                    Spacer(minLength: 24)

                    Button("Sign Out", role: .destructive, action: signOut)
                        .buttonStyle(.bordered)
                        .controlSize(.large)
                        .accessibilityIdentifier(AccessibilityID.profileSignOutButton)
                }
                .padding(.horizontal)
                .padding(.bottom)
            }
            .background(Color.baseBackground)
            .navigationTitle("You")
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(Color.baseBackground, for: .navigationBar)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.profileScreen)
    }

    private var hasName: Bool {
        if case .loaded(let userProfile) = profile { return userProfile.name != nil }
        return false
    }

    private var displayName: String {
        switch profile {
        case .loaded(let userProfile): return userProfile.name ?? "Unnamed"
        case .loading: return " "
        case .notFound, .failed: return "Unnamed"
        }
    }

    private var avatarLabel: String {
        hasName ? "Avatar of \(displayName)" : "Avatar placeholder"
    }

    @ViewBuilder
    private var avatar: some View {
        if case .loaded(let userProfile) = profile, let url = userProfile.avatarURL {
            AsyncImage(url: url) { phase in
                switch phase {
                case .success(let image):
                    image.resizable().scaledToFill()
                case .empty:
                    ZStack {
                        placeholder
                        ProgressView()
                    }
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

    private var placeholder: some View {
        ZStack {
            Circle().fill(.quaternary)
            Image(systemName: "person.fill")
                .font(.system(size: 48))
                .foregroundStyle(.secondary)
        }
    }

    @ViewBuilder
    private var statusView: some View {
        switch profile {
        case .loading:
            HStack(spacing: 8) {
                ProgressView()
                Text("Loading profile…")
                    .foregroundStyle(.secondary)
            }
            .font(.footnote)
            .accessibilityIdentifier(AccessibilityID.profileStatus)
        case .loaded:
            EmptyView()
        case .notFound:
            Text("Profile not found. This account hasn't published a profile yet.")
                .font(.footnote)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .accessibilityIdentifier(AccessibilityID.profileStatus)
        case .failed:
            VStack(spacing: 8) {
                Text("Couldn't load your profile. You're still signed in.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .accessibilityIdentifier(AccessibilityID.profileStatus)
                Button("Retry", action: retry)
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier(AccessibilityID.profileRetryButton)
            }
        }
    }
}
