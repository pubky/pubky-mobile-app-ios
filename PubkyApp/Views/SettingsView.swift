import SwiftUI

/// Settings sections, in the Figma "Pubky / Navbar / Settings" tab order (web `SETTINGS_ROUTES`).
/// Edit profile is a screen of its own (`AppRoute.editProfile`, web `/settings/edit`), opened from Account.
enum SettingsSection: String, CaseIterable, Identifiable, Hashable, Sendable {
    case account
    case notifications
    case privacy
    case mutedUsers
    case help
    case legal

    var id: String { rawValue }

    var title: String {
        switch self {
        case .account: return "Account"
        case .notifications: return "Platform notifications"
        case .privacy: return "Privacy and Safety"
        case .mutedUsers: return "Muted users"
        case .help: return "FAQ"
        case .legal: return "Terms of Service & Privacy"
        }
    }

    /// Figma tab glyph.
    var icon: ImageResource {
        switch self {
        case .account: return .iconUserRound
        case .notifications: return .iconBell
        case .privacy: return .iconShield
        case .mutedUsers: return .iconMegaphoneOff
        case .help: return .iconCircleQuestionMark
        case .legal: return .iconLock
        }
    }
}

/// Figma "Settings * - 375px": the icon tab bar under the navigation bar, then one card per section.
struct SettingsView: View {
    @Binding var section: SettingsSection
    @Bindable var preferences: PreferencesModel
    let repository: NexusRepository
    let signOut: () -> Void
    /// Account's "Edit profile"; nil keeps it disabled ("coming soon").
    var editProfile: (() -> Void)?
    /// Account's "Delete Account", which asks first; nil keeps it disabled ("coming soon").
    var deleteAccount: DeleteAccountFactory?

    @State private var deletingAccount = false

    var body: some View {
        VStack(spacing: 0) {
            IconTabsBar(tabs: SettingsSection.allCases, selected: $section, icon: \.icon, title: \.title) { AccessibilityID.settingsTab($0) }
            ScrollView {
                content
                    .padding(.horizontal, Spacing.s4)
                    .padding(.vertical, Spacing.s6)
                    // Account ends with Delete Account: keep it clear of the floating bottom bar when scrolled to the end.
                    .clearsBottomBar()
            }
            .id(section)
        }
        .background(Color.baseBackground)
        .navigationTitle("Settings")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.settingsScreen)
        .sheet(isPresented: $deletingAccount) {
            if let deleteAccount { DeleteAccountScreen(factory: deleteAccount) }
        }
    }

    @ViewBuilder
    private var content: some View {
        switch section {
        case .account:
            AccountSettingsCard(pubky: preferences.pubky, signOut: signOut, editProfile: editProfile, deleteAccount: deleteAccount == nil ? nil : { deletingAccount = true })
        case .notifications:
            NotificationSettingsCard(preferences: preferences)
        case .privacy:
            PrivacySettingsCard(preferences: preferences)
        case .mutedUsers:
            MutedUsersCard(preferences: preferences, repository: repository)
        case .help:
            HelpCard()
        case .legal:
            LegalCard()
        }
    }
}

/// Figma "Pro Blocks / Tab Nav Links": equal-width 20pt icon tabs with a hairline underline
/// (foreground when selected, border otherwise). Shared by the profile and settings screens.
struct IconTabsBar<Tab: Hashable & Identifiable>: View {
    let tabs: [Tab]
    @Binding var selected: Tab
    let icon: KeyPath<Tab, ImageResource>
    let title: KeyPath<Tab, String>
    let accessibilityID: (Tab) -> String

