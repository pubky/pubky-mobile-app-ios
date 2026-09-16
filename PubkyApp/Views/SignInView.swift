import SwiftUI

struct SignInView: View {
    let notice: SignInNotice?
    var isStarting = false
    let signIn: () -> Void

    private static let ringStoreURL = URL(string: "https://pubkyring.app/")!

    var body: some View {
        VStack(spacing: 24) {
            Spacer()

            VStack(spacing: 12) {
                Text("Pubky")
                    .font(.largeTitle.bold())
                Text("Pubky is a social app where you own your identity. Sign in with Pubky Ring, the key manager that holds your account, and approve this app's request to read and write your Pubky App data.")
                    .font(.body)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal)

            if let notice {
                NoticeView(notice: notice)
            }

            Spacer()

            Button {
                signIn()
            } label: {
                HStack {
                    if isStarting {
                        ProgressView().tint(.white)
                    }
                    Text(isStarting ? "Preparing…" : "Sign in with Pubky Ring")
                        .fontWeight(.semibold)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 4)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(isStarting)
            .accessibilityIdentifier(AccessibilityID.signInButton)
            .padding(.horizontal)
            .padding(.bottom)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.signInScreen)
    }

    private struct NoticeView: View {
        let notice: SignInNotice

        var body: some View {
            VStack(spacing: 8) {
                Label(title, systemImage: symbol)
                    .font(.subheadline.weight(.medium))
                Text(detail)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                if case .ringUnavailable = notice {
                    Link("Get Pubky Ring", destination: SignInView.ringStoreURL)
                        .font(.footnote.weight(.semibold))
                        .accessibilityIdentifier(AccessibilityID.ringStoreLink)
                }
            }
            .padding()
            .frame(maxWidth: .infinity)
            .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))
            .padding(.horizontal)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(AccessibilityID.signInNotice)
        }

        private var symbol: String {
            switch notice {
            case .ringUnavailable: return "arrow.down.app"
            case .cancelled, .staleCallback: return "xmark.circle"
            case .expired: return "clock"
            case .ringDeclined, .sdkFailed, .persistenceFailed: return "exclamationmark.triangle"
            }
        }

        private var title: String {
            switch notice {
            case .cancelled: return "Sign-in cancelled"
            case .expired, .staleCallback: return "Sign-in expired"
            case .ringDeclined: return "Pubky Ring couldn't complete the sign-in"
            case .ringUnavailable: return "Pubky Ring isn't available"
            case .sdkFailed: return "Sign-in failed"
            case .persistenceFailed: return "Couldn't save your session"
            }
        }

        private var detail: String {
            switch notice {
            case .cancelled:
                return "No changes were made. You can try again whenever you're ready."
            case .expired, .staleCallback:
                return "That sign-in request is no longer valid. Start a new one to continue."
            case .ringDeclined(.authFailed):
                return "Ring reported that the authorization failed. Try again from the start."
            case .ringDeclined(.authError), .ringDeclined(.unknown):
                return "Ring ran into an error while authorizing. Try again from the start."
            case .ringUnavailable:
                return "Pubky Ring needs to be installed on this iPhone to sign in. Install it, then try again."
            case .sdkFailed:
                return "The sign-in couldn't be completed. Check your connection and try again."
            case .persistenceFailed:
                return "Your approval was received but the session couldn't be stored securely, so it was revoked. Try again."
            }
        }
    }
}
