import SwiftUI

/// The web's `PulseConsent.tsx` copy, with "this browser" read as "this device".
enum PulseConsentCopy {
    static let title = "Help improve Pubky"
    static let description = "Allow Pubky Pulse to store an anonymous ID on this device and measure how you use Pubky across launches, including errors, and which device model and iOS version you use. This helps us improve the app."
    static let optional = "Optional, and this choice covers Pubky Pulse only. You can use Pubky with Pulse off, and change your choice anytime in Settings → Privacy and Safety."
    static let switchLabel = "Pubky Pulse analytics"
    static let switchDescription = "\(description) Turn off anytime to withdraw consent on this device."
}

/// The first-launch prompt, pinned to the bottom of every screen until it is answered. A first answer is required, as
/// on the web: there is no close button.
struct PulseConsentPrompt: View {
    let consent: PulseConsentModel

    var body: some View {
        // The container stays so the card's removal animates; empty, it takes no space and no touches.
        ZStack {
            if consent.needsAnswer { card }
        }
        .animation(.default, value: consent.needsAnswer)
    }

    private var card: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                Text(PulseConsentCopy.title)
                    .font(.custom(PubkyFont.Family.bold, size: 18, relativeTo: .headline))
                    .foregroundStyle(Color.baseForeground)
                    .accessibilityAddTraits(.isHeader)
                SettingsParagraph(text: PulseConsentCopy.description)
                SettingsParagraph(text: PulseConsentCopy.optional)
            }
            HStack(spacing: Spacing.s3) {
                SettingsButton(title: "Decline", icon: .iconX) { consent.choose(accepted: false) }
                    .accessibilityIdentifier(AccessibilityID.pulseConsentDecline)
                SettingsButton(title: "Accept", icon: .iconCheck) { consent.choose(accepted: true) }
                    .accessibilityIdentifier(AccessibilityID.pulseConsentAccept)
            }
        }
        .padding(Spacing.s6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(Color.baseBorder, lineWidth: 1))
        .padding(.horizontal, Spacing.s4)
        .padding(.bottom, Spacing.s4)
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Pubky Pulse analytics consent")
        .accessibilityIdentifier(AccessibilityID.pulseConsentPrompt)
        .transition(.move(edge: .bottom).combined(with: .opacity))
    }
}

/// The Settings ▸ Privacy and Safety switch: on while consent stands, off to withdraw it.
struct PulseConsentSettingsRow: View {
    let consent: PulseConsentModel

    var body: some View {
        if consent.isAvailable {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                SettingsToggleRow(
                    label: PulseConsentCopy.switchLabel,
                    isOn: Binding(get: { consent.choice == .accepted }, set: { consent.choose(accepted: $0) })
                )
                .accessibilityIdentifier(AccessibilityID.pulseConsentSwitch)
                SettingsParagraph(text: PulseConsentCopy.switchDescription)
            }
        }
    }
}