    var body: some View {
        HStack(spacing: 0) {
            ForEach(tabs) { tab in
                let isSelected = tab == selected
                Button {
                    selected = tab
                } label: {
                    VStack(spacing: 0) {
                        Image(tab[keyPath: icon])
                            .resizable()
                            .frame(width: 20, height: 20)
                            .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
                            .padding(.vertical, 14)
                            .frame(maxWidth: .infinity)
                        Rectangle().fill(isSelected ? Color.baseForeground : Color.baseBorder).frame(height: 1)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(tab[keyPath: title])
                .accessibilityIdentifier(accessibilityID(tab))
                .accessibilityAddTraits(isSelected ? [.isSelected] : [])
            }
        }
        .frame(height: 48)
        .background(Color.baseBackground)
    }
}

// MARK: - Building blocks

/// Figma "Pubky / Settings / *" card: `px-6 py-8`, 24pt icon + `text-2xl/bold` title, `text-base/medium`
/// description, then the section's rows separated by dividers.
struct SettingsCard<Content: View>: View {
    let section: SettingsSection
    let description: String
    @ViewBuilder let content: () -> Content

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                HStack(spacing: Spacing.s3) {
                    Image(section.icon).resizable().frame(width: 24, height: 24)
                    Text(section.title)
                        .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                        .lineLimit(1)
                        .minimumScaleFactor(0.8)
                }
                .foregroundStyle(Color.baseForeground)
                .accessibilityAddTraits(.isHeader)
                SettingsParagraph(text: description)
            }
            content()
        }
        .padding(.horizontal, Spacing.s6)
        .padding(.vertical, Spacing.s8)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.settingsSection(section))
    }
}

/// `text-base/medium` secondary-foreground paragraph.
struct SettingsParagraph: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
            .foregroundStyle(Color.baseSecondaryForeground)
            .fixedSize(horizontal: false, vertical: true)
    }
}

/// `text-xl/bold` option heading.
struct SettingsHeading: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
            .foregroundStyle(Color.baseForeground)
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityAddTraits(.isHeader)
    }
}

struct SettingsDivider: View {
    var body: some View { Rectangle().fill(Color.baseBorder).frame(height: 1) }
}

/// Figma settings "Button": full-width 40pt secondary pill, 16pt icon, `text-sm/bold`. The
/// destructive variant is the red "Delete Account". `action == nil` renders it disabled.
struct SettingsButton: View {
    let title: String
    let icon: ImageResource
    var destructive = false
    var action: (() -> Void)?

    var body: some View {
        Button {
            action?()
        } label: {
            HStack(spacing: Spacing.s2) {
                Image(icon).resizable().frame(width: 16, height: 16)
                Text(title)
                    .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
            }
            .foregroundStyle(destructive ? Color(red: 254 / 255, green: 242 / 255, blue: 242 / 255) : Color.baseSecondaryForeground)
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s1)
            .frame(maxWidth: .infinity)
            .frame(minHeight: 40)
            .background(destructive ? Color.red.opacity(0.6) : Color.baseSecondary, in: Capsule())
        }
        .buttonStyle(.plain)
        .disabled(action == nil)
        .opacity(action == nil ? 0.5 : 1)
        .accessibilityLabel(action == nil ? "\(title) (coming soon)" : title)
    }
}

/// Figma "Pubky / Settings / Options": heading, paragraph, button.
struct SettingsOption: View {
    let title: String
    let description: String
    let buttonTitle: String
    let icon: ImageResource
    var destructive = false
    var action: (() -> Void)?
    var accessibilityID: String?

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            SettingsHeading(text: title)
            SettingsParagraph(text: description)
            SettingsButton(title: buttonTitle, icon: icon, destructive: destructive, action: action)
                .accessibilityIdentifier(accessibilityID ?? "")
        }
    }
}

/// Figma "Switch" row: `text-sm/medium` label, 36×20 brand switch.
struct SettingsToggleRow: View {
    let label: String
    @Binding var isOn: Bool
    var disabled = false

    var body: some View {
        Toggle(isOn: $isOn) {
            Text(label)
                .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                .foregroundStyle(disabled ? Color.baseMutedForeground : Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
        }
        .toggleStyle(PubkySwitchStyle())
        .disabled(disabled)
        .accessibilityLabel(disabled ? "\(label) (coming soon)" : label)
    }
}

/// shadcn `Switch` as drawn in Figma: 36×20 track (brand when on, accent when off), 16pt knob.
struct PubkySwitchStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(alignment: .top, spacing: Spacing.s3) {
            configuration.label
                .padding(.top, 3)
            Spacer(minLength: 0)
            Button {
                configuration.isOn.toggle()
            } label: {
                Capsule()
                    .fill(configuration.isOn ? Color.baseBrand : Color.baseSecondary)
                    .frame(width: 36, height: 20)
                    .overlay(alignment: configuration.isOn ? .trailing : .leading) {
                        Circle()
                            .fill(Color.baseBackground)
                            .frame(width: 16, height: 16)
                            .shadow(color: Color.baseBackground.opacity(0.25), radius: 1.5, y: 1)
                            .padding(.horizontal, 2)
                    }
            }
            .buttonStyle(.plain)
            .accessibilityHidden(true)
        }
        .contentShape(Rectangle())
        .onTapGesture { configuration.isOn.toggle() }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isToggle)
        .accessibilityValue(configuration.isOn ? "On" : "Off")
    }
}

