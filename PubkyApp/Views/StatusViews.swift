import SwiftUI

struct RestoringView: View {
    var body: some View {
        VStack(spacing: 16) {
            ProgressView()
                .controlSize(.large)
            Text("Restoring your session…")
                .font(.headline)
                .foregroundStyle(.secondary)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.restoringScreen)
    }
}

struct FinishingPreviousView: View {
    var body: some View {
        VStack(spacing: 24) {
            Spacer()
            Image(systemName: "hourglass")
                .font(.system(size: 44))
                .foregroundStyle(.secondary)
            VStack(spacing: 8) {
                Text("A previous sign-in is still finishing")
                    .font(.title2.weight(.semibold))
                    .multilineTextAlignment(.center)
                Text("This app is still waiting on an earlier sign-in request and can't start a new one right now. Quit the app and open it again to start a new sign-in. Waiting here won't help.")
                    .font(.body)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal)
            Spacer()
            Button("Sign in with Pubky Ring") {}
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(true)
                .padding(.bottom)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.finishingPreviousScreen)
    }
}

struct RestoreFailedView: View {
    let message: String
    let retry: () -> Void
    let signOut: () -> Void

    var body: some View {
        VStack(spacing: 24) {
            Spacer()
            Image(systemName: "wifi.exclamationmark")
                .font(.system(size: 44))
                .foregroundStyle(.secondary)
            VStack(spacing: 8) {
                Text("Couldn't restore your session")
                    .font(.title2.weight(.semibold))
                    .multilineTextAlignment(.center)
                Text(message)
                    .font(.body)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                Text("Your saved session is kept. You can retry, or sign out to remove it from this device.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal)
            Spacer()
            VStack(spacing: 12) {
                Button("Retry", action: retry)
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                    .accessibilityIdentifier(AccessibilityID.restoreRetryButton)
                Button("Sign Out", role: .destructive, action: signOut)
                    .buttonStyle(.bordered)
                    .controlSize(.large)
                    .accessibilityIdentifier(AccessibilityID.restoreSignOutButton)
            }
            .padding(.bottom)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.restoreFailedScreen)
    }
}

struct UnsupportedSessionView: View {
    let signOut: () -> Void

    var body: some View {
        VStack(spacing: 24) {
            Spacer()
            Image(systemName: "key.slash")
                .font(.system(size: 44))
                .foregroundStyle(.secondary)
            VStack(spacing: 8) {
                Text("This session can't be used")
                    .font(.title2.weight(.semibold))
                    .multilineTextAlignment(.center)
                Text("A saved session from another version of this app was found and this version can't read it. Sign out to remove it, then sign in again with Pubky Ring.")
                    .font(.body)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal)
            Spacer()
            Button("Sign Out", role: .destructive, action: signOut)
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .accessibilityIdentifier(AccessibilityID.unsupportedSignOutButton)
                .padding(.bottom)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.unsupportedSessionScreen)
    }
}
