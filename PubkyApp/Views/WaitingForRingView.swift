import SwiftUI

struct WaitingForRingView: View {
    let isFinishing: Bool
    let cancel: () -> Void

    var body: some View {
        VStack(spacing: 24) {
            Spacer()
            ProgressView()
                .controlSize(.large)
            VStack(spacing: 8) {
                Text(isFinishing ? "Finishing sign-in…" : "Waiting for Pubky Ring")
                    .font(.title2.weight(.semibold))
                Text(isFinishing
                    ? "Confirming your approval with your homeserver."
                    : "Approve the request in Pubky Ring, then come back to this app.")
                    .font(.body)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            .padding(.horizontal)
            Spacer()
            Button("Cancel", role: .cancel, action: cancel)
                .buttonStyle(.bordered)
                .controlSize(.large)
                .accessibilityIdentifier(AccessibilityID.waitingCancelButton)
                .padding(.bottom)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.waitingScreen)
    }
}