// MARK: - Cards

struct AccountSettingsCard: View {
    let pubky: String
    let signOut: () -> Void
    var editProfile: (() -> Void)?
    var deleteAccount: (() -> Void)?

    var body: some View {
        SettingsCard(section: .account, description: "Your keys live in Pubky Ring; this app only holds a session.") {
            SettingsOption(
                title: "Sign out from Pubky",
                description: "Sign out to protect your account from unauthorized access.",
                buttonTitle: "Sign out",
                icon: .iconLogOut,
                action: signOut,
                accessibilityID: AccessibilityID.profileSignOutButton
            )
            SettingsDivider()
            SettingsOption(
                title: "Edit your profile",
                description: "Update your bio or user picture, so friends can find you easier.",
                buttonTitle: "Edit profile",
                icon: .iconPencil,
                action: editProfile,
                accessibilityID: editProfile == nil ? nil : AccessibilityID.settingsEditProfile
            )
            SettingsDivider()
            SettingsOption(
                title: "Backup your account",
                description: "Your recovery phrase and keys are managed by Pubky Ring. Back them up from there.",
                buttonTitle: "Open Pubky Ring",
                icon: .iconLockKeyhole,
                action: { UIApplication.shared.open(URL(string: "pubkyring://")!) }
            )
            SettingsDivider()
            SettingsOption(
                title: "Download your data",
                description: "Your data on Pubky is yours. Export your account data to use it elsewhere.",
                buttonTitle: "Download data",
                icon: .iconDownload
            )
            SettingsDivider()
            SettingsOption(
                title: "Delete your account",
                description: "Deleting your account will remove all of your posts, tags, profile information, contacts, custom streams, and settings or preferences.",
                buttonTitle: "Delete Account",
                icon: .iconTrash2,
                destructive: true,
                action: deleteAccount,
                accessibilityID: deleteAccount == nil ? nil : AccessibilityID.settingsDeleteAccount
            )
        }
    }
}

struct NotificationSettingsCard: View {
    @Bindable var preferences: PreferencesModel

    private func binding(_ keyPath: WritableKeyPath<LocalPreferences.Notifications, Bool>) -> Binding<Bool> {
        Binding(
            get: { preferences.preferences.notifications[keyPath: keyPath] },
            set: { value in preferences.update { $0.notifications[keyPath: keyPath] = value } }
        )
    }

    var body: some View {
        SettingsCard(section: .notifications, description: "Please select which notifications you want to receive on Pubky.") {
            SettingsDivider()
            SettingsToggleRow(label: "New follower", isOn: binding(\.follow))
            SettingsToggleRow(label: "New friend", isOn: binding(\.newFriend))
            SettingsToggleRow(label: "Someone tagged your post", isOn: binding(\.tagPost))
            SettingsToggleRow(label: "Someone tagged your profile", isOn: binding(\.tagProfile))
            SettingsToggleRow(label: "Someone mentioned your profile", isOn: binding(\.mention))
            SettingsToggleRow(label: "New reply to your post", isOn: binding(\.reply))
            SettingsToggleRow(label: "New repost of your post", isOn: binding(\.repost))
            SettingsToggleRow(label: "Someone deleted the post you interacted with", isOn: binding(\.postDeleted))
            SettingsToggleRow(label: "Someone edited the post you interacted with", isOn: binding(\.postEdited))
        }
    }
}

struct PrivacySettingsCard: View {
    @Bindable var preferences: PreferencesModel
    @Environment(PulseConsentModel.self) private var pulseConsent: PulseConsentModel?

    private func binding(_ keyPath: WritableKeyPath<LocalPreferences.Privacy, Bool>) -> Binding<Bool> {
        Binding(
            get: { preferences.preferences.privacy[keyPath: keyPath] },
            set: { value in preferences.update { $0.privacy[keyPath: keyPath] = value } }
        )
    }

    var body: some View {
        SettingsCard(section: .privacy, description: "Privacy is not a crime. Manage your visibility and safety on Pubky.") {
            SettingsDivider()
            SettingsToggleRow(label: "Show confirmation before redirecting", isOn: binding(\.showConfirm))
            SettingsToggleRow(label: "Blur censored posts or profile pictures", isOn: binding(\.blurCensored))
            SettingsToggleRow(label: "Sign me out when inactive for 5 minutes", isOn: binding(\.signOutInactive), disabled: true)
            SettingsToggleRow(label: "Require PIN when inactive for 5 minutes", isOn: binding(\.requirePin), disabled: true)
            SettingsToggleRow(label: "Hide your profile in ‘Who to Follow’", isOn: binding(\.hideWhoToFollow), disabled: true)
            SettingsToggleRow(label: "Hide your profile in ‘Active Friends’", isOn: binding(\.hideActiveFriends), disabled: true)
            SettingsToggleRow(label: "Hide your profile in search results", isOn: binding(\.hideSearch), disabled: true)
            SettingsToggleRow(label: "Never show posts from people you don’t follow", isOn: binding(\.neverShowPosts), disabled: true)
            if let pulseConsent, pulseConsent.isAvailable {
                SettingsDivider()
                PulseConsentSettingsRow(consent: pulseConsent)
            }
        }
    }
}

/// Figma "Muted users": 40pt avatar rows with an Unmute pill, then "Unmute all users".
struct MutedUsersCard: View {
    @Bindable var preferences: PreferencesModel
    let repository: NexusRepository

    @State private var details: [String: NexusUserDetails] = [:]
    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        SettingsCard(section: .mutedUsers, description: "Here is an overview of all users you muted. You can choose to unmute users if you want.") {
            SettingsDivider()
            if preferences.preferences.muted.isEmpty {
                SettingsParagraph(text: "You haven't muted anyone.")
            } else {
                ForEach(preferences.preferences.muted, id: \.self) { pubky in
                    HStack(spacing: Spacing.s4) {
                        Button {
                            linkHandler.open(.profile(pubky: pubky))
                        } label: {
                            HStack(spacing: Spacing.s2) {
                                let user = details[pubky]
                                AvatarView(url: user?.image == nil ? nil : repository.endpoints.avatarURL(pubky: pubky, indexedAt: user?.indexedAt ?? 0), name: user?.name, size: 40)
                                VStack(alignment: .leading, spacing: 0) {
                                    Text(user.map { $0.name.isEmpty ? "Unnamed" : $0.name } ?? pubky.shortPubky.uppercased())
                                        .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                                        .foregroundStyle(Color.baseForeground)
                                        .lineLimit(1)
                                    Text(pubky.shortPubky.uppercased())
                                        .font(PubkyFont.label)
                                        .tracking(1.2)
                                        .foregroundStyle(Color.baseMutedForeground)
                                }
                                Spacer(minLength: 0)
                            }
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Open profile of \(details[pubky]?.name ?? pubky.shortPubky)")

                        Button {
                            preferences.setMuted(pubky, false)
                        } label: {
                            HStack(spacing: Spacing.s2) {
                                Image(.iconMegaphoneOff).resizable().frame(width: 16, height: 16)
                                Text("Unmute").font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                            }
                            .foregroundStyle(Color.baseSecondaryForeground)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 6)
                            .frame(minHeight: 32)
                            .background(Color.baseSecondary, in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier(AccessibilityID.unmuteButton(pubky))
                    }
                }
                SettingsButton(title: "Unmute all users", icon: .iconMegaphoneOff) {
                    preferences.unmuteAll()
                }
                .accessibilityIdentifier(AccessibilityID.unmuteAllButton)
            }
        }
        .task(id: preferences.preferences.muted) {
            let missing = preferences.preferences.muted.filter { details[$0] == nil }
            guard !missing.isEmpty, let found = try? await repository.fetchUserDetails(missing, viewer: preferences.pubky) else { return }
            details.merge(found) { _, new in new }
        }
    }
}

struct FAQItem: Identifiable, Hashable {
    let question: String
    let answer: String
    var id: String { question }
}

struct FAQSection: Identifiable, Hashable {
    let title: String
    let items: [FAQItem]
    var id: String { title }
}

/// Figma "Settings Help": FAQ groups with expandable question rows, then User Guide and Support.
/// Copy is the web app's `HelpContent`.
struct HelpCard: View {
    static let userGuideURL = URL(string: "https://support.synonym.to/hc/pubky-app-help-center/en")!
    static let supportURL = URL(string: "https://t.me/pubkychat")!

    static let sections: [FAQSection] = [
        FAQSection(title: "1. Getting Started & Onboarding", items: [
            FAQItem(question: "How do I use Pubky Ring with the web app?", answer: "First, create your keypair in the Pubky Ring app. Then visit the Pubky web app and log in using the same keypair. The apps are connected through your cryptographic identity."),
            FAQItem(question: "Why does login sometimes fail when using the PWA on Android?", answer: "Some browsers focused on security and privacy, like Vanadium or Tor, disable Just-In-Time (JIT) compilation for JavaScript by default, which prevents Pubky App from functioning properly.\n\nTo enable it, go to: Settings > Site settings > JavaScript JIT > Allowed."),
        ]),
        FAQSection(title: "2. Backups & Account Recovery", items: [
            FAQItem(question: "How can I restore my account?", answer: "When you signed up, you were prompted to back up your identity using one of the following:\n\n- Recovery file (.pkarr)\n- Recovery phrase (mnemonic)\n- QR code\n\nTo restore with a .pkarr file:\n\n1. Select the file you saved.\n2. Enter your password.\n3. Click \"Sign In\"."),
            FAQItem(question: "Can I restore my Pubky account on another device?", answer: "Yes, if you have your .pkarr file or seed phrase."),
            FAQItem(question: "Can I convert a seed phrase into a .pkarr file later?", answer: "Not yet. This functionality is planned for a future update."),
            FAQItem(question: "I backed up my account but can't access the file. What happened?", answer: "Some operating systems may rename the .pkarr file or mislabel it. Try renaming the file extension to .pkarr and reimporting."),
            FAQItem(question: "I downloaded a .txt file instead of a .pkarr backup. What do I do?", answer: "This happens if you chose the mnemonic (seed phrase) backup option. Wait for future updates or recreate your account with a .pkarr backup."),
            FAQItem(question: "I missed downloading the recovery file. Can I back up again?", answer: "Currently, backups can only be created once via the web app. This may change in future updates."),
        ]),
        FAQSection(title: "3. Profile & Social Features", items: [
            FAQItem(question: "How can I update my profile information?", answer: "Click your avatar (top-right corner), then click \"Edit\" to update your profile info."),
            FAQItem(question: "How can I delete my post?", answer: "Hover over the three dots on the post you wish to delete and select \"Delete Post\"."),
            FAQItem(question: "How do I mute someone?", answer: "Go to their profile, click the three dots, and choose \"Mute User\"."),
        ]),
        FAQSection(title: "4. How Pubky App Works", items: [
            FAQItem(question: "How is Pubky different from other social media platforms?", answer: "Pubky is built for self-sovereign, decentralized social interaction. Key differences:\n\n- You are the algorithm: customize what you see with semantic tags and curation.\n- No email or phone required: your identity is your public key.\n- Full control over your social graph via tagging and trust models.\n- Browser-based PWA that respects privacy."),
            FAQItem(question: "How does Pubky differ from Nostr?", answer: "Pubky uses Ed25519 keys for compatibility and avoids centralized relays. Instead, it uses a Distributed Hash Table (DHT) for decentralized lookup and identity resolution."),
        ]),
    ]

    @State private var expanded: Set<String> = []
    @Environment(\.openURL) private var openURL
    @Environment(\.support) private var support

    var body: some View {
        SettingsCard(section: .help, description: "Frequently asked questions from Pubky users") {
            ForEach(Self.sections) { section in
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SettingsHeading(text: section.title)
                    ForEach(section.items) { item in
                        FAQRow(item: item, isExpanded: expanded.contains(item.id)) {
                            if expanded.contains(item.id) { expanded.remove(item.id) } else { expanded.insert(item.id) }
                        }
                    }
                }
            }
            SettingsDivider()
            if FeatureFlags.sendFeedback {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    HStack(spacing: Spacing.s3) {
                        Image(.iconMessageSquare).resizable().frame(width: 24, height: 24)
                        Text("Feedback").font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                    }
                    .foregroundStyle(Color.baseForeground)
                    .accessibilityAddTraits(.isHeader)
                    SettingsParagraph(text: "We'd love to hear your thoughts on Pubky. Share your feedback with us!")
                    SettingsButton(title: "Send feedback", icon: .iconSend) { support(.feedback) }
                        .accessibilityIdentifier(AccessibilityID.settingsSendFeedback)
                }
                SettingsDivider()
            }
            VStack(alignment: .leading, spacing: Spacing.s3) {
                HStack(spacing: Spacing.s3) {
                    Image(.iconFileText).resizable().frame(width: 24, height: 24)
                    Text("User Guide").font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                }
                .foregroundStyle(Color.baseForeground)
                .accessibilityAddTraits(.isHeader)
                SettingsParagraph(text: "The Pubky User Guide will help you navigate through the app, utilize its key features, and get the most out of your Pubky experience.")
                SettingsButton(title: "User guide", icon: .iconFileText) { openURL(Self.userGuideURL) }
            }
            SettingsDivider()
            VStack(alignment: .leading, spacing: Spacing.s3) {
                HStack(spacing: Spacing.s3) {
                    Image(.iconMessageCircle).resizable().frame(width: 24, height: 24)
                    Text("Support").font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                }
                .foregroundStyle(Color.baseForeground)
                .accessibilityAddTraits(.isHeader)
                SettingsParagraph(text: "Cannot find the answer you're looking for? Pubky support will help you out in no time.")
                SettingsButton(title: "Support (Telegram)", icon: .iconSend) { openURL(Self.supportURL) }
            }
            SettingsDivider()
            Text("Pubky for iOS \(Self.version)")
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
        }
    }

    private static var version: String {
        let info = Bundle.main.infoDictionary
        return "\(info?["CFBundleShortVersionString"] as? String ?? "0") (\(info?["CFBundleVersion"] as? String ?? "0"))"
    }
}

/// Figma "Pubky / DropdownMenu / FAQ": bordered row, `text-sm/medium`, chevron that turns when open.
private struct FAQRow: View {
    let item: FAQItem
    let isExpanded: Bool
    let toggle: () -> Void

    var body: some View {
        Button(action: toggle) {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                HStack(spacing: Spacing.s3) {
                    Text(item.question)
                        .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                        .foregroundStyle(Color.baseForeground)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    Image(.iconChevronRight)
                        .resizable()
                        .frame(width: 16, height: 16)
                        .foregroundStyle(Color.baseMutedForeground)
                        .rotationEffect(.degrees(isExpanded ? 90 : 0))
                }
                if isExpanded {
                    Text(item.answer)
                        .font(PubkyFont.caption)
                        .foregroundStyle(Color.baseSecondaryForeground)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .padding(.horizontal, Spacing.s6)
            .padding(.vertical, Spacing.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isExpanded ? [.isSelected] : [])
    }
}

/// Web `SettingsInfo`: its buttons open pubky.app's Terms of Service and Privacy Policy pages in the in-app browser.
struct LegalCard: View {
    @State private var document: LegalDocument?

    var body: some View {
        SettingsCard(section: .legal, description: "Please read our terms carefully.") {
            SettingsDivider()
            SettingsButton(title: "Terms of service", icon: .iconFileText) { document = .terms }
                .accessibilityIdentifier(AccessibilityID.settingsTerms)
            SettingsButton(title: "Privacy policy", icon: .iconLockKeyhole) { document = .privacy }
                .accessibilityIdentifier(AccessibilityID.settingsPrivacy)
        }
        .legalDocumentSheet($document)
    }
}
